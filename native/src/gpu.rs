//! Load, memory, temperature, power and clock from the NVIDIA driver's own library (NVML).
//! It ships with the driver, so nothing is bundled. Other vendors have no counterpart here.
use std::{ffi::CStr, ffi::c_char, ffi::c_void, mem, ptr, sync::OnceLock};

type Device = *mut c_void;

#[cfg(windows)]
mod library {
    use super::*;
    pub const NAME: &CStr = c"nvml.dll";
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn LoadLibraryExA(name: *const c_char, file: *mut c_void, flags: u32) -> *mut c_void;
        fn GetProcAddress(library: *mut c_void, name: *const c_char) -> *mut c_void;
    }
    /// Only from the system folder, where the driver installs it.
    pub unsafe fn open(name: &CStr) -> *mut c_void {
        unsafe { LoadLibraryExA(name.as_ptr(), ptr::null_mut(), 0x800) }
    }
    pub unsafe fn find(library: *mut c_void, name: &CStr) -> *mut c_void {
        unsafe { GetProcAddress(library, name.as_ptr()) }
    }
}

#[cfg(not(windows))]
mod library {
    use super::*;
    pub const NAME: &CStr = c"libnvidia-ml.so.1";
    #[link(name = "dl")]
    unsafe extern "C" {
        fn dlopen(name: *const c_char, flags: i32) -> *mut c_void;
        fn dlsym(library: *mut c_void, name: *const c_char) -> *mut c_void;
    }
    pub unsafe fn open(name: &CStr) -> *mut c_void {
        unsafe { dlopen(name.as_ptr(), 2) }
    }
    pub unsafe fn find(library: *mut c_void, name: &CStr) -> *mut c_void {
        unsafe { dlsym(library, name.as_ptr()) }
    }
}

struct Nvml {
    count: unsafe extern "C" fn(*mut u32) -> i32,
    device: unsafe extern "C" fn(u32, *mut Device) -> i32,
    name: unsafe extern "C" fn(Device, *mut c_char, u32) -> i32,
    load: unsafe extern "C" fn(Device, *mut [u32; 2]) -> i32,
    memory: unsafe extern "C" fn(Device, *mut [u64; 3]) -> i32,
    heat: unsafe extern "C" fn(Device, i32, *mut u32) -> i32,
    power: unsafe extern "C" fn(Device, *mut u32) -> i32,
    clock: unsafe extern "C" fn(Device, i32, *mut u32) -> i32,
}

/// Stays loaded for the life of the process.
#[allow(clippy::missing_transmute_annotations)] // Each target type is the field it fills.
fn nvml() -> Option<&'static Nvml> {
    static LIBRARY: OnceLock<Option<Nvml>> = OnceLock::new();
    LIBRARY
        .get_or_init(|| unsafe {
            let library = library::open(library::NAME);
            if library.is_null() {
                return None;
            }
            // The types match nvml.h. A missing function leaves the whole library unused.
            macro_rules! find {
                ($name:literal) => {{
                    let found = library::find(library, $name);
                    if found.is_null() {
                        return None;
                    }
                    mem::transmute::<*mut c_void, _>(found)
                }};
            }
            let init: unsafe extern "C" fn() -> i32 = find!(c"nvmlInit_v2");
            let api = Nvml {
                count: find!(c"nvmlDeviceGetCount_v2"),
                device: find!(c"nvmlDeviceGetHandleByIndex_v2"),
                name: find!(c"nvmlDeviceGetName"),
                load: find!(c"nvmlDeviceGetUtilizationRates"),
                memory: find!(c"nvmlDeviceGetMemoryInfo"),
                heat: find!(c"nvmlDeviceGetTemperature"),
                power: find!(c"nvmlDeviceGetPowerUsage"),
                clock: find!(c"nvmlDeviceGetClockInfo"),
            };
            (init() == 0).then_some(api)
        })
        .as_ref()
}

/// Percent, used and total bytes, degrees, milliwatts and megahertz of the named GPU. A value the
/// driver does not report is -1. None without the library or a GPU of that name.
pub fn read(wanted: &str) -> Option<[i64; 6]> {
    let api = nvml()?;
    unsafe {
        let mut count = 0;
        if (api.count)(&mut count) != 0 {
            return None;
        }
        for index in 0..count {
            let mut device = ptr::null_mut();
            let mut name = [0 as c_char; 96];
            if (api.device)(index, &mut device) != 0
                || (api.name)(device, name.as_mut_ptr(), name.len() as u32) != 0
                || CStr::from_ptr(name.as_ptr()).to_str() != Ok(wanted)
            {
                continue;
            }
            let (mut load, mut memory) = ([0; 2], [0; 3]);
            let [mut heat, mut power, mut clock] = [0; 3];
            let known = |code: i32, value: i64| if code == 0 { value } else { -1 };
            let code = (api.memory)(device, &mut memory);
            return Some([
                known((api.load)(device, &mut load), load[0].into()),
                known(code, memory[2] as i64),
                known(code, memory[0] as i64),
                known((api.heat)(device, 0, &mut heat), heat.into()),
                known((api.power)(device, &mut power), power.into()),
                known((api.clock)(device, 0, &mut clock), clock.into()),
            ]);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    #[test]
    fn an_unknown_gpu_has_no_values() {
        assert_eq!(super::read("No such GPU"), None);
    }
}
