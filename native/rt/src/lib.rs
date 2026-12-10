//! ActiniumRT 原生后端：Vulkan 设备初始化与 ray-query 阴影内核（开发中）。
//! 通过 JNI 暴露给模组；模组在运行时释放并加载这个 .so 文件。

use ash::vk;

mod platform;
mod rt;

struct RtHolder(Option<rt::Rt>);
unsafe impl Send for RtHolder {}
static RT: std::sync::Mutex<RtHolder> = std::sync::Mutex::new(RtHolder(None));
static DEVICE_INFO: std::sync::Mutex<Option<String>> = std::sync::Mutex::new(None);
static mut STATS_COUNT: i32 = 0;
static mut TRI_CALLS: u32 = 0;
static mut TRI_SCENE_NS: u64 = 0;
static mut TRI_RENDER_NS: u64 = 0;
use std::ffi::{c_char, c_void, CStr, CString};

type PfnGetInstanceProcAddr = unsafe extern "system" fn(vk::Instance, *const c_char) -> Option<unsafe extern "system" fn()>;

// 日志：Android 走 logcat，其他平台走 stderr。
#[cfg(target_os = "android")]
extern "C" {
    fn __android_log_write(prio: i32, tag: *const c_char, text: *const c_char) -> i32;
}

type GetDirectBufferAddressFn = unsafe extern "system" fn(*mut c_void, *mut c_void) -> *mut c_void;

/// JNI 函数表中 GetDirectBufferAddress 的索引。
const JNI_GET_DIRECT_BUFFER_ADDRESS: usize = 230;
/// JNI 函数表中 NewStringUTF 的索引。返回的 jstring 由 JVM 持有，调用方不需要释放。
const JNI_NEW_STRING_UTF: usize = 167;

unsafe fn new_string_utf(env: *mut c_void, text: &str) -> *mut c_void {
    if env.is_null() {
        return std::ptr::null_mut();
    }
    let table = *(env as *mut *mut *mut c_void);
    let f: unsafe extern "system" fn(*mut c_void, *const c_char) -> *mut c_void =
        std::mem::transmute(*table.add(JNI_NEW_STRING_UTF));
    // NewStringUTF 要求 NUL 结尾且不含内部 NUL，先把内部 NUL 换成空格。
    let safe: String = text.chars().map(|c| if c == '\0' { ' ' } else { c }).collect();
    let c = CString::new(safe).unwrap_or_else(|_| CString::new("").unwrap());
    f(env, c.as_ptr())
}

unsafe fn direct_buffer_address(env: *mut c_void, obj: *mut c_void) -> *mut c_void {
    if env.is_null() || obj.is_null() {
        return std::ptr::null_mut();
    }
    let table = *(env as *mut *mut *mut c_void);
    let f: GetDirectBufferAddressFn = std::mem::transmute(*table.add(JNI_GET_DIRECT_BUFFER_ADDRESS));
    f(env, obj)
}

pub(crate) const ANDROID_LOG_INFO: i32 = 4;
const ANDROID_LOG_ERROR: i32 = 6;


/// 日志文件路径：只有设置了环境变量 `ACTRT_LOG` 才写文件，否则只进 logcat。
/// 以前会无条件写到游戏实例根目录，一次会话能留下上万行、1 MB 以上的日志，
/// 玩家既不知道该看也不知道能删；调试时由运行者显式指定路径。
fn log_path() -> Option<&'static std::path::Path> {
    static PATH: std::sync::OnceLock<Option<std::path::PathBuf>> = std::sync::OnceLock::new();
    PATH.get_or_init(|| std::env::var_os("ACTRT_LOG").map(std::path::PathBuf::from))
        .as_deref()
}

fn write_file_log(msg: &str) {
    use std::io::Write;
    let Some(path) = log_path() else { return };
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(path) {
        let _ = writeln!(f, "{}", msg);
    }
}

pub(crate) fn log(level: i32, msg: &str) {
    write_file_log(msg);
    #[cfg(target_os = "android")]
    {
        let tag = CString::new("ActiniumRT").unwrap();
        let safe: String = msg.chars().map(|c| if c == '\0' { ' ' } else { c }).collect();
        let text = CString::new(safe).unwrap();
        unsafe { __android_log_write(level, tag.as_ptr(), text.as_ptr()); }
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = level;
        eprintln!("[ActiniumRT] {}", msg);
    }
}

