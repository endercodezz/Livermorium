//! Decodes sections, builds their structures and puts the frame together.
use super::*;

impl Scene {
    /// Record decoding, builds and the scene of this frame. Returns the frame slot.
    /// The slot stays busy until [retire], also when recording stops halfway.
    /// # Safety
    /// Render thread, outside render passes. Every handle lives until the game retires this submission.
    pub unsafe fn record(
        &mut self,
        rows: &[[i64; ROW]],
        offset: [f32; 3],
        block: &[u8; FRAME],
        lights: &[[f32; LIGHT]],
        objects: (&[[i64; OBJECT]], &[i64], [u8; OWN * 8]),
        commands: u64,
    ) -> (Option<usize>, Result<()>) {
        let mut rows: Vec<Row> = rows.iter().filter_map(Row::parse).collect();
        let count = (rows.len() as u64 + 1).min(self.max_instances) as u32;
        let frame = match unsafe { self.slot(count) } {
            Ok(frame) => frame,
            Err(e) => return (None, Err(e)),
        };
        let f = &mut self.frames[frame];
        f.busy = true;
        f.skins = objects
            .1
            .iter()
            .take(SKINS)
            .map(|v| vk::ImageView::from_raw(*v as u64))
            .collect();
        let result = unsafe {
            self.move_objects(
                vk::CommandBuffer::from_raw(commands),
                frame,
                &fit(objects.0),
                &objects.2,
            )
            .and_then(|()| self.fill(frame, &mut rows, offset, block, lights, commands))
        };
        (Some(frame), result)
    }

    pub(super) unsafe fn fill(
        &mut self,
        frame: usize,
        rows: &mut [Row],
        offset: [f32; 3],
        block: &[u8; FRAME],
        lights: &[[f32; LIGHT]],
        commands: u64,
    ) -> Result<()> {
        use vk::BufferUsageFlags as U;
        let cmd = vk::CommandBuffer::from_raw(commands);
        unsafe {
            self.barrier(cmd);
            if self.scratch.size == 0 {
                self.scratch = self.buffer(SCRATCH + self.alignment, U::STORAGE_BUFFER, false)?;
            }
            self.prepare_indices()?;
            // Sections that left the area or were rebuilt. Earlier frames may still trace them,
            // but those were submitted before this one and retire first.
            let live: HashSet<i64> = rows.iter().map(|r| r.id).collect();
            let gone: Vec<i64> = self
                .meshes
                .keys()
                .copied()
                .filter(|id| !live.contains(id))
                .collect();
            for id in gone {
                if let Some(mesh) = self.meshes.remove(&id) {
                    self.frames[frame].retired.push(mesh);
                }
            }
            let chosen = choose(rows, |id| self.meshes.contains_key(&id));
            self.build(cmd, frame, &chosen)?;
            self.top(cmd, frame, rows, offset)?;
            let host = self.frames[frame].host;
            ptr::copy_nonoverlapping(block.as_ptr(), host.mapped as *mut u8, FRAME);
            if self.lights != lights {
                self.lights = lights.to_vec();
                self.grid = grid(lights);
            }
            let at = host.mapped + 512;
            ptr::copy_nonoverlapping(self.lights.as_ptr(), at as *mut _, self.lights.len());
            let at = at + MAX_LIGHTS * LIGHT * 4;
            ptr::copy_nonoverlapping(self.grid.as_ptr(), at as *mut u32, self.grid.len());
        }
        Ok(())
    }

