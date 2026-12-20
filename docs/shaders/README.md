# 着色器编译与资源接口

当前原版 GLSL 固定使用 `资源源代码 → 宏/include → 方言归一 → naga IR → HLSL/manifest → DXC → DXIL → PSO`。
`illusion_shader.dll` 是必需的模组资源；缺失、ABI 不符或转换失败直接报告错误。宿主不使用 shaderc/SPIRV-Cross 编译或自动重试旧链。
当前入口服务原版 `RenderPipeline`，不代表已实现 Iris/OptiFine 整包运行时、社区 geometry/compute 图或原生 HLSL 光影包格式。

## 1. 构建与配置

在 Gradle 工程根执行 `gradlew.bat jar`。Windows 上源码齐全时，`buildShaderProcessor` 使用 Cargo
`build --release --locked --lib` 构建 Rust 转换库。Cargo 构建失败会中止打包。
源码缺失或在其他平台构建时，Gradle 会警告并跳过 Rust 编译。只要转换库 DLL 和三份许可证齐全，
`stageShaderProcessor` 就会把它们一起加入普通 JAR 和 `jarALL`。缺文件时警告并跳过这组资源。

Gradle 先在父目录、再在上两级目录查找 `Illusion-Shaders-Processor/Cargo.toml`。两处都缺失时按相同顺序查找旧目录 `Illusion-shaders-extension`。
构建机可用 `-PshaderProcessorRoot=<绝对路径>` 指定转换器工程；其同级必须有 `naga-for-hlsl`。这不是游戏配置或运行时编译器选择器。
干净检出的 JVM CI 可以在缺少 native 文件时完成打包。Gradle 会列出缺失文件并跳过对应资源，
其中 XeSS、Agility 和 DXC 分别按 DLL 与许可证是否齐全打包。需要运行 D3D12 时，先构建相邻 MCDR，
再构建 JVM 工程，确保 `copyNative` 取到匹配的 native DLL。

游戏内 HLSL 落盘使用 `[debug] dumpHlsl`，目录为 `<user.dir>/dxrmc/hlsl/`，文件名由整对 VS/PS 内容 hash 确定。
编译器路径、实现和回退不提供玩家开关。

## 2. 业务边界与数据流

| 所有者 | 输入与输出 |
| --- | --- |
| `VanillaPipelineCompiler` | 源码获取、按真实 source/generation/id/stage/defines 缓存、normal/flipY 管线缓存、预热/重载事务与租约 |
| `VanillaPipelineVariants` / `TerrainPipelineCompiler` | motion、宽线和地形 shader/PSO/WG 变体资格与创建，完成后移交 compiled pipeline |
| `D3D12ShaderCompiler` | 宏/include、共享绑定表、阶段链接、坐标选项；输出编译产物 |
| `NagaShaderProcessor` | 转换请求与 manifest 的类型化适配，不管理设备或 GPU 资源 |
| `MCDR_ABI` / 内部 `NagaLibrary` | 唯一 FFM 门面与三函数 ABI 传输、内存所有权 |
| `NativeLibraryResources` | 从 classpath 解包必需资源，不反向初始化 ABI |
| `ShaderDumps` | 按配置输出 HLSL；编译器只调用中立输出接口 |
| `NagaVertexAdapter` | 将当前 naga 顶点入口适配为 mesh generator 的输入，不在 terrain 内识别编译器私有结构名 |
| native shader/device | DXC、DXIL 缓存、根签名、PSO 与实际资源视图 |

`D3D12IntermediaryShaderModule` 保存不可变的展开源与初次转换反射。它没有 native IR 指针或需要手工释放的 SPIR-V 缓冲。
链接时用两阶段反射生成一份 binding 表，再按实际布局重新转换两个阶段；不能使用发现阶段的 location 作为最终 IA 布局。
最终 `D3D12CompiledShader` 包含 HLSL、资源表和最终 VS 输入。`D3D12CompiledRenderPipeline.buildBindings()` 直接返回该资源表，不重复推导绑定顺序。

