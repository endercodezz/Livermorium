//! The part of NVIDIA's NGX interface that DLSS needs, for SDK 310.9.16. Names follow the SDK without its prefix.
use ash::vk;
use std::ffi::{c_char, c_int, c_uint, c_void};

pub const VERSION: c_int = 0x15;
pub const SUPER_SAMPLING: c_int = 1;
const PROJECT: c_int = 1;
const CUSTOM_ENGINE: c_int = 0;
/// Identifies this project to the driver. Other projects have to generate their own.
const PROJECT_ID: &std::ffi::CStr = c"1271f14a-d53b-464d-a432-9a239a06ea9c";
const ENGINE_VERSION: &str = concat!(env!("CARGO_PKG_VERSION"), "\0");

/// Opaque objects of the SDK.
#[repr(C)]
pub struct Parameters([u8; 0]);
#[repr(C)]
pub struct Handle([u8; 0]);

#[repr(C)]
struct Paths {
    list: *const *const u16,
    count: c_uint,
}

#[repr(C)]
struct Logging {
    callback: Option<unsafe extern "C" fn(*const c_char, c_int, c_int)>,
    level: c_int,
    exclusive: bool,
}

#[repr(C)]
pub struct Common {
    paths: Paths,
    internal: *mut c_void,
    logging: Logging,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct Project {
    id: *const c_char,
    engine: c_int,
    version: *const c_char,
}

#[repr(C)]
union Name {
    project: Project,
    application: u64,
}

#[repr(C)]
struct Identifier {
    kind: c_int,
    name: Name,
}

#[repr(C)]
pub struct Discovery {
    version: c_int,
    feature: c_int,
    identifier: Identifier,
    data: *const u16,
    common: *const Common,
}

#[repr(C)]
pub struct Requirement {
    pub unsupported: c_int,
    pub architecture: c_uint,
    pub system: [c_char; 255],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct Image {
    pub view: vk::ImageView,
    pub image: vk::Image,
    pub range: vk::ImageSubresourceRange,
    pub format: vk::Format,
    pub width: c_uint,
    pub height: c_uint,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct Buffer {
    buffer: vk::Buffer,
    size: c_uint,
}

#[repr(C)]
#[derive(Clone, Copy)]
union Content {
    image: Image,
    buffer: Buffer,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct Resource {
    content: Content,
    kind: c_int,
    writable: bool,
}

impl Resource {
    pub fn image(image: Image, writable: bool) -> Self {
        Self {
            content: Content { image },
            kind: 0,
            writable,
        }
    }
}

/// Where NGX finds the DLSS library and may write its own files. Owns the strings behind [`Common`].
pub struct Places {
    _library: Vec<u16>,
    data: Vec<u16>,
    _list: Box<[*const u16; 1]>,
    common: Common,
}

impl Places {
    pub fn new(library: &str, data: &str) -> Self {
        let wide = |s: &str| s.encode_utf16().chain([0]).collect::<Vec<_>>();
        let library = wide(library);
        let list = Box::new([library.as_ptr()]);
        Self {
            common: Common {
                paths: Paths {
                    list: list.as_ptr(),
                    count: 1,
                },
                internal: std::ptr::null_mut(),
                logging: Logging {
                    callback: None,
                    level: 0,
                    exclusive: false,
                },
            },
            _library: library,
            data: wide(data),
            _list: list,
        }
    }

    /// Borrows the strings of this object.
    pub fn discovery(&self) -> Discovery {
        Discovery {
            version: VERSION,
            feature: SUPER_SAMPLING,
            identifier: Identifier {
                kind: PROJECT,
                name: Name {
                    project: Project {
                        id: PROJECT_ID.as_ptr(),
                        engine: CUSTOM_ENGINE,
                        version: ENGINE_VERSION.as_ptr().cast(),
                    },
                },
            },
            data: self.data.as_ptr(),
            common: &self.common,
        }
    }

    /// # Safety
    /// The handles and both loader functions have to belong to one live device.
    pub unsafe fn init(
        &self,
        instance: vk::Instance,
        physical: vk::PhysicalDevice,
        device: vk::Device,
        loaders: (vk::PFN_vkGetInstanceProcAddr, vk::PFN_vkGetDeviceProcAddr),
    ) -> Result<(), String> {
        check("Init", unsafe {
            NVSDK_NGX_VULKAN_Init_with_ProjectID(
                PROJECT_ID.as_ptr(),
                CUSTOM_ENGINE,
                ENGINE_VERSION.as_ptr().cast(),
                self.data.as_ptr(),
                instance,
                physical,
                device,
                loaders.0,
                loaders.1,
                &self.common,
                VERSION,
            )
        })
    }
}

/// NGX reports failures as 0xBADxxxxx.
pub fn check(call: &str, result: c_int) -> Result<(), String> {
    let code = result as u32;
    if code & 0xfff0_0000 != 0xbad0_0000 {
        return Ok(());
    }
    let reason = match code & 0xffff {
        1 => "this graphics card is not supported",
        2 => "platform error",
        4 => "the DLSS library was not found or not accepted",
        5 => "invalid parameter",
        7 => "not initialized",
        8 | 14 => "unsupported image format",
        9 => "an image cannot be written",
        10 => "an image is missing",
        11 => "the feature could not start",
        12 => "the graphics driver is too old",
        13 => "out of video memory",
        15 => "the data folder cannot be written",
        17 => "denied by the driver",
        _ => "unknown error",
    };
    Err(format!("{call}: {reason} ({code:#x})"))
}

unsafe extern "C" {
    fn NVSDK_NGX_VULKAN_Init_with_ProjectID(
        project: *const c_char,
        engine: c_int,
        version: *const c_char,
        data: *const u16,
        instance: vk::Instance,
        physical: vk::PhysicalDevice,
        device: vk::Device,
        instance_loader: vk::PFN_vkGetInstanceProcAddr,
        device_loader: vk::PFN_vkGetDeviceProcAddr,
        common: *const Common,
        sdk: c_int,
    ) -> c_int;
    pub fn NVSDK_NGX_VULKAN_Shutdown1(device: vk::Device) -> c_int;
    pub fn NVSDK_NGX_VULKAN_GetCapabilityParameters(out: *mut *mut Parameters) -> c_int;
    pub fn NVSDK_NGX_VULKAN_DestroyParameters(parameters: *mut Parameters) -> c_int;
    pub fn NVSDK_NGX_VULKAN_CreateFeature1(
        device: vk::Device,
        commands: vk::CommandBuffer,
        feature: c_int,
        parameters: *mut Parameters,
        out: *mut *mut Handle,
    ) -> c_int;
    pub fn NVSDK_NGX_VULKAN_ReleaseFeature(feature: *mut Handle) -> c_int;
    pub fn NVSDK_NGX_VULKAN_EvaluateFeature_C(
        commands: vk::CommandBuffer,
        feature: *const Handle,
        parameters: *const Parameters,
        progress: *const c_void,
    ) -> c_int;
    pub fn NVSDK_NGX_VULKAN_GetFeatureRequirements(
        instance: vk::Instance,
        physical: vk::PhysicalDevice,
        discovery: *const Discovery,
        out: *mut Requirement,
    ) -> c_int;
    pub fn NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements(
        discovery: *const Discovery,
        count: *mut u32,
        out: *mut *mut vk::ExtensionProperties,
    ) -> c_int;
    pub fn NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements(
        instance: vk::Instance,
        physical: vk::PhysicalDevice,
        discovery: *const Discovery,
        count: *mut u32,
        out: *mut *mut vk::ExtensionProperties,
    ) -> c_int;
    pub fn NVSDK_NGX_Parameter_SetF(to: *mut Parameters, name: *const c_char, value: f32);
    pub fn NVSDK_NGX_Parameter_SetI(to: *mut Parameters, name: *const c_char, value: c_int);
    pub fn NVSDK_NGX_Parameter_SetUI(to: *mut Parameters, name: *const c_char, value: c_uint);
    pub fn NVSDK_NGX_Parameter_SetVoidPointer(
        to: *mut Parameters,
        name: *const c_char,
        value: *mut c_void,
    );
    pub fn NVSDK_NGX_Parameter_GetI(
        from: *mut Parameters,
        name: *const c_char,
        out: *mut c_int,
    ) -> c_int;
    pub fn NVSDK_NGX_Parameter_GetUI(
        from: *mut Parameters,
        name: *const c_char,
        out: *mut c_uint,
    ) -> c_int;
    pub fn NVSDK_NGX_Parameter_GetVoidPointer(
        from: *mut Parameters,
        name: *const c_char,
        out: *mut *mut c_void,
    ) -> c_int;
}
