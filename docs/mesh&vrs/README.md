# 网格着色器与可变着色率（mesh shader / meshlet · VRS · 渲染比例）

本文整理 D3D12 后端里两块相对独立的子系统：

- **网格着色器管线**：地形（不透明、镂空、OIT 半透明）从原版分段上传数据切出 meshlet，
  再由 Work Graph 剔除并生成 GPU 间接参数，网格着色器（MS）展开成三角形。
- **可变着色率与渲染比例**：视频设置里的 VRS 选项、屏幕空间着色率图，以及按百分比缩放主渲染目标。

写法以「从源码确认的事实」为准：所有数值都取自代码常量。凡是源码里没有写死的取舍理由、
或者要看 native 侧才能回答的事情，一律标注 **代码中未明确**，不做推测。

两套机制在代码里**没有共享开关**，但共享同一个「地形批」的入口，互相影响的地方集中在第 6 节。

---

## 1. 能力与开关总表

| 机制 | 需要什么 | 由谁判定 | 缺失时 |
| --- | --- | --- | --- |
| 地形 Work Graph | mesh 查询通过、Work Graph Tier ≥ 1.0、SM ≥ 6.9 | `D3D12TerrainWorkGraph.requireSupport()` | `[mesh] terrain=true` 时在设备创建阶段拒绝启动并报告缺项；关闭隔离开关时不检查 |
| GPU 地形剔除 | `[mesh] terrainCull` + 可解析的相机与矩阵 uniform | `D3D12TerrainWorkGraph.source()`、两节点工作图 | 所需图或输入不可用时明确报错，不自动切换管线 |
| 逐图元距离档位 | 视频设置 VRS = AUTO 且 native 预检通过 | `D3D12VariableShadingRate.push()` | 恒 1X1 |
| 屏幕空间着色率图（Tier 2） | 设备支持 SRI + `[vrs] sri` + 主深度可读 | `D3D12ShadingRateImage.prepareFrame()` | 退回逐图元距离档位 |
| 渲染比例 | D3D12 后端正在驱动渲染 | `D3D12RenderScale.isAvailable()` | 比例只记录不生效，warn 一次 |

三条互相独立的「谁负责什么」边界：

1. Work Graph 决定存活 meshlet，mesh 管线决定**谁来产生三角形**。
2. VRS 决定**每个图元或每个屏幕 tile 用多少着色样本**（1X1 / 1X2 / 2X2）。
3. 渲染比例决定**渲染目标本身多大**，与 VRS 是乘法关系。

---

## 2. 网格着色器管线

### 2.1 区块编译与分页上传

26.3 的 D3D12 区块编译按实际 builder 写入范围区分块模型、流体及 NeoForge 追加几何。`LayerUpload.sources` 按源顶点序号查询；相邻且同来源的范围合并。索引重排后先解析源顶点，再查来源。

普通与强制不透明的模型输出都在实际目标层登记源 quad。`modelSurface(quad)` 返回该面的声明朝向和材质，包括图集与 sprite 资源键、染色索引、发光、AO 和着色朝向覆盖。没有对应模型面的序号返回 `null`。模型出面时只登记来源和材质。模组完成追加和修改后，区块编译线程按层从最终 `MeshData` 一次编码 20 B 顶点。

D3D12 区块编译和透明重排由 worker 并行完成。`TerrainSectionUploads` 在原版 builder 归还前复制各层字节，按整块编译结果或单次重排入队。每个 dispatcher 以 4 KiB 为单位限制等待中的副本，常规总量 64 MiB，单笔超限独占额度。渲染线程在上传入口消费，暂存空间用完时保留图层和下一段，全部回调完成才发布。空区块保留原版 EMPTY 标记，含方块实体的空层保留编译网格。加载时 `tryLock` 失败则留到下次上传。

`advanceLoadingTerrain` 每帧只给非阻塞队列消费 8 MiB 原始顶点和索引副本、48 个区块编译或重排请求的额度。空结果占一次，超额单笔可独占首批。扩容打断上传时优先完成暂存回调，队首部分写入保留游标。同步编译主动清空 staging 和正常世界绘制使用原有入口。D3D12 创建设备时只加载复制、租约和 WG 相关类，延后静态初始化。

整图重建与卸载时等待录制重新取得 `copyLock`，由原版 `reset` 取消任务并换回 `UNCOMPILED`，关闭旧网格后跳过逐层移除。关闭旧上传队列并按层交换页表、索引映射与租约所有者，最后发布新队列。页表切换与已发布区块数无关，原版取消任务和暂存清理仍按实际数量执行。每次上传入口最多退休 256 个旧范围，销毁 dispatcher 时排空。堆脱离后由最后一个提取或提交读者触发回收，旧候选表按已有提交租约保活。

渲染线程把后台编译的普通不透明层与裁切层的原始 28 B 顶点写到 CPU 可见 CUSTOM 页（常规首页 4 MiB，增长页 16 MiB，单笔超大分配按需扩容），只把 20 B 顶点复制到 mesh/WG 设备页。原版切片保留 `VERTEX | COPY_SRC | COPY_DST`，上传完成后可在持有 dispatcher 锁的线程同步取得。页一旦通过原版接口交给调用方，该页的几何改走 indexed，以便后续绘制读到模组写入；后续写入改用其他 CPU 可见页。两种 indexed 页在同一把 dispatcher 锁下按 SectionMesh 身份记录已暴露页的驻留份数；发布与退休时更新，提取时只查一次。透明层、自定义索引和同步构建继续使用常规设备页。

每层每次处理上传最多从稀疏的压缩页迁移一个范围，限 1 MiB，目标取已有页中的空闲范围。复制命令持有两端的租约，先前已提取的帧保有旧范围。允许无序绘制的 mesh/WG 层在 dispatcher 的 `copyLock` 内读取当前页映射，直接按页分批。有序透明、线框及缺少压缩范围的层继续使用 indexed 绘制。

相邻帧仍可见的分配沿用提取时持有的读取引用。每个分配初始持有一个 owner 引用。单次和成组读取通过原子计数借还，退休时撤销 owner 引用。已有读者可向提交队列交接，计数归零后永久拒绝新读取。活跃页的 TLSF 范围在分配或清理时集中归还，脱离 dispatcher 的页由最后归还的线程串行清理并关闭。离开可见集时释放提取引用，已提交的 GPU 命令按批次另行持有各分配，直到对应 fence 完成。

