//! Terrain and objects for hardware ray queries. The render thread records every command into the game's own command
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
/// Four corners, then tint, light and material of the face.
const FACE: u64 = 5 * VERTEX;
/// Longs per section layer: id, buffer, first texel, model texel, faces and flags, x, y, z.
pub const ROW: usize = 8;
pub const MAX_ROWS: usize = 65536;
/// Bytes of the shader's Frame block.
pub const FRAME: usize = 480;
/// Floats per light: position from the camera's block, then material and level.
pub const LIGHT: usize = 8;
pub const MAX_LIGHTS: usize = 512;
/// The light grid: cells of eight blocks around the camera, each with a count and up to 15 lights.
const CELLS: usize = 16;
const CELL: usize = 16;
const GRID_BYTES: usize = CELLS * CELLS * CELLS * CELL * 4;
/// Bytes in front of the instances: frame block, lights, light grid.
const HEAD: usize = 512 + MAX_LIGHTS * LIGHT * 4 + GRID_BYTES;
/// Longs before and per screen pass: program, constant, width, height, sampled and stored views.
pub const PASS_HEAD: usize = 4;
pub const SAMPLED: usize = 11;
pub const STORED: usize = 2;
pub const PASS: usize = 4 + SAMPLED + STORED;
pub const MAX_PASSES: usize = 12;
/// Longs per batch of objects: buffer, first word, words per vertex, faces, places of the vertex parts, texture and flags.
pub const OBJECT: usize = 6;
pub const MAX_OBJECTS: usize = 1024;
/// Faces of mobs and other objects per frame. Later batches stay out of the scene.
pub const OBJECT_FACES: u32 = 65_536;
/// Textures that rays can read besides the block atlas.
pub const SKINS: usize = 64;
/// Tags of the player whose eyes the camera uses, one bit each.
pub const OWN: usize = 4;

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

