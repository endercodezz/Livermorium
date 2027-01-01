//! NVIDIA DLSS. Builds without the SDK keep the same calls and answer that DLSS is missing.
#[cfg(dlss)]
mod ngx;
#[cfg(dlss)]
mod runtime;

use crate::response;
use ash::vk::{self, Handle};
use jni::{
    JNIEnv,
    objects::{JFloatArray, JLongArray, JObject, JString},
    sys::jstring,
};
use std::{panic::catch_unwind, sync::Mutex};

#[cfg(not(dlss))]
mod runtime {
    use super::{Frame, Shape};
    const MISSING: &str = "This build does not contain DLSS";

    pub fn instance_extensions(_: &str, _: &str) -> Result<String, String> {
        Err(MISSING.into())
    }
    pub unsafe fn device_extensions(_: &str, _: &str, _: i64, _: i64) -> Result<String, String> {
        Err(MISSING.into())
    }
    pub enum Runtime {}
    impl Runtime {
        pub unsafe fn open(_: [i64; 4], _: &str, _: &str) -> Result<Self, String> {
            Err(MISSING.into())
        }
        pub fn sizes(&self, _: u32, _: u32, _: i32) -> Result<[u32; 6], String> {
            match *self {}
        }
        pub unsafe fn create(&mut self, _: i64, _: Shape) -> Result<i64, String> {
            match *self {}
        }
        pub unsafe fn run(&self, _: i64, _: i64, _: &Frame) -> Result<(), String> {
            match *self {}
        }
        pub unsafe fn release(&mut self, _: i64) {
            match *self {}
        }
    }
}

/// What a feature is made for. Any change needs a new one.
#[derive(Clone, Copy, PartialEq, Debug)]
#[cfg_attr(not(dlss), allow(dead_code))]
pub struct Shape {
    pub render: [u32; 2],
    pub output: [u32; 2],
    pub quality: i32,
    /// The color is linear and has no upper limit.
    pub hdr: bool,
}

impl Shape {
    /// Render size, output size, quality and HDR flag as the client sends them.
    fn read(values: [i64; 6]) -> Result<Self, String> {
        let [rw, rh, ow, oh, quality, hdr] = values;
        let side = |v: i64| {
            u32::try_from(v)
                .ok()
                .filter(|v| (32..=16384).contains(v))
                .ok_or("Invalid image size")
        };
        let shape = Self {
            render: [side(rw)?, side(rh)?],
            output: [side(ow)?, side(oh)?],
            quality: i32::try_from(quality)
                .ok()
                .filter(|q| (0..=5).contains(q))
                .ok_or("Invalid DLSS mode")?,
            hdr: hdr != 0,
        };
        if shape.render[0] > shape.output[0] || shape.render[1] > shape.output[1] {
            return Err("The world is larger than the screen".into());
        }
        Ok(shape)
    }
}

#[derive(Clone, Copy)]
#[cfg_attr(not(dlss), allow(dead_code))]
pub struct Picture {
    pub view: vk::ImageView,
    pub image: vk::Image,
    pub format: vk::Format,
}

#[cfg_attr(not(dlss), allow(dead_code))]
pub struct Frame {
    /// Color, depth, motion from this frame to the last one in render pixels, then the output.
    pub images: [Picture; 4],
    /// How far the image was moved, in render pixels along the columns and rows of the images.
    pub jitter: [f32; 2],
    pub milliseconds: f32,
    pub reset: bool,
}

impl Frame {
    fn read(images: [i64; 12], values: [f32; 4]) -> Result<Self, String> {
        if !values.iter().all(|v| v.is_finite()) || values[..2].iter().any(|v| v.abs() > 0.5) {
            return Err("Invalid jitter".into());
        }
        let picture = |at: usize| Picture {
            view: vk::ImageView::from_raw(images[at * 3] as u64),
            image: vk::Image::from_raw(images[at * 3 + 1] as u64),
            format: vk::Format::from_raw(images[at * 3 + 2] as i32),
        };
        let images = [0, 1, 2, 3].map(picture);
        for (at, one) in images.iter().enumerate() {
            if one.view.is_null()
                || one.image.is_null()
                || images[..at].iter().any(|other| other.image == one.image)
            {
                return Err("Missing or repeated image".into());
            }
        }
        Ok(Self {
            images,
            jitter: [values[0], values[1]],
            milliseconds: values[2],
            reset: values[3] != 0.0,
        })
    }
}

/// The runtime of the current device and how many effects use it.
static RUNTIME: Mutex<Option<runtime::Runtime>> = Mutex::new(None);

fn with<T>(f: impl FnOnce(&mut runtime::Runtime) -> Result<T, String>) -> Result<T, String> {
    f(RUNTIME
        .lock()
        .map_err(|_| "DLSS lock")?
        .as_mut()
        .ok_or("DLSS is closed")?)
}

