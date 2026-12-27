//! 面向 Android（arm64）的最小 Vulkan 计算框架，MIT 许可。
//!
//! 提供设备初始化、计算管线模板，以及把 RGBA8 效果缓冲渲染进 Java
//! direct ByteBuffer 的 JNI 桥接。自定义 shader 写在 `shaders/effect.comp`，
//! 其余管线代码保持不变。

use ash::vk;
use std::ffi::{c_char, c_void, CStr};

type Gipa = unsafe extern "system" fn(vk::Instance, *const c_char) -> Option<unsafe extern "system" fn()>;
type GetBufAddr = unsafe extern "system" fn(*mut c_void, *mut c_void) -> *mut c_void;
const JNI_GET_DIRECT_BUFFER_ADDRESS: usize = 230;

mod platform;

fn log(msg: &str) {
    eprintln!("[actrt] {}", msg);
    if let Ok(path) = std::env::var("ACTFX_LOG") {
        use std::io::Write;
        if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(path) {
            let _ = writeln!(f, "{}", msg);
        }
    }
}

/// 描述符数组的槽位数：binding 0（存储缓冲）与 binding 1（采样纹理）各 4 个。
const SLOTS: u32 = 4;
/// bindBuffer 槽位数：0..3 给 binding 0 数组和 binding 3/4 用，额外 2 个（4/5）给光追辅助缓冲。
const BIND_SLOTS: usize = SLOTS as usize + 2;

/// 由 Java 侧设置的校验开关（0/1）；与 ACTRT_VALIDATION 环境变量取或。
/// 自定义 Vulkan ICD（例如 Turnip）：在 dlopen 之前写入 VK_ICD_FILENAMES。
static ICD_JSON: std::sync::Mutex<Option<String>> = std::sync::Mutex::new(None);

/// 借用的外部设备句柄：(VkInstance, VkPhysicalDevice, VkDevice, VkQueue, 队列族)。
static EXTERNAL: std::sync::Mutex<Option<(u64, u64, u64, u64, u32, bool)>> = std::sync::Mutex::new(None);
static LAST_INIT_ERROR: std::sync::Mutex<String> = std::sync::Mutex::new(String::new());

/// 借用的外部图像视图：每槽位一个 VkImageView 原始地址（0 表示该槽未借用）。
static EXTERNAL_VIEWS: std::sync::Mutex<[u64; 4]> = std::sync::Mutex::new([0; 4]);
/// 外部图像句柄与 aspect 位（1=depth, 2=stencil），用于采样前做布局转换
static EXTERNAL_IMAGES: std::sync::Mutex<[u64; 4]> = std::sync::Mutex::new([0; 4]);
static EXTERNAL_ASPECT: std::sync::Mutex<[u32; 4]> = std::sync::Mutex::new([1; 4]);

/// 每帧相机参数：invViewProj（列主序 16 float）、相机世界坐标、指向太阳的方向、主目标尺寸。
#[derive(Clone, Copy)]
struct FrameCamera {
    inv_view_proj: [f32; 16],
    cam_pos: [f32; 3],
    sun_dir: [f32; 3],
    main_w: u32,
    main_h: u32,
}
const CAMERA_IDENTITY: FrameCamera = FrameCamera {
    inv_view_proj: [1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0],
    cam_pos: [0.0, 0.0, 0.0],
    sun_dir: [0.0, 1.0, 0.0],
    main_w: 0,
    main_h: 0,
};
static FRAME_CAMERA: std::sync::Mutex<FrameCamera> = std::sync::Mutex::new(CAMERA_IDENTITY);

/// 加速结构构建诊断：尺寸、实例数、顶点/索引设备地址、AS 地址。
static ACCEL_DEBUG: std::sync::Mutex<String> = std::sync::Mutex::new(String::new());

fn accel_note(text: String) {
    if let Ok(mut slot) = ACCEL_DEBUG.lock() { *slot = text; }
}

static VALIDATION_FLAG: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
/// 诊断：环境变量是否被读到、驱动是否提供该层。
static VALIDATION_ENV_SEEN: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
static VALIDATION_LAYER_FOUND: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// 运行时断言：记录违反状态机约定的调用（设备无 validation layer 时的兜底）。
static CHECK_COUNT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
static CHECK_LOG: std::sync::Mutex<Vec<String>> = std::sync::Mutex::new(Vec::new());

fn note_check(msg: &str) {
    CHECK_COUNT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    if let Ok(mut l) = CHECK_LOG.lock() {
        if l.len() >= 8 { l.remove(0); }
        l.push(msg.to_string());
    }
}

/// validation layer 的消息（最多保留 32 条），供 validationLog() 读取。
static VALIDATION_MSGS: std::sync::Mutex<Vec<String>> = std::sync::Mutex::new(Vec::new());

unsafe extern "system" fn debug_callback_fn(
    severity: vk::DebugUtilsMessageSeverityFlagsEXT, _types: vk::DebugUtilsMessageTypeFlagsEXT,
    data: *const vk::DebugUtilsMessengerCallbackDataEXT, _user: *mut c_void,
) -> vk::Bool32 {
    if data.is_null() { return vk::FALSE; }
    let d = &*data;
    let msg = if d.p_message.is_null() { String::from("(null)") }
        else { CStr::from_ptr(d.p_message).to_string_lossy().to_string() };
    let level = if severity.contains(vk::DebugUtilsMessageSeverityFlagsEXT::ERROR) { "ERROR" }
        else if severity.contains(vk::DebugUtilsMessageSeverityFlagsEXT::WARNING) { "WARN" }
        else { "INFO" };
    if let Ok(mut list) = VALIDATION_MSGS.lock() {
        if list.len() >= 32 { list.remove(0); }
        list.push(format!("[{}] {}", level, msg));
    }
    vk::FALSE
}

struct Gpu {
    /// 在整个实例生命周期内持有 Vulkan loader。
    #[allow(dead_code)]
    entry: ash::Entry,
    instance: ash::Instance,
    device: ash::Device,
    phys: vk::PhysicalDevice,
    queue: vk::Queue,
    pool: vk::CommandPool,
    layout: vk::DescriptorSetLayout,
    desc_pool: vk::DescriptorPool,
    desc_set: vk::DescriptorSet,
    pipe_layout: vk::PipelineLayout,
    pipelines: Vec<vk::Pipeline>,
    shaders: Vec<vk::ShaderModule>,
    out_buf: vk::Buffer,
    out_mem: vk::DeviceMemory,
    read_buf: vk::Buffer,
    read_mem: vk::DeviceMemory,
    cap: usize,
    scene_img: vk::Image,
    scene_view: vk::ImageView,
    scene_mem: vk::DeviceMemory,
    scene_sampler: vk::Sampler,
    /// 外部图像视图的采样器：最近邻 + clamp（深度格式通常不支持线性过滤）
    ext_sampler: vk::Sampler,
    scene_w: u32,
    scene_h: u32,
    scene_staging: vk::Buffer,
    scene_staging_mem: vk::DeviceMemory,
    depth_buf: vk::Buffer,
    depth_mem: vk::DeviceMemory,
    depth_cap: usize,
    depth_staging: vk::Buffer,
    depth_staging_mem: vk::DeviceMemory,
    dummy_depth: vk::Buffer,
    dummy_depth_mem: vk::DeviceMemory,
    cache: vk::PipelineCache,
    // ---- 每帧单次提交所需的复用资源 ----
    cb: [vk::CommandBuffer; 2],
    /// 当前记录的槽位与正在使用的命令缓冲。
    frame_slot: usize,
    cb_active: vk::CommandBuffer,
    fence: [vk::Fence; 2],
    read_buf_b: vk::Buffer,
    read_mem_b: vk::DeviceMemory,
    flip: usize,
    pending: [bool; 2],
    /// 上一帧产出、本帧可读的尺寸，用于延迟读回。
    last_n: usize,
    /// 统计：创建/销毁的句柄数，用于泄漏自检。
    created: u32,
    destroyed: u32,
    /// 设备摘要：init 时生成一次，供 deviceJson() 返回。
    device_info: String,
    /// 是否拥有 instance/device（借用游戏的设备时为 false，关闭时不能销毁它们）
    own: bool,
    /// 加速结构：id -> (as, buffer, memory, device_address)。
    accels: std::collections::HashMap<u32,
        (vk::AccelerationStructureKHR, vk::Buffer, vk::DeviceMemory, u64)>,
    /// 各 id 是否为顶层结构（TLAS）。TLAS 不能被当作实例引用。
    accel_top: std::collections::HashMap<u32, bool>,
    /// 当前绑到 binding 2 的加速结构 id。
    bound_accel: u32,
    /// 已被新 BLAS 替换、但可能仍被旧 TLAS 引用的旧 BLAS。等新 TLAS 构建成功并
    /// 调用 flushRetired（等待 GPU 空闲）后才真正销毁。
    retired_accels: Vec<(vk::AccelerationStructureKHR, vk::Buffer, vk::DeviceMemory)>,
    /// minAccelerationStructureScratchOffsetAlignment（至少 1）。
    as_scratch_align: u64,
    /// 输入纹理：id -> (image, view, memory, w, h)。给通道传入任意图像。
    textures: std::collections::HashMap<u32,
        (vk::Image, vk::ImageView, vk::DeviceMemory, u32, u32, vk::Sampler)>,
    /// 当前绑到 binding 1 的纹理 id（0 表示场景色）。
    bound_tex: u32,
    /// 4 个缓冲槽与 4 个纹理槽当前绑定的资源 id（0 表示默认）。
    bound_buffers: [u32; BIND_SLOTS],
    bound_textures: [u32; SLOTS as usize],
    /// 通用存储缓冲：id -> (buffer, memory, size)。给通道传入任意数据。
    resources: std::collections::HashMap<u32, (vk::Buffer, vk::DeviceMemory, u64)>,
    /// 加速结构加载器；设备不支持时为 None，框架仍可做纯 compute。
    debug_messenger: Option<vk::DebugUtilsMessengerEXT>,
    validation_on: bool,
    as_loader: Option<ash::khr::acceleration_structure::Device>,
    /// 是否启用了 ray_query（着色器里可用的前提）。
    ray_query: bool,
    /// 帧是否已开始记录；beginFrame 与 endFrame 之间记录各通道。
    frame_open: bool,
    /// 本帧已记录的通道数，用于查询槽位。
    frame_passes: u32,
    /// 本帧是否提供了深度。
    depth_valid: bool,
    /// GPU 计时查询池：每个通道两个查询点。
    query_pool: vk::QueryPool,
    /// 上一帧各通道的 GPU 微秒（起点、终点），供 passTimings 读取。
    pass_us: Vec<u32>,
    /// 每套读回缓冲对应的通道数，用于读回时解析计时。
    pending_passes: [u32; 2],
    /// 输出格式：0 = RGBA8（每像素 4 字节），1 = RGBA32F（每像素 16 字节，原始浮点）。
    out_format: u32,
    /// 上一次 render 的 dispatch / 提交后检查耗时（微秒）。
    last_dispatch_us: u32,
    last_readback_us: u32,
    /// beginFrame 传入的 CPU 深度快照尺寸（给旧着色器的 PC 用）。
    depth_w: u32,
    depth_h: u32,
    /// 合成到主颜色用的 graphics 管线 / render pass / framebuffer 缓存。
    compose_layout: vk::PipelineLayout,
    compose_pipeline: vk::Pipeline,
    compose_debug_pipeline: vk::Pipeline,
    compose_rp: vk::RenderPass,
    compose_fb: vk::Framebuffer,
    compose_fb_view: u64,
    compose_fb_w: u32,
    compose_fb_h: u32,
}

unsafe fn system_entry() -> Result<ash::Entry, String> {
    let h = platform::open_vulkan()
        .ok_or_else(|| format!("无法加载 {}", platform::VULKAN_LIB))?;
    let f = platform::symbol(h, "vkGetInstanceProcAddr")
        .ok_or("找不到 vkGetInstanceProcAddr")?;
    let gipa: Gipa = std::mem::transmute(f);
    Ok(ash::Entry::from_static_fn(ash::StaticFn { get_instance_proc_addr: gipa }))
}

#[inline]
fn align_up(v: u64, align: u64) -> u64 {
    let a = align.max(1);
    (v + a - 1) & !(a - 1)
}

fn mem_type(inst: &ash::Instance, phys: vk::PhysicalDevice, bits: u32, flags: vk::MemoryPropertyFlags) -> u32 {
    let props = unsafe { inst.get_physical_device_memory_properties(phys) };
    for i in 0..props.memory_type_count {
        if bits & (1 << i) != 0 && props.memory_types[i as usize].property_flags.contains(flags) {
            return i;
        }
    }
    0
}

impl Gpu {

