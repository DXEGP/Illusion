# 地形节点融合 GPU 检查

在 `rebuild/Illusion` 运行 `./src/probes/terrain_nodes/run.ps1 -NativeRoot ../MCDR`。脚本使用指定 native 工程的 Release DLL 和开发目录中的 Agility/DXC runtime，另起独立 GPU 测试进程。`-RuntimeDirectory` 可指定运行库目录。

程序比较生产两节点 `terrain_workgraph.hlsl` 和测试用五节点 `five-node-reference.hlsl`。生产 `SectionEntry` 更新 section 表并直接派发可见区段，`MeshletRange` 用 wave 前缀计数为可见 meshlet 连续分配输出。旧的三节点实验保存在 `fused-candidate.hlsl`。通过真实 C ABI 创建 state object、上传候选与 atlas、DispatchGraph、等待 fence 并读回 visible。旧新图分别编译背面剔除开/关两种变体，各执行 21 个场景：0/1/63/64/65/129 项、整组剔除、混合方向/非轴向/无界、runtime cull 关闭、远处 meshlet/section、多 section、65 个 section 跨组尾部、容量恰满和溢出。比较实际计数、overflow bit 0、原样 section 表、无序 work 集合、重复项、未写区与末尾 canary。溢出时各自保留的前缀允许不同，但每项必须属于预期集合、无重复且不越界。

合批图分别检查 1 到 4 个页槽。一次派发提交多条 32 字节入口记录，记录按非页槽顺序提交。各页使用不同的候选、atlas 和容量，核对每页 section 表、可见集合和溢出。只提交两个页槽的四槽变体同时核对空闲页整段保持原值。生产批量 ABI 另测两页各自输出与同一图层跨多组复用深度金字塔。

整层入口在 Resource Binding Tier 3 设备上用一次派发检查九页。测试在 GPU 上逐字核对各页 section 表，并继续执行生产间接参数终结器。V5 检查缺少 region 数据时拒绝录制、被完全遮挡的 region 不写 section 行、跨近裁面的 region 和含无界几何的 region 按 section 处理。还覆盖跨线程组的 section 尾部与单页溢出。

V6 模式 2 把 section 和 region 表上传到 DEFAULT heap，三页共享带非零偏移的 atlas 和 BFS backing。开启、关闭 Hi-Z 各提交六次，轮换 BFS 切片，逐帧核对可见计数、section 原始下标和 float fade。后三次检查持久描述符写入增量为零。覆盖空层、可变组长、位图两半、真实 D32、无界几何、截断的 region 与 BFS 表以及越界的 fade 下标。

压缩页迁移检查用 `mcdr_dx12CopyBufferChecked` 把三个 20 B 顶点从默认堆源页的 340 B 偏移搬到目标页的 620 B 偏移。旧帧先录制并跨迁移保留对源页的引用，待迁移完成、源页请求释放以及新帧完成后提交。分别在各自的 encoder fence 完成后读回整页，校验新旧顶点和迁移范围两侧的哨兵数据；日志记录上传、迁移、新帧及旧帧的 fence 值。

另外用独立的 64 线程 broadcasting WG 报告实际运行的 `WaveGetLaneCount()`。只给离线编译副本的 `MeshletRange` 增加 `WaveSize(32)`/`WaveSize(64)`，分别编译；不创建或派发这两份强制波宽变体。独立 Hi-Z 检查经生产 terrain ABI 创建 63×37 的 D32 附件，执行复制、逐级归约、地形 WG 和 Initialize/Finalize，再读回可见数和溢出位。场景覆盖完全遮挡、单像素洞、前方、等深、禁用、近裁面、越界及 V5 根描述符分组复用同层深度。独立 Hi-Z 检查到此结束。

计时复用真实 query pool ABI，在同一录制里交替旧新次序，各 16 次。三个输入分别是 16×4096 全可见、16×4096 每 64 项仅存活 1 项、1024×1 小 section；候选、atlas、容量相同。timestamp 范围含 DispatchGraph 与既有 UAV barrier，初始化 copy 在计时前，结果读回在 fence 完成后。每图先做一次不计时 warmup，报告保留每次原始值、最大值和中位数。每次原始计时保存在 `timings.csv`。游戏内总体速度、动态观感与其他 GPU 的波宽需分别确认。

`timings-hiz-region.csv` 比较同一份 4096 section 输入逐 section 派发和按 region 派发的 GPU 时间。用预填充的等深金字塔分别模拟完全遮挡和全部可见。真实 D32 与深度归约由上述功能测试覆盖。

每次输出位于 `build/reports/workgraph/terrain-nodes/<时间>/`，包含构建与 GPU 日志、DLL/source SHA-256、实际送给 DXC 的 HLSL、DXIL 和原始计时。程序只在 fence 成功等待、context 销毁后释放查询池；等待失败交由进程退出保留资源。

整层绘制另建 64×4 的颜色附件。三页共用顶点缓冲的不同切片，其中两页可见，一页为空。首次准备三页共写入两个输出描述符。使用原版光栅附件声明按清屏、加载两个 pass 录制，通过 V3 共享常量前缀准备整层，回放管线与图层命令执行间接 mesh 绘制，等待 fence 后读回三处像素。检查范围总数多一项或少一项、错误顶点偏移、越界范围和已释放的图层句柄。

使用 `-PairsOnly` 可运行针对性对照：每轮只录制一对旧/新 dispatch，提交并等待 fence，再开始下一轮；保留 `pair-submission-lifecycle.csv` 的录制序号、query 和完成 fence。该模式只重复 dense/sparse 两组，不覆盖完整正确性矩阵。