fn text(env: &mut JNIEnv, value: &JString) -> Result<String, String> {
    Ok(env.get_string(value).map_err(|e| e.to_string())?.into())
}

/// Extensions separated by spaces: of the instance while "physical" is zero, else of the device.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_dlssExtensions(
    env: JNIEnv,
    _: JObject,
    library: JString,
    data: JString,
    instance: i64,
    physical: i64,
) -> jstring {
    response(env, |env| {
        let (library, data) = (text(env, &library)?, text(env, &data)?);
        if physical == 0 {
            return runtime::instance_extensions(&library, &data);
        }
        // The game owns both handles and calls while it creates the device.
        unsafe { runtime::device_extensions(&library, &data, instance, physical) }
    })
}

/// "handles" holds the loader function, instance, physical device and device.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_dlssOpen(
    env: JNIEnv,
    _: JObject,
    handles: JLongArray,
    library: JString,
    data: JString,
) -> jstring {
    response(env, |env| {
        let mut args = [0; 4];
        env.get_long_array_region(&handles, 0, &mut args)
            .map_err(|e| e.to_string())?;
        let (library, data) = (text(env, &library)?, text(env, &data)?);
        let mut guard = RUNTIME.lock().map_err(|_| "DLSS lock")?;
        if guard.is_some() {
            return Err("DLSS is already open".into());
        }
        *guard = Some(unsafe { runtime::Runtime::open(args, &library, &data) }?);
        Ok(String::new())
    })
}

/// Best, smallest and largest render size, separated by spaces.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_dlssSizes(
    env: JNIEnv,
    _: JObject,
    width: i32,
    height: i32,
    quality: i32,
) -> jstring {
    response(env, |_| {
        let side = i64::from(width.min(height));
        let shape = Shape::read([side, side, width.into(), height.into(), quality.into(), 0])?;
        with(|r| r.sizes(shape.output[0], shape.output[1], shape.quality))
            .map(|sizes| sizes.map(|v| v.to_string()).join(" "))
    })
}

/// Returns the id of a new feature. "shape" is described at [`Shape::read`].
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_dlssCreate(
    env: JNIEnv,
    _: JObject,
    commands: i64,
    shape: JLongArray,
) -> jstring {
    response(env, |env| {
        let mut values = [0; 6];
        env.get_long_array_region(&shape, 0, &mut values)
            .map_err(|e| e.to_string())?;
        let shape = Shape::read(values)?;
        if commands == 0 {
            return Err("Missing command buffer".into());
        }
        with(|r| unsafe { r.create(commands, shape) }).map(|id| id.to_string())
    })
}

/// "images" holds view, image and format of each picture in [`Frame`], "values" its numbers.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_dlssRun(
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
        let mut numbers = [0.0; 4];
        env.get_float_array_region(&values, 0, &mut numbers)
            .map_err(|e| e.to_string())?;
        let frame = Frame::read(handles, numbers)?;
        if commands == 0 {
            return Err("Missing command buffer".into());
        }
        with(|r| unsafe { r.run(id, commands, &frame) }).map(|()| String::new())
    })
}

/// The client calls this once the GPU has finished with the feature.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_dlssRelease(_: JNIEnv, _: JObject, id: i64) {
    let _ = catch_unwind(|| {
        with(|r| {
            unsafe { r.release(id) };
            Ok(())
        })
    });
}

/// The client calls this once the GPU has finished with every feature, before the device closes.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_dlssClose(_: JNIEnv, _: JObject) {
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
    fn shapes_are_checked() {
        let shape = Shape::read([1280, 720, 1920, 1080, 2, 0]).unwrap();
        assert_eq!(shape.render, [1280, 720]);
        assert!(Shape::read([1920, 1080, 1280, 720, 2, 0]).is_err());
        assert!(Shape::read([16, 720, 1920, 1080, 2, 0]).is_err());
        assert!(Shape::read([1280, 720, 1920, 1080, 9, 0]).is_err());
        assert!(Shape::read([-1, 720, 1920, 1080, 2, 0]).is_err());
    }

    #[test]
    fn frames_are_checked() {
        let images = std::array::from_fn(|i| i as i64 + 1);
        assert!(Frame::read(images, [0.25, -0.5, 8.0, 1.0]).unwrap().reset);
        assert!(Frame::read(images, [0.75, 0.0, 8.0, 0.0]).is_err());
        assert!(Frame::read(images, [f32::NAN, 0.0, 8.0, 0.0]).is_err());
        let mut repeated = images;
        repeated[10] = repeated[1];
        assert!(Frame::read(repeated, [0.0; 4]).is_err());
        assert!(Frame::read([0; 12], [0.0; 4]).is_err());
    }
}