    /// 用给定的设备/实例/队列完成剩余建造（描述符、管线、缓存）。
    /// 自建与外部借用两条路径共用，差别只在入口。
    #[allow(clippy::too_many_arguments)]
    unsafe fn assemble(entry: ash::Entry, instance: ash::Instance, device: ash::Device,
                       phys: vk::PhysicalDevice, queue: vk::Queue, qfam: u32,
                       mut info: String, has_as: bool, has_rq: bool,
                       debug_messenger: Option<vk::DebugUtilsMessengerEXT>,
                       validation_on: bool, own: bool) -> Result<Gpu, String> {
        let pool = device.create_command_pool(&vk::CommandPoolCreateInfo::default().queue_family_index(qfam)
            .flags(vk::CommandPoolCreateFlags::RESET_COMMAND_BUFFER), None).map_err(|e| format!("pool: {:?}", e))?;

        let binding = [
            vk::DescriptorSetLayoutBinding::default().binding(0)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).descriptor_count(SLOTS)
                .stage_flags(vk::ShaderStageFlags::COMPUTE | vk::ShaderStageFlags::FRAGMENT),
            vk::DescriptorSetLayoutBinding::default().binding(1)
                .descriptor_type(vk::DescriptorType::COMBINED_IMAGE_SAMPLER).descriptor_count(SLOTS)
                .stage_flags(vk::ShaderStageFlags::COMPUTE | vk::ShaderStageFlags::FRAGMENT),
            vk::DescriptorSetLayoutBinding::default().binding(2)
                .descriptor_type(vk::DescriptorType::ACCELERATION_STRUCTURE_KHR).descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(3)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::COMPUTE | vk::ShaderStageFlags::FRAGMENT),
            // binding 5：光追辅助表头（实例→槽位映射、材质表、alpha 掩码）
            vk::DescriptorSetLayoutBinding::default().binding(5)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::COMPUTE),
            // binding 6：光追辅助顶点数据（每个顶点 u,v,材质号）
            vk::DescriptorSetLayoutBinding::default().binding(6)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::COMPUTE),
        ];
        let layout = device.create_descriptor_set_layout(&vk::DescriptorSetLayoutCreateInfo::default().bindings(&binding), None)
            .map_err(|e| format!("dsl: {:?}", e))?;
        let sizes = [
            vk::DescriptorPoolSize::default().ty(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(SLOTS + 3),
            vk::DescriptorPoolSize::default().ty(vk::DescriptorType::COMBINED_IMAGE_SAMPLER)
                .descriptor_count(SLOTS),
            vk::DescriptorPoolSize::default().ty(vk::DescriptorType::ACCELERATION_STRUCTURE_KHR).descriptor_count(1),
        ];
        let desc_pool = device.create_descriptor_pool(&vk::DescriptorPoolCreateInfo::default().max_sets(1).pool_sizes(&sizes), None)
            .map_err(|e| format!("dpool: {:?}", e))?;
        let desc_set = device.allocate_descriptor_sets(&vk::DescriptorSetAllocateInfo::default()
            .descriptor_pool(desc_pool).set_layouts(&[layout])).map_err(|e| format!("dset: {:?}", e))?[0];
        let push = vk::PushConstantRange::default().stage_flags(vk::ShaderStageFlags::COMPUTE).offset(0).size(128);
        let pipe_layout = device.create_pipeline_layout(&vk::PipelineLayoutCreateInfo::default()
            .set_layouts(&[layout]).push_constant_ranges(&[push]), None).map_err(|e| format!("pl: {:?}", e))?;
        let mut shaders: Vec<vk::ShaderModule> = Vec::new();
        let mut pipelines: Vec<vk::Pipeline> = Vec::new();
        // 编译和磁盘缓存共用同一个 cache 实例：每个 pass 新建 cache 会让保存的
        // 文件失去意义（它从未记录过已编译的 PSO）。
        let cache = Self::load_cache(&device);
        let blobs: [&[u8]; 6] = [
            include_bytes!("../shaders/effect.spv"),
            include_bytes!("../shaders/pass_vignette.spv"),
            include_bytes!("../shaders/debug_probe.spv"),
            include_bytes!("../shaders/shadow_probe.spv"),
            include_bytes!("../shaders/world_effect.spv"),
            include_bytes!("../shaders/pathtrace.spv"),
        ];
        for i in 0..blobs.len() {
            let mut spv = std::io::Cursor::new(blobs[i]);
            let code = ash::util::read_spv(&mut spv).map_err(|e| format!("spv {}: {:?}", i, e))?;
            let shader = device.create_shader_module(&vk::ShaderModuleCreateInfo::default().code(&code), None)
                .map_err(|e| format!("shader {}: {:?}", i, e))?;
            let stage = vk::PipelineShaderStageCreateInfo::default().stage(vk::ShaderStageFlags::COMPUTE)
                .module(shader).name(CStr::from_bytes_with_nul(b"main\0").unwrap());
            let ci = [vk::ComputePipelineCreateInfo::default().stage(stage).layout(pipe_layout)];
            let p = device.create_compute_pipelines(cache, &ci, None)
                .map_err(|(_, e)| format!("pipeline {}: {:?}", i, e))?[0];
            shaders.push(shader);
            pipelines.push(p);
        }

        // ---- 合成管线：全屏三角形读取效果缓冲，以覆盖方式写回游戏主颜色（RGBA8/GENERAL） ----
        let load_compose_shader = |bytes: &[u8]| -> Result<vk::ShaderModule, String> {
            let mut spv = std::io::Cursor::new(bytes);
            let code = ash::util::read_spv(&mut spv).map_err(|e| format!("compose spv: {:?}", e))?;
            device.create_shader_module(&vk::ShaderModuleCreateInfo::default().code(&code), None)
                .map_err(|e| format!("compose shader: {:?}", e))
        };
        let compose_vs = load_compose_shader(include_bytes!("../shaders/compose.vert.spv"))?;
        let compose_fs = load_compose_shader(include_bytes!("../shaders/compose.frag.spv"))?;
        shaders.push(compose_vs);
        shaders.push(compose_fs);
        let compose_push = vk::PushConstantRange::default()
            .stage_flags(vk::ShaderStageFlags::FRAGMENT).offset(0).size(16);
        let compose_layout = device.create_pipeline_layout(&vk::PipelineLayoutCreateInfo::default()
            .set_layouts(&[layout]).push_constant_ranges(&[compose_push]), None)
            .map_err(|e| format!("compose pl: {:?}", e))?;
        let color_attachment = vk::AttachmentDescription::default()
            .format(vk::Format::R8G8B8A8_UNORM)
            .samples(vk::SampleCountFlags::TYPE_1)
            .load_op(vk::AttachmentLoadOp::LOAD)
            .store_op(vk::AttachmentStoreOp::STORE)
            .stencil_load_op(vk::AttachmentLoadOp::DONT_CARE)
            .stencil_store_op(vk::AttachmentStoreOp::DONT_CARE)
            .initial_layout(vk::ImageLayout::GENERAL)
            .final_layout(vk::ImageLayout::GENERAL);
        let color_ref = [vk::AttachmentReference::default().attachment(0).layout(vk::ImageLayout::GENERAL)];
        let compose_subpass = [vk::SubpassDescription::default()
            .pipeline_bind_point(vk::PipelineBindPoint::GRAPHICS).color_attachments(&color_ref)];
        let compose_dep = [vk::SubpassDependency::default()
            .src_subpass(vk::SUBPASS_EXTERNAL).dst_subpass(0)
            .src_stage_mask(vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT)
            .src_access_mask(vk::AccessFlags::COLOR_ATTACHMENT_WRITE)
            .dst_stage_mask(vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT)
            .dst_access_mask(vk::AccessFlags::COLOR_ATTACHMENT_READ | vk::AccessFlags::COLOR_ATTACHMENT_WRITE)];
        let compose_rp = device.create_render_pass(&vk::RenderPassCreateInfo::default()
            .attachments(&[color_attachment]).subpasses(&compose_subpass).dependencies(&compose_dep), None)
            .map_err(|e| format!("compose rp: {:?}", e))?;
        let stage_vs = vk::PipelineShaderStageCreateInfo::default()
            .stage(vk::ShaderStageFlags::VERTEX).module(compose_vs)
            .name(CStr::from_bytes_with_nul(b"main\0").unwrap());
        let stage_fs = vk::PipelineShaderStageCreateInfo::default()
            .stage(vk::ShaderStageFlags::FRAGMENT).module(compose_fs)
            .name(CStr::from_bytes_with_nul(b"main\0").unwrap());
        let compose_stages = [stage_vs, stage_fs];
        let compose_vertex_input = vk::PipelineVertexInputStateCreateInfo::default();
        let compose_input_assembly = vk::PipelineInputAssemblyStateCreateInfo::default()
            .topology(vk::PrimitiveTopology::TRIANGLE_LIST);
        let compose_viewport_state = vk::PipelineViewportStateCreateInfo::default()
            .viewport_count(1).scissor_count(1);
        let compose_raster = vk::PipelineRasterizationStateCreateInfo::default()
            .polygon_mode(vk::PolygonMode::FILL)
            .cull_mode(vk::CullModeFlags::NONE)
            .front_face(vk::FrontFace::COUNTER_CLOCKWISE)
            .line_width(1.0);
        let compose_multisample = vk::PipelineMultisampleStateCreateInfo::default()
            .rasterization_samples(vk::SampleCountFlags::TYPE_1);
        // 乘法混合：RGB 结果 = dst * src（片元输出阴影系数），alpha 保持 dst。
        // 这样合成只压暗真正被遮挡的像素，其余像素完全不变（不再整幅覆盖/压暗）。
        let compose_blend_attach = [vk::PipelineColorBlendAttachmentState::default()
            .blend_enable(true)
            .src_color_blend_factor(vk::BlendFactor::ZERO)
            .dst_color_blend_factor(vk::BlendFactor::SRC_COLOR)
            .color_blend_op(vk::BlendOp::ADD)
            .src_alpha_blend_factor(vk::BlendFactor::ZERO)
            .dst_alpha_blend_factor(vk::BlendFactor::ONE)
            .alpha_blend_op(vk::BlendOp::ADD)
            .color_write_mask(vk::ColorComponentFlags::RGBA)];
        let compose_blend = vk::PipelineColorBlendStateCreateInfo::default()
            .attachments(&compose_blend_attach);
        // 调试视图（M1 pathtrace 法线可视化）使用覆盖写入：不混合，直接把 RGB 写到主颜色。
        let compose_blend_attach_over = [vk::PipelineColorBlendAttachmentState::default()
            .blend_enable(false).color_write_mask(vk::ColorComponentFlags::RGBA)];
        let compose_blend_over = vk::PipelineColorBlendStateCreateInfo::default()
            .attachments(&compose_blend_attach_over);
        let compose_dynamic_states = [vk::DynamicState::VIEWPORT, vk::DynamicState::SCISSOR];
        let compose_dynamic = vk::PipelineDynamicStateCreateInfo::default()
            .dynamic_states(&compose_dynamic_states);
        let compose_ci = [vk::GraphicsPipelineCreateInfo::default()
            .stages(&compose_stages)
            .vertex_input_state(&compose_vertex_input)
            .input_assembly_state(&compose_input_assembly)
            .viewport_state(&compose_viewport_state)
            .rasterization_state(&compose_raster)
            .multisample_state(&compose_multisample)
            .color_blend_state(&compose_blend)
            .dynamic_state(&compose_dynamic)
            .layout(compose_layout)
            .render_pass(compose_rp)
            .subpass(0)];
        let compose_ci_over = [vk::GraphicsPipelineCreateInfo::default()
            .stages(&compose_stages)
            .vertex_input_state(&compose_vertex_input)
            .input_assembly_state(&compose_input_assembly)
            .viewport_state(&compose_viewport_state)
            .rasterization_state(&compose_raster)
            .multisample_state(&compose_multisample)
            .color_blend_state(&compose_blend_over)
            .dynamic_state(&compose_dynamic)
            .layout(compose_layout)
            .render_pass(compose_rp)
            .subpass(0)];
        let compose_pipeline = device.create_graphics_pipelines(cache, &compose_ci, None)
            .map_err(|(_, e)| format!("compose pipeline: {:?}", e))?[0];
        let compose_debug_pipeline = device.create_graphics_pipelines(cache, &compose_ci_over, None)
            .map_err(|(_, e)| format!("compose debug pipeline: {:?}", e))?[0];

        info.push_str(&format!(" as={} rayQuery={}", has_as, has_rq));
        let as_loader = if has_as {
            Some(ash::khr::acceleration_structure::Device::new(&instance, &device))
        } else { None };
        let as_scratch_align = if has_as {
            let mut ap = vk::PhysicalDeviceAccelerationStructurePropertiesKHR::default();
            let mut p2 = vk::PhysicalDeviceProperties2::default().push_next(&mut ap);
            instance.get_physical_device_properties2(phys, &mut p2);
            (ap.min_acceleration_structure_scratch_offset_alignment as u64).max(1)
        } else { 1 };
        let mut gpu = Gpu { entry, instance, device, phys, queue, pool, layout, desc_pool, desc_set,
                 pipe_layout, pipelines, shaders,
                 out_buf: vk::Buffer::null(), out_mem: vk::DeviceMemory::null(),
                 read_buf: vk::Buffer::null(), read_mem: vk::DeviceMemory::null(), cap: 0,
                 scene_img: vk::Image::null(), scene_view: vk::ImageView::null(),
                 scene_mem: vk::DeviceMemory::null(), scene_sampler: vk::Sampler::null(),
                 ext_sampler: vk::Sampler::null(),
                 scene_w: 0, scene_h: 0,
                 scene_staging: vk::Buffer::null(), scene_staging_mem: vk::DeviceMemory::null(),
                 depth_buf: vk::Buffer::null(), depth_mem: vk::DeviceMemory::null(), depth_cap: 0,
                 depth_staging: vk::Buffer::null(), depth_staging_mem: vk::DeviceMemory::null(),
                 dummy_depth: vk::Buffer::null(), dummy_depth_mem: vk::DeviceMemory::null(),
                 cb: [vk::CommandBuffer::null(); 2], frame_slot: 0,
                 cb_active: vk::CommandBuffer::null(), fence: [vk::Fence::null(); 2],
                 read_buf_b: vk::Buffer::null(), read_mem_b: vk::DeviceMemory::null(),
                 flip: 0, pending: [false; 2], last_n: 0, created: 0, destroyed: 0,
                 accels: std::collections::HashMap::new(), accel_top: std::collections::HashMap::new(),
                 bound_accel: 0,
                 retired_accels: Vec::new(), as_scratch_align,
                 textures: std::collections::HashMap::new(), bound_tex: 0,
                 bound_buffers: [0; BIND_SLOTS], bound_textures: [0; SLOTS as usize],
                 resources: std::collections::HashMap::new(),
                 debug_messenger, validation_on,
                 as_loader, ray_query: has_rq,
                 frame_open: false, frame_passes: 0, depth_valid: false, query_pool: vk::QueryPool::null(),
                 pass_us: Vec::new(), pending_passes: [0; 2],
                 out_format: 0, device_info: info, last_dispatch_us: 0, last_readback_us: 0,
                 depth_w: 0, depth_h: 0,
                 compose_layout, compose_pipeline, compose_debug_pipeline, compose_rp,
                 compose_fb: vk::Framebuffer::null(), compose_fb_view: 0, compose_fb_w: 0, compose_fb_h: 0,
                 cache, own };
        // binding 3 必须始终有效：Java 侧没有 depth 时用一个 1 个 float 的零缓冲代替。
        let (db, dm) = gpu.buffer(4, vk::BufferUsageFlags::STORAGE_BUFFER,
            vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT)?;
        {
            let ptr = gpu.device.map_memory(dm, 0, 4, vk::MemoryMapFlags::empty())
                .map_err(|e| format!("dummy depth map: {:?}", e))?;
            std::ptr::write_bytes(ptr as *mut u8, 0, 4);
            gpu.device.unmap_memory(dm);
        }
        gpu.dummy_depth = db;
        gpu.dummy_depth_mem = dm;
        gpu.ext_sampler = gpu.device.create_sampler(&vk::SamplerCreateInfo::default()
            .mag_filter(vk::Filter::NEAREST).min_filter(vk::Filter::NEAREST)
            .address_mode_u(vk::SamplerAddressMode::CLAMP_TO_EDGE)
            .address_mode_v(vk::SamplerAddressMode::CLAMP_TO_EDGE), None)
            .map_err(|e| format!("ext sampler {:?}", e))?;
        Ok(gpu)
    }

    unsafe fn new() -> Result<Gpu, String> {
        let entry = system_entry()?;
        // 外部设备模式：不建设备，直接用借用的 instance/device/queue。
        if let Some((ri, rp, rd, rq, rfam, rt_verified)) = EXTERNAL.lock().ok().and_then(|s| *s) {
            use ash::vk::Handle;
            let instance = ash::Instance::load(entry.static_fn(), vk::Instance::from_raw(ri));
            let device = ash::Device::load(instance.fp_v1_0(), vk::Device::from_raw(rd));
            let phys = vk::PhysicalDevice::from_raw(rp);
            let queue = vk::Queue::from_raw(rq);
            let props = instance.get_physical_device_properties(phys);
            let name = CStr::from_ptr(props.device_name.as_ptr()).to_string_lossy();
            let dev_type = match props.device_type {
                vk::PhysicalDeviceType::INTEGRATED_GPU => "integrated",
                vk::PhysicalDeviceType::DISCRETE_GPU => "discrete",
                vk::PhysicalDeviceType::VIRTUAL_GPU => "virtual",
                vk::PhysicalDeviceType::CPU => "cpu",
                _ => "other",
            };
            // 借用的设备不能假设它启用了光追：重新核对真实物理设备的扩展、特性，
            // 并要求 Java 侧确认 Renderpearl 的 enabledFeatures 确实包含全部光追能力。
            if !rt_verified {
                return Err("RT_CAPABILITY: 游戏侧未确认光追 FeatureSet 已启用".to_string());
            }
            let exts: Vec<String> = instance.enumerate_device_extension_properties(phys)
                .map(|v| v.iter().map(|e| CStr::from_ptr(e.extension_name.as_ptr())
                    .to_string_lossy().to_string()).collect()).unwrap_or_default();
            let mut missing: Vec<&str> = Vec::new();
            for need in ["VK_KHR_acceleration_structure", "VK_KHR_ray_query",
                         "VK_KHR_deferred_host_operations", "VK_KHR_buffer_device_address"] {
                if !exts.iter().any(|e| e == need) { missing.push(need); }
            }
            let mut q_bda = vk::PhysicalDeviceBufferDeviceAddressFeatures::default();
            let mut q_as = vk::PhysicalDeviceAccelerationStructureFeaturesKHR::default();
            let mut q_rq = vk::PhysicalDeviceRayQueryFeaturesKHR::default();
            let mut query = vk::PhysicalDeviceFeatures2::default()
                .push_next(&mut q_bda).push_next(&mut q_as).push_next(&mut q_rq);
            instance.get_physical_device_features2(phys, &mut query);
            let has_bda = q_bda.buffer_device_address == vk::TRUE;
            let has_as = q_as.acceleration_structure == vk::TRUE;
            let has_rq = q_rq.ray_query == vk::TRUE;
            if !missing.is_empty() || !has_bda || !has_as || !has_rq {
                return Err(format!(
                    "RT_CAPABILITY: 借用设备 {} 不满足硬件光追要求：缺少扩展 {:?}，bufferDeviceAddress={} accelerationStructure={} rayQuery={}",
                    name, missing, has_bda, has_as, has_rq));
            }
            let info = format!(
                "device={} vendor=0x{:04x} api={}.{}.{} type={} driver=0x{:08x} features=external,bda=1,as=1,rq=1,qfam={}",
                name, props.vendor_id,
                vk::api_version_major(props.api_version), vk::api_version_minor(props.api_version),
                vk::api_version_patch(props.api_version), dev_type, props.driver_version, rfam);
            log(&format!("device(外部借用): {} api={}.{}.{} qfam={} bda=1 as=1 rq=1",
                name,
                vk::api_version_major(props.api_version), vk::api_version_minor(props.api_version),
                vk::api_version_patch(props.api_version), rfam));
            return Self::assemble(entry, instance, device, phys, queue, rfam, info, has_as, has_rq,
                None, false, false);
        }
        let app = vk::ApplicationInfo::default()
            .application_name(CStr::from_bytes_with_nul(b"actrt\0").unwrap())
            .api_version(vk::make_api_version(0, 1, 1, 0));
        // 开发期校验层：设置 ACTRT_VALIDATION=1 时启用，消息由 validationLog() 取回
        let env_want = std::env::var("ACTRT_VALIDATION").map(|v| v == "1").unwrap_or(false);
        VALIDATION_ENV_SEEN.store(env_want, std::sync::atomic::Ordering::Relaxed);
        let want_validation = env_want
            || VALIDATION_FLAG.load(std::sync::atomic::Ordering::Relaxed);
        let available_layers = entry.enumerate_instance_layer_properties().unwrap_or_default();
        let has_validation = available_layers.iter().any(|l| {
            CStr::from_ptr(l.layer_name.as_ptr()).to_string_lossy() == "VK_LAYER_KHRONOS_validation"
        });
        if let Ok(slot) = ICD_JSON.lock() {
            if let Some(p) = slot.as_ref() {
                std::env::set_var("VK_ICD_FILENAMES", p);
            }
        }
        let mut inst_layers: Vec<*const std::os::raw::c_char> = Vec::new();
        let mut inst_exts2: Vec<*const std::os::raw::c_char> = Vec::new();
        VALIDATION_LAYER_FOUND.store(has_validation, std::sync::atomic::Ordering::Relaxed);
        let validation_on = want_validation && has_validation;
        if validation_on {
            inst_layers.push(b"VK_LAYER_KHRONOS_validation\0".as_ptr() as *const _);
            inst_exts2.push(ash::ext::debug_utils::NAME.as_ptr());
        }
        let mut ici = vk::InstanceCreateInfo::default().application_info(&app);
        if validation_on {
            ici = ici.enabled_layer_names(&inst_layers).enabled_extension_names(&inst_exts2);
        }
        let instance = entry.create_instance(&ici, None)
            .map_err(|e| format!("instance: {:?}", e))?;
        let debug_messenger = if validation_on {
            let du = ash::ext::debug_utils::Instance::new(&entry, &instance);
            du.create_debug_utils_messenger(&vk::DebugUtilsMessengerCreateInfoEXT::default()
                .message_severity(vk::DebugUtilsMessageSeverityFlagsEXT::ERROR
                    | vk::DebugUtilsMessageSeverityFlagsEXT::WARNING)
                .message_type(vk::DebugUtilsMessageTypeFlagsEXT::GENERAL
                    | vk::DebugUtilsMessageTypeFlagsEXT::VALIDATION
                    | vk::DebugUtilsMessageTypeFlagsEXT::PERFORMANCE)
                .pfn_user_callback(Some(debug_callback_fn)), None).ok()
        } else { None };
        let physs = instance.enumerate_physical_devices().map_err(|e| format!("phys: {:?}", e))?;
        let phys = *physs.first().ok_or("no vulkan device")?;
        let props = instance.get_physical_device_properties(phys);
        let name = CStr::from_ptr(props.device_name.as_ptr()).to_string_lossy();
        log(&format!("device: {} api={}.{}.{}", name,
            vk::api_version_major(props.api_version), vk::api_version_minor(props.api_version), vk::api_version_patch(props.api_version)));
        let exts: Vec<String> = instance.enumerate_device_extension_properties(phys)
            .map(|v| v.iter().map(|e| CStr::from_ptr(e.extension_name.as_ptr())
                .to_string_lossy().to_string()).collect()).unwrap_or_default();
        let dev_type = match props.device_type {
            vk::PhysicalDeviceType::INTEGRATED_GPU => "integrated",
            vk::PhysicalDeviceType::DISCRETE_GPU => "discrete",
            vk::PhysicalDeviceType::VIRTUAL_GPU => "virtual",
            vk::PhysicalDeviceType::CPU => "cpu",
            _ => "other",
        };
        let mut info = format!("device={} vendor=0x{:04x} api={}.{}.{} type={} driver=0x{:08x}",
            name, props.vendor_id,
            vk::api_version_major(props.api_version), vk::api_version_minor(props.api_version),
            vk::api_version_patch(props.api_version), dev_type, props.driver_version);
        {
            let mut f2 = vk::PhysicalDeviceFeatures2::default();
            let mut flags: Vec<&str> = Vec::new();
            if exts.iter().any(|e| e == "VK_KHR_ray_query") { flags.push("ext.rayQuery"); }
            if exts.iter().any(|e| e == "VK_KHR_acceleration_structure") { flags.push("ext.accelStructure"); }
            if exts.iter().any(|e| e == "VK_KHR_buffer_device_address") { flags.push("ext.deviceAddress"); }
            instance.get_physical_device_features2(phys, &mut f2);
            if f2.features.shader_storage_buffer_array_dynamic_indexing == vk::TRUE { flags.push("ssboArrays"); }
            if f2.features.shader_float64 == vk::TRUE { flags.push("f64"); }
            if exts.iter().any(|e| e == "VK_KHR_ray_query") { flags.push("rayQueryUsable"); }
            info.push_str(" features="); info.push_str(&flags.join(","));
        }
        info.push_str(&format!(" valEnv={} valLayer={} valFlag={}",
            VALIDATION_ENV_SEEN.load(std::sync::atomic::Ordering::Relaxed) as u8,
            VALIDATION_LAYER_FOUND.load(std::sync::atomic::Ordering::Relaxed) as u8,
            VALIDATION_FLAG.load(std::sync::atomic::Ordering::Relaxed) as u8));
        info.push_str(&format!(" exts={} tsPeriod={} tsCompute={}", exts.len(),
            props.limits.timestamp_period,
            props.limits.timestamp_compute_and_graphics == vk::TRUE));

        let qprops = instance.get_physical_device_queue_family_properties(phys);
        let qfam = qprops.iter().position(|q| q.queue_flags.contains(vk::QueueFlags::COMPUTE)).unwrap_or(0) as u32;
        let prio = [1.0f32];
        let qci = [vk::DeviceQueueCreateInfo::default().queue_family_index(qfam).queue_priorities(&prio)];
        // 加速结构是可选的：能力齐全才启用，缺任何一项都退回纯 compute。
        let want_as = exts.iter().any(|e| e == "VK_KHR_acceleration_structure")
            && exts.iter().any(|e| e == "VK_KHR_buffer_device_address")
            && exts.iter().any(|e| e == "VK_KHR_deferred_host_operations");
        let want_rq = exts.iter().any(|e| e == "VK_KHR_ray_query");
        let mut has_as = false;
        let mut has_rq = false;
        let mut dev_exts: Vec<*const std::os::raw::c_char> = Vec::new();
        if want_as {
            let mut q_bda = vk::PhysicalDeviceBufferDeviceAddressFeatures::default();
            let mut q_as = vk::PhysicalDeviceAccelerationStructureFeaturesKHR::default();
            let mut q_rq = vk::PhysicalDeviceRayQueryFeaturesKHR::default();
            let mut query = vk::PhysicalDeviceFeatures2::default()
                .push_next(&mut q_bda).push_next(&mut q_as).push_next(&mut q_rq);
            instance.get_physical_device_features2(phys, &mut query);
            has_as = q_bda.buffer_device_address == vk::TRUE && q_as.acceleration_structure == vk::TRUE;
            has_rq = has_as && want_rq && q_rq.ray_query == vk::TRUE;
            if has_as {
                dev_exts.push(ash::khr::acceleration_structure::NAME.as_ptr());
                dev_exts.push(ash::khr::buffer_device_address::NAME.as_ptr());
                dev_exts.push(ash::khr::deferred_host_operations::NAME.as_ptr());
                if has_rq { dev_exts.push(ash::khr::ray_query::NAME.as_ptr()); }
            }
        }
        if !has_as || !has_rq {
            return Err(format!("RT_CAPABILITY: 自建设备不支持硬件光追（accelStructure={} rayQuery={}）；本模组只允许硬件光追路径",
                has_as, has_rq));
        }
        let mut bda = vk::PhysicalDeviceBufferDeviceAddressFeatures::default().buffer_device_address(has_as);
        let mut asf = vk::PhysicalDeviceAccelerationStructureFeaturesKHR::default().acceleration_structure(has_as);
        let mut rqf = vk::PhysicalDeviceRayQueryFeaturesKHR::default().ray_query(has_rq);
        let mut f2 = vk::PhysicalDeviceFeatures2::default()
            .push_next(&mut bda).push_next(&mut asf).push_next(&mut rqf);
        let mut dci = vk::DeviceCreateInfo::default().queue_create_infos(&qci);
        if has_as { dci = dci.enabled_extension_names(&dev_exts).push_next(&mut f2); }
        let device = instance.create_device(phys, &dci, None)
            .map_err(|e| format!("device: {:?}", e))?;
        let queue = device.get_device_queue(qfam, 0);
        return Self::assemble(entry, instance, device, phys, queue, qfam, info, has_as, has_rq,
            debug_messenger, validation_on, true);
    }

    const CACHE_PATH: &'static str = "config/actrt/pipeline_cache.bin";

    unsafe fn load_cache(device: &ash::Device) -> vk::PipelineCache {
        if let Ok(data) = std::fs::read(Self::CACHE_PATH) {
            if data.len() >= 4 && data.len() % 4 == 0 {
                if let Ok(cache) = device.create_pipeline_cache(
                    &vk::PipelineCacheCreateInfo::default().initial_data(&data), None) {
                    eprintln!("[actrt] pipeline cache loaded ({} bytes)", data.len());
                    return cache;
                }
            }
        }
        device.create_pipeline_cache(&vk::PipelineCacheCreateInfo::default(), None)
            .unwrap_or(vk::PipelineCache::null())
    }

    unsafe fn save_cache(&self) {
        if self.cache == vk::PipelineCache::null() { return; }
        if let Ok(data) = self.device.get_pipeline_cache_data(self.cache) {
            if let Some(parent) = std::path::Path::new(Self::CACHE_PATH).parent() {
                let _ = std::fs::create_dir_all(parent);
            }
            let bytes: Vec<u8> = data.iter().flat_map(|w| w.to_le_bytes()).collect();
            if std::fs::write(Self::CACHE_PATH, bytes).is_ok() {
                eprintln!("[actrt] pipeline cache saved");
            }
        }
    }

    /// 帧首：把上一帧的 fence 收掉，并把其结果转成可读的字节。
    /// 返回 false 表示这一帧没有已完成的结果（首帧或仍在使用中）。
    /// 非阻塞读取指定槽位的结果；fence 未就绪时返回 false。
    unsafe fn try_collect(&mut self, slot: usize, out: &mut [u8], n: usize) -> bool {
        if !self.pending[slot] || self.last_n != n { return false; }
        if self.fence[slot] == vk::Fence::null() { return false; }
        match self.device.get_fence_status(self.fence[slot]) {
            Ok(true) => {}
            _ => return false,
        }
        self.device.reset_fences(&[self.fence[slot]]).ok();
        self.read_slot(slot, out, n);
        self.pending[slot] = false;
        true
    }

    /// 直接读取指定槽位的结果。
    unsafe fn read_slot(&mut self, slot: usize, out: &mut [u8], n: usize) {
        let (src_mem, base) = if slot == 0 {
            (self.read_mem, 0u32)
        } else {
            (self.read_mem_b, 32u32)
        };
        let bytes = (n * 16) as u64;
        if src_mem == vk::DeviceMemory::null() { return; }
        if let Ok(ptr) = self.device.map_memory(src_mem, 0, bytes, vk::MemoryMapFlags::empty()) {
            let floats = std::slice::from_raw_parts(ptr as *const f32, n * 4);
            for i in 0..n {
                if self.out_format == 1 {
                    break;
                }
                out[i * 4] = (floats[i * 4].clamp(0.0, 1.0) * 255.0) as u8;
                out[i * 4 + 1] = (floats[i * 4 + 1].clamp(0.0, 1.0) * 255.0) as u8;
                out[i * 4 + 2] = (floats[i * 4 + 2].clamp(0.0, 1.0) * 255.0) as u8;
                out[i * 4 + 3] = (floats[i * 4 + 3].clamp(0.0, 1.0) * 255.0) as u8;
            }
            if self.out_format == 1 {
                std::ptr::copy_nonoverlapping(ptr as *const u8, out.as_mut_ptr(), (n * 16) as usize);
            }
            self.device.unmap_memory(src_mem);
        }
        let passes = self.pending_passes[slot] as usize;
        if passes == 0 { return; }   // 这一帧没记录任何通道：查询从未写入，不能带 WAIT 去读
        let count = passes * 2;
        let mut buf = vec![0u64; count];
        if self.query_pool != vk::QueryPool::null()
            && self.device.get_query_pool_results(self.query_pool, base, &mut buf,
                vk::QueryResultFlags::TYPE_64 | vk::QueryResultFlags::WAIT).is_ok() {
            let period = self.instance.get_physical_device_properties(self.phys)
                .limits.timestamp_period.max(1.0);
            let mut us = Vec::with_capacity(passes);
            let mut i = 0;
            while i + 1 < count {
                let d = buf[i + 1].saturating_sub(buf[i]) as f64 * period as f64 / 1000.0;
                us.push(d as u32);
                i += 2;
            }
            self.pass_us = us;
        }
    }


    /// 确保输出与读回缓冲能容纳 n 个像素（双套读回）。
    unsafe fn ensure_out(&mut self, n: usize) -> Result<(), String> {
        if self.cap >= n && self.out_buf != vk::Buffer::null() { return Ok(()); }
        for (b, m) in [(self.out_buf, self.out_mem), (self.read_buf, self.read_mem),
                       (self.read_buf_b, self.read_mem_b)] {
            if b != vk::Buffer::null() { self.device.destroy_buffer(b, None); self.destroyed += 1; }
            if m != vk::DeviceMemory::null() { self.device.free_memory(m, None); self.destroyed += 1; }
        }
        let (ob, om) = self.buffer((n * 16) as u64,
            vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::TRANSFER_SRC,
            vk::MemoryPropertyFlags::DEVICE_LOCAL)?;
        let (rb, rm) = self.buffer((n * 16) as u64, vk::BufferUsageFlags::TRANSFER_DST,
            vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT)?;
        let (rb2, rm2) = self.buffer((n * 16) as u64, vk::BufferUsageFlags::TRANSFER_DST,
            vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT)?;
        self.out_buf = ob; self.out_mem = om;
        self.read_buf = rb; self.read_mem = rm;
        self.read_buf_b = rb2; self.read_mem_b = rm2;
        self.cap = n;
        self.pending = [false; 2];
        // 重建描述符：binding 0 指向新的输出缓冲
        self.rewrite_all_slots(n)?;
        Ok(())
    }

    /// 按当前绑定把 4 个缓冲槽与 4 个纹理槽全部重写一遍。
    /// 未绑定的槽回落到输出缓冲与场景图，这样着色器里任何槽位都有合法对象。
    unsafe fn rewrite_all_slots(&mut self, n: usize) -> Result<(), String> {
        let out_range = (n * 16) as u64;
        let mut bufs: Vec<vk::DescriptorBufferInfo> = Vec::with_capacity(SLOTS as usize);
        for slot in 0..SLOTS {
            let id = self.bound_buffers[slot as usize];
            let (b, range) = match self.resources.get(&id) {
                Some((buf, _, size)) if id != 0 => (*buf, *size),
                _ => (self.out_buf, out_range),
            };
            bufs.push(vk::DescriptorBufferInfo::default().buffer(b).range(range));
        }
        let mut writes = vec![vk::WriteDescriptorSet::default()
            .dst_set(self.desc_set).dst_binding(0)
            .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
            .buffer_info(&bufs)];
        let mut imgs: Vec<vk::DescriptorImageInfo> = Vec::with_capacity(SLOTS as usize);
        let ext_views = EXTERNAL_VIEWS.lock().map(|v| *v).unwrap_or([0; 4]);
        for slot in 0..SLOTS {
            let id = self.bound_textures[slot as usize];
            let (view, samp) = if ext_views[slot as usize] != 0 {
                // 借用外部图像视图（例如游戏自己的深度纹理）：采样器用框架自己的
                use ash::vk::Handle;
                (vk::ImageView::from_raw(ext_views[slot as usize]), self.ext_sampler)
            } else {
                match self.textures.get(&id) {
                    Some(t) if id != 0 => (t.1, t.5),
                    _ => (self.scene_view, self.scene_sampler),
                }
            };
            // 游戏引擎（renderpearl）把所有纹理统一留在 GENERAL 布局：
            // RenderPassCache 的附件 finalLayout = GENERAL，采样描述符的 imageLayout 也是 GENERAL。
            // 外部图像必须按 GENERAL 声明，不能自行改成 SHADER_READ_ONLY / DEPTH_STENCIL_READ_ONLY。
            let layout = if ext_views[slot as usize] != 0 {
                vk::ImageLayout::GENERAL
            } else { vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL };
            imgs.push(vk::DescriptorImageInfo::default()
                .image_layout(layout)
                .image_view(view).sampler(samp));
        }
        writes.push(vk::WriteDescriptorSet::default()
            .dst_set(self.desc_set).dst_binding(1)
            .descriptor_type(vk::DescriptorType::COMBINED_IMAGE_SAMPLER)
            .image_info(&imgs));

        // binding 3：通用存储缓冲（探针的相机/深度等）。优先用 bindBuffer 槽位 1 指定的资源；
        // 否则用 beginFrame 上传的深度；都没有时用 1 个 float 的零缓冲。
        let (b3, range3) = match self.bound_buffers[1] {
            id if id != 0 => match self.resources.get(&id) {
                Some((b, _, size)) => (*b, *size),
                None => (self.dummy_depth, 4),
            },
            _ => {
                if self.depth_buf != vk::Buffer::null() && self.depth_cap > 0 {
                    (self.depth_buf, (self.depth_cap * 4) as u64)
                } else {
                    (self.dummy_depth, 4)
                }
            }
        };
        let b3_info = [vk::DescriptorBufferInfo::default().buffer(b3).range(range3)];
        writes.push(vk::WriteDescriptorSet::default()
            .dst_set(self.desc_set).dst_binding(3)
            .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
            .buffer_info(&b3_info));

        // binding 5/6：光追辅助表头与辅助顶点（bindBuffer 槽位 4/5）。
        let (b5, range5) = match self.bound_buffers[4] {
            id if id != 0 => match self.resources.get(&id) {
                Some((b, _, size)) => (*b, *size),
                None => (self.dummy_depth, 4),
            },
            _ => (self.dummy_depth, 4),
        };
        let b5_info = [vk::DescriptorBufferInfo::default().buffer(b5).range(range5)];
        writes.push(vk::WriteDescriptorSet::default()
            .dst_set(self.desc_set).dst_binding(5)
            .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
            .buffer_info(&b5_info));
        let (b6, range6) = match self.bound_buffers[5] {
            id if id != 0 => match self.resources.get(&id) {
                Some((b, _, size)) => (*b, *size),
                None => (self.dummy_depth, 4),
            },
            _ => (self.dummy_depth, 4),
        };
        let b6_info = [vk::DescriptorBufferInfo::default().buffer(b6).range(range6)];
        writes.push(vk::WriteDescriptorSet::default()
            .dst_set(self.desc_set).dst_binding(6)
            .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
            .buffer_info(&b6_info));

        // binding 2：加速结构。之前这里漏写了——描述符未写入时着色器拿到的是空结构，
        // ray_query 因此永远不命中，且不会报错。
        let mut as_info = vk::WriteDescriptorSetAccelerationStructureKHR::default();
        if self.bound_accel != 0 {
            if let Some((accel, _, _, _)) = self.accels.get(&self.bound_accel) {
                as_info = as_info.acceleration_structures(std::slice::from_ref(accel));
                writes.push(vk::WriteDescriptorSet::default()
                    .dst_set(self.desc_set).dst_binding(2)
                    .descriptor_type(vk::DescriptorType::ACCELERATION_STRUCTURE_KHR)
                    // 必须显式设为 1：ash 只会对 buffer_info/image_info 自动设
                    // descriptor_count，push_next 不会。缺了它写入是空操作，
                    // 加速结构描述符始终为空，ray_query 永远不命中。
                    .descriptor_count(1)
                    .push_next(&mut as_info));
            }
        }
        self.device.update_descriptor_sets(&writes, &[]);
        Ok(())
    }

    /// 确保查询池存在：每个通道两个查询点，最多 32 个通道。
    unsafe fn ensure_queries(&mut self) -> Result<(), String> {
        if self.query_pool == vk::QueryPool::null() {
            self.query_pool = self.device.create_query_pool(&vk::QueryPoolCreateInfo::default()
                .query_type(vk::QueryType::TIMESTAMP).query_count(64), None)
                .map_err(|e| format!("query pool {:?}", e))?;
            self.created += 1;
            self.pass_us = vec![0; 64];
        }
        Ok(())
    }

    /// 开始一帧：上传场景与深度，打开命令缓冲并记录上传与屏障。
    unsafe fn frame_begin(&mut self, sw: u32, sh: u32, scene: &[u8],
                          depth: Option<&[f32]>, dw: u32, dh: u32) -> Result<(), String> {
        if self.frame_open {
            note_check("frame_begin: 上一帧尚未 endFrame");
            return Err("frame already open".into());
        }
        self.ensure_scene(sw, sh)?;
        self.ensure_queries()?;
        let depth_len = depth.map(|d| d.len()).unwrap_or(0);
        let depth_valid = depth_len > 0 && dw > 0 && dh > 0;
        if depth_valid { self.ensure_depth(depth_len)?; }
        let sptr = self.device.map_memory(self.scene_staging_mem, 0, (sw as u64) * (sh as u64) * 4,
            vk::MemoryMapFlags::empty()).map_err(|e| format!("map scene {:?}", e))?;
        std::ptr::copy_nonoverlapping(scene.as_ptr(), sptr as *mut u8, (sw as u64 * sh as u64 * 4) as usize);
        self.device.unmap_memory(self.scene_staging_mem);
        if depth_valid {
            let d = depth.unwrap();
            let dptr = self.device.map_memory(self.depth_staging_mem, 0, (depth_len * 4) as u64,
                vk::MemoryMapFlags::empty()).map_err(|e| format!("map depth {:?}", e))?;
            std::ptr::copy_nonoverlapping(d.as_ptr() as *const u8, dptr as *mut u8, depth_len * 4);
            self.device.unmap_memory(self.depth_staging_mem);
        }
        let slot = self.flip;
        self.begin_frame_cb(slot)?;
        // 查询池必须在使用前重置，否则时间戳写入无效、读回永远是 0。
        // 只重置本槽区间：另一槽的结果还要在本帧末尾读取，整池重置会把它抹掉。
        let cb = self.cb_active;
        let base = (slot as u32) * 32;
        self.device.cmd_reset_query_pool(cb, self.query_pool, base, 32);

        self.record_uploads(sw, sh, depth_valid);
        self.frame_open = true;
        self.frame_passes = 0;
        self.depth_valid = depth_valid;
        self.depth_w = dw;
        self.depth_h = dh;
        Ok(())
    }

    /// 记录上传与图像布局转换到当前命令缓冲。
    unsafe fn record_uploads(&mut self, sw: u32, sh: u32, depth_valid: bool) {
        let cb = self.cb_active;
        let img = self.scene_img;
        let rng = vk::ImageSubresourceRange { aspect_mask: vk::ImageAspectFlags::COLOR,
            base_mip_level: 0, level_count: 1, base_array_layer: 0, layer_count: 1 };
        let to_dst = vk::ImageMemoryBarrier::default()
            .old_layout(vk::ImageLayout::UNDEFINED).new_layout(vk::ImageLayout::TRANSFER_DST_OPTIMAL)
            .image(img).subresource_range(rng)
            .src_access_mask(vk::AccessFlags::empty()).dst_access_mask(vk::AccessFlags::TRANSFER_WRITE);
        self.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::TOP_OF_PIPE,
            vk::PipelineStageFlags::TRANSFER, vk::DependencyFlags::empty(), &[], &[], &[to_dst]);
        let region = vk::BufferImageCopy::default()
            .image_subresource(vk::ImageSubresourceLayers { aspect_mask: vk::ImageAspectFlags::COLOR,
                mip_level: 0, base_array_layer: 0, layer_count: 1 })
            .image_extent(vk::Extent3D { width: sw, height: sh, depth: 1 });
        self.device.cmd_copy_buffer_to_image(cb, self.scene_staging, img,
            vk::ImageLayout::TRANSFER_DST_OPTIMAL, &[region]);
        let to_read = vk::ImageMemoryBarrier::default()
            .old_layout(vk::ImageLayout::TRANSFER_DST_OPTIMAL)
            .new_layout(vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL)
            .image(img).subresource_range(rng)
            .src_access_mask(vk::AccessFlags::TRANSFER_WRITE).dst_access_mask(vk::AccessFlags::SHADER_READ);
        self.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::TRANSFER,
            vk::PipelineStageFlags::COMPUTE_SHADER, vk::DependencyFlags::empty(), &[], &[], &[to_read]);
        if depth_valid {
            let n = self.depth_cap as u64;
            self.device.cmd_copy_buffer(cb, self.depth_staging, self.depth_buf,
                &[vk::BufferCopy::default().size(n)]);
            let db = vk::BufferMemoryBarrier::default()
                .src_access_mask(vk::AccessFlags::TRANSFER_WRITE).dst_access_mask(vk::AccessFlags::SHADER_READ)
                .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED).dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .buffer(self.depth_buf).size(n);
            self.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::TRANSFER,
                vk::PipelineStageFlags::COMPUTE_SHADER, vk::DependencyFlags::empty(), &[], &[db], &[]);
        }
    }

    /// 在已开始的帧里记录一个通道，并在前后各打一个时间戳。
    unsafe fn frame_pass(&mut self, pass: u32, w: usize, h: usize, time: f32) -> Result<(), String> {
        if !self.frame_open { return Err("frame not open".into()); }
        if pass as usize >= self.pipelines.len() {
            return Err(format!("pass {} out of range ({})", pass, self.pipelines.len()));
        }
        let q = (self.flip as u32) * 32 + self.frame_passes * 2;
        // 上限查查询池容量（64 个查询，每帧每槽 16 个通道×2 点），
        // 不能查 pass_us.len()：它读回后会被替换成上帧的通道数。
        const QUERY_POOL_COUNT: u32 = 64;
        if q + 1 >= QUERY_POOL_COUNT { return Err("too many passes in one frame".into()); }
        let cb = self.cb_active;
        // 外部图像（游戏主渲染目标的颜色/深度）在引擎里始终是 GENERAL 布局。
        // 不再做布局转换，只加一个内存可见性屏障：上一阶段/上一帧写过的附件，对本次计算采样可见。
        // 之前的做法按 ATTACHMENT/READ_ONLY 假设转换布局，与引擎实际布局不符（实测深度恒 0）。
        let ext_images = EXTERNAL_IMAGES.lock().map(|v| *v).unwrap_or([0; 4]);
        if ext_images.iter().any(|&i| i != 0) {
            let mem_bar = vk::MemoryBarrier::default()
                .src_access_mask(vk::AccessFlags::MEMORY_WRITE)
                .dst_access_mask(vk::AccessFlags::SHADER_READ);
            self.device.cmd_pipeline_barrier(cb,
                vk::PipelineStageFlags::ALL_COMMANDS,
                vk::PipelineStageFlags::COMPUTE_SHADER,
                vk::DependencyFlags::empty(), &[mem_bar], &[], &[]);
        }
        self.device.cmd_write_timestamp(cb, vk::PipelineStageFlags::TOP_OF_PIPE, self.query_pool, q);
        if let Err(e) = self.record_dispatch(pass, w, h, time) {
            note_check(&format!("frame_pass({}) 失败: {}", pass, e));
            return Err(e);
        }
        self.device.cmd_write_timestamp(cb, vk::PipelineStageFlags::BOTTOM_OF_PIPE, self.query_pool, q + 1);
        self.frame_passes += 1;
        Ok(())
    }

    /// 绑定管线、描述符与推送常量并分发。
    unsafe fn record_dispatch(&mut self, pass: u32, w: usize, h: usize, time: f32) -> Result<(), String> {
        let pipeline = match self.pipelines.get(pass as usize) {
            Some(p) if *p != vk::Pipeline::null() => *p,
            _ => return Err(format!("通道 {} 不存在（已注册 {} 个）", pass, self.pipelines.len())),
        };
        // 128 字节推送常量（std430 布局，与 world_effect.comp 的 PC 一致）：
        //   0..16 size.xy=输出分辨率, size.zw=主目标分辨率
        //   16 time, 20 depthValid, 24 depthW, 28 depthH
        //   32..48 sunDir(vec4)  48..112 invViewProj(mat4)  112..128 camPos(vec4)
        let cam = FRAME_CAMERA.lock().map(|c| *c).unwrap_or(CAMERA_IDENTITY);
        let mut pc = [0u32; 32];
        pc[0] = w as u32; pc[1] = h as u32;
        pc[2] = cam.main_w; pc[3] = cam.main_h;
        pc[4] = time.to_bits();
        pc[5] = if self.depth_valid { 1 } else { 0 };
        pc[6] = self.depth_w; pc[7] = self.depth_h;
        for i in 0..3 { pc[8 + i] = cam.sun_dir[i].to_bits(); }
        pc[11] = 0.0f32.to_bits();
        for i in 0..16 { pc[12 + i] = cam.inv_view_proj[i].to_bits(); }
        for i in 0..3 { pc[28 + i] = cam.cam_pos[i].to_bits(); }
        let pcbytes: &[u8] = std::slice::from_raw_parts(pc.as_ptr() as *const u8, 128);
        let gx = (w as u32 + 7) / 8;
        let gy = (h as u32 + 7) / 8;
        if gx == 0 || gy == 0 { note_check("dispatch: 工作组为 0"); }
        let sets = [self.desc_set];
        let cb = self.cb_active;
        self.device.cmd_bind_pipeline(cb, vk::PipelineBindPoint::COMPUTE, pipeline);
        self.device.cmd_bind_descriptor_sets(cb, vk::PipelineBindPoint::COMPUTE, self.pipe_layout, 0, &sets, &[]);
        self.device.cmd_push_constants(cb, self.pipe_layout, vk::ShaderStageFlags::COMPUTE, 0, pcbytes);
        self.device.cmd_dispatch(cb, gx, gy, 1);
        Ok(())
    }

    /// 结束一帧：拷贝输出到读回缓冲，提交一次，并把上一帧的计时读出来。
    unsafe fn frame_end(&mut self, w: usize, h: usize, out: &mut [u8]) -> Result<(), String> {
        if !self.frame_open { return Err("frame not open".into()); }
        let n = w * h;
        self.ensure_out(n)?;
        let cb = self.cb_active;
        let b = vk::BufferMemoryBarrier::default()
            .src_access_mask(vk::AccessFlags::SHADER_WRITE).dst_access_mask(vk::AccessFlags::TRANSFER_READ)
            .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED).dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
            .buffer(self.out_buf).size((n * 16) as u64);
        self.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::COMPUTE_SHADER,
            vk::PipelineStageFlags::TRANSFER, vk::DependencyFlags::empty(), &[], &[b], &[]);
        let dst = if self.flip == 0 { self.read_buf } else { self.read_buf_b };
        self.device.cmd_copy_buffer(cb, self.out_buf, dst,
            &[vk::BufferCopy::default().size((n * 16) as u64)]);
        let slot = self.frame_slot;
        self.end_frame_cb(cb, slot)?;
        self.flip = 1 - self.flip;
        self.pending[slot] = true;
        self.pending_passes[slot] = self.frame_passes;
        self.last_n = n;
        self.frame_open = false;
        self.last_dispatch_us = 0;
        self.last_readback_us = 0;
        // 延迟读回：翻转后的 flip 指向上一次提交的槽位，消费它
        let prev = self.flip;
        if !self.try_collect(prev, out, n) {
            // 上一帧尚未完成：本次不覆盖调用方缓冲，保留其已有内容
        }
        Ok(())
    }


    /// 结束一帧：把 out_buf 里的效果结果用 graphics pass 覆盖到游戏主颜色，提交并等待完成。
    /// 调用前主颜色/深度已由 Java 侧（引擎 submit）提交到 GPU，且本命令缓冲在其后执行。
    unsafe fn frame_end_compose(&mut self, main_view: u64, main_w: u32, main_h: u32,
                                w: usize, h: usize, overwrite: bool) -> Result<(), String> {
        if !self.frame_open { return Err("frame not open".into()); }
        if main_view == 0 || main_w == 0 || main_h == 0 || w == 0 || h == 0 { return Err("bad compose args".into()); }
        let n = w * h;
        self.ensure_out(n)?;
        let cb = self.cb_active;
        use ash::vk::Handle;
        // compute 写 out_buf + 之前引擎写主颜色 → fragment 读 out_buf / LOAD 主颜色
        let bar = vk::MemoryBarrier::default()
            .src_access_mask(vk::AccessFlags::SHADER_WRITE | vk::AccessFlags::MEMORY_WRITE)
            .dst_access_mask(vk::AccessFlags::SHADER_READ | vk::AccessFlags::COLOR_ATTACHMENT_READ
                | vk::AccessFlags::COLOR_ATTACHMENT_WRITE);
        self.device.cmd_pipeline_barrier(cb,
            vk::PipelineStageFlags::ALL_COMMANDS,
            vk::PipelineStageFlags::FRAGMENT_SHADER | vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT,
            vk::DependencyFlags::empty(), &[bar], &[], &[]);

        let mut fb = self.compose_fb;
        if fb == vk::Framebuffer::null() || self.compose_fb_view != main_view
            || self.compose_fb_w != main_w || self.compose_fb_h != main_h {
            if fb != vk::Framebuffer::null() { self.device.destroy_framebuffer(fb, None); self.destroyed += 1; }
            let view = vk::ImageView::from_raw(main_view);
            fb = self.device.create_framebuffer(&vk::FramebufferCreateInfo::default()
                .render_pass(self.compose_rp).attachments(&[view])
                .width(main_w).height(main_h).layers(1), None)
                .map_err(|e| format!("compose fb: {:?}", e))?;
            self.compose_fb = fb; self.compose_fb_view = main_view;
            self.compose_fb_w = main_w; self.compose_fb_h = main_h;
            self.created += 1;
        }

        let rp_begin = vk::RenderPassBeginInfo::default()
            .render_pass(self.compose_rp).framebuffer(fb)
            .render_area(vk::Rect2D { offset: vk::Offset2D { x: 0, y: 0 },
                extent: vk::Extent2D { width: main_w, height: main_h } });
        self.device.cmd_begin_render_pass(cb, &rp_begin, vk::SubpassContents::INLINE);
        let viewport = [vk::Viewport { x: 0.0, y: 0.0, width: main_w as f32, height: main_h as f32,
            min_depth: 0.0, max_depth: 1.0 }];
        let scissor = [vk::Rect2D { offset: vk::Offset2D { x: 0, y: 0 },
            extent: vk::Extent2D { width: main_w, height: main_h } }];
        self.device.cmd_set_viewport(cb, 0, &viewport);
        self.device.cmd_set_scissor(cb, 0, &scissor);
        let compose = if overwrite { self.compose_debug_pipeline } else { self.compose_pipeline };
        self.device.cmd_bind_pipeline(cb, vk::PipelineBindPoint::GRAPHICS, compose);
        self.device.cmd_bind_descriptor_sets(cb, vk::PipelineBindPoint::GRAPHICS,
            self.compose_layout, 0, &[self.desc_set], &[]);
        let pc: [u32; 4] = [w as u32, h as u32, main_w, main_h];
        let pcbytes: &[u8] = std::slice::from_raw_parts(pc.as_ptr() as *const u8, 16);
        self.device.cmd_push_constants(cb, self.compose_layout, vk::ShaderStageFlags::FRAGMENT, 0, pcbytes);
        self.device.cmd_draw(cb, 3, 1, 0, 0);
        self.device.cmd_end_render_pass(cb);
        // 让合成后的主颜色对后续（引擎后面的 HUD/GUI/交换链拷贝）命令可见
        let after = vk::MemoryBarrier::default()
            .src_access_mask(vk::AccessFlags::COLOR_ATTACHMENT_WRITE)
            .dst_access_mask(vk::AccessFlags::MEMORY_READ | vk::AccessFlags::MEMORY_WRITE);
        self.device.cmd_pipeline_barrier(cb,
            vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT,
            vk::PipelineStageFlags::ALL_COMMANDS,
            vk::DependencyFlags::empty(), &[after], &[], &[]);

        let slot = self.frame_slot;
        self.end_frame_cb(cb, slot)?;
        self.frame_open = false;
        self.frame_passes = 0;
        self.flip = 1 - self.flip;
        // 最小可用实现：同步等待本帧效果完成（之后可改成延迟一帧/异步）。
        self.device.wait_for_fences(&[self.fence[slot]], true, 5_000_000_000)
            .map_err(|e| format!("compose wait: {:?}", e))?;
        self.device.reset_fences(&[self.fence[slot]]).ok();
        Ok(())
    }

    /// 放弃一个已 beginFrame 但尚未 end 的帧（出错兜底；不提交）。
    unsafe fn abort_frame(&mut self) {
        if !self.frame_open { return; }
        self.frame_open = false;
        self.frame_passes = 0;
        if self.cb_active != vk::CommandBuffer::null() {
            let _ = self.device.end_command_buffer(self.cb_active);
        }
    }

    /// 销毁已经被新 TLAS 取代的旧 BLAS。调用时机必须是“新 TLAS 构建成功之后”；
    /// 这里再等待一次 GPU 空闲，确保没有在途命令仍引用旧资源后才释放。
    unsafe fn flush_retired(&mut self) {
        if self.retired_accels.is_empty() { return; }
        let _ = self.device.device_wait_idle();
        if let Some(loader) = self.as_loader.clone() {
            for (a, b, m) in self.retired_accels.drain(..) {
                if a != vk::AccelerationStructureKHR::null() {
                    loader.destroy_acceleration_structure(a, None);
                    self.destroyed += 1;
                }
                if b != vk::Buffer::null() { self.device.destroy_buffer(b, None); self.destroyed += 1; }
                if m != vk::DeviceMemory::null() { self.device.free_memory(m, None); self.destroyed += 1; }
            }
        } else {
            self.retired_accels.clear();
        }
    }

    /// 一次性提交并等待：仅用于上传等罕见操作，不在每帧路径上。
    unsafe fn submit_now<F: FnOnce(vk::CommandBuffer)>(&self, f: F) -> Result<(), String> {
        let cb = self.device.allocate_command_buffers(&vk::CommandBufferAllocateInfo::default()
            .command_pool(self.pool).level(vk::CommandBufferLevel::PRIMARY).command_buffer_count(1))
            .map_err(|e| format!("cb: {:?}", e))?[0];
        self.device.begin_command_buffer(cb, &vk::CommandBufferBeginInfo::default()
            .flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT)).map_err(|e| format!("begin: {:?}", e))?;
        f(cb);
        self.device.end_command_buffer(cb).map_err(|e| format!("end: {:?}", e))?;
        self.device.queue_submit(self.queue, &[vk::SubmitInfo::default().command_buffers(&[cb])], vk::Fence::null())
            .map_err(|e| format!("submit: {:?}", e))?;
        self.device.device_wait_idle().map_err(|e| format!("wait: {:?}", e))?;
        self.device.free_command_buffers(self.pool, &[cb]);
        Ok(())
    }

    /// 取得复用的主命令缓冲并开始记录。
    unsafe fn begin_frame_cb(&mut self, slot: usize) -> Result<vk::CommandBuffer, String> {
        if self.pending[slot] {
            note_check("begin_frame: 复用仍处于 pending 的槽位");
        }
        if self.cb[slot] == vk::CommandBuffer::null() {
            let cbs = self.device.allocate_command_buffers(&vk::CommandBufferAllocateInfo::default()
                .command_pool(self.pool).level(vk::CommandBufferLevel::PRIMARY).command_buffer_count(1))
                .map_err(|e| format!("cb: {:?}", e))?;
            self.cb[slot] = cbs[0];
            self.created += 1;
        }
        // 每个槽位独占一个命令缓冲：上一帧可能还在执行，不能重置同一份
        self.device.reset_command_buffer(self.cb[slot], vk::CommandBufferResetFlags::empty())
            .map_err(|e| format!("reset cb: {:?}", e))?;
        self.device.begin_command_buffer(self.cb[slot], &vk::CommandBufferBeginInfo::default()
            .flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT))
            .map_err(|e| format!("begin: {:?}", e))?;
        self.cb_active = self.cb[slot];
        self.frame_slot = slot;
        Ok(self.cb[slot])
    }

    /// 结束记录、提交到 fence 并等待（仅此一次等待）。
    /// 提交本帧命令，**不等待**：等待推迟到下一帧开始时，后处理允许一帧延迟。
    unsafe fn end_frame_cb(&mut self, cb: vk::CommandBuffer, slot: usize) -> Result<(), String> {
        self.device.end_command_buffer(cb).map_err(|e| format!("end: {:?}", e))?;
        if self.fence[slot] == vk::Fence::null() {
            self.fence[slot] = self.device.create_fence(&vk::FenceCreateInfo::default(), None)
                .map_err(|e| format!("fence {:?}", e))?;
            self.created += 1;
        }
        if self.fence[slot] != vk::Fence::null() && !self.pending[slot] {
            if let Ok(true) = self.device.get_fence_status(self.fence[slot]) {
                // 已 signal 却未 reset 就再次提交，属于违反约定
                note_check("submit: fence 仍是 signaled 状态");
                self.device.reset_fences(&[self.fence[slot]]).ok();
            }
        }
        // 复用同一槽位前：上一次提交若还没被消费，先等它完成并回收
        if self.pending[slot] {
            self.device.wait_for_fences(&[self.fence[slot]], true, 5_000_000_000)
                .map_err(|e| format!("fence wait: {:?}", e))?;
            self.device.reset_fences(&[self.fence[slot]]).ok();
            self.pending[slot] = false;
        }
        self.device.queue_submit(self.queue,
            &[vk::SubmitInfo::default().command_buffers(&[cb])], self.fence[slot])
            .map_err(|e| format!("submit: {:?}", e))?;
        Ok(())
    }


    unsafe fn buffer(&self, size: u64, usage: vk::BufferUsageFlags, flags: vk::MemoryPropertyFlags) -> Result<(vk::Buffer, vk::DeviceMemory), String> {
        let buf = self.device.create_buffer(&vk::BufferCreateInfo::default().size(size)
            .usage(usage).sharing_mode(vk::SharingMode::EXCLUSIVE), None).map_err(|e| format!("buf {:?}", e))?;
        let req = self.device.get_buffer_memory_requirements(buf);
        let mt = mem_type(&self.instance, self.phys, req.memory_type_bits, flags);
        let mem = self.device.allocate_memory(&vk::MemoryAllocateInfo::default()
            .allocation_size(req.size).memory_type_index(mt), None).map_err(|e| format!("mem {:?}", e))?;
        self.device.bind_buffer_memory(buf, mem, 0).map_err(|e| format!("bind {:?}", e))?;
        Ok((buf, mem))
    }

    unsafe fn ensure_scene(&mut self, sw: u32, sh: u32) -> Result<(), String> {
        if self.scene_w == sw && self.scene_h == sh { return Ok(()); }
        if self.scene_img != vk::Image::null() { self.device.destroy_image(self.scene_img, None); }
        if self.scene_view != vk::ImageView::null() { self.device.destroy_image_view(self.scene_view, None); }
        if self.scene_mem != vk::DeviceMemory::null() { self.device.free_memory(self.scene_mem, None); }
        if self.scene_staging != vk::Buffer::null() { self.device.destroy_buffer(self.scene_staging, None); }
        if self.scene_staging_mem != vk::DeviceMemory::null() { self.device.free_memory(self.scene_staging_mem, None); }
        let img = self.device.create_image(&vk::ImageCreateInfo::default()
            .image_type(vk::ImageType::TYPE_2D).format(vk::Format::R8G8B8A8_UNORM)
            .extent(vk::Extent3D { width: sw, height: sh, depth: 1 }).mip_levels(1)
            .array_layers(1).samples(vk::SampleCountFlags::TYPE_1).tiling(vk::ImageTiling::OPTIMAL)
            .usage(vk::ImageUsageFlags::SAMPLED | vk::ImageUsageFlags::TRANSFER_DST)
            .initial_layout(vk::ImageLayout::UNDEFINED), None).map_err(|e| format!("scene img {:?}", e))?;
        let req = self.device.get_image_memory_requirements(img);
        let mt = mem_type(&self.instance, self.phys, req.memory_type_bits, vk::MemoryPropertyFlags::DEVICE_LOCAL);
        let mem = self.device.allocate_memory(&vk::MemoryAllocateInfo::default()
            .allocation_size(req.size).memory_type_index(mt), None).map_err(|e| format!("scene mem {:?}", e))?;
        self.device.bind_image_memory(img, mem, 0).map_err(|e| format!("scene bind {:?}", e))?;
        let view = self.device.create_image_view(&vk::ImageViewCreateInfo::default().image(img)
            .view_type(vk::ImageViewType::TYPE_2D).format(vk::Format::R8G8B8A8_UNORM)
            .subresource_range(vk::ImageSubresourceRange { aspect_mask: vk::ImageAspectFlags::COLOR,
                base_mip_level: 0, level_count: 1, base_array_layer: 0, layer_count: 1 }), None)
            .map_err(|e| format!("scene view {:?}", e))?;
        if self.scene_sampler == vk::Sampler::null() {
            self.scene_sampler = self.device.create_sampler(&vk::SamplerCreateInfo::default()
                .mag_filter(vk::Filter::LINEAR).min_filter(vk::Filter::LINEAR)
                .address_mode_u(vk::SamplerAddressMode::CLAMP_TO_EDGE)
                .address_mode_v(vk::SamplerAddressMode::CLAMP_TO_EDGE), None)
                .map_err(|e| format!("sampler {:?}", e))?;
        }
        let (st, stm) = self.buffer((sw as u64) * (sh as u64) * 4,
            vk::BufferUsageFlags::TRANSFER_SRC,
            vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT)?;
        self.scene_img = img; self.scene_view = view; self.scene_mem = mem;
        self.scene_w = sw; self.scene_h = sh;
        self.scene_staging = st; self.scene_staging_mem = stm;
        Ok(())
    }

    unsafe fn ensure_depth(&mut self, floats: usize) -> Result<(), String> {
        if self.depth_buf != vk::Buffer::null() && self.depth_cap >= floats {
            return Ok(());
        }
        if self.depth_buf != vk::Buffer::null() { self.device.destroy_buffer(self.depth_buf, None); }
        if self.depth_mem != vk::DeviceMemory::null() { self.device.free_memory(self.depth_mem, None); }
        if self.depth_staging != vk::Buffer::null() { self.device.destroy_buffer(self.depth_staging, None); }
        if self.depth_staging_mem != vk::DeviceMemory::null() { self.device.free_memory(self.depth_staging_mem, None); }
        let bytes = (floats * 4) as u64;
        let (b, m) = self.buffer(bytes,
            vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::TRANSFER_DST,
            vk::MemoryPropertyFlags::DEVICE_LOCAL)?;
        self.depth_buf = b; self.depth_mem = m; self.depth_cap = floats;
        let (sb, sm) = self.buffer(bytes,
            vk::BufferUsageFlags::TRANSFER_SRC,
            vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT)?;
        self.depth_staging = sb; self.depth_staging_mem = sm;
        Ok(())
    }

    unsafe fn render(&mut self, pass: u32, w: usize, h: usize, time: f32,
                     sw: u32, sh: u32, scene: &[u8],
                     depth: Option<&[f32]>, dw: u32, dh: u32,
                     out: &mut [u8]) -> Result<(), String> {
        // 单通道便捷路径：等价于 beginFrame + framePass + endFrame
        self.frame_begin(sw, sh, scene, depth, dw, dh)?;
        if let Err(e) = self.frame_pass(pass, w, h, time) {
            self.frame_open = false;
            return Err(e);
        }
        self.frame_end(w, h, out)
    }
}