unsafe fn entry_from_system_loader() -> Option<ash::Entry> {
    let h = match platform::open_vulkan() {
        Some(h) => h,
        None => {
            log(ANDROID_LOG_ERROR, &format!("无法加载 {}", platform::VULKAN_LIB));
            return None;
        }
    };
    let f = match platform::symbol(h, "vkGetInstanceProcAddr") {
        Some(f) => f,
        None => {
            log(ANDROID_LOG_ERROR, "找不到 vkGetInstanceProcAddr");
            return None;
        }
    };
    let gipa: PfnGetInstanceProcAddr = std::mem::transmute(f);
    let gipa_ash: unsafe extern "system" fn(vk::Instance, *const c_char) -> Option<unsafe extern "system" fn()> = gipa;
    Some(ash::Entry::from_static_fn(ash::StaticFn { get_instance_proc_addr: gipa_ash }))
}

unsafe fn probe_device() -> Result<String, String> {
    let entry = entry_from_system_loader().ok_or("no vulkan loader")?;
    let loader = entry.try_enumerate_instance_version().ok().flatten()
        .unwrap_or(vk::API_VERSION_1_0);
    let api = std::cmp::min(loader, vk::API_VERSION_1_3);
    let app = vk::ApplicationInfo::default()
        .application_name(CStr::from_bytes_with_nul(b"actrt\0").unwrap())
        .api_version(api);
    let inst_exts = [ash::khr::get_physical_device_properties2::NAME.as_ptr()];
    let instance = entry
        .create_instance(&vk::InstanceCreateInfo::default()
            .application_info(&app)
            .enabled_extension_names(&inst_exts), None)
        .map_err(|e| format!("create_instance: {:?}", e))?;

    let mut out = String::new();
    let physs = instance
        .enumerate_physical_devices()
        .map_err(|e| format!("enumerate_physical_devices: {:?}", e))?;
    out.push_str(&format!("physical devices: {}\n", physs.len()));
    if let Some(&phys) = physs.first() {
        let props = instance.get_physical_device_properties(phys);
        let name = CStr::from_ptr(props.device_name.as_ptr()).to_string_lossy();
        // driverVersion is implementation-defined. Keep the raw value and label the
        // common 22/10/10 split as a diagnostic hint rather than a universal encoding.
        let dv = props.driver_version;
        out.push_str(&format!("device: {} vendor=0x{:04x} api={}.{}.{}\n",
            name, props.vendor_id,
            vk::api_version_major(props.api_version),
            vk::api_version_minor(props.api_version),
            vk::api_version_patch(props.api_version)));
        out.push_str(&format!("driver: raw=0x{:08x} packed22_10_10={}.{}.{} type={:?}\n",
            dv, dv >> 22, (dv >> 12) & 0x3ff, dv & 0xfff, props.device_type));
        let exts = instance.enumerate_device_extension_properties(phys).unwrap_or_default();
        let has = |n: &str| exts.iter().any(|e| CStr::from_ptr(e.extension_name.as_ptr()).to_str() == Ok(n));
        out.push_str(&format!("as={} ray_query={} rt_pipeline={}\n",
            has("VK_KHR_acceleration_structure"),
            has("VK_KHR_ray_query"),
            has("VK_KHR_ray_tracing_pipeline")));

        // feature 链（通过 push_next 串联）
        let mut asf = vk::PhysicalDeviceAccelerationStructureFeaturesKHR::default();
        let mut rq = vk::PhysicalDeviceRayQueryFeaturesKHR::default();
        let mut f2 = vk::PhysicalDeviceFeatures2::default().push_next(&mut asf).push_next(&mut rq);
        // 用 KHR 入口：我们已启用 VK_KHR_get_physical_device_properties2，
        // 在 1.0/1.1 的 loader 上核心入口可能不存在。
        let props2 = ash::khr::get_physical_device_properties2::Instance::new(&entry, &instance);
        props2.get_physical_device_features2(phys, &mut f2);
        out.push_str(&format!("features: as={} ray_query={}\n",
            asf.acceleration_structure == vk::TRUE, rq.ray_query == vk::TRUE));
    }
    instance.destroy_instance(None);
    Ok(out)
}

