//! AMD FSR 3.1 through the Vulkan library of AMD's SDK. For now it only starts and stops on the game's device.
mod ffx;

use crate::response;
use ash::vk::{self, Handle};
use ffx::*;
use jni::{
    JNIEnv,
    objects::{JLongArray, JObject, JString},
    sys::jstring,
};
use std::{
    mem::transmute,
    ptr::{null, null_mut},
    sync::Mutex,
    time::Instant,
};

/// Warnings of the library since the last call.
static MESSAGES: Mutex<Vec<String>> = Mutex::new(Vec::new());

unsafe extern "C" fn message(kind: u32, text: *const u16) {
    if text.is_null() {
        return;
    }
    // The library ends its messages with a zero. Stop early if one is unreasonably long.
    let text: Vec<u16> = (0..500)
        .map(|i| unsafe { *text.add(i) })
        .take_while(|c| *c != 0)
        .collect();
    if let Ok(mut all) = MESSAGES.lock()
        && all.len() < 16
    {
        let kind = if kind == 0 { "error" } else { "warning" };
        all.push(format!("{kind}: {}", String::from_utf16_lossy(&text)));
    }
}

/// The first FSR 3 version of the list. FSR 4 and FSR 2 share the library.
fn choose(versions: &[(u64, String)]) -> Option<&(u64, String)> {
    versions.iter().find(|(_, name)| name.starts_with("3."))
}

/// Owns one upscaler. No submitted work may still use it when it is dropped, and its device has to be alive.
struct Upscaler {
    library: Library,
    context: Context,
}

impl Upscaler {
    /// # Safety
    /// `device` is live and has 16-bit floats enabled if its hardware knows them, because the library only asks the hardware.
    unsafe fn new(
        library: Library,
        device: DeviceContext,
        version: u64,
        render: [u32; 2],
        output: [u32; 2],
    ) -> Result<Self, String> {
        let mut backend = Backend {
            header: Header {
                kind: CREATE_BACKEND_VK,
                next: null_mut(),
            },
            device,
        };
        let mut wanted = Override {
            header: Header {
                kind: OVERRIDE_VERSION,
                next: &mut backend.header,
            },
            id: version,
        };
        let mut interface = UpscaleVersion {
            header: Header {
                kind: CREATE_UPSCALE_VERSION,
                next: &mut wanted.header,
            },
            version: UPSCALER_VERSION,
        };
        let mut upscale = Upscale {
            header: Header {
                kind: CREATE_UPSCALE,
                next: &mut interface.header,
            },
            flags: AUTO_EXPOSURE | DEBUG_CHECKING,
            render,
            output,
            message: Some(message),
        };
        let mut context = null_mut();
        check("FSR start", unsafe {
            (library.create)(&mut context, &mut upscale.header, null())
        })?;
        if context.is_null() {
            return Err("FSR start: no context".into());
        }
        Ok(Self { library, context })
    }

    /// The running version and the bytes of GPU memory it holds.
    fn describe(&mut self) -> Result<(String, u64), String> {
        let header = |kind| Header {
            kind,
            next: null_mut(),
        };
        let mut provider = Provider {
            header: header(QUERY_PROVIDER),
            id: 0,
            name: null(),
        };
        let mut usage = Usage::default();
        let mut memory = Memory {
            header: header(QUERY_MEMORY),
            usage: &mut usage,
        };
        unsafe {
            check(
                "FSR version",
                (self.library.query)(&mut self.context, &mut provider.header),
            )?;
            check(
                "FSR memory",
                (self.library.query)(&mut self.context, &mut memory.header),
            )?;
            Ok((text(provider.name), usage.total))
        }
    }

    fn close(mut self) -> Result<(), String> {
        let code = unsafe { (self.library.destroy)(&mut self.context, null()) };
        self.context = null_mut();
        check("FSR stop", code)
    }
}

impl Drop for Upscaler {
    fn drop(&mut self) {
        if !self.context.is_null() {
            unsafe { (self.library.destroy)(&mut self.context, null()) };
        }
    }
}