    pub(super) unsafe fn build(
        &mut self,
        cmd: vk::CommandBuffer,
        frame: usize,
        chosen: &[Row],
    ) -> Result<()> {
        let mut views: HashMap<u64, vk::DescriptorSet> = HashMap::new();
        let mut made: Vec<(Row, u64)> = Vec::new();
        unsafe {
            for row in chosen {
                let geometry = [self.triangles(row, 0)];
                let info = bottom_level(&geometry);
                let mut sizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
                self.rt.get_acceleration_structure_build_sizes(
                    vk::AccelerationStructureBuildTypeKHR::DEVICE,
                    &info,
                    &[row.faces * 2],
                    &mut sizes,
                );
                if sizes.build_scratch_size > SCRATCH {
                    continue;
                }
                let body = sizes.acceleration_structure_size.next_multiple_of(256);
                let size = (body + u64::from(row.faces) * FACE).next_multiple_of(256);
                let Some((index, at)) = self.allocate(size)? else {
                    break;
                };
                let buffer = self.blocks[index].buffer;
                let handle = match self.rt.create_acceleration_structure(
                    &vk::AccelerationStructureCreateInfoKHR::default()
                        .ty(vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL)
                        .buffer(buffer.handle)
                        .offset(at)
                        .size(sizes.acceleration_structure_size),
                    None,
                ) {
                    Ok(handle) => handle,
                    Err(e) => {
                        self.blocks[index].free.give(at, size);
                        return api(Err(e));
                    }
                };
                let address = self.rt.get_acceleration_structure_device_address(
                    &vk::AccelerationStructureDeviceAddressInfoKHR::default()
                        .acceleration_structure(handle),
                );
                let vertices = buffer.address + at + body;
                self.meshes.insert(
                    row.id,
                    Mesh {
                        block: index,
                        offset: at,
                        size,
                        handle,
                        address,
                        vertices,
                    },
                );
                made.push((*row, sizes.build_scratch_size));
            }
            if made.is_empty() {
                return Ok(());
            }
            self.dev
                .cmd_bind_pipeline(cmd, vk::PipelineBindPoint::COMPUTE, self.decode[0]);
            for (row, _) in &made {
                let set = match views.get(&row.buffer) {
                    Some(set) => *set,
                    None => {
                        let set = self.source(frame, row.buffer, vk::Format::R32G32B32A32_UINT)?;
                        views.insert(row.buffer, set);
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
                let target = self.meshes[&row.id].vertices;
                let mut push = [0; PUSH];
                push[..8].copy_from_slice(&target.to_ne_bytes());
                push[8..16].copy_from_slice(&self.table.address.to_ne_bytes());
                push[16..20].copy_from_slice(&row.start.to_ne_bytes());
                push[20..24].copy_from_slice(&row.models.to_ne_bytes());
                push[24..28].copy_from_slice(&row.faces.to_ne_bytes());
                push[28..32].copy_from_slice(&self.states.to_ne_bytes());
                self.dev.cmd_push_constants(
                    cmd,
                    self.pipeline_layouts[DECODE],
                    vk::ShaderStageFlags::COMPUTE,
                    0,
                    &push,
                );
                self.dev.cmd_dispatch(cmd, row.faces.div_ceil(64), 1, 1);
            }
            self.barrier(cmd);
            let base = self.scratch.address.next_multiple_of(self.alignment);
            let mut used = 0;
            for (row, bytes) in &made {
                if used + bytes > SCRATCH {
                    self.barrier(cmd);
                    used = 0;
                }
                let mesh = &self.meshes[&row.id];
                let geometry = [self.triangles(row, mesh.vertices)];
                let info = bottom_level(&geometry)
                    .dst_acceleration_structure(mesh.handle)
                    .scratch_data(vk::DeviceOrHostAddressKHR {
                        device_address: base + used,
                    });
                let range = [vk::AccelerationStructureBuildRangeInfoKHR::default()
                    .primitive_count(row.faces * 2)];
                self.rt
                    .cmd_build_acceleration_structures(cmd, &[info], &[&range]);
                used = (used + bytes).next_multiple_of(self.alignment);
            }
            self.barrier(cmd);
        }
        Ok(())
    }

    /// Descriptor set that reads one of the game's face buffers.
    pub(super) unsafe fn source(
        &mut self,
        frame: usize,
        buffer: u64,
        format: vk::Format,
    ) -> Result<vk::DescriptorSet> {
        if self.frames[frame].views.len() >= 64 {
            return Err("Too many terrain buffers".into());
        }
        unsafe {
            let view = api(self.dev.create_buffer_view(
                &vk::BufferViewCreateInfo::default()
                    .buffer(vk::Buffer::from_raw(buffer))
                    .format(format)
                    .range(vk::WHOLE_SIZE),
                None,
            ))?;
            self.frames[frame].views.push(view);
            let set = self.set(frame, DECODE)?;
            let views = [view];
            self.dev.update_descriptor_sets(
                &[vk::WriteDescriptorSet::default()
                    .dst_set(set)
                    .descriptor_type(vk::DescriptorType::UNIFORM_TEXEL_BUFFER)
                    .texel_buffer_view(&views)],
                &[],
            );
            Ok(set)
        }
    }

    pub(super) unsafe fn top(
        &mut self,
        cmd: vk::CommandBuffer,
        frame: usize,
        rows: &[Row],
        offset: [f32; 3],
    ) -> Result<()> {
        let f = &self.frames[frame];
        let instances = (f.host.mapped + HEAD) as *mut vk::AccelerationStructureInstanceKHR;
        let addresses = (f.host.mapped + HEAD + f.capacity as usize * 64) as *mut u64;
        let mut count = 0;
        // Objects first, so that a full scene drops distant terrain instead.
        let moving = (f.objects.faces > 0).then_some((
            [0.0; 3],
            f.objects.address,
            f.objects.storage.address,
        ));
        let sections = rows.iter().filter_map(|row| {
            let mesh = self.meshes.get(&row.id)?;
            let at = [0, 1, 2].map(|i| row.origin[i] as f32 + offset[i]);
            Some((at, mesh.address, mesh.vertices))
        });
        let limit = u64::from(f.capacity).min(self.max_instances) as usize;
        for (at, structure, vertices) in moving.into_iter().chain(sections).take(limit) {
            unsafe {
                instances
                    .add(count as usize)
                    .write(vk::AccelerationStructureInstanceKHR {
                        transform: vk::TransformMatrixKHR {
                            matrix: [1., 0., 0., at[0], 0., 1., 0., at[1], 0., 0., 1., at[2]],
                        },
                        instance_custom_index_and_mask: vk::Packed24_8::new(count, 0xff),
                        instance_shader_binding_table_record_offset_and_flags: vk::Packed24_8::new(
                            0, 0,
                        ),
                        acceleration_structure_reference: vk::AccelerationStructureReferenceKHR {
                            device_handle: structure,
                        },
                    });
                addresses.add(count as usize).write(vertices);
            }
            count += 1;
        }
        let geometry = [instances_at(f.host.address + HEAD as u64)];
        let info = top_level(&geometry)
            .dst_acceleration_structure(f.top)
            .scratch_data(vk::DeviceOrHostAddressKHR {
                device_address: f.scratch.address.next_multiple_of(self.alignment),
            });
        let range = [vk::AccelerationStructureBuildRangeInfoKHR::default().primitive_count(count)];
        unsafe {
            self.rt
                .cmd_build_acceleration_structures(cmd, &[info], &[&range]);
            self.barrier(cmd);
        }
        Ok(())
    }

    pub(super) fn triangles(
        &self,
        row: &Row,
        vertices: u64,
    ) -> vk::AccelerationStructureGeometryKHR<'static> {
        self.quads(row.faces, row.cutout, vertices)
    }

    pub(super) fn quads(
        &self,
        faces: u32,
        cutout: bool,
        vertices: u64,
    ) -> vk::AccelerationStructureGeometryKHR<'static> {
        let triangles = vk::AccelerationStructureGeometryTrianglesDataKHR::default()
            .vertex_format(vk::Format::R32G32B32_SFLOAT)
            .vertex_stride(VERTEX)
            .max_vertex(faces * 5 - 1)
            .vertex_data(vk::DeviceOrHostAddressConstKHR {
                device_address: vertices,
            })
            .index_type(vk::IndexType::UINT32)
            .index_data(vk::DeviceOrHostAddressConstKHR {
                device_address: self.indices.address,
            });
        vk::AccelerationStructureGeometryKHR::default()
            .geometry_type(vk::GeometryTypeKHR::TRIANGLES)
            .flags(if cutout {
                vk::GeometryFlagsKHR::NO_DUPLICATE_ANY_HIT_INVOCATION
            } else {
                vk::GeometryFlagsKHR::OPAQUE
            })
            .geometry(vk::AccelerationStructureGeometryDataKHR { triangles })
    }