#[no_mangle]
pub extern "system" fn Java_com_example_actrt_RtNative_rtInit(
    _env: *mut c_void, _this: *mut c_void,
) -> i32 {
    let res = unsafe { probe_device() };
    match res {
        Ok(s) => {
            if let Ok(mut slot) = DEVICE_INFO.lock() {
                *slot = Some(s.clone());
            }
            log(ANDROID_LOG_INFO, &format!("rtInit ok:\n{}", s));
            match unsafe { rt::Rt::new() } {
                Ok(r) => {
                    log(ANDROID_LOG_INFO, "rt device created");
                    let mut g = RT.lock().unwrap();
                    g.0 = Some(r);
                }
                Err(e) => {
                    // 设备创建失败属于硬失败：通过返回值上报，
                    // 不把 rtInit 当作成功、让后续每一帧都失败。
                    log(ANDROID_LOG_ERROR, &format!("rt device failed: {}", e));
                    return 1;
                }
            }
            0
        }
        Err(e) => {
            log(ANDROID_LOG_ERROR, &format!("rtInit failed: {}", e));
            1
        }
    }
}

/// 返回 rtInit 时探测到的设备与驱动信息；未初始化时返回空串。
/// 旧版 .so 没有这个符号，Java 侧调用时必须捕获 UnsatisfiedLinkError。
#[no_mangle]
pub extern "system" fn Java_com_example_actrt_RtNative_rtDeviceInfo(
    env: *mut c_void, _this: *mut c_void,
) -> *mut c_void {
    let text = DEVICE_INFO
        .lock()
        .ok()
        .and_then(|g| g.clone())
        .unwrap_or_default();
    unsafe { new_string_utf(env, &text) }
}

/// 上传 MC 光照网格：头部 8 个 float（origin xyz、dims xyz、valid、保留），随后每格一个
/// 位打包值 blockLevel | (skyLevel << 4)。只在静态几何重建后调用。
#[no_mangle]
pub extern "system" fn Java_com_example_actrt_RtNative_rtSetLightGrid(
    env: *mut c_void, _this: *mut c_void, grid_obj: *mut c_void, float_count: i32,
) -> i32 {
    if float_count <= 8 { return 2; }
    let ptr = unsafe { direct_buffer_address(env, grid_obj) };
    if ptr.is_null() {
        log(ANDROID_LOG_ERROR, "rtSetLightGrid: null buffer");
        return 3;
    }
    let data = unsafe { std::slice::from_raw_parts(ptr as *const f32, float_count as usize) };
    let mut guard = RT.lock().unwrap();
    match guard.0.as_mut() {
        Some(r) => unsafe {
            match r.set_light_grid(data) {
                Ok(()) => 0,
                Err(e) => {
                    log(ANDROID_LOG_ERROR, &format!("set_light_grid: {}", e));
                    1
                }
            }
        },
        None => 7,
    }
}

