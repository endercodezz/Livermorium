//! Bounded GLSL preprocessor for untrusted pack sources.
//! Includes are resolved only in active branches. Every expansion consumes a shared budget.
use crate::shaderpack::{Sources, include_path};
use std::collections::{BTreeMap, HashMap};

type Result<T> = std::result::Result<T, String>;

const MAX_OUTPUT: usize = 4 << 20;
const MAX_WORK: usize = 8 << 20;
const MAX_MACROS: usize = 16384;
const MAX_NESTING: usize = 64;
/// Tokens that can nest inside each other in one expression.
const MAX_DEPTH: usize = 4096;

#[derive(Clone)]
struct Macro {
    params: Option<Vec<String>>,
    body: Vec<String>,
}

#[derive(Default, Debug)]
pub struct Output {
    pub code: String,
    /// Attachment list from the last active DRAWBUFFERS or RENDERTARGETS comment.
    pub targets: Option<Vec<u8>>,
    /// Active "const type name = value" lines, including the ones packs keep in comments.
    pub constants: Vec<(String, String)>,
}

/// Properties files share conditionals with GLSL, but their values are not macro-expanded.
#[derive(Clone, Copy, PartialEq)]
pub enum Mode {
    Glsl,
    Properties,
}

struct Branch {
    parent: bool,
    taken: bool,
    otherwise: bool,
}

struct State<'a> {
    files: &'a Sources,
    settings: &'a BTreeMap<&'a str, &'a str>,
    macros: HashMap<String, Macro>,
    branches: Vec<Branch>,
    active: bool,
    comment: bool,
    work: usize,
    /// Tokens of an unfinished macro call from earlier lines.
    pending: Vec<String>,
    mode: Mode,
    out: Output,
}

pub fn run(
    files: &Sources,
    entry: &str,
    predefined: &[(&str, &str)],
    settings: &BTreeMap<&str, &str>,
    mode: Mode,
) -> Result<Output> {
    let mut state = State {
        files,
        settings,
        macros: HashMap::new(),
        branches: Vec::new(),
        active: true,
        comment: false,
        work: MAX_WORK,
        pending: Vec::new(),
        mode,
        out: Output::default(),
    };
    for (name, value) in predefined {
        state.define(&format!("{name} {value}"))?;
    }
    state.file(entry, &mut Vec::new())?;
    if !state.branches.is_empty() {
        return Err("Unclosed conditional".into());
    }
    if state.comment {
        return Err("Unclosed comment".into());
    }
    if !state.pending.is_empty() {
        return Err("Unclosed macro call".into());
    }
    Ok(state.out)
}

/// Evaluate a program.<name>.enabled expression against boolean pack options.
pub fn enabled(expression: &str, macros: &BTreeMap<String, String>) -> Result<bool> {
    let tokens = tokenize(expression)
        .into_iter()
        .filter(|t| t != " ")
        .map(|t| match t.as_str() {
            "true" => "1".into(),
            "false" => "0".into(),
            name if identifier(name) => match macros.get(name).map(String::as_str) {
                None | Some("false") => "0".into(),
                Some("" | "true") => "1".into(),
                Some(value) => value.to_owned(),
            },
            _ => t,
        })
        .collect::<Vec<_>>();
    evaluate(&tokens)
}

pub fn identifier(s: &str) -> bool {
    s.len() <= 128
        && s.starts_with(|c: char| c.is_ascii_alphabetic() || c == '_')
        && s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
}

