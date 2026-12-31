mod core;
mod dispatch;
mod glsl;
mod ids;
mod images;
mod passes;
mod pipeline;
mod preprocess;
mod ray;
mod scene;
mod shaderpack;
mod spirv;
mod uniforms;
mod vulkan;

use jni::{
    JNIEnv,
    objects::{JByteArray, JFloatArray, JIntArray, JLongArray, JObject, JString},
    sys::{jboolean, jbyteArray, jstring},
};
use std::{
    collections::HashMap,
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
    7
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

/// Live ray scenes by id. The client opens one per effect and closes it once the GPU is done.
static SCENES: Mutex<Option<(i64, HashMap<i64, scene::Scene>)>> = Mutex::new(None);

/// Loader, instance, physical device and device, then the decode, trace and filter programs.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_sceneOpen(
    env: JNIEnv,
    _: JObject,
    handles: JLongArray,
    decode: JByteArray,
    trace: JByteArray,
    filter: JByteArray,
) -> jstring {
    response(env, |env| {
        let mut args = [0; 4];
        env.get_long_array_region(&handles, 0, &mut args)
            .map_err(|e| e.to_string())?;
        let mut code = Vec::new();
        for array in [&decode, &trace, &filter] {
            code.push(env.convert_byte_array(array).map_err(|e| e.to_string())?);
        }
        // Render-thread call with internal shaders only.
        let made = unsafe { scene::Scene::new(args, [&code[0], &code[1], &code[2]]) }?;
        let mut guard = SCENES.lock().map_err(|_| "Scene lock")?;
        let (next, scenes) = guard.get_or_insert_with(Default::default);
        *next += 1;
        scenes.insert(*next, made);
        Ok(next.to_string())
    })
}

/// Records one frame. "out" receives the frame slot to retire or -1, then sections and bytes.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_sceneRecord(
    env: JNIEnv,
    _: JObject,
    id: i64,
    rows: JLongArray,
    count: i32,
    block: JFloatArray,
    targets: JLongArray,
    out: JLongArray,
) -> jstring {
    response(env, |env| {
        env.set_long_array_region(&out, 0, &[-1, 0, 0])
            .map_err(|e| e.to_string())?;
        let count = usize::try_from(count).map_err(|_| "Invalid section count")?;
        if count > scene::MAX_ROWS {
            return Err("Too many sections".into());
        }
        let mut batch = vec![0; count * scene::ROW];
        env.get_long_array_region(&rows, 0, &mut batch)
            .map_err(|e| e.to_string())?;
        // The shader block, then the camera's offset from its block.
        let mut values = [0.0f32; scene::FRAME / 4 + 3];
        env.get_float_array_region(&block, 0, &mut values)
            .map_err(|e| e.to_string())?;
        let mut bytes = [0; scene::FRAME];
        for (to, from) in bytes.as_chunks_mut::<4>().0.iter_mut().zip(values) {
            *to = from.to_ne_bytes();
        }
        let offset = [0, 1, 2].map(|i| values[scene::FRAME / 4 + i]);
        let mut t = [0; 9];
        env.get_long_array_region(&targets, 0, &mut t)
            .map_err(|e| e.to_string())?;
        if t.contains(&0) {
            return Err("Missing ray target".into());
        }
        let targets = scene::Targets {
            commands: t[0] as u64,
            depth: t[1] as u64,
            atlas: t[2] as u64,
            sampler: t[3] as u64,
            current: t[4] as u64,
            history: t[5] as u64,
            result: t[6] as u64,
            width: t[7] as u32,
            height: t[8] as u32,
        };
        let mut guard = SCENES.lock().map_err(|_| "Scene lock")?;
        let scene = guard.as_mut().and_then(|(_, all)| all.get_mut(&id));
        let scene = scene.ok_or("Unknown ray scene")?;
        let rows = batch.as_chunks::<{ scene::ROW }>().0;
        // Render-thread call outside render passes. The client keeps every handle alive for this submission.
        let (frame, result) = unsafe { scene.record(rows, offset, &bytes, &targets) };
        let [sections, memory] = scene.stats();
        env.set_long_array_region(&out, 0, &[frame.map_or(-1, |f| f as i64), sections, memory])
            .map_err(|e| e.to_string())?;
        result.map(|()| String::new())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_sceneRetire(
    _: JNIEnv,
    _: JObject,
    id: i64,
    frame: i32,
) {
    let _ = catch_unwind(|| {
        if let Ok(mut guard) = SCENES.lock()
            && let Some(scene) = guard.as_mut().and_then(|(_, all)| all.get_mut(&id))
        {
            scene.retire(frame as usize);
        }
    });
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_sceneClose(_: JNIEnv, _: JObject, id: i64) {
    let _ = catch_unwind(|| {
        if let Ok(mut guard) = SCENES.lock() {
            guard.as_mut().and_then(|(_, all)| all.remove(&id));
        }
    });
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
            || env.get_array_length(&metrics).map_err(|e| e.to_string())? != 5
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
pub mod temporal;
