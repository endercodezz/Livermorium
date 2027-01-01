//! One-shot, render-thread-only diagnostic. RenderPearl owns the instance, device
//! and queue. This call owns its command pool and every object recorded into it.
use ash::{
    khr::acceleration_structure,
    vk::{self, Handle},
};
use cases::{Hit, INSTANCES, PICTURE, Scene, Shape};
use std::{mem, ptr};

mod cases;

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
    rays: u64,
}

impl Metrics {
    // Fixed JNI output. Bytes include allocation padding. Negative times mean unavailable.
    pub fn values(&self) -> [i64; 6] {
        let [blas_ns, tlas_ns] = self.build_ns.unwrap_or([-1; 2]);
        [
            self.blas as i64,
            self.tlas as i64,
            self.scratch as i64,
            blas_ns,
            tlas_ns,
            self.rays as i64,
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
    image: vk::Image,
    image_memory: vk::DeviceMemory,
    view: vk::ImageView,
    /// Set while the GPU may still use the objects above.
    in_flight: bool,
}

/// An acceleration structure and the aligned address of its scratch space.
struct Structure {
    handle: vk::AccelerationStructureKHR,
    scratch: u64,
}

impl Drop for Probe {
    fn drop(&mut self) {
        // Completion could not be established, so leaking is safer than freeing.
        if self.in_flight {
            return;
        }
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
            d.destroy_image_view(self.view, None);
            d.destroy_image(self.image, None);
            d.free_memory(self.image_memory, None);
            for b in &self.buffers {
                d.destroy_buffer(b.handle, None);
                d.free_memory(b.memory, None);
            }
        }
    }
}

fn memory_type(
    memory: &vk::PhysicalDeviceMemoryProperties,
    req: vk::MemoryRequirements,
    flags: vk::MemoryPropertyFlags,
) -> Result<u32> {
    (0..memory.memory_type_count)
        .find(|&i| {
            req.memory_type_bits & (1 << i) != 0
                && memory.memory_types[i as usize]
                    .property_flags
                    .contains(flags)
        })
        .ok_or_else(|| "No suitable memory for ray probe".into())
}

const COLOR: vk::ImageSubresourceRange = vk::ImageSubresourceRange {
    aspect_mask: vk::ImageAspectFlags::COLOR,
    base_mip_level: 0,
    level_count: 1,
    base_array_layer: 0,
    layer_count: 1,
};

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
            let index = memory_type(&self.memory, req, flags)?;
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

    fn input<T: Copy>(&mut self, data: &[T], alignment: u64) -> Result<(Buffer, u64)> {
        // An empty scene still passes a valid address.
        let bytes = (mem::size_of_val(data) as u64).max(1);
        let b = self.buffer(
            bytes + alignment - 1,
            vk::BufferUsageFlags::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR
                | vk::BufferUsageFlags::STORAGE_BUFFER
                | vk::BufferUsageFlags::TRANSFER_DST,
            true,
        )?;
        let address = aligned(b.address, alignment)?;
        // Every caller supplies fully initialized, tightly packed Vulkan input records.
        unsafe {
            let mapped =
                api(self
                    .dev
                    .map_memory(b.memory, 0, vk::WHOLE_SIZE, vk::MemoryMapFlags::empty()))?;
            ptr::copy_nonoverlapping(
                data.as_ptr().cast::<u8>(),
                mapped.cast::<u8>().add((address - b.address) as usize),
                mem::size_of_val(data),
            );
            self.dev.unmap_memory(b.memory);
        }
        Ok((b, address))
    }

