# 启动优化：AppCDS 与 JVM 参数

测量基线（本机，Outlands 2026.12.11-2）：加载器启动到模组 preInit 约 14 秒，到进世界约 46 秒。
其中类加载占冷启动的相当一部分，AppCDS 可以直接削掉一段。

## AppCDS（推荐，零代码改动）

在 FCL 的实例设置里找到「JVM 参数」，分两步：

**第一次（生成归档）** 追加：

```
-XX:ArchiveClassesAtExit=/data/user/0/com.tungsten.fcl/cache/outlands.jsa
```

正常进一次世界再退出。归档写在应用私有目录，避免共享存储的写入限制。

**之后（使用归档）** 把上面那条换成：

```
-XX:SharedArchiveFile=/data/user/0/com.tungsten.fcl/cache/outlands.jsa
```

预期：类加载阶段缩短 2 到 4 秒。归档与类路径绑定，**换模组、换加载器、换 JVM 版本后必须重新生成**，否则 JVM 会忽略它并打印 `shared class paths mismatch`。

## 其他值得试的参数

| 参数 | 作用 | 注意 |
|---|---|---|
| `-XX:+UseZGC` | 停顿更均匀，适合渲染线程 | 堆小的时候收益有限 |
| `-Xmx4G`（按内存调整） | 避免频繁 GC | 超过物理内存会换页，反而更慢 |
| `-XX:-AlwaysPreTouch` | 缩短启动 | 首次分配会稍慢 |
| `-XX:TieredStopAtLevel=1` | 启动更快 | 峰值性能下降，不建议长期用 |

FCL 默认已经传了 `-XX:+ExplicitGCInvokesConcurrent`、`-Dos.name=Linux`、`-Dos.version=Android-16` 等，
不要覆盖那几条，只追加。

## 验证方法

`/actrt report` 不覆盖启动耗时，直接用日志时间戳对比：

```
grep -m1 "Outlands version" logs/latest.log
grep -m1 "ActiniumRT] preInit" logs/latest.log
```

两行的时间差就是类加载到模组初始化的耗时。归档生效时这个差应当下降；归档未生效时日志里会有
`sharing` 相关提示。
