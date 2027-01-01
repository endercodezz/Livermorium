//! One NGX runtime and its DLSS features on the game's device. Every call comes from the render thread.
use super::{Frame, Shape, ngx::*};
use ash::vk::{self, Handle as _};
use std::{
    collections::HashMap,
    ffi::{CStr, c_void},
    mem::{self, transmute},
    ptr::{null, null_mut},
};

/// Motion and depth have the size of the color image, and depth is one at the near plane.
const MOTION_LOW_RES: i32 = 1 << 1;
const DEPTH_INVERTED: i32 = 1 << 3;
const HDR: i32 = 1 << 0;
const AUTO_EXPOSURE: i32 = 1 << 6;

fn names(count: u32, list: *const vk::ExtensionProperties) -> Result<String, String> {
    if count == 0 || list.is_null() {
        return Ok(String::new());
    }
    if count > 64 {
        return Err("Invalid extension list".into());
    }
    // NGX keeps the list until the process ends.
    unsafe { std::slice::from_raw_parts(list, count as usize) }
        .iter()
        .map(|e| {
            e.extension_name_as_c_str()
                .map_err(|e| e.to_string())
                .map(CStr::to_string_lossy)
        })
        .collect::<Result<Vec<_>, _>>()
        .map(|names| names.join(" "))
}

pub fn instance_extensions(library: &str, data: &str) -> Result<String, String> {
    let places = Box::new(Places::new(library, data));
    let (mut count, mut list) = (0, null_mut());
    check("Instance requirements", unsafe {
        NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements(
            &places.discovery(),
            &mut count,
            &mut list,
        )
    })?;
    names(count, list)
}

/// # Safety
/// `instance` and `physical` have to be live.
pub unsafe fn device_extensions(
    library: &str,
    data: &str,
    instance: i64,
    physical: i64,
) -> Result<String, String> {
    let places = Box::new(Places::new(library, data));
    let discovery = places.discovery();
    let instance = vk::Instance::from_raw(instance as u64);
    let physical = vk::PhysicalDevice::from_raw(physical as u64);
    let mut needs = Requirement {
        unsupported: 0,
        architecture: 0,
        system: [0; 255],
    };
    check("Requirements", unsafe {
        NVSDK_NGX_VULKAN_GetFeatureRequirements(instance, physical, &discovery, &mut needs)
    })?;
    for (flag, reason) in [
        (4, "This graphics card is not supported"),
        (2, "The graphics driver is too old"),
        (8, "The operating system is too old"),
        (!14, "The driver cannot check for DLSS"),
    ] {
        if needs.unsupported & flag != 0 {
            return Err(reason.into());
        }
    }
    let (mut count, mut list) = (0, null_mut());
    check("Device requirements", unsafe {
        NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements(
            instance, physical, &discovery, &mut count, &mut list,
        )
    })?;
    names(count, list)
}

pub struct Runtime {
    device: ash::Device,
    parameters: *mut Parameters,
    features: HashMap<i64, (*mut Handle, Shape)>,
    last: i64,
    /// NGX reads the folders again when it loads the library.
    _places: Box<Places>,
}

// The caller's lock guards every use, and the client only calls from the render thread.
unsafe impl Send for Runtime {}

impl Runtime {
    /// # Safety
    /// `args` are the loader function, instance, physical device and device of the running game.
    pub unsafe fn open(args: [i64; 4], library: &str, data: &str) -> Result<Self, String> {
        if args.contains(&0) {
            return Err("Missing Vulkan handle".into());
        }
        let [loader, instance, physical, device] = args;
        let (physical, device) = (
            vk::PhysicalDevice::from_raw(physical as u64),
            vk::Device::from_raw(device as u64),
        );
        unsafe {
            let get: vk::PFN_vkGetInstanceProcAddr = transmute(loader as usize);
            let entry = ash::StaticFn {
                get_instance_proc_addr: get,
            };
            let instance = ash::Instance::load(&entry, vk::Instance::from_raw(instance as u64));
            let places = Box::new(Places::new(library, data));
            places.init(
                instance.handle(),
                physical,
                device,
                (get, instance.fp_v1_0().get_device_proc_addr),
            )?;
            // From here on, dropping the runtime shuts NGX down.
            let mut made = Self {
                device: ash::Device::load(instance.fp_v1_0(), device),
                parameters: null_mut(),
                features: HashMap::new(),
                last: 0,
                _places: places,
            };
            check(
                "Capabilities",
                NVSDK_NGX_VULKAN_GetCapabilityParameters(&mut made.parameters),
            )?;
            let mut available = 0;
            let mut started = 1;
            let found = NVSDK_NGX_Parameter_GetI(
                made.parameters,
                c"SuperSampling.Available".as_ptr(),
                &mut available,
            );
            NVSDK_NGX_Parameter_GetI(
                made.parameters,
                c"SuperSampling.FeatureInitResult".as_ptr(),
                &mut started,
            );
            if available == 0 {
                check("DLSS", started)?;
                check("DLSS", found)?;
                return Err("The driver does not offer DLSS".into());
            }
            Ok(made)
        }
    }