- `SectionCompilerSourcesMixin` 在 D3D12 区块编译结束时按层生成 meshlet 和 20 B 顶点。编译结果在安装前持有这份几何，取消时随 `Results.release()` 释放。`CompiledSectionGeometryMixin` 在构造末尾接收产物并清空结果中的引用。上传重试和透明索引重排复用同一份描述符。
- 原版只有在全部上传完成后才激活 mesh。绘制采集直接读取实际参与绘制的 mesh，见 §2.3；
  新旧网格、不同世界和取消的构建不共享图层状态，空层不会从旧版本继承。
- `CompiledSectionMesh.close()` 调用 `retire()`：清空 owner 持有的图层并拒绝后续上传。
  section 卸载、重建替换和取消沿原版的释放路径执行；当前帧已经取得的不可变快照仍然有效。
- 上传、读取与退休通过每个 owner 自己的同步锁串行化。仅有 generation 计数器跨 owner 共享，
  不保存 mesh、世界或 GPU 句柄；没有坐标缓存随探索范围累积。

### 2.2 meshlet 怎么切（`D3D12MeshletBuilder`）

纯 CPU 函数，不碰 GPU：输入一段顶点字节，输出 meshlet 描述符数组。

- 原版输入使用 `DefaultVertexFormat.BLOCK`，步长 28 B。WG 输入使用 20 B，位置、颜色、UV 和光照分别从偏移 0、8、12、16 读取。下列字段描述原版输入。
  - Position `RGB32_FLOAT` @0（12 B）
  - Color `RGBA8_UNORM` @12（4 B）
  - UV0 `RG32_FLOAT` @16（8 B）
  - UV2 `RG16_SINT` @24（4 B）
  - **没有法线**。
- 默认一个 meshlet = `QUADS_PER_MESHLET = 16` 个四边形 = `64` 顶点 = `32` 三角形；
  `[mesh] quadsPerMeshlet` 还支持 32 和 64。描述符 `MESHLET_DESC_BYTES = 16`。
- 法线靠绕序算：`cross(p1 - p0, p2 - p0)`；最大绝对分量 < `1e-6` 或非有限值视为退化。
- 方向掩码按「面朝哪个轴」分 7 类：
  - `DIR_POS_X = 1 shl 0` … `DIR_NEG_Z = 1 shl 5`（六个纯轴方向）
  - `DIR_NON_AXIS = 1 shl 6`（交叉面、双面材质：草、花、斜面 —— 这类不能背面剔除）
  - 判据 `AXIS_EPSILON = 1e-6f`：另两轴绝对分量都不超过最大分量乘该容差才算轴对齐，否则算 `NON_AXIS`。
- 包围盒量化：`QUANTIZE = 15.9375f`，把 `[0, 16]` 映射到 `[0, 255]`
  （`16 × 15.9375 = 255`，正好塞进 uint8）；解码就是 `q / 15.9375`。
  最小值向下取整、最大值向上取整，不能把包围盒向内收缩。
  任一原始边界超出 `[0,16]` 时设置 `BOUNDS_OUTSIDE_SECTION = 1 shl 7`；AS 对该 meshlet 跳过全部剔除。
- 打包（4 个 uint32 = 16 B）：
  - `packedMin` = `minXYZ | quadCount << 24`
  - `packedMax` = `maxXYZ | directionMask << 24`
  - 然后依次是 `localVertexOffset = firstQuad * 4` 与一个保留 uint。
  - 静态表不含批次 section 下标；四条描述符占一条 64 B cache line。
  - 连续 16 quad 直接聚合，方向统计同时更新，不再分配每 quad 的方向和 min/max 数组（28 B/quad）。
- `isPure = Integer.bitCount(directionMask) == 1`：单方向 meshlet 占比是切分质量的主要指标
  （按朝向分桶后，理论上大部分应为纯方向）。
- `build()` 在 `stride < 28` 或四边形数为 0 时返回 null，调用方必须把它当「切不出」处理。

### 2.3 按顶点页提交区块绘制（`D3D12MeshDrawCapture`）

D3D12 在 `extractSectionDrawGroups` 请求原版切片前按层决定归属。匹配的 meshlet 几何按图层和压缩顶点页分组，保留页内偏移、section 原点、可见度与几何代。已接管层跳过原版 `IndexedDraw` 构造和 20 B 间接命令写入。

`ChunkSectionsToRender` 持有本次提取的批次。`renderLayers` 在原版对应图层的 RenderPass 中绑定地形管线并提交给 Work Graph。线框、经典排序以及未接管的层保留原版提交，GL/VK 使用原版提取与绘制。

### 2.4 顶点解码代码生成（`D3D12MeshVertexDecode`）

MS 的顶点属性来自最终 naga manifest，由 `NagaVertexAdapter` 生成稳定的 mesh 输入结构，再从顶点流读取。

- 用 manifest 的原始属性名查找 VertexFormat；生成字段 `input<location>`，参数顺序由编译器适配层处理。
- `decodeField` 识别 R、RG、RGB、RGBA 的分量和位宽，支持 FLOAT32、UNORM/SNORM 8/16、SINT/UINT 8/16/32。
- 步长取 `VertexFormat.vertexSize`，偏移来自对应元素。按 DWORD 对齐读取，每次读取都须落在该顶点内。无法读取的格式在管线准备时报告管线、属性和格式。
- `ChunkPosition` / `ChunkVisibility` 不走这里：它们不在顶点流里，见下一节。

### 2.5 MS / AS 生成（`D3D12MeshletShader`）

`build` 接收编译结果、顶点格式和管线名称；返回 null 表示所请求的变体不可用。
默认档常量：`THREADS = 64`、`MAX_PRIMITIVES = 32`；32/64 quad 档使用 128 个线程，
最大图元数分别为 64/128，各档的 `DISPATCH_ROW_WIDTH` 都是 256。

前置要求：编译器适配层能将 VS 的 `main(... : LOCn)` 与最终 manifest 一一对应，
生成 `D3D12VertexInput` / `D3D12VertexOutput` 和 `vs_main`；terrain 不解析编译器私有的结构名。

字段取值优先级：

1. 名字能在 `VertexFormat` 里找到 → 走顶点解码（2.4）。
2. 名字为 `ChunkPosition` → `int3(s.chunkX, s.chunkY, s.chunkZ)`（来自实例流）。
3. 名字为 `ChunkVisibility` → `s.visibility`（float，供原版着色用）。
4. 都不匹配时终止管线准备，报告管线和缺失的属性名。

#### 2.5.1 可独立生成的放大着色器（AS）

