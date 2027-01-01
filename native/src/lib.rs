mod chunks;
mod core;
mod dispatch;
mod dlss;
mod frame;
mod fsr;
mod glsl;
mod gpu;
mod ids;
mod images;
mod passes;
mod pipeline;
mod preprocess;
mod ray;
mod resolution;
mod scene;
mod shaderpack;
mod spirv;
pub mod temporal;
mod uniforms;
mod vulkan;

use jni::{
    JNIEnv,
    objects::{JByteArray, JFloatArray, JIntArray, JLongArray, JObject, JString},
    sys::{jboolean, jbyteArray, jlongArray, jstring},
};
use std::{
    panic::{AssertUnwindSafe, catch_unwind},
    sync::Mutex,
};

static STATS: Mutex<Option<core::FrameStats>> = Mutex::new(None);

fn response(mut env: JNIEnv, f: impl FnOnce(&mut JNIEnv) -> Result<String, String>) -> jstring {
    let message = match catch_unwind(AssertUnwindSafe(|| f(&mut env))) {
        Ok(Ok(value)) => value,
        Ok(Err(reason)) => format!("Error: {reason}"),
        Err(_) => "Error: native panic".into(),
    };
    env.new_string(message)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_abi(_: JNIEnv, _: JObject) -> i32 {
    12
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_resolutionStep(
    env: JNIEnv,
    _: JObject,
    fps: i32,
    level: i32,
    samples: JLongArray,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut times = [0; resolution::WINDOW];
        if env.get_array_length(&samples).ok() != Some(times.len() as i32)
            || env.get_long_array_region(&samples, 0, &mut times).is_err()
        {
            return level;
        }
        resolution::choose(fps, level, times)
    }))
    .unwrap_or(level)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_chunkLimit(
    _: JNIEnv,
    _: JObject,
    credit: f32,
    outstanding: i32,
    previous: i32,
    elapsed: i64,
    age: i64,
) -> i32 {
    catch_unwind(|| chunks::limit(credit, outstanding, previous, elapsed, age)).unwrap_or(0)
}