impl Gpu {
    /// 创建与销毁的句柄差，0 表示没有泄漏。
    fn live_handles(&self) -> i64 { self.created as i64 - self.destroyed as i64 }
}

impl Drop for Gpu {
    fn drop(&mut self) {
        unsafe {
            let dev = &self.device;
            // 运行时注册的 pass（热重载）可能不在内置列表里
            if let Some(m) = self.debug_messenger {
                let du = ash::ext::debug_utils::Instance::new(&self.entry, &self.instance);
                du.destroy_debug_utils_messenger(m, None);
                self.destroyed += 1;
            }
            if let Some(loader) = self.as_loader.clone() {
                // 先销毁仍挂在 accels 里的 TLAS/BLAS（TLAS 可能引用 retired 里的 BLAS），
                // 再销毁 retired 中的旧 BLAS，顺序不能反。
                for (_, (a, b, m, _)) in self.accels.drain() {
                    if a != vk::AccelerationStructureKHR::null() {
                        loader.destroy_acceleration_structure(a, None); self.destroyed += 1;
                    }
                    if b != vk::Buffer::null() { dev.destroy_buffer(b, None); self.destroyed += 1; }
                    if m != vk::DeviceMemory::null() { dev.free_memory(m, None); self.destroyed += 1; }
                }
                for (a, b, m) in self.retired_accels.drain(..) {
                    if a != vk::AccelerationStructureKHR::null() {
                        loader.destroy_acceleration_structure(a, None); self.destroyed += 1;
                    }
                    if b != vk::Buffer::null() { dev.destroy_buffer(b, None); self.destroyed += 1; }
                    if m != vk::DeviceMemory::null() { dev.free_memory(m, None); self.destroyed += 1; }
                }
            } else { self.retired_accels.clear(); self.accels.clear(); }
            for (_, (img, view, mem, _, _, _samp)) in self.textures.drain() {
                if view != vk::ImageView::null() { dev.destroy_image_view(view, None); self.destroyed += 1; }
                if img != vk::Image::null() { dev.destroy_image(img, None); self.destroyed += 1; }
                if mem != vk::DeviceMemory::null() { dev.free_memory(mem, None); self.destroyed += 1; }
            }
            for (_, (b, m, _)) in self.resources.drain() {
                if b != vk::Buffer::null() { dev.destroy_buffer(b, None); self.destroyed += 1; }
                if m != vk::DeviceMemory::null() { dev.free_memory(m, None); self.destroyed += 1; }
            }
            if self.compose_fb != vk::Framebuffer::null() { dev.destroy_framebuffer(self.compose_fb, None); self.destroyed += 1; }
            if self.compose_rp != vk::RenderPass::null() { dev.destroy_render_pass(self.compose_rp, None); self.destroyed += 1; }
            if self.compose_pipeline != vk::Pipeline::null() { dev.destroy_pipeline(self.compose_pipeline, None); self.destroyed += 1; }
            if self.compose_debug_pipeline != vk::Pipeline::null() { dev.destroy_pipeline(self.compose_debug_pipeline, None); self.destroyed += 1; }
            for p in self.pipelines.drain(..) { dev.destroy_pipeline(p, None); self.destroyed += 1; }
            for sh in self.shaders.drain(..) { dev.destroy_shader_module(sh, None); self.destroyed += 1; }
            for f in self.fence { if f != vk::Fence::null() { dev.destroy_fence(f, None); self.destroyed += 1; } }
            for cb in self.cb {
                if cb != vk::CommandBuffer::null() {
                    dev.free_command_buffers(self.pool, &[cb]);
                }
            }
            for (b, m) in [(self.out_buf, self.out_mem), (self.read_buf, self.read_mem),
                           (self.read_buf_b, self.read_mem_b),
                           (self.scene_staging, self.scene_staging_mem),
                           (self.depth_buf, self.depth_mem), (self.depth_staging, self.depth_staging_mem),
                           (self.dummy_depth, self.dummy_depth_mem)] {
                if b != vk::Buffer::null() { dev.destroy_buffer(b, None); self.destroyed += 1; }
                if m != vk::DeviceMemory::null() { dev.free_memory(m, None); self.destroyed += 1; }
            }
            if self.scene_img != vk::Image::null() { dev.destroy_image(self.scene_img, None); }
            if self.scene_view != vk::ImageView::null() { dev.destroy_image_view(self.scene_view, None); }
            if self.scene_mem != vk::DeviceMemory::null() { dev.free_memory(self.scene_mem, None); }
            if self.scene_sampler != vk::Sampler::null() { dev.destroy_sampler(self.scene_sampler, None); }
            if self.ext_sampler != vk::Sampler::null() { dev.destroy_sampler(self.ext_sampler, None); }
            if self.desc_pool != vk::DescriptorPool::null() { dev.destroy_descriptor_pool(self.desc_pool, None); }
            if self.layout != vk::DescriptorSetLayout::null() { dev.destroy_descriptor_set_layout(self.layout, None); }
            if self.pipe_layout != vk::PipelineLayout::null() { dev.destroy_pipeline_layout(self.pipe_layout, None); }
            if self.compose_layout != vk::PipelineLayout::null() { dev.destroy_pipeline_layout(self.compose_layout, None); }
            if self.cache != vk::PipelineCache::null() { dev.destroy_pipeline_cache(self.cache, None); }
            dev.destroy_command_pool(self.pool, None);
            if self.own {
                dev.destroy_device(None);
                self.instance.destroy_instance(None);
            }
            eprintln!("[actrt] GPU resources released");
        }
    }
}