    pub(super) unsafe fn barrier(&self, cmd: vk::CommandBuffer) {
        use vk::AccessFlags as A;
        // The same full barrier the client uses around pack compute programs.
        unsafe {
            self.dev.cmd_pipeline_barrier(
                cmd,
                vk::PipelineStageFlags::ALL_COMMANDS,
                vk::PipelineStageFlags::ALL_COMMANDS,
                vk::DependencyFlags::empty(),
                &[vk::MemoryBarrier::default()
                    .src_access_mask(A::MEMORY_WRITE)
                    .dst_access_mask(A::MEMORY_READ | A::MEMORY_WRITE)],
                &[],
                &[],
            );
        }
    }

    /// A frame slot no submission uses, with room for the given instances.
    pub(super) unsafe fn slot(&mut self, instances: u32) -> Result<usize> {
        use vk::BufferUsageFlags as U;
        use vk::DescriptorType as T;
        let index = match self.frames.iter().position(|f| !f.busy) {
            Some(i) => i,
            None if self.frames.len() >= 8 => return Err("Too many ray frames in flight".into()),
            None => {
                self.frames.push(Frame::default());
                self.frames.len() - 1
            }
        };
        unsafe {
            if self.frames[index].pool == vk::DescriptorPool::null() {
                let sizes = [
                    (T::UNIFORM_TEXEL_BUFFER, 64),
                    (T::UNIFORM_BUFFER, MAX_PASSES as u32),
                    (
                        T::COMBINED_IMAGE_SAMPLER,
                        (MAX_PASSES * (SAMPLED + SKINS)) as u32,
                    ),
                    (T::STORAGE_IMAGE, (MAX_PASSES * STORED) as u32),
                    (T::ACCELERATION_STRUCTURE_KHR, MAX_PASSES as u32),
                    (T::STORAGE_BUFFER, 2 * MAX_PASSES as u32),
                ]
                .map(|(ty, descriptor_count)| vk::DescriptorPoolSize {
                    ty,
                    descriptor_count,
                });
                self.frames[index].pool = api(self.dev.create_descriptor_pool(
                    &vk::DescriptorPoolCreateInfo::default()
                        .max_sets(64 + MAX_PASSES as u32)
                        .pool_sizes(&sizes),
                    None,
                ))?;
            } else {
                api(self.dev.reset_descriptor_pool(
                    self.frames[index].pool,
                    vk::DescriptorPoolResetFlags::empty(),
                ))?;
            }
            if self.frames[index].capacity < instances.max(1) {
                let capacity = instances.max(256).next_power_of_two();
                let old = mem::take(&mut self.frames[index]);
                self.rt.destroy_acceleration_structure(old.top, None);
                for b in [old.host, old.storage, old.scratch] {
                    self.free(b);
                }
                self.frames[index].pool = old.pool;
                self.frames[index].objects = old.objects;
                let host = self.buffer(
                    HEAD as u64 + u64::from(capacity) * 72,
                    U::UNIFORM_BUFFER
                        | U::STORAGE_BUFFER
                        | U::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR,
                    true,
                )?;
                self.frames[index].host = host;
                let geometry = [instances_at(0)];
                let info = top_level(&geometry);
                let mut sizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
                self.rt.get_acceleration_structure_build_sizes(
                    vk::AccelerationStructureBuildTypeKHR::DEVICE,
                    &info,
                    &[capacity],
                    &mut sizes,
                );
                let storage = self.buffer(
                    sizes.acceleration_structure_size,
                    U::ACCELERATION_STRUCTURE_STORAGE_KHR,
                    false,
                )?;
                self.frames[index].storage = storage;
                self.frames[index].scratch = self.buffer(
                    sizes.build_scratch_size + self.alignment,
                    U::STORAGE_BUFFER,
                    false,
                )?;
                self.frames[index].top = api(self.rt.create_acceleration_structure(
                    &vk::AccelerationStructureCreateInfoKHR::default()
                        .ty(vk::AccelerationStructureTypeKHR::TOP_LEVEL)
                        .buffer(storage.handle)
                        .size(sizes.acceleration_structure_size),
                    None,
                ))?;
                self.frames[index].capacity = capacity;
            }
        }
        Ok(index)
    }
}

