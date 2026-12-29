//! One-shot, render-thread-only diagnostic. RenderPearl owns the instance, device
//! and queue. This call owns its command pool and every object recorded into it.
use ash::{
    khr::acceleration_structure,
    vk::{self, Handle},
};
use std::{mem, ptr};

type Result<T> = std::result::Result<T, String>;
fn api<T>(r: std::result::Result<T, vk::Result>) -> Result<T> {
    r.map_err(|e| format!("Ray Query Vulkan error {}", e.as_raw()))
}

#[derive(Clone, Copy)]
struct Buffer {
    handle: vk::Buffer,
    memory: vk::DeviceMemory,
    address: u64,
    allocated: u64,
}

#[derive(Default, Clone, Copy)]
pub struct Metrics {
    blas: u64,
    tlas: u64,
    scratch: u64,
    build_ns: Option<[i64; 2]>,
}

impl Metrics {
    // Fixed JNI output. Bytes include allocation padding. Negative times mean unavailable.
    pub fn values(&self) -> [i64; 5] {
        let [blas_ns, tlas_ns] = self.build_ns.unwrap_or([-1; 2]);
        [
            self.blas as i64,
            self.tlas as i64,
            self.scratch as i64,
            blas_ns,
            tlas_ns,
        ]
    }
}

fn build_times(ticks: [u64; 3], bits: u32, period: f32) -> Option<[i64; 2]> {
    if !(1..=64).contains(&bits) || !period.is_finite() || period <= 0.0 {
        return None;
    }
    // Timestamps can wrap at the queue family's valid bit count.
    let mask = u64::MAX >> (64 - bits);
    Some([0, 1].map(|i| {
        let delta = ticks[i + 1].wrapping_sub(ticks[i]) & mask;
        (delta as f64 * f64::from(period)).round() as i64
    }))
}

struct Probe {
    metrics: Metrics,
    queries: Option<vk::QueryPool>,
    timestamp_bits: u32,
    timestamp_period: f32,
    dev: ash::Device,
    rt: acceleration_structure::Device,
    memory: vk::PhysicalDeviceMemoryProperties,
    alignment: u64,
    buffers: Vec<Buffer>,
    structures: Vec<vk::AccelerationStructureKHR>,
    pool: vk::CommandPool,
    descriptors: vk::DescriptorPool,
    layout: vk::DescriptorSetLayout,
    pipeline_layout: vk::PipelineLayout,
    pipeline: vk::Pipeline,
    shader: vk::ShaderModule,
    fence: vk::Fence,
}

impl Drop for Probe {
    fn drop(&mut self) {
        // Only reached before submission or after the fence (including device loss).
        // Null handles cover partially constructed probes on all early exits.
        unsafe {
            let d = &self.dev;
            d.destroy_fence(self.fence, None);
            d.destroy_command_pool(self.pool, None);
            if let Some(pool) = self.queries {
                d.destroy_query_pool(pool, None);
            }
            d.destroy_pipeline(self.pipeline, None);
            d.destroy_shader_module(self.shader, None);
            d.destroy_pipeline_layout(self.pipeline_layout, None);
            d.destroy_descriptor_pool(self.descriptors, None);
            d.destroy_descriptor_set_layout(self.layout, None);
            for &s in self.structures.iter().rev() {
                self.rt.destroy_acceleration_structure(s, None);
            }
            for b in &self.buffers {
                d.destroy_buffer(b.handle, None);
                d.free_memory(b.memory, None);
            }
        }
    }
}

fn aligned(address: u64, alignment: u64) -> Result<u64> {
    if address == 0 || !alignment.is_power_of_two() {
        return Err("Invalid ray buffer address or alignment".into());
    }
    address
        .checked_next_multiple_of(alignment)
        .ok_or_else(|| "Ray buffer overflow".into())
}

