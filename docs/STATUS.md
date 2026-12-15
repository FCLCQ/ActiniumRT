## 加速结构调查（已结论）

根因：`WriteDescriptorSet` 缺 `descriptor_count(1)`（ash 不会为 `push_next` 自动设置，
默认 0 时写入被驱动忽略）。Qualcomm 官方驱动 `ray_query` 可用。

验证：26.4 命中=2304/2304 平均距离=9.80；1.12.2 命中=2304/2304 平均距离=6.7。

修复：补 descriptor_count、资源缓冲改 DEVICE_LOCAL + 暂存拷贝、ray flags 对齐旧实现。