struct Holder(Option<Gpu>);
unsafe impl Send for Holder {}
static GPU: std::sync::Mutex<Holder> = std::sync::Mutex::new(Holder(None));

unsafe fn direct_addr(env: *mut c_void, obj: *mut c_void) -> *mut c_void {
    if env.is_null() || obj.is_null() { return std::ptr::null_mut(); }
    let table = *(env as *mut *mut *mut c_void);
    let f: GetBufAddr = std::mem::transmute(*table.add(JNI_GET_DIRECT_BUFFER_ADDRESS));
    f(env, obj)
}

#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_init(_env: *mut c_void, _this: *mut c_void) -> i32 {
    // 幂等：已初始化时直接返回成功，避免重复调用把正在使用的设备销毁重建
    {
        let h = GPU.lock().unwrap();
        if h.0.is_some() { return 0; }
    }
    match unsafe { Gpu::new() } {
        Ok(g) => {
            if let Ok(mut err) = LAST_INIT_ERROR.lock() { err.clear(); }
            let mut h = GPU.lock().unwrap();
            h.0 = Some(g);
            0
        }
        Err(e) => {
            log(&format!("init failed: {}", e));
            if let Ok(mut err) = LAST_INIT_ERROR.lock() { *err = e.clone(); }
            if e.starts_with("RT_CAPABILITY") { 9 } else { 1 }
        }
    }
}

