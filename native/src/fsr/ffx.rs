//! The part of AMD's FFX interface that upscaling needs, for FSR SDK 2.4.0. Names follow the SDK without its prefix.
use ash::vk;
use std::ffi::{CStr, c_char, c_void};

/// An effect of the library. Only the library knows what is behind it.
pub type Context = *mut c_void;
pub type Message = unsafe extern "C" fn(u32, *const u16);

pub const CREATE_BACKEND_VK: u64 = 0x0100_0003;
pub const CREATE_UPSCALE: u64 = 0x0001_0000;
pub const CREATE_UPSCALE_VERSION: u64 = 0x0001_000b;
pub const OVERRIDE_VERSION: u64 = 5;
pub const QUERY_VERSIONS: u64 = 4;
pub const QUERY_PROVIDER: u64 = 6;
pub const QUERY_MEMORY: u64 = 0x0001_0008;
/// Version 4.1.2 of the interface, which SDK 2.4.0 brings.
pub const UPSCALER_VERSION: u32 = (4 << 22) | (1 << 12) | 2;
pub const DISPATCH_UPSCALE: u64 = 0x0001_0001;
pub const HIGH_DYNAMIC_RANGE: u32 = 1;
pub const DEPTH_INVERTED: u32 = 1 << 3;
pub const AUTO_EXPOSURE: u32 = 1 << 5;
pub const DEBUG_CHECKING: u32 = 1 << 7;
pub const TEXTURE_2D: u32 = 2;
pub const USAGE_STORAGE: u32 = 1 << 1;
pub const USAGE_DEPTH: u32 = 1 << 2;
/// The image is in the general layout and shaders write it.
pub const STATE_STORAGE: u32 = 1 << 1;
/// The image is in the layout for shaders that only read.
pub const STATE_READ: u32 = 1 << 2;

#[repr(C)]
pub struct Header {
    pub kind: u64,
    pub next: *mut Header,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct DeviceContext {
    pub device: vk::Device,
    pub physical: vk::PhysicalDevice,
    pub get: vk::PFN_vkGetDeviceProcAddr,
}

#[repr(C)]
pub struct Backend {
    pub header: Header,
    pub device: DeviceContext,
}

#[repr(C)]
pub struct Upscale {
    pub header: Header,
    pub flags: u32,
    pub render: [u32; 2],
    pub output: [u32; 2],
    pub message: Option<Message>,
}

#[repr(C)]
pub struct UpscaleVersion {
    pub header: Header,
    pub version: u32,
}

#[repr(C)]
pub struct Override {
    pub header: Header,
    pub id: u64,
}

#[repr(C)]
pub struct Versions {
    pub header: Header,
    pub effect: u64,
    pub device: *const DeviceContext,
    pub count: *mut u64,
    pub ids: *mut u64,
    pub names: *mut *const c_char,
}

#[repr(C)]
pub struct Provider {
    pub header: Header,
    pub id: u64,
    pub name: *const c_char,
}

#[repr(C)]
#[derive(Default)]
pub struct Usage {
    pub total: u64,
    pub aliasable: u64,
}

#[repr(C)]
pub struct Memory {
    pub header: Header,
    pub usage: *mut Usage,
}

/// An image, or nothing where the handle is null.
#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct Resource {
    pub image: vk::Image,
    pub kind: u32,
    pub format: u32,
    pub size: [u32; 2],
    pub layers: u32,
    pub mips: u32,
    pub flags: u32,
    pub usage: u32,
    pub state: u32,
}

#[repr(C)]
pub struct Dispatch {
    pub header: Header,
    pub commands: vk::CommandBuffer,
    pub color: Resource,
    pub depth: Resource,
    pub motion: Resource,
    pub exposure: Resource,
    pub reactive: Resource,
    pub transparency: Resource,
    pub output: Resource,
    pub jitter: [f32; 2],
    pub motion_scale: [f32; 2],
    pub render: [u32; 2],
    pub upscale: [u32; 2],
    pub sharpen: bool,
    pub sharpness: f32,
    pub milliseconds: f32,
    pub pre_exposure: f32,
    pub reset: bool,
    pub near: f32,
    pub far: f32,
    pub fov: f32,
    pub meters: f32,
    pub flags: u32,
}

/// The library's number for a format that the game or this mod gives it.
pub fn format(format: vk::Format) -> Result<u32, String> {
    Ok(match format {
        vk::Format::R16G16B16A16_SFLOAT => 4,
        vk::Format::R8G8B8A8_UNORM => 10,
        vk::Format::B8G8R8A8_UNORM => 14,
        vk::Format::B10G11R11_UFLOAT_PACK32 => 16,
        vk::Format::A2B10G10R10_UNORM_PACK32 => 17,
        vk::Format::R16G16_SFLOAT => 18,
        vk::Format::D32_SFLOAT => 28,
        other => return Err(format!("FSR cannot read format {}", other.as_raw())),
    })
}

/// The library's own functions. It stays loaded until the process ends, so they never go stale.
#[derive(Clone, Copy)]
pub struct Library {
    pub create: unsafe extern "C" fn(*mut Context, *mut Header, *const c_void) -> u32,
    pub destroy: unsafe extern "C" fn(*mut Context, *const c_void) -> u32,
    pub query: unsafe extern "C" fn(*mut Context, *mut Header) -> u32,
    pub dispatch: unsafe extern "C" fn(*mut Context, *const Header) -> u32,
}

