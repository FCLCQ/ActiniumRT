//! ActiniumRT 模组使用的最小 Vulkan ray-query 阴影渲染器。

use ash::vk;
use std::ffi::{c_char, CStr};

pub struct Rt {
    /// 在整个实例生命周期内持有 Vulkan loader。
    #[allow(dead_code)]
    pub entry: ash::Entry,
    pub instance: ash::Instance,
    pub device: ash::Device,
    pub phys: vk::PhysicalDevice,
    pub queue: vk::Queue,
    pub cmd_pool: vk::CommandPool,
    pub as_loader: ash::khr::acceleration_structure::Device,
    pub desc_layout: vk::DescriptorSetLayout,
    pub desc_pool: vk::DescriptorPool,
    pub desc_set: vk::DescriptorSet,
    pub pipe_layout: vk::PipelineLayout,
    pub pipeline: vk::Pipeline,
    pub shader: vk::ShaderModule,
    pub tlas: vk::AccelerationStructureKHR,
    pub tlas_buffer: vk::Buffer,
    pub tlas_mem: vk::DeviceMemory,
    pub instance_buffer: vk::Buffer,
    pub instance_mem: vk::DeviceMemory,
    pub blas: vk::AccelerationStructureKHR,
    pub blas_buffer: vk::Buffer,
    pub blas_mem: vk::DeviceMemory,
    pub vertex_buffer: vk::Buffer,
    pub vertex_mem: vk::DeviceMemory,
    pub index_buffer: vk::Buffer,
    pub index_mem: vk::DeviceMemory,
    pub blas2: vk::AccelerationStructureKHR,
    pub blas2_buffer: vk::Buffer,
    pub blas2_mem: vk::DeviceMemory,
    pub vertex_buffer2: vk::Buffer,
    pub vertex_mem2: vk::DeviceMemory,
    pub index_buffer2: vk::Buffer,
    pub index_mem2: vk::DeviceMemory,
    pub idx_count2: usize,
    pub blas3: vk::AccelerationStructureKHR,
    pub blas3_buffer: vk::Buffer,
    pub blas3_mem: vk::DeviceMemory,
    pub vertex_buffer3: vk::Buffer,
    pub vertex_mem3: vk::DeviceMemory,
    pub index_buffer3: vk::Buffer,
    pub index_mem3: vk::DeviceMemory,
    pub idx_count3: usize,
    pub blas4: vk::AccelerationStructureKHR,
    pub blas4_buffer: vk::Buffer,
    pub blas4_mem: vk::DeviceMemory,
    pub vertex_buffer4: vk::Buffer,
    pub vertex_mem4: vk::DeviceMemory,
    pub index_buffer4: vk::Buffer,
    pub index_mem4: vk::DeviceMemory,
    pub idx_count4: usize,
    pub static_rev: u64,
    pub dyn_hash: u64,
    pub shadow_hash: u64,
    pub desc_dirty: bool,
    pub frame_counter: u32,
    pub last_stats: (u32, u32),
    pub readback_logs: i32,
    pub perf_frames: u32,
    pub perf_dispatch_ns: u64,
    pub perf_readback_ns: u64,
    pub vtx_count: usize,
    pub idx_count: usize,
    pub depth_buffer: vk::Buffer,
    pub depth_mem: vk::DeviceMemory,
    pub depth_cap: usize,
    pub out_buffer: vk::Buffer,
    pub out_mem: vk::DeviceMemory,
    pub out_cap: usize,
    pub read_buffer: vk::Buffer,
    pub read_mem: vk::DeviceMemory,
    pub read_cap: usize,
    pub history_buffer: vk::Buffer,
    pub history_mem: vk::DeviceMemory,
    pub history_cap: usize,
    pub prev_vp: vk::Buffer,
    pub prev_vp_mem: vk::DeviceMemory,
    pub cam_valid: bool,
    pub render_frame: u32,
    pub light_buffer: vk::Buffer,
    pub light_mem: vk::DeviceMemory,
    pub light_px_cap: usize,
    pub vp_cur_buffer: vk::Buffer,
    pub vp_cur_mem: vk::DeviceMemory,
    pub light_out_buffer: vk::Buffer,
    pub light_out_mem: vk::DeviceMemory,
    pub light_read_buffer: vk::Buffer,
    pub light_read_mem: vk::DeviceMemory,
    pub light_grid_buffer: vk::Buffer,
    pub light_grid_mem: vk::DeviceMemory,
    pub light_grid_cap: usize,
    /// binding 12 在没有网格时绑定的零缓冲：头部 valid=0，着色器据此不门控。
    pub grid_sentinel: vk::Buffer,
    pub grid_sentinel_mem: vk::DeviceMemory,
}

type PfnGipa = unsafe extern "system" fn(vk::Instance, *const c_char) -> Option<unsafe extern "system" fn()>;

unsafe fn system_entry() -> Result<ash::Entry, String> {
    let h = crate::platform::open_vulkan()
        .ok_or_else(|| format!("无法加载 {}", crate::platform::VULKAN_LIB))?;
    let f = crate::platform::symbol(h, "vkGetInstanceProcAddr")
        .ok_or("找不到 vkGetInstanceProcAddr")?;
    let gipa: PfnGipa = std::mem::transmute(f);
    Ok(ash::Entry::from_static_fn(ash::StaticFn { get_instance_proc_addr: gipa }))
}

fn mem_props(inst: &ash::Instance, phys: vk::PhysicalDevice) -> vk::PhysicalDeviceMemoryProperties {
    unsafe { inst.get_physical_device_memory_properties(phys) }
}

fn find_mem(props: &vk::PhysicalDeviceMemoryProperties, bits: u32, flags: vk::MemoryPropertyFlags) -> u32 {
    for i in 0..props.memory_type_count {
        if bits & (1 << i) != 0 && props.memory_types[i as usize].property_flags.contains(flags) {
            return i;
        }
    }
    0
}