/// 上次 init() 失败的原因；成功后为空串。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_initError(
    env: *mut c_void, _this: *mut c_void,
) -> *mut c_void {
    let text = LAST_INIT_ERROR.lock().map(|s| s.clone()).unwrap_or_default();
    unsafe { new_string_utf(env, &text) }
}

/// 原生设备是否真的启用了 accelerationStructure + ray_query；1 = 是，0 = 否/未初始化。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_rtReady(
    _env: *mut c_void, _this: *mut c_void,
) -> i32 {
    match GPU.lock().unwrap().0.as_ref() {
        Some(gpu) if gpu.ray_query && gpu.as_loader.is_some() => 1,
        _ => 0,
    }
}

/// 开始一帧：上传场景与深度，打开命令缓冲。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_beginFrame(
    env: *mut c_void, _this: *mut c_void, sw: i32, sh: i32,
    scene_obj: *mut c_void, depth_obj: *mut c_void, dw: i32, dh: i32,
) -> i32 {
    if sw <= 0 || sh <= 0 { return 2; }
    let scene = unsafe { direct_addr(env, scene_obj) };
    if scene.is_null() { return 3; }
    let scene_buf = unsafe { std::slice::from_raw_parts(scene as *const u8, (sw * sh * 4) as usize) };
    let depth = if dw > 0 && dh > 0 && !depth_obj.is_null() {
        let d = unsafe { direct_addr(env, depth_obj) };
        if d.is_null() { None } else {
            Some(unsafe { std::slice::from_raw_parts(d as *const f32, (dw * dh) as usize) })
        }
    } else { None };
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => match unsafe { gpu.frame_begin(sw as u32, sh as u32, scene_buf,
                depth, dw.max(0) as u32, dh.max(0) as u32) } {
            Ok(()) => 0,
            Err(e) => { log(&format!("beginFrame failed: {}", e)); 4 }
        },
        None => 5,
    }
}