pub fn check(step: &str, code: u32) -> Result<(), String> {
    let reason = match code {
        0 => return Ok(()),
        2 => "unknown structure",
        3 => "Vulkan or effect error",
        4 => "no provider",
        5 => "out of memory",
        6 => "invalid parameter",
        7 => "too old for this structure",
        _ => "error",
    };
    Err(format!("{step}: {reason} ({code})"))
}

/// # Safety
/// `name` is null or ends with a zero.
pub unsafe fn text(name: *const c_char) -> String {
    if name.is_null() {
        return "unknown".into();
    }
    unsafe { CStr::from_ptr(name) }
        .to_string_lossy()
        .into_owned()
}

#[cfg(windows)]
mod system {
    use super::*;
    use std::{mem::transmute, os::windows::ffi::OsStrExt, path::Path, ptr::null_mut};

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn LoadLibraryExW(name: *const u16, file: *mut c_void, flags: u32) -> *mut c_void;
        fn GetProcAddress(module: *mut c_void, name: *const c_char) -> *mut c_void;
    }

    /// Dependencies come from the folder of the library and the system, never from the current folder.
    const SEARCH: u32 = 0x100 | 0x1000;

    fn load(path: &Path) -> Result<*mut c_void, String> {
        let name = path.file_name().unwrap_or_default().to_string_lossy();
        if !path.is_absolute() || !path.is_file() {
            return Err(format!("{name} is missing"));
        }
        let wide: Vec<u16> = path.as_os_str().encode_wide().chain([0]).collect();
        let module = unsafe { LoadLibraryExW(wide.as_ptr(), null_mut(), SEARCH) };
        if module.is_null() {
            return Err(format!(
                "Cannot load {name}: {}",
                std::io::Error::last_os_error()
            ));
        }
        Ok(module)
    }

    impl Library {
        /// # Safety
        /// `folder` holds AMD's own libraries of SDK 2.4.0. Loading them runs their code.
        pub unsafe fn open(folder: &str) -> Result<Self, String> {
            let folder = Path::new(folder);
            // AMD's loader reuses this one. Otherwise it would first look next to the Java executable.
            load(&folder.join("amd_fidelityfx_upscaler_vk.dll"))?;
            let loader = load(&folder.join("amd_fidelityfx_loader_vk.dll"))?;
            let find = |name: &CStr| {
                let found = unsafe { GetProcAddress(loader, name.as_ptr()) };
                if found.is_null() {
                    return Err(format!("The library has no {}", name.to_string_lossy()));
                }
                Ok(found)
            };
            unsafe {
                Ok(Self {
                    create: transmute::<
                        *mut c_void,
                        unsafe extern "C" fn(*mut Context, *mut Header, *const c_void) -> u32,
                    >(find(c"ffxCreateContext")?),
                    destroy: transmute::<
                        *mut c_void,
                        unsafe extern "C" fn(*mut Context, *const c_void) -> u32,
                    >(find(c"ffxDestroyContext")?),
                    query: transmute::<
                        *mut c_void,
                        unsafe extern "C" fn(*mut Context, *mut Header) -> u32,
                    >(find(c"ffxQuery")?),
                    dispatch: transmute::<
                        *mut c_void,
                        unsafe extern "C" fn(*mut Context, *const Header) -> u32,
                    >(find(c"ffxDispatch")?),
                })
            }
        }
    }
}

#[cfg(not(windows))]
impl Library {
    /// # Safety
    /// Always fails, because AMD has no Vulkan library for other systems.
    pub unsafe fn open(_: &str) -> Result<Self, String> {
        Err("AMD only provides this library for Windows".into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::mem::{offset_of, size_of};

    #[test]
    fn missing_libraries_are_reported() {
        for folder in ["", "no/such/folder"] {
            assert!(unsafe { Library::open(folder) }.is_err());
        }
    }

    #[test]
    fn structures_match_the_sdk() {
        assert_eq!(size_of::<Header>(), 16);
        assert_eq!(size_of::<Backend>(), 40);
        assert_eq!(
            [
                offset_of!(Upscale, flags),
                offset_of!(Upscale, render),
                offset_of!(Upscale, output),
                offset_of!(Upscale, message)
            ],
            [16, 20, 28, 40]
        );
        assert_eq!(size_of::<Upscale>(), 48);
        assert_eq!(size_of::<Versions>(), 56);
        assert_eq!(size_of::<Provider>(), 32);
        assert_eq!(size_of::<Memory>(), 24);
        assert_eq!(size_of::<Resource>(), 48);
        assert_eq!(
            [
                offset_of!(Dispatch, commands),
                offset_of!(Dispatch, color),
                offset_of!(Dispatch, output),
                offset_of!(Dispatch, jitter),
                offset_of!(Dispatch, sharpen),
                offset_of!(Dispatch, sharpness),
                offset_of!(Dispatch, reset),
                offset_of!(Dispatch, near),
                offset_of!(Dispatch, flags)
            ],
            [16, 24, 312, 360, 392, 396, 408, 412, 428]
        );
        assert_eq!(size_of::<Dispatch>(), 432);
    }
}
