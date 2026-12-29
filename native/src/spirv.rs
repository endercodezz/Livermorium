//! Final gate for modules compiled from pack sources. Runs before any driver call.

/// Matrix, Shader, SampledBuffer, ImageQuery and DerivativeControl.
const CAPABILITIES: [u32; 5] = [0, 1, 46, 50, 51];

/// Check structure, capabilities and resources. "bindings" is a mask of allowed bindings in set 0.
pub fn validate(bytes: &[u8], bindings: u64) -> Result<(), String> {
    let (chunks, rest) = bytes.as_chunks::<4>();
    if !rest.is_empty() || !(5..=1 << 20).contains(&chunks.len()) {
        return Err("Invalid SPIR-V size".into());
    }
    let words: Vec<u32> = chunks.iter().map(|b| u32::from_le_bytes(*b)).collect();
    if words[0] != 0x0723_0203 {
        return Err("Invalid SPIR-V header".into());
    }
    let mut at = 5;
    let mut entries = 0;
    while at < words.len() {
        let (length, opcode) = ((words[at] >> 16) as usize, words[at] & 0xffff);
        let instruction = words
            .get(at..at + length)
            .filter(|i| !i.is_empty())
            .ok_or("Truncated SPIR-V instruction")?;
        let operand = |n: usize| instruction.get(n).copied().ok_or("Missing SPIR-V operand");
        match opcode {
            17 if !CAPABILITIES.contains(&operand(1)?) => {
                return Err(format!("Forbidden shader capability {}", operand(1)?));
            }
            10 => return Err("SPIR-V extensions are not allowed".into()),
            15 => entries += 1,
            // Decorations: only descriptor set zero and the declared bindings.
            71 if operand(2)? == 34 && operand(3)? != 0 => {
                return Err("Unexpected descriptor set".into());
            }
            71 if operand(2)? == 33 => {
                let binding = operand(3)?;
                if binding >= 64 || bindings & (1 << binding) == 0 {
                    return Err(format!("Undeclared binding {binding}"));
                }
            }
            // Variables: UniformConstant, Input, Uniform, Output, Private, Function, PushConstant.
            59 if !matches!(operand(3)?, 0 | 1 | 2 | 3 | 6 | 7 | 9) => {
                return Err("Forbidden storage class".into());
            }
            // Image writes, atomics and barriers.
            99 | 224 | 225 | 227..=242 => return Err("Forbidden shader operation".into()),
            _ => (),
        }
        at += length;
    }
    if entries != 1 {
        return Err("Expected one shader entry point".into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn module(instructions: &[&[u32]]) -> Vec<u8> {
        let mut words = vec![0x0723_0203, 0x10000, 0, 10, 0];
        for instruction in instructions {
            words.push((instruction.len() as u32) << 16 | instruction[0]);
            words.extend(&instruction[1..]);
        }
        words.iter().flat_map(|w| w.to_le_bytes()).collect()
    }

    #[test]
    fn accepts_only_declared_resources() {
        let entry: &[u32] = &[15, 4, 1, 0x6e69_616d, 0];
        assert!(validate(&module(&[&[17, 1], entry, &[71, 2, 33, 3]]), 1 << 3).is_ok());
        for (bad, reason) in [
            (&[17u32, 5345][..], "capability"),
            (&[71, 2, 33, 4], "binding"),
            (&[71, 2, 34, 1], "set"),
            (&[59, 1, 2, 12], "storage"),
            (&[99, 1, 2, 3], "operation"),
            (&[10, 0], "extensions"),
        ] {
            let error = validate(&module(&[&[17, 1], entry, bad]), 1 << 3).unwrap_err();
            assert!(error.contains(reason), "{error}");
        }
        assert!(validate(&module(&[&[17, 1]]), 0).is_err());
        let mut truncated = module(&[entry]);
        truncated.extend(0x0004_0011u32.to_le_bytes());
        assert!(validate(&truncated, 0).is_err());
        assert!(validate(&[1, 2, 3], 0).is_err());
    }
}