/// Everything that moves, rebuilt every frame in the space of the camera.
#[derive(Default)]
struct Objects {
    /// Decoded faces, then the structure.
    storage: Buffer,
    handle: vk::AccelerationStructureKHR,
    address: u64,
    scratch: Buffer,
    capacity: u32,
    faces: u32,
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
    objects: Objects,
    /// Borrowed from the game for this submission.
    skins: Vec<vk::ImageView>,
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

/// Quads of one draw call of the game.
#[derive(Clone, Copy, Debug, PartialEq)]
struct Batch {
    buffer: u64,
    first: i32,
    stride: i32,
    faces: u32,
    parts: i32,
    kind: i32,
}

impl Batch {
    fn parse(row: &[i64; OBJECT]) -> Option<Self> {
        Some(Self {
            buffer: row[0] as u64,
            first: i32::try_from(row[1]).ok()?,
            stride: i32::try_from(row[2]).ok()?,
            faces: u32::try_from(row[3]).ok()?,
            parts: row[4] as i32,
            kind: i32::try_from(row[5]).ok()?,
        })
        .filter(|b| {
            b.buffer != 0
                && b.first >= 0
                && (3..=64).contains(&b.stride)
                && b.faces > 0
                && (0..=SKINS as i32).contains(&(b.kind & 0xff))
        })
    }
}

/// Batches within the budget, the last one cut to fit.
fn fit(rows: &[[i64; OBJECT]]) -> Vec<Batch> {
    let mut left = OBJECT_FACES;
    rows.iter()
        .filter_map(Batch::parse)
        .map_while(|mut b| {
            b.faces = b.faces.min(left);
            left -= b.faces;
            (b.faces > 0).then_some(b)
        })
        .collect()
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

/// Lists for every cell the lights that reach it, the strongest first when there are too many.
fn grid(lights: &[[f32; LIGHT]]) -> Vec<u32> {
    let mut cells = vec![0u32; CELLS * CELLS * CELLS * CELL];
    let half = (CELLS * 8 / 2) as f32;
    let mut scores = vec![0f32; cells.len()];
    for (index, light) in lights.iter().enumerate() {
        let reach = light[4];
        if !(reach > 0.0 && light[..3].iter().all(|v| v.is_finite())) {
            continue;
        }
        let range = [0, 1, 2].map(|i| {
            let cell = |v: f32| ((light[i] + half + v) / 8.0).floor().clamp(-1.0, 16.0) as i32;
            cell(-reach).max(0)..=cell(reach).min(CELLS as i32 - 1)
        });
        for z in range[2].clone() {
            for y in range[1].clone() {
                for x in range[0].clone() {
                    let far: f32 = [x, y, z]
                        .iter()
                        .zip(light)
                        .map(|(c, p)| {
                            let low = *c as f32 * 8.0 - half;
                            (low - p).max(p - low - 8.0).max(0.0).powi(2)
                        })
                        .sum();
                    if far > reach * reach {
                        continue;
                    }
                    let at = ((z as usize * CELLS + y as usize) * CELLS + x as usize) * CELL;
                    let score = reach / (far + 1.0);
                    let count = cells[at] as usize;
                    let slot = if count < CELL - 1 {
                        cells[at] += 1;
                        count + 1
                    } else {
                        let weakest = (at + 1..at + CELL)
                            .min_by(|a, b| scores[*a].total_cmp(&scores[*b]))
                            .unwrap_or(at + 1);
                        if scores[weakest] >= score {
                            continue;
                        }
                        weakest - at
                    };
                    cells[at + slot] = index as u32;
                    scores[at + slot] = score;
                }
            }
        }
    }
    cells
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
    /// Material and light level per block state, read while decoding.
    table: Buffer,
    states: u32,
    lights: Vec<[f32; LIGHT]>,
    grid: Vec<u32>,
    /// For the decode program, then the one all screen programs share.
    layouts: [vk::DescriptorSetLayout; 2],
    pipeline_layouts: [vk::PipelineLayout; 2],
    /// For terrain, then for objects.
    decode: [vk::Pipeline; 2],
    screens: Vec<vk::Pipeline>,
}

// Handles are only used by the render thread. The lock around the scene keeps the compiler satisfied.
unsafe impl Send for Scene {}

const DECODE: usize = 0;
const SCREEN: usize = 1;
/// Bytes of push constants, enough for either decode program.
const PUSH: usize = 64;
const SKIN_SLOT: u32 = (4 + SAMPLED + STORED) as u32;

impl Scene {
    /// # Safety
    /// Handles belong to one live device with ray queries and buffer addresses enabled. Render thread only.
    pub unsafe fn new(
        args: [i64; 4],
        table: &[i32],
        decode: [&[u8]; 2],
        screens: &[Vec<u8>],
    ) -> Result<Self> {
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
                table: Buffer::default(),
                states: table.len() as u32,
                lights: Vec::new(),
                grid: grid(&[]),
                decode: Default::default(),
                screens: Vec::new(),
            };
            scene.layout()?;
            for (i, code) in decode.into_iter().enumerate() {
                scene.decode[i] = scene.pipeline(DECODE, code)?;
            }
            for code in screens {
                let pipeline = scene.pipeline(SCREEN, code)?;
                scene.screens.push(pipeline);
            }
            scene.table = scene.buffer(
                (table.len().max(1) * 4) as u64,
                vk::BufferUsageFlags::STORAGE_BUFFER,
                true,
            )?;
            ptr::copy_nonoverlapping(table.as_ptr(), scene.table.mapped as *mut i32, table.len());
            Ok(scene)
        }
    }

    unsafe fn layout(&mut self) -> Result<()> {
        use vk::DescriptorType as T;
        let screen: Vec<(u32, T)> = [
            (0, T::UNIFORM_BUFFER),
            (1, T::ACCELERATION_STRUCTURE_KHR),
            (2, T::STORAGE_BUFFER),
            (3, T::STORAGE_BUFFER),
        ]
        .into_iter()
        .chain((0..SAMPLED).map(|i| (4 + i as u32, T::COMBINED_IMAGE_SAMPLER)))
        .chain((0..STORED).map(|i| ((4 + SAMPLED + i) as u32, T::STORAGE_IMAGE)))
        .chain([(SKIN_SLOT, T::COMBINED_IMAGE_SAMPLER)])
        .collect();
        for (i, types) in [vec![(0, T::UNIFORM_TEXEL_BUFFER)], screen]
            .iter()
            .enumerate()
        {
            let bindings: Vec<_> = types
                .iter()
                .map(|(slot, ty)| {
                    vk::DescriptorSetLayoutBinding::default()
                        .binding(*slot)
                        .descriptor_type(*ty)
                        .descriptor_count(if *slot == SKIN_SLOT { SKINS as u32 } else { 1 })
                        .stage_flags(vk::ShaderStageFlags::COMPUTE)
                })
                .collect();
            let push = [vk::PushConstantRange::default()
                .stage_flags(vk::ShaderStageFlags::COMPUTE)
                .size(PUSH as u32)];
            unsafe {
                self.layouts[i] = api(self.dev.create_descriptor_set_layout(
                    &vk::DescriptorSetLayoutCreateInfo::default().bindings(&bindings),
                    None,
                ))?;
                let sets = [self.layouts[i]];
                self.pipeline_layouts[i] = api(self.dev.create_pipeline_layout(
                    &vk::PipelineLayoutCreateInfo::default()
                        .set_layouts(&sets)
                        .push_constant_ranges(&push),
                    None,
                ))?;
            }
        }
        Ok(())
    }

