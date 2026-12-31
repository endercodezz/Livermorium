//! Final gate for modules compiled from pack sources. Runs before any driver call.
use std::collections::{BTreeMap, HashMap};

/// Matrix, Shader, SampledBuffer, ImageQuery and DerivativeControl.
const CAPABILITIES: [u32; 5] = [0, 1, 46, 50, 51];

/// StorageImageExtendedFormats and StorageImageWriteWithoutFormat, for programs with storage images.
const IMAGE_CAPABILITIES: [u32; 2] = [49, 56];

/// More workgroup memory than common GPUs offer. The client compares the exact size with its device.
const SHARED_BYTES: u64 = 65536;

/// What the planner promised about a compute program: its workgroup and the bytes behind each storage binding.
pub struct Kernel {
    pub local: [u32; 3],
    pub buffers: BTreeMap<u32, u64>,
}

/// Lower bounds for the memory a declared type covers. Decorations precede types in every module.
#[derive(Default)]
struct Memory {
    bindings: HashMap<u32, u32>,
    strides: HashMap<u32, u64>,
    offsets: HashMap<(u32, u32), u64>,
    matrices: HashMap<(u32, u32), u64>,
    constants: HashMap<u32, u64>,
    sizes: HashMap<u32, u64>,
    /// Columns or rows, whichever is larger. Either can be the stride count.
    lanes: HashMap<u32, u64>,
    pointers: HashMap<u32, u32>,
    shared: u64,
}

impl Memory {
    fn size(&self, id: u32) -> Result<u64, String> {
        let size = self.sizes.get(&id).copied();
        size.ok_or_else(|| "Unsized compute memory".into())
    }

    fn read(&mut self, code: &[u32], kernel: &Kernel) -> Result<(), String> {
        let id = code.get(1).copied().unwrap_or(0);
        match *code {
            [_, _, 33, binding] if code[0] & 0xffff == 71 => {
                self.bindings.insert(id, binding);
            }
            [_, _, 6, stride] if code[0] & 0xffff == 71 => {
                self.strides.insert(id, stride.into());
            }
            [_, _, member, 35, offset] if code[0] & 0xffff == 72 => {
                self.offsets.insert((id, member), offset.into());
            }
            [_, _, member, 7, stride] if code[0] & 0xffff == 72 => {
                self.matrices.insert((id, member), stride.into());
            }
            _ => self.declare(code, id, kernel)?,
        }
        Ok(())
    }

    fn declare(&mut self, code: &[u32], id: u32, kernel: &Kernel) -> Result<(), String> {
        let size = match (code[0] & 0xffff, &code[1..]) {
            (20, _) => 4,
            (21 | 22, [_, bits, ..]) => u64::from(*bits).div_ceil(8),
            (23 | 24, [_, part, count]) => {
                let rows = self.lanes.get(part).copied().unwrap_or(0);
                self.lanes.insert(id, rows.max((*count).into()));
                self.size(*part)?.saturating_mul((*count).into())
            }
            (28, [_, part, count]) => {
                let count = self.constants.get(count).ok_or("Unsized compute array")?;
                let stride = self.strides.get(&id).copied();
                stride
                    .map_or_else(|| self.size(*part), Ok)?
                    .saturating_mul(*count)
            }
            // The shader reads the length of a trailing array from the bound range.
            (29, [_, part]) => self.size(*part)?,
            (30, [_, members @ ..]) => {
                let mut end = 0u64;
                for (i, member) in (0u32..).zip(members) {
                    let offset = self.offsets.get(&(id, i)).copied().unwrap_or(end);
                    let size = match self.matrices.get(&(id, i)) {
                        Some(stride) if self.lanes.contains_key(member) => {
                            stride.saturating_mul(self.lanes[member])
                        }
                        _ => self.size(*member)?,
                    };
                    end = end.max(offset.saturating_add(size));
                }
                end
            }
            (32, [_, _, target]) => {
                self.pointers.insert(id, *target);
                return Ok(());
            }
            (43, [_, constant, value, ..]) => {
                self.constants.insert(*constant, (*value).into());
                return Ok(());
            }
            (59, [pointer, variable, class @ (4 | 12), ..]) => {
                let target = self.pointers.get(pointer).ok_or("Untyped compute memory")?;
                let size = self.size(*target)?;
                if *class == 4 {
                    self.shared = self.shared.saturating_add(size);
                    if self.shared > SHARED_BYTES {
                        return Err(format!("Shared memory exceeds {SHARED_BYTES} bytes"));
                    }
                } else {
                    let bound = self.bindings.get(variable);
                    let bytes = bound.and_then(|b| kernel.buffers.get(b));
                    let bytes = bytes.ok_or("Undeclared storage buffer")?;
                    if size > *bytes {
                        return Err(format!(
                            "Storage block needs {size} bytes, buffer has {bytes}"
                        ));
                    }
                }
                return Ok(());
            }
            _ => return Ok(()),
        };
        self.sizes.insert(id, size);
        Ok(())
    }
}