    fn number(&self, name: &CStr, value: u32) {
        unsafe { NVSDK_NGX_Parameter_SetUI(self.parameters, name.as_ptr(), value) }
    }
    fn integer(&self, name: &CStr, value: i32) {
        unsafe { NVSDK_NGX_Parameter_SetI(self.parameters, name.as_ptr(), value) }
    }
    fn float(&self, name: &CStr, value: f32) {
        unsafe { NVSDK_NGX_Parameter_SetF(self.parameters, name.as_ptr(), value) }
    }
    fn resource(&self, name: &CStr, value: *mut Resource) {
        unsafe { NVSDK_NGX_Parameter_SetVoidPointer(self.parameters, name.as_ptr(), value.cast()) }
    }

    /// The render size for an output size, then the smallest and largest that the mode accepts.
    pub fn sizes(&self, width: u32, height: u32, quality: i32) -> Result<[u32; 6], String> {
        type Settings = unsafe extern "C" fn(*mut Parameters) -> i32;
        let mut callback: *mut c_void = null_mut();
        unsafe {
            NVSDK_NGX_Parameter_GetVoidPointer(
                self.parameters,
                c"DLSSOptimalSettingsCallback".as_ptr(),
                &mut callback,
            )
        };
        if callback.is_null() {
            return Err("The DLSS library is too old".into());
        }
        self.number(c"Width", width);
        self.number(c"Height", height);
        self.integer(c"PerfQualityValue", quality);
        self.integer(c"RTXValue", 0);
        check("Settings", unsafe {
            transmute::<*mut c_void, Settings>(callback)(self.parameters)
        })?;
        let read = |name: &CStr, other: u32| {
            let mut value = other;
            unsafe { NVSDK_NGX_Parameter_GetUI(self.parameters, name.as_ptr(), &mut value) };
            value
        };
        let (w, h) = (read(c"OutWidth", 0), read(c"OutHeight", 0));
        if w == 0 || h == 0 {
            return Err("This mode is not available at this size".into());
        }
        Ok([
            w,
            h,
            read(c"DLSS.Get.Dynamic.Min.Render.Width", w),
            read(c"DLSS.Get.Dynamic.Min.Render.Height", h),
            read(c"DLSS.Get.Dynamic.Max.Render.Width", w),
            read(c"DLSS.Get.Dynamic.Max.Render.Height", h),
        ])
    }

    /// Records the setup of a feature. It can be used in the same command buffer.
    ///
    /// # Safety
    /// `commands` has to be recording on this device, outside a render pass.
    pub unsafe fn create(&mut self, commands: i64, shape: Shape) -> Result<i64, String> {
        self.number(c"CreationNodeMask", 1);
        self.number(c"VisibilityNodeMask", 1);
        self.number(c"Width", shape.render[0]);
        self.number(c"Height", shape.render[1]);
        self.number(c"OutWidth", shape.output[0]);
        self.number(c"OutHeight", shape.output[1]);
        self.integer(c"PerfQualityValue", shape.quality);
        let range = if shape.hdr { HDR | AUTO_EXPOSURE } else { 0 };
        self.integer(
            c"DLSS.Feature.Create.Flags",
            MOTION_LOW_RES | DEPTH_INVERTED | range,
        );
        self.integer(c"DLSS.Enable.Output.Subrects", 0);
        let mut made = null_mut();
        check("Create", unsafe {
            NVSDK_NGX_VULKAN_CreateFeature1(
                self.device.handle(),
                vk::CommandBuffer::from_raw(commands as u64),
                SUPER_SAMPLING,
                self.parameters,
                &mut made,
            )
        })?;
        if made.is_null() {
            return Err("DLSS returned no feature".into());
        }
        self.last += 1;
        self.features.insert(self.last, (made, shape));
        Ok(self.last)
    }

