# Illusion JVM 渲染性能优化方案（草案）

优先消除资源包重载和首次绘制时的同步着色器编译，再处理区块上传和常规绘制的 CPU 成本。以 `rebuild/rtx-pipeline` 的 `6c33476` 及其 Minecraft 26.3.0.95 源码为考察起点。下面的收益均待实测；首要指标是玩家遇到的最长卡顿和慢帧，其次才是整批编译的吞吐量。

## 着色器现在在哪里编译

| 调用点 | 当前行为 | 要消除的成本 |
| --- | --- | --- |
| 原版 `ShaderManager.reload` | `loadConfigs` 在 `taskExecutor`，其后的 `thenComposeAsync` 在 `reloadExecutor`；原版向前者派发管线准备，在后者执行 `Pending.finishCompile` 和最终 apply | 保留现成的后台入口，避免把真正的编译推迟到 finish |
| Illusion 的 `beginPipelineReload` | mixin 在上述 `thenComposeAsync` 回调内先同步进入编译器。它持有编译器对象锁，逐条预热 required、optional、模组管线和历史缓存项，每条都准备正常与 flipY 两种方向，完成后才调用原版编译流程 | 清单预热占住重载执行器；同一把锁也保护正在使用的管线缓存 |
| `finishCompile` 和绘制时的 `setPipeline` | 重载中的 finish 通常能取已预热的候选；普通请求未命中时会在 finish 内编译。翻转绘制或无效基础管线可从 `setPipeline` 进入同步 `getOrCompilePipeline`。原版 `PipelineCache` 首次查找还会 `join().finishCompile()` | 单纯给预热换线程，仍会留下首次绘制的同步等待 |

编译一次会经历源文件和 include 读取、naga 转换、manifest 校验、变体生成，以及通过 FFM 创建原生图形管线。最后一次调用还可能触发 DXC 和驱动 PSO 创建。apply 里另有 `FramePrepPrograms.prepare`，它接触 encoder；发布还要同步切换前端缓存和 native 帧程序。[重载 mixin](../../src/main/kotlin/io/github/dxegp/mixin/backend/ShaderManagerPipelineReloadMixin.kt) · [管线编译器](../../src/main/kotlin/io/github/dxegp/render/compilation/VanillaPipelineCompiler.kt) · [帧程序](../../src/main/kotlin/io/github/dxegp/render/frameprep/FramePrepPrograms.kt)

## 第一批改动：后台准备，渲染线程发布

转换库的可重入契约和压力测试方案在处理器仓库的 `docs/concurrent-conversion.md`。宿主接入还需处理一个具体的串行点：`NagaShaderProcessor.convert` 当前用对象锁包住整次 FFM 转换。完成发布库并发验证、在途去重和队列限流后移除该锁，再验证不同请求实际重叠。[Kotlin 转换入口](../../src/main/kotlin/io/github/dxegp/d3d12/shader/NagaShaderProcessor.kt)

1. **先缩短锁，再派发重载。** 保留现有 request、generation 和 `VersionedPipelinePrewarm.Prepared` 的所有权语义。持锁只登记请求、取得清单和已发布版本引用；释放锁后开始准备。mixin 用 future 串接「候选准备完成 → 原版收集 required/optional 结果 → preparation barrier → apply」，准备未完成时交还执行器。绘制继续读当前已发布的只读管线表。首启没有旧表时，通过加载流程等待首批必需管线就绪，保持加载画面可刷新。
2. **按输入和依赖拆编译。** 在资源仍有效的阶段取出源码和 include 内容、defines、绑定布局、顶点格式、方向和业务变体；每项明示资源包和设备所属版本。worker 只消费不可变输入。当前 include 读取会解引用原版的 `includeResultPtr`，应复制成自有字符串或显式持有源资源到读取完成。可先在后台完成 include 展开、naga 转换、manifest 校验和 HLSL 生成；fragment 的最终链接依赖 vertex 的输出，保持该顺序。OIT prelude 等设备契约应在任务开始前取得有效值。[转换与阶段链接](../../src/main/kotlin/io/github/dxegp/d3d12/shader/D3D12ShaderCompiler.kt)
3. **让同一份工作只执行一次。** 编译器拥有有界任务队列，优先调度本次发布所需的候选，同批消费者共享 future。转换复用现有 `ShaderConversionRequest.fingerprint` 与已完成缓存；增加按 generation、fingerprint 登记的在途项。PSO 单独按设备、完整管线描述和变体标识，同名不同资源包不能串用。成功、失败和撤销均由任务所有者移除对应在途项，失败后可重试。`getOrCompileShader` 的锁只查表、发布与淘汰，锁外读取和编译；在途任务另持引用，缓存淘汰时仍可读。先比较 1、2、4 个 worker 的重载耗时、慢帧和内存峰值，再选默认并行度。[转换键](../../src/main/kotlin/io/github/dxegp/d3d12/shader/ShaderConversionCache.kt) · [已完成缓存](../../src/main/kotlin/io/github/dxegp/d3d12/shader/CompletedCompilationCache.kt)
4. **分开原生创建与发布。** 先逐项验证 DXC 实例、磁盘缓存、PSO 工厂及地形等变体工厂能否并发调用、是否碰到 encoder 或正在关闭的设备。可独立运行的创建放到设备拥有的编译任务中，FFM 临时内存在执行调用的线程创建并释放。需要设备串行的创建由单一设备任务执行；确实依赖录制上下文的 prepare/commit 留在该上下文的所有者线程并单独计时。保留现有 apply 对前端 cache、post-chain、native 帧程序和版本的一次性发布与失败恢复。验收时分别报告渲染线程残留的 DXC、驱动创建和 encoder 准备时间。
5. **覆盖真实的首次使用。** 已登记管线按原版 required/optional 语义完成预热，包括 GUI 离屏 flipY、地形和当前启用的业务变体。动态管线从注册、构建或资源发现处尽早发起，正常与翻转请求共用源转换。对能够提前发现的路径，发布前保证其必需变体已就绪，`setPipeline` 只绑定可用句柄。若第三方管线直到同步 draw 才首次出现且当前帧必须使用，就保留现有正确绘制语义，单列首次等待的管线名、毫秒数和触发方，再把预热前移到该生产者。旧版本仅在整批新版本发布前继续使用。[绘制入口](../../src/main/kotlin/io/github/dxegp/d3d12/command/D3D12RenderPassBackend.kt)