本节描述 `build(cull=true)` 的生成能力。生产地形使用 §2.6 的 Work Graph + visible MS，
不创建或调用此 AS 变体；生产剔除参数由 `terrain_workgraph.hlsl` 消费。

- `[numthreads(32, 1, 1)]`：每 32 个线程处理 32 个 meshlet（一个线程一个）。
- 载荷 `struct MeshPayload { uint slot[32]; }`，128 B；配 `groupshared` 的计数与数组。
- 线程对应关系 `local = (gid.x + gid.y * 256) * 32 + tid.x`，只有 `local < gMeshletCount` 才继续判。
- `cullOn = gCullEnabled != 0`：常量走 b8，控制辅助 AS 的剔除判据。
- 背面掩码（带 1 个方块余量，避免贴面被误剔）：
  - `backfaceCull` 服从管线实际的 rasterizer cull 状态；双面管线跳过方向剔除，仍保留视锥剔除。
  - `mn.x < 1.0` → `1`；`mx.x > -1.0` → `2`
  - `mn.y < 1.0` → `4`；`mx.y > -1.0` → `8`
  - `mn.z < 1.0` → `16`；`mx.z > -1.0` → `32`
  - 与 meshlet 的 `directionMask`（低 6 位）按位与非 0 即「这个方向可能可见」。
  - `DIR_NON_AXIS = 64` **单独放行**：漏掉它会在开 `terrainCull` 时让平原上的草和花整片消失。
  - `BOUNDS_OUTSIDE_SECTION = 128` 同时绕过背面与视锥剔除，不能用截断后的盒子判断越界模型。
- 视锥剔除：用段盒子的中心与半径
  - `radius = length((mx - mn) * 0.5)`
  - 中心换到相机相对坐标后过一次 `ModelViewMat`、再一次 `ProjMat`。
  - `W = clip.w`：reversed-Z 下 `m23 = -1`，相机前方的 `w` 为正。写成 `-clip.w` 会把
    64 格外整片剔掉。
  - 侧边界用 `radius * length(p0 ± p3)` 量级近似，近边界用 `radius * length(p3.xyz)`。
  - `slack = 64.0`：源码注释明确说 8 太小、会剔掉地平线远处的 meshlet，**不要再调小**。
    代价是远处的剔除收益会打折。
- 存活者用 `InterlockedAdd` 抢一个槽位写进 `groupshared`，最后
  `DispatchMesh(gPayloadCount, 1, 1, gPayload)` —— 空载荷也是合法的「零线程组」派发。

#### 2.5.2 网格着色器（MS）

- 默认档 `[numthreads(64, 1, 1)] [outputtopology("triangle")]`，最多输出 64 个顶点、32 个三角形。
  32/64 quad 档的输出容量分别为 128/256 顶点、64/128 三角形，64 档以步长 128 循环写顶点。
- 生产 visible MS 编号是 `gVisibleBase + gid.x + gid.y * 256`，`gVisibleBase` 来自间接参数中的 b9 root constant。
  辅助直接派发版使用 `gid.x + gid.y * 256`，AS 版使用 `payload.slot[gid.x]`。
- 解析描述符：`quadCount = (packedMin >> 24) & 0xFF`，
  `vertexCount = quadCount * 4`，`primCount = quadCount * 2`。
- visible MS 的尾组检查 `meshletId < gSections.Load(0)`（GPU 可见数），不读取越界描述符。
  无效组使用零输出；`SetMeshOutputCounts(vertexCount, primCount)` 在统一控制流里仅有一个调用点。
- 顶点索引 = `s.vertexBase + m.localVertexOffset + vid`，
  其中 `s.vertexBase` 是相对**当前绑定的顶点切片**的偏移。
- 三角形用算术索引生成，**完全不读索引缓冲**：
  - `tris[vid*2]     = (baseV, baseV + 1, baseV + 2)`
  - `tris[vid*2 + 1] = (baseV, baseV + 2, baseV + 3)`
  - `baseV = vid * 4`
- 该算术来自原版地形几何的固定绕序假设：段的四边形按 4 顶点一块排列。
  代码里没有对「非地形几何」做这条假设的兜底 —— 所以 mesh 变体只用于地形批（见 2.7）。

#### 2.5.3 资源布局

| 名字 | 类型 | 内容 |
| --- | --- | --- |
| `t14` | `ByteAddressBuffer` | 压缩地形顶点流，每顶点 20 B。位置占 8 B，颜色、UV、光照与保留字段各占 4 B。 |
| `t15` | `ByteAddressBuffer` | 32 B GPU 表头，后接实例表 32 B / 段与可见 work 表 8 B / meshlet |
| `t16` | `ByteAddressBuffer` | DEFAULT heap 静态 meshlet 表，16 B / 条 |
| `b8` | cbuffer | `MeshletGlobals` |
| `b9` | root constant | 当前间接绘制切片的可见记录起点 |

- `SectionDesc`（32 B）：`vertexBase`、`quadBase`、`meshletBase`、`meshletCount`、
  `chunkX`、`chunkY`、`chunkZ`、`visibility`。
  `vertexBase` = 该段在批里的 `baseVertex`（相对顶点切片），`quadBase = baseVertex / 4`。
- 静态 `MeshletDesc`（16 B）：`packedMin`、`packedMax`、`localVertexOffset`、保留 uint。
  work 表为静态描述符下标和当前实例下标；shader 通过 work 解析两张表。
- `MeshletGlobals`：`uint gMeshletCount; uint gCullEnabled; uint sectionCount; uint pad2; float4 gVrsBand;`
  - 字节偏移分别为 `0 / 4 / 8 / 12 / 16`，有效数据共 32 B；CBV 分配仍按 256 B 对齐。
  - `gVrsBand.x` = 近带外沿，`y` = 中带外沿，`z` = 远带速率代码，`w` = 启用位。
  - 四个分量都由 Java 侧每批现算上传（见 3.2），因此改配置能下一帧生效。

#### 2.5.4 矩阵与常量约定

- naga 产出的 VS 是 `row_major` + `mul(float4, M)`（行向量在左）。
  MS 里必须沿用同一约定：**不要**写 `mul(M, v)`，否则几何整体错位。
- `resolveCullUniforms()` 要求 VS 里同时有 `CameraBlockPos`、`CameraOffset`、
  `ModelViewMat`（`float4x4`）、`ProjMat`（`float4x4`）：缺任何一个时 AS/MS 变体不可用。
  绝不生成「剔除判据全为 0」的 AS。