/// Split a line into identifiers, numbers, operators and single spaces.
pub fn tokenize(line: &str) -> Vec<String> {
    let bytes = line.as_bytes();
    let mut tokens = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        let start = i;
        let c = bytes[i];
        if c.is_ascii_whitespace() {
            while i < bytes.len() && bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            tokens.push(" ".into());
            continue;
        }
        if c.is_ascii_digit() || (c == b'.' && bytes.get(i + 1).is_some_and(u8::is_ascii_digit)) {
            while i < bytes.len() {
                let exponent = matches!(bytes[i], b'+' | b'-')
                    && matches!(bytes[i - 1], b'e' | b'E')
                    && !line[start..].starts_with("0x");
                if !(bytes[i].is_ascii_alphanumeric()
                    || bytes[i] == b'.'
                    || (exponent && i > start))
                {
                    break;
                }
                i += 1;
            }
        } else if c.is_ascii_alphabetic() || c == b'_' {
            while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
                i += 1;
            }
        } else if line
            .get(i..i + 3)
            .is_some_and(|s| matches!(s, "<<=" | ">>="))
        {
            i += 3;
        } else if line.get(i..i + 2).is_some_and(|s| {
            matches!(
                s,
                "&&" | "||"
                    | "^^"
                    | "=="
                    | "!="
                    | "<="
                    | ">="
                    | "<<"
                    | ">>"
                    | "##"
                    | "++"
                    | "--"
                    | "+="
                    | "-="
                    | "*="
                    | "/="
                    | "%="
                    | "&="
                    | "|="
                    | "^="
            )
        }) {
            i += 2;
        } else {
            i += line[i..].chars().next().map_or(1, char::len_utf8);
        }
        tokens.push(line[start..i].to_owned());
    }
    tokens
}

/// Conventional numeric option: "#define NAME value // [a b c]".
/// Returns the listed values, which bound what a saved setting may select.
fn choices(comment: &str) -> Option<Vec<&str>> {
    Some(
        comment
            .split_once('[')?
            .1
            .split_once(']')?
            .0
            .split_whitespace()
            .collect(),
    )
}