impl Probe {
    fn buffer(&mut self, size: u64, usage: vk::BufferUsageFlags, host: bool) -> Result<Buffer> {
        use vk::BufferUsageFlags as U;
        use vk::MemoryPropertyFlags as M;
        let flags = if host {
            M::HOST_VISIBLE | M::HOST_COHERENT
        } else {
            M::DEVICE_LOCAL
        };
        let info = vk::BufferCreateInfo::default()
            .size(size)
            .usage(usage | U::SHADER_DEVICE_ADDRESS);
        // All allocations are private to the diagnostic and tracked before the next fallible call.
        unsafe {
            let d = &self.dev;
            let handle = api(d.create_buffer(&info, None))?;
            self.buffers.push(Buffer {
                handle,
                memory: vk::DeviceMemory::null(),
                address: 0,
                allocated: 0,
            });
            let b = self.buffers.last_mut().unwrap();
            let req = d.get_buffer_memory_requirements(handle);
            let index = (0..self.memory.memory_type_count)
                .find(|&i| {
                    req.memory_type_bits & (1 << i) != 0
                        && self.memory.memory_types[i as usize]
                            .property_flags
                            .contains(flags)
                })
                .ok_or("No suitable memory for ray probe")?;
            let mut addr = vk::MemoryAllocateFlagsInfo::default()
                .flags(vk::MemoryAllocateFlags::DEVICE_ADDRESS);
            let alloc = vk::MemoryAllocateInfo::default()
                .allocation_size(req.size)
                .memory_type_index(index)
                .push_next(&mut addr);
            b.memory = api(d.allocate_memory(&alloc, None))?;
            b.allocated = alloc.allocation_size;
            api(d.bind_buffer_memory(handle, b.memory, 0))?;
            b.address =
                d.get_buffer_device_address(&vk::BufferDeviceAddressInfo::default().buffer(handle));
            if b.address == 0 {
                return Err("Missing buffer address".into());
            }
            Ok(*b)
        }
    }

    fn input<T: Copy>(&mut self, data: &[T], alignment: u64) -> Result<u64> {
        let bytes = mem::size_of_val(data) as u64;
        let b = self.buffer(
            bytes + alignment - 1,
            vk::BufferUsageFlags::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR,
            true,
        )?;
        let address = aligned(b.address, alignment)?;
        // Both callers supply fully initialized, tightly packed Vulkan input records.
        unsafe {
            let mapped =
                api(self
                    .dev
                    .map_memory(b.memory, 0, vk::WHOLE_SIZE, vk::MemoryMapFlags::empty()))?;
            ptr::copy_nonoverlapping(
                data.as_ptr().cast::<u8>(),
                mapped.cast::<u8>().add((address - b.address) as usize),
                bytes as usize,
            );
            self.dev.unmap_memory(b.memory);
        }
        Ok(address)
    }

    fn build(
        &mut self,
        cmd: vk::CommandBuffer,
        kind: vk::AccelerationStructureTypeKHR,
        geometry: vk::AccelerationStructureGeometryKHR<'_>,
    ) -> Result<vk::AccelerationStructureKHR> {
        use vk::BufferUsageFlags as U;
        let geometries = [geometry];
        let mut info = vk::AccelerationStructureBuildGeometryInfoKHR::default()
            .ty(kind)
            .mode(vk::BuildAccelerationStructureModeKHR::BUILD)
            .geometries(&geometries);
        let mut sizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
        // One primitive in each build. Separate scratch ranges remain live through the fence.
        unsafe {
            self.rt.get_acceleration_structure_build_sizes(
                vk::AccelerationStructureBuildTypeKHR::DEVICE,
                &info,
                &[1],
                &mut sizes,
            );
            let storage = self.buffer(
                sizes.acceleration_structure_size,
                U::ACCELERATION_STRUCTURE_STORAGE_KHR,
                false,
            )?;
            let scratch = self.buffer(
                sizes.build_scratch_size + self.alignment,
                U::STORAGE_BUFFER,
                false,
            )?;
            if kind == vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL {
                self.metrics.blas += storage.allocated;
            } else {
                self.metrics.tlas += storage.allocated;
            }
            self.metrics.scratch += scratch.allocated;
            let create = vk::AccelerationStructureCreateInfoKHR::default()
                .ty(kind)
                .buffer(storage.handle)
                .size(sizes.acceleration_structure_size);
            let handle = api(self.rt.create_acceleration_structure(&create, None))?;
            self.structures.push(handle);
            info.dst_acceleration_structure = handle;
            info.scratch_data = vk::DeviceOrHostAddressKHR {
                device_address: aligned(scratch.address, self.alignment)?,
            };
            let ranges = [vk::AccelerationStructureBuildRangeInfoKHR::default().primitive_count(1)];
            if let Some(pool) = self.queries
                && kind == vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL
            {
                self.dev
                    .cmd_write_timestamp(cmd, vk::PipelineStageFlags::TOP_OF_PIPE, pool, 0);
            }
            self.rt
                .cmd_build_acceleration_structures(cmd, &[info], &[&ranges]);
            if let Some(pool) = self.queries
                && kind == vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL
            {
                self.dev
                    .cmd_write_timestamp(cmd, vk::PipelineStageFlags::BOTTOM_OF_PIPE, pool, 1);
            }
            self.dev.cmd_pipeline_barrier(
                cmd,
                // Keep later builds behind the BLAS timestamp as well as its writes.
                vk::PipelineStageFlags::ALL_COMMANDS,
                vk::PipelineStageFlags::ACCELERATION_STRUCTURE_BUILD_KHR
                    | vk::PipelineStageFlags::COMPUTE_SHADER,
                vk::DependencyFlags::empty(),
                &[vk::MemoryBarrier::default()
                    .src_access_mask(vk::AccessFlags::ACCELERATION_STRUCTURE_WRITE_KHR)
                    .dst_access_mask(vk::AccessFlags::ACCELERATION_STRUCTURE_READ_KHR)],
                &[],
                &[],
            );
            Ok(handle)
        }
    }

