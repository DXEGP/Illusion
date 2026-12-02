# Illusion 设计文档总览

本文是 `Illusion\docs\` 的入口。源码注释只保留调用方需要的用法（参数、返回值、调用顺序、单位），
**机制、整条数据流、硬约束与已知缺陷**统一收在这里。

> 阅读顺序建议：先看下面的「文档地图」，再按你要改的子系统点进去。
> 每篇文档结尾都有「文件导航」表，用来在源码与文档之间来回跳。

## 这个项目是什么

Illusion（幻光影现）是 Minecraft NeoForge 模组，把渲染后端换成自研的 **Direct3D 12** 实现：

- JVM 侧是 Kotlin，实现了 Blaze3D 的 GPU 抽象（`GpuDevice` / `CommandEncoder` / `RenderPass` …）。
- native 侧是相邻 MCDR 工程的 C++23 动态库，通过 **Java FFM API** 调用，
  **不使用 JNI**。
- 高级特性：DLSS / FSR / XeSS 超分，DLSS-G / FSR-FG / XeSS-FG 帧生成，NVIDIA Reflex，
  TAA / SMAA，mesh shader（meshlet），VRS 与渲染比例；光线追踪**尚未实现**。

## 当前源码组织

现有代码使用 `io.github.dxegp` 包根；`RenderPipeline`、场景增量和集中式 RTX 管线尚未实现。
以下业务目录对应当前可编译的 main 功能，未来接线契约见 `rendering/README.md`。

当前已接入原版完整帧与 PreparedFrame 契约，以及每 encoder 独立的业务录制会话。
`render.config.RenderConfiguration` 统一 requested/applied/persistent；真实候选经过 FG Prepare、SR Prepare 和组合 Commit 后发布世界附件，再同步 Option/UI。完整 Published 更新 persistent，save 通过 settingsToSave 读取它，临时 resize 配置不覆盖保存值，契约见 [渲染配置](rendering/render-configuration.md)。`VanillaWorldOutput` 分配资源并提交事实，native `prepareWorldOutput` 拥有逐帧 AA/SR、曝光、mask、evaluate 与 SceneDisplay 输出。Backend 注入编译业务、录制工厂与提交模式，设备、通用 encoder/pass、编译产物/转换缓存和 FFM 核心的依赖由编译前检查约束。当前帧接线与剩余工作见 [原版 D3D12 架构](misc/vanilla-d3d12-architecture.md)。

| 包 | 当前职责 |
| --- | --- |
| `bootstrap.earlywindow.service` | 早期服务、窗口租约与加载屏；外层服务容器通过标准 Jar-in-Jar 携带普通核心模组 |
| `config`、`client.settings`、`client.compat` | NeoForge 配置快照、设置界面与原版选项兼容 |
| `diagnostics` | 日志、崩溃、性能统计与 PIX；行为探针位于 `src/probes/` |
| `d3d12.ffi` | 唯一 FFM 门面、ABI 布局与 `NativeLibraryResources` 解包支持 |
| `d3d12.backend/device/command/resource/surface/shader` | Blaze3D 适配、设备与 GPU 资源生命周期 |
| `render.antialiasing/temporal/resolution/vrs` | AA、时间数据、比例与 VRS |
| `render.config` | requested/applied/persistent、真实配置候选和组合发布 |
| `render.frame.vanilla` | 完整帧与 PreparedFrame 发布、录制会话、地形/motion/VRS 的 pass 策略 |
| `render.compilation` | 原版源码/管线编译、业务变体、缓存、版本化预热与重载发布 |
| `render.terrain`、`.terrain.mesh` | 当前地形采集、采样器与 meshlet 路线；真实 capture 才建立 prepared facts，tile producer 按 section 保存 schema 2 事实 |
| `render.reconstruction`、`.reconstruction.dlss` | 超分与独立 GPU/CPU 计时所有者 |
| `render.presentation`、`.framegen`、`.latency` | HDR、GUI 分层、帧生成与 Reflex |
| `mixin.<domain>` | 原版注入与 accessor，转交对应业务 |

early-service 独立 source set 与核心模组分开编译，窗口共享类型只定义在早期服务层。
单文件发布采用外层 early-service + 内层普通核心模组，不再首启解包伴随模组并要求重启；详见打包文档。
构建可用 `-PmcdrDependencyRoot=<MCDR 绝对路径>` 只读复用 SDK/runtime；`copyNative` 仍取相邻 MCDR 的构建产物。
原版 GLSL 使用随 JAR 打包的 naga 转换库，再由 DXC 生成 DXIL；`-PshaderProcessorRoot` 仅指定构建源码位置，详见着色器文档。

## 文档地图

| 文档 | 主题 | 什么时候看 |
| --- | --- | --- |
| [`rendering/README.md`](rendering/README.md) | 集中渲染器目标契约：业务封装、世界增量、Kotlin mixin、FFM、能力/资产/生命周期；尚未实现 | 实施新渲染器的 JVM 接线 |
| [`rendering/transmittance-tile-execution.md`](rendering/transmittance-tile-execution.md) | 四子样本透明 tile 的阶段顺序、内容租约、stage 输出映射与归一化输出契约 | 改 OIT terrain producer、Work Graph 分桶或 tile replay |
| [`rendering/render-configuration.md`](rendering/render-configuration.md) | requested → prepared → applied 配置契约、FG/SR 提交与世界输出归属 | 改配置、尺寸、超分或帧生成接线 |
| [`superresolution/README.md`](superresolution/README.md) | 超分总览：后端抽象、渲染比例、超分掩码 | 改升采样、加新超分后端 |
| [`superresolution/dlss.md`](superresolution/dlss.md) | DLSS / DLAA 专项：NGX、preset、输出纹理 | 动 DLSS 路径、排查 NGX 初始化 |
| [`framegen/README.md`](framegen/README.md) | 帧生成与 Reflex：晚期显示帧、UI 合成、限帧 | 改插帧、改呈现时序 |
| [`antialiasing/README.md`](antialiasing/README.md) | TAA / SMAA / 后期锐化：历史缓冲、速度缓冲 | 残影、抖动、GUI 拆分问题 |
| [`mesh&vrs/README.md`](mesh&vrs/README.md) | mesh shader（meshlet）与 VRS / 渲染比例 | 地形管线、性能取舍 |
| [`shaders/README.md`](shaders/README.md) | naga 编译链、manifest 绑定、阶段链接、RAW buffer 与 mesh 入口 | 构建编译器、编译失败、绑定错位 |
| [JVM 渲染性能优化方案](rendering/jvm-performance-plan.md) | 后台编译、重载发布、区块上传和逐 draw 录制 | 排查首次绘制、重载或移动时的卡顿 |
| [`misc/backend-and-device.md`](misc/backend-and-device.md) | D3D12 后端、设备、资源与内存管理 | 加资源类型、改每帧流程 |
| [`misc/vanilla-d3d12-architecture.md`](misc/vanilla-d3d12-architecture.md) | 当前原版帧路径、实际 SPI、生命周期缺口及业务封装改进顺序 | 审查 D3D12 架构、安排重构与性能工作 |
| [`misc/ffm-abi.md`](misc/ffm-abi.md) | JVM ↔ native 的 FFM ABI | 新增或修改 native 导出 |
| [`misc/debug-and-crash.md`](misc/debug-and-crash.md) | 崩溃处理、诊断与日志体系 | 崩溃、黑屏、日志看不懂 |
| [`misc/mixins-and-earlywindow.md`](misc/mixins-and-earlywindow.md) | Mixin 注入点地图、早期窗口与 FML 兼容 | 找注入点、窗口创建失败 |
| [`misc/earlywindow-packaging.md`](misc/earlywindow-packaging.md) | 单文件早期服务容器、内嵌核心模组与开发启动 | 构建发布包、升级旧安装 |
| [`misc/settingscreen/README.md`](misc/settingscreen/README.md) | 配置系统与设置界面 | 加开关、改界面 |

## 计划文档

计划类文档放在仓库根的 `plan\`，不属于设计文档：

- [`plan/vanilla-work-graph.md`](../plan/vanilla-work-graph.md) —— 原版光栅 Work Graph 架构方案：提交寿命、批量 ABI、GPU 地形工作分发、AA/SR 与呈现；不涉及光追。
- [`plan/redstone.md`](../plan/redstone.md) —— FSR RR/RC/SR/FG 调查、业务边界、输入契约与接入计划。

尚未实现的目标契约（如 [`rendering/README.md`](rendering/README.md)）仍属设计文档，继续放在 `docs\` 下。

## 文档写作约定

- **语言**：简体中文；技术名词保留英文原文（DLSS / FSR / XeSS / VRS / SMAA / TAA / PSO / SRV /
  UAV / FFM / ABI …），不硬译。
- **面向人类读者**：先说"它是什么、怎么用"，再给架构与数据流，最后才给文件与函数级细节。
- **可查证**：结论必须来自代码。写具体数值、枚举名、配置键名，而不是"某个阈值"。
  代码里没写清的地方标注「代码中未明确」，不要替它补脑。
- **只写当下**：不写设计史、方案对比与"当初为什么这样"；必须遵守的写法写成祈使句，
  已经发现的缺陷单独列成警告清单。
- **源码导航**：每篇结尾的表格用相对 `Illusion\src\main\kotlin\io\github\dxegp\` 的路径。
- **文档维护**：改了对应子系统的行为，同一次改动里更新文档；文档与代码冲突时以代码为准，
  并顺手把文档改对。
- **注释与文档的分工**：源码注释只保留调用方需要的用法——参数含义与单位、返回码、调用顺序、
  所有权与生命周期；机制、数据流、设计取舍一律放这里，注释里不再复述。

## 相关文档

- 相邻 MCDR 工程的 `docs/overview.md` —— native 库的文档入口。
- `Illusion\README.md` / `Illusion\README_ZH.md` —— 面向玩家的功能介绍与使用说明。