- `resolveCameraUniforms()` 独立解析 `CameraBlockPos` 与 `CameraOffset`，用于逐图元距离带 VRS；
  MS-only 与 AS/MS 都能输出 `SV_ShadingRate`，不以开启剔除作为生成条件。
- `NagaVertexAdapter` 解析 cbuffer instance 与 struct 成员，输出 `instance.member`，不能把嵌套成员作为裸变量引用。

### 2.6 Work Graph 与 visible MS 创建

- 顶点格式取 `pipeline.vertexFormatBindings.firstOrNull()`。
- 剔除开关：`pipeline.isCull && !flipY && !location.contains("animate_sprite")`
  （flipY 与精灵动画的绕序特殊，不能交给背面剔除）。
- `compileTerrainWorkGraphVariants()` 将两节点库编为 `lib_6_9`，初始化/间接参数终结编为 `cs_6_9`。
  像素着色器使用原版转换后的 HLSL，编为 `ps_6_9`；16/32/64 quad 的 visible MS 编为 `ms_6_9`。
- 根签名 `D3D12CreateMeshRootSignature(bindings, 2, pushConstantSize)` 启用 visible-work 布局。
- PSO 描述：`MCDRMeshPipelineDesc().shaders(ms, null, ps)`、逐 color target 描述、
  `depth(GpuFormat.D32_FLOAT.ordinal, writeDepth, depthTest)`、`topology(cull, polygonMode)`。

- 每条生产地形管线缓存一个 `TerrainProgram` 和三个容量的 visible MS PSO。
- Resource Binding Tier 3 为地形 backing buffer 保留 SRV/UAV。prepare 同时提交所有页的顶点范围。GPU 从根 SRV `t18` 读页元数据，按非空可见列表写出命令数和间接命令。每条命令携带页索引、起始 meshlet 和 DispatchMesh 参数；一层只调用一次 ExecuteIndirect。层内混合 16、32、64 quad 的页时，按该层最大值绑定 mesh PSO。较低绑定等级每组最多四页，按页绘制。
- OIT 的深度范围、透射率和颜色累积在可见性输入版本一致时共用同一份地形可见列表。视角、深度或区块页变化时重算。
- 每组读取 `D3D12Settings.meshTerrainCull`，写入 b8；开关只改变工作图剔除，不重新编译或切换 AS。
- `SectionEntry` 写出 32 B 区段记录，对可见区段派发 `MeshletRange`。后者读取静态描述符，执行 meshlet 剔除，每个有可见项的 wave 原子领取一次连续槽位，按 wave 前缀写入可见表。关闭剔除时仍生成间接参数，容量溢出时终结器将该批绘制数量清零。
- 普通半透明及其它非 OIT 混合管线必须保持原版绘制顺序，沿有序 indexed indirect 路径执行；
  这是显式的排序契约，不是 Work Graph 失败后的自动回退。

### 2.7 派发（`D3D12RenderPassBackend.drawIndexedIndirect` / `tryMeshletDraw`）

- 地形识别是**按管线名白名单**：`isTerrain(location) = location.contains("terrain") && !location.contains("shadow")`。
  名字错了整条通路会静默空转，所以每个新名字第一次出现时会打一行
  `MDI terrain candidate '…' terrain=… rate=…`。
- `LevelRendererMeshCaptureMixin` 在原版 `render()` 的路由字段读取处接线：D3D12 且 `[mesh] terrain=true`
  时强制选择 MDI；若原版能力判据不可用则明确拒绝，不能静默绕到普通 draw。
  原版 `Minecraft.multiDrawIndirect=false` 不会绕过生产 Work Graph。隔离开关关闭时保持原版路由。
- 层映射：`solid_terrain → SOLID`、`cutout_terrain → CUTOUT`、`translucent` / `oit_ → TRANSLUCENT`。
  不透明、镂空与 OIT 地形使用 Work Graph；普通有序混合绘制见 §2.6。
- 地形批整个包在 VRS 的作用域里：`scope(ctx, location) { tryMeshletDraw(...) }`（见 3.4）。
- `tryMeshletDraw` 的前置条件（任一不满足就明确抛出错误）：
  mesh 派发开关、已绑定管线、存在 mesh 变体、能按参数偏移找到捕获的 MDI 批、
  `drawCount` 一致、层名可识别、slot 0 顶点缓冲存在、顶点切片偏移已知、段表 / meshlet 表完整。
- Tier 3 使用 V6。每个顶点页按 4×4×4 个 section 的空间划分 region，把 40 B 驻留 section 行与 32 B region 边界放进可跨帧读取的 GPU 表。页布局变化或 meshlet atlas 更换后才发布新表。新表优先追加到本页 upload buffer 的未写范围，起点按 256 B 对齐，提交实际表长。一个缓冲最多容纳四版，额外预留最多 512 KiB；容量用尽时换缓冲，已提交的读者持有原缓冲直到 fence 完成。每帧另传各 region 的 64 位可达掩码、fade 起始索引和被选 section 的 fade。WG 对空掩码直接返回，随后检查 region、section 和 meshlet。SOLID 使用视锥，具有有效深度的后续层还使用 Hi-Z。较低绑定层级沿用原入口。
  globals 为 48 B，起点 256 B 对齐，前 16 B 为 meshlet 容量、剔除开关、驻留 section 行数和保留 uint。
  `D3D12MeshletResidency` 归 encoder 所有，按不可变 LayerUpload 身份缓存 DEFAULT heap 偏移。
  同一捕获批次复用去重后的几何列表；全部几何已驻留时直接返回 atlas，不创建缺失项列表或安排复制。
  首次使用才复制静态内容；跨帧与 OIT pass 复用。增长时压缩弱引用中仍存活的几何，
  总字节与候选 offset 只遍历一次，append/replacement 向上传函数直接传入已计算的字节数；
  checked copy 成功后才发布候选 offset，超过 2 GB 的累计范围在转换为 Int 前拒绝。
  替换或上传失败的 atlas buffer 都登记到当前 encoder 的提交退休队列，只有对应 fence 完成后才释放。
  terrain prepare 同时保留 atlas 的 COM 引用和 `retainObjectForRecording` 租约；列表 slot 的租约在对应
  fence 等待成功并 Reset 后释放。
  `flushPendingDeletes` 不回收 recordingReferences 非零的对象，强制清理也遵守此限制。
  `retainUntilCommandsClosed` 管理最后一个 atlas owner 的关闭；退休队列与录制租约共同覆盖扩容旧 atlas 的安全性。