/// Check structure, capabilities and resources. "bindings" is a mask of allowed bindings in set 0.
pub fn validate(bytes: &[u8], bindings: u64) -> Result<(), String> {
    check(bytes, bindings, None, None).map(|_| ())
}

/// Like [validate], for one compute entry point that may write images and storage buffers.
/// Returns the bytes of workgroup memory it needs.
pub fn compute(bytes: &[u8], bindings: u64, kernel: &Kernel) -> Result<u64, String> {
    check(bytes, bindings, Some(kernel), None)
}

/// Graphics programs share the compute buffer bounds but have a different execution model.
pub fn raster(
    bytes: &[u8],
    bindings: u64,
    model: u32,
    buffers: BTreeMap<u32, u64>,
) -> Result<(), String> {
    if !matches!(model, 0 | 3 | 4) {
        return Err("Invalid raster stage".into());
    }
    check(
        bytes,
        bindings,
        Some(&Kernel {
            local: [0; 3],
            buffers,
        }),
        Some(model),
    )
    .map(|_| ())
}

fn check(
    bytes: &[u8],
    bindings: u64,
    kernel: Option<&Kernel>,
    model: Option<u32>,
) -> Result<u64, String> {
    let local = kernel.filter(|_| model.is_none()).map(|k| k.local);
    let geometry = model == Some(3);
    let mut modes = 0u8;
    // Raster programs only get the bindings of the pack's own images, see images.rs.
    let slots = if local.is_some() {
        0xffff << 32
    } else {
        0xff << 40
    };
    let images = bindings & slots != 0;
    let mut memory = Memory::default();
    let mut sizes = 0;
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
        if let Some(kernel) = kernel {
            memory.read(instruction, kernel)?;
        }
        match opcode {
            17 if geometry && operand(1)? == 2 => (),
            16 if geometry => {
                modes |= match operand(2)? {
                    0 if operand(3)? == 1 => 0,
                    22 => 1,
                    29 => 2,
                    26 if (1..=12).contains(&operand(3)?) => 4,
                    _ => return Err("Invalid geometry mode".into()),
                };
            }
            17 if images && IMAGE_CAPABILITIES.contains(&operand(1)?) => (),
            17 if !CAPABILITIES.contains(&operand(1)?) => {
                return Err(format!("Forbidden shader capability {}", operand(1)?));
            }
            10 => return Err("SPIR-V extensions are not allowed".into()),
            15 => {
                if local.is_some() && operand(1)? != 5 {
                    return Err("Expected compute entry point".into());
                }
                if let Some(stage) = model
                    && operand(1)? != stage
                {
                    return Err("Wrong raster stage".into());
                }
                entries += 1;
            }
            16 if local.is_some() && operand(2)? == 17 => {
                if Some([operand(3)?, operand(4)?, operand(5)?]) != local {
                    return Err("Unexpected workgroup dimensions".into());
                }
                sizes += 1;
            }
            59 if kernel.is_some() && operand(3)? == 12 => (),
            59 if local.is_some() && operand(3)? == 4 => (),
            59 if local.is_some() && operand(3)? == 9 => {
                return Err("Compute push constants are not allowed".into());
            }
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
            99 if images => (),
            229..=242
                if model.is_some() && (images || kernel.is_some_and(|k| !k.buffers.is_empty())) => {
            }
            // Image writes, atomics and barriers.
            99 | 224 | 225 | 227..=242 if local.is_none() => {
                return Err("Forbidden shader operation".into());
            }
            _ => (),
        }
        at += length;
    }
    if local.is_some() && sizes != 1 {
        return Err("Expected one local size".into());
    }
    if geometry && modes != 7 {
        return Err("Incomplete geometry modes".into());
    }
    if entries != 1 {
        return Err("Expected one shader entry point".into());
    }
    Ok(memory.shared)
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
        // Writing images takes a declared storage image.
        let write = module(&[&[17, 1], &[17, 56], entry, &[99, 1, 2, 3]]);
        assert!(validate(&write, 1 << 40).is_ok());
        assert!(validate(&write, 1 << 3).is_err());
        assert!(validate(&module(&[&[17, 1]]), 0).is_err());
        let mut truncated = module(&[entry]);
        truncated.extend(0x0004_0011u32.to_le_bytes());
        assert!(validate(&truncated, 0).is_err());
        assert!(validate(&[1, 2, 3], 0).is_err());
    }

    #[test]
    fn limits_shadow_geometry_to_one_triangle_invocation() {
        let run = |vertices, model, count| {
            let code = module(&[
                &[17, 2],
                &[15, 3, 1, 0x6e69_616d, 0],
                &[16, 1, 22],
                &[16, 1, 29],
                &[16, 1, 26, vertices],
                &[16, 1, 0, count],
            ]);
            raster(&code, 0, model, BTreeMap::new())
        };
        assert!(run(6, 3, 1).is_ok());
        assert!(run(13, 3, 1).is_err());
        assert!(run(6, 4, 1).is_err());
        assert!(run(6, 3, 2).is_err());
    }

    #[test]
    fn bounds_compute_memory_and_workgroups() {
        // struct { uint head; uint tail[count]; } at binding 48 and a shared uint[words].
        let run = |count: u32, words: u32, bytes: u64, extra: &[u32]| {
            let code = module(&[
                &[17, 1],
                &[15, 5, 1, 0x6e69_616d, 0],
                &[16, 1, 17, 8, 8, 1],
                &[71, 20, 33, 48],
                &[71, 12, 6, 4],
                &[72, 13, 0, 35, 0],
                &[72, 13, 1, 35, 4],
                &[21, 10, 32, 0],
                &[43, 10, 11, count],
                &[28, 12, 10, 11],
                &[30, 13, 10, 12],
                &[32, 14, 12, 13],
                &[59, 14, 20, 12],
                &[43, 10, 15, words],
                &[28, 16, 10, 15],
                &[32, 17, 4, 16],
                &[59, 17, 21, 4],
                extra,
            ]);
            let kernel = Kernel {
                local: [8, 8, 1],
                buffers: BTreeMap::from([(48, bytes)]),
            };
            compute(&code, 1 << 48, &kernel)
        };
        let none: &[u32] = &[224, 1, 2, 3];
        assert_eq!(run(63, 4096, 256, none), Ok(16384));
        for (result, reason) in [
            (run(64, 1, 256, none), "needs 260 bytes"),
            (run(u32::MAX, 1, 256, none), "Storage block"),
            (run(1, 16385, 256, none), "Shared memory"),
            (run(1, 1, 256, &[16, 1, 17, 8, 8, 1]), "local size"),
            (run(1, 1, 256, &[16, 1, 17, 9, 8, 1]), "workgroup"),
            (run(1, 1, 256, &[59, 14, 22, 12]), "Undeclared storage"),
            (run(1, 1, 256, &[59, 14, 22, 9]), "push constants"),
            (run(1, 1, 256, &[71, 22, 33, 49]), "binding 49"),
            (run(1, 1, 256, &[17, 5345]), "capability"),
        ] {
            let error = result.unwrap_err();
            assert!(error.contains(reason), "{error}");
        }
        let fragment = module(&[&[17, 1], &[15, 4, 1, 0x6e69_616d, 0]]);
        let kernel = Kernel {
            local: [1; 3],
            buffers: BTreeMap::new(),
        };
        assert!(compute(&fragment, 0, &kernel).is_err());
    }
}
