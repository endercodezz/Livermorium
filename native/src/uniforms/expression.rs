//! Parses and evaluates the expressions of custom uniforms.
use super::{Result, SCHEMA, biome, shape};
use crate::preprocess::{identifier, tokenize};
use std::collections::BTreeMap;

/// Per custom uniform. A chain of operators nests one level per operator, and every level needs stack.
const MAX_TOKENS: usize = 2048;

pub(super) enum Node {
    Number(f32),
    Name(String, usize),
    Unary(char, Box<Node>),
    Binary(String, Box<Node>, Box<Node>),
    Call(String, Vec<Node>),
    Smooth(usize, Vec<Node>),
}

struct Parser<'a> {
    tokens: Vec<String>,
    at: usize,
    states: &'a mut Vec<Option<f32>>,
}

/// Parse a value into one expression per component. "vector" names the type of a vector.
/// "states" receives a slot for every "smooth" call.
pub(super) fn lanes(
    value: &str,
    vector: Option<&str>,
    states: &mut Vec<Option<f32>>,
) -> Option<Vec<Node>> {
    let tokens: Vec<_> = tokenize(value).into_iter().filter(|t| t != " ").collect();
    if tokens.len() > MAX_TOKENS {
        return None;
    }
    let mut parser = Parser {
        tokens,
        at: 0,
        states,
    };
    let lanes = match vector {
        Some(kind) => parser.vector(kind),
        None => parser.expression(0, 0).map(|e| vec![e]),
    };
    lanes.ok().filter(|_| parser.at == parser.tokens.len())
}

impl Parser<'_> {
    fn take(&mut self) -> Result<String> {
        self.at += 1;
        self.tokens
            .get(self.at - 1)
            .cloned()
            .ok_or("Incomplete expression".into())
    }

    fn accept(&mut self, token: &str) -> bool {
        let found = self.tokens.get(self.at).is_some_and(|t| t == token);
        self.at += usize::from(found);
        found
    }

    fn expression(&mut self, floor: u8, depth: usize) -> Result<Node> {
        if depth > 64 {
            return Err("Expression too deep".into());
        }
        let token = self.take()?;
        let mut left = match token.as_str() {
            "-" | "!" => Node::Unary(
                token.chars().next().unwrap(),
                Box::new(self.expression(7, depth + 1)?),
            ),
            "(" => {
                let inner = self.expression(0, depth + 1)?;
                if !self.accept(")") {
                    return Err("Unbalanced expression".into());
                }
                inner
            }
            "true" => Node::Number(1.0),
            "false" => Node::Number(0.0),
            _ if identifier(&token) => self.named(token, depth)?,
            _ => Node::Number(token.parse().map_err(|_| "Invalid number")?),
        };
        while let Some(op) = self.tokens.get(self.at).cloned() {
            let level = match op.as_str() {
                "||" => 1,
                "&&" => 2,
                "==" | "!=" => 3,
                "<" | ">" | "<=" | ">=" => 4,
                "+" | "-" => 5,
                "*" | "/" | "%" => 6,
                _ => break,
            };
            if level <= floor {
                break;
            }
            self.at += 1;
            let right = self.expression(level, depth + 1)?;
            left = Node::Binary(op, Box::new(left), Box::new(right));
        }
        Ok(left)
    }

    /// A constructor with one scalar per component.
    fn vector(&mut self, kind: &str) -> Result<Vec<Node>> {
        let count = shape(kind).map_or(0, |s| s.0);
        if self.take()? != kind || !self.accept("(") {
            return Err("Expected a vector constructor".into());
        }
        let mut lanes = Vec::new();
        for index in 0..count {
            lanes.push(self.expression(0, 1)?);
            if !self.accept(if index + 1 == count { ")" } else { "," }) {
                return Err("Expected one scalar per component".into());
            }
        }
        Ok(lanes)
    }

    fn named(&mut self, name: String, depth: usize) -> Result<Node> {
        if self.accept("(") {
            let mut args = Vec::new();
            while !self.accept(")") {
                args.push(self.expression(0, depth + 1)?);
                if !self.accept(",") && self.tokens.get(self.at).is_none_or(|t| t != ")") {
                    return Err("Invalid arguments".into());
                }
                if args.len() > 64 {
                    return Err("Too many arguments".into());
                }
            }
            if name == "smooth" {
                // smooth([id], target, [fade in, [fade out]])
                if args.len() == 4 || args.len() == 2 {
                    args.remove(0);
                }
                if args.is_empty() || args.len() > 3 || self.states.len() >= 256 {
                    return Err("Invalid smooth".into());
                }
                self.states.push(None);
                return Ok(Node::Smooth(self.states.len() - 1, args));
            }
            let valid = match name.as_str() {
                "sin" | "cos" | "tan" | "asin" | "acos" | "abs" | "floor" | "ceil" | "frac"
                | "sqrt" | "exp" | "exp2" | "log" | "log2" | "round" | "signum" | "torad"
                | "todeg" => args.len() == 1,
                "atan" => matches!(args.len(), 1 | 2),
                "pow" | "fmod" | "atan2" => args.len() == 2,
                "min" | "max" => args.len() >= 2,
                "clamp" | "between" | "equals" => args.len() == 3,
                "if" => args.len() >= 3 && args.len() % 2 == 1,
                "in" => args.len() >= 2,
                _ => false,
            };
            return if valid {
                Ok(Node::Call(name, args))
            } else {
                Err(format!("Unsupported function {name}"))
            };
        }
        if let Some(biome_name) = name.strip_prefix("BIOME_") {
            return Ok(Node::Number(biome(&biome_name.to_ascii_lowercase())));
        }
        if name == "pi" {
            return Ok(Node::Number(std::f32::consts::PI));
        }
        let mut component = 0;
        // "matrix.column.row". The tokenizer reads the indices as one number.
        if SCHEMA.contains(&(name.as_str(), "mat4"))
            && let Some(token) = self.tokens.get(self.at)
            && let [b'.', column @ b'0'..=b'3', b'.', row @ b'0'..=b'3'] = token.as_bytes()
        {
            component = usize::from(column - b'0') * 4 + usize::from(row - b'0');
            self.at += 1;
        }
        if self.accept(".") {
            component = match self.take()?.as_str() {
                "x" | "r" => 0,
                "y" | "g" => 1,
                "z" | "b" => 2,
                "w" | "a" => 3,
                _ => return Err("Unsupported component".into()),
            };
        }
        Ok(Node::Name(name, component))
    }
}