- 绑定顺序有讲究：先 `D3D12SetPipeline(meshletPipeline)`，再 `pushDescriptors` ——
  设管线会重设根签名，之前推的根描述符会失效。
- native 顺序为初始化 compute → `DispatchGraph` → 参数终结 compute → `ExecuteIndirect` → visible MS。
  初始化、图完成和参数终结之间具有 UAV 顺序；绘制前将可见表转为 SRV、参数转为 INDIRECT_ARGUMENT。
- 每个间接参数切片最多 `2^22` 个 meshlet，宽度最多 256，尾组由 MS 丢弃。零可见时 X=0，不发出几何。
  GPU 溢出标记会将间接计数置零；CPU 输入必须通过候选容量校验。
- 派发完在 `finally` 恢复原图形管线并标记描述符需要重新绑定；Prepared 关闭只释放外部 batch 句柄，
  图、输入与输出的命令租约持续到 GPU 完成。
- `[mesh] terrain=true` 时 mesh/WG/SM 能力缺失在设备创建阶段拒绝；准备、绑定或绘制失败带原生错误终止该路径。

### 2.8 性能上换到了什么

- **省掉索引缓冲带宽**：三角形由线程组 ID + 算术索引生成，顶点按 `vertexBase + localVertexOffset` 线性取。
- **默认一个线程组最多 32 三角形**：64 线程负责最多 64 顶点，前 16 个线程各写 2 个三角形；其他档见组大小对照。
- **GPU 图剔除视锥外的 MS 与光栅化**：代价是工作图节点、可见表和间接参数生成；
  WG 先用整数计算区块与相机的坐标差，再用 AABB 对相机矩阵的四个侧平面和 `w` 平面求支撑距离，并保留随坐标量级变化的误差。固定 `slack = 64` 仅用于辅助 AS。
- **动态表每批现传**：每个段 40 B；静态描述符首次使用上传 16 B/条，8 B/meshlet 的可见引用由 GPU 写出。
- **组大小对照**：NeoForge `[mesh] quadsPerMeshlet` 可选 16（默认）、32、64。配置快照只影响新上传的几何；
  旧几何保留捕获尺寸。三组 visible MS PSO 同时编译，批次按实际最大 quadCount 选择容量。
  16/32/64 分别输出最多 64/128/256 顶点与 32/64/128 图元；线程数为 64/128/128，64 档循环写两轮顶点。
- **聚类边界**：当前无索引 MS 要求连续 quad，方向/空间重排必须同步重排原版顶点流或引入显式 quad 索引表；
  仅排序描述符不改善组内纯度。
  Work Graph 已在 GPU 压缩存活 work，但不改变源顶点的空间或方向布局。

---

## 3. 可变着色率

### 3.1 选项只有 OFF / AUTO

- 入口在 vanilla 视频设置的第四组「Illusion 设置」里，是一个循环按钮。
- 档位只有两档：**OFF** 与 **AUTO**。
- 持久化到 `options.txt` 的 `dxrMcShadingRate`，存的是枚举名。
  读取时：精确匹配枚举名；名字以 `RATE_` 开头（旧存档里的手动档位）当 AUTO；其余当 OFF。
- `isEnabled() = 档位 == AUTO && !nativeRefused`；
  `isAvailable() = D3D12AdapterInfo.current != null`（非 D3D12 后端时按钮置灰）。
- `push()` 会把「AUTO 要求的最高速率」（2X2）推给 native 做能力预检：
  - 返回 1：接受。
  - 返回 0：`nativeRefused = true`，此后恒 1X1（一次性闩锁，不再重试）。
  - 返回 `Int.MIN_VALUE`：DLL 没有该导出（老版 native）。
  - 其他：记录错误。
- 速率代码与名字的对应（`d3d12.h` 枚举值）：
  0x0 = 1X1、0x1 = 1X2、0x4 = 2X1、0x5 = 2X2、0x6 = 2X4、0x9 = 4X2、0xA = 4X4。
  实际只会用到 1X1 / 1X2 / 2X2 三种。

### 3.2 逐图元距离档位（唯一的「逐物体」控制）

粒度为**图元**：MS 给每个三角形写 `SV_ShadingRate`。

- 生成条件：`D3D12MeshletShader` 成功解析出相机 uniform（`cu != null`）。
  缺 uniform 时 MS 不写 `SV_ShadingRate`，组合器取 MIN，粗档被压回 1X1 —— 这是安全的失败方向。
- 定档用的是**段盒子**（16³ 方块）而不是 meshlet 盒子：
  - `vrsBase = chunk - CameraBlockPos + CameraOffset`
  - `vrsDistance = max(0, length(段中心) - length(半对角))`（即到段的最近距离下界）
  - 同一段内所有 meshlet 共用一个档位。
  - 理由（源码注释）：如果按 meshlet 盒子各自判，同一个段里会同时出现 1X2 与 2X2 的细碎拼块，
    TAA 夹紧之后就是一片闪烁；整段同档则边界只出现在段与段的交界。
- 三个区间（`gVrsBand` 来自 `D3D12VariableShadingRate.msBand()`）：
  - `d < near`：1X1（`near` 默认 32 方块，范围 0..512）
  - `near ≤ d < far`：1X2（`far` 默认 96 方块，范围 0..2048）
  - `d ≥ far`：远带档位（1X2 或 2X2，取决于下面的 cap）
- cap 由超分状态决定：`terrainRateCap() = if (超分开启) 1X2 else 2X2`。
  58% 的输入比例下再叠 2X2，等于只剩约 1/4 的着色样本，
  实测「VRS 关掉平稳、开启后全屏跳」就是这么来的；100% 比例仍允许 2X2。
- 白名单：只有 `solid_terrain` 可能变粗。
  `shadow` 与不含 `solid_terrain` 的一律 -1（不变）。
  `cutout_terrain`（叶子、栅栏的镂空）与 `translucent` / `oit_` 一律 1X1 ——
  粗像素会把相邻的 alpha 混进同一样本，叶子边缘直接破洞。
- 两个距离带都是**每批次现读配置**（`IllusionConfig.SPEC.isLoaded` 守卫，
  未加载时用常量 32.0 / 96.0 兜底），所以改 toml 后下一帧就生效。

### 3.3 屏幕空间着色率图（Tier 2）

逐图元的距离带有个天生缺点：段与段的交界是一条几何上的硬边，缺少屏幕内容的信息时无法避开
地平线。Tier 2 的着色率图就是那个「按屏幕内容修正」的环节。

