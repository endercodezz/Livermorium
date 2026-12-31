mod chunks;
mod core;
mod dispatch;
mod glsl;
mod gpu;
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
    objects::{JByteArray, JFloatArray, JIntArray, JLongArray, JObject, JObjectArray, JString},
    sys::{jboolean, jbyteArray, jlongArray, jstring},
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
    8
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

/// Live ray scenes by id. The client opens one per effect and closes it once the GPU is done.
static SCENES: Mutex<Option<(i64, HashMap<i64, scene::Scene>)>> = Mutex::new(None);

/// Loader, instance, physical device and device, the material of every block state, then the programs.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_sceneOpen(
    env: JNIEnv,
    _: JObject,
    handles: JLongArray,
    table: JIntArray,
    decode: JByteArray,
    objects: JByteArray,
    screens: JObjectArray,
) -> jstring {
    response(env, |env| {
        let mut args = [0; 4];
        env.get_long_array_region(&handles, 0, &mut args)
            .map_err(|e| e.to_string())?;
        let states = env.get_array_length(&table).map_err(|e| e.to_string())? as usize;
        if states > 1 << 24 {
            return Err("Too many block states".into());
        }
        let mut materials = vec![0; states];
        env.get_int_array_region(&table, 0, &mut materials)
            .map_err(|e| e.to_string())?;
        let decode = env.convert_byte_array(&decode).map_err(|e| e.to_string())?;
        let objects = env
            .convert_byte_array(&objects)
            .map_err(|e| e.to_string())?;
        let count = env
            .get_array_length(&screens)
            .map_err(|e| e.to_string())?
            .min(8);
        let mut programs = Vec::new();
        for i in 0..count {
            let code = env
                .get_object_array_element(&screens, i)
                .map_err(|e| e.to_string())?;
            let code = env
                .convert_byte_array(JByteArray::from(code))
                .map_err(|e| e.to_string())?;
            programs.push(code);
        }
        // Render-thread call with internal shaders only.
        let made = unsafe { scene::Scene::new(args, &materials, [&decode, &objects], &programs) }?;
        let mut guard = SCENES.lock().map_err(|_| "Scene lock")?;
        let (next, scenes) = guard.get_or_insert_with(Default::default);
        *next += 1;
        scenes.insert(*next, made);
        Ok(next.to_string())
    })
}

/// Records one frame. "objects" holds the tags of the own player, batches and texture views.
/// "out" receives the frame slot to retire or -1, then sections, bytes and faces of objects.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_sceneRecord(
    env: JNIEnv,
    _: JObject,
    id: i64,
    rows: JLongArray,
    count: i32,
    block: JFloatArray,
    lights: JFloatArray,
    lit: i32,
    objects: JLongArray,
    batches: i32,
    skins: i32,
    commands: i64,
    out: JLongArray,
) -> jstring {
    response(env, |env| {
        env.set_long_array_region(&out, 0, &[-1, 0, 0, 0])
            .map_err(|e| e.to_string())?;
        let count = usize::try_from(count).map_err(|_| "Invalid section count")?;
        let lit = usize::try_from(lit).map_err(|_| "Invalid light count")?;
        if count > scene::MAX_ROWS || lit > scene::MAX_LIGHTS || commands == 0 {
            return Err("Invalid ray frame".into());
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
        let mut lamps = vec![0.0; lit * scene::LIGHT];
        env.get_float_array_region(&lights, 0, &mut lamps)
            .map_err(|e| e.to_string())?;
        let batches = usize::try_from(batches).map_err(|_| "Invalid object count")?;
        let skins = usize::try_from(skins).map_err(|_| "Invalid texture count")?;
        if batches > scene::MAX_OBJECTS || skins > scene::SKINS {
            return Err("Too many objects".into());
        }
        let mut moving = vec![0; scene::OWN + batches * scene::OBJECT + skins];
        env.get_long_array_region(&objects, 0, &mut moving)
            .map_err(|e| e.to_string())?;
        let (own, moving) = moving.split_at(scene::OWN);
        let (moving, skins) = moving.split_at(batches * scene::OBJECT);
        let mut tags = [0; scene::OWN * 8];
        for (to, from) in tags.as_chunks_mut::<8>().0.iter_mut().zip(own) {
            *to = from.to_ne_bytes();
        }
        let moving = (moving.as_chunks::<{ scene::OBJECT }>().0, skins, tags);
        let mut guard = SCENES.lock().map_err(|_| "Scene lock")?;
        let scene = guard
            .as_mut()
            .and_then(|(_, scenes)| scenes.get_mut(&id))
            .ok_or("Unknown scene")?;
        let rows = batch.as_chunks::<{ scene::ROW }>().0;
        let lamps = lamps.as_chunks::<{ scene::LIGHT }>().0;
        // Render-thread call with handles the game keeps alive for this submission.
        let (slot, result) =
            unsafe { scene.record(rows, offset, &bytes, lamps, moving, commands as u64) };
        let [sections, used, faces] = scene.stats(slot);
        let slot = slot.map_or(-1, |s| s as i64);
        env.set_long_array_region(&out, 0, &[slot, sections, used, faces])
            .map_err(|e| e.to_string())?;
        result.map(|()| String::new())
    })
}

/// Records screen programs over a recorded frame that has not been retired.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_livermorium_Native_sceneScreen(
    env: JNIEnv,
    _: JObject,
    id: i64,
    slot: i32,
    passes: JLongArray,
) -> jstring {
    response(env, |env| {
        let n = env.get_array_length(&passes).map_err(|e| e.to_string())? as usize;
        let count = n.saturating_sub(scene::PASS_HEAD) / scene::PASS;
        if count == 0 || count > scene::MAX_PASSES || n != scene::PASS_HEAD + count * scene::PASS {
            return Err("Invalid ray passes".into());
        }
        let mut head = [0; scene::PASS_HEAD];
        env.get_long_array_region(&passes, 0, &mut head)
            .map_err(|e| e.to_string())?;
        let mut batch = vec![0; count * scene::PASS];
        env.get_long_array_region(&passes, scene::PASS_HEAD as i32, &mut batch)
            .map_err(|e| e.to_string())?;
        let batch = batch.as_chunks::<{ scene::PASS }>().0;
        if head.contains(&0) || batch.iter().any(|p| p[4..].contains(&0)) {
            return Err("Missing ray target".into());
        }
        let guard = SCENES.lock().map_err(|_| "Scene lock")?;
        let scene = guard
            .as_ref()
            .and_then(|(_, scenes)| scenes.get(&id))
            .ok_or("Unknown scene")?;
        let slot = usize::try_from(slot).map_err(|_| "Unknown ray frame")?;
        // Render-thread call with handles the game keeps alive for this submission.
        unsafe { scene.screen(slot, &head, batch) }.map(|()| String::new())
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