impl State<'_> {
    fn spend(&mut self, amount: usize) -> Result<()> {
        self.work = self
            .work
            .checked_sub(amount)
            .ok_or("Preprocessor budget exceeded")?;
        Ok(())
    }

    fn file(&mut self, key: &str, stack: &mut Vec<String>) -> Result<()> {
        if stack.len() >= 32 || stack.iter().any(|p| p == key) {
            return Err(format!("Recursive or deep include {key}"));
        }
        let files = self.files;
        let text = files.get(key).ok_or_else(|| format!("Missing {key}"))?;
        stack.push(key.into());
        self.spend(text.len() + 1)?;
        let mut lines = text.lines().peekable();
        while let Some(first) = lines.next() {
            let mut line = first.trim_end_matches('\r').to_owned();
            while line.ends_with('\\') {
                line.pop();
                // Some block lists end with a continuation just before #endif.
                // Keep the directive on its own line, including in inactive branches.
                if self.mode == Mode::Properties
                    && lines
                        .peek()
                        .is_some_and(|s| s.trim_start().starts_with('#'))
                {
                    break;
                }
                line.push_str(lines.next().unwrap_or_default().trim_end_matches('\r'));
            }
            self.line(&line, key, stack)
                .map_err(|e| match e.contains(": ") {
                    true => e,
                    false => format!("{key}: {e}"),
                })?;
        }
        stack.pop();
        Ok(())
    }

    /// Remove comments. Returns code and the text of comments on this line.
    fn strip(&mut self, line: &str) -> (String, String) {
        let (mut code, mut notes) = (String::new(), String::new());
        let mut rest = line;
        loop {
            if self.comment {
                let Some((inside, after)) = rest.split_once("*/") else {
                    notes.push_str(rest);
                    return (code, notes);
                };
                notes.push_str(inside);
                self.comment = false;
                code.push(' ');
                rest = after;
                continue;
            }
            let line_comment = rest.find("//");
            let block = rest.find("/*");
            match (line_comment, block) {
                (Some(a), b) if b.is_none_or(|b| a < b) => {
                    code.push_str(&rest[..a]);
                    notes.push_str(&rest[a + 2..]);
                    return (code, notes);
                }
                (_, Some(b)) => {
                    code.push_str(&rest[..b]);
                    self.comment = true;
                    rest = &rest[b + 2..];
                }
                _ => {
                    code.push_str(rest);
                    return (code, notes);
                }
            }
        }
    }

    fn line(&mut self, line: &str, key: &str, stack: &mut Vec<String>) -> Result<()> {
        // A commented-out "#define NAME" is a disabled boolean option.
        if self.active
            && !self.comment
            && let Some(name) = line
                .trim_start()
                .strip_prefix("//")
                .and_then(|s| s.trim_start().strip_prefix("#define"))
                .and_then(|s| s.split_whitespace().next())
            && self.settings.get(name) == Some(&"true")
        {
            return self.define(name);
        }
        if self.mode == Mode::Properties {
            let word = line.trim_start().strip_prefix('#').map(|s| {
                s.trim_start()
                    .split(|c: char| !c.is_ascii_alphabetic())
                    .next()
            });
            return match word {
                Some(Some(
                    "if" | "ifdef" | "ifndef" | "elif" | "else" | "endif" | "define" | "undef",
                )) => {
                    let text = line.trim_start().trim_start_matches('#').trim();
                    self.directive(text, "", key, stack)
                }
                None if self.active => {
                    self.out.code.push_str(line);
                    self.out.code.push('\n');
                    Ok(())
                }
                _ => Ok(()),
            };
        }
        let (code, notes) = self.strip(line);
        if self.active && !notes.is_empty() {
            self.attachments(&notes)?;
            self.constant(&notes);
        }
        let trimmed = code.trim();
        if let Some(directive) = trimmed.strip_prefix('#') {
            return self.directive(directive.trim(), &notes, key, stack);
        }
        if !self.active || trimmed.is_empty() {
            return Ok(());
        }
        let mut tokens = std::mem::take(&mut self.pending);
        if !tokens.is_empty() {
            tokens.push(" ".into());
        }
        tokens.extend(tokenize(trimmed));
        if self.continues(&tokens) {
            self.spend(tokens.len())?;
            self.pending = tokens;
            return Ok(());
        }
        tokens = self.expand(tokens, &mut Vec::new())?;
        for token in tokens {
            self.out.code.push_str(&token);
        }
        self.constant(trimmed);
        self.out.code.push('\n');
        if self.out.code.len() > MAX_OUTPUT {
            return Err("Expanded source too large".into());
        }
        Ok(())
    }

    /// A function-like macro call can continue on the following lines.
    fn continues(&self, tokens: &[String]) -> bool {
        let mut open = Vec::new();
        let mut previous = "";
        for token in tokens.iter().filter(|t| *t != " ") {
            if token == "(" {
                let call = self.macros.get(previous);
                open.push(call.is_some_and(|m| m.params.is_some()));
            } else if token == ")" {
                open.pop();
            }
            previous = token;
        }
        open.contains(&true)
    }

    fn constant(&mut self, text: &str) {
        let Some((declaration, value)) = text
            .trim()
            .strip_prefix("const ")
            .and_then(|s| s.split_once(';'))
            .and_then(|(s, _)| s.split_once('='))
        else {
            return;
        };
        let mut words = declaration.split_whitespace();
        if let (Some(_), Some(name), None) = (words.next(), words.next(), words.next())
            && self.out.constants.len() < 1024
        {
            let tokens = self.expand(tokenize(value.trim()), &mut Vec::new());
            if let Ok(value) = tokens {
                self.out.constants.push((name.to_owned(), value.concat()));
            }
        }
    }

    fn attachments(&mut self, notes: &str) -> Result<()> {
        let list = if let Some((_, s)) = notes.split_once("DRAWBUFFERS:") {
            s.trim_start()
                .bytes()
                .take_while(u8::is_ascii_digit)
                .map(|b| b - b'0')
                .collect::<Vec<_>>()
        } else if let Some((_, s)) = notes.split_once("RENDERTARGETS:") {
            s.split(',')
                .map_while(|v| {
                    let v = v.trim();
                    let n = v.bytes().take_while(u8::is_ascii_digit).count();
                    v[..n].parse().ok()
                })
                .collect()
        } else {
            return Ok(());
        };
        if list.is_empty() || list.len() > 8 {
            return Err("Expected 1-8 attachments".into());
        }
        self.out.targets = Some(list);
        Ok(())
    }

    fn directive(
        &mut self,
        text: &str,
        notes: &str,
        key: &str,
        stack: &mut Vec<String>,
    ) -> Result<()> {
        let end = text
            .find(|c: char| !c.is_ascii_alphabetic())
            .unwrap_or(text.len());
        let (name, args) = (&text[..end], text[end..].trim());
        match name {
            "ifdef" | "ifndef" | "if" => {
                if self.branches.len() == MAX_NESTING {
                    return Err("Too many nested conditions".into());
                }
                let parent = self.active;
                let hit = parent
                    && match name {
                        "if" => self.condition(args)?,
                        _ => {
                            let macro_name = args.split_whitespace().next().unwrap_or_default();
                            self.macros.contains_key(macro_name) == (name == "ifdef")
                        }
                    };
                self.branches.push(Branch {
                    parent,
                    taken: hit,
                    otherwise: false,
                });
                self.active = hit;
            }
            "elif" => {
                let branch = self.branches.last().ok_or("Unmatched elif")?;
                if branch.otherwise {
                    return Err("elif after else".into());
                }
                let candidate = branch.parent && !branch.taken;
                self.active = candidate && self.condition(args)?;
                if self.active {
                    self.branches.last_mut().unwrap().taken = true;
                }
            }
            "else" => {
                let branch = self.branches.last_mut().ok_or("Unmatched else")?;
                if branch.otherwise {
                    return Err("Repeated else".into());
                }
                branch.otherwise = true;
                self.active = branch.parent && !branch.taken;
            }
            "endif" => self.active = self.branches.pop().ok_or("Unmatched endif")?.parent,
            _ if !self.active => (),
            "define" => {
                let macro_name = args.split_whitespace().next().unwrap_or_default();
                let bare = args == macro_name;
                match self.settings.get(macro_name) {
                    Some(&"false") if bare => (),
                    Some(value) if choices(notes).is_some_and(|v| v.contains(value)) => {
                        self.define(&format!("{macro_name} {value}"))?;
                    }
                    _ => self.define(args)?,
                }
            }
            "undef" => {
                self.macros.remove(args);
            }
            "include" => {
                let path = args
                    .strip_prefix('"')
                    .and_then(|s| s.split_once('"'))
                    .ok_or("Invalid include")?
                    .0;
                let path = include_path(key, path)?;
                self.file(&path, stack)?;
            }
            // The translator chooses the target version and capabilities.
            "version" | "extension" | "pragma" | "line" | "" => (),
            "error" => return Err(format!("Pack error {}", crate::shaderpack::clip(args))),
            _ => {
                return Err(format!(
                    "Unknown directive {}",
                    crate::shaderpack::clip(name)
                ));
            }
        }
        Ok(())
    }

    fn define(&mut self, text: &str) -> Result<()> {
        let end = text
            .find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
            .unwrap_or(text.len());
        let (name, mut rest) = text.split_at(end);
        if !identifier(name) || name == "defined" {
            return Err("Invalid macro name".into());
        }
        let mut params = None;
        if let Some(list) = rest.strip_prefix('(') {
            let (list, body) = list.split_once(')').ok_or("Unclosed macro parameters")?;
            let names = list
                .split(',')
                .map(|s| s.trim().to_owned())
                .filter(|s| !s.is_empty())
                .collect::<Vec<_>>();
            if names.len() > 64 || !names.iter().all(|n| identifier(n)) {
                return Err("Invalid macro parameters".into());
            }
            params = Some(names);
            rest = body;
        }
        let body = tokenize(rest.trim());
        self.spend(body.len() + 1)?;
        if self.macros.len() >= MAX_MACROS {
            return Err("Too many macros".into());
        }
        self.macros.insert(name.to_owned(), Macro { params, body });
        Ok(())
    }

    fn expand(&mut self, input: Vec<String>, hidden: &mut Vec<String>) -> Result<Vec<String>> {
        if hidden.len() > MAX_NESTING {
            return Err("Macro nesting too deep".into());
        }
        self.spend(input.len())?;
        let mut output = Vec::with_capacity(input.len());
        let mut i = 0;
        while i < input.len() {
            let token = &input[i];
            i += 1;
            let Some(found) = self.macros.get(token.as_str()) else {
                output.push(token.clone());
                continue;
            };
            if hidden.contains(token) {
                output.push(token.clone());
                continue;
            }
            let found = found.clone();
            let body = if let Some(params) = &found.params {
                let mut open = i;
                while input.get(open).is_some_and(|t| t == " ") {
                    open += 1;
                }
                if input.get(open).is_none_or(|t| t != "(") {
                    output.push(token.clone());
                    continue;
                }
                let (args, next) = arguments(&input, open)
                    .ok_or_else(|| format!("Unclosed call to macro {token}"))?;
                i = next;
                let empty_call = params.is_empty() && args.len() == 1 && args[0].is_empty();
                if args.len() != params.len() && !empty_call {
                    return Err(format!("Wrong argument count for macro {token}"));
                }
                let mut expanded = Vec::new();
                for arg in &args {
                    expanded.push(self.expand(arg.clone(), hidden)?);
                }
                let mut body = Vec::new();
                for (index, part) in found.body.iter().enumerate() {
                    let pasted = found.body[..index].iter().rev().find(|t| *t != " ")
                        == Some(&"##".to_owned())
                        || found.body[index + 1..].iter().find(|t| *t != " ")
                            == Some(&"##".to_owned());
                    match params.iter().position(|p| p == part) {
                        Some(n) => {
                            let source = if pasted { &args[n] } else { &expanded[n] };
                            self.spend(source.len())?;
                            body.extend(source.iter().cloned());
                        }
                        None => body.push(part.clone()),
                    }
                }
                body
            } else {
                found.body
            };
            hidden.push(token.clone());
            let result = self.expand(paste(body), hidden)?;
            hidden.pop();
            output.extend(result);
        }
        Ok(output)
    }

    fn condition(&mut self, text: &str) -> Result<bool> {
        let input = tokenize(text)
            .into_iter()
            .filter(|t| t != " ")
            .collect::<Vec<_>>();
        let mut resolved = Vec::new();
        let mut i = 0;
        while i < input.len() {
            if input[i] == "defined" {
                let wrapped = input.get(i + 1).is_some_and(|t| t == "(");
                let name = input
                    .get(i + 1 + usize::from(wrapped))
                    .ok_or("Invalid defined")?;
                resolved.push(u8::from(self.macros.contains_key(name)).to_string());
                i += if wrapped { 4 } else { 2 };
            } else {
                resolved.push(input[i].clone());
                i += 1;
            }
        }
        let tokens = self
            .expand(resolved, &mut Vec::new())?
            .into_iter()
            .filter(|t| t != " ")
            .map(|t| if identifier(&t) { "0".into() } else { t })
            .collect::<Vec<_>>();
        evaluate(&tokens)
    }
}

