//! Terrain and objects for hardware ray queries. The render thread records every command into the game's own command
//! buffer. The game reports when a frame has left the GPU, and only then its objects are reused or freed.
mod bridge;
mod build;
mod input;
mod memory;
mod objects;
mod screen;

use ash::{
    khr::acceleration_structure,
    vk::{self, Handle},
};
use build::bottom_level;
use input::{Batch, Row, choose, fit, grid};
use memory::Ranges;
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
