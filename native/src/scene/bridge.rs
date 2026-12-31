//! Calls from the client into its ray scenes. All of them come from the render thread.
use crate::{response, scene};
use jni::{
    JNIEnv,
    objects::{JByteArray, JFloatArray, JIntArray, JLongArray, JObject, JObjectArray},
    sys::jstring,
};
use std::{collections::HashMap, panic::catch_unwind, sync::Mutex};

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