    unsafe fn pipeline(&self, layout: usize, code: &[u8]) -> Result<vk::Pipeline> {
        let (words, rest) = code.as_chunks::<4>();
        let words: Vec<u32> = words.iter().map(|b| u32::from_le_bytes(*b)).collect();
        if !rest.is_empty() || words.first() != Some(&0x0723_0203) {
            return Err("Invalid ray scene shader".into());
        }
        unsafe {
            let d = &self.dev;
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
                    .layout(self.pipeline_layouts[layout])],
                None,
            );
            d.destroy_shader_module(module, None);
            Ok(made.map_err(|(_, e)| format!("Ray scene pipeline error {}", e.as_raw()))?[0])
        }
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
        f.skins.clear();
        f.objects.faces = 0;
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

    /// Sections in the scene, the bytes behind them and the faces of objects in a frame.
    pub fn stats(&self, frame: Option<usize>) -> [i64; 3] {
        let free: u64 = self
            .blocks
            .iter()
            .flat_map(|b| &b.free.0)
            .map(|r| r.1)
            .sum();
        let all: u64 = self.blocks.iter().map(|b| b.buffer.size).sum();
        let faces = frame.map_or(0, |i| self.frames[i].objects.faces);
        [
            self.meshes.len() as i64,
            (all - free) as i64,
            i64::from(faces),
        ]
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

    unsafe fn fill(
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

    fn triangles(&self, row: &Row, vertices: u64) -> vk::AccelerationStructureGeometryKHR<'static> {
        self.quads(row.faces, row.cutout, vertices)
    }

    fn quads(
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

    /// Decode the quads the game drew and build one structure from them.
    /// # Safety
    /// As [record]. The slot is not in use by the GPU.
    unsafe fn move_objects(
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

    unsafe fn drop_objects(&self, objects: Objects) {
        unsafe {
            self.rt.destroy_acceleration_structure(objects.handle, None);
            self.free(objects.storage);
            self.free(objects.scratch);
        }
    }

    /// The same six indices for every face, shared by all structures.
    unsafe fn prepare_indices(&mut self) -> Result<()> {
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

    /// Descriptor set that reads one of the game's face buffers.
    unsafe fn source(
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

    unsafe fn top(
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

    /// Record screen programs that trace the scene of a recorded frame.
    /// The head holds the command buffer, then samplers for nearest, smooth and repeating reads.
    /// # Safety
    /// Render thread, outside render passes, before [retire] for this frame. Views live as long as the submission.
    pub unsafe fn screen(
        &self,
        frame: usize,
        head: &[i64; PASS_HEAD],
        passes: &[[i64; PASS]],
    ) -> Result<()> {
        use vk::DescriptorType as T;
        let f = self
            .frames
            .get(frame)
            .filter(|f| f.busy)
            .ok_or("Unknown ray frame")?;
        let cmd = vk::CommandBuffer::from_raw(head[0] as u64);
        let part = |offset: u64, range: u64| {
            [vk::DescriptorBufferInfo::default()
                .buffer(f.host.handle)
                .offset(offset)
                .range(range)]
        };
        let uniform = part(0, FRAME as u64);
        let lights = part(512, (HEAD - 512) as u64);
        let sections = part(HEAD as u64 + u64::from(f.capacity) * 64, vk::WHOLE_SIZE);
        let tops = [f.top];
        let point = vk::PipelineBindPoint::COMPUTE;
        for pass in passes {
            let pipeline = *usize::try_from(pass[0])
                .ok()
                .and_then(|i| self.screens.get(i))
                .ok_or("Unknown ray program")?;
            let images: Vec<_> = pass[4..]
                .iter()
                .enumerate()
                .map(|(i, view)| {
                    // The last two sampled views are the sky and the noise.
                    let sampler = match i {
                        9 => head[2],
                        10 => head[3],
                        _ => head[1],
                    };
                    [vk::DescriptorImageInfo::default()
                        .image_view(vk::ImageView::from_raw(*view as u64))
                        .sampler(vk::Sampler::from_raw(sampler as u64))
                        .image_layout(vk::ImageLayout::GENERAL)]
                })
                .collect();
            // Every slot needs a valid image. The atlas fills the rest.
            let skins: Vec<_> = (0..SKINS)
                .map(|i| match f.skins.get(i) {
                    Some(view) => vk::DescriptorImageInfo {
                        image_view: *view,
                        ..images[2][0]
                    },
                    None => images[2][0],
                })
                .collect();
            unsafe {
                let set = self.set(frame, SCREEN)?;
                let write = |slot: u32, ty: T| {
                    vk::WriteDescriptorSet::default()
                        .dst_set(set)
                        .dst_binding(slot)
                        .descriptor_type(ty)
                };
                let mut scene = vk::WriteDescriptorSetAccelerationStructureKHR::default()
                    .acceleration_structures(&tops);
                let mut writes = vec![
                    write(0, T::UNIFORM_BUFFER).buffer_info(&uniform),
                    write(1, T::ACCELERATION_STRUCTURE_KHR)
                        .descriptor_count(1)
                        .push_next(&mut scene),
                    write(2, T::STORAGE_BUFFER).buffer_info(&sections),
                    write(3, T::STORAGE_BUFFER).buffer_info(&lights),
                ];
                for (i, image) in images.iter().enumerate() {
                    let ty = if i < SAMPLED {
                        T::COMBINED_IMAGE_SAMPLER
                    } else {
                        T::STORAGE_IMAGE
                    };
                    writes.push(write(4 + i as u32, ty).image_info(image));
                }
                writes.push(write(SKIN_SLOT, T::COMBINED_IMAGE_SAMPLER).image_info(&skins));
                self.dev.update_descriptor_sets(&writes, &[]);
                self.dev.cmd_bind_pipeline(cmd, point, pipeline);
                let layout = self.pipeline_layouts[SCREEN];
                self.dev
                    .cmd_bind_descriptor_sets(cmd, point, layout, 0, &[set], &[]);
                let push = (pass[1] as i32).to_ne_bytes();
                self.dev
                    .cmd_push_constants(cmd, layout, vk::ShaderStageFlags::COMPUTE, 0, &push);
                let groups = |size: i64| (size.clamp(1, 16384) as u32).div_ceil(8);
                self.dev
                    .cmd_dispatch(cmd, groups(pass[2]), groups(pass[3]), 1);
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

/// Rebuilt every frame, so building matters more than tracing.
fn moving<'a>(
    geometry: &'a [vk::AccelerationStructureGeometryKHR<'a>],
) -> vk::AccelerationStructureBuildGeometryInfoKHR<'a> {
    bottom_level(geometry).flags(vk::BuildAccelerationStructureFlagsKHR::PREFER_FAST_BUILD)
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
            for f in mem::take(&mut self.frames) {
                self.drop_objects(f.objects);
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
            self.free(self.table);
            for pipeline in self.screens.iter().chain(&self.decode) {
                self.dev.destroy_pipeline(*pipeline, None);
            }
            for i in 0..2 {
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
    fn batches_are_checked_and_cut_to_the_budget() {
        let batch = |faces: i64| [9, 36, 9, faces, 0, 1];
        let many = i64::from(OBJECT_FACES) - 10;
        let kept = fit(&[batch(many), batch(0), batch(30), batch(5)]);
        assert_eq!(
            kept.iter().map(|b| i64::from(b.faces)).collect::<Vec<_>>(),
            [many, 10]
        );
        for (at, value) in [
            (0, 0),
            (1, -1),
            (2, 2),
            (2, 65),
            (3, -4),
            (5, SKINS as i64 + 1),
            (5, 1 << 40),
        ] {
            let mut broken = batch(6);
            broken[at] = value;
            assert_eq!(Batch::parse(&broken), None, "{at} {value}");
        }
    }

    #[test]
    fn frame_block_holds_the_shader_layout() {
        assert_eq!(FRAME, 6 * 64 + 6 * 16);
        assert_eq!(HEAD % 256, 0);
        assert_eq!(mem::size_of::<vk::AccelerationStructureInstanceKHR>(), 64);
    }

    #[test]
    fn the_light_grid_lists_reachable_cells_and_keeps_the_strongest() {
        let light = |x: f32, reach: f32| [x, 0.5, 0.5, 0.0, reach, 0.0, 0.0, 0.0];
        let at = |x: usize| ((8 * CELLS + 8) * CELLS + x) * CELL;
        let cells = grid(&[light(0.5, 7.0), light(1000.0, 15.0), light(f32::NAN, 15.0)]);
        assert_eq!(cells[at(8)..][..2], [1, 0]);
        assert_eq!(cells[at(7)], 1);
        assert_eq!(cells[at(9)], 0);
        let mut many = vec![light(20.5, 14.0); 20];
        many.push(light(0.5, 15.0));
        let cells = grid(&many);
        assert_eq!(cells[at(8)], 15);
        assert!(cells[at(8) + 1..][..15].contains(&20));
    }
}