连续两次重载时，停止派发旧任务；已进入 FFM 的任务返回后检查版本，只销毁自己拥有的未发布产物。required 失败使本次重载失败，旧版继续可用；optional 缺失沿用原版处理。关闭设备时先拒绝新任务并撤销排队项，在不占用发布锁的情况下等待实际运行的任务退出，再关闭编译器、源资源和设备。在途 GPU 对象沿用 native 的 fence 回收语义。特别检查 worker 无需等待渲染线程回调就能退出，避免关机时双方互等。

## 第二批改动：区块上传与逐 draw 录制

**区块编译。** 在编译任务构造网格时按最终图层生成描述符。用 JFR 观察构建时间、分配量和线程，按场景对比。排查上传开销时单独记录缓冲分配、复制和重试。[几何构建](../../src/main/kotlin/io/github/dxegp/render/terrain/mesh/D3D12SectionGeometry.kt)

**逐 draw 绑定。** `prepareDescriptors` 已缓存绑定包，但在检查 dirty 位前会调用 native 确认图形状态，带 push constants 的管线还会重新提交常量。先统计每千 draw 的 downcall 数、真实失效次数和 CPU 录制耗时，再决定是否合并状态检查和按需推常量。native 仍拥有最终状态，换 root signature、换 heap、命令列表重置或外部 SDK 改绑后必须重推。与 MCDR 的描述符优化各自测量，避免把同一项收益算两次。[绘制命令与绑定](../../src/main/kotlin/io/github/dxegp/d3d12/command/D3D12RenderPassBackend.kt)

## 验证与完成条件

| 场景 | 记录与判定 |
| --- | --- |
| 冷启动、首次进世界、热缓存 F3+T、打开 GUI 离屏页面 | 固定存档、视角、分辨率、资源包和 DLL/JAR；每种场景至少重复三次。比较事件期间最长帧、整个重载耗时和发布占用，稳态另外统计帧时间 P50/P95/P99。JFR 按线程区分转换、锁等待、future 等待和分配；native 分开计 DXC、PSO 创建。已预热的实际 draw 中两项编译次数及编译等待均应为零。 |
| 连续重载、改 include、故意让 required/optional 分别失败、编译途中退出 | 同键并发请求只编译一次；新资源确实生效；过期结果不能覆盖新版；失败后能重试；关闭后没有在途任务、悬空指针或未释放候选。资源计数恢复到相同场景的稳定范围。 |
| 固定路线加载新区块、固定视角重复绘制、切换 SR/FG | 比较每 section 的构建和上传等待、每千 draw 的 FFM 次数、CPU 录制 P95 及分配量。结合 debug layer 检查失效后的重绑；地形缺面、GUI 翻转、透明边缘等可见差异由玩家确认。 |

实现按「编译与发布 → 首次使用 → 区块 → 绑定」分别交付。复用现有编译检查覆盖失败重试、版本撤销和产物转移，并补足同键并发与关闭中的交错；再在 Illusion 根目录运行 `.\gradlew.bat compileKotlin compileJava`，用实际客户端验证重载与首帧。性能对照关闭详细日志、抓帧层和 GPU 验证，诊断另行采集。只有慢帧改善超过重复运行的波动，且加载总时长和内存代价得到记录后，才报告收益。[已有编译检查](../../src/probes/compilation/CompilationCacheProbe.kt) · [FFM 生命周期](../misc/ffm-abi.md)