- 每个 tile 的边长来自实际设备的 `ShadingRateImageTileSize`；网格尺寸按实际世界附件向上取整。
- `VrsClassify` 工作图使用 `lib_6_9`、64 线程广播节点，一个线程处理一个 tile。
  在当前 tile 的 3×3 采样位置及一像素保护边界向上一帧深度反查，最多四次局部校正；
  深度采用有效 2×2 邻域插值，重投影误差必须不超过 0.75 个当前附件像素。
  相机旋转、camera-relative 原点差与实际 raster jitter 都包含在双向 clip 映射中，
  原点先用 double 相减再形成 float GPU 矩阵，屏幕 UV 原点为左上、深度为 reversed D3D `[0,1]`。
  任一采样越界、没有有效深度、跨深度断层、不收敛或运动超过阈值均使当前候选保持 1X1；
  tile 内采样深度的相对差也必须不超过 `edgePermille × 0.001`（默认 5%），才能候选为 2X2。
- 只读取紧邻上一真实世界帧的深度，要求 world epoch、资源版本、history generation、实际附件、尺寸和格式一致。
  native 按上述双向映射读取历史，不再要求相机矩阵和 raster jitter 与上一帧完全相等。
  相机 cut（一帧位移 > 8.0 方块或转角 > 30.0 度）、历史重置和不兼容输入直接走细着色，不派发虚构的全细图像。
- 时间钳制使用独立候选历史：连续两次兼容候选都允许变粗才写 2X2，否则输出 1X1。
  上一候选按反查位置读取，当前候选独立写入；不会把最终输出反复 `min` 后使 tile 永久无法变粗。
  flags bit0 表示兼容深度，bit1 表示启用时间钳制，bit2 表示 motion 有效，bit3 表示候选历史有效。
- 最终图与候选图各有两张 `R8_UINT` ping-pong；每个 tile 的两个当前输出都被完整写入。
  候选历史作为 `t2`，最终图为 `u0`，当前候选为 `u1`；输入视图由 native frameprep 管理。
  不兼容输入作废历史；启用钳制后的首次有效派发只建立候选，最终输出保持 1X1。
- 深度来源：**复制**主深度到一张自己持有的快照纹理（必须用同一格式 `D32_FLOAT`；
  换 `R32_FLOAT` 会直接 `format mismatch`）。HLSL 里按 `Texture2D<float>` + `Load` 读。
  - 复制发生在当前世界绘制完成、GUI 与清深度之前，供下一真实世界帧读取。
- 运动矢量来自速度通道（`D3D12Velocity.previousMotionView()`）。
  必须匹配 capture 时的实际纹理句柄；缺失时关闭 motion flag，使用 depth-only 分类，不把原因一律解释为通道未开启。
- 每帧顺序：native `BeginFrame` 固定本帧身份 → 兼容性检查 → 声明真实 depth/motion 输入 → Work Graph 派发 → 本帧地形绑定图像 → 世界完成时记录新深度快照。
- 挂点：`VanillaFrameCoordinator.worldPassStarted` 内的 `BeginFrame` 成功之后（`@Synchronized`）。以下任一情况直接返回：
  失败闩锁已置、VRS 非 AUTO、`[vrs] sri` 关、主深度不是可读的 GPU 纹理。
- 创建或派发失败设置失败状态；世界帧按统一 abort/reset 传播原错误。没有可用 SRI 时地形作用域明确选择 1X1。
- 该路径属于历史屏幕空间估计：保护边界与邻域检查能拒绝缺少历史支持的采样，
  但不能证明未出现在历史中的新表面或独立运动对象的当前可见性；motion 覆盖仍受实际生产者限制。
  实际收益和画质必须由场景与 GPU 采集确认，不能从派发成功推导。

### 3.4 组合器与作用域

D3D12 的着色率由两级组合器合成：stage0 处理基率与逐图元（`SV_ShadingRate`），
stage1 处理上一步结果与着色率图。枚举值：`PASSTHROUGH = 0`、`MIN = 2`（取更细的一档）。

| 着色率图是否在场 | stage0 | stage1 | 效果 |
| --- | --- | --- | --- |
| 不在场 | MIN | PASSTHROUGH | 只用逐图元距离档位，且与基率取更保守者 |
| 在场 | PASSTHROUGH | MIN | 逐图元档位不再参与，由图像与基率决定 |

在场时把 stage0 切到 PASSTHROUGH 的原因（源码注释 + 实测）：不切的话，
32–96 方块那一圈 1X2 会盖住图像，用户看到的是地平线一条边缘在闪。
D3D12 设备创建后会推一次并打 `VRS combiners = MIN / PASSTHROUGH.`。OpenGL 与 Vulkan 读取选项时不调用 native VRS。

- 组合器必须在 `SetShadingRateNow` **之前**设置：`RSSetShadingRate` 把基率与两个组合器
  一起写进命令列表状态。设置函数是幂等的（缓存上一次的值）。
- 作用域 `scope(ctx, location, body)`：
  - `rate <= 0` → 直接执行 `body()`，AUTO 之外零 native 调用。
  - 否则：尝试绑定已启用且就绪的着色率图 → 按实际绑定结果设组合器 →
    `D3D12SetShadingRateNow(ctx, rate)` → 执行 `body()` →
    `finally` 解绑图像 + `SetShadingRateNow(ctx, 1X1)`。
  - 计数 `scopedBatches / scopedImages / scopedRestores` 用于 F3 与回归对比：
    `scopedBatches` 应与 `scopedRestores` 同增；仅实际绑定图像时才增加 `scopedImages`。
- `hardReset(ctx)`：GUI 开始绘制前防御性复位（解绑图像 + 恢复 1X1），
  只在 VRS 非 OFF 时调用。界面不参与粗档位，避免 UI 文字被 2X2 糊掉。

---

## 4. 渲染比例

渲染比例是**视频设置里的滑条**（不再读模组的 toml），持久化在 `options.txt` 的两个键：
`dxrMcRenderScale`、DLSS 模式专用的 `dxrMcRenderScaleDlss`。

| 模式 | 最小 | 最大 | 步进 | 默认 | 档数 |
| --- | --- | --- | --- | --- | --- |
| 普通 | 25% | 400% | 25% | 100% | 16 |
| DLSS | 25% | 100% | 1% | 58% | 76 |

- **记账尺寸不变**：主目标的逻辑宽高（以及 GUI 的正交投影、每帧的尺寸比对）仍然按窗口算，
  只有真实的颜色/深度附件按百分比缩放（构造与 resize 两处 mixin）。
  渲染链的输出尺寸取自纹理本身（渲染通道的 `outputWidth/height`、blit 的 viewport/scissor），
  呈现时用线性采样器拉伸到 back buffer（独立的一次 texture→texture blit）。