## 3. 源码、宏与 include

`VanillaPipelineCompiler` 首先向该任务真实的 `ShaderSource` 请求源；资源尚未发布时使用 `D3D12FallbackShaderSource` 捕获的原版启动源。重载准备中的来源与已发布来源分开登记，lazy flipY 使用对应 pipeline 的已发布来源。这是源码生命周期适配，仍只调用 naga。
`ShaderDefines` 放在 `#version` 之后；全局注入 `RENDERPEARL_DEPTH_IS_ZERO_TO_ONE`，让原版 reversed-Z/0..1 深度分支成立。
`gl_VertexID` 等方言处理归转换器所有。

`#include <namespace:path>` 由宿主展开，资源重载优先使用当前事务的 `ShaderSource` 快照；不从尚未切换的旧 resource manager 拼入 include。原版 `ShadercIncludeResult` 仅用于 include 缓存互操作，其 UTF-8 缓冲按 `content_length` 解码，不假设零结尾，也不调用其编译器。normal/flipY 与地形 WG 的版本化预热、frontend/device 租约和 frameprep 程序发布按 §7 的缓存与重载契约执行。
展开最多 16 层、累计源码预算 8 MiB；未找到 include 或越界均报告编译错误。
宿主文本展开不分析条件宏，原版 include 使用自己的防重守卫。社区包的 VFS/条件 include 运行时尚未实现，不把此原版适配当作整包解析器。


## 4. 资源绑定

ABI 为 `illusion_shader_abi_version` / `illusion_shader_convert` / `illusion_shader_free`，版本 1；manifest schema 为 `illusion.shader-manifest/1`。
FFM 使用进程寿命的库 arena 和每次调用的局部请求 arena；输出指针先清零，复制 UTF-8 JSON 后在 `finally` 中用库的 free 释放。
输出字符串读取窗口上限为 64 MiB。加载资源只接受 classpath 中的 DLL，并按字节比较刷新 `<user.dir>/dxrmc/illusion_shader.dll`。

寄存器号为最终 `entries` 下标，两个阶段请求同一 `register_layout=host` 与 `bindings`：

| 资源 | manifest 与宿主处理 | HLSL / native |
| --- | --- | --- |
| 常量缓冲 | `constant_buffers`；去掉 `constants_` 得到原版 block 名 | `b<index>`，root CBV |
| 采样纹理 | `textures`；要求原版 `COMBINED_IMAGE_SAMPLER` | `t<index>` 与同号 `s<index>` |
| 字节 texel buffer | `storage_buffers`；当前原版适配只接收 R8_SINT / ByteAddressBuffer | `t<index>`，RAW SRV |

资源按顶点后片元遍历、同名去重；同名不同类型拒绝。最终 manifest 的 register/space 必须与分配一致。
当前原版接口不接受 storage image 或 comparison sampler，也不将未知 SSBO 当成字节 texel buffer。完整社区资源语义需要包运行时自己的类型化描述。

R8_SINT 的每个元素占一个字节，转换器按 DWORD 读取后提取并符号扩展目标字节。
绑定传 `texelFormat=-1`，native 使用 `R32_TYPELESS` 与 `D3D12_BUFFER_SRV_FLAG_RAW`；offset 必须 4 字节对齐，最后不足 4 字节的范围向上取整。
native 验证逻辑切片边界及向上取整后的物理分配边界；缓冲物理分配为 256 字节对齐。不能把 R8_SINT typed SRV 传给 ByteAddressBuffer。

## 5. 阶段链接与顶点布局

VS 请求的 `vertex_attributes` 来自原版 vertex format。最终反射按原始输入名字找到 format 元素，以其 location 生成 `LOC<location>`，
保持原 slot、format、offset、stride、stepRate；不补造 POSITION/TEXCOORD 语义或不存在的输入。