/// # Safety
/// `device` is live.
unsafe fn versions(library: Library, device: &DeviceContext) -> Result<Vec<(u64, String)>, String> {
    const MOST: usize = 16;
    let mut count = MOST as u64;
    let (mut ids, mut names) = ([0; MOST], [null(); MOST]);
    let mut query = Versions {
        header: Header {
            kind: QUERY_VERSIONS,
            next: null_mut(),
        },
        effect: CREATE_UPSCALE,
        device,
        count: &mut count,
        ids: ids.as_mut_ptr(),
        names: names.as_mut_ptr(),
    };
    check("FSR versions", unsafe {
        (library.query)(null_mut(), &mut query.header)
    })?;
    Ok(ids
        .iter()
        .zip(names)
        .take(count.min(MOST as u64) as usize)
        .map(|(id, name)| (*id, unsafe { text(name) }))
        .collect())
}

/// Starts FSR 3.1 for the given sizes, asks what it runs and stops it again. Records no GPU work.
/// # Safety
/// `args` are the loader function, instance, physical device and device of the running game. Render thread only.
unsafe fn probe(args: [i64; 4], folder: &str, sizes: [i32; 4]) -> Result<String, String> {
    if args.contains(&0) {
        return Err("Missing Vulkan handle".into());
    }
    if sizes.iter().any(|v| !(32..=16384).contains(v)) || sizes[0] > sizes[2] || sizes[1] > sizes[3]
    {
        return Err("Invalid image size".into());
    }
    let [rw, rh, ow, oh] = sizes.map(|v| v as u32);
    let [loader, instance, physical, device] = args;
    unsafe {
        let library = Library::open(folder)?;
        let entry = ash::StaticFn {
            get_instance_proc_addr: transmute::<usize, vk::PFN_vkGetInstanceProcAddr>(
                loader as usize,
            ),
        };
        let instance = ash::Instance::load(&entry, vk::Instance::from_raw(instance as u64));
        let device = DeviceContext {
            device: vk::Device::from_raw(device as u64),
            physical: vk::PhysicalDevice::from_raw(physical as u64),
            get: instance.fp_v1_0().get_device_proc_addr,
        };
        let known = versions(library, &device)?;
        let names: Vec<_> = known.iter().map(|(_, name)| name.as_str()).collect();
        let (id, _) =
            choose(&known).ok_or_else(|| format!("No FSR 3 among {}", names.join(", ")))?;
        MESSAGES.lock().map_err(|_| "FSR messages")?.clear();
        let start = Instant::now();
        let mut upscaler = Upscaler::new(library, device, *id, [rw, rh], [ow, oh])?;
        let milliseconds = start.elapsed().as_millis();
        let (version, bytes) = upscaler.describe()?;
        upscaler.close()?;
        let messages = MESSAGES.lock().map_err(|_| "FSR messages")?.join("; ");
        Ok(format!(
            "FSR {version} of {} | {rw}x{rh} to {ow}x{oh} | {bytes} bytes | {milliseconds} ms | {}",
            names.join(", "),
            if messages.is_empty() {
                "no messages"
            } else {
                &messages
            }
        ))
    }
}

/// "handles" holds the loader function, instance, physical device and device. "sizes" is the render size, then the output size.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_fsrProbe(
    env: JNIEnv,
    _: JObject,
    handles: JLongArray,
    folder: JString,
    sizes: jni::objects::JIntArray,
) -> jstring {
    response(env, |env| {
        let (mut args, mut size) = ([0; 4], [0; 4]);
        env.get_long_array_region(&handles, 0, &mut args)
            .map_err(|e| e.to_string())?;
        env.get_int_array_region(&sizes, 0, &mut size)
            .map_err(|e| e.to_string())?;
        let folder: String = env.get_string(&folder).map_err(|e| e.to_string())?.into();
        unsafe { probe(args, &folder, size) }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_fsr_3_among_other_versions() {
        let list = |names: &[&str]| -> Vec<(u64, String)> {
            names
                .iter()
                .enumerate()
                .map(|(i, n)| (i as u64, n.to_string()))
                .collect()
        };
        assert_eq!(
            choose(&list(&["4.1.2", "3.1.6", "2.3.4"])).map(|v| v.0),
            Some(1)
        );
        assert_eq!(choose(&list(&["4.1.2", "2.3.4"])), None);
    }

    #[test]
    fn rejects_bad_input_before_loading() {
        let probe = |args, sizes| unsafe { probe(args, "missing", sizes) }.unwrap_err();
        assert_eq!(
            probe([0; 4], [640, 360, 1280, 720]),
            "Missing Vulkan handle"
        );
        for sizes in [
            [1280, 720, 640, 360],
            [8, 8, 640, 360],
            [-1, 360, 640, 360],
            [640, 360, 640, 99999],
        ] {
            assert_eq!(probe([1; 4], sizes), "Invalid image size");
        }
    }
}