/// 在已开始的帧里记录一个通道。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_framePass(
    _env: *mut c_void, _this: *mut c_void, pass: i32, w: i32, h: i32, time: f32,
) -> i32 {
    if w <= 0 || h <= 0 { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => match unsafe { gpu.frame_pass(pass.max(0) as u32, w as usize, h as usize, time) } {
            Ok(()) => 0,
            Err(e) => { log(&format!("framePass failed: {}", e)); 4 }
        },
        None => 5,
    }
}

/// 结束一帧：提交一次并延迟读回。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_endFrame(
    env: *mut c_void, _this: *mut c_void, w: i32, h: i32, out_obj: *mut c_void,
) -> i32 {
    if w <= 0 || h <= 0 { return 2; }
    let out = unsafe { direct_addr(env, out_obj) };
    if out.is_null() { return 3; }
    let n = (w as usize) * (h as usize);
    let bytes = { let g = GPU.lock().unwrap();
        match g.0.as_ref() { Some(gpu) if gpu.out_format == 1 => n * 16, _ => n * 4 } };
    let buf = unsafe { std::slice::from_raw_parts_mut(out as *mut u8, bytes) };
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => match unsafe { gpu.frame_end(w as usize, h as usize, buf) } {
            Ok(()) => 0,
            Err(e) => { log(&format!("endFrame failed: {}", e)); 4 }
        },
        None => 5,
    }
}

/// 设置每帧相机参数：params 是 22 个 float（invViewProj 16 + 相机位置 3 + 太阳方向 3），
/// 主目标尺寸单独传。返回 0 成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_setFrameCamera(
    env: *mut c_void, _this: *mut c_void, params_obj: *mut c_void, main_w: i32, main_h: i32,
) -> i32 {
    if params_obj.is_null() { return 2; }
    let ptr = unsafe { direct_addr(env, params_obj) };
    if ptr.is_null() { return 3; }
    let floats = unsafe { std::slice::from_raw_parts(ptr as *const f32, 22) };
    let mut cam = FRAME_CAMERA.lock().unwrap();
    cam.inv_view_proj.copy_from_slice(&floats[0..16]);
    cam.cam_pos.copy_from_slice(&floats[16..19]);
    cam.sun_dir.copy_from_slice(&floats[19..22]);
    cam.main_w = main_w.max(0) as u32;
    cam.main_h = main_h.max(0) as u32;
    0
}

/// 结束一帧并把效果结果合成到游戏主颜色纹理（覆盖模式，同步等待）。
/// main_view 是主颜色 VkImageView 地址；width/height 是效果缓冲尺寸。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_endFrameCompose(
    _env: *mut c_void, _this: *mut c_void, main_view: i64,
    main_w: i32, main_h: i32, width: i32, height: i32,
) -> i32 {
    if main_view == 0 || main_w <= 0 || main_h <= 0 || width <= 0 || height <= 0 { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => match unsafe {
            gpu.frame_end_compose(main_view as u64, main_w as u32, main_h as u32,
                width as usize, height as usize, false)
        } {
            Ok(()) => 0,
            Err(e) => { log(&format!("compose failed: {}", e)); 3 }
        },
        None => 5,
    }
}

/// 结束一帧并以覆盖模式合成（M1 pathtrace 调试视图：直接显示 RGB 命中信息）。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_endFrameComposeRaw(
    _env: *mut c_void, _this: *mut c_void, main_view: i64,
    main_w: i32, main_h: i32, width: i32, height: i32,
) -> i32 {
    if main_view == 0 || main_w <= 0 || main_h <= 0 || width <= 0 || height <= 0 { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => match unsafe {
            gpu.frame_end_compose(main_view as u64, main_w as u32, main_h as u32,
                width as usize, height as usize, true)
        } {
            Ok(()) => 0,
            Err(e) => { log(&format!("compose raw failed: {}", e)); 3 }
        },
        None => 5,
    }
}

/// 放弃当前已 beginFrame 但尚未结束的一帧（出错兜底）。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_abortFrame(_env: *mut c_void, _this: *mut c_void) -> i32 {
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => { unsafe { gpu.abort_frame(); } 0 }
        None => 5,
    }
}

/// 释放已经被新 TLAS 取代的旧 BLAS（等待 GPU 空闲后销毁）。由 Java 侧在 TLAS 重建
/// 成功后调用；不要在 TLAS 重建失败时调用，否则旧 TLAS 会引用已销毁的 BLAS。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_flushRetired(
    _env: *mut c_void, _this: *mut c_void,
) -> i32 {
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => { unsafe { gpu.flush_retired(); } 0 }
        None => 5,
    }
}

/// 把一个 BLAS 移入延迟销毁队列：旧 TLAS 可能仍引用它，必须等新 TLAS 构建成功/替换
/// 后再调用 flushRetired() 才会真正销毁。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_retireAccel(
    _env: *mut c_void, _this: *mut c_void, id: i32,
) -> i32 {
    if id <= 0 { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => {
            if gpu.accel_top.get(&(id as u32)).copied() == Some(true) { return 7; } // 不延迟销毁 TLAS
            match gpu.accels.remove(&(id as u32)) {
                Some((a, b, m, _)) => {
                    gpu.retired_accels.push((a, b, m));
                    if gpu.bound_accel == id as u32 { gpu.bound_accel = 0; }
                    0
                }
                None => 6,
            }
        }
        None => 5,
    }
}

/// 释放一个不再使用的存储缓冲（例如被窗口淘汰的段顶点缓冲）。
/// 不能释放仍被 descriptor 槽绑定的缓冲；销毁前等待 GPU 空闲。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_releaseBuffer(
    _env: *mut c_void, _this: *mut c_void, id: i32,
) -> i32 {
    if id <= 0 { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            if gpu.bound_buffers.iter().any(|&x| x == id as u32) { return 7; }
            match gpu.resources.remove(&(id as u32)) {
                Some((b, m, _)) => {
                    let _ = gpu.device.device_wait_idle();
                    if b != vk::Buffer::null() { gpu.device.destroy_buffer(b, None); }
                    if m != vk::DeviceMemory::null() { gpu.device.free_memory(m, None); }
                    0
                }
                None => 6,
            }
        },
        None => 5,
    }
}

/// 运行时断言计数与最近消息（设备无 validation layer 时的主要检查手段）。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_checkLog(
    env: *mut c_void, _this: *mut c_void,
) -> *mut c_void {
    let n = CHECK_COUNT.load(std::sync::atomic::Ordering::Relaxed);
    let msgs = CHECK_LOG.lock().map(|l| l.join("; ")).unwrap_or_default();
    let txt = if n == 0 { "0".to_string() } else { format!("{}: {}", n, msgs) };
    unsafe { new_string_utf(env, &txt) }
}

/// 把外部图像视图绑到采样器槽位（例如游戏主渲染目标的深度图）。
/// 传 0 表示解除借用、回落到框架自己的纹理。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_bindExternalTexture(
    _env: *mut c_void, _this: *mut c_void, slot: i32, view: i64, image: i64, aspect: i32,
) -> i32 {
    if slot < 0 || slot as u32 >= SLOTS { return 2; }
    if let Ok(mut v) = EXTERNAL_VIEWS.lock() { v[slot as usize] = view.max(0) as u64; }
    if let Ok(mut v) = EXTERNAL_IMAGES.lock() { v[slot as usize] = image.max(0) as u64; }
    if let Ok(mut v) = EXTERNAL_ASPECT.lock() { v[slot as usize] = aspect.max(1) as u32; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => {
            if gpu.cap > 0 { let n = gpu.cap; let _ = unsafe { gpu.rewrite_all_slots(n) }; }
            0
        }
        None => 5,
    }
}

/// 登记外部（借用的）Vulkan 设备句柄；需在 init() 之前调用。
/// 参数为 VkInstance / VkPhysicalDevice / VkDevice / VkQueue 的原始地址与队列族索引。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_setExternalDevice(
    _env: *mut c_void, _this: *mut c_void,
    instance: i64, phys: i64, device: i64, queue: i64, qfam: i32, rt_verified: u8,
) -> i32 {
    if instance == 0 || phys == 0 || device == 0 || queue == 0 { return 2; }
    if let Ok(mut slot) = EXTERNAL.lock() {
        *slot = Some((instance as u64, phys as u64, device as u64, queue as u64,
            qfam.max(0) as u32, rt_verified != 0));
    }
    1
}

/// 设置自定义 Vulkan ICD json 的绝对路径；需在 init() 之前调用。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_setVulkanIcd(
    env: *mut c_void, _this: *mut c_void, jstr: *mut c_void,
) -> i32 {
    if env.is_null() || jstr.is_null() { return 0; }
    unsafe {
        let table = *(env as *mut *mut *mut c_void);
        let get: unsafe extern "system" fn(*mut c_void, *mut c_void) -> *const std::os::raw::c_char =
            std::mem::transmute(*table.add(169));
        let rel: unsafe extern "system" fn(*mut c_void, *mut c_void, *const std::os::raw::c_char) =
            std::mem::transmute(*table.add(170));
        let cstr = get(env, jstr);
        if cstr.is_null() { return 0; }
        let path = CStr::from_ptr(cstr).to_string_lossy().to_string();
        rel(env, jstr, cstr);
        let ok = std::path::Path::new(&path).is_file();
        log(&format!("ICD json: {} 存在={}", path, ok));
        if ok {
            if let Ok(mut slot) = ICD_JSON.lock() { *slot = Some(path); }
            return 1;
        }
        0
    }
}

/// 最近一次加速结构构建的诊断信息。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_accelDebug(
    env: *mut c_void, _this: *mut c_void,
) -> *mut c_void {
    let text = ACCEL_DEBUG.lock().map(|s| s.clone()).unwrap_or_default();
    unsafe { new_string_utf(env, &text) }
}

/// 设置校验开关（0/1）。Java 侧在 init 之前调用。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_setValidation(
    _env: *mut c_void, _this: *mut c_void, on: i32,
) -> i32 {
    VALIDATION_FLAG.store(on != 0, std::sync::atomic::Ordering::Relaxed);
    (on != 0) as i32
}

/// 是否启用了 validation layer。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_validationEnabled(
    _env: *mut c_void, _this: *mut c_void,
) -> i32 {
    let g = GPU.lock().unwrap();
    match g.0.as_ref() { Some(gpu) => gpu.validation_on as i32, None => 0 }
}

/// 最近若干条 validation 消息，换行分隔。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_validationLog(
    env: *mut c_void, _this: *mut c_void,
) -> *mut c_void {
    let text = VALIDATION_MSGS.lock().map(|m| m.join("\n")).unwrap_or_default();
    unsafe { new_string_utf(env, &text) }
}

/// 等待待处理的读回槽位完成并读取结果。返回 0 表示成功，1 表示没有待处理数据，
/// 4 表示等待超时。调用方拿到的就是最近一帧的输出。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_waitReadback(
    env: *mut c_void, _this: *mut c_void, w: i32, h: i32, out_obj: *mut c_void,
) -> i32 {
    if w <= 0 || h <= 0 { return 2; }
    let out = unsafe { direct_addr(env, out_obj) };
    if out.is_null() { return 3; }
    let n = (w as usize) * (h as usize);
    let bytes = { let g = GPU.lock().unwrap();
        match g.0.as_ref() { Some(gpu) if gpu.out_format == 1 => n * 16, _ => n * 4 } };
    let buf = unsafe { std::slice::from_raw_parts_mut(out as *mut u8, bytes) };
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            for slot in 0..2usize {
                if !gpu.pending[slot] || gpu.fence[slot] == vk::Fence::null() { continue; }
                if gpu.device.wait_for_fences(&[gpu.fence[slot]], true, 100_000_000).is_err() {
                    return 4;
                }
                gpu.device.reset_fences(&[gpu.fence[slot]]).ok();
                gpu.read_slot(slot, buf, n);
                gpu.pending[slot] = false;
                return 0;
            }
            1
        },
        None => 5,
    }
}


/// 上一帧各通道的 GPU 微秒，写入调用方缓冲（u32 数组）。返回写入数量。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_passTimings(
    env: *mut c_void, _this: *mut c_void, out_obj: *mut c_void, count: i32,
) -> i32 {
    if count <= 0 || out_obj.is_null() { return 0; }
    let out = unsafe { direct_addr(env, out_obj) };
    if out.is_null() { return 0; }
    let g = GPU.lock().unwrap();
    let us = match g.0.as_ref() { Some(gpu) => &gpu.pass_us, None => return 0 };
    let n = (count as usize).min(us.len());
    let dst = unsafe { std::slice::from_raw_parts_mut(out as *mut u32, n) };
    dst.copy_from_slice(&us[..n]);
    n as i32
}

#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_render(
    env: *mut c_void, _this: *mut c_void, pass: i32, w: i32, h: i32, time: f32,
    sw: i32, sh: i32, scene_obj: *mut c_void, out_obj: *mut c_void,
    depth_obj: *mut c_void, depth_w: i32, depth_h: i32,
) -> i32 {
    if w <= 0 || h <= 0 || sw <= 0 || sh <= 0 { return 2; }
    let scene = unsafe { direct_addr(env, scene_obj) };
    let out = unsafe { direct_addr(env, out_obj) };
    if out.is_null() || scene.is_null() { return 3; }
    let n = (w as usize) * (h as usize);
    let sn = (sw as usize) * (sh as usize);
    // 输出缓冲的大小取决于当前输出格式：RGBA8 是 n*4，RGBA32F 是 n*16
    let out_bytes = {
        let g = GPU.lock().unwrap();
        match g.0.as_ref() {
            Some(gpu) if gpu.out_format == 1 => n * 16,
            _ => n * 4,
        }
    };
    let buf = unsafe { std::slice::from_raw_parts_mut(out as *mut u8, out_bytes) };
    let scene_buf = unsafe { std::slice::from_raw_parts(scene as *const u8, sn * 4) };
    let depth = if depth_w > 0 && depth_h > 0 && !depth_obj.is_null() {
        let dptr = unsafe { direct_addr(env, depth_obj) };
        if dptr.is_null() { None } else {
            let dn = (depth_w as usize) * (depth_h as usize);
            Some(unsafe { std::slice::from_raw_parts(dptr as *const f32, dn) })
        }
    } else {
        None
    };
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => match unsafe { gpu.render(pass.max(0) as u32, w as usize, h as usize, time,
                sw as u32, sh as u32, scene_buf, depth, depth_w.max(0) as u32, depth_h.max(0) as u32, buf) } {
            Ok(()) => 0,
            Err(e) => { log(&format!("render failed: {}", e)); 4 }
        },
        None => 5,
    }
}

#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_shutdown(_env: *mut c_void, _this: *mut c_void) {
    // 把 Gpu 从 holder 中取出，让它的 Drop 真正执行并释放所有
    // Vulkan 对象；先保存 cache 可以保持磁盘上的管线缓存是最新的。
    let mut holder = GPU.lock().unwrap();
    if let Some(gpu) = holder.0.take() {
        unsafe { gpu.save_cache(); }
        drop(gpu);
    }
}

#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_registerPass(
    env: *mut c_void, _this: *mut c_void, spv_obj: *mut c_void, size: i32,
) -> i32 {
    if size <= 0 || size % 4 != 0 { return -1; }
    let ptr = unsafe { direct_addr(env, spv_obj) };
    if ptr.is_null() { return -1; }
    let bytes = unsafe { std::slice::from_raw_parts(ptr as *const u8, size as usize) };
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            let mut cur = std::io::Cursor::new(bytes);
            match ash::util::read_spv(&mut cur) {
                Ok(code) => {
                    let shader = gpu.device.create_shader_module(
                        &vk::ShaderModuleCreateInfo::default().code(&code), None);
                    match shader {
                        Ok(shader) => {
                            let stage = vk::PipelineShaderStageCreateInfo::default()
                                .stage(vk::ShaderStageFlags::COMPUTE).module(shader)
                                .name(CStr::from_bytes_with_nul(b"main\0").unwrap());
                            let ci = [vk::ComputePipelineCreateInfo::default()
                                .stage(stage).layout(gpu.pipe_layout)];
                            match gpu.device.create_compute_pipelines(gpu.cache, &ci, None) {
                                Ok(ps) => {
                                    gpu.created += 2;
                                    gpu.shaders.push(shader);
                                    gpu.pipelines.push(ps[0]);
                                    (gpu.pipelines.len() - 1) as i32
                                }
                                Err(e) => {
                                    // 管线创建失败时模块必须销毁，否则每次失败都漏一个句柄
                                    gpu.device.destroy_shader_module(shader, None);
                                    log(&format!("pipeline create failed: {:?}", e));
                                    -1
                                }
                            }
                        }
                        Err(_) => -1,
                    }
                }
                Err(_) => -1,
            }
        },
        None => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_clearPasses(_env: *mut c_void, _this: *mut c_void) {
    let mut g = GPU.lock().unwrap();
    if let Some(gpu) = g.0.as_mut() {
        unsafe {
            for p in gpu.pipelines.drain(..) {
                gpu.device.destroy_pipeline(p, None);
                gpu.destroyed += 1;
            }
            for s in gpu.shaders.drain(..) {
                gpu.device.destroy_shader_module(s, None);
                gpu.destroyed += 1;
            }
        }
    }
}

