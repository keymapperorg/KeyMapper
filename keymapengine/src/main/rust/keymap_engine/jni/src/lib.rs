use jni::JNIEnv;
use jni::objects::JObject;
use jni::sys::jstring;

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_sds100_keymapper_keymapengine_KeyMapEngine_version(
    env: JNIEnv,
    _this: JObject,
) -> jstring {
    env.new_string("Hello world")
        .expect("Failed to create Java string")
        .into_raw()
}