/// 原生侧耗时：返回 `dispatch_us << 32 | readback_us` 的均值（累计值除以帧数）。
/// 没有数据时返回 0。
#[no_mangle]
pub extern "system" fn Java_com_example_actrt_RtNative_rtTimings(
    _env: *mut c_void, _this: *mut c_void,
) -> i64 {
    let guard = RT.lock().unwrap();
    match guard.0.as_ref() {
        Some(r) if r.perf_frames > 0 => {
            let frames = r.perf_frames as u64;
            let dispatch_us = (r.perf_dispatch_ns / frames) / 1000;
            let readback_us = (r.perf_readback_ns / frames) / 1000;
            ((dispatch_us << 32) | (readback_us & 0xFFFF_FFFF)) as i64
        }
        _ => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_actrt_RtNative_rtResize(
    _env: *mut c_void, _this: *mut c_void, _w: i32, _h: i32,
) {}

#[no_mangle]
pub extern "system" fn Java_com_example_actrt_RtNative_rtShutdown(
    _env: *mut c_void, _this: *mut c_void,
) {}

#[no_mangle]
pub extern "system" fn JNI_OnLoad(_vm: *mut c_void, _res: *mut c_void) -> i32 {
    log(ANDROID_LOG_INFO, "libactrt loaded");
    0x00010006
}

#[no_mangle]
pub extern "system" fn Java_com_example_actrt_RtNative_rtShadowWorldTri(
    env: *mut c_void, _this: *mut c_void,
    w: i32, h: i32,
    depth_obj: *mut c_void, verts_obj: *mut c_void, vert_count: i32,
    trans_obj: *mut c_void, trans_count: i32,
    dyn_obj: *mut c_void, dyn_count: i32,
    shadow_obj: *mut c_void, shadow_count: i32,
    ao_strength: i32, ao_samples: i32,
    vp_obj: *mut c_void,
    cam_obj: *mut c_void, out_obj: *mut c_void,
    lights_obj: *mut c_void, light_count: i32, light_out_obj: *mut c_void,
    static_rev: i32,
) -> i32 {
    if w <= 0 || h <= 0 { return 2; }
    let depth = unsafe { direct_buffer_address(env, depth_obj) };
    let verts = unsafe { direct_buffer_address(env, verts_obj) };
    let trans = unsafe { direct_buffer_address(env, trans_obj) };
    let dynv = unsafe { direct_buffer_address(env, dyn_obj) };
    let shdv = unsafe { direct_buffer_address(env, shadow_obj) };
    let vp = unsafe { direct_buffer_address(env, vp_obj) };
    let cam = unsafe { direct_buffer_address(env, cam_obj) };
    let out = unsafe { direct_buffer_address(env, out_obj) };
    let lights = unsafe { direct_buffer_address(env, lights_obj) };
    let lout = unsafe { direct_buffer_address(env, light_out_obj) };
    if depth.is_null() || verts.is_null() || cam.is_null() || out.is_null() || vp.is_null()
        || lout.is_null()
        || (trans.is_null() && trans_count > 0)
        || (dynv.is_null() && dyn_count > 0)
        || (shdv.is_null() && shadow_count > 0) {
        log(ANDROID_LOG_ERROR, "rtShadowWorldTri: null buffer");
        return 3;
    }
    let n = (w as usize) * (h as usize);
    let src = unsafe { std::slice::from_raw_parts(depth as *const f32, n) };
    let camv = unsafe { std::slice::from_raw_parts(cam as *const f32, 24) };
    let vpv = unsafe { std::slice::from_raw_parts(vp as *const f32, 16) };
    let outp = unsafe { std::slice::from_raw_parts_mut(out as *mut u8, n * 4) };
    let mut cams = [0f32; 24];
    cams.copy_from_slice(camv);
    let mut vparr = [0f32; 16];
    vparr.copy_from_slice(vpv);
    let vert_slice = unsafe { std::slice::from_raw_parts(verts as *const f32, (vert_count.max(0) as usize) * 3) };
    let trans_slice: &[f32] = if trans_count > 0 && !trans.is_null() {
        unsafe { std::slice::from_raw_parts(trans as *const f32, (trans_count as usize) * 3) }
    } else { &[] };
    let dyn_slice: &[f32] = if dyn_count > 0 && !dynv.is_null() {
        unsafe { std::slice::from_raw_parts(dynv as *const f32, (dyn_count as usize) * 3) }
    } else { &[] };
    let shadow_slice: &[f32] = if shadow_count > 0 && !shdv.is_null() {
        unsafe { std::slice::from_raw_parts(shdv as *const f32, (shadow_count as usize) * 3) }
    } else { &[] };
    let lights_slice: &[f32] = if light_count > 0 && !lights.is_null() {
        unsafe { std::slice::from_raw_parts(lights as *const f32,
            (light_count as usize).min(8) * 8) }
    } else { &[] };
    let light_out_slice: &mut [u8] =
        unsafe { std::slice::from_raw_parts_mut(lout as *mut u8, n * 4) };
    let mut guard = RT.lock().unwrap();
    let mut ran = false;
    unsafe {
        if let Some(r) = guard.0.as_mut() {
            ran = true;
            let ts = std::time::Instant::now();
            if let Err(e) = r.build_scene_tris(vert_slice, trans_slice, dyn_slice, shadow_slice, static_rev.max(0) as u32) {
                log(ANDROID_LOG_ERROR, &format!("build_scene_tris: {}", e));
                return 5;
            }
            let te = std::time::Instant::now();
            if let Err(e) = r.render(w as usize, h as usize, src, &cams, outp,
                (ao_strength.max(0) as u32) * 10, ao_samples.max(1) as u32, &vparr,
                lights_slice, light_out_slice) {
                log(ANDROID_LOG_ERROR, &format!("render: {}", e));
                return 6;
            }
            let tr = std::time::Instant::now();
            TRI_CALLS += 1;
            TRI_SCENE_NS += (te - ts).as_nanos() as u64;
            TRI_RENDER_NS += (tr - te).as_nanos() as u64;
            if TRI_CALLS % 300 == 0 {
                log(ANDROID_LOG_INFO, &format!(
                    "tri perf: scene={:.2}ms render={:.2}ms verts={}",
                    TRI_SCENE_NS as f64 / 1e6 / TRI_CALLS as f64,
                    TRI_RENDER_NS as f64 / 1e6 / TRI_CALLS as f64,
                    vert_count));
            }
            let (dark, avg) = r.last_stats;
            if STATS_COUNT < 5 {
                STATS_COUNT += 1;
                log(ANDROID_LOG_INFO, &format!("tri vis stats: dark={}/{} avg={}", dark, w * h, avg));
            }
        }
    }
    if ran { 0 } else { 7 }
}