/// 创建与销毁的 Vulkan 句柄差；0 表示没有泄漏。
/// JNI 函数表中 NewStringUTF 的索引。
const JNI_NEW_STRING_UTF: usize = 167;

unsafe fn new_string_utf(env: *mut c_void, text: &str) -> *mut c_void {
    if env.is_null() { return std::ptr::null_mut(); }
    let table = *(env as *mut *mut *mut c_void);
    let f: unsafe extern "system" fn(*mut c_void, *const std::os::raw::c_char) -> *mut c_void =
        std::mem::transmute(*table.add(JNI_NEW_STRING_UTF));
    let safe: String = text.chars().map(|c| if c == '\0' { ' ' } else { c }).collect();
    let c = std::ffi::CString::new(safe).unwrap_or_else(|_| std::ffi::CString::new("").unwrap());
    f(env, c.as_ptr())
}

/// 是否启用了 ray_query（着色器里能用光追查询的前提）。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_hasRayQuery(
    _env: *mut c_void, _this: *mut c_void,
) -> i32 {
    let g = GPU.lock().unwrap();
    match g.0.as_ref() { Some(gpu) => gpu.ray_query as i32, None => 0 }
}

/// 是否启用了加速结构。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_hasAccel(
    _env: *mut c_void, _this: *mut c_void,
) -> i32 {
    let g = GPU.lock().unwrap();
    match g.0.as_ref() { Some(gpu) => gpu.as_loader.is_some() as i32, None => 0 }
}

/// 设备摘要，init 后可用；未初始化时返回空串。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_deviceInfo(
    env: *mut c_void, _this: *mut c_void,
) -> *mut c_void {
    let guard = GPU.lock().unwrap();
    let s = match guard.0.as_ref() { Some(g) => g.device_info.clone(), None => String::new() };
    drop(guard);
    unsafe { new_string_utf(env, &s) }
}

/// 上一次 render 的耗时：高 32 位 dispatch 微秒，低 32 位提交与检查微秒。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_lastTimings(
    _env: *mut c_void, _this: *mut c_void,
) -> i64 {
    let guard = GPU.lock().unwrap();
    match guard.0.as_ref() {
        Some(g) => (((g.last_dispatch_us as i64) << 32)
            | (g.last_readback_us as i64 & 0xFFFF_FFFF)) as i64,
        None => 0,
    }
}

/// 创建一个可读写的存储缓冲。返回 0 表示成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_createBuffer(
    _env: *mut c_void, _this: *mut c_void, id: i32, size: i32,
) -> i32 {
    if id <= 0 || size <= 0 { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            // 加 SHADER_DEVICE_ADDRESS：BLAS 的顶点数据与 TLAS 的实例都通过设备地址引用，
            // 没有这个用法取到的地址无效，构建出来的加速结构是空的（射线全部落空）。
            let mut usage = vk::BufferUsageFlags::STORAGE_BUFFER
                | vk::BufferUsageFlags::TRANSFER_DST | vk::BufferUsageFlags::TRANSFER_SRC;
            if gpu.as_loader.is_some() {
                usage |= vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS
                    | vk::BufferUsageFlags::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR;
            }
            // DEVICE_LOCAL：加速结构的构建输入必须位于设备本地内存。
            // 之前用 HOST_VISIBLE（可映射）内存，Adreno 上 BLAS 会"构建成功但内容为空"，
            // 射线永远打不到东西。上传改走 uploadBuffer 里的暂存缓冲拷贝。
            match gpu.buffer(size as u64, usage, vk::MemoryPropertyFlags::DEVICE_LOCAL) {
                Ok((b, m)) => {
                    if let Some((ob, om, _)) = gpu.resources.remove(&(id as u32)) {
                        gpu.device.destroy_buffer(ob, None);
                        gpu.device.free_memory(om, None);
                        gpu.destroyed += 2;
                    }
                    gpu.resources.insert(id as u32, (b, m, size as u64));
                    gpu.created += 2;
                    0
                }
                Err(e) => { log(&format!("createBuffer({}) failed: {}", id, e)); 3 }
            }
        },
        None => 5,
    }
}

/// 把字节写进指定资源（大小由 buffer 决定，超出部分忽略）。返回 0 表示成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_uploadBuffer(
    env: *mut c_void, _this: *mut c_void, id: i32, data_obj: *mut c_void, size: i32,
) -> i32 {
    if id <= 0 || size <= 0 || data_obj.is_null() { return 2; }
    let ptr = unsafe { direct_addr(env, data_obj) };
    if ptr.is_null() { return 3; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            let target = match gpu.resources.get(&(id as u32)) {
                Some((b, _, cap)) => (*b, (size as u64).min(*cap)),
                None => return 6,
            };
            let (dst_buf, n) = target;
            // 设备本地内存不能直接映射：先写暂存缓冲，再 vkCmdCopyBuffer 拷过去
            let (sb, sm) = match gpu.buffer(n,
                vk::BufferUsageFlags::TRANSFER_SRC,
                vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT) {
                Ok(v) => v, Err(_) => return 4,
            };
            match gpu.device.map_memory(sm, 0, n, vk::MemoryMapFlags::empty()) {
                Ok(dst) => {
                    std::ptr::copy_nonoverlapping(ptr as *const u8, dst as *mut u8, n as usize);
                    gpu.device.unmap_memory(sm);
                }
                Err(_) => {
                    gpu.device.destroy_buffer(sb, None);
                    gpu.device.free_memory(sm, None);
                    return 4;
                }
            }
            let rc = gpu.submit_now(|cb| {
                gpu.device.cmd_copy_buffer(cb, sb, dst_buf,
                    &[vk::BufferCopy::default().size(n)]);
            });
            gpu.device.destroy_buffer(sb, None);
            gpu.device.free_memory(sm, None);
            if rc.is_err() { return 4; }
            0
        },
        None => 5,
    }
}

/// 把字节写进指定资源的指定偏移（用于增量更新光追辅助顶点缓冲）。返回 0 成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_uploadBufferRange(
    env: *mut c_void, _this: *mut c_void, id: i32, data_obj: *mut c_void,
    offset: i32, size: i32,
) -> i32 {
    if id <= 0 || size <= 0 || offset < 0 || data_obj.is_null() { return 2; }
    let ptr = unsafe { direct_addr(env, data_obj) };
    if ptr.is_null() { return 3; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            let (dst_buf, cap) = match gpu.resources.get(&(id as u32)) {
                Some((b, _, cap)) => (*b, *cap),
                None => return 6,
            };
            if (offset as u64) + (size as u64) > cap { return 8; }
            let n = size as u64;
            let (sb, sm) = match gpu.buffer(n,
                vk::BufferUsageFlags::TRANSFER_SRC,
                vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT) {
                Ok(v) => v, Err(_) => return 4,
            };
            match gpu.device.map_memory(sm, 0, n, vk::MemoryMapFlags::empty()) {
                Ok(dst) => {
                    std::ptr::copy_nonoverlapping(ptr as *const u8, dst as *mut u8, n as usize);
                    gpu.device.unmap_memory(sm);
                }
                Err(_) => {
                    gpu.device.destroy_buffer(sb, None);
                    gpu.device.free_memory(sm, None);
                    return 4;
                }
            }
            let rc = gpu.submit_now(|cb| {
                gpu.device.cmd_copy_buffer(cb, sb, dst_buf,
                    &[vk::BufferCopy::default().src_offset(0).dst_offset(offset as u64).size(n)]);
            });
            gpu.device.destroy_buffer(sb, None);
            gpu.device.free_memory(sm, None);
            if rc.is_err() { return 4; }
            0
        },
        None => 5,
    }
}

/// 把资源绑到通道的存储缓冲槽：slot 0 对应 binding 0，slot 1 对应 binding 3。
/// id 传 0 表示恢复默认缓冲。返回 0 表示成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_bindBuffer(
    _env: *mut c_void, _this: *mut c_void, slot: i32, id: i32,
) -> i32 {
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => {
            if id != 0 && !gpu.resources.contains_key(&(id as u32)) { return 6; }
            if slot < 0 || (slot as usize) >= BIND_SLOTS { return 2; }
            gpu.bound_buffers[slot as usize] = id.max(0) as u32;
            // 立即重写描述符：输出尺寸沿用当前容量
            if gpu.cap == 0 { return 0; }
            let n = gpu.cap;
            let _ = unsafe { gpu.rewrite_all_slots(n) };
            0
        }
        None => 5,
    }
}

/// 设置输出格式：0 = RGBA8（每像素 4 字节）、1 = RGBA32F（每像素 16 字节）。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_setOutputFormat(
    _env: *mut c_void, _this: *mut c_void, format: i32,
) -> i32 {
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => { gpu.out_format = format.clamp(0, 1) as u32; 0 }
        None => 5,
    }
}

/// 创建输入纹理。format: 0 = RGBA8，1 = RGBA16F。返回 0 表示成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_createTexture(
    _env: *mut c_void, _this: *mut c_void, id: i32, w: i32, h: i32, format: i32,
    filter: i32, wrap: i32,
) -> i32 {
    if id <= 0 || w <= 0 || h <= 0 { return 2; }
    let vkfmt = match format {
        1 => vk::Format::R16G16B16A16_SFLOAT,
        _ => vk::Format::R8G8B8A8_UNORM,
    };
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            let ci = vk::ImageCreateInfo::default()
                .image_type(vk::ImageType::TYPE_2D)
                .format(vkfmt)
                .extent(vk::Extent3D { width: w as u32, height: h as u32, depth: 1 })
                .mip_levels(1).array_layers(1)
                .samples(vk::SampleCountFlags::TYPE_1)
                .tiling(vk::ImageTiling::OPTIMAL)
                .usage(vk::ImageUsageFlags::SAMPLED | vk::ImageUsageFlags::TRANSFER_DST)
                .sharing_mode(vk::SharingMode::EXCLUSIVE)
                .initial_layout(vk::ImageLayout::UNDEFINED);
            match gpu.device.create_image(&ci, None) {
                Ok(img) => {
                    let req = gpu.device.get_image_memory_requirements(img);
                    let mt = mem_type(&gpu.instance, gpu.phys, req.memory_type_bits,
                        vk::MemoryPropertyFlags::DEVICE_LOCAL);
                    match gpu.device.allocate_memory(&vk::MemoryAllocateInfo::default()
                        .allocation_size(req.size).memory_type_index(mt), None) {
                        Ok(mem) => {
                            if gpu.device.bind_image_memory(img, mem, 0).is_err() {
                                gpu.device.destroy_image(img, None);
                                gpu.device.free_memory(mem, None);
                                return 3;
                            }
                            let view = gpu.device.create_image_view(&vk::ImageViewCreateInfo::default()
                                .image(img).view_type(vk::ImageViewType::TYPE_2D).format(vkfmt)
                                .subresource_range(vk::ImageSubresourceRange {
                                    aspect_mask: vk::ImageAspectFlags::COLOR,
                                    base_mip_level: 0, level_count: 1,
                                    base_array_layer: 0, layer_count: 1 }), None);
                            match view {
                                Ok(view) => {
                                    let vkfilter = if filter == 0 { vk::Filter::NEAREST } else { vk::Filter::LINEAR };
                                    let vkwrap = if wrap == 1 { vk::SamplerAddressMode::REPEAT }
                                        else { vk::SamplerAddressMode::CLAMP_TO_EDGE };
                                    let samp = match gpu.device.create_sampler(&vk::SamplerCreateInfo::default()
                                        .mag_filter(vkfilter).min_filter(vkfilter)
                                        .address_mode_u(vkwrap).address_mode_v(vkwrap), None) {
                                        Ok(sp) => sp,
                                        Err(_) => {
                                            gpu.device.destroy_image_view(view, None);
                                            gpu.device.destroy_image(img, None);
                                            gpu.device.free_memory(mem, None);
                                            return 3;
                                        }
                                    };
                                    if let Some((oi, ov, om, _, _, os)) = gpu.textures.remove(&(id as u32)) {
                                        gpu.device.destroy_image_view(ov, None);
                                        gpu.device.destroy_image(oi, None);
                                        gpu.device.free_memory(om, None);
                                        gpu.device.destroy_sampler(os, None);
                                        gpu.destroyed += 4;
                                    }
                                    gpu.textures.insert(id as u32, (img, view, mem, w as u32, h as u32, samp));
                                    gpu.created += 4;
                                    0
                                }
                                Err(_) => {
                                    gpu.device.destroy_image(img, None);
                                    gpu.device.free_memory(mem, None);
                                    3
                                }
                            }
                        }
                        Err(_) => { gpu.device.destroy_image(img, None); 3 }
                    }
                }
                Err(e) => { log(&format!("createTexture({}) failed: {:?}", id, e)); 3 }
            }
        },
        None => 5,
    }
}

/// 把字节上传进纹理（RGBA8 或 RGBA16F，按创建时的格式解释）。返回 0 表示成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_uploadTexture(
    env: *mut c_void, _this: *mut c_void, id: i32, data_obj: *mut c_void, size: i32,
) -> i32 {
    if id <= 0 || size <= 0 || data_obj.is_null() { return 2; }
    let ptr = unsafe { direct_addr(env, data_obj) };
    if ptr.is_null() { return 3; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            let (img, _view, _mem, w, h) = match gpu.textures.get(&(id as u32)) {
                Some(t) => (t.0, t.1, t.2, t.3, t.4),
                None => return 6,
            };
            let bytes = (w as u64) * (h as u64) * 4;     // RGBA8 与 RGBA16F 都是 8 字节/像素中的前 4 字节
            let n = (size as u64).min(bytes.max((w as u64) * (h as u64) * 8));
            let (st, stm) = match gpu.buffer(n, vk::BufferUsageFlags::TRANSFER_SRC,
                vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT) {
                Ok(v) => v,
                Err(_) => return 4,
            };
            if let Ok(dst) = gpu.device.map_memory(stm, 0, n, vk::MemoryMapFlags::empty()) {
                std::ptr::copy_nonoverlapping(ptr as *const u8, dst as *mut u8, n as usize);
                gpu.device.unmap_memory(stm);
            }
            let rng = vk::ImageSubresourceRange { aspect_mask: vk::ImageAspectFlags::COLOR,
                base_mip_level: 0, level_count: 1, base_array_layer: 0, layer_count: 1 };
            let rc = gpu.submit_now(|cb| {
                let to_dst = vk::ImageMemoryBarrier::default()
                    .old_layout(vk::ImageLayout::UNDEFINED).new_layout(vk::ImageLayout::TRANSFER_DST_OPTIMAL)
                    .image(img).subresource_range(rng)
                    .src_access_mask(vk::AccessFlags::empty()).dst_access_mask(vk::AccessFlags::TRANSFER_WRITE);
                gpu.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::TOP_OF_PIPE,
                    vk::PipelineStageFlags::TRANSFER, vk::DependencyFlags::empty(), &[], &[], &[to_dst]);
                let region = vk::BufferImageCopy::default()
                    .image_subresource(vk::ImageSubresourceLayers { aspect_mask: vk::ImageAspectFlags::COLOR,
                        mip_level: 0, base_array_layer: 0, layer_count: 1 })
                    .image_extent(vk::Extent3D { width: w, height: h, depth: 1 });
                gpu.device.cmd_copy_buffer_to_image(cb, st, img,
                    vk::ImageLayout::TRANSFER_DST_OPTIMAL, &[region]);
                let to_read = vk::ImageMemoryBarrier::default()
                    .old_layout(vk::ImageLayout::TRANSFER_DST_OPTIMAL)
                    .new_layout(vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL)
                    .image(img).subresource_range(rng)
                    .src_access_mask(vk::AccessFlags::TRANSFER_WRITE).dst_access_mask(vk::AccessFlags::SHADER_READ);
                gpu.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::TRANSFER,
                    vk::PipelineStageFlags::COMPUTE_SHADER, vk::DependencyFlags::empty(), &[], &[], &[to_read]);
            });
            gpu.device.destroy_buffer(st, None);
            gpu.device.free_memory(stm, None);
            match rc { Ok(()) => 0, Err(_) => 4 }
        },
        None => 5,
    }
}

/// 把纹理绑到 binding 1；id 传 0 恢复场景色。返回 0 表示成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_bindTexture(
    _env: *mut c_void, _this: *mut c_void, slot: i32, id: i32,
) -> i32 {
    if slot < 0 || slot as u32 >= SLOTS { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => {
            if id != 0 && !gpu.textures.contains_key(&(id as u32)) { return 6; }
            if slot == 0 { gpu.bound_tex = id.max(0) as u32; }
            gpu.bound_textures[slot as usize] = id.max(0) as u32;
            if gpu.cap > 0 { let n = gpu.cap; let _ = unsafe { gpu.rewrite_all_slots(n) }; }
            0
        }
        None => 5,
    }
}