impl Rt {
    pub unsafe fn new() -> Result<Rt, String> {
        let entry = system_entry()?;

        // 不设版本门槛：取 loader 实际支持的版本（上限 1.3）。设备能力只由四个扩展与
        // 三个特性决定，实例版本低不代表不能用光追扩展。
        let loader = entry.try_enumerate_instance_version().ok().flatten()
            .unwrap_or(vk::API_VERSION_1_0);
        let api = std::cmp::min(loader, vk::API_VERSION_1_3);
        let app = vk::ApplicationInfo::default()
            .application_name(CStr::from_bytes_with_nul(b"actrt\0").unwrap())
            .api_version(api);
        let inst_exts = [ash::khr::get_physical_device_properties2::NAME.as_ptr()];
        let instance = entry.create_instance(&vk::InstanceCreateInfo::default()
            .application_info(&app)
            .enabled_extension_names(&inst_exts), None)
            .map_err(|e| format!("instance {:?}", e))?;

        let physs = instance.enumerate_physical_devices().map_err(|e| format!("phys {:?}", e))?;
        let phys = *physs.first().ok_or("no device")?;
        let qprops = instance.get_physical_device_queue_family_properties(phys);
        // 没有计算队列就明确失败：回退到队列族 0 可能选到不支持计算能力的族，之后的
        // 命令池与 dispatch 都会在未定义行为上运行。
        let qfam = qprops.iter().position(|q| q.queue_flags.contains(vk::QueueFlags::COMPUTE))
            .ok_or("设备没有计算队列")? as u32;

        let dev_exts = [
            ash::khr::acceleration_structure::NAME.as_ptr(),
            ash::khr::ray_query::NAME.as_ptr(),
            ash::khr::buffer_device_address::NAME.as_ptr(),
            ash::khr::deferred_host_operations::NAME.as_ptr(),
        ];
        // 判据只有扩展与特性：先查三个特性是否为 true，缺哪个就明确报哪个。
        let props2 = ash::khr::get_physical_device_properties2::Instance::new(&entry, &instance);
        {
            let mut q_bda = vk::PhysicalDeviceBufferDeviceAddressFeatures::default();
            let mut q_as = vk::PhysicalDeviceAccelerationStructureFeaturesKHR::default();
            let mut q_rq = vk::PhysicalDeviceRayQueryFeaturesKHR::default();
            let mut query = vk::PhysicalDeviceFeatures2::default()
                .push_next(&mut q_bda).push_next(&mut q_as).push_next(&mut q_rq);
            props2.get_physical_device_features2(phys, &mut query);
            let mut missing: Vec<&str> = Vec::new();
            if q_bda.buffer_device_address != vk::TRUE { missing.push("bufferDeviceAddress"); }
            if q_as.acceleration_structure != vk::TRUE { missing.push("accelerationStructure"); }
            if q_rq.ray_query != vk::TRUE { missing.push("rayQuery"); }
            if !missing.is_empty() {
                return Err(format!("缺少特性: {}", missing.join(", ")));
            }
        }
        let mut bda = vk::PhysicalDeviceBufferDeviceAddressFeatures::default().buffer_device_address(true);
        let mut asf = vk::PhysicalDeviceAccelerationStructureFeaturesKHR::default().acceleration_structure(true);
        let mut rq = vk::PhysicalDeviceRayQueryFeaturesKHR::default().ray_query(true);
        let mut f2 = vk::PhysicalDeviceFeatures2::default()
            .push_next(&mut bda).push_next(&mut asf).push_next(&mut rq);
        let qprio = [1.0f32];
        let qci = [vk::DeviceQueueCreateInfo::default().queue_family_index(qfam).queue_priorities(&qprio)];
        let device = instance.create_device(phys, &vk::DeviceCreateInfo::default()
            .queue_create_infos(&qci)
            .enabled_extension_names(&dev_exts)
            .push_next(&mut f2), None)
            .map_err(|e| format!("device {:?}", e))?;
        let queue = device.get_device_queue(qfam, 0);

        let cmd_pool = device.create_command_pool(&vk::CommandPoolCreateInfo::default()
            .queue_family_index(qfam).flags(vk::CommandPoolCreateFlags::RESET_COMMAND_BUFFER), None)
            .map_err(|e| format!("pool {:?}", e))?;

        let as_loader = ash::khr::acceleration_structure::Device::new(&instance, &device);

        Ok(Rt {
            entry, instance, device, phys, queue, cmd_pool, as_loader,
            desc_layout: vk::DescriptorSetLayout::null(), desc_pool: vk::DescriptorPool::null(),
            desc_set: vk::DescriptorSet::null(), pipe_layout: vk::PipelineLayout::null(),
            pipeline: vk::Pipeline::null(), shader: vk::ShaderModule::null(),
            tlas: vk::AccelerationStructureKHR::null(), tlas_buffer: vk::Buffer::null(), tlas_mem: vk::DeviceMemory::null(),
            instance_buffer: vk::Buffer::null(), instance_mem: vk::DeviceMemory::null(),
            blas: vk::AccelerationStructureKHR::null(), blas_buffer: vk::Buffer::null(), blas_mem: vk::DeviceMemory::null(),
            vertex_buffer: vk::Buffer::null(), vertex_mem: vk::DeviceMemory::null(),
            index_buffer: vk::Buffer::null(), index_mem: vk::DeviceMemory::null(),
            blas2: vk::AccelerationStructureKHR::null(), blas2_buffer: vk::Buffer::null(), blas2_mem: vk::DeviceMemory::null(),
            vertex_buffer2: vk::Buffer::null(), vertex_mem2: vk::DeviceMemory::null(),
            index_buffer2: vk::Buffer::null(), index_mem2: vk::DeviceMemory::null(), idx_count2: 0,
            blas3: vk::AccelerationStructureKHR::null(), blas3_buffer: vk::Buffer::null(), blas3_mem: vk::DeviceMemory::null(),
            vertex_buffer3: vk::Buffer::null(), vertex_mem3: vk::DeviceMemory::null(),
            index_buffer3: vk::Buffer::null(), index_mem3: vk::DeviceMemory::null(), idx_count3: 0,
            blas4: vk::AccelerationStructureKHR::null(), blas4_buffer: vk::Buffer::null(), blas4_mem: vk::DeviceMemory::null(),
            vertex_buffer4: vk::Buffer::null(), vertex_mem4: vk::DeviceMemory::null(),
            index_buffer4: vk::Buffer::null(), index_mem4: vk::DeviceMemory::null(), idx_count4: 0,
            static_rev: 0, dyn_hash: 0, shadow_hash: 0,
            desc_dirty: true, frame_counter: 0, last_stats: (0, 0), readback_logs: 0,
            perf_frames: 0, perf_dispatch_ns: 0, perf_readback_ns: 0, vtx_count: 0, idx_count: 0,
            depth_buffer: vk::Buffer::null(), depth_mem: vk::DeviceMemory::null(), depth_cap: 0,
            out_buffer: vk::Buffer::null(), out_mem: vk::DeviceMemory::null(), out_cap: 0,
            read_buffer: vk::Buffer::null(), read_mem: vk::DeviceMemory::null(), read_cap: 0,
            history_buffer: vk::Buffer::null(), history_mem: vk::DeviceMemory::null(), history_cap: 0,
            prev_vp: vk::Buffer::null(), prev_vp_mem: vk::DeviceMemory::null(),
            light_buffer: vk::Buffer::null(), light_mem: vk::DeviceMemory::null(), light_px_cap: 0,
            vp_cur_buffer: vk::Buffer::null(), vp_cur_mem: vk::DeviceMemory::null(),
            light_out_buffer: vk::Buffer::null(), light_out_mem: vk::DeviceMemory::null(),
            light_read_buffer: vk::Buffer::null(), light_read_mem: vk::DeviceMemory::null(),
            light_grid_buffer: vk::Buffer::null(), light_grid_mem: vk::DeviceMemory::null(),
            light_grid_cap: 0,
            grid_sentinel: vk::Buffer::null(), grid_sentinel_mem: vk::DeviceMemory::null(),
            cam_valid: false, render_frame: 0,
        })
    }
}

