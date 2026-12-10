//! 平台差异集中在这里：Vulkan 加载器的名字与动态库加载调用。
//!
//! 支持 Android arm64、Linux x86_64/aarch64、Windows x86_64。API 只有 Vulkan，
//! 因此差异仅限于"怎么把 libvulkan 打开、怎么取符号"。

use std::ffi::{c_char, c_void, CString};

/// 各平台的 Vulkan 加载器名字。
#[cfg(target_os = "android")]
pub const VULKAN_LIB: &str = "libvulkan.so";
#[cfg(target_os = "linux")]
pub const VULKAN_LIB: &str = "libvulkan.so.1";
#[cfg(windows)]
pub const VULKAN_LIB: &str = "vulkan-1.dll";

#[cfg(not(windows))]
mod imp {
    use super::*;
    extern "C" {
        fn dlopen(f: *const c_char, flag: i32) -> *mut c_void;
        fn dlsym(h: *mut c_void, s: *const c_char) -> *mut c_void;
    }
    const RTLD_NOW: i32 = 2;

    pub fn open(name: &str) -> Option<*mut c_void> {
        let c = CString::new(name).ok()?;
        let h = unsafe { dlopen(c.as_ptr(), RTLD_NOW) };
        if h.is_null() { None } else { Some(h) }
    }

    pub fn sym(h: *mut c_void, name: &str) -> Option<*mut c_void> {
        let c = CString::new(name).ok()?;
        let f = unsafe { dlsym(h, c.as_ptr()) };
        if f.is_null() { None } else { Some(f) }
    }
}

#[cfg(windows)]
mod imp {
    use super::*;
    extern "system" {
        fn LoadLibraryW(name: *const u16) -> *mut c_void;
        fn GetProcAddress(h: *mut c_void, name: *const u8) -> *mut c_void;
    }

    pub fn open(name: &str) -> Option<*mut c_void> {
        let wide: Vec<u16> = name.encode_utf16().chain(std::iter::once(0)).collect();
        let h = unsafe { LoadLibraryW(wide.as_ptr()) };
        if h.is_null() { None } else { Some(h) }
    }

    pub fn sym(h: *mut c_void, name: &str) -> Option<*mut c_void> {
        let c = CString::new(name).ok()?;
        let f = unsafe { GetProcAddress(h, c.as_ptr() as *const u8) };
        if f.is_null() { None } else { Some(f) }
    }
}

/// 打开系统 Vulkan 加载器并返回句柄。
pub fn open_vulkan() -> Option<*mut c_void> {
    imp::open(VULKAN_LIB)
}

/// 从句柄取符号。
pub fn symbol(handle: *mut c_void, name: &str) -> Option<*mut c_void> {
    imp::sym(handle, name)
}