    fn scene(&mut self, cmd: vk::CommandBuffer) -> Result<[vk::AccelerationStructureKHR; 2]> {
        use vk::AccelerationStructureTypeKHR as Kind;
        let vertices = [-1.0f32, -1., 0., 1., -1., 0., 0., 1., 0.];
        let triangles = vk::AccelerationStructureGeometryTrianglesDataKHR::default()
            .vertex_format(vk::Format::R32G32B32_SFLOAT)
            .vertex_stride(12)
            .max_vertex(2)
            .vertex_data(vk::DeviceOrHostAddressConstKHR {
                device_address: self.input(&vertices, 4)?,
            })
            .index_type(vk::IndexType::NONE_KHR);
        let blas = self.build(
            cmd,
            Kind::BOTTOM_LEVEL,
            vk::AccelerationStructureGeometryKHR::default()
                .geometry_type(vk::GeometryTypeKHR::TRIANGLES)
                .flags(vk::GeometryFlagsKHR::OPAQUE)
                .geometry(vk::AccelerationStructureGeometryDataKHR { triangles }),
        )?;
        // A BLAS address may be queried before execution. The build barrier orders the TLAS reads.
        let address = unsafe {
            self.rt.get_acceleration_structure_device_address(
                &vk::AccelerationStructureDeviceAddressInfoKHR::default()
                    .acceleration_structure(blas),
            )
        };
        if address == 0 {
            return Err("Missing BLAS address".into());
        }
        let mut scenes = [vk::AccelerationStructureKHR::null(); 2];
        for (i, scene) in scenes.iter_mut().enumerate() {
            let instance = vk::AccelerationStructureInstanceKHR {
                transform: vk::TransformMatrixKHR {
                    matrix: [1., 0., 0., i as f32 * 4., 0., 1., 0., 0., 0., 0., 1., 0.],
                },
                instance_custom_index_and_mask: vk::Packed24_8::new(0, 255),
                instance_shader_binding_table_record_offset_and_flags: vk::Packed24_8::new(0, 0),
                acceleration_structure_reference: vk::AccelerationStructureReferenceKHR {
                    device_handle: address,
                },
            };
            let instances = vk::AccelerationStructureGeometryInstancesDataKHR::default().data(
                vk::DeviceOrHostAddressConstKHR {
                    device_address: self.input(&[instance], 16)?,
                },
            );
            *scene = self.build(
                cmd,
                Kind::TOP_LEVEL,
                vk::AccelerationStructureGeometryKHR::default()
                    .geometry_type(vk::GeometryTypeKHR::INSTANCES)
                    .geometry(vk::AccelerationStructureGeometryDataKHR { instances }),
            )?;
        }
        Ok(scenes)
    }

