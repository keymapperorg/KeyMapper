/// Log a warning to logcat.
#[cfg(target_os = "android")]
pub fn log_warn(message: &str) {
    use std::ffi::{CString, c_char, c_int};

    const ANDROID_LOG_WARN: c_int = 5;

    #[link(name = "log")]
    unsafe extern "C" {
        fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    if let Ok(text) = CString::new(message) {
        unsafe {
            __android_log_write(ANDROID_LOG_WARN, c"KeyMapEngine".as_ptr(), text.as_ptr());
        }
    }
}

/// There is no logcat when running the tests on the host.
#[cfg(not(target_os = "android"))]
pub fn log_warn(message: &str) {
    eprintln!("{message}");
}
