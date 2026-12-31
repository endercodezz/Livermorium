//! Mobs and other objects, rebuilt every frame.
use super::*;

impl Scene {
    /// Decode the quads the game drew and build one structure from them.
    /// # Safety
    /// As [record]. The slot is not in use by the GPU.
    pub(super) unsafe fn move_objects(
        &mut self,
        cmd: vk::CommandBuffer,
        frame: usize,
        batches: &[Batch],
        own: &[u8; OWN * 8],
    ) -> Result<()> {
        use vk::BufferUsageFlags as U;
        let faces: u32 = batches.iter().map(|b| b.faces).sum();
        if faces == 0 {
            return Ok(());
        }
        unsafe {
            self.prepare_indices()?;
            if self.frames[frame].objects.capacity < faces {
                let old = mem::take(&mut self.frames[frame].objects);
                self.drop_objects(old);
                let capacity = faces.next_power_of_two().clamp(1024, OBJECT_FACES);
                let geometry = [self.quads(capacity, true, 0)];
                let info = moving(&geometry);
                let mut sizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
                self.rt.get_acceleration_structure_build_sizes(
                    vk::AccelerationStructureBuildTypeKHR::DEVICE,
                    &info,
                    &[capacity * 2],
                    &mut sizes,
                );
                let body = (u64::from(capacity) * FACE).next_multiple_of(256);
                // Stored in the frame at once, so a failure halfway leaves nothing behind.
                let storage = self.buffer(
                    body + sizes.acceleration_structure_size,
                    U::ACCELERATION_STRUCTURE_STORAGE_KHR
                        | U::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR
                        | U::STORAGE_BUFFER,
                    false,
                )?;
                self.frames[frame].objects.storage = storage;
                self.frames[frame].objects.scratch = self.buffer(
                    sizes.build_scratch_size + self.alignment,
                    U::STORAGE_BUFFER,
                    false,
                )?;
                let handle = api(self.rt.create_acceleration_structure(
                    &vk::AccelerationStructureCreateInfoKHR::default()
                        .ty(vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL)
                        .buffer(storage.handle)
                        .offset(body)
                        .size(sizes.acceleration_structure_size),
                    None,
                ))?;
                let o = &mut self.frames[frame].objects;
                o.handle = handle;
                o.address = self.rt.get_acceleration_structure_device_address(
                    &vk::AccelerationStructureDeviceAddressInfoKHR::default()
                        .acceleration_structure(handle),
                );
                o.capacity = capacity;
            }
            self.barrier(cmd);
            self.dev
                .cmd_bind_pipeline(cmd, vk::PipelineBindPoint::COMPUTE, self.decode[1]);
            let mut views: HashMap<u64, vk::DescriptorSet> = HashMap::new();
            let mut target = self.frames[frame].objects.storage.address;
            for batch in batches {
                let set = match views.get(&batch.buffer) {
                    Some(set) => *set,
                    None => {
                        let set = self.source(frame, batch.buffer, vk::Format::R32_UINT)?;
                        views.insert(batch.buffer, set);
                        set
                    }
                };
                self.dev.cmd_bind_descriptor_sets(
                    cmd,
                    vk::PipelineBindPoint::COMPUTE,
                    self.pipeline_layouts[DECODE],
                    0,
                    &[set],
                    &[],
                );
                let mut push = [0; PUSH];
                push[..8].copy_from_slice(&target.to_ne_bytes());
                push[8..12].copy_from_slice(&batch.first.to_ne_bytes());
                push[12..16].copy_from_slice(&batch.stride.to_ne_bytes());
                push[16..20].copy_from_slice(&batch.faces.to_ne_bytes());
                push[20..24].copy_from_slice(&batch.parts.to_ne_bytes());
                push[24..28].copy_from_slice(&batch.kind.to_ne_bytes());
                push[32..].copy_from_slice(own);
                self.dev.cmd_push_constants(
                    cmd,
                    self.pipeline_layouts[DECODE],
                    vk::ShaderStageFlags::COMPUTE,
                    0,
                    &push,
                );
                self.dev.cmd_dispatch(cmd, batch.faces.div_ceil(64), 1, 1);
                target += u64::from(batch.faces) * FACE;
            }
            self.barrier(cmd);
            let o = &self.frames[frame].objects;
            let geometry = [self.quads(faces, true, o.storage.address)];
            let info = moving(&geometry)
                .dst_acceleration_structure(o.handle)
                .scratch_data(vk::DeviceOrHostAddressKHR {
                    device_address: o.scratch.address.next_multiple_of(self.alignment),
                });
            let range = [
                vk::AccelerationStructureBuildRangeInfoKHR::default().primitive_count(faces * 2)
            ];
            self.rt
                .cmd_build_acceleration_structures(cmd, &[info], &[&range]);
            self.frames[frame].objects.faces = faces;
        }
        Ok(())
    }

    pub(super) unsafe fn drop_objects(&self, objects: Objects) {
        unsafe {
            self.rt.destroy_acceleration_structure(objects.handle, None);
            self.free(objects.storage);
            self.free(objects.scratch);
        }
    }

    /// The same six indices for every face, shared by all structures.
    pub(super) unsafe fn prepare_indices(&mut self) -> Result<()> {
        if self.indices.size == 0 {
            self.indices = unsafe {
                self.buffer(
                    u64::from(MAX_FACES) * 24,
                    vk::BufferUsageFlags::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR,
                    true,
                )?
            };
        }
        if !self.indices_ready {
            let out = self.indices.mapped as *mut [u32; 6];
            for face in 0..MAX_FACES {
                unsafe {
                    out.add(face as usize)
                        .write([0, 1, 2, 2, 3, 0].map(|i| face * 5 + i));
                }
            }
            self.indices_ready = true;
        }
        Ok(())
    }
}

/// Rebuilt every frame, so building matters more than tracing.
fn moving<'a>(
    geometry: &'a [vk::AccelerationStructureGeometryKHR<'a>],
) -> vk::AccelerationStructureBuildGeometryInfoKHR<'a> {
    bottom_level(geometry).flags(vk::BuildAccelerationStructureFlagsKHR::PREFER_FAST_BUILD)
}
