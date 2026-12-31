//! Terrain for hardware ray queries. The render thread records every command into the game's own command
//! buffer. The game reports when a frame has left the GPU, and only then its objects are reused or freed.
use ash::{
    khr::acceleration_structure,
    vk::{self, Handle},
};
use std::{
    collections::{HashMap, HashSet},
    mem, ptr,
};

type Result<T> = std::result::Result<T, String>;
fn api<T>(r: std::result::Result<T, vk::Result>) -> Result<T> {
    r.map_err(|e| format!("Ray scene Vulkan error {}", e.as_raw()))
}

const BLOCK: u64 = 64 << 20;
/// Structures and their vertices. The nearest sections win when a world needs more.
const BUDGET: u64 = 1536 << 20;
const SCRATCH: u64 = 32 << 20;
/// Faces decoded and built per frame. A lone section above it still gets its turn.
const FACES_PER_FRAME: u32 = 120_000;
/// A section holds 4096 blocks. Models with more faces than this stay out of the scene.
const MAX_FACES: u32 = 98_304;
const VERTEX: u64 = 16;
/// Longs per section layer: id, buffer, first texel, model texel, faces and flags, x, y, z.
pub const ROW: usize = 8;
pub const MAX_ROWS: usize = 65536;
/// Bytes of the shader's Frame block.
pub const FRAME: usize = 304;

/// First-fit ranges inside one buffer, sorted by offset.
#[derive(Debug, PartialEq)]
struct Ranges(Vec<(u64, u64)>);

impl Ranges {
    fn take(&mut self, size: u64) -> Option<u64> {
        let i = self.0.iter().position(|r| r.1 >= size)?;
        let (offset, free) = self.0[i];
        if free == size {
            self.0.remove(i);
        } else {
            self.0[i] = (offset + size, free - size);
        }
        Some(offset)
    }