PS 请求的 `fragment_inputs` 是 VS 输出名字到 location 的映射，保留空洞，输入声明顺序不影响链接；找不到对应输出时报错。
`vertex_outputs` 同时传 location/type/interpolation，使转换器按 VS 输出顺序补齐缺失的 PS 输入，维持 D3D12 签名的分量打包。
初次转换用于资源发现，不能替代上述链接。DXC/PSO 仍负责最终类型和签名校验。

## 6. 坐标与地形 mesh

`flipY` 或 `animate_sprite` 管线请求 `flip_y`；转换器在 GLSL 归一中应用顶点 Y 翻转。
`lightmap` 且非 flipY，或 `screenquad` 使用 `texCoord` 纹理采样且非 flipY，片元请求 `flip_texcoord=texCoord`。
原位 `gl_FragCoord`/texelFetch 路线不因 screenquad 名称翻转。坐标规则不以 HLSL 字符串插入语句实现。

地形 mesh 的顶点格式读取最终 manifest；`NagaVertexAdapter` 根据当前 naga 入口的 LOC 参数生成 `D3D12VertexInput` 和 `vs_main`，
并解析 cbuffer instance 的成员访问。编译器入口变化由此适配层负责。
`D3D12MeshletShader` 解码顶点/段属性、构造 MS/AS；矩阵保持 row_major 与 `mul(vector, matrix)`。
VS/PS 和生成的 MS/AS 均由 DXC 产生 SM6.9 DXIL，具体地形执行约束见 [mesh 文档](../mesh&vrs/README.md)。

## 7. 缓存与错误

`VanillaFrameCoordinator` 是帧资源版本的唯一 owner。`prepareResourceReload()` 在帧间计算下一版本并保留本次候选；`VanillaPipelineCompiler.publishPipelineReload` 安装可恢复的 frontend、成功提交同代 native programs 后，由候选发布 `resourceVersion`。即使主颜色、深度附件和尺寸不变，下一真实帧也采用新版本；失败或撤销的重载保持旧版本，下一帧按版本比较撤销旧 motion、VRS 和重建历史兼容。

`VanillaPipelineCompiler` 的 source cache 按真实 source identity、generation、id/stage/defines 保存模块，pipeline cache 保存普通与 flipY 变体。重载 token 校验所属 compiler，新代际撤销旧 pending；缓存与 frontend 各持独立租约，成功发布才更换活动缓存。设备只通过中立 compiler 接口转交 SPI 调用。

启动时，安装原版 fallback cache 前先提交 GUI 与 GUI_TEXTURED 两种方向的编译，有 Tracy 时也提交 TRACY_BLIT。已发布资源上的新管线在原版前端反射开始前提交 `ORIGINAL`，翻转方向在实际使用时请求。其它缓存未命中进入 `illusion-pipeline-compile`。按管线、方向和实际源码的身份合并同一请求。原版 `PipelineCache.get` 或 `setPipeline` 立即需要一个尚未完成的 PSO 时，可以在锁外等待该任务。

`beginPipelineReload` 在渲染线程收集清单。GUI、字体、标题全景、Mojang 标志和两条图集动画管线的两种方向交给 2 个 worker，Tracy 可用时还编译 `TRACY_BLIT`。原版重载只等待这份前端清单，`finishCompile` 取已准备好的结果，必需管线失败沿用原版报告。`publishPipelineReload` 在渲染线程一次性安装。准备期间绘制继续使用已发布缓存，撤销后关闭已建的管线，后台准备与原版前端都退出后才关闭源码。