    fn dispatch(
        &mut self,
        cmd: vk::CommandBuffer,
        code: &[u32],
        scenes: [vk::AccelerationStructureKHR; 2],
        result: Buffer,
    ) -> Result<()> {
        use vk::DescriptorType as T;
        let types = [T::ACCELERATION_STRUCTURE_KHR, T::STORAGE_BUFFER];
        let bindings = [0, 1].map(|i| {
            vk::DescriptorSetLayoutBinding::default()
                .binding(i)
                .descriptor_type(types[i as usize])
                .descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::COMPUTE)
        });
        let sizes = types.map(|ty| vk::DescriptorPoolSize {
            ty,
            descriptor_count: 2,
        });
        let d = &self.dev;
        // Each immutable descriptor set writes its own pair of words in the readback buffer.
        unsafe {
            self.layout = api(d.create_descriptor_set_layout(
                &vk::DescriptorSetLayoutCreateInfo::default().bindings(&bindings),
                None,
            ))?;
            self.descriptors = api(d.create_descriptor_pool(
                &vk::DescriptorPoolCreateInfo::default()
                    .pool_sizes(&sizes)
                    .max_sets(2),
                None,
            ))?;
            let sets = api(d.allocate_descriptor_sets(
                &vk::DescriptorSetAllocateInfo::default()
                    .descriptor_pool(self.descriptors)
                    .set_layouts(&[self.layout; 2]),
            ))?;
            let push = [vk::PushConstantRange::default()
                .stage_flags(vk::ShaderStageFlags::COMPUTE)
                .size(4)];
            self.pipeline_layout = api(d.create_pipeline_layout(
                &vk::PipelineLayoutCreateInfo::default()
                    .set_layouts(&[self.layout])
                    .push_constant_ranges(&push),
                None,
            ))?;
            self.shader = api(
                d.create_shader_module(&vk::ShaderModuleCreateInfo::default().code(code), None)
            )?;
            let stage = vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::COMPUTE)
                .module(self.shader)
                .name(c"main");
            let pipeline = vk::ComputePipelineCreateInfo::default()
                .stage(stage)
                .layout(self.pipeline_layout);
            self.pipeline =
                match d.create_compute_pipelines(vk::PipelineCache::null(), &[pipeline], None) {
                    Ok(p) => p[0],
                    Err((partial, e)) => {
                        for p in partial {
                            d.destroy_pipeline(p, None);
                        }
                        return Err(format!("Ray pipeline error {}", e.as_raw()));
                    }
                };
            let point = vk::PipelineBindPoint::COMPUTE;
            d.cmd_bind_pipeline(cmd, point, self.pipeline);
            for (i, &set) in sets.iter().enumerate() {
                let mut scene = vk::WriteDescriptorSetAccelerationStructureKHR::default()
                    .acceleration_structures(&scenes[i..=i]);
                let out = [vk::DescriptorBufferInfo::default()
                    .buffer(result.handle)
                    .range(16)];
                d.update_descriptor_sets(
                    &[
                        vk::WriteDescriptorSet::default()
                            .dst_set(set)
                            .dst_binding(0)
                            .descriptor_type(types[0])
                            .descriptor_count(1)
                            .push_next(&mut scene),
                        vk::WriteDescriptorSet::default()
                            .dst_set(set)
                            .dst_binding(1)
                            .descriptor_type(types[1])
                            .buffer_info(&out),
                    ],
                    &[],
                );
                d.cmd_bind_descriptor_sets(cmd, point, self.pipeline_layout, 0, &[set], &[]);
                d.cmd_push_constants(
                    cmd,
                    self.pipeline_layout,
                    vk::ShaderStageFlags::COMPUTE,
                    0,
                    &(i as u32 * 2).to_ne_bytes(),
                );
                d.cmd_dispatch(cmd, 2, 1, 1);
            }
            d.cmd_pipeline_barrier(
                cmd,
                vk::PipelineStageFlags::COMPUTE_SHADER,
                vk::PipelineStageFlags::HOST,
                vk::DependencyFlags::empty(),
                &[vk::MemoryBarrier::default()
                    .src_access_mask(vk::AccessFlags::SHADER_WRITE)
                    .dst_access_mask(vk::AccessFlags::HOST_READ)],
                &[],
                &[],
            );
        }
        Ok(())
    }

    fn run(mut self, queue: vk::Queue, family: u32, code: &[u32]) -> Result<(String, Metrics)> {
        // Synchronous opt-in diagnostic only. No game buffers or command pools are touched.
        unsafe {
            self.pool = api(self.dev.create_command_pool(
                &vk::CommandPoolCreateInfo::default().queue_family_index(family),
                None,
            ))?;
            let cmd = api(self.dev.allocate_command_buffers(
                &vk::CommandBufferAllocateInfo::default()
                    .command_pool(self.pool)
                    .level(vk::CommandBufferLevel::PRIMARY)
                    .command_buffer_count(1),
            ))?[0];
            api(self.dev.begin_command_buffer(
                cmd,
                &vk::CommandBufferBeginInfo::default()
                    .flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT),
            ))?;
            if let Some(pool) = self.queries {
                self.dev.cmd_reset_query_pool(cmd, pool, 0, 3);
            }
            let scenes = self.scene(cmd)?;
            if let Some(pool) = self.queries {
                self.dev
                    .cmd_write_timestamp(cmd, vk::PipelineStageFlags::BOTTOM_OF_PIPE, pool, 2);
            }
            let result = self.buffer(16, vk::BufferUsageFlags::STORAGE_BUFFER, true)?;
            self.dispatch(cmd, code, scenes, result)?;
            api(self.dev.end_command_buffer(cmd))?;
            self.fence = api(self.dev.create_fence(&vk::FenceCreateInfo::default(), None))?;
            let d = &self.dev;
            let map = api(d.map_memory(result.memory, 0, 16, vk::MemoryMapFlags::empty()))?
                .cast::<[u32; 4]>();
            map.write([u32::MAX; 4]);
            d.unmap_memory(result.memory);
            api(d.queue_submit(
                queue,
                &[vk::SubmitInfo::default().command_buffers(&[cmd])],
                self.fence,
            ))?;
            if let Err(e) = d.wait_for_fences(&[self.fence], true, u64::MAX) {
                // Never destroy in-flight resources on a failed host wait.
                if e != vk::Result::ERROR_DEVICE_LOST
                    && let Err(other) = d.queue_wait_idle(queue)
                    && other != vk::Result::ERROR_DEVICE_LOST
                {
                    mem::forget(self);
                }
                return Err(format!("Ray fence error {}", e.as_raw()));
            }
            let map = api(d.map_memory(result.memory, 0, 16, vk::MemoryMapFlags::empty()))?
                .cast::<[u32; 4]>();
            let hits = map.read();
            d.unmap_memory(result.memory);
            if let Some(pool) = self.queries {
                let mut ticks = [0u64; 3];
                // The submission fence already completed. Never wait again for optional data.
                if d.get_query_pool_results(pool, 0, &mut ticks, vk::QueryResultFlags::TYPE_64)
                    .is_ok()
                {
                    self.metrics.build_ns =
                        build_times(ticks, self.timestamp_bits, self.timestamp_period);
                }
            }
            Ok((verify(hits)?, self.metrics))
        }
    }
}

