mod callback;
mod logging;
mod proto_mapper;

use std::sync::{Arc, OnceLock};

use jni::{
    JNIEnv,
    objects::{JByteArray, JObject},
    sys::{jboolean, jlong},
};
use keymap_engine_core::{DeviceHandle, InputRef, Orchestrator};
use tokio::runtime::Runtime;

use crate::{
    callback::{JniCallback, clear_pending_exception},
    logging::log_warn,
};

/// There must only ever be one engine in the process.
static ENGINE: OnceLock<Engine> = OnceLock::new();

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

fn get_orchestrator(caller: &str) -> Option<&'static Orchestrator> {
    let engine = ENGINE.get();

    if engine.is_none() {
        log_warn(&format!("{caller} called before the engine is initialized"));
    }

    engine.map(|engine| &engine.orchestrator)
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

    let mut created = false;

    // Create it inside the closure so that a second engine never exists, even if
    // this is called concurrently.
    ENGINE.get_or_init(|| {
        created = true;
        Engine::new(callback)
    });

    if !created {
        log_warn("The engine is already initialized");
    }
}

/// Takes an encoded `KeyMapList`, see key_map_engine.proto.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_setKeyMapsNative(
    mut env: JNIEnv,
    _this: JObject,
    key_maps: JByteArray,
) {
    let Some(orchestrator) = get_orchestrator("setKeyMaps") else {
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
        Ok(triggers) => orchestrator.set_key_maps(&triggers),
        Err(err) => log_warn(&format!("Failed to decode key maps: {err:?}")),
    }
}

/// Returns whether to consume the event.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_onInputDownNative(
    _env: JNIEnv,
    _this: JObject,
    input: jlong,
    device: jlong,
) -> jboolean {
    get_orchestrator("onInputDown")
        .is_some_and(|it| it.on_input_down(InputRef(input as u64), DeviceHandle(device as u64)))
        .into()
}

/// Returns whether to consume the event.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_onInputUpNative(
    _env: JNIEnv,
    _this: JObject,
    input: jlong,
    device: jlong,
) -> jboolean {
    get_orchestrator("onInputUp")
        .is_some_and(|it| it.on_input_up(InputRef(input as u64), DeviceHandle(device as u64)))
        .into()
}