/// Byte results have no room for a message, so failures raise a Java exception.
fn bytes(mut env: JNIEnv, f: impl FnOnce(&mut JNIEnv) -> Result<Vec<u8>, String>) -> jbyteArray {
    let result = match catch_unwind(AssertUnwindSafe(|| f(&mut env))) {
        Ok(result) => result.and_then(|b| env.byte_array_from_slice(&b).map_err(|e| e.to_string())),
        Err(_) => Err("Native panic".into()),
    };
    match result {
        Ok(array) => array.into_raw(),
        Err(reason) => {
            if !env.exception_check().unwrap_or(true) {
                let _ = env.throw_new("java/lang/IllegalStateException", reason);
            }
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_uniforms(
    env: JNIEnv,
    _: JObject,
    id: i64,
    values: JFloatArray,
) -> jbyteArray {
    bytes(env, |env| {
        let n = env.get_array_length(&values).map_err(|e| e.to_string())? as usize;
        if n > 1024 {
            return Err("Too many uniform values".into());
        }
        let mut batch = [0.0; 1024];
        env.get_float_array_region(&values, 0, &mut batch[..n])
            .map_err(|e| e.to_string())?;
        passes::uniforms(id, &batch[..n])
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_asset(
    env: JNIEnv,
    _: JObject,
    path: JString,
    name: JString,
) -> jbyteArray {
    bytes(env, |env| {
        let path: String = env.get_string(&path).map_err(|e| e.to_string())?.into();
        let name: String = env.get_string(&name).map_err(|e| e.to_string())?.into();
        shaderpack::asset(&path, &name)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_validateCompute(
    env: JNIEnv,
    _: JObject,
    code: JByteArray,
    bindings: i64,
    limits: JIntArray,
) -> jstring {
    response(env, |env| {
        // Three workgroup dimensions, then binding and size of each storage buffer.
        let n = env.get_array_length(&limits).map_err(|e| e.to_string())? as usize;
        if !(3..=19).contains(&n) || n.is_multiple_of(2) {
            return Err("Invalid compute limits".into());
        }
        let mut batch = [0; 19];
        env.get_int_array_region(&limits, 0, &mut batch[..n])
            .map_err(|e| e.to_string())?;
        let batch = batch.map(|v| v.max(0) as u32);
        let kernel = spirv::Kernel {
            local: [batch[0], batch[1], batch[2]],
            buffers: batch[3..n]
                .as_chunks::<2>()
                .0
                .iter()
                .map(|[slot, size]| (*slot, (*size).into()))
                .collect(),
        };
        let bytes = env.convert_byte_array(&code).map_err(|e| e.to_string())?;
        spirv::compute(&bytes, bindings as u64, &kernel).map(|shared| format!("valid {shared}"))
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_validateRaster(
    env: JNIEnv,
    _: JObject,
    code: JByteArray,
    bindings: i64,
    model: i32,
    sizes: JIntArray,
) -> jstring {
    response(env, |env| {
        let mut bytes = [0; 8];
        env.get_int_array_region(&sizes, 0, &mut bytes)
            .map_err(|e| e.to_string())?;
        let buffers = bytes
            .into_iter()
            .enumerate()
            .filter(|(_, n)| *n > 0)
            .map(|(i, n)| (48 + i as u32, n as u64))
            .collect();
        let code = env.convert_byte_array(&code).map_err(|e| e.to_string())?;
        spirv::raster(&code, bindings as u64, model as u32, buffers).map(|()| "valid".into())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_validate(
    env: JNIEnv,
    _: JObject,
    code: JByteArray,
    bindings: i64,
) -> jstring {
    response(env, |env| {
        let bytes = env.convert_byte_array(&code).map_err(|e| e.to_string())?;
        spirv::validate(&bytes, bindings as u64).map(|()| "valid".into())
    })
}

/// An empty array means that the driver has nothing to say about this GPU.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_gpu(
    mut env: JNIEnv,
    _: JObject,
    name: JString,
) -> jlongArray {
    let mut read = || -> Option<jlongArray> {
        let name: String = env.get_string(&name).ok()?.into();
        let values = catch_unwind(|| gpu::read(&name)).ok()?;
        let values = values.as_ref().map_or(&[][..], |v| &v[..]);
        let array = env.new_long_array(values.len() as i32).ok()?;
        env.set_long_array_region(&array, 0, values).ok()?;
        Some(array.into_raw())
    };
    read().unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_release(_: JNIEnv, _: JObject, id: i64) {
    let _ = catch_unwind(|| passes::release(id));
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_plan(
    env: JNIEnv,
    _: JObject,
    source: JString,
) -> jstring {
    response(env, |env| {
        let source: String = env.get_string(&source).map_err(|e| e.to_string())?.into();
        passes::plan(&source)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_submit(
    env: JNIEnv,
    _: JObject,
    width: i32,
    height: i32,
    reset: jboolean,
    times: JLongArray,
) -> jstring {
    response(env, |env| {
        let n = env.get_array_length(&times).map_err(|e| e.to_string())? as usize;
        if n > 240 {
            return Err("Batch too large".into());
        }
        let mut batch = [0; 240];
        env.get_long_array_region(&times, 0, &mut batch[..n])
            .map_err(|e| e.to_string())?;
        Ok(STATS
            .lock()
            .map_err(|_| "Stats lock")?
            .get_or_insert_with(Default::default)
            .submit(width, height, reset != 0, &batch[..n]))
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_trace(
    env: JNIEnv,
    _: JObject,
    handles: JLongArray,
    code: JByteArray,
    metrics: JLongArray,
) -> jstring {
    response(env, |env| {
        if env.get_array_length(&handles).map_err(|e| e.to_string())? != 6
            || env.get_array_length(&metrics).map_err(|e| e.to_string())? != 6
            || env.get_array_length(&code).map_err(|e| e.to_string())? > 65536
        {
            return Err("Invalid ray probe batch".into());
        }
        let mut args = [0; 6];
        env.get_long_array_region(&handles, 0, &mut args)
            .map_err(|e| e.to_string())?;
        let bytes = env.convert_byte_array(&code).map_err(|e| e.to_string())?;
        // Synchronous render-thread call with the internal shader only.
        let (report, stats) = unsafe { ray::trace(args, &bytes) }?;
        env.set_long_array_region(&metrics, 0, &stats.values())
            .map_err(|e| e.to_string())?;
        Ok(report)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_probe(
    env: JNIEnv,
    _: JObject,
    handles: JLongArray,
    code: JByteArray,
) -> jstring {
    response(env, |env| {
        let mut args = [0; 5];
        env.get_long_array_region(&handles, 0, &mut args)
            .map_err(|e| e.to_string())?;
        let bytes = env.convert_byte_array(&code).map_err(|e| e.to_string())?;
        // Only the built-in diagnostic shader is allowed across this boundary.
        unsafe { vulkan::probe(args, &bytes) }
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_inspect(
    env: JNIEnv,
    _: JObject,
    path: JString,
) -> jstring {
    response(env, |env| {
        let path: String = env.get_string(&path).map_err(|e| e.to_string())?.into();
        shaderpack::inspect(&path)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_stop(_: JNIEnv, _: JObject) {
    if let Ok(mut state) = STATS.lock() {
        *state = None;
    }
    let _ = catch_unwind(|| passes::release(-1));
}
