#[cfg(target_os = "android")]
mod android_compat;
mod bootstrap;
mod ffi;
pub use plain_rs::infrastructure::ffi::ble;