fn verify(hits: [u32; 4]) -> Result<String> {
    if hits != [1, 0, 0, 1] {
        return Err(format!("Unexpected Ray Query results {hits:?}"));
    }
    Ok(format!("Ray Query {hits:?}"))
}

/// # Safety
/// The render thread must exclusively submit to this live RenderPearl queue
/// for the call. All handles and the loader entry point belong to one instance.
/// Only the built-in diagnostic compute shader is accepted by the caller.
pub unsafe fn trace(args: [i64; 6], bytes: &[u8]) -> Result<(String, Metrics)> {
    let [loader, instance, physical, device, queue, family] = args;
    if args[..5].contains(&0)
        || !(20..=65536).contains(&bytes.len())
        || !bytes.len().is_multiple_of(4)
    {
        return Err("Invalid ray probe arguments".into());
    }
    let words: Vec<_> = bytes
        .as_chunks::<4>()
        .0
        .iter()
        .map(|b| u32::from_le_bytes(*b))
        .collect();
    if words[0] != 0x07230203 {
        return Err("Invalid ray shader".into());
    }
    let family = u32::try_from(family).map_err(|_| "Invalid queue family")?;
    let physical = vk::PhysicalDevice::from_raw(physical as u64);
    let device = vk::Device::from_raw(device as u64);
    unsafe {
        let entry = ash::StaticFn {
            get_instance_proc_addr: mem::transmute::<usize, vk::PFN_vkGetInstanceProcAddr>(
                loader as usize,
            ),
        };
        let instance = ash::Instance::load(&entry, vk::Instance::from_raw(instance as u64));
        let families = instance.get_physical_device_queue_family_properties(physical);
        if !families
            .get(family as usize)
            .is_some_and(|f| f.queue_flags.contains(vk::QueueFlags::COMPUTE))
        {
            return Err("Queue lacks compute support".into());
        }
        let format =
            instance.get_physical_device_format_properties(physical, vk::Format::R32G32B32_SFLOAT);
        if !format
            .buffer_features
            .contains(vk::FormatFeatureFlags::ACCELERATION_STRUCTURE_VERTEX_BUFFER_KHR)
        {
            return Err("Unsupported triangle format".into());
        }
        let mut properties = vk::PhysicalDeviceAccelerationStructurePropertiesKHR::default();
        let mut props = vk::PhysicalDeviceProperties2::default().push_next(&mut properties);
        instance.get_physical_device_properties2(physical, &mut props);
        let timestamp_period = props.properties.limits.timestamp_period;
        let timestamp_bits = families[family as usize].timestamp_valid_bits;
        let alignment = u64::from(properties.min_acceleration_structure_scratch_offset_alignment);
        if !alignment.is_power_of_two() {
            return Err("Invalid scratch alignment".into());
        }
        for name in [
            c"vkCreateAccelerationStructureKHR",
            c"vkDestroyAccelerationStructureKHR",
            c"vkCmdBuildAccelerationStructuresKHR",
            c"vkGetAccelerationStructureBuildSizesKHR",
            c"vkGetAccelerationStructureDeviceAddressKHR",
            c"vkGetBufferDeviceAddress",
        ] {
            if instance
                .get_device_proc_addr(device, name.as_ptr())
                .is_none()
            {
                return Err(format!("Missing {name:?}"));
            }
        }
        let dev = ash::Device::load(instance.fp_v1_0(), device);
        // Unsupported or unavailable timestamps must not disable the hit test.
        let queries = if timestamp_bits != 0 && timestamp_period > 0.0 {
            dev.create_query_pool(
                &vk::QueryPoolCreateInfo::default()
                    .query_type(vk::QueryType::TIMESTAMP)
                    .query_count(3),
                None,
            )
            .ok()
        } else {
            None
        };
        Probe {
            queries,
            timestamp_bits,
            timestamp_period,
            metrics: Metrics::default(),
            rt: acceleration_structure::Device::new(&instance, &dev),
            dev,
            memory: instance.get_physical_device_memory_properties(physical),
            alignment,
            buffers: Vec::new(),
            structures: Vec::new(),
            pool: vk::CommandPool::null(),
            descriptors: vk::DescriptorPool::null(),
            layout: vk::DescriptorSetLayout::null(),
            pipeline_layout: vk::PipelineLayout::null(),
            pipeline: vk::Pipeline::null(),
            shader: vk::ShaderModule::null(),
            fence: vk::Fence::null(),
        }
        .run(vk::Queue::from_raw(queue as u64), family, &words)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn timestamp_conversion_handles_rollover_and_fractional_periods() {
        assert_eq!(build_times([(1 << 36) - 4, 2, 12], 36, 0.5), Some([3, 5]));
        assert_eq!(build_times([u64::MAX, 1, 1], 64, 2.0), Some([4, 0]));
    }
    #[test]
    fn missing_timestamps_are_distinct_from_zero() {
        assert_eq!(build_times([0; 3], 0, 1.0), None);
        assert_eq!(build_times([0; 3], 64, 0.0), None);
        assert_eq!(Metrics::default().values(), [0, 0, 0, -1, -1]);
    }
    #[test]
    fn scratch_alignment() {
        assert_eq!(aligned(257, 256), Ok(512));
        assert_eq!(aligned(512, 256), Ok(512));
        assert!(aligned(0, 256).is_err());
        assert!(aligned(u64::MAX, 256).is_err());
        assert!(aligned(1, 3).is_err());
    }
    #[test]
    fn requires_both_transforms() {
        assert!(verify([1, 0, 0, 1]).is_ok());
        for invalid in [[1, 0, 1, 0], [0; 4], [1; 4], [u32::MAX; 4]] {
            assert!(verify(invalid).is_err());
        }
    }
}