pub(super) fn instances_at(address: u64) -> vk::AccelerationStructureGeometryKHR<'static> {
    let instances = vk::AccelerationStructureGeometryInstancesDataKHR::default().data(
        vk::DeviceOrHostAddressConstKHR {
            device_address: address,
        },
    );
    vk::AccelerationStructureGeometryKHR::default()
        .geometry_type(vk::GeometryTypeKHR::INSTANCES)
        .geometry(vk::AccelerationStructureGeometryDataKHR { instances })
}

pub(super) fn top_level<'a>(
    geometry: &'a [vk::AccelerationStructureGeometryKHR<'a>],
) -> vk::AccelerationStructureBuildGeometryInfoKHR<'a> {
    vk::AccelerationStructureBuildGeometryInfoKHR::default()
        .ty(vk::AccelerationStructureTypeKHR::TOP_LEVEL)
        .mode(vk::BuildAccelerationStructureModeKHR::BUILD)
        .flags(vk::BuildAccelerationStructureFlagsKHR::PREFER_FAST_TRACE)
        .geometries(geometry)
}

pub(super) fn bottom_level<'a>(
    geometry: &'a [vk::AccelerationStructureGeometryKHR<'a>],
) -> vk::AccelerationStructureBuildGeometryInfoKHR<'a> {
    top_level(geometry).ty(vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL)
}
