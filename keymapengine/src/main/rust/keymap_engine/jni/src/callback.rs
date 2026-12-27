use jni::{
    JNIEnv, JavaVM,
    objects::{GlobalRef, JValue},
    sys::jlong,
};
use keymap_engine_core::{ConditionFilter, KeyMapId, Performer};

use crate::logging::log_warn;

/// Calls the private methods of the Kotlin `KeyMapEngine` object.
pub struct JniCallback {
    jvm: JavaVM,
    engine: GlobalRef,
}

impl JniCallback {
    pub fn new(jvm: JavaVM, engine: GlobalRef) -> Self {
        Self { jvm, engine }
    }

    /// Returns None if the call failed.
    fn call<T>(
        &self,
        method: &str,
        signature: &str,
        key_map: KeyMapId,
        convert: impl FnOnce(jni::objects::JValueOwned) -> jni::errors::Result<T>,
    ) -> Option<T> {
        // This does nothing if it is already attached, such as when handling an input event.
        // Otherwise, it attaches the thread of the Tokio runtime.
        let mut env = match self.jvm.attach_current_thread_permanently() {
            Ok(env) => env,
            Err(err) => {
                log_warn(&format!("Failed to attach thread for {method}: {err:?}"));
                return None;
            }
        };

        let result = env
            .call_method(
                &self.engine,
                method,
                signature,
                &[JValue::Long(key_map.0 as jlong)],
            )
            .and_then(convert);

        match result {
            Ok(value) => Some(value),
            Err(err) => {
                log_warn(&format!("Failed to call {method}: {err:?}"));
                clear_pending_exception(&mut env);
                None
            }
        }
    }
}

impl Performer for JniCallback {
    fn on_activate_key_map(&self, key_map: KeyMapId) {
        self.call("onActivateKeyMap", "(J)V", key_map, |value| value.v());
    }

    fn on_deactivate_key_map(&self, key_map: KeyMapId) {
        self.call("onDeactivateKeyMap", "(J)V", key_map, |value| value.v());
    }
}

impl ConditionFilter for JniCallback {
    fn is_satisfied(&self, key_map: KeyMapId) -> bool {
        self.call("areConditionsSatisfied", "(J)Z", key_map, |value| value.z())
            .unwrap_or(false)
    }
}

/// jni-rs leaves the exception set on the thread after a failed call, and every JNI call
/// after that would fail too.
pub fn clear_pending_exception(env: &mut JNIEnv) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}
