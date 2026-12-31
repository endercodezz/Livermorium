//! Evaluates "#if" conditions and bounds the depth of expressions.
use super::{MAX_NESTING, Result, identifier};

/// Tokens that can nest inside each other in one expression.
const MAX_DEPTH: usize = 4096;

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

pub(super) fn evaluate(tokens: &[String]) -> Result<bool> {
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
