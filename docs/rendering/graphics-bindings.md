# 图形绑定与 root constants

图形管线的 push constants 使用 `b0,space1`，普通资源使用 `space0`。Naga 输出 block 大小、成员偏移和类型；JVM 校验 vertex/fragment 布局及 pipeline 声明后创建 native 根签名。单块上限 128 字节，大小须为 4 的倍数；native 同时检查整个根签名不超过 64 DWORD。Mesh 变体追加常量参数，不改变 b8/b9 和 t14–t16 的既有参数位置。

`pushConstants(ByteBuffer)` 精确复制 remaining 字节，不移动调用方 position/limit，不解释字节序。切换到不同布局时撤销旧快照，缺少、过短或过长的数据明确失败。兼容的 flipY、宽线和 mesh 变体共享逻辑 pass 的常量；draw 前重放。

Naga immediate block 当前支持标量、向量和结构体成员；数组由 Naga validator 明确拒绝。预处理不得给 `layout(push_constant)` 添加普通 UBO binding。vertex/fragment 声明当前要求完整布局相同，只有一阶段声明时以该布局为准。

普通 draw 在 native 消费绑定时检查命令列表状态。Work Graph、compute 或外部 SDK 改写状态后，native 按当前管线恢复图形根参数、视口、裁剪和输入装配。JVM 只在绑定或管线变更时提交描述符包。图形 push constants 仍按所选布局校验。

普通 VS/PS 使用项目统一的图形 profile，当前为 `vs_6_9` 和 `ps_6_9`。SM 6.6 引入了描述符堆直接索引。普通管线共享设备级 63 DWORD 根签名。按声明顺序分别密排 CBV 与 SRV。前 14 个 CBV 直接绑定，额外 CBV 使用从 b14 开始的表。纹理视图创建时取得全局 SRV 索引，typed buffer 以偏移、长度和格式区分视图。着色器通过位于 b0/space2 的索引块读取 ResourceDescriptorHeap。每个命令上下文按三个提交槽保存上传页，槽位 Fence 完成后才从页首重新写入。

普通 Pass 把管线、裁剪、绑定、常量和绘制写入 encoder 复用的堆外命令流。纯普通 Pass 在结束时一次回放；插入时间戳、地形或外部录制操作时，先回放前面的命令，再执行该操作。

普通批量绘制从 `IntBuffer` 的当前位置读取，按小端写入命令流。每个非索引绘制消耗两个整数（首顶点、数量），每个索引绘制消耗三个整数（首索引、数量、基顶点）。打包输入只消耗本批参数，保留尾部数据。分列输入在 encoder 内复用交错数组，索引字节偏移按索引宽度校验后转为首索引。运动矢量录制单独使用三整数格式。

验证包括实际 b0/space1 红/绿像素输出、插入 compute 后恢复图形状态、错误长度与上限拒绝，以及 Naga 声明、成员布局、寄存器冲突测试。地形生产 WG/间接 MS 探针在新根签名实现上重新通过；含自定义 vertex push constants 的 terrain WG 语义尚未验证。
