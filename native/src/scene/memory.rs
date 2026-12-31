//! Buffers and structures of the scene.
use super::*;

/// First-fit ranges inside one buffer, sorted by offset.
#[derive(Debug, PartialEq)]
pub(super) struct Ranges(pub(super) Vec<(u64, u64)>);

impl Ranges {
    pub(super) fn take(&mut self, size: u64) -> Option<u64> {
        let i = self.0.iter().position(|r| r.1 >= size)?;
        let (offset, free) = self.0[i];
        if free == size {
            self.0.remove(i);
        } else {
            self.0[i] = (offset + size, free - size);
        }
        Some(offset)
    }

    pub(super) fn give(&mut self, offset: u64, size: u64) {
        let i = self.0.partition_point(|r| r.0 < offset);
        self.0.insert(i, (offset, size));
        if i + 1 < self.0.len() && offset + size == self.0[i + 1].0 {
            self.0[i].1 += self.0[i + 1].1;
            self.0.remove(i + 1);
        }
        if i > 0 && self.0[i - 1].0 + self.0[i - 1].1 == offset {
            self.0[i - 1].1 += self.0[i].1;
            self.0.remove(i);
        }
    }
}

impl Scene {
    pub(super) unsafe fn buffer(
        &self,
        size: u64,
        usage: vk::BufferUsageFlags,
        host: bool,
    ) -> Result<Buffer> {
        use vk::MemoryPropertyFlags as M;
        let flags = if host {
            M::HOST_VISIBLE | M::HOST_COHERENT
        } else {
            M::DEVICE_LOCAL
        };
        let mut b = Buffer {
            size,
            ..Default::default()
        };
        let result = (|| unsafe {
            let d = &self.dev;
            let info = vk::BufferCreateInfo::default()
                .size(size)
                .usage(usage | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS);
            b.handle = api(d.create_buffer(&info, None))?;
            let req = d.get_buffer_memory_requirements(b.handle);
            let find = |flags: M| {
                (0..self.memory.memory_type_count).find(|&i| {
                    req.memory_type_bits & (1 << i) != 0
                        && self.memory.memory_types[i as usize]
                            .property_flags
                            .contains(flags)
                })
            };
            // Shaders read host buffers at random, which is slow across the bus.
            let index = find(flags | M::DEVICE_LOCAL)
                .or_else(|| find(flags))
                .ok_or("No suitable memory for the ray scene")?;
            let mut address = vk::MemoryAllocateFlagsInfo::default()
                .flags(vk::MemoryAllocateFlags::DEVICE_ADDRESS);
            let alloc = vk::MemoryAllocateInfo::default()
                .allocation_size(req.size)
                .memory_type_index(index)
                .push_next(&mut address);
            b.memory = api(d.allocate_memory(&alloc, None))?;
            api(d.bind_buffer_memory(b.handle, b.memory, 0))?;
            b.address = d.get_buffer_device_address(
                &vk::BufferDeviceAddressInfo::default().buffer(b.handle),
            );
            if host {
                b.mapped =
                    api(d.map_memory(b.memory, 0, vk::WHOLE_SIZE, vk::MemoryMapFlags::empty()))?
                        as usize;
            }
            Ok(())
        })();
        if let Err(e) = result {
            unsafe { self.free(b) };
            return Err(e);
        }
        Ok(b)
    }

    pub(super) unsafe fn free(&self, b: Buffer) {
        unsafe {
            self.dev.destroy_buffer(b.handle, None);
            self.dev.free_memory(b.memory, None);
        }
    }

    /// A range for one mesh, or None when the budget is spent.
    pub(super) unsafe fn allocate(&mut self, size: u64) -> Result<Option<(usize, u64)>> {
        use vk::BufferUsageFlags as U;
        for (i, block) in self.blocks.iter_mut().enumerate() {
            if let Some(offset) = block.free.take(size) {
                return Ok(Some((i, offset)));
            }
        }
        let bytes = BLOCK.max(size);
        if self.blocks.iter().map(|b| b.buffer.size).sum::<u64>() + bytes > BUDGET {
            return Ok(None);
        }
        let usage = U::ACCELERATION_STRUCTURE_STORAGE_KHR
            | U::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR
            | U::STORAGE_BUFFER;
        let buffer = unsafe { self.buffer(bytes, usage, false)? };
        let mut free = Ranges(vec![(0, bytes)]);
        let offset = free.take(size).ok_or("Ray scene block too small")?;
        self.blocks.push(Block { buffer, free });
        Ok(Some((self.blocks.len() - 1, offset)))
    }

    pub(super) unsafe fn drop_mesh(&mut self, mesh: Mesh) {
        unsafe {
            self.rt.destroy_acceleration_structure(mesh.handle, None);
        }
        self.blocks[mesh.block].free.give(mesh.offset, mesh.size);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges_split_and_merge() {
        let mut free = Ranges(vec![(0, 1024)]);
        let taken = [256, 256, 512].map(|n| free.take(n).unwrap());
        assert_eq!(taken, [0, 256, 512]);
        assert_eq!(free.take(1), None);
        free.give(0, 256);
        free.give(512, 512);
        assert_eq!(free.0, [(0, 256), (512, 512)]);
        free.give(256, 256);
        assert_eq!(free, Ranges(vec![(0, 1024)]));
    }
}