/// 用已创建的缓冲资源（三角形汤，vec3 顶点）构建一个底层加速结构。
/// 返回 0 表示成功；设备不支持加速结构时返回 7。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_buildBlas(
    _env: *mut c_void, _this: *mut c_void, id: i32, vertex_id: i32, vertex_count: i32,
    opaque: u8,
) -> i32 {
    if id <= 0 || vertex_id <= 0 || vertex_count < 3 { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            let loader = match gpu.as_loader.as_ref() { Some(l) => l.clone(), None => return 7 };
            let (vbuf, _, vsize) = match gpu.resources.get(&(vertex_id as u32)) {
                Some(r) => (r.0, r.1, r.2),
                None => return 6,
            };
            if (vertex_count as u64) * 12 > vsize { return 8; }
            let vaddr = gpu.device.get_buffer_device_address(
                &vk::BufferDeviceAddressInfo::default().buffer(vbuf));
            // 部分移动驱动对"无索引三角形"的 BLAS 支持不完整，这里合成 0..n-1 的索引，
            // 统一走索引三角形路径。
            let tris = (vertex_count / 3) as u64;
            let idx_bytes = tris * 3 * 4;
            // 索引缓冲同样必须带 BUILD_INPUT_READ_ONLY_KHR；用设备本地内存 + 暂存上传，
            // 不依赖 HOST_VISIBLE 作为 BLAS 构建输入（部分驱动会因此得到空几何）。
            let (ibuf, imem) = match gpu.buffer(idx_bytes,
                vk::BufferUsageFlags::INDEX_BUFFER
                    | vk::BufferUsageFlags::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR
                    | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS
                    | vk::BufferUsageFlags::TRANSFER_DST,
                vk::MemoryPropertyFlags::DEVICE_LOCAL) {
                Ok(v) => v, Err(_) => return 3,
            };
            let (istage, istage_mem) = match gpu.buffer(idx_bytes,
                vk::BufferUsageFlags::TRANSFER_SRC,
                vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT) {
                Ok(v) => v,
                Err(_) => {
                    gpu.device.destroy_buffer(ibuf, None);
                    gpu.device.free_memory(imem, None);
                    return 3;
                }
            };
            match gpu.device.map_memory(istage_mem, 0, idx_bytes, vk::MemoryMapFlags::empty()) {
                Ok(p) => {
                    let out = std::slice::from_raw_parts_mut(p as *mut u32, (tris * 3) as usize);
                    for (i, slot) in out.iter_mut().enumerate() { *slot = i as u32; }
                    gpu.device.unmap_memory(istage_mem);
                }
                Err(e) => {
                    note_check(&format!("BLAS 索引暂存映射失败: {:?}", e));
                    gpu.device.destroy_buffer(istage, None);
                    gpu.device.free_memory(istage_mem, None);
                    gpu.device.destroy_buffer(ibuf, None);
                    gpu.device.free_memory(imem, None);
                    return 4;
                }
            }
            let copy_rc = gpu.submit_now(|cb| {
                gpu.device.cmd_copy_buffer(cb, istage, ibuf,
                    &[vk::BufferCopy::default().size(idx_bytes)]);
            });
            gpu.device.destroy_buffer(istage, None);
            gpu.device.free_memory(istage_mem, None);
            if copy_rc.is_err() {
                gpu.device.destroy_buffer(ibuf, None);
                gpu.device.free_memory(imem, None);
                return 4;
            }
            let iaddr = gpu.device.get_buffer_device_address(
                &vk::BufferDeviceAddressInfo::default().buffer(ibuf));
            let tri = vk::AccelerationStructureGeometryTrianglesDataKHR::default()
                .vertex_format(vk::Format::R32G32B32_SFLOAT)
                .vertex_data(vk::DeviceOrHostAddressConstKHR { device_address: vaddr })
                .vertex_stride(12)
                .max_vertex(vertex_count as u32 - 1)
                .index_type(vk::IndexType::UINT32)
                .index_data(vk::DeviceOrHostAddressConstKHR { device_address: iaddr });
            // opaque=0 时标记为非不透明几何：ray_query 会把命中作为 candidate 交给着色器，
            // 这样可以对树叶/植物等按纹理 alpha 做裁剪（WorldGeometry 用 false）。
            let geom_flags = if opaque != 0 { vk::GeometryFlagsKHR::OPAQUE } else { vk::GeometryFlagsKHR::empty() };
            let geom = vk::AccelerationStructureGeometryKHR::default()
                .geometry_type(vk::GeometryTypeKHR::TRIANGLES)
                .flags(geom_flags)
                .geometry(vk::AccelerationStructureGeometryDataKHR { triangles: tri });
            let geoms = [geom];
            let build = vk::AccelerationStructureBuildGeometryInfoKHR::default()
                .ty(vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL)
                .flags(vk::BuildAccelerationStructureFlagsKHR::PREFER_FAST_TRACE)
                .mode(vk::BuildAccelerationStructureModeKHR::BUILD)
                .geometries(&geoms);
            let prim = [(vertex_count / 3) as u32];
            let mut sizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
            loader.get_acceleration_structure_build_sizes(
                vk::AccelerationStructureBuildTypeKHR::DEVICE, &build, &prim, &mut sizes);
            let (ab, am) = match gpu.buffer(sizes.acceleration_structure_size,
                vk::BufferUsageFlags::ACCELERATION_STRUCTURE_STORAGE_KHR
                    | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS,
                vk::MemoryPropertyFlags::DEVICE_LOCAL) {
                Ok(v) => v, Err(_) => return 3,
            };
            let accel = match loader.create_acceleration_structure(
                &vk::AccelerationStructureCreateInfoKHR::default()
                    .buffer(ab).size(sizes.acceleration_structure_size)
                    .ty(vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL), None) {
                Ok(a) => a,
                Err(e) => {
                    gpu.device.destroy_buffer(ab, None);
                    gpu.device.free_memory(am, None);
                    log(&format!("create blas failed: {:?}", e));
                    return 3;
                }
            };
            let scratch_align = gpu.as_scratch_align.max(1);
            let (sb, sm) = match gpu.buffer(sizes.build_scratch_size + scratch_align,
                vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS,
                vk::MemoryPropertyFlags::DEVICE_LOCAL) {
                Ok(v) => v,
                Err(_) => {
                    loader.destroy_acceleration_structure(accel, None);
                    gpu.device.destroy_buffer(ab, None);
                    gpu.device.free_memory(am, None);
                    return 3;
                }
            };
            let scratch_base = gpu.device.get_buffer_device_address(
                &vk::BufferDeviceAddressInfo::default().buffer(sb));
            let scratch = align_up(scratch_base, scratch_align);
            let bi = build.dst_acceleration_structure(accel)
                .scratch_data(vk::DeviceOrHostAddressKHR { device_address: scratch });
            let range = [vk::AccelerationStructureBuildRangeInfoKHR::default()
                .primitive_count(prim[0])];
            let ranges: &[&[vk::AccelerationStructureBuildRangeInfoKHR]] = &[&range];
            let rc = gpu.submit_now(|cb| {
                loader.cmd_build_acceleration_structures(cb, &[bi], ranges);
            });
            gpu.device.destroy_buffer(sb, None);
            gpu.device.free_memory(sm, None);
            gpu.device.destroy_buffer(ibuf, None);
            gpu.device.free_memory(imem, None);
            if rc.is_err() {
                loader.destroy_acceleration_structure(accel, None);
                gpu.device.destroy_buffer(ab, None);
                gpu.device.free_memory(am, None);
                return 4;
            }
            let addr = loader.get_acceleration_structure_device_address(
                &vk::AccelerationStructureDeviceAddressInfoKHR::default()
                    .acceleration_structure(accel));
            accel_note(format!("BLAS id={} 尺寸={} 顶点数={} vaddr=0x{:x} iaddr=0x{:x} asAddr=0x{:x}",
                id, sizes.acceleration_structure_size, vertex_count, vaddr, iaddr, addr));
            gpu.accel_top.insert(id as u32, false);
            if let Some((oa, ob, om, _)) = gpu.accels.remove(&(id as u32)) {
                // 旧 BLAS 可能仍被当前 TLAS 引用：先放进 retired 列表；
                // 等新的 BLAS 建好、TLAS 也重建成功后，由 flushRetired 等待 GPU 空闲再销毁。
                gpu.retired_accels.push((oa, ob, om));
            }
            gpu.accels.insert(id as u32, (accel, ab, am, addr));
            gpu.created += 3;
            0
        },
        None => 5,
    }
}

/// 构建顶层加速结构（TLAS）。
/// 实例缓冲布局：每个实例 13 个 float —— [blasId, 3x4 变换矩阵（行主序）]。
/// 返回 0 表示成功；设备不支持时返回 7。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_buildTlas(
    env: *mut c_void, _this: *mut c_void, id: i32, instance_id: i32, instance_count: i32,
) -> i32 {
    if id <= 0 || instance_id <= 0 || instance_count <= 0 { return 2; }
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => unsafe {
            let loader = match gpu.as_loader.as_ref() { Some(l) => l.clone(), None => return 7 };
            let (_ibuf, _, isize) = match gpu.resources.get(&(instance_id as u32)) {
                Some(r) => (r.0, r.1, r.2),
                None => return 6,
            };
            if (instance_count as u64) * 13 * 4 > isize { return 8; }
            // 把 [blasId, 12 floats] 转成 Vulkan 实例结构；直接在 CPU 上转换后写回同一缓冲。
            let iptr = match gpu.device.map_memory(
                gpu.resources.get(&(instance_id as u32)).map(|r| r.1).unwrap_or(vk::DeviceMemory::null()),
                0, ((instance_count as u64) * 13 * 4) as u64, vk::MemoryMapFlags::empty()) {
                Ok(p) => p as *mut f32,
                Err(_) => return 4,
            };
            let src: Vec<f32> = std::slice::from_raw_parts(iptr, (instance_count as usize) * 13).to_vec();
            let mut insts: Vec<vk::AccelerationStructureInstanceKHR> = Vec::with_capacity(instance_count as usize);
            for i in 0..instance_count as usize {
                let base = i * 13;
                let blas_id = src[base] as u32;
                let entry = match gpu.accels.get(&blas_id) {
                    Some(e) if gpu.accel_top.get(&blas_id).copied() != Some(true) => e,
                    _ => { gpu.device.unmap_memory(gpu.resources.get(&(instance_id as u32)).map(|r| r.1).unwrap_or(vk::DeviceMemory::null())); return 6; }
                };
                let mut m = [0f32; 12];
                for k in 0..12 { m[k] = src[base + 1 + k]; }
                insts.push(vk::AccelerationStructureInstanceKHR {
                    transform: vk::TransformMatrixKHR {
                        matrix: [m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7], m[8], m[9], m[10], m[11]],
                    },
                    instance_custom_index_and_mask: vk::Packed24_8::new(i as u32, 0xFF),
                    instance_shader_binding_table_record_offset_and_flags: vk::Packed24_8::new(0,
                        vk::GeometryInstanceFlagsKHR::TRIANGLE_FACING_CULL_DISABLE.as_raw() as u8),
                    acceleration_structure_reference: vk::AccelerationStructureReferenceKHR {
                        device_handle: entry.3,
                    },
                });
            }
            gpu.device.unmap_memory(gpu.resources.get(&(instance_id as u32)).map(|r| r.1).unwrap_or(vk::DeviceMemory::null()));
            // 实例数组写进一个独立的设备缓冲（必须 SHADER_DEVICE_ADDRESS）
            let bytes = (insts.len() as u64) * std::mem::size_of::<vk::AccelerationStructureInstanceKHR>() as u64;
            let (inst_buf, inst_mem) = match gpu.buffer(bytes,
                // 必须是可从 CPU 写入的内存：之前用 DEVICE_LOCAL 再 map，映射失败被
                // if let 吞掉，实例数组保持全零，TLAS 因此没有任何有效实例。
                vk::BufferUsageFlags::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR
                    | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS,
                vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT) {
                Ok(v) => v, Err(_) => return 3,
            };
            match gpu.device.map_memory(inst_mem, 0, bytes, vk::MemoryMapFlags::empty()) {
                Ok(dst) => {
                    std::ptr::copy_nonoverlapping(insts.as_ptr() as *const u8, dst as *mut u8, bytes as usize);
                    gpu.device.unmap_memory(inst_mem);
                }
                Err(e) => {
                    note_check(&format!("TLAS 实例缓冲映射失败: {:?}", e));
                    gpu.device.destroy_buffer(inst_buf, None);
                    gpu.device.free_memory(inst_mem, None);
                    return 4;
                }
            }
            let dev_addr = gpu.device.get_buffer_device_address(
                &vk::BufferDeviceAddressInfo::default().buffer(inst_buf));
            let geom = vk::AccelerationStructureGeometryKHR::default()
                .geometry_type(vk::GeometryTypeKHR::INSTANCES)
                .flags(vk::GeometryFlagsKHR::OPAQUE)
                .geometry(vk::AccelerationStructureGeometryDataKHR {
                    instances: vk::AccelerationStructureGeometryInstancesDataKHR::default()
                        .array_of_pointers(false)
                        .data(vk::DeviceOrHostAddressConstKHR { device_address: dev_addr }),
                });
            let geoms = [geom];
            let build = vk::AccelerationStructureBuildGeometryInfoKHR::default()
                .ty(vk::AccelerationStructureTypeKHR::TOP_LEVEL)
                .flags(vk::BuildAccelerationStructureFlagsKHR::PREFER_FAST_TRACE)
                .mode(vk::BuildAccelerationStructureModeKHR::BUILD)
                .geometries(&geoms);
            let prim = [instance_count as u32];
            let mut sizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
            loader.get_acceleration_structure_build_sizes(
                vk::AccelerationStructureBuildTypeKHR::DEVICE, &build, &prim, &mut sizes);
            let (ab, am) = match gpu.buffer(sizes.acceleration_structure_size,
                vk::BufferUsageFlags::ACCELERATION_STRUCTURE_STORAGE_KHR
                    | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS,
                vk::MemoryPropertyFlags::DEVICE_LOCAL) {
                Ok(v) => v, Err(_) => return 3,
            };
            let accel = match loader.create_acceleration_structure(
                &vk::AccelerationStructureCreateInfoKHR::default()
                    .buffer(ab).size(sizes.acceleration_structure_size)
                    .ty(vk::AccelerationStructureTypeKHR::TOP_LEVEL), None) {
                Ok(a) => a,
                Err(_) => {
                    gpu.device.destroy_buffer(ab, None); gpu.device.free_memory(am, None);
                    return 3;
                }
            };
            let scratch_align = gpu.as_scratch_align.max(1);
            let (sb, sm) = match gpu.buffer(sizes.build_scratch_size + scratch_align,
                vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS,
                vk::MemoryPropertyFlags::DEVICE_LOCAL) {
                Ok(v) => v,
                Err(_) => {
                    loader.destroy_acceleration_structure(accel, None);
                    gpu.device.destroy_buffer(ab, None); gpu.device.free_memory(am, None);
                    return 3;
                }
            };
            let scratch_base = gpu.device.get_buffer_device_address(
                &vk::BufferDeviceAddressInfo::default().buffer(sb));
            let scratch = align_up(scratch_base, scratch_align);
            let bi = build.dst_acceleration_structure(accel)
                .scratch_data(vk::DeviceOrHostAddressKHR { device_address: scratch });
            let range = [vk::AccelerationStructureBuildRangeInfoKHR::default().primitive_count(prim[0])];
            let ranges: &[&[vk::AccelerationStructureBuildRangeInfoKHR]] = &[&range];
            let rc = gpu.submit_now(|cb| {
                loader.cmd_build_acceleration_structures(cb, &[bi], ranges);
            });
            gpu.device.destroy_buffer(sb, None); gpu.device.free_memory(sm, None);
            gpu.device.destroy_buffer(inst_buf, None); gpu.device.free_memory(inst_mem, None);
            if rc.is_err() {
                loader.destroy_acceleration_structure(accel, None);
                gpu.device.destroy_buffer(ab, None); gpu.device.free_memory(am, None);
                return 4;
            }
            let addr = loader.get_acceleration_structure_device_address(
                &vk::AccelerationStructureDeviceAddressInfoKHR::default().acceleration_structure(accel));
            if let Some((oa, ob, om, _)) = gpu.accels.remove(&(id as u32)) {
                loader.destroy_acceleration_structure(oa, None);
                gpu.device.destroy_buffer(ob, None); gpu.device.free_memory(om, None);
                gpu.destroyed += 3;
            }
            {
                let prev = ACCEL_DEBUG.lock().map(|s| s.clone()).unwrap_or_default();
                accel_note(format!("{} | TLAS id={} 尺寸={} 实例={} 数据地址=0x{:x} asAddr=0x{:x}",
                    prev, id, sizes.acceleration_structure_size, instance_count, dev_addr, addr));
            }
            gpu.accels.insert(id as u32, (accel, ab, am, addr));
            gpu.accel_top.insert(id as u32, true);
            // 如果这个 id 正被绑定，重建后要立刻把新句柄写回描述符
            if gpu.bound_accel == id as u32 && gpu.cap > 0 {
                let n = gpu.cap;
                let _ = gpu.rewrite_all_slots(n);
            }
            gpu.created += 3;
            let _ = env;
            0
        },
        None => 5,
    }
}

/// 把加速结构绑到 binding 2。返回 0 表示成功。
#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_bindAccel(
    _env: *mut c_void, _this: *mut c_void, id: i32,
) -> i32 {
    let mut g = GPU.lock().unwrap();
    match g.0.as_mut() {
        Some(gpu) => {
            if id != 0 && !gpu.accels.contains_key(&(id as u32)) { return 6; }
            gpu.bound_accel = id.max(0) as u32;
            // 必须立即重写描述符：重建加速结构会销毁旧句柄，
            // 描述符如果还指向旧句柄，着色器拿到的是已销毁对象，射线全部落空。
            if gpu.cap > 0 {
                let n = gpu.cap;
                let _ = unsafe { gpu.rewrite_all_slots(n) };
            }
            0
        }
        None => 5,
    }
}

#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_liveHandles(
    _env: *mut c_void, _this: *mut c_void,
) -> i64 {
    let guard = GPU.lock().unwrap();
    match guard.0.as_ref() {
        Some(g) => g.live_handles() as i64,
        None => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_actrt_NativeBridge_passCount(_env: *mut c_void, _this: *mut c_void) -> i32 {
    let g = GPU.lock().unwrap();
    g.0.as_ref().map(|gpu| gpu.pipelines.len() as i32).unwrap_or(0)
}