- `appliedPercent`：附件**实际**按哪个比例建的。世界层的辅助目标（半透明、粒子、天气、云、
  后处理内部目标）必须按 `appliedPercent` 而不是滑条值分配，否则帧中间会出现
  「主目标 640×360、世界层 290×163」这种不一致，OIT 的深度范围 pass 会直接抛
  `Depth texture: size does not match expected attachment size`。
- 重建主目标**只能**用 `Minecraft.schedule`，不能用 `execute`：后者在渲染线程内联执行，
  会把本帧仍在使用的深度纹理关掉（`IllegalStateException: Depth texture is closed`）。
  重建就是拿窗口尺寸再调一次 `gameRenderer.resize`（它会无条件 destroy + create 附件）。
- `scaled(value)`：比例 100% 或 `value <= 0` 原样返回；后端不是 D3D12 时
  **只 warn 一次**并原样返回（GL 呈现按窗口尺寸读主目标会报 `Source texture … is not large enough`）。
- 放大（> 100%）时附件维度用设备的 `maxTextureSize` 封顶；
  放大只做线性采样，没有盒式降采样，所以超采样档会偏软、边缘有轻微闪烁。
- DLAA 锁：锁定时比例恒 100，且所有入口（滑条、程序化设置、DLSS 切换）都必须经过同一个
  `setPercent` 才能生效；切换 DLSS 模式时若正被锁，不能把用户记忆值写成 100。
- 超分门面在「需要 100% 自愈」时用 `setPercentAtFrameBoundary()`（内部就是 `schedule`），
  避免在渲染线程中途改尺寸。

### 4.1 地形 mip bias（渲染比例 → 采样质量）

地形图集是**低分辨率渲染 + 上采样**最容易露馅的地方：比例一降，屏幕像素对应的图集纹素变少，
mip 会选得偏高（更模糊）。

- 公式：`bias = log2(renderScale) - 0.5`，夹到 `[-16, 0]`（只往清晰一侧偏，不会更糊）。
- 生效条件：
  - 超分必须处于开启状态；
  - `scale >= 1.0` 且只有 DLSS（不是 DLAA）时才需要偏置；
  - `bias == 0` 时**原样返回原采样器对象**（保持身份不变，原版 sampler 缓存与生命周期照旧）。
- 缓存键：`(addressModeU/V, minFilter, magFilter, maxAnisotropy, maxLod, bias)`；
  被替换掉的旧采样器进 `retired` 列表，不当场 close（上一帧的命令列表可能还在用），
  由设备侧统一 `release()`。
- 只挂地形（`ChunkSectionsToRender`）的采样器参数，**不能改全局采样器缓存** ——
  否则 GUI、实体、字体一起变糊。

---

## 5. 失效与回退一览

| 位置 | 失效表现 | 回退 |
| --- | --- | --- |
| 地形能力查询 | mesh / WG Tier 1.0 / SM 6.9 不满足 | 地形开启时在设备创建阶段拒绝启动 |
| 原版 MDI 路由 | 原版 indirect 能力不可用 | D3D12 地形开启时明确拒绝，不能绕过工作图 |
| 工作图生成 | 缺 camera / matrix uniform，或生成失败 | 所需图不可用，预热/绘制校验拒绝 |
| WG / visible MS | 创建失败 | 明确报告错误，不自动切换 |
| 段表 / meshlet 表 | 任一段缺数据 | 整批返回 null（不部分派发） |
| VRS 预检 | native 拒绝 | 恒 1X1（一次性闩锁） |
| 着色率图 | 任一步失败 | 永久自关，退回逐图元距离档位 |
| 着色率图 | 相机跳变 / 进出世界 | 强制全细一帧，历史作废 |
| 渲染比例 | 后端不是 D3D12 | warn 一次，比例不生效 |
| 地形采样器 | bias 为 0 | 返回原采样器对象 |

---

## 6. 耦合点（两块机制在哪里互相影响）

1. **mesh 的逐图元档位是 VRS 侧算出来的。** MS 自己不读配置，`gVrsBand` 的四个 float
   来自 `D3D12VariableShadingRate.msBand()`，每批次上传。VRS 为 OFF 或 native 拒绝时启用位为 0，
   逐图元档位随之失效 —— 但 `SV_ShadingRate` 能否写入仍由「能否解析出相机 uniform」单独控制，
   两个条件相互独立。
2. **图像在场时逐图元档位被主动放弃。** 3.4 的 stage0 = PASSTHROUGH 意味着「图像优先于距离带」。
   所以开 `[vrs] sri` 之后，`terrainNearBlocks` / `terrainFarBlocks` 不再是唯一的档位来源。
3. **渲染比例与 VRS 是乘法关系，且都作用于屏幕像素。** 比例降到 58% 时屏幕像素约剩 1/3，
   再叠 2X2 就等于每 2×2 个（已经变少的）像素只算一次着色 ——
   这就是 `terrainRateCap()` 在超分开启时把上限压到 1X2 的原因。
4. **着色率图的网格随渲染比例变化。** tile 数由渲染目标的宽高算
   （`(w + 15) / 16`），所以改比例会重建图像与深度快照，历史需作废（走强制全细）。
5. **地形 mip bias 只跟着渲染比例走，与 VRS 无关。** 调 VRS 不会顺带改变采样清晰度。

---

## 7. 观测与取证

- F3 调试行（VRS 条目）：`VRS: OFF (no RSSetShadingRate) | caps …`、
  `VRS: AUTO unsupported by this device (staying 1X1)`、
  `sri 512x288@2560x1440 imgs=… clamp=on <cap>` 或 `<cap> near=32 far=96`，
  末尾带 `batches=… restores=…`。`imgs` / `restores` 不跟 `batches` 同增就是作用域泄漏。
- 关键日志：
  - `mesh support=… reason=…`（能力查询，带 native 给的原因字符串，缓冲 512 B）
  - `MDI terrain candidate '…' terrain=… rate=…`（名字白名单取证）
  - `Terrain requirements unavailable: …`（设备创建时列出缺失能力）
  - `Terrain Work Graph requires vanilla indirect draw support`（原版路由能力不满足）
  - `Terrain Work Graph inputs or pipeline are unavailable`（批次捕获、容量或管线缺失）
  - `main render target attachments <w>x<h> -> <w>x<h> (renderScale=<n>%)`
  - `VRS combiners = MIN / PASSTHROUGH.`（启动时推一次）