/// Refuse expressions that nest deeper than the shader compiler's stack can follow. A chain such as
/// "a+a+a" nests one level per operator. Arguments and array elements lie side by side.
pub(crate) fn check_depth(tokens: &[String]) -> Result<()> {
    // Tokens at each open bracket, and whether its commas separate arguments.
    let mut levels = vec![(0usize, false)];
    let mut total = 0;
    let mut before = "";
    for token in tokens {
        let (count, listed) = levels.last().copied().unwrap_or_default();
        match token.as_str() {
            "(" | "[" => {
                let keyword = matches!(before, "if" | "while" | "for" | "switch" | "return");
                levels.push((1, (identifier(before) || before == "]") && !keyword));
                total += 1;
            }
            // An initializer list, not a block.
            "{" if matches!(before, "=" | ",") || before == "{" && listed => {
                levels.push((0, true));
            }
            ")" | "]" | "}" if levels.len() > 1 => {
                levels.pop();
                total -= count;
                // What the brackets enclose is still an operand of what surrounds them.
                if let Some(outer) = levels.last_mut() {
                    outer.0 += 1;
                    total += 1;
                }
            }
            ";" | "{" | "}" => {
                levels = vec![(0, false)];
                total = 0;
            }
            _ => {
                if let Some(level) = levels.last_mut() {
                    level.0 = if listed && token == "," { 0 } else { count + 1 };
                    total = total - count + level.0;
                }
            }
        }
        if total > MAX_DEPTH {
            return Err("Expression too long".into());
        }
        before = token;
    }
    Ok(())
}