impl Rt {
    unsafe fn one_shot<F: FnOnce(vk::CommandBuffer)>(&self, f: F) -> Result<(), String> {
        let cb = self.device.allocate_command_buffers(&vk::CommandBufferAllocateInfo::default()
            .command_pool(self.cmd_pool).level(vk::CommandBufferLevel::PRIMARY).command_buffer_count(1))
            .map_err(|e| format!("alloc cb {:?}", e))?[0];
        self.device.begin_command_buffer(cb, &vk::CommandBufferBeginInfo::default().flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT))
            .map_err(|e| format!("begin cb {:?}", e))?;
        f(cb);
        self.device.end_command_buffer(cb).map_err(|e| format!("end cb {:?}", e))?;
        let cbs = [cb];
        let submit = vk::SubmitInfo::default().command_buffers(&cbs);
        self.device.queue_submit(self.queue, &[submit], vk::Fence::null()).map_err(|e| format!("submit {:?}", e))?;
        self.device.device_wait_idle().map_err(|e| format!("wait {:?}", e))?;
        self.device.free_command_buffers(self.cmd_pool, &cbs);
        Ok(())
    }

    unsafe fn create_host_buffer(&self, size: u64, usage: vk::BufferUsageFlags) -> Result<(vk::Buffer, vk::DeviceMemory), String> {
        let buf = self.device.create_buffer(&vk::BufferCreateInfo::default().size(size.max(4)).usage(usage)
            .sharing_mode(vk::SharingMode::EXCLUSIVE), None).map_err(|e| format!("buf {:?}", e))?;
        let req = self.device.get_buffer_memory_requirements(buf);
        let props = mem_props(&self.instance, self.phys);
        let mt = find_mem(&props, req.memory_type_bits,
            vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT);
        let mem = self.device.allocate_memory(&vk::MemoryAllocateInfo::default()
            .allocation_size(req.size).memory_type_index(mt), None).map_err(|e| format!("mem {:?}", e))?;
        self.device.bind_buffer_memory(buf, mem, 0).map_err(|e| format!("bind {:?}", e))?;
        Ok((buf, mem))
    }

    unsafe fn create_dev_buffer(&self, size: u64, usage: vk::BufferUsageFlags) -> Result<(vk::Buffer, vk::DeviceMemory), String> {
        let buf = self.device.create_buffer(&vk::BufferCreateInfo::default().size(size.max(8)).usage(usage)
            .sharing_mode(vk::SharingMode::EXCLUSIVE), None).map_err(|e| format!("dbuf {:?}", e))?;
        let req = self.device.get_buffer_memory_requirements(buf);
        let props = mem_props(&self.instance, self.phys);
        let mt = find_mem(&props, req.memory_type_bits, vk::MemoryPropertyFlags::DEVICE_LOCAL);
        let mem = self.device.allocate_memory(&vk::MemoryAllocateInfo::default()
            .allocation_size(req.size).memory_type_index(mt), None).map_err(|e| format!("dmem {:?}", e))?;
        self.device.bind_buffer_memory(buf, mem, 0).map_err(|e| format!("dbind {:?}", e))?;
        Ok((buf, mem))
    }

    unsafe fn upload(&self, buf: vk::Buffer, data: &[u8]) {
        let (st, stm) = self.create_host_buffer(data.len() as u64, vk::BufferUsageFlags::TRANSFER_SRC).unwrap();
        let ptr = self.device.map_memory(stm, 0, data.len() as u64, vk::MemoryMapFlags::empty()).unwrap();
        std::ptr::copy_nonoverlapping(data.as_ptr(), ptr as *mut u8, data.len());
        self.device.unmap_memory(stm);
        let _ = self.one_shot(|cb| {
            let region = vk::BufferCopy::default().size(data.len() as u64);
            self.device.cmd_copy_buffer(cb, st, buf, &[region]);
        });
        self.device.destroy_buffer(st, None);
        self.device.free_memory(stm, None);
    }

    unsafe fn destroy_slot(&mut self, slot: u8) {
        let (blas, bb, bm, vb, vm, ib, im) = match slot {
            0 => (self.blas, self.blas_buffer, self.blas_mem, self.vertex_buffer, self.vertex_mem, self.index_buffer, self.index_mem),
            1 => (self.blas2, self.blas2_buffer, self.blas2_mem, self.vertex_buffer2, self.vertex_mem2, self.index_buffer2, self.index_mem2),
            2 => (self.blas3, self.blas3_buffer, self.blas3_mem, self.vertex_buffer3, self.vertex_mem3, self.index_buffer3, self.index_mem3),
            _ => (self.blas4, self.blas4_buffer, self.blas4_mem, self.vertex_buffer4, self.vertex_mem4, self.index_buffer4, self.index_mem4),
        };
        if blas != vk::AccelerationStructureKHR::null() { self.as_loader.destroy_acceleration_structure(blas, None); }
        for (b, m) in [(bb, bm), (vb, vm), (ib, im)] {
            if b != vk::Buffer::null() { self.device.destroy_buffer(b, None); }
            if m != vk::DeviceMemory::null() { self.device.free_memory(m, None); }
        }
        match slot {
            0 => {
                self.blas = vk::AccelerationStructureKHR::null();
                self.blas_buffer = vk::Buffer::null(); self.blas_mem = vk::DeviceMemory::null();
                self.vertex_buffer = vk::Buffer::null(); self.vertex_mem = vk::DeviceMemory::null();
                self.index_buffer = vk::Buffer::null(); self.index_mem = vk::DeviceMemory::null();
            }
            1 => {
                self.blas2 = vk::AccelerationStructureKHR::null();
                self.blas2_buffer = vk::Buffer::null(); self.blas2_mem = vk::DeviceMemory::null();
                self.vertex_buffer2 = vk::Buffer::null(); self.vertex_mem2 = vk::DeviceMemory::null();
                self.index_buffer2 = vk::Buffer::null(); self.index_mem2 = vk::DeviceMemory::null();
            }
            2 => {
                self.blas3 = vk::AccelerationStructureKHR::null();
                self.blas3_buffer = vk::Buffer::null(); self.blas3_mem = vk::DeviceMemory::null();
                self.vertex_buffer3 = vk::Buffer::null(); self.vertex_mem3 = vk::DeviceMemory::null();
                self.index_buffer3 = vk::Buffer::null(); self.index_mem3 = vk::DeviceMemory::null();
            }
            _ => {
                self.blas4 = vk::AccelerationStructureKHR::null();
                self.blas4_buffer = vk::Buffer::null(); self.blas4_mem = vk::DeviceMemory::null();
                self.vertex_buffer4 = vk::Buffer::null(); self.vertex_mem4 = vk::DeviceMemory::null();
                self.index_buffer4 = vk::Buffer::null(); self.index_mem4 = vk::DeviceMemory::null();
            }
        }
    }

    /// 从三角形序列构建一个 BLAS，索引按顺序生成。
    unsafe fn blas_from_verts(&mut self, verts: &[f32], slot: u8) -> Result<vk::AccelerationStructureKHR, String> {
        let vtx_count = verts.len() / 3;
        let indices: Vec<u32> = (0..vtx_count as u32).collect();
        let vbytes: &[u8] = std::slice::from_raw_parts(verts.as_ptr() as *const u8, verts.len() * 4);
        let ibytes: &[u8] = std::slice::from_raw_parts(indices.as_ptr() as *const u8, indices.len() * 4);

        let (vb, vm) = self.create_dev_buffer(vbytes.len() as u64,
            vk::BufferUsageFlags::VERTEX_BUFFER | vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS | vk::BufferUsageFlags::TRANSFER_DST)?;
        let (ib, im) = self.create_dev_buffer(ibytes.len() as u64,
            vk::BufferUsageFlags::INDEX_BUFFER | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS | vk::BufferUsageFlags::TRANSFER_DST)?;
        self.upload(vb, vbytes);
        self.upload(ib, ibytes);

        let vaddr = self.device.get_buffer_device_address(&vk::BufferDeviceAddressInfo::default().buffer(vb));
        let iaddr = self.device.get_buffer_device_address(&vk::BufferDeviceAddressInfo::default().buffer(ib));
        let geometry = vk::AccelerationStructureGeometryKHR::default()
            .geometry_type(vk::GeometryTypeKHR::TRIANGLES)
            .flags(vk::GeometryFlagsKHR::OPAQUE)
            .geometry(vk::AccelerationStructureGeometryDataKHR {
                triangles: vk::AccelerationStructureGeometryTrianglesDataKHR::default()
                    .vertex_format(vk::Format::R32G32B32_SFLOAT)
                    .vertex_data(vk::DeviceOrHostAddressConstKHR { device_address: vaddr })
                    .vertex_stride(12)
                    .max_vertex(vtx_count as u32 - 1)
                    .index_type(vk::IndexType::UINT32)
                    .index_data(vk::DeviceOrHostAddressConstKHR { device_address: iaddr }),
            });
        let geoms = [geometry];
        let build_info = vk::AccelerationStructureBuildGeometryInfoKHR::default()
            .ty(vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL)
            .flags(vk::BuildAccelerationStructureFlagsKHR::PREFER_FAST_TRACE)
            .mode(vk::BuildAccelerationStructureModeKHR::BUILD)
            .geometries(&geoms);
        let prim_counts = [(indices.len() / 3) as u32];
        let mut sizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
        self.as_loader.get_acceleration_structure_build_sizes(
            vk::AccelerationStructureBuildTypeKHR::DEVICE, &build_info, &prim_counts, &mut sizes);
        let (bb, bm) = self.create_dev_buffer(sizes.acceleration_structure_size,
            vk::BufferUsageFlags::ACCELERATION_STRUCTURE_STORAGE_KHR | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS)?;
        let blas = self.as_loader.create_acceleration_structure(&vk::AccelerationStructureCreateInfoKHR::default()
            .buffer(bb).size(sizes.acceleration_structure_size)
            .ty(vk::AccelerationStructureTypeKHR::BOTTOM_LEVEL), None)
            .map_err(|e| format!("create blas {:?}", e))?;
        let (sb, sm) = self.create_dev_buffer(sizes.build_scratch_size,
            vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS)?;
        let scratch = self.device.get_buffer_device_address(&vk::BufferDeviceAddressInfo::default().buffer(sb));
        let bi = build_info.dst_acceleration_structure(blas)
            .scratch_data(vk::DeviceOrHostAddressKHR { device_address: scratch });
        let range = [vk::AccelerationStructureBuildRangeInfoKHR::default().primitive_count(prim_counts[0])];
        let ranges: &[&[vk::AccelerationStructureBuildRangeInfoKHR]] = &[&range];
        self.one_shot(|cb| { self.as_loader.cmd_build_acceleration_structures(cb, &[bi], ranges); })?;
        self.device.destroy_buffer(sb, None); self.device.free_memory(sm, None);

        match slot {
            0 => {
                self.vertex_buffer = vb; self.vertex_mem = vm;
                self.index_buffer = ib; self.index_mem = im;
                self.blas = blas; self.blas_buffer = bb; self.blas_mem = bm;
                self.vtx_count = vtx_count; self.idx_count = indices.len();
            }
            1 => {
                self.vertex_buffer2 = vb; self.vertex_mem2 = vm;
                self.index_buffer2 = ib; self.index_mem2 = im;
                self.blas2 = blas; self.blas2_buffer = bb; self.blas2_mem = bm;
                self.idx_count2 = indices.len();
            }
            2 => {
                self.vertex_buffer3 = vb; self.vertex_mem3 = vm;
                self.index_buffer3 = ib; self.index_mem3 = im;
                self.blas3 = blas; self.blas3_buffer = bb; self.blas3_mem = bm;
                self.idx_count3 = indices.len();
            }
            _ => {
                self.vertex_buffer4 = vb; self.vertex_mem4 = vm;
                self.index_buffer4 = ib; self.index_mem4 = im;
                self.blas4 = blas; self.blas4_buffer = bb; self.blas4_mem = bm;
                self.idx_count4 = indices.len();
            }
        }
        Ok(blas)
    }

    /// 用当前 BLAS 集合重建 TLAS，元组含义为 (blas, mask, custom_index)。
    unsafe fn build_tlas(&mut self, insts: &[(vk::AccelerationStructureKHR, u8, u32)]) -> Result<(), String> {
        if insts.is_empty() { return Err("empty instance list".into()); }
        if self.tlas != vk::AccelerationStructureKHR::null() {
            self.as_loader.destroy_acceleration_structure(self.tlas, None);
        }
        for (b, m) in [(self.tlas_buffer, self.tlas_mem), (self.instance_buffer, self.instance_mem)] {
            if b != vk::Buffer::null() { self.device.destroy_buffer(b, None); }
            if m != vk::DeviceMemory::null() { self.device.free_memory(m, None); }
        }
        self.tlas = vk::AccelerationStructureKHR::null();

        let mut instances: Vec<vk::AccelerationStructureInstanceKHR> = Vec::new();
        for (blas, mask, ci) in insts {
            let addr = self.as_loader.get_acceleration_structure_device_address(
                &vk::AccelerationStructureDeviceAddressInfoKHR::default().acceleration_structure(*blas));
            let mut inst: vk::AccelerationStructureInstanceKHR = unsafe { std::mem::zeroed() };
            inst.transform.matrix = [1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0];
            inst.instance_custom_index_and_mask = vk::Packed24_8::new(*ci, *mask);
            inst.instance_shader_binding_table_record_offset_and_flags = vk::Packed24_8::new(0, 0);
            inst.acceleration_structure_reference = vk::AccelerationStructureReferenceKHR { device_handle: addr };
            instances.push(inst);
        }
        let inst_count = instances.len() as u32;
        let inst_bytes: &[u8] = std::slice::from_raw_parts(instances.as_ptr() as *const u8,
            instances.len() * std::mem::size_of::<vk::AccelerationStructureInstanceKHR>());
        let (ibuf, imem) = self.create_dev_buffer(inst_bytes.len() as u64,
            vk::BufferUsageFlags::ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS)?;
        self.upload(ibuf, inst_bytes);
        self.instance_buffer = ibuf; self.instance_mem = imem;

        let iaddr2 = self.device.get_buffer_device_address(&vk::BufferDeviceAddressInfo::default().buffer(ibuf));
        let tgeom = vk::AccelerationStructureGeometryKHR::default()
            .geometry_type(vk::GeometryTypeKHR::INSTANCES)
            .flags(vk::GeometryFlagsKHR::OPAQUE)
            .geometry(vk::AccelerationStructureGeometryDataKHR {
                instances: vk::AccelerationStructureGeometryInstancesDataKHR::default()
                    .array_of_pointers(false)
                    .data(vk::DeviceOrHostAddressConstKHR { device_address: iaddr2 }),
            });
        let tgeoms = [tgeom];
        let tbuild = vk::AccelerationStructureBuildGeometryInfoKHR::default()
            .ty(vk::AccelerationStructureTypeKHR::TOP_LEVEL)
            .flags(vk::BuildAccelerationStructureFlagsKHR::PREFER_FAST_TRACE)
            .mode(vk::BuildAccelerationStructureModeKHR::BUILD)
            .geometries(&tgeoms);
        let tcounts = [inst_count];
        let mut tsizes = vk::AccelerationStructureBuildSizesInfoKHR::default();
        self.as_loader.get_acceleration_structure_build_sizes(
            vk::AccelerationStructureBuildTypeKHR::DEVICE, &tbuild, &tcounts, &mut tsizes);
        let (tb, tm) = self.create_dev_buffer(tsizes.acceleration_structure_size,
            vk::BufferUsageFlags::ACCELERATION_STRUCTURE_STORAGE_KHR | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS)?;
        let tlas = self.as_loader.create_acceleration_structure(&vk::AccelerationStructureCreateInfoKHR::default()
            .buffer(tb).size(tsizes.acceleration_structure_size).ty(vk::AccelerationStructureTypeKHR::TOP_LEVEL), None)
            .map_err(|e| format!("create tlas {:?}", e))?;
        let (tsb, tsm) = self.create_dev_buffer(tsizes.build_scratch_size,
            vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::SHADER_DEVICE_ADDRESS)?;
        let tscratch = self.device.get_buffer_device_address(&vk::BufferDeviceAddressInfo::default().buffer(tsb));
        let ti = tbuild.dst_acceleration_structure(tlas)
            .scratch_data(vk::DeviceOrHostAddressKHR { device_address: tscratch });
        let trange = [vk::AccelerationStructureBuildRangeInfoKHR::default().primitive_count(inst_count)];
        let tranges: &[&[vk::AccelerationStructureBuildRangeInfoKHR]] = &[&trange];
        self.one_shot(|cb| { self.as_loader.cmd_build_acceleration_structures(cb, &[ti], tranges); })?;
        self.device.destroy_buffer(tsb, None); self.device.free_memory(tsm, None);
        self.tlas = tlas; self.tlas_buffer = tb; self.tlas_mem = tm;
        Ok(())
    }

    /// 三角形序列路径，静态（方块）与动态（实体）BLAS 分开管理。
    /// 槽位：0 = 静态不透明，1 = 静态半透明，2 = 动态不透明，3 = 只进阴影层的玩家身体（掩码 0x04）。
    pub unsafe fn build_scene_tris(&mut self, static_v: &[f32], static_t: &[f32], dyn_v: &[f32], shadow_v: &[f32], static_rev: u32) -> Result<(), String> {
        if static_v.len() < 9 || static_v.len() % 3 != 0 { return Err("invalid triangle soup".into()); }
        // 静态几何由 Java 侧持有，修订计数也由 Java 维护：Java 每次重建方块序列
        // 时都会递增该计数。每帧在 Rust 里扫描上百万个浮点数速度更慢，
        // 可靠性也明显更差。
        let mut dh: u64 = 1469598103934665603;
        for v in dyn_v { dh = (dh ^ (*v).to_bits() as u64).wrapping_mul(1099511628211); }
        let mut shd: u64 = 1469598103934665603;
        for v in shadow_v { shd = (shd ^ (*v).to_bits() as u64).wrapping_mul(1099511628211); }

        let static_changed = static_rev as u64 != self.static_rev || self.blas == vk::AccelerationStructureKHR::null();
        let dyn_changed = (dh != self.dyn_hash && !dyn_v.is_empty())
            || (dyn_v.len() >= 9 && self.blas3 == vk::AccelerationStructureKHR::null())
            || (dyn_v.is_empty() && self.blas3 != vk::AccelerationStructureKHR::null() && dh != self.dyn_hash);
        let shadow_changed = (shd != self.shadow_hash && !shadow_v.is_empty())
            || (shadow_v.len() >= 9 && self.blas4 == vk::AccelerationStructureKHR::null())
            || (shadow_v.is_empty() && self.blas4 != vk::AccelerationStructureKHR::null() && shd != self.shadow_hash);
        if !static_changed && !dyn_changed && !shadow_changed { return Ok(()); }

        // 只有玩家跨过方块边界时方块集合才变化；行走期间最多隔帧重建一次
        // 这份大的静态 BLAS。动态槽位（实体与玩家自身的阴影体）
        // 开销很小，每帧都跟着更新。
        self.frame_counter = self.frame_counter.wrapping_add(1);
        let rebuild_static = static_changed
            && (self.blas == vk::AccelerationStructureKHR::null() || (self.frame_counter & 1) == 0);

        let mut scene_changed = false;
        if rebuild_static {
            self.destroy_slot(0);
            self.destroy_slot(1);
            self.blas_from_verts(static_v, 0)?;
            if static_t.len() >= 9 { self.blas_from_verts(static_t, 1)?; }
            self.static_rev = static_rev as u64;
            scene_changed = true;
        }
        if dyn_changed {
            self.destroy_slot(2);
            if dyn_v.len() >= 9 { self.blas_from_verts(dyn_v, 2)?; }
            self.dyn_hash = dh;
            scene_changed = true;
        }
        if shadow_changed {
            self.destroy_slot(3);
            if shadow_v.len() >= 9 { self.blas_from_verts(shadow_v, 3)?; }
            self.shadow_hash = shd;
            scene_changed = true;
        }

        if scene_changed {
            let mut insts: Vec<(vk::AccelerationStructureKHR, u8, u32)> = Vec::new();
            if self.blas != vk::AccelerationStructureKHR::null() { insts.push((self.blas, 0x01, 0)); }
            if self.blas2 != vk::AccelerationStructureKHR::null() { insts.push((self.blas2, 0x02, 1)); }
            if self.blas3 != vk::AccelerationStructureKHR::null() { insts.push((self.blas3, 0x01, 2)); }
            if self.blas4 != vk::AccelerationStructureKHR::null() { insts.push((self.blas4, 0x04, 3)); }
            self.build_tlas(&insts)?;
            // BLAS/TLAS 句柄和顶点缓冲都已变化。下一次 dispatch 之前必须刷新
            // descriptor set，否则 shader 会继续查询已销毁的加速结构，
            // 每条主光线都落空（画面全白）。
            self.desc_dirty = true;
        }
        Ok(())
    }
}