- 行为验证不进入游戏启动链；需要验证资源状态、工作图或回读时，使用 `src/probes/` 下的
  独立探针，并把硬件/场景结论记录在对应报告中。

---

## 8. 配置项

以下都在 `config/dxr_mc-client.toml`。

| 表 | 键 | 默认 | 含义 |
| --- | --- | --- | --- |
| mesh | `terrain` | `true` | 启用时强制 MDI/WG 地形路径并检查硬能力；关闭时保留原版 indexed-indirect 路径，不作为 Work Graph 失败回退 |
| mesh | `terrainCull` | `false` | 热更新工作图常量；开启时做 section/meshlet 视锥与 6 向背面掩码剔除 |
| mesh | `quadsPerMeshlet` | `16` | 可选 16/32/64，只影响新上传几何；旧几何保留原组大小，混合批次选择足够容量的 PSO |
| vrs | `terrainNearBlocks` | `32.0`（0..512） | 比这更近的段恒 1X1 |
| vrs | `terrainFarBlocks` | `96.0`（0..2048） | 远带的起点，应明显大于近带（约取视距一半可让 2X2 边缘避开地平线） |
| vrs | `sri` | `true` | 每帧生成 Tier 2 着色率图；关闭后只剩逐图元距离带 |
| vrs | `sriEdgePermille` | `50`（0..1000） | 判为边的深度对比阈值，1000 = 关闭该项 |
| vrs | `sriMotionPixels` | `8`（0..256） | 判为运动的像素阈值，仅在速度通道开启时生效 |
| vrs | `sriTemporalClamp` | `true` | 连续两个兼容候选才变粗；使用独立候选历史 |

另外两项在**视频设置**里，不写进 toml：渲染比例滑条（`options.txt` 的 `dxrMcRenderScale`
/ `dxrMcRenderScaleDlss`）与 VRS 档位（`options.txt` 的 `dxrMcShadingRate`）。

---

## 9. 文件导航

路径相对于 `Illusion\src\main\kotlin\io\github\dxegp\`。

| 文件 | 一句话职责 |
| --- | --- |
| `render/terrain/mesh/D3D12MeshShader.kt` | 唯一的能力查询出口：12_2 + mesh tier ≥ 1 + DXC 是否齐备 |
| `render/terrain/mesh/D3D12MeshletBuilder.kt` | CPU 单遍切 meshlet：量化 AABB、方向掩码、16 B 打包 |
| `render/terrain/mesh/D3D12MeshletResidency.kt` | 静态 DEFAULT atlas 的驻留、压缩增长与 checked-copy 发布 |
| `render/terrain/mesh/D3D12MeshletShader.kt` | 生成 MS/AS 的 HLSL 文本（AS 剔除、算术索引、可选的逐图元档位） |
| `render/terrain/mesh/D3D12TerrainWorkGraph.kt` | 能力与 MDI 路由策略、节点源码组装、候选准备与绘制租约 |
| `render/terrain/mesh/D3D12MeshDrawCapture.kt` | 捕获原版每帧的 MDI 段列表，拼出段表与 meshlet 表 |
| `render/terrain/mesh/D3D12MeshVertexDecode.kt` | 把 VS 输入结构逐字段翻译成 ByteAddressBuffer 解码代码 |
| `render/terrain/mesh/D3D12SectionGeometry.kt`、`D3D12SectionGeometryOwner.kt` | 每个已编译网格的图层快照、代次与退休 |
| `render/terrain/D3D12TerrainSampler.kt` | 地形图集专用 mip LOD bias（随渲染比例与超分状态） |
| `render/vrs/D3D12VariableShadingRate.kt` | VRS 选项、距离带、作用域、组合器、F3 文本、options.txt 持久化 |
| `render/vrs/D3D12ShadingRateImage.kt` | Tier 2 着色率图：16×16 tile 的逐帧 compute、ping-pong、失败闩锁 |
| `render/resolution/D3D12RenderScale.kt` | 渲染比例滑条、附件尺寸换算、主目标重建、`options.txt` 两个键 |
| `d3d12/command/D3D12RenderPassBackend.kt` | 地形识别、VRS 作用域包裹、meshlet 派发与前置条件检查 |
| `d3d12/device/D3D12Device.kt` | 地形工作图与 visible MS 预编译入口；地形采样器 `release()` 调用点 |
| `d3d12/device/D3D12AdapterInfo.kt` | 设备能力字段：`shadingRateTier` / `shadingRateTileSize` / `additionalShadingRates` |
| `config/D3D12Settings.kt` | 把 `IllusionConfig` 解析成 `meshTerrain` / `meshTerrainCull` 等属性 |
| `config/IllusionConfig.kt` | 配置定义与注释（`[mesh]` / `[vrs]` / `[debug]` 三张表） |
| `client/settings/D3D12VideoSettingsContent.kt` | 视频设置第四组里注册渲染比例与 VRS 两个控件 |
| `diagnostics/D3D12VrsDebugEntry.kt` | 把 VRS 那一行挂进 F3 |

---

## 10. 文档维护

- 本文的事实来源只有上面列出的源码，**不要**在这里引入设计草案、工单编号或仓库外的资料；
  需要解释「为什么」而源码没写清楚时，就写「代码中未明确」，不要补故事。
- 改动下列任一处请同步本文：
  - `D3D12MeshletBuilder` 的 `QUADS_PER_MESHLET` / `VERTEX_STRIDE` / 方向位定义 / 量化系数；
  - `D3D12MeshletShader` 的 `THREADS` / `MAX_PRIMITIVES` / `slack` / 载荷大小 / 描述符布局；
  - `D3D12VariableShadingRate` 的档位枚举、`terrainRateCap()`、白名单与组合器切换条件；
  - `D3D12ShadingRateImage` 的 `TILE`、`EDGE_PERMILLE`、`MOTION_PIXELS`、跳变阈值；
  - `D3D12RenderScale` 的比例梯度、`appliedPercent` 语义、DLAA 锁；
  - 两张配置表的默认值与范围（第 8 节）。
- 新增数值时请写「常量名 + 值 + 单位」，只写值会在下一次改动后变成谣言。
- 变体选择（2.6）与失效表（第 5 节）必须保持一致：所选变体不可用时明确报告错误。
- 若某个结论来自实机观察而不是代码（例如「2X2 叠 58% 会全屏跳」），
  请标明是实测结论，别让它读起来像常量推导。
