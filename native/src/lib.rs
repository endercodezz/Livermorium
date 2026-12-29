mod compatibility;
mod core;
mod passes;
mod shaderpack;
mod vulkan;

use jni::{
    JNIEnv,
    objects::{JByteArray, JLongArray, JObject, JString},
    sys::{jboolean, jstring},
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
    2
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
}
pub mod temporal;