fn arguments(input: &[String], open: usize) -> Option<(Vec<Vec<String>>, usize)> {
    let mut args = vec![Vec::new()];
    let mut depth = 0;
    for (index, token) in input.iter().enumerate().skip(open) {
        match token.as_str() {
            "(" => {
                depth += 1;
                if depth == 1 {
                    continue;
                }
            }
            ")" => {
                depth -= 1;
                if depth == 0 {
                    for arg in &mut args {
                        while arg.last().is_some_and(|t| t == " ") {
                            arg.pop();
                        }
                    }
                    return Some((args, index + 1));
                }
            }
            "," if depth == 1 => {
                args.push(Vec::new());
                continue;
            }
            " " if args.last().is_some_and(Vec::is_empty) => continue,
            _ => (),
        }
        args.last_mut()?.push(token.clone());
    }
    None
}

fn paste(input: Vec<String>) -> Vec<String> {
    if !input.iter().any(|t| t == "##") {
        return input;
    }
    let mut output: Vec<String> = Vec::new();
    let mut join = false;
    for token in input {
        if token == "##" {
            while output.last().is_some_and(|t| t == " ") {
                output.pop();
            }
            join = true;
        } else if join {
            if token == " " {
                continue;
            }
            match output.last_mut() {
                Some(last) => last.push_str(&token),
                None => output.push(token),
            }
            join = false;
        } else {
            output.push(token);
        }
    }
    output
}