新缓存发布后，两个 `illusion-pipeline-prewarm-worker` 并行转换 `ORIGINAL` 方向的着色器。渲染线程在 `worldEntryPipelines` 按设备的间接绘制能力和客户端的多重绘制与云选项选取首屏管线。D3D12 预热自有八桶 OIT 的地形、云、实体、物品、天气、世界边界、破坏效果和粒子变体，以及裁剪、遮罩和合成，同时准备 GUI 合成、世界输出、天空、常用实体和 HUD。世界集合也通过同一对 worker 预先执行原版 `PipelineBuilder`。按管线身份和当前发布源码交出一次 `Pending`，由首次调用方执行 `finishCompile` 取得租约并写入原版缓存。重载换代和源码退休时丢弃未领取的结果，关闭前端设备时在编译器锁外等在途前端任务结束。`warmupProgress()` 仅统计这份集合中的待预热管线。集合处理完成时清空进度。菜单空闲时按批继续准备其他管线，首次请求绘制世界后只完成当前批和余下的首屏管线，后续未命中按需编译。新重载和关闭源码也清空相应进度。

按需编译用独立线程池，同一管线、方向和源码共享在途任务。DXC 和 native PSO 创建由 `nativeCreation` 保护。变体资格检查和运动着色器生成在锁外执行，仅有基础 PSO 时只获取一次创建锁。后台失败写日志，实际绘制仍可按需请求该管线。设备关闭须等编译线程退出后才能销毁 native 设备。

D3D12 在世界加载界面预热期间继续提取区块、安排编译、上传并更新遮挡图，玩家所在区块可照常报告 ready。该帧只绘制 GUI；预热完成后恢复世界绘制。

关闭原版缓存会撤销该源码的待编译任务，移除按源码缓存的模块与管线。前端反射与后台编译结束后释放 include 缓冲。D3D12 提取完前端参数就释放临时 SPIR-V 模块。重载执行器拒绝派发时，源码加载完成后直接释放。
`CompletedCompilationCache` 对同一 fingerprint 的在途转换只执行一次，等待者共享同一个 future；`invalidate()`/`close()` 以 `CompilationRevokedException` 终止在途任务。`NagaShaderProcessor.convert` 不再串行化：库按无共享状态的可重入调用实现，worker 可并行进入。
库不保存跨调用 IR；每次转换独立持有数据，原模块不会因另一条管线重绑定而被修改。
native DXIL 缓存按生成源码与编译参数查找，最终 DXC 产物按自身字节的 SHA-1 命名。

转换错误包含逻辑文件名与库提供的诊断；原版设备将失败管线标记无效。没有 compiler fallback。
阶段签名、根签名与资源视图需要一起验证；离线转换或 JAR 打包成功不能证明游戏画面正确。

## 8. 文件导航

路径相对于 `src/main/kotlin/io/github/dxegp/`。

| 文件 | 职责 |
| --- | --- |
| `d3d12/shader/D3D12ShaderCompiler.kt` | 原版源准备、资源表、阶段链接、坐标 |
| `d3d12/shader/NagaShaderProcessor.kt` | JSON 请求与 manifest 适配 |
| `d3d12/shader/D3D12IntermediaryShaderModule.kt` / `D3D12CompiledShader.kt` | 源模块与管线编译产物 |
| `d3d12/shader/NagaVertexAdapter.kt` | naga 顶点函数到 mesh 入口 |
| `d3d12/ffi/NagaLibrary.kt` / `MCDR_ABI.kt` | 编译器 C ABI 传输与唯一公开出口 |
| `render/compilation/VanillaPipelineCompiler.kt` | 管线/source 缓存、重载/预热、最终顶点布局与 native PSO |
| `render/compilation/VanillaPipelineVariants.kt`、`render/terrain/mesh/TerrainPipelineCompiler.kt` | 业务变体与地形 WG 编译 |
| `d3d12/shader/D3D12PipelineCompiler.kt`、`D3D12PipelineVariants.kt` | 设备/录制侧使用的中立编译契约 |
| `diagnostics/ShaderDumps.kt` | 可选 HLSL 文件输出 |
| `d3d12/backend/D3D12CompiledRenderPipeline.kt` | 持有并复用最终绑定表 |