    /// Records one frame. The images are in the general layout before and after.
    ///
    /// # Safety
    /// As [`Runtime::create`], and the images have to live until the commands have finished.
    pub unsafe fn run(&self, id: i64, commands: i64, frame: &Frame) -> Result<(), String> {
        let (feature, shape) = self.features.get(&id).ok_or("Unknown DLSS feature")?;
        let commands = vk::CommandBuffer::from_raw(commands as u64);
        let inputs = frame.images[..3].iter();
        self.transition(
            commands,
            inputs.clone(),
            vk::ImageLayout::GENERAL,
            vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL,
        );
        let mut resources = [0, 1, 2, 3].map(|i| {
            let [width, height] = if i == 3 { shape.output } else { shape.render };
            let source = frame.images[i];
            Resource::image(
                Image {
                    view: source.view,
                    image: source.image,
                    range: range(source.format),
                    format: source.format,
                    width,
                    height,
                },
                i == 3,
            )
        });
        for (resource, name) in
            resources
                .iter_mut()
                .zip([c"Color", c"Depth", c"MotionVectors", c"Output"])
        {
            self.resource(name, resource);
        }
        self.float(c"Jitter.Offset.X", frame.jitter[0]);
        self.float(c"Jitter.Offset.Y", frame.jitter[1]);
        self.integer(c"Reset", i32::from(frame.reset));
        self.float(c"MV.Scale.X", 1.0);
        self.float(c"MV.Scale.Y", 1.0);
        self.float(c"Sharpness", 0.0);
        self.float(c"DLSS.Pre.Exposure", 1.0);
        self.float(c"DLSS.Exposure.Scale", 1.0);
        self.float(c"FrameTimeDeltaInMsec", frame.milliseconds);
        self.number(c"DLSS.Render.Subrect.Dimensions.Width", shape.render[0]);
        self.number(c"DLSS.Render.Subrect.Dimensions.Height", shape.render[1]);
        let result = unsafe {
            NVSDK_NGX_VULKAN_EvaluateFeature_C(commands, *feature, self.parameters, null())
        };
        // The parameters outlive this call, the resources do not.
        for name in [c"Color", c"Depth", c"MotionVectors", c"Output"] {
            self.resource(name, null_mut());
        }
        self.transition(
            commands,
            inputs,
            vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL,
            vk::ImageLayout::GENERAL,
        );
        check("Evaluate", result)
    }

    fn transition<'a>(
        &self,
        commands: vk::CommandBuffer,
        images: impl Iterator<Item = &'a super::Picture>,
        from: vk::ImageLayout,
        to: vk::ImageLayout,
    ) {
        let (write, all) = (
            vk::AccessFlags::MEMORY_WRITE,
            vk::AccessFlags::MEMORY_READ | vk::AccessFlags::MEMORY_WRITE,
        );
        let barriers: Vec<_> = images
            .map(|i| {
                vk::ImageMemoryBarrier::default()
                    .old_layout(from)
                    .new_layout(to)
                    .src_access_mask(write)
                    .dst_access_mask(all)
                    .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                    .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                    .image(i.image)
                    .subresource_range(range(i.format))
            })
            .collect();
        // The output keeps its layout, so a plain barrier orders it.
        let memory = vk::MemoryBarrier::default()
            .src_access_mask(write)
            .dst_access_mask(all);
        unsafe {
            self.device.cmd_pipeline_barrier(
                commands,
                vk::PipelineStageFlags::ALL_COMMANDS,
                vk::PipelineStageFlags::ALL_COMMANDS,
                vk::DependencyFlags::empty(),
                &[memory],
                &[],
                &barriers,
            );
        }
    }

    /// # Safety
    /// The GPU must have finished every frame of this feature.
    pub unsafe fn release(&mut self, id: i64) {
        if let Some((feature, _)) = self.features.remove(&id) {
            unsafe { NVSDK_NGX_VULKAN_ReleaseFeature(feature) };
        }
    }
}

fn range(format: vk::Format) -> vk::ImageSubresourceRange {
    vk::ImageSubresourceRange {
        aspect_mask: if format == vk::Format::D32_SFLOAT {
            vk::ImageAspectFlags::DEPTH
        } else {
            vk::ImageAspectFlags::COLOR
        },
        base_mip_level: 0,
        level_count: 1,
        base_array_layer: 0,
        layer_count: 1,
    }
}

/// The client closes the runtime after the last submitted frame and before the device.
impl Drop for Runtime {
    fn drop(&mut self) {
        unsafe {
            for (feature, _) in mem::take(&mut self.features).into_values() {
                NVSDK_NGX_VULKAN_ReleaseFeature(feature);
            }
            if !self.parameters.is_null() {
                NVSDK_NGX_VULKAN_DestroyParameters(self.parameters);
            }
            NVSDK_NGX_VULKAN_Shutdown1(self.device.handle());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Sizes that the SDK headers give on 64-bit Windows.
    #[test]
    fn layouts_match_the_sdk() {
        assert_eq!(mem::size_of::<Image>(), 48);
        assert_eq!(mem::size_of::<Resource>(), 56);
        assert_eq!(mem::size_of::<Common>(), 40);
        assert_eq!(mem::size_of::<Discovery>(), 56);
        assert_eq!(mem::size_of::<Requirement>(), 264);
    }

    #[test]
    fn errors_are_recognized() {
        assert!(check("x", 1).is_ok());
        assert!(
            check("x", 0xbad0_000cu32 as i32)
                .unwrap_err()
                .contains("too old")
        );
    }
}