    fn give(&mut self, offset: u64, size: u64) {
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

#[derive(Clone, Copy, Default)]
struct Buffer {
    handle: vk::Buffer,
    memory: vk::DeviceMemory,
    address: u64,
    size: u64,
    mapped: usize,
}

struct Block {
    buffer: Buffer,
    free: Ranges,
}

/// One section layer. The vertices follow the structure in the same range.
struct Mesh {
    block: usize,
    offset: u64,
    size: u64,
    handle: vk::AccelerationStructureKHR,
    address: u64,
    vertices: u64,
}

#[derive(Default)]
struct Frame {
    /// Bytes: frame block, instances, section addresses.
    host: Buffer,
    pool: vk::DescriptorPool,
    top: vk::AccelerationStructureKHR,
    storage: Buffer,
    scratch: Buffer,
    capacity: u32,
    views: Vec<vk::BufferView>,
    retired: Vec<Mesh>,
    busy: bool,
}

#[derive(Clone, Copy)]
struct Row {
    id: i64,
    buffer: u64,
    start: i32,
    models: i32,
    faces: u32,
    cutout: bool,
    origin: [i32; 3],
}

impl Row {
    fn parse(row: &[i64; ROW]) -> Option<Self> {
        let faces = u32::try_from(row[4] >> 1).ok()?;
        Some(Self {
            id: row[0],
            buffer: row[1] as u64,
            start: i32::try_from(row[2]).ok()?,
            models: i32::try_from(row[3]).ok()?,
            faces,
            cutout: row[4] & 1 != 0,
            origin: [row[5] as i32, row[6] as i32, row[7] as i32],
        })
        .filter(|r| (1..=MAX_FACES).contains(&faces) && r.buffer != 0 && r.start >= 0)
    }

    /// Squared distance from the camera's block to the middle of the section.
    fn distance(&self) -> i64 {
        self.origin.iter().map(|v| i64::from(v + 8).pow(2)).sum()
    }
}

/// Missing sections to build now, nearest first.
fn choose(rows: &mut [Row], known: impl Fn(i64) -> bool) -> Vec<Row> {
    rows.sort_by_key(Row::distance);
    let mut left = FACES_PER_FRAME;
    let mut chosen = Vec::new();
    for row in rows.iter().filter(|r| !known(r.id)) {
        if row.faces > left && !chosen.is_empty() {
            break;
        }
        left = left.saturating_sub(row.faces);
        chosen.push(*row);
    }
    chosen
}

pub struct Scene {
    dev: ash::Device,
    rt: acceleration_structure::Device,
    memory: vk::PhysicalDeviceMemoryProperties,
    alignment: u64,
    max_instances: u64,
    blocks: Vec<Block>,
    meshes: HashMap<i64, Mesh>,
    frames: Vec<Frame>,
    indices: Buffer,
    indices_ready: bool,
    scratch: Buffer,
    layouts: [vk::DescriptorSetLayout; 3],
    pipeline_layouts: [vk::PipelineLayout; 3],
    pipelines: [vk::Pipeline; 3],
}

// Handles are only used by the render thread. The lock around the scene keeps the compiler satisfied.
unsafe impl Send for Scene {}

/// Vulkan objects of one frame, borrowed from the game: command buffer, then image views and samplers.
pub struct Targets {
    pub commands: u64,
    pub depth: u64,
    pub atlas: u64,
    pub sampler: u64,
    pub current: u64,
    pub history: u64,
    pub result: u64,
    pub width: u32,
    pub height: u32,
}

const DECODE: usize = 0;
const TRACE: usize = 1;
const FILTER: usize = 2;

impl Scene {
    /// # Safety
    /// Handles belong to one live device with ray queries and buffer addresses enabled. Render thread only.
    pub unsafe fn new(args: [i64; 4], shaders: [&[u8]; 3]) -> Result<Self> {
        if args.contains(&0) {
            return Err("Invalid ray scene handles".into());
        }
        let [loader, instance, physical, device] = args.map(|v| v as u64);
        unsafe {
            let entry = ash::StaticFn {
                get_instance_proc_addr: mem::transmute::<usize, vk::PFN_vkGetInstanceProcAddr>(
                    loader as usize,
                ),
            };
            let instance = ash::Instance::load(&entry, vk::Instance::from_raw(instance));
            let physical = vk::PhysicalDevice::from_raw(physical);
            let device = vk::Device::from_raw(device);
            for name in [
                c"vkCreateAccelerationStructureKHR",
                c"vkCmdBuildAccelerationStructuresKHR",
                c"vkGetBufferDeviceAddress",
            ] {
                if instance
                    .get_device_proc_addr(device, name.as_ptr())
                    .is_none()
                {
                    return Err(format!("Missing {name:?}"));
                }
            }
            let mut limits = vk::PhysicalDeviceAccelerationStructurePropertiesKHR::default();
            let mut props = vk::PhysicalDeviceProperties2::default().push_next(&mut limits);
            instance.get_physical_device_properties2(physical, &mut props);
            let dev = ash::Device::load(instance.fp_v1_0(), device);
            let mut scene = Self {
                rt: acceleration_structure::Device::new(&instance, &dev),
                dev,
                memory: instance.get_physical_device_memory_properties(physical),
                alignment: u64::from(limits.min_acceleration_structure_scratch_offset_alignment)
                    .max(256),
                max_instances: limits.max_instance_count,
                blocks: Vec::new(),
                meshes: HashMap::new(),
                frames: Vec::new(),
                indices: Buffer::default(),
                indices_ready: false,
                scratch: Buffer::default(),
                layouts: Default::default(),
                pipeline_layouts: Default::default(),
                pipelines: Default::default(),
            };
            for (i, code) in shaders.into_iter().enumerate() {
                scene.pipeline(i, code)?;
            }
            Ok(scene)
        }
    }

    unsafe fn pipeline(&mut self, i: usize, code: &[u8]) -> Result<()> {
        use vk::DescriptorType as T;
        let (words, rest) = code.as_chunks::<4>();
        let words: Vec<u32> = words.iter().map(|b| u32::from_le_bytes(*b)).collect();
        if !rest.is_empty() || words.first() != Some(&0x0723_0203) {
            return Err("Invalid ray scene shader".into());
        }
        let types: &[(u32, T)] = match i {
            DECODE => &[(0, T::UNIFORM_TEXEL_BUFFER)],
            TRACE => &[
                (0, T::UNIFORM_BUFFER),
                (1, T::COMBINED_IMAGE_SAMPLER),
                (2, T::COMBINED_IMAGE_SAMPLER),
                (3, T::STORAGE_IMAGE),
                (4, T::COMBINED_IMAGE_SAMPLER),
                (5, T::ACCELERATION_STRUCTURE_KHR),
                (6, T::STORAGE_BUFFER),
            ],
            _ => &[
                (0, T::UNIFORM_BUFFER),
                (1, T::COMBINED_IMAGE_SAMPLER),
                (3, T::STORAGE_IMAGE),
                (4, T::COMBINED_IMAGE_SAMPLER),
            ],
        };
        let bindings: Vec<_> = types
            .iter()
            .map(|(slot, ty)| {
                vk::DescriptorSetLayoutBinding::default()
                    .binding(*slot)
                    .descriptor_type(*ty)
                    .descriptor_count(1)
                    .stage_flags(vk::ShaderStageFlags::COMPUTE)
            })
            .collect();
        let push = [vk::PushConstantRange::default()
            .stage_flags(vk::ShaderStageFlags::COMPUTE)
            .size(20)];
        unsafe {
            let d = &self.dev;
            self.layouts[i] = api(d.create_descriptor_set_layout(
                &vk::DescriptorSetLayoutCreateInfo::default().bindings(&bindings),
                None,
            ))?;
            let sets = [self.layouts[i]];
            let mut info = vk::PipelineLayoutCreateInfo::default().set_layouts(&sets);
            if i == DECODE {
                info = info.push_constant_ranges(&push);
            }
            self.pipeline_layouts[i] = api(d.create_pipeline_layout(&info, None))?;
            let module = api(
                d.create_shader_module(&vk::ShaderModuleCreateInfo::default().code(&words), None)
            )?;
            let stage = vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::COMPUTE)
                .module(module)
                .name(c"main");
            let made = d.create_compute_pipelines(
                vk::PipelineCache::null(),
                &[vk::ComputePipelineCreateInfo::default()
                    .stage(stage)
                    .layout(self.pipeline_layouts[i])],
                None,
            );
            d.destroy_shader_module(module, None);
            self.pipelines[i] =
                made.map_err(|(_, e)| format!("Ray scene pipeline error {}", e.as_raw()))?[0];
        }
        Ok(())
    }

    unsafe fn buffer(&self, size: u64, usage: vk::BufferUsageFlags, host: bool) -> Result<Buffer> {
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
            let index = (0..self.memory.memory_type_count)
                .find(|&i| {
                    req.memory_type_bits & (1 << i) != 0
                        && self.memory.memory_types[i as usize]
                            .property_flags
                            .contains(flags)
                })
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

    unsafe fn free(&self, b: Buffer) {
        unsafe {
            self.dev.destroy_buffer(b.handle, None);
            self.dev.free_memory(b.memory, None);
        }
    }

    /// A range for one mesh, or None when the budget is spent.
    unsafe fn allocate(&mut self, size: u64) -> Result<Option<(usize, u64)>> {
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

    unsafe fn drop_mesh(&mut self, mesh: Mesh) {
        unsafe {
            self.rt.destroy_acceleration_structure(mesh.handle, None);
        }
        self.blocks[mesh.block].free.give(mesh.offset, mesh.size);
    }

    /// The game has finished the submission that used this frame.
    pub fn retire(&mut self, frame: usize) {
        let Some(f) = self.frames.get_mut(frame) else {
            return;
        };
        f.busy = false;
        let retired = mem::take(&mut f.retired);
        let views = mem::take(&mut f.views);
        unsafe {
            for view in views {
                self.dev.destroy_buffer_view(view, None);
            }
            for mesh in retired {
                self.drop_mesh(mesh);
            }
        }
    }

    /// Sections in the scene and the bytes behind them.
    pub fn stats(&self) -> [i64; 2] {
        let free: u64 = self
            .blocks
            .iter()
            .flat_map(|b| &b.free.0)
            .map(|r| r.1)
            .sum();
        let all: u64 = self.blocks.iter().map(|b| b.buffer.size).sum();
        [self.meshes.len() as i64, (all - free) as i64]
    }

    unsafe fn barrier(&self, cmd: vk::CommandBuffer) {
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
    unsafe fn slot(&mut self, instances: u32) -> Result<usize> {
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
                    (T::UNIFORM_BUFFER, 2),
                    (T::COMBINED_IMAGE_SAMPLER, 5),
                    (T::STORAGE_IMAGE, 2),
                    (T::ACCELERATION_STRUCTURE_KHR, 1),
                    (T::STORAGE_BUFFER, 1),
                ]
                .map(|(ty, descriptor_count)| vk::DescriptorPoolSize {
                    ty,
                    descriptor_count,
                });
                self.frames[index].pool = api(self.dev.create_descriptor_pool(
                    &vk::DescriptorPoolCreateInfo::default()
                        .max_sets(66)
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
                let host = self.buffer(
                    512 + u64::from(capacity) * 72,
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

    unsafe fn set(&self, frame: usize, i: usize) -> Result<vk::DescriptorSet> {
        let layouts = [self.layouts[i]];
        unsafe {
            Ok(api(self.dev.allocate_descriptor_sets(
                &vk::DescriptorSetAllocateInfo::default()
                    .descriptor_pool(self.frames[frame].pool)
                    .set_layouts(&layouts),
            ))?[0])
        }
    }

    /// Record decoding, builds, the scene of this frame and both screen passes. Returns the frame slot.
    /// The slot stays busy until [retire], also when recording stops halfway.
    /// # Safety
    /// Render thread, outside render passes. Every handle lives until the game retires this submission.
    pub unsafe fn record(
        &mut self,
        rows: &[[i64; ROW]],
        offset: [f32; 3],
        block: &[u8; FRAME],
        t: &Targets,
    ) -> (Option<usize>, Result<()>) {
        let mut rows: Vec<Row> = rows.iter().filter_map(Row::parse).collect();
        let count = (rows.len() as u64).min(self.max_instances) as u32;
        let frame = match unsafe { self.slot(count) } {
            Ok(frame) => frame,
            Err(e) => return (None, Err(e)),
        };
        self.frames[frame].busy = true;
        let result = unsafe { self.fill(frame, &mut rows, offset, block, t) };
        (Some(frame), result)
    }

    unsafe fn fill(
        &mut self,
        frame: usize,
        rows: &mut [Row],
        offset: [f32; 3],
        block: &[u8; FRAME],
        t: &Targets,
    ) -> Result<()> {
        use vk::BufferUsageFlags as U;
        let cmd = vk::CommandBuffer::from_raw(t.commands);
        unsafe {
            self.barrier(cmd);
            if self.scratch.size == 0 {
                self.scratch = self.buffer(SCRATCH + self.alignment, U::STORAGE_BUFFER, false)?;
            }
            if self.indices.size == 0 {
                let bytes = u64::from(MAX_FACES) * 24;
                self.indices = self.buffer(
                    bytes,
                    U::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR,
                    true,
                )?;
            }
            if !self.indices_ready {
                let out = self.indices.mapped as *mut [u32; 6];
                for face in 0..MAX_FACES {
                    out.add(face as usize)
                        .write([0, 1, 2, 2, 3, 0].map(|i| face * 4 + i));
                }
                self.indices_ready = true;
            }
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
            self.screen(cmd, frame, t)?;
        }
        Ok(())
    }

    unsafe fn build(&mut self, cmd: vk::CommandBuffer, frame: usize, chosen: &[Row]) -> Result<()> {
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
                let size = (body + u64::from(row.faces) * 4 * VERTEX).next_multiple_of(256);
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
                .cmd_bind_pipeline(cmd, vk::PipelineBindPoint::COMPUTE, self.pipelines[DECODE]);
            for (row, _) in &made {
                let set = match views.get(&row.buffer) {
                    Some(set) => *set,
                    None => {
                        let set = self.source(frame, row.buffer)?;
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
                let mut push = [0; 20];
                push[..8].copy_from_slice(&target.to_ne_bytes());
                push[8..12].copy_from_slice(&row.start.to_ne_bytes());
                push[12..16].copy_from_slice(&row.models.to_ne_bytes());
                push[16..].copy_from_slice(&row.faces.to_ne_bytes());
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

    fn triangles(&self, row: &Row, vertices: u64) -> vk::AccelerationStructureGeometryKHR<'static> {
        let triangles = vk::AccelerationStructureGeometryTrianglesDataKHR::default()
            .vertex_format(vk::Format::R32G32B32_SFLOAT)
            .vertex_stride(VERTEX)
            .max_vertex(row.faces * 4 - 1)
            .vertex_data(vk::DeviceOrHostAddressConstKHR {
                device_address: vertices,
            })
            .index_type(vk::IndexType::UINT32)
            .index_data(vk::DeviceOrHostAddressConstKHR {
                device_address: self.indices.address,
            });
        vk::AccelerationStructureGeometryKHR::default()
            .geometry_type(vk::GeometryTypeKHR::TRIANGLES)
            .flags(if row.cutout {
                vk::GeometryFlagsKHR::NO_DUPLICATE_ANY_HIT_INVOCATION
            } else {
                vk::GeometryFlagsKHR::OPAQUE
            })
            .geometry(vk::AccelerationStructureGeometryDataKHR { triangles })
    }

    /// Descriptor set that reads one of the game's face buffers.
    unsafe fn source(&mut self, frame: usize, buffer: u64) -> Result<vk::DescriptorSet> {
        if self.frames[frame].views.len() >= 64 {
            return Err("Too many terrain buffers".into());
        }
        unsafe {
            let view = api(self.dev.create_buffer_view(
                &vk::BufferViewCreateInfo::default()
                    .buffer(vk::Buffer::from_raw(buffer))
                    .format(vk::Format::R32G32B32A32_UINT)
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

    unsafe fn top(
        &mut self,
        cmd: vk::CommandBuffer,
        frame: usize,
        rows: &[Row],
        offset: [f32; 3],
    ) -> Result<()> {
        let f = &self.frames[frame];
        let instances = (f.host.mapped + 512) as *mut vk::AccelerationStructureInstanceKHR;
        let addresses = (f.host.mapped + 512 + f.capacity as usize * 64) as *mut u64;
        let mut count = 0;
        for row in rows {
            let Some(mesh) = self.meshes.get(&row.id) else {
                continue;
            };
            if count >= f.capacity {
                break;
            }
            let at = [0, 1, 2].map(|i| row.origin[i] as f32 + offset[i]);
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
                            device_handle: mesh.address,
                        },
                    });
                addresses.add(count as usize).write(mesh.vertices);
            }
            count += 1;
        }
        let geometry = [instances_at(f.host.address + 512)];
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

    unsafe fn screen(&self, cmd: vk::CommandBuffer, frame: usize, t: &Targets) -> Result<()> {
        use vk::DescriptorType as T;
        let f = &self.frames[frame];
        let image = |view: u64| {
            [vk::DescriptorImageInfo::default()
                .image_view(vk::ImageView::from_raw(view))
                .sampler(vk::Sampler::from_raw(t.sampler))
                .image_layout(vk::ImageLayout::GENERAL)]
        };
        let uniform = [vk::DescriptorBufferInfo::default()
            .buffer(f.host.handle)
            .range(FRAME as u64)];
        let sections = [vk::DescriptorBufferInfo::default()
            .buffer(f.host.handle)
            .offset(512 + u64::from(f.capacity) * 64)
            .range(vk::WHOLE_SIZE)];
        let (depth, atlas) = (image(t.depth), image(t.atlas));
        let (current, history, result) = (image(t.current), image(t.history), image(t.result));
        let tops = [f.top];
        let point = vk::PipelineBindPoint::COMPUTE;
        for i in [TRACE, FILTER] {
            unsafe {
                let set = self.set(frame, i)?;
                let write = |slot: u32, ty: T| {
                    vk::WriteDescriptorSet::default()
                        .dst_set(set)
                        .dst_binding(slot)
                        .descriptor_type(ty)
                };
                let mut scene = vk::WriteDescriptorSetAccelerationStructureKHR::default()
                    .acceleration_structures(&tops);
                let trace = i == TRACE;
                let mut writes = vec![
                    write(0, T::UNIFORM_BUFFER).buffer_info(&uniform),
                    write(1, T::COMBINED_IMAGE_SAMPLER).image_info(&depth),
                    write(3, T::STORAGE_IMAGE).image_info(if trace { &current } else { &result }),
                    write(4, T::COMBINED_IMAGE_SAMPLER).image_info(if trace {
                        &history
                    } else {
                        &current
                    }),
                ];
                if trace {
                    writes.push(write(2, T::COMBINED_IMAGE_SAMPLER).image_info(&atlas));
                    writes.push(
                        write(5, T::ACCELERATION_STRUCTURE_KHR)
                            .descriptor_count(1)
                            .push_next(&mut scene),
                    );
                    writes.push(write(6, T::STORAGE_BUFFER).buffer_info(&sections));
                }
                self.dev.update_descriptor_sets(&writes, &[]);
                self.dev.cmd_bind_pipeline(cmd, point, self.pipelines[i]);
                self.dev.cmd_bind_descriptor_sets(
                    cmd,
                    point,
                    self.pipeline_layouts[i],
                    0,
                    &[set],
                    &[],
                );
                self.dev
                    .cmd_dispatch(cmd, t.width.div_ceil(8), t.height.div_ceil(8), 1);
                self.barrier(cmd);
            }
        }
        Ok(())
    }
}

fn instances_at(address: u64) -> vk::AccelerationStructureGeometryKHR<'static> {
    let instances = vk::AccelerationStructureGeometryInstancesDataKHR::default().data(
        vk::DeviceOrHostAddressConstKHR {
            device_address: address,
        },
    );
    vk::AccelerationStructureGeometryKHR::default()
        .geometry_type(vk::GeometryTypeKHR::INSTANCES)
        .geometry(vk::AccelerationStructureGeometryDataKHR { instances })
}

fn top_level<'a>(
    geometry: &'a [vk::AccelerationStructureGeometryKHR<'a>],
) -> vk::AccelerationStructureBuildGeometryInfoKHR<'a> {
    vk::AccelerationStructureBuildGeometryInfoKHR::default()
        .ty(vk::AccelerationStructureTypeKHR::TOP_LEVEL)
        .mode(vk::BuildAccelerationStructureModeKHR::BUILD)
        .flags(vk::BuildAccelerationStructureFlagsKHR::PREFER_FAST_TRACE)
        .geometries(geometry)
}

fn bottom_level<'a>(
    geometry: &'a [vk::AccelerationStructureGeometryKHR<'a>],
) -> vk::AccelerationStructureBuildGeometryInfoKHR<'a> {
    top_level(geometry).ty(vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL)
}

impl Drop for Scene {
    // The client only drops a scene after its last submission has retired.
    fn drop(&mut self) {
        for i in 0..self.frames.len() {
            self.retire(i);
        }
        let meshes: Vec<Mesh> = self.meshes.drain().map(|(_, m)| m).collect();
        unsafe {
            for mesh in meshes {
                self.drop_mesh(mesh);
            }
            for f in &self.frames {
                self.rt.destroy_acceleration_structure(f.top, None);
                self.dev.destroy_descriptor_pool(f.pool, None);
                for b in [f.host, f.storage, f.scratch] {
                    self.free(b);
                }
            }
            for block in &self.blocks {
                self.free(block.buffer);
            }
            self.free(self.indices);
            self.free(self.scratch);
            for i in 0..3 {
                self.dev.destroy_pipeline(self.pipelines[i], None);
                self.dev
                    .destroy_pipeline_layout(self.pipeline_layouts[i], None);
                self.dev
                    .destroy_descriptor_set_layout(self.layouts[i], None);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(id: i64, faces: i64, x: i64) -> [i64; ROW] {
        [id, 7, 0, 64, faces << 1, x, -8, -8]
    }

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

    #[test]
    fn rows_reject_empty_oversized_and_broken_sections() {
        assert!(Row::parse(&row(1, 6, 0)).is_some_and(|r| r.faces == 6 && !r.cutout));
        assert!(Row::parse(&row(1, 0, 0)).is_none());
        assert!(Row::parse(&row(1, i64::from(MAX_FACES) + 1, 0)).is_none());
        let mut broken = row(1, 6, 0);
        broken[1] = 0;
        assert!(Row::parse(&broken).is_none());
        broken = row(1, 6, 0);
        broken[2] = -1;
        assert!(Row::parse(&broken).is_none());
    }

    #[test]
    fn builds_take_missing_sections_nearest_first_within_the_budget() {
        let big = i64::from(FACES_PER_FRAME) / 2;
        let mut rows: Vec<Row> = [
            row(1, big, 160),
            row(2, big, -8),
            row(3, 5, 16),
            row(4, big, 32),
        ]
        .iter()
        .filter_map(Row::parse)
        .collect();
        let ids = |rows: Vec<Row>| rows.iter().map(|r| r.id).collect::<Vec<_>>();
        assert_eq!(ids(choose(&mut rows, |id| id == 2)), [3, 4]);
        assert_eq!(ids(choose(&mut rows, |_| false)), [2, 3]);
        assert!(choose(&mut rows, |_| true).is_empty());
    }

    #[test]
    fn frame_block_holds_the_shader_layout() {
        assert_eq!(FRAME, 4 * 64 + 3 * 16);
        assert_eq!(mem::size_of::<vk::AccelerationStructureInstanceKHR>(), 64);
    }
}