    /// Creates a structure with room for `count` primitives and its own scratch space.
    fn allocate(
        &mut self,
        kind: vk::AccelerationStructureTypeKHR,
        geometry: vk::AccelerationStructureGeometryKHR<'_>,
        count: u32,
    ) -> Result<Structure> {
        use vk::BufferUsageFlags as U;
        let geometries = [geometry];
        let info = build_info(kind, &geometries);
        let mut sizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
        unsafe {
            self.rt.get_acceleration_structure_build_sizes(
                vk::AccelerationStructureBuildTypeKHR::DEVICE,
                &info,
                &[count],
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
            Ok(Structure {
                handle,
                scratch: aligned(scratch.address, self.alignment)?,
            })
        }
    }

    fn build(
        &self,
        cmd: vk::CommandBuffer,
        kind: vk::AccelerationStructureTypeKHR,
        geometry: vk::AccelerationStructureGeometryKHR<'_>,
        target: &Structure,
        count: u32,
    ) {
        let geometries = [geometry];
        let mut info = build_info(kind, &geometries);
        info.dst_acceleration_structure = target.handle;
        info.scratch_data = vk::DeviceOrHostAddressKHR {
            device_address: target.scratch,
        };
        let ranges = [vk::AccelerationStructureBuildRangeInfoKHR::default().primitive_count(count)];
        unsafe {
            self.rt
                .cmd_build_acceleration_structures(cmd, &[info], &[&ranges]);
        }
    }

    /// Writes a timestamp, then orders everything after it behind the builds before it.
    fn built(&self, cmd: vk::CommandBuffer, slot: u32) {
        self.stamp(cmd, vk::PipelineStageFlags::BOTTOM_OF_PIPE, slot);
        unsafe {
            self.dev.cmd_pipeline_barrier(
                cmd,
                // Keep later builds behind the timestamp as well as the writes.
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
        }
    }

    fn stamp(&self, cmd: vk::CommandBuffer, stage: vk::PipelineStageFlags, slot: u32) {
        if let Some(pool) = self.queries {
            unsafe { self.dev.cmd_write_timestamp(cmd, stage, pool, slot) };
        }
    }

    /// Builds the BLAS of one shape and returns its address.
    fn shape(&mut self, cmd: vk::CommandBuffer, shape: Shape) -> Result<u64> {
        let kind = vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL;
        let vertices = shape.vertices();
        let triangles = vk::AccelerationStructureGeometryTrianglesDataKHR::default()
            .vertex_format(vk::Format::R32G32B32_SFLOAT)
            .vertex_stride(12)
            .max_vertex(vertices.len() as u32 - 1)
            .vertex_data(vk::DeviceOrHostAddressConstKHR {
                device_address: self.input(&vertices, 4)?.1,
            })
            .index_type(vk::IndexType::NONE_KHR);
        let geometry = vk::AccelerationStructureGeometryKHR::default()
            .geometry_type(vk::GeometryTypeKHR::TRIANGLES)
            .flags(vk::GeometryFlagsKHR::OPAQUE)
            .geometry(vk::AccelerationStructureGeometryDataKHR { triangles });
        let count = vertices.len() as u32 / 3;
        let blas = self.allocate(kind, geometry, count)?;
        self.build(cmd, kind, geometry, &blas, count);
        // A BLAS address may be queried before execution. The build barrier orders the TLAS reads.
        let address = unsafe {
            self.rt.get_acceleration_structure_device_address(
                &vk::AccelerationStructureDeviceAddressInfoKHR::default()
                    .acceleration_structure(blas.handle),
            )
        };
        if address == 0 {
            return Err("Missing BLAS address".into());
        }
        Ok(address)
    }

    fn pipeline(&mut self, code: &[u32], sets: u32) -> Result<()> {
        use vk::DescriptorType as T;
        let types = [
            T::ACCELERATION_STRUCTURE_KHR,
            T::STORAGE_BUFFER,
            T::STORAGE_BUFFER,
            T::STORAGE_IMAGE,
        ];
        let bindings: [_; 4] = std::array::from_fn(|i| {
            vk::DescriptorSetLayoutBinding::default()
                .binding(i as u32)
                .descriptor_type(types[i])
                .descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::COMPUTE)
        });
        let sizes = types.map(|ty| vk::DescriptorPoolSize {
            ty,
            descriptor_count: sets,
        });
        let d = &self.dev;
        unsafe {
            self.layout = api(d.create_descriptor_set_layout(
                &vk::DescriptorSetLayoutCreateInfo::default().bindings(&bindings),
                None,
            ))?;
            self.descriptors = api(d.create_descriptor_pool(
                &vk::DescriptorPoolCreateInfo::default()
                    .pool_sizes(&sizes)
                    .max_sets(sets),
                None,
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
        }
        Ok(())
    }

    fn create_image(&mut self) -> Result<()> {
        use vk::ImageUsageFlags as U;
        let format = vk::Format::R8G8B8A8_UNORM;
        let info = vk::ImageCreateInfo::default()
            .image_type(vk::ImageType::TYPE_2D)
            .format(format)
            .extent(picture_extent())
            .mip_levels(1)
            .array_layers(1)
            .samples(vk::SampleCountFlags::TYPE_1)
            .usage(U::STORAGE | U::TRANSFER_SRC | U::TRANSFER_DST);
        let d = &self.dev;
        // Each handle is stored before the next fallible call, so Drop frees all of them.
        unsafe {
            self.image = api(d.create_image(&info, None))?;
            let req = d.get_image_memory_requirements(self.image);
            let flags = vk::MemoryPropertyFlags::DEVICE_LOCAL;
            let alloc = vk::MemoryAllocateInfo::default()
                .allocation_size(req.size)
                .memory_type_index(memory_type(&self.memory, req, flags)?);
            self.image_memory = api(d.allocate_memory(&alloc, None))?;
            api(d.bind_image_memory(self.image, self.image_memory, 0))?;
            let view = vk::ImageViewCreateInfo::default()
                .image(self.image)
                .view_type(vk::ImageViewType::TYPE_2D)
                .format(format)
                .subresource_range(COLOR);
            self.view = api(d.create_image_view(&view, None))?;
        }
        Ok(())
    }

    fn image_barrier(
        &self,
        cmd: vk::CommandBuffer,
        from: (vk::PipelineStageFlags, vk::AccessFlags, vk::ImageLayout),
        to: (vk::PipelineStageFlags, vk::AccessFlags),
    ) {
        let barrier = vk::ImageMemoryBarrier::default()
            .src_access_mask(from.1)
            .dst_access_mask(to.1)
            .old_layout(from.2)
            .new_layout(vk::ImageLayout::GENERAL)
            .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
            .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
            .image(self.image)
            .subresource_range(COLOR);
        let none = vk::DependencyFlags::empty();
        unsafe {
            self.dev
                .cmd_pipeline_barrier(cmd, from.0, to.0, none, &[], &[], &[barrier]);
        }
    }

    /// Fills the image with a color that is neither a hit nor a miss.
    fn clear_image(&self, cmd: vk::CommandBuffer) {
        use vk::{AccessFlags as A, ImageLayout as L, PipelineStageFlags as S};
        self.image_barrier(
            cmd,
            (S::TOP_OF_PIPE, A::empty(), L::UNDEFINED),
            (S::TRANSFER, A::TRANSFER_WRITE),
        );
        let clear = vk::ClearColorValue { float32: [0.0; 4] };
        unsafe {
            self.dev
                .cmd_clear_color_image(cmd, self.image, L::GENERAL, &clear, &[COLOR]);
        }
        self.image_barrier(
            cmd,
            (S::TRANSFER, A::TRANSFER_WRITE, L::GENERAL),
            (S::COMPUTE_SHADER, A::SHADER_WRITE),
        );
    }

    /// Copies the finished picture into a host buffer.
    fn copy_image(&mut self, cmd: vk::CommandBuffer) -> Result<Buffer> {
        use vk::{AccessFlags as A, ImageLayout as L, PipelineStageFlags as S};
        let [width, height] = PICTURE;
        let blank = vec![[0u8; 4]; (width * height) as usize];
        let pixels = self.input(&blank, 1)?.0;
        self.image_barrier(
            cmd,
            (S::COMPUTE_SHADER, A::SHADER_WRITE, L::GENERAL),
            (S::TRANSFER, A::TRANSFER_READ),
        );
        let region = vk::BufferImageCopy::default()
            .image_subresource(vk::ImageSubresourceLayers {
                aspect_mask: vk::ImageAspectFlags::COLOR,
                mip_level: 0,
                base_array_layer: 0,
                layer_count: 1,
            })
            .image_extent(picture_extent());
        unsafe {
            self.dev.cmd_copy_image_to_buffer(
                cmd,
                self.image,
                L::GENERAL,
                pixels.handle,
                &[region],
            );
            self.dev.cmd_pipeline_barrier(
                cmd,
                S::TRANSFER,
                S::HOST,
                vk::DependencyFlags::empty(),
                &[vk::MemoryBarrier::default()
                    .src_access_mask(A::TRANSFER_WRITE)
                    .dst_access_mask(A::HOST_READ)],
                &[],
                &[],
            );
        }
        Ok(pixels)
    }

    /// Reads plain values that the GPU wrote before the fence.
    fn read<T: Copy>(&self, from: Buffer, into: &mut [T]) -> Result<()> {
        unsafe {
            let map = api(self.dev.map_memory(
                from.memory,
                0,
                vk::WHOLE_SIZE,
                vk::MemoryMapFlags::empty(),
            ))?;
            ptr::copy_nonoverlapping(map.cast::<T>(), into.as_mut_ptr(), into.len());
            self.dev.unmap_memory(from.memory);
        }
        Ok(())
    }

    /// Records one ray per invocation and returns the buffer that receives the hits.
    fn dispatch(
        &mut self,
        cmd: vk::CommandBuffer,
        scene: &Scene,
        tlas: vk::AccelerationStructureKHR,
    ) -> Result<Buffer> {
        use vk::DescriptorType as T;
        let rays = self.input(&scene.rays, 1)?.0;
        let result = self.input(&vec![Hit::UNWRITTEN; scene.rays.len()], 1)?.0;
        let d = &self.dev;
        unsafe {
            let set = api(d.allocate_descriptor_sets(
                &vk::DescriptorSetAllocateInfo::default()
                    .descriptor_pool(self.descriptors)
                    .set_layouts(&[self.layout]),
            ))?[0];
            let structures = [tlas];
            let mut top = vk::WriteDescriptorSetAccelerationStructureKHR::default()
                .acceleration_structures(&structures);
            let buffers = [rays, result].map(|b| {
                [vk::DescriptorBufferInfo::default()
                    .buffer(b.handle)
                    .range(vk::WHOLE_SIZE)]
            });
            let image = [vk::DescriptorImageInfo::default()
                .image_view(self.view)
                .image_layout(vk::ImageLayout::GENERAL)];
            let write = vk::WriteDescriptorSet::default().dst_set(set);
            d.update_descriptor_sets(
                &[
                    write
                        .dst_binding(0)
                        .descriptor_type(T::ACCELERATION_STRUCTURE_KHR)
                        .descriptor_count(1)
                        .push_next(&mut top),
                    write
                        .dst_binding(1)
                        .descriptor_type(T::STORAGE_BUFFER)
                        .buffer_info(&buffers[0]),
                    write
                        .dst_binding(2)
                        .descriptor_type(T::STORAGE_BUFFER)
                        .buffer_info(&buffers[1]),
                    write
                        .dst_binding(3)
                        .descriptor_type(T::STORAGE_IMAGE)
                        .image_info(&image),
                ],
                &[],
            );
            let point = vk::PipelineBindPoint::COMPUTE;
            d.cmd_bind_pipeline(cmd, point, self.pipeline);
            d.cmd_bind_descriptor_sets(cmd, point, self.pipeline_layout, 0, &[set], &[]);
            // Zero keeps the image as it is.
            let width = if scene.picture { PICTURE[0] } else { 0 };
            d.cmd_push_constants(
                cmd,
                self.pipeline_layout,
                vk::ShaderStageFlags::COMPUTE,
                0,
                &width.to_ne_bytes(),
            );
            d.cmd_dispatch(cmd, scene.rays.len() as u32, 1, 1);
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
        Ok(result)
    }

    /// Submits and waits, so the next scene may reuse the structures of this one.
    fn submit(&mut self, queue: vk::Queue, cmd: vk::CommandBuffer) -> Result<()> {
        let d = &self.dev;
        unsafe {
            api(d.reset_fences(&[self.fence]))?;
            api(d.queue_submit(
                queue,
                &[vk::SubmitInfo::default().command_buffers(&[cmd])],
                self.fence,
            ))?;
            if let Err(e) = d.wait_for_fences(&[self.fence], true, u64::MAX) {
                self.in_flight = e != vk::Result::ERROR_DEVICE_LOST
                    && d.queue_wait_idle(queue)
                        .is_err_and(|other| other != vk::Result::ERROR_DEVICE_LOST);
                return Err(format!("Ray fence error {}", e.as_raw()));
            }
        }
        Ok(())
    }

    /// Adds the build times of the submission that just completed.
    fn time(&self, total: Option<[i64; 2]>) -> Option<[i64; 2]> {
        let mut ticks = [0u64; 3];
        // The submission fence already completed. Never wait again for optional data.
        unsafe {
            self.dev
                .get_query_pool_results(self.queries?, 0, &mut ticks, vk::QueryResultFlags::TYPE_64)
                .ok()?;
        }
        let [blas, tlas] = build_times(ticks, self.timestamp_bits, self.timestamp_period)?;
        total.map(|[b, t]| [b + blas, t + tlas])
    }

    fn run(mut self, queue: vk::Queue, family: u32, code: &[u32]) -> Result<(String, Metrics)> {
        let scenes = cases::scenes();
        let kind = vk::AccelerationStructureTypeKHR::TOP_LEVEL;
        // Every scene rebuilds this one in place, so stale instances would show up as hits.
        // Sizes depend on the count alone, so the structure exists before its first instances.
        let top = self.allocate(kind, instances(0), INSTANCES as u32)?;
        self.create_image()?;
        self.pipeline(code, scenes.len() as u32)?;
        let mut shapes = [0; 2];
        let mut times = Some([0; 2]);
        // Synchronous opt-in diagnostic only. No game buffers or command pools are touched.
        unsafe {
            self.fence = api(self.dev.create_fence(&vk::FenceCreateInfo::default(), None))?;
            self.pool = api(self.dev.create_command_pool(
                &vk::CommandPoolCreateInfo::default().queue_family_index(family),
                None,
            ))?;
            for (i, scene) in scenes.iter().enumerate() {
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
                self.stamp(cmd, vk::PipelineStageFlags::TOP_OF_PIPE, 0);
                // Later scenes place the shapes that the first submission built.
                if i == 0 {
                    shapes = [
                        self.shape(cmd, Shape::Triangle)?,
                        self.shape(cmd, Shape::Cube)?,
                    ];
                }
                self.built(cmd, 1);
                let placed: Vec<_> = scene
                    .instances
                    .iter()
                    .map(|instance| {
                        let [x, y, z] = instance.offset;
                        vk::AccelerationStructureInstanceKHR {
                            transform: vk::TransformMatrixKHR {
                                matrix: [1., 0., 0., x, 0., 1., 0., y, 0., 0., 1., z],
                            },
                            instance_custom_index_and_mask: vk::Packed24_8::new(instance.id, 255),
                            instance_shader_binding_table_record_offset_and_flags:
                                vk::Packed24_8::new(0, 0),
                            acceleration_structure_reference:
                                vk::AccelerationStructureReferenceKHR {
                                    device_handle: shapes[instance.shape as usize],
                                },
                        }
                    })
                    .collect();
                let address = self.input(&placed, 16)?.1;
                self.build(cmd, kind, instances(address), &top, placed.len() as u32);
                self.built(cmd, 2);
                if i == 0 {
                    self.clear_image(cmd);
                }
                let result = self.dispatch(cmd, scene, top.handle)?;
                let picture = if scene.picture {
                    Some(self.copy_image(cmd)?)
                } else {
                    None
                };
                api(self.dev.end_command_buffer(cmd))?;
                self.submit(queue, cmd)?;
                times = self.time(times);

                if let Some(buffer) = picture {
                    let mut pixels = vec![[0u8; 4]; scene.rays.len()];
                    self.read(buffer, &mut pixels)?;
                    cases::verify_picture(&pixels)?;
                } else {
                    let mut hits = vec![Hit::UNWRITTEN; scene.rays.len()];
                    self.read(result, &mut hits)?;
                    scene.verify(&hits)?;
                }
                self.metrics.rays += scene.rays.len() as u64;
            }
        }
        self.metrics.build_ns = times;
        let rays = self.metrics.rays;
        let report = format!("Ray Query {rays}/{rays} in {} scenes", scenes.len());
        Ok((report, self.metrics))
    }
}

fn picture_extent() -> vk::Extent3D {
    let [width, height] = PICTURE;
    vk::Extent3D {
        width,
        height,
        depth: 1,
    }
}

fn build_info<'a>(
    kind: vk::AccelerationStructureTypeKHR,
    geometries: &'a [vk::AccelerationStructureGeometryKHR<'a>],
) -> vk::AccelerationStructureBuildGeometryInfoKHR<'a> {
    vk::AccelerationStructureBuildGeometryInfoKHR::default()
        .ty(kind)
        .mode(vk::BuildAccelerationStructureModeKHR::BUILD)
        .geometries(geometries)
}

fn instances(address: u64) -> vk::AccelerationStructureGeometryKHR<'static> {
    let instances = vk::AccelerationStructureGeometryInstancesDataKHR::default().data(
        vk::DeviceOrHostAddressConstKHR {
            device_address: address,
        },
    );
    vk::AccelerationStructureGeometryKHR::default()
        .geometry_type(vk::GeometryTypeKHR::INSTANCES)
        .geometry(vk::AccelerationStructureGeometryDataKHR { instances })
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
            image: vk::Image::null(),
            image_memory: vk::DeviceMemory::null(),
            view: vk::ImageView::null(),
            in_flight: false,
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
        assert_eq!(Metrics::default().values(), [0, 0, 0, -1, -1, 0]);
    }
    #[test]
    fn scratch_alignment() {
        assert_eq!(aligned(257, 256), Ok(512));
        assert_eq!(aligned(512, 256), Ok(512));
        assert!(aligned(0, 256).is_err());
        assert!(aligned(u64::MAX, 256).is_err());
        assert!(aligned(1, 3).is_err());
    }
}