fn evaluate(tokens: &[String]) -> Result<bool> {
    let mut position = 0;
    let value = binary(tokens, &mut position, 0, 0)?;
    if position != tokens.len() {
        return Err("Invalid condition".into());
    }
    Ok(value != 0.0)
}

fn precedence(op: &str) -> Option<u8> {
    Some(match op {
        "||" => 1,
        "&&" => 2,
        "|" => 3,
        "^" => 4,
        "&" => 5,
        "==" | "!=" => 6,
        "<" | ">" | "<=" | ">=" => 7,
        "<<" | ">>" => 8,
        "+" | "-" => 9,
        "*" | "/" | "%" => 10,
        _ => return None,
    })
}

// Packs compare floating-point options in #if, which strict GLSL rejects.
fn binary(tokens: &[String], at: &mut usize, floor: u8, depth: usize) -> Result<f64> {
    if depth > MAX_NESTING {
        return Err("Condition too deep".into());
    }
    let token = tokens.get(*at).ok_or("Incomplete condition")?.as_str();
    *at += 1;
    let mut left = match token {
        "!" => f64::from(binary(tokens, at, 11, depth + 1)? == 0.0),
        "-" => -binary(tokens, at, 11, depth + 1)?,
        "+" => binary(tokens, at, 11, depth + 1)?,
        "~" => !(binary(tokens, at, 11, depth + 1)? as i64) as f64,
        "(" => {
            let value = binary(tokens, at, 0, depth + 1)?;
            if tokens.get(*at).is_none_or(|t| t != ")") {
                return Err("Unbalanced condition".into());
            }
            *at += 1;
            value
        }
        _ => number(token).ok_or("Invalid condition operand")?,
    };
    while let Some(op) = tokens.get(*at) {
        let Some(level) = precedence(op).filter(|p| *p > floor) else {
            break;
        };
        *at += 1;
        let right = binary(tokens, at, level, depth + 1)?;
        let (a, b) = (left as i64, right as i64);
        let integral = left.fract() == 0.0 && right.fract() == 0.0;
        left = match op.as_str() {
            "||" => f64::from(left != 0.0 || right != 0.0),
            "&&" => f64::from(left != 0.0 && right != 0.0),
            "|" => (a | b) as f64,
            "^" => (a ^ b) as f64,
            "&" => (a & b) as f64,
            "==" => f64::from(left == right),
            "!=" => f64::from(left != right),
            "<" => f64::from(left < right),
            ">" => f64::from(left > right),
            "<=" => f64::from(left <= right),
            ">=" => f64::from(left >= right),
            "<<" => a.wrapping_shl(b as u32) as f64,
            ">>" => a.wrapping_shr(b as u32) as f64,
            "+" => left + right,
            "-" => left - right,
            "*" => left * right,
            "/" | "%" if right == 0.0 => return Err("Division by zero in condition".into()),
            "/" if integral => a.wrapping_div(b) as f64,
            "/" => left / right,
            _ => left % right,
        };
    }
    Ok(left)
}

