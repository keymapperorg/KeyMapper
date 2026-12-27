mod callback;
mod logging;
mod proto_mapper;

use std::sync::{Arc, RwLock};

use jni::{
    JNIEnv,
    objects::{JByteArray, JLongArray, JObject},
    sys::{jboolean, jlong},
};
use keymap_engine_core::{DeviceHandle, InputRef, Orchestrator};
use tokio::runtime::Runtime;

use crate::{
    callback::{JniCallback, clear_pending_exception},
    logging::log_warn,
};

/// There must only ever be one engine in the process.
static ENGINE: RwLock<Option<Arc<Engine>>> = RwLock::new(None);

struct Engine {
    orchestrator: Orchestrator,
    /// Dropping the runtime would stop the orchestrator's deadline task.
    _runtime: Runtime,
}

impl Engine {
    fn new(callback: JniCallback) -> Self {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .thread_name("KeyMapEngine")
            .enable_time()
            .build()
            .expect("Failed to create Tokio runtime");

        let callback = Arc::new(callback);

        Self {
            orchestrator: Orchestrator::new(runtime.handle(), callback.clone(), callback),
            _runtime: runtime,
        }
    }
}

/// Returns a clone so that the lock is not held while using the engine.
fn get_engine(caller: &str) -> Option<Arc<Engine>> {
    let engine = ENGINE.read().unwrap().clone();

    if engine.is_none() {
        log_warn(&format!("{caller} called before the engine is initialized"));
    }

    engine
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_initNative(
    mut env: JNIEnv,
    this: JObject,
) {
    let callback = env
        .get_java_vm()
        .and_then(|jvm| Ok(JniCallback::new(jvm, env.new_global_ref(this)?)));

    let callback = match callback {
        Ok(callback) => callback,
        Err(err) => {
            log_warn(&format!("Failed to initialize the engine: {err:?}"));
            clear_pending_exception(&mut env);
            return;
        }
    };

    // Keep it locked while creating the engine so that a second one never exists, even if
    // this is called concurrently.
    let mut engine = ENGINE.write().unwrap();

    if engine.is_some() {
        log_warn("The engine is already initialized");
        return;
    }

    *engine = Some(Arc::new(Engine::new(callback)));
}

/// Only for tests. This must not be called from the engine's callback because the Tokio
/// runtime can not be dropped from its own thread.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_destroyNative(
    _env: JNIEnv,
    _this: JObject,
) {
    *ENGINE.write().unwrap() = None;
}

/// Takes an encoded `KeyMapList`, see key_map_engine.proto.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_setKeyMapsNative(
    mut env: JNIEnv,
    _this: JObject,
    key_maps: JByteArray,
) {
    let Some(engine) = get_engine("setKeyMaps") else {
        return;
    };

    let bytes = match env.convert_byte_array(&key_maps) {
        Ok(bytes) => bytes,
        Err(err) => {
            log_warn(&format!("Failed to read key maps: {err:?}"));
            clear_pending_exception(&mut env);
            return;
        }
    };

    match proto_mapper::decode_triggers(&bytes) {
        Ok(triggers) => engine.orchestrator.set_key_maps(&triggers),
        Err(err) => log_warn(&format!("Failed to decode key maps: {err:?}")),
    }
}

/// Returns None if the array couldn't be read.
fn read_input_refs(env: &mut JNIEnv, inputs: &JLongArray) -> Option<Vec<InputRef>> {
    let result = env.get_array_length(inputs).and_then(|length| {
        let mut ids: Vec<jlong> = vec![0; length as usize];
        env.get_long_array_region(inputs, 0, &mut ids)?;
        Ok(ids)
    });

    match result {
        Ok(ids) => Some(ids.into_iter().map(|id| InputRef(id as u64)).collect()),
        Err(err) => {
            log_warn(&format!("Failed to read inputs: {err:?}"));
            clear_pending_exception(env);
            None
        }
    }
}

/// Returns whether to consume the event.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_onInputDownNative(
    mut env: JNIEnv,
    _this: JObject,
    inputs: JLongArray,
    device: jlong,
) -> jboolean {
    let Some(engine) = get_engine("onInputDown") else {
        return false.into();
    };

    let Some(inputs) = read_input_refs(&mut env, &inputs) else {
        return false.into();
    };

    engine
        .orchestrator
        .on_input_down(&inputs, DeviceHandle(device as u64))
        .into()
}

/// Returns whether to consume the event.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_onInputUpNative(
    mut env: JNIEnv,
    _this: JObject,
    inputs: JLongArray,
    device: jlong,
) -> jboolean {
    let Some(engine) = get_engine("onInputUp") else {
        return false.into();
    };

    let Some(inputs) = read_input_refs(&mut env, &inputs) else {
        return false.into();
    };

    engine
        .orchestrator
        .on_input_up(&inputs, DeviceHandle(device as u64))
        .into()
}
