# 26.3 地形模组兼容性检查

加 `-OitReadback` 单独运行 `OitReadbackProbe.java`。进入世界 60 tick 后连续六帧在黑底前绘制测试四边形，从主颜色附件读取中心像素。检查红蓝两层正反序、等深、前层完全遮挡、纯加色和空像素，各通道允许 2 级舍入误差。该检查独立运行，不与混合几何测试同时加载。

默认用 D3D12 开发客户端运行。检查向 `AddSectionGeometryEvent` 的 SOLID 和 TRANSLUCENT 缓冲各追加一个 quad。事件回调从可见区块读取已安装几何，分别核对方块与追加几何、流体与追加几何同层时，追加范围恰有四个顶点，原版和压缩几何的索引计数也一致。

连续 12 帧核对 `SubmitCustomGeometryEvent`、`AfterOpaqueBlocks` 和 `OitTranslucent` 的回调顺序。在实体提交队列生成自定义几何，在不透明和三个透明阶段分别使用事件给出的实际 RenderPass 提交 indexed draw。脚本保存每帧事件、两种混合区块的计数以及实载 DLL 的哈希。用户在对应场景观察画面中的几何和透明合成。

从 Illusion 工程目录执行 `gradlew.bat compileKotlin compileJava copyNative processResources`。使用本工程已经生成的开发客户端 Java 参数文件，保留其中的 `--quickPlaySingleplayer` 存档名。种子游戏目录应包含 `config`、`saves`、`options.txt` 和 `dxrmc` 运行库。玩家进世界时须能看到同时包含草地和水的地形，且这两种方块位于 Y=48–111。脚本复制种子目录并在结果目录中启动客户端，关闭原版改进透明选项，验证 D3D12 独立接管。将结果目录指定到工作区的 `temp`。

```powershell
.\src\probes\terrain_compat\run.ps1 -ClientArgs $clientArgs -SeedGame $seedGame -ResultsRoot $resultsRoot -Java $java
```
