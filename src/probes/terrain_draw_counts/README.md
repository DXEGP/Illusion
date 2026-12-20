# 接管地形的原版命令计数

在 Illusion 工程中运行。需要 Java 25、已生成的 NeoForge patched Minecraft JAR 和 Gradle 缓存中的 ASM。

```powershell
.\src\probes\terrain_draw_counts\build.ps1 -Jdk $jdk -OutputDirectory $outputDirectory
```

构建时用原版 `IndexedDraw` 检查 20 B 的间接命令和重复提交是否归到对应图层，覆盖全接管与同层混合提交。把脚本输出的 `-javaagent` 参数加入 D3D12 客户端的 JVM 参数，按[固定路线](../terrain_validation/README.md)进世界，正常退出后读取 `terrain-draw-counts.csv`。计数与帧耗时分开采集。

每行对应一次提取中的一个地形层，`indirect` 标识原版提取入口。旧路径在 `Extraction.add` 返回后累计接管条数。驻留区域路径按 `ResidentBatch.add` 前后的 `drawCount` 差值累计，同一条记录重复访问只计一次。`Dispatcher.captureResident` 返回成功时记录对应的 `SectionMesh` 对象和图层，原版构造 `IndexedDraw` 时用这两个值检查同一条几何是否重复提交。间接命令字节按每次 `IndexedDraw.write(ByteBuffer)` 的缓冲位置差值累计。

`accepted > 0` 的采样窗中，`acceptedIndexed` 与 `acceptedBytes` 应为零。同层的原版保留绘制进入 `indexed` 与 `bytes` 总量。`UNATTRIBUTED` 表示计数无法归属，需检查当前版本的注入点。`indirect=false` 只覆盖原版直接入口。