fn number(token: &str) -> Option<f64> {
    let lower = token.to_ascii_lowercase();
    if let Some(hex) = lower.strip_prefix("0x") {
        return i64::from_str_radix(hex.trim_end_matches('u'), 16)
            .ok()
            .map(|v| v as f64);
    }
    lower
        .trim_end_matches(['f', 'u', 'l'])
        .parse::<f64>()
        .ok()
        .filter(|v| v.is_finite())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn process(source: &str) -> Result<Output> {
        run(
            &Sources::from([("final.fsh".into(), source.into())]),
            "final.fsh",
            &[],
            &BTreeMap::new(),
            Mode::Glsl,
        )
    }

    #[test]
    fn conditions() {
        for (condition, expected) in [
            ("1 + 2 * 3 == 7", true),
            ("defined A && !defined(B)", true),
            ("A >= 2 || UNKNOWN", true),
            ("(A & 4) != 0", false),
            ("10 - 3 - 2 == 5", true),
            ("0.5 < 1.0", true),
            ("0x10 == 16", true),
        ] {
            let source = format!("#define A 3\n#if {condition}\nyes\n#else\nno\n#endif");
            assert_eq!(
                process(&source).unwrap().code.trim(),
                if expected { "yes" } else { "no" },
                "{condition}"
            );
        }
        assert!(process("#if 1 / 0\n#endif").is_err());
        assert!(process("#if 1").is_err());
    }

    #[test]
    fn macros_expand_and_stop() {
        let code = process(
            "#define SQ(x) ((x)*(x))\n#define JOIN(a, b) a##b\n#define SELF SELF + 1\nSQ(SQ(y)) JOIN(tex, 1) SELF",
        )
        .unwrap()
        .code;
        assert_eq!(code.trim(), "((((y)*(y)))*(((y)*(y)))) tex1 SELF + 1");
        let code = process("#define F(a, b) a+b\nF(1,\n  F(2, 3)\n) end")
            .unwrap()
            .code;
        assert_eq!(code.trim(), "1+2+3 end");
        assert!(process("#define F(a) a\nF(1").is_err());
        let mut bomb = String::from("#define A0 x x x x x x x x\n");
        for i in 1..12 {
            let previous = format!("A{} ", i - 1).repeat(8);
            bomb.push_str(&format!("#define A{i} {previous}\n"));
        }
        bomb.push_str("A11");
        assert!(process(&bomb).unwrap_err().contains("budget"));
    }

    #[test]
    fn inactive_includes_and_comments() {
        let output = process(
            "#ifdef MISSING\n#include \"/absent.glsl\"\n#endif\n/* DRAWBUFFERS:04 */\n/* a\n b */ x; // y",
        )
        .unwrap();
        assert_eq!(output.code.trim(), "x;");
        assert_eq!(output.targets, Some(vec![0, 4]));
        assert!(process("#include \"/final.fsh\"").is_err());
    }

    #[test]
    fn properties_and_pipeline_constants() {
        let files = Sources::from([
            (
                "shaders.properties".into(),
                "# plain comment\n#ifdef AO\nprogram.deferred.enabled=AO\n#else\nx=1\n#endif\na=b \\\nc".into(),
            ),
            (
                "final.fsh".into(),
                "#define RES 1024\n/*\nconst int colortex0Format = RGBA16F; //main\n*/\nconst int shadowMapResolution = RES; // note".into(),
            ),
        ]);
        let none = BTreeMap::new();
        let run = |file: &str, macros: &[(&str, &str)], mode| {
            run(&files, file, macros, &none, mode).unwrap()
        };
        assert_eq!(
            run("shaders.properties", &[("AO", "")], Mode::Properties).code,
            "program.deferred.enabled=AO\na=b c\n"
        );
        assert_eq!(
            run("final.fsh", &[], Mode::Glsl).constants,
            [
                ("colortex0Format".into(), "RGBA16F".into()),
                ("shadowMapResolution".into(), "1024".into())
            ]
        );
    }

    #[test]
    fn property_continuations_stop_before_directives() {
        let input = r"#if 1
block.1=stone \
 dirt \
 #endif
#if 0
block.2=grass \
#endif
block.3=sand";
        let files = Sources::from([("block.properties".into(), input.into())]);
        let out = run(
            &files,
            "block.properties",
            &[],
            &BTreeMap::new(),
            Mode::Properties,
        )
        .unwrap();
        assert_eq!(out.code, "block.1=stone  dirt \nblock.3=sand\n");
    }

    #[test]
    fn settings_choose_only_listed_values() {
        let files = Sources::from([(
            "final.fsh".into(),
            "#define Q 1 //[1 2 3]\n//#define EXTRA\n#define BASE\nQ\n#ifdef EXTRA\nextra\n#endif\n#ifdef BASE\nbase\n#endif".into(),
        )]);
        let code = |pairs: &[(&'static str, &'static str)]| {
            run(
                &files,
                "final.fsh",
                &[],
                &pairs.iter().copied().collect(),
                Mode::Glsl,
            )
            .unwrap()
            .code
        };
        assert_eq!(code(&[]), "1\nbase\n");
        assert_eq!(code(&[("Q", "3"), ("EXTRA", "true")]), "3\nextra\nbase\n");
        assert_eq!(code(&[("Q", "9"), ("BASE", "false")]), "1\n");
    }

    #[test]
    fn long_chains_are_refused_and_long_tables_are_not() {
        let check = |text: String| {
            let tokens: Vec<_> = tokenize(&text).into_iter().filter(|t| t != " ").collect();
            check_depth(&tokens)
        };
        for deep in [
            "+a".repeat(5000),
            "-".repeat(5000).replace('-', "- "),
            "(a".repeat(5000),
            "+f(a,b)".repeat(5000),
            "[0]".repeat(5000),
            ",a=1".repeat(5000),
            format!("+({})", ",a=1".repeat(5000)),
        ] {
            assert!(check(format!("a=a{deep};")).is_err());
        }
        assert!(check(format!("float t[]=float[](1.0{});", ",2.0".repeat(50_000))).is_ok());
        assert!(check(format!("float t[]={{1.0{}}};", ",2.0".repeat(4_000))).is_ok());
        assert!(check("a=a+a*(a+f(a,a)[2]);".repeat(50_000)).is_ok());
        assert!(check("for(int i=0;i<4;i++){a+=1;}".repeat(5_000)).is_ok());
    }
}