pub(super) struct Context<'a> {
    pub(super) client: &'a BTreeMap<&'a str, &'a [f32]>,
    pub(super) custom: &'a [(&'a str, [f32; 4])],
    pub(super) states: &'a mut [Option<f32>],
    pub(super) frame_time: f32,
}

impl Node {
    pub(super) fn evaluate(&self, context: &mut Context) -> f32 {
        let truth = |v: bool| f32::from(u8::from(v));
        match self {
            Self::Number(value) => *value,
            Self::Name(name, component) => context
                .custom
                .iter()
                .find(|(n, _)| n == name)
                .and_then(|(_, v)| v.get(*component).copied())
                .or_else(|| context.client.get(name.as_str())?.get(*component).copied())
                .unwrap_or(0.0),
            Self::Unary('!', value) => truth(value.evaluate(context) == 0.0),
            Self::Unary(_, value) => -value.evaluate(context),
            Self::Binary(op, a, b) => {
                let (a, b) = (a.evaluate(context), b.evaluate(context));
                match op.as_str() {
                    "||" => truth(a != 0.0 || b != 0.0),
                    "&&" => truth(a != 0.0 && b != 0.0),
                    "==" => truth(a == b),
                    "!=" => truth(a != b),
                    "<" => truth(a < b),
                    ">" => truth(a > b),
                    "<=" => truth(a <= b),
                    ">=" => truth(a >= b),
                    "+" => a + b,
                    "-" => a - b,
                    "*" => a * b,
                    "/" => a / b,
                    _ => a % b,
                }
            }
            Self::Smooth(state, args) => {
                let target = args[0].evaluate(context);
                let up = args.get(1).map_or(1.0, |n| n.evaluate(context));
                let down = args.get(2).map_or(up, |n| n.evaluate(context));
                let current = context.states[*state].unwrap_or(target);
                // Packs give the half-life in tenths of a second.
                let half_life = if target > current { up } else { down };
                let next = if half_life <= 0.0 {
                    target
                } else {
                    target + (current - target) * (-context.frame_time / (half_life * 0.1)).exp2()
                };
                context.states[*state] = Some(next);
                next
            }
            Self::Call(name, args) => {
                if name == "if" {
                    for pair in args[..args.len() - 1].chunks(2) {
                        if pair[0].evaluate(context) != 0.0 {
                            return pair[1].evaluate(context);
                        }
                    }
                    return args[args.len() - 1].evaluate(context);
                }
                let v: Vec<f32> = args.iter().map(|n| n.evaluate(context)).collect();
                match name.as_str() {
                    "sin" => v[0].sin(),
                    "cos" => v[0].cos(),
                    "tan" => v[0].tan(),
                    "asin" => v[0].asin(),
                    "acos" => v[0].acos(),
                    "atan" if v.len() == 1 => v[0].atan(),
                    "atan" | "atan2" => v[0].atan2(v[1]),
                    "abs" => v[0].abs(),
                    "floor" => v[0].floor(),
                    "ceil" => v[0].ceil(),
                    "round" => v[0].round(),
                    "frac" => v[0] - v[0].floor(),
                    "sqrt" => v[0].sqrt(),
                    "exp" => v[0].exp(),
                    "exp2" => v[0].exp2(),
                    "log" => v[0].ln(),
                    "log2" => v[0].log2(),
                    "signum" => v[0].signum(),
                    "torad" => v[0].to_radians(),
                    "todeg" => v[0].to_degrees(),
                    "pow" => v[0].powf(v[1]),
                    "fmod" => v[0].rem_euclid(v[1]),
                    "min" => v.iter().copied().fold(f32::INFINITY, f32::min),
                    "max" => v.iter().copied().fold(f32::NEG_INFINITY, f32::max),
                    "clamp" => v[0].max(v[1]).min(v[2]),
                    "equals" => truth((v[0] - v[1]).abs() <= v[2]),
                    "between" => truth(v[0] >= v[1] && v[0] <= v[2]),
                    _ => truth(v[1..].contains(&v[0])),
                }
            }
        }
    }
}