impl Rt {
    pub unsafe fn ensure_pipeline(&mut self) -> Result<(), String> {
        if self.pipeline != vk::Pipeline::null() { return Ok(()); }
        let bindings = [
            vk::DescriptorSetLayoutBinding::default().binding(0)
                .descriptor_type(vk::DescriptorType::ACCELERATION_STRUCTURE_KHR)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(1)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(2)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(3)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(4)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(5)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(6)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(7)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(8)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(9)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(10)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            vk::DescriptorSetLayoutBinding::default().binding(11)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
            // binding 12：光照网格（头部 8 个 float + 每格一个打包值）。
            vk::DescriptorSetLayoutBinding::default().binding(12)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER)
                .descriptor_count(1).stage_flags(vk::ShaderStageFlags::COMPUTE),
        ];
        self.desc_layout = self.device.create_descriptor_set_layout(
            &vk::DescriptorSetLayoutCreateInfo::default().bindings(&bindings), None)
            .map_err(|e| format!("dsl {:?}", e))?;
        let sizes = [
            vk::DescriptorPoolSize::default().ty(vk::DescriptorType::ACCELERATION_STRUCTURE_KHR).descriptor_count(1),
            vk::DescriptorPoolSize::default().ty(vk::DescriptorType::STORAGE_BUFFER).descriptor_count(13),
        ];
        self.desc_pool = self.device.create_descriptor_pool(
            &vk::DescriptorPoolCreateInfo::default().max_sets(1).pool_sizes(&sizes), None)
            .map_err(|e| format!("dpool {:?}", e))?;
        let layouts = [self.desc_layout];
        self.desc_set = self.device.allocate_descriptor_sets(
            &vk::DescriptorSetAllocateInfo::default().descriptor_pool(self.desc_pool).set_layouts(&layouts))
            .map_err(|e| format!("dset {:?}", e))?[0];
        let push = vk::PushConstantRange::default()
            .stage_flags(vk::ShaderStageFlags::COMPUTE).offset(0).size(128);
        self.pipe_layout = self.device.create_pipeline_layout(
            &vk::PipelineLayoutCreateInfo::default().set_layouts(&layouts).push_constant_ranges(&[push]), None)
            .map_err(|e| format!("pl {:?}", e))?;
        let mut spv = std::io::Cursor::new(&include_bytes!("../shaders/shadow.spv")[..]);
        let code = ash::util::read_spv(&mut spv).map_err(|e| format!("spv {:?}", e))?;
        self.shader = self.device.create_shader_module(
            &vk::ShaderModuleCreateInfo::default().code(&code), None)
            .map_err(|e| format!("shader {:?}", e))?;
        let stage = vk::PipelineShaderStageCreateInfo::default()
            .stage(vk::ShaderStageFlags::COMPUTE).module(self.shader)
            .name(CStr::from_bytes_with_nul(b"main\0").unwrap());
        let ci = [vk::ComputePipelineCreateInfo::default().stage(stage).layout(self.pipe_layout)];
        let pipes = self.device.create_compute_pipelines(vk::PipelineCache::null(), &ci, None)
            .map_err(|(_, e)| format!("pipeline {:?}", e))?;
        self.pipeline = pipes[0];
        Ok(())
    }

    /// 上传光照网格（头部 8 个 float + 每格一个打包值）。缓冲区为 host visible，
    /// 只在静态几何重建时调用一次。
    pub unsafe fn set_light_grid(&mut self, data: &[f32]) -> Result<(), String> {
        if data.len() <= 8 { return Err("light grid too small".into()); }
        let bytes = data.len() * 4;
        if self.light_grid_cap < bytes {
            // 先建新的，成功后再销毁旧的：否则创建失败时字段会指向已释放的句柄。
            let (b, m) = self.create_host_buffer(bytes as u64, vk::BufferUsageFlags::STORAGE_BUFFER)?;
            if self.light_grid_buffer != vk::Buffer::null() {
                self.device.destroy_buffer(self.light_grid_buffer, None);
            }
            if self.light_grid_mem != vk::DeviceMemory::null() {
                self.device.free_memory(self.light_grid_mem, None);
            }
            self.light_grid_buffer = b;
            self.light_grid_mem = m;
            self.light_grid_cap = bytes;
            self.desc_dirty = true;
        }
        let ptr = self.device.map_memory(self.light_grid_mem, 0, bytes as u64, vk::MemoryMapFlags::empty())
            .map_err(|e| format!("map grid {:?}", e))?;
        std::ptr::copy_nonoverlapping(data.as_ptr() as *const u8, ptr as *mut u8, bytes);
        self.device.unmap_memory(self.light_grid_mem);
        Ok(())
    }

    unsafe fn ensure_size_buffers(&mut self, w: usize, h: usize) -> Result<(), String> {
        let n = w * h;
        if self.depth_cap < n {
            for (b, m) in [(self.depth_buffer, self.depth_mem), (self.out_buffer, self.out_mem), (self.read_buffer, self.read_mem)] {
                if b != vk::Buffer::null() { self.device.destroy_buffer(b, None); }
                if m != vk::DeviceMemory::null() { self.device.free_memory(m, None); }
            }
            let (db, dm) = self.create_host_buffer((n * 4) as u64,
                vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::TRANSFER_DST)?;
            let (ob, om) = self.create_dev_buffer((n * 8) as u64,
                vk::BufferUsageFlags::STORAGE_BUFFER
                    | vk::BufferUsageFlags::TRANSFER_SRC
                    | vk::BufferUsageFlags::TRANSFER_DST)?;
            let (rb, rm) = self.create_host_buffer((n * 8) as u64,
                vk::BufferUsageFlags::TRANSFER_DST)?;
            self.depth_buffer = db; self.depth_mem = dm;
            self.out_buffer = ob; self.out_mem = om;
            self.read_buffer = rb; self.read_mem = rm;
            self.depth_cap = n; self.out_cap = n; self.read_cap = n;
            self.desc_dirty = true;
        }
        if self.history_cap < n {
            for (b, m) in [(self.history_buffer, self.history_mem)] {
                if b != vk::Buffer::null() { self.device.destroy_buffer(b, None); }
                if m != vk::DeviceMemory::null() { self.device.free_memory(m, None); }
            }
            let (hb, hm) = self.create_dev_buffer((n * 16) as u64,
                vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::TRANSFER_DST)?;
            self.history_buffer = hb; self.history_mem = hm; self.history_cap = n;
            self.cam_valid = false;
            self.desc_dirty = true;
        }
        if self.grid_sentinel == vk::Buffer::null() {
            // 8 个 float 全零：cells[6]=0 表示网格无效，着色器直接返回 (1,1)。
            let (sb, sm) = self.create_host_buffer(32, vk::BufferUsageFlags::STORAGE_BUFFER)?;
            let zeros = [0u8; 32];
            let ptr = self.device.map_memory(sm, 0, 32, vk::MemoryMapFlags::empty())
                .map_err(|e| format!("map sentinel {:?}", e))?;
            std::ptr::copy_nonoverlapping(zeros.as_ptr(), ptr as *mut u8, 32);
            self.device.unmap_memory(sm);
            self.grid_sentinel = sb;
            self.grid_sentinel_mem = sm;
            self.desc_dirty = true;
        }
        if self.prev_vp == vk::Buffer::null() {
            // host-visible：每帧只写 64 字节的上一帧 VP，没必要为此提交一次命令并等空闲。
            let (vb, vm) = self.create_host_buffer(64, vk::BufferUsageFlags::STORAGE_BUFFER)?;
            let zeros = [0u8; 64];
            let ptr = self.device.map_memory(vm, 0, 64, vk::MemoryMapFlags::empty())
                .map_err(|e| format!("map prev_vp {:?}", e))?;
            std::ptr::copy_nonoverlapping(zeros.as_ptr(), ptr as *mut u8, 64);
            self.device.unmap_memory(vm);
            self.prev_vp = vb; self.prev_vp_mem = vm;
        }
        if self.light_buffer == vk::Buffer::null() {
            let (lb, lm) = self.create_host_buffer(256, vk::BufferUsageFlags::STORAGE_BUFFER)?;
            self.light_buffer = lb; self.light_mem = lm;
            self.desc_dirty = true;
        }
        if self.vp_cur_buffer == vk::Buffer::null() {
            let (vb, vm) = self.create_host_buffer(64, vk::BufferUsageFlags::STORAGE_BUFFER)?;
            let zeros = [0u8; 64];
            let ptr = self.device.map_memory(vm, 0, 64, vk::MemoryMapFlags::empty())
                .map_err(|e| format!("map vp {:?}", e))?;
            std::ptr::copy_nonoverlapping(zeros.as_ptr(), ptr as *mut u8, 64);
            self.device.unmap_memory(vm);
            self.vp_cur_buffer = vb; self.vp_cur_mem = vm;
            self.desc_dirty = true;
        }
        if self.light_px_cap < n {
            for (b, m) in [(self.light_out_buffer, self.light_out_mem),
                           (self.light_read_buffer, self.light_read_mem)] {
                if b != vk::Buffer::null() { self.device.destroy_buffer(b, None); }
                if m != vk::DeviceMemory::null() { self.device.free_memory(m, None); }
            }
            let (ob, om) = self.create_dev_buffer((n * 4) as u64,
                vk::BufferUsageFlags::STORAGE_BUFFER | vk::BufferUsageFlags::TRANSFER_SRC)?;
            let (rb, rm) = self.create_host_buffer((n * 4) as u64, vk::BufferUsageFlags::TRANSFER_DST)?;
            self.light_out_buffer = ob; self.light_out_mem = om;
            self.light_read_buffer = rb; self.light_read_mem = rm;
            self.light_px_cap = n;
            self.desc_dirty = true;
        }
        Ok(())
    }

    pub unsafe fn render(&mut self, w: usize, h: usize, depth: &[f32], cam: &[f32; 24], out: &mut [u8],
                         ao_strength: u32, ao_samples: u32, vp: &[f32; 16],
                         lights: &[f32], light_out: &mut [u8]) -> Result<(), String> {
        if self.tlas == vk::AccelerationStructureKHR::null() { return Err("no tlas".into()); }
        self.ensure_pipeline()?;
        self.ensure_size_buffers(w, h)?;

        let light_count = (lights.len() / 8).min(8);
        if light_count > 0 && self.light_buffer != vk::Buffer::null() {
            let bytes: &[u8] = std::slice::from_raw_parts(
                lights.as_ptr() as *const u8, light_count * 8 * 4);
            let ptr = self.device.map_memory(self.light_mem, 0, bytes.len() as u64,
                vk::MemoryMapFlags::empty()).map_err(|e| format!("map lights {:?}", e))?;
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), ptr as *mut u8, bytes.len());
            self.device.unmap_memory(self.light_mem);
        }

        if self.vp_cur_buffer != vk::Buffer::null() {
            let bytes: &[u8] = std::slice::from_raw_parts(vp.as_ptr() as *const u8, 64);
            let ptr = self.device.map_memory(self.vp_cur_mem, 0, 64, vk::MemoryMapFlags::empty())
                .map_err(|e| format!("map vp cur {:?}", e))?;
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), ptr as *mut u8, 64);
            self.device.unmap_memory(self.vp_cur_mem);
        }

        // 主光线 shader 不使用 depth；这个缓冲只为满足 descriptor layout 而保持绑定，
        // 因此每帧的上传可以完全跳过。
        let _ = depth;

        // 相机运动由 temporal reprojection 处理。cam_valid 只在历史缓冲因分辨率变化
        // 重新分配时被置 false，因此历史混合从那一帧的 0 权重起步；世界切换不重置历史，
        // 由着色器里的历史差异阈值（|hval - vis| <= 0.5）丢弃不匹配的旧值。
        let blend = if self.cam_valid { 0.85f32 } else { 0.0f32 };
        self.cam_valid = true;
        self.render_frame = self.render_frame.wrapping_add(1);

        if self.desc_dirty {
        let tlas_handles = [self.tlas];
        let mut as_write = vk::WriteDescriptorSetAccelerationStructureKHR::default()
            .acceleration_structures(&tlas_handles);
        let dbuf = [vk::DescriptorBufferInfo::default().buffer(self.depth_buffer).offset(0).range((w * h * 4) as u64)];
        let obuf = [vk::DescriptorBufferInfo::default().buffer(self.out_buffer).offset(0).range((w * h * 8) as u64)];
        let vb1 = if self.vertex_buffer != vk::Buffer::null() { self.vertex_buffer } else { self.depth_buffer };
        let vb2 = if self.vertex_buffer2 != vk::Buffer::null() { self.vertex_buffer2 } else { vb1 };
        let vbuf1 = [vk::DescriptorBufferInfo::default().buffer(vb1).offset(0).range(vk::WHOLE_SIZE)];
        let vbuf2 = [vk::DescriptorBufferInfo::default().buffer(vb2).offset(0).range(vk::WHOLE_SIZE)];
        let vb3 = if self.vertex_buffer3 != vk::Buffer::null() { self.vertex_buffer3 } else { vb2 };
        let vbuf3 = [vk::DescriptorBufferInfo::default().buffer(vb3).offset(0).range(vk::WHOLE_SIZE)];
        let vb4 = if self.vertex_buffer4 != vk::Buffer::null() { self.vertex_buffer4 } else { vb3 };
        let vbuf4 = [vk::DescriptorBufferInfo::default().buffer(vb4).offset(0).range(vk::WHOLE_SIZE)];
        let hbuf = [vk::DescriptorBufferInfo::default().buffer(self.history_buffer).offset(0).range((w * h * 16) as u64)];
        let pbuf = [vk::DescriptorBufferInfo::default().buffer(self.prev_vp).offset(0).range(64)];
        let lbuf = [vk::DescriptorBufferInfo::default()
            .buffer(if self.light_buffer != vk::Buffer::null() { self.light_buffer } else { self.depth_buffer })
            .offset(0).range(vk::WHOLE_SIZE)];
        let lobuf = [vk::DescriptorBufferInfo::default()
            .buffer(if self.light_out_buffer != vk::Buffer::null() { self.light_out_buffer } else { self.out_buffer })
            .offset(0).range((w * h * 4) as u64)];
        let gbuf = [vk::DescriptorBufferInfo::default()
            .buffer(if self.light_grid_buffer != vk::Buffer::null() { self.light_grid_buffer } else { self.grid_sentinel })
            .offset(0).range(vk::WHOLE_SIZE)];
        let vpcbuf = [vk::DescriptorBufferInfo::default()
            .buffer(if self.vp_cur_buffer != vk::Buffer::null() { self.vp_cur_buffer } else { self.depth_buffer })
            .offset(0).range(64)];
        let writes = [
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(0)
                .descriptor_type(vk::DescriptorType::ACCELERATION_STRUCTURE_KHR)
                .push_next(&mut as_write)
                .descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(1)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&dbuf).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(2)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&obuf).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(3)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&vbuf1).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(4)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&vbuf2).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(5)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&vbuf3).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(6)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&hbuf).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(7)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&pbuf).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(8)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&lbuf).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(9)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&lobuf).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(10)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&vpcbuf).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(11)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&vbuf4).descriptor_count(1),
            vk::WriteDescriptorSet::default().dst_set(self.desc_set).dst_binding(12)
                .descriptor_type(vk::DescriptorType::STORAGE_BUFFER).buffer_info(&gbuf).descriptor_count(1),
        ];
        self.device.update_descriptor_sets(&writes, &[]);
        self.desc_dirty = false;
        }

        let mut pc = [0u32; 32];
        for i in 0..24 { pc[i] = cam[i].to_bits(); }
        pc[24] = w as u32;
        pc[25] = h as u32;
        pc[26] = (cam[19] as u32).clamp(1, 8); // 软阴影采样数（来自 Java 侧配置）
        pc[27] = ao_strength;
        pc[28] = ao_samples;
        pc[29] = (blend * 1000.0) as u32;
        pc[30] = self.render_frame;
        pc[31] = light_count as u32;
        let pcbytes: &[u8] = std::slice::from_raw_parts(pc.as_ptr() as *const u8, 128);

        // 诊断手段：先把输出填成 0x7F7F7F7F。次数在报告里被 clamp 到 [0,1]，所以
        // 若管线没有执行，回读的 vis 会接近 0.498 而不是预期的 0 或 1；readback 首帧的
        // u32 会写进日志供人工比对，代码本身不做自动判定。
        self.one_shot(|cb| {
            let mut bars = vec![vk::BufferMemoryBarrier::default()
                .src_access_mask(vk::AccessFlags::TRANSFER_WRITE)
                .dst_access_mask(vk::AccessFlags::SHADER_READ | vk::AccessFlags::SHADER_WRITE)
                .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .buffer(self.out_buffer).offset(0).size((w * h * 8) as u64)];
            self.device.cmd_fill_buffer(cb, self.out_buffer, 0, (w * h * 8) as u64, 0x7F7F7F7F);
            if self.light_out_buffer != vk::Buffer::null() {
                self.device.cmd_fill_buffer(cb, self.light_out_buffer, 0, (w * h * 4) as u64, 0);
                bars.push(vk::BufferMemoryBarrier::default()
                    .src_access_mask(vk::AccessFlags::TRANSFER_WRITE)
                    .dst_access_mask(vk::AccessFlags::SHADER_WRITE)
                    .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                    .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                    .buffer(self.light_out_buffer).offset(0).size((w * h * 4) as u64));
            }
            self.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::TRANSFER,
                vk::PipelineStageFlags::COMPUTE_SHADER, vk::DependencyFlags::empty(), &[], &bars, &[]);
        })?;

        let t0 = std::time::Instant::now();
        let gx = (w as u32 + 7) / 8;
        let gy = (h as u32 + 7) / 8;
        let sets = [self.desc_set];
        self.one_shot(|cb| {
            self.device.cmd_bind_pipeline(cb, vk::PipelineBindPoint::COMPUTE, self.pipeline);
            self.device.cmd_bind_descriptor_sets(cb, vk::PipelineBindPoint::COMPUTE, self.pipe_layout, 0, &sets, &[]);
            self.device.cmd_push_constants(cb, self.pipe_layout, vk::ShaderStageFlags::COMPUTE, 0, pcbytes);
            let pvb = vk::BufferMemoryBarrier::default()
                .src_access_mask(vk::AccessFlags::TRANSFER_WRITE)
                .dst_access_mask(vk::AccessFlags::SHADER_READ)
                .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .buffer(self.prev_vp).offset(0).size(64);
            self.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::TRANSFER,
                vk::PipelineStageFlags::COMPUTE_SHADER, vk::DependencyFlags::empty(), &[], &[pvb], &[]);
            self.device.cmd_dispatch(cb, gx, gy, 1);
            let barrier = vk::BufferMemoryBarrier::default()
                .src_access_mask(vk::AccessFlags::SHADER_WRITE)
                .dst_access_mask(vk::AccessFlags::TRANSFER_READ)
                .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .buffer(self.out_buffer).offset(0).size((w * h * 8) as u64);
            self.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::COMPUTE_SHADER,
                vk::PipelineStageFlags::TRANSFER, vk::DependencyFlags::empty(), &[], &[barrier], &[]);
            let region = vk::BufferCopy::default().size((w * h * 8) as u64);
            self.device.cmd_copy_buffer(cb, self.out_buffer, self.read_buffer, &[region]);
            if self.light_out_buffer != vk::Buffer::null() {
                let lb = vk::BufferMemoryBarrier::default()
                    .src_access_mask(vk::AccessFlags::SHADER_WRITE)
                    .dst_access_mask(vk::AccessFlags::TRANSFER_READ)
                    .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                    .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                    .buffer(self.light_out_buffer).offset(0).size((w * h * 4) as u64);
                self.device.cmd_pipeline_barrier(cb, vk::PipelineStageFlags::COMPUTE_SHADER,
                    vk::PipelineStageFlags::TRANSFER, vk::DependencyFlags::empty(), &[], &[lb], &[]);
                let lregion = vk::BufferCopy::default().size((w * h * 4) as u64);
                self.device.cmd_copy_buffer(cb, self.light_out_buffer, self.light_read_buffer, &[lregion]);
            }
        })?;

        let t1 = std::time::Instant::now();
        let rptr = self.device.map_memory(self.read_mem, 0, (w * h * 8) as u64, vk::MemoryMapFlags::empty())
            .map_err(|e| format!("map read {:?}", e))?;
        if self.readback_logs < 3 {
            self.readback_logs += 1;
            let first = std::ptr::read_unaligned(rptr as *const u32);
            crate::log(crate::ANDROID_LOG_INFO, &format!("readback first u32=0x{:08x}", first));
        }
        let floats = std::slice::from_raw_parts(rptr as *const f32, w * h * 2);
        let mut dark = 0u32;
        let mut sum = 0u64;
        for i in 0..(w * h) {
            let vis = floats[i * 2].clamp(0.0, 1.0);
            let depth = floats[i * 2 + 1].clamp(0.0, 1.0);
            let b = (vis * 255.0) as u8;
            let d16 = (depth * 65535.0) as u32;
            out[i * 4] = b;
            out[i * 4 + 1] = (d16 >> 8) as u8;
            out[i * 4 + 2] = (d16 & 0xFF) as u8;
            out[i * 4 + 3] = 255;
            sum += b as u64;
            if b < 128 { dark += 1; }
        }
        self.device.unmap_memory(self.read_mem);
        if self.light_px_cap >= w * h && light_out.len() >= w * h * 4 {
            let lptr = self.device.map_memory(self.light_read_mem, 0, (w * h * 4) as u64,
                vk::MemoryMapFlags::empty()).map_err(|e| format!("map light read {:?}", e))?;
            std::ptr::copy_nonoverlapping(lptr as *const u8, light_out.as_mut_ptr(), w * h * 4);
            self.device.unmap_memory(self.light_read_mem);
        }
        self.perf_frames += 1;
        self.perf_dispatch_ns += (t1 - t0).as_nanos() as u64;
        self.perf_readback_ns += (std::time::Instant::now() - t1).as_nanos() as u64;
        // Java 侧在 debugStats 打开时已经输出构建与原生耗时，这里只是兜底，
        // 因此把频率降到每 300 帧一次，避免刷满 logcat。
        if self.perf_frames % 300 == 0 {
            let d = self.perf_dispatch_ns as f64 / 1e6 / self.perf_frames as f64;
            let r = self.perf_readback_ns as f64 / 1e6 / self.perf_frames as f64;
            crate::log(crate::ANDROID_LOG_INFO,
                &format!("native perf: dispatch={:.2}ms readback={:.2}ms ({}x{})", d, r, w, h));
        }
        self.last_stats = (dark, (sum / (w * h) as u64) as u32);
        let vbytes: &[u8] = std::slice::from_raw_parts(vp.as_ptr() as *const u8, 64);
        // 直接写映射内存：去掉一次提交与 device_wait_idle
        if let Ok(ptr) = self.device.map_memory(self.prev_vp_mem, 0, 64, vk::MemoryMapFlags::empty()) {
            std::ptr::copy_nonoverlapping(vbytes.as_ptr(), ptr as *mut u8, 64);
            self.device.unmap_memory(self.prev_vp_mem);
        }
        Ok(())
    }
}
