//! AMD FSR 3.1 through the Vulkan library of AMD's SDK, on the game's device and in its command buffers.
mod ffx;

use crate::{
    frame::{Frame, sizes},
    response,
};
use ash::vk::{self, Handle};
use ffx::*;
use jni::{
    JNIEnv,
    objects::{JFloatArray, JLongArray, JObject, JString},
    sys::jstring,
};
use std::{
    collections::HashMap,
    mem::{take, transmute},
    panic::catch_unwind,
    ptr::{null, null_mut},
    sync::Mutex,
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

fn messages() -> Result<String, String> {
    Ok(take(&mut *MESSAGES.lock().map_err(|_| "FSR messages")?).join("; "))
}

/// The first FSR 3 version of the list. FSR 4 and FSR 2 share the library.
fn choose(versions: &[(u64, String)]) -> Option<&(u64, String)> {
    versions.iter().find(|(_, name)| name.starts_with("3."))
}

/// What an upscaler is made for. Any change needs a new one.
#[derive(Clone, Copy)]
struct Shape {
    render: [u32; 2],
    output: [u32; 2],
    /// The color is linear and has no upper limit.
    hdr: bool,
}

/// How the depth image was drawn: the near and far planes in blocks and the vertical field of view in radians.
#[derive(Clone, Copy)]
struct Camera {
    near: f32,
    far: f32,
    fov: f32,
}

impl Camera {
    fn read([near, far, fov]: [f32; 3]) -> Result<Self, String> {
        let valid =
            near > 0.0 && far > near && far.is_finite() && fov > 0.0 && fov < std::f32::consts::PI;
        valid
            .then_some(Self { near, far, fov })
            .ok_or("Invalid camera".into())
    }
}

/// Owns one upscaler. No submitted work may still use it when it is dropped, and its device has to be alive.
struct Upscaler {
    library: Library,
    context: Context,
    shape: Shape,
}

impl Upscaler {
    /// # Safety
    /// `device` is live and has 16-bit floats enabled if its hardware knows them, because the library only asks the hardware.
    unsafe fn new(
        library: Library,
        device: DeviceContext,
        version: u64,
        shape: Shape,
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
            flags: DEPTH_INVERTED
                | AUTO_EXPOSURE
                | DEBUG_CHECKING
                | if shape.hdr { HIGH_DYNAMIC_RANGE } else { 0 },
            render: shape.render,
            output: shape.output,
            message: Some(message),
        };
        let mut context = null_mut();
        check("FSR start", unsafe {
            (library.create)(&mut context, &mut upscale.header, null())
        })?;
        if context.is_null() {
            return Err("FSR start: no context".into());
        }
        Ok(Self {
            library,
            context,
            shape,
        })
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

    /// Records one frame.
    ///
    /// # Safety
    /// `commands` is recording on this device outside a render pass. The inputs are readable and the output is in the
    /// general layout, and all of them live until the commands have finished.
    unsafe fn record(
        &mut self,
        commands: vk::CommandBuffer,
        frame: &Frame,
        camera: Camera,
    ) -> Result<(), String> {
        let Shape { render, output, .. } = self.shape;
        let resource = |i: usize, size, usage, state| {
            Ok::<_, String>(Resource {
                image: frame.images[i].image,
                kind: TEXTURE_2D,
                format: format(frame.images[i].format)?,
                size,
                layers: 1,
                mips: 1,
                flags: 0,
                usage,
                state,
            })
        };
        let dispatch = Dispatch {
            header: Header {
                kind: DISPATCH_UPSCALE,
                next: null_mut(),
            },
            commands,
            color: resource(0, render, 0, STATE_READ)?,
            depth: resource(1, render, USAGE_DEPTH, STATE_READ)?,
            motion: resource(2, render, 0, STATE_READ)?,
            exposure: Resource::default(),
            reactive: Resource::default(),
            transparency: Resource::default(),
            output: resource(3, output, USAGE_STORAGE, STATE_STORAGE)?,
            jitter: frame.jitter,
            motion_scale: [1.0; 2],
            render,
            upscale: output,
            sharpen: false,
            sharpness: 0.0,
            milliseconds: frame.milliseconds,
            pre_exposure: 1.0,
            reset: frame.reset,
            near: camera.near,
            far: camera.far,
            fov: camera.fov,
            meters: 1.0,
            flags: 0,
        };
        check("FSR", unsafe {
            (self.library.dispatch)(&mut self.context, &dispatch.header)
        })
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

/// FSR on the device of the running game, with every upscaler that is in use.
struct Runtime {
    library: Library,
    context: DeviceContext,
    device: ash::Device,
    version: u64,
    upscalers: HashMap<i64, Upscaler>,
    last: i64,
}

// The library has no thread of its own, and the lock around the runtime keeps calls apart.
unsafe impl Send for Runtime {}

impl Runtime {
    /// # Safety
    /// `args` are the loader function, instance, physical device and device of the running game. The runtime has to close
    /// before that device.
    unsafe fn open(args: [i64; 4], folder: &str) -> Result<(Self, String), String> {
        if args.contains(&0) {
            return Err("Missing Vulkan handle".into());
        }
        let [loader, instance, physical, device] = args;
        unsafe {
            let library = Library::open(folder)?;
            let entry = ash::StaticFn {
                get_instance_proc_addr: transmute::<usize, vk::PFN_vkGetInstanceProcAddr>(
                    loader as usize,
                ),
            };
            let instance = ash::Instance::load(&entry, vk::Instance::from_raw(instance as u64));
            let device = vk::Device::from_raw(device as u64);
            let context = DeviceContext {
                device,
                physical: vk::PhysicalDevice::from_raw(physical as u64),
                get: instance.fp_v1_0().get_device_proc_addr,
            };
            let known = versions(library, &context)?;
            let names: Vec<_> = known.iter().map(|(_, name)| name.as_str()).collect();
            let names = names.join(", ");
            let (version, name) =
                choose(&known).ok_or_else(|| format!("No FSR 3 among {names}"))?;
            let runtime = Self {
                library,
                context,
                device: ash::Device::load(instance.fp_v1_0(), device),
                version: *version,
                upscalers: HashMap::new(),
                last: 0,
            };
            Ok((runtime, format!("{name} of {names}")))
        }
    }

    /// Returns the id of a new upscaler, the version it runs and its bytes of GPU memory.
    fn create(&mut self, shape: Shape) -> Result<String, String> {
        // The caller of "open" promised a live device.
        let mut made = unsafe { Upscaler::new(self.library, self.context, self.version, shape) }?;
        let (version, bytes) = made.describe()?;
        self.last += 1;
        self.upscalers.insert(self.last, made);
        Ok(format!("{} {version} {bytes}", self.last))
    }

    /// Records one frame. The images are in the general layout before and after. Returns new warnings.
    ///
    /// # Safety
    /// As [`Upscaler::record`], but with every image in the general layout.
    unsafe fn run(
        &mut self,
        id: i64,
        commands: i64,
        frame: &Frame,
        camera: Camera,
    ) -> Result<String, String> {
        let upscaler = self.upscalers.get_mut(&id).ok_or("Unknown FSR upscaler")?;
        let commands = vk::CommandBuffer::from_raw(commands as u64);
        let result = unsafe {
            frame.lend(&self.device, commands);
            let result = upscaler.record(commands, frame, camera);
            frame.take_back(&self.device, commands);
            result
        };
        let messages = messages()?;
        result.map_err(|e| format!("{e} {messages}"))?;
        Ok(messages)
    }
}

static RUNTIME: Mutex<Option<Runtime>> = Mutex::new(None);

fn with<T>(f: impl FnOnce(&mut Runtime) -> Result<T, String>) -> Result<T, String> {
    f(RUNTIME
        .lock()
        .map_err(|_| "FSR lock")?
        .as_mut()
        .ok_or("FSR is closed")?)
}

/// "handles" holds the loader function, instance, physical device and device. Returns the version that will run.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_fsrOpen(
    env: JNIEnv,
    _: JObject,
    handles: JLongArray,
    folder: JString,
) -> jstring {
    response(env, |env| {
        let mut args = [0; 4];
        env.get_long_array_region(&handles, 0, &mut args)
            .map_err(|e| e.to_string())?;
        let folder: String = env.get_string(&folder).map_err(|e| e.to_string())?.into();
        let mut guard = RUNTIME.lock().map_err(|_| "FSR lock")?;
        if guard.is_some() {
            return Err("FSR is already open".into());
        }
        let (runtime, version) = unsafe { Runtime::open(args, &folder) }?;
        *guard = Some(runtime);
        Ok(version)
    })
}

/// "shape" holds the render size, the output size and whether the color is linear. See [`Runtime::create`].
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_fsrCreate(
    env: JNIEnv,
    _: JObject,
    shape: JLongArray,
) -> jstring {
    response(env, |env| {
        let mut values = [0; 5];
        env.get_long_array_region(&shape, 0, &mut values)
            .map_err(|e| e.to_string())?;
        let [rw, rh, ow, oh, hdr] = values;
        let [render, output] = sizes([rw, rh, ow, oh])?;
        let hdr = hdr != 0;
        with(|r| {
            r.create(Shape {
                render,
                output,
                hdr,
            })
        })
    })
}

/// "images" holds view, image and format of each picture in [`Frame`], "values" its numbers and those of [`Camera`].
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_fsrRun(
    env: JNIEnv,
    _: JObject,
    id: i64,
    commands: i64,
    images: JLongArray,
    values: JFloatArray,
) -> jstring {
    response(env, |env| {
        let mut handles = [0; 12];
        env.get_long_array_region(&images, 0, &mut handles)
            .map_err(|e| e.to_string())?;
        let mut numbers = [0.0; 7];
        env.get_float_array_region(&values, 0, &mut numbers)
            .map_err(|e| e.to_string())?;
        let [x, y, milliseconds, reset, near, far, fov] = numbers;
        let frame = Frame::read(handles, [x, y, milliseconds, reset])?;
        let camera = Camera::read([near, far, fov])?;
        if commands == 0 {
            return Err("Missing command buffer".into());
        }
        with(|r| unsafe { r.run(id, commands, &frame, camera) })
    })
}

/// The client calls this once the GPU has finished with the upscaler.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_fsrRelease(_: JNIEnv, _: JObject, id: i64) {
    let _ = catch_unwind(|| {
        with(|r| {
            r.upscalers.remove(&id);
            Ok(())
        })
    });
}

/// The client calls this once the GPU has finished with every upscaler, before the device closes.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_fsrClose(_: JNIEnv, _: JObject) {
    let _ = catch_unwind(|| {
        if let Ok(mut runtime) = RUNTIME.lock() {
            *runtime = None;
        }
    });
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
    fn rejects_bad_input() {
        let open = |args| unsafe { Runtime::open(args, "missing") }.err().unwrap();
        assert_eq!(open([0; 4]), "Missing Vulkan handle");
        assert!(open([1; 4]).contains("amd_fidelityfx") || cfg!(not(windows)));
        assert!(Camera::read([0.05, 1024.0, 1.2]).is_ok());
        for camera in [
            [0.0, 1024.0, 1.2],
            [0.05, 0.05, 1.2],
            [0.05, f32::INFINITY, 1.2],
            [0.05, 1024.0, 3.2],
            [f32::NAN, 1024.0, 1.2],
        ] {
            assert!(Camera::read(camera).is_err());
        }
        assert!(format(vk::Format::R8_UINT).is_err());
    }
}
