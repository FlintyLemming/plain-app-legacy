//! Runtime compatibility shims for Android API 26-27 (Android 8.0/8.1).
//!
//! `plain-core`'s Android media transcoder links directly against
//! `AMediaExtractor_getSampleSize` in `libmediandk.so`, which was introduced in
//! Android 9 (API 28). Without a local definition inside `libplain_rust.so`,
//! Bionic fails `dlopen` on API 26-27 before `MainApp.onCreate` finishes.

use std::ffi::{c_char, c_int, c_void};
use std::sync::OnceLock;

type GetSampleSizeFn = unsafe extern "C" fn(*mut c_void) -> isize;

// Android bionic <dlfcn.h> constants (identical across LP32 and LP64).
const RTLD_LAZY: c_int = 0x00001;
const RTLD_NOLOAD: c_int = 0x00004;

#[link(name = "dl")]
unsafe extern "C" {
    fn dlopen(filename: *const c_char, flags: c_int) -> *mut c_void;
    fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
}

fn resolve_get_sample_size() -> Option<GetSampleSizeFn> {
    static SYMBOL: OnceLock<Option<GetSampleSizeFn>> = OnceLock::new();
    *SYMBOL.get_or_init(|| {
        // SAFETY: Querying `libmediandk.so` directly by its own dlopen handle
        // avoids resolving back into `libplain_rust.so`. The handle is kept
        // open for the process lifetime because the resolved function pointer
        // is cached in `SYMBOL` (and `libmediandk.so` is already DT_NEEDED).
        unsafe {
            let mut handle = dlopen(c"libmediandk.so".as_ptr(), RTLD_NOLOAD | RTLD_LAZY);
            if handle.is_null() {
                handle = dlopen(c"libmediandk.so".as_ptr(), RTLD_LAZY);
            }
            if handle.is_null() {
                return None;
            }
            let sym = dlsym(handle, c"AMediaExtractor_getSampleSize".as_ptr());
            if sym.is_null() {
                None
            } else {
                Some(std::mem::transmute::<*mut c_void, GetSampleSizeFn>(sym))
            }
        }
    })
}

/// Forwards to `libmediandk.so`'s `AMediaExtractor_getSampleSize` on API 28+,
/// and returns `-1` on API 26-27 where the symbol does not exist.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn AMediaExtractor_getSampleSize(extractor: *mut c_void) -> isize {
    match resolve_get_sample_size() {
        // SAFETY: `real_fn` is the verified `libmediandk.so` symbol and
        // `extractor` is forwarded untouched from the caller.
        Some(real_fn) => unsafe { real_fn(extractor) },
        None => -1,
    }
}
