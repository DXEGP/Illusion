# 地形测试与性能对照

以下命令在 `rebuild/Illusion` 执行。测试按改动选择。保存基线与候选各自的 Illusion/MCDR 修订、未提交差异、实际加载的 DLL 和模组哈希，方便另一份检出复跑。

## 行为检查

```powershell
.\gradlew.bat compileKotlin compileJava
.\src\probes\terrain_commands\run.ps1
.\src\probes\terrain_atlas\run.ps1
```

两个脚本用当前检出的 Gradle runtimeClasspath，离线执行时须已有项目依赖、编译输出和各脚本列出的 JDK、Kotlin 编译器。地形批次检查验证生产提取的分组、次序和帧清理。图集检查以可控 ABI/fence 驱动生产驻留代码，验证跨提交读取、扩容、失败回滚和退休。两者的非零退出码表示检查失败。[命令分段](../terrain_commands/README.md) · [描述符图集](../terrain_atlas/README.md)

改变 shader 或 native 提交时构建 Release x64，在 Illusion 执行 copyNative，再运行相关实机检查。`terrain_nodes` 可测真实 GPU 的图 dispatch 时间。涉及 Mixin、模组回调或后端选择时，用对应客户端验证，分别记录 D3D12、GL、VK 的结果。地形分页落地后，增加混合来源区块重建时搬页、旧帧读取、切世界及屏幕外光追几何的检查。OIT 用重叠玻璃、水、粒子和模组提交核对阶段与合成次数。人工观察记录场景、路线、现象。[GPU 节点检查](../terrain_nodes/README.md)

后端隔离检查使用独立游戏副本。新建副本时将 `options.txt` 的 `startedCleanly` 设为 `true`，复用前检查该值和 `preferredGraphicsBackend`。原版检测到上次启动未完成时会把 Vulkan 重置为 `default`，优先尝试 OpenGL。保留启动前后选项，按日志 `Using graphics backend` 核对实际后端，进世界后检查进程模块。Vulkan 和 OpenGL 进程应无 `MCDR.dll`。实际后端与请求不符时判为失败。

## Profiler 与 baseline

26.3 的[固定路线包](route/pack.mcmeta)用于专用单人主世界副本。把整个 `route` 目录复制到副本的 `datapacks/`，进世界后执行 `/function terrain:start`。函数切换旁观模式并改写测试区方块，需要恢复起始方块时使用同一份原始存档。服务器日志中 `DXRMC_ROUTE` 的 begin/end 给出三个各 200 tick 的采样窗：每 tick 沿 X 移动 4 格，跨 X/Z 区块边界编辑石块，从固定位置观察三层玻璃和水。用日志的实际时间截取每一段。

启动脚本按场景和后端复用专用游戏目录、存档和运行库，只给每轮结果新建目录。新建游戏目录后的第一轮单独记录，固定缓存条件后再对比后续轮次。

Windows DXGI ETW 可采集 CPU 侧 Present 间隔。关闭 FG，按客户端 PID、同一交换链筛选成功的非 TEST Present，按线程配对开始与结束。只取两个起点都在同一场景内的间隔。保存 ETL、日志、窗口尺寸和导出 CSV，记录 tracerpt 的 Total Events Lost 和窗口尺寸变化。部分丢失的单轮采集可作起始参考；漏记 Present 会拉长相邻记录的间隔，解读尾延迟时应注明。

1. 选同一存档、资源包、路线和编辑序列。高速飞行加载新区块观察上传压力；沿区块边界连续编辑观察局部重建与搬迁；多层玻璃和水面观察 OIT。冷启动、热缓存、资源重载分开记录。建议交替采集至少三轮，保留每轮样本数，固定暖机及截取区间。
2. 固定实际设备、驱动、后端、世界与显示尺寸、SR、OIT、帧节奏及采集开销。测地形开销时关 FG；专测 FG 时从原始轨迹识别对应的真实渲染帧。改变 OIT 算法的端到端结果单独标识。JFR 用于 JVM 分配、编译与锁等待；内置 D3D12RenderProf 每 300 帧报告均值，用来找 CPU 热段，不能从均值还原尾延迟。
3. Windows 用 WPR 同录 CPU 和 GPU ETW，配合 JFR 栈和 WinDbg 加载同一构建的 DLL、PDB。按进程和场景时间对齐线程切换、Ready、Present、GC 和 JVM 调用，分别记录事件丢失和缺测。不要启动附加 PIX 或 Nsight。原生光栅对照关闭 AA、超分、帧生成、时域和 Reflex，保留 `inactivityFpsLimit:"never"`，明确记录手动上限及垂直同步。GPU 阶段计时单独开启 `debug.profiling` 和 DEBUG 日志，不混入对照。compare.py 接受带表头的 UTF-8 CSV，每行一个真实渲染帧。
4. 在同一采样窗口另外记录上传／搬迁字节、显存峰值、可见与候选 meshlet 数和各 GPU 阶段时长。真实计数器随相应渲染工作包实现；缺失时记录缺测。使用同版本多轮抖动评估差异，判断页大小和 region 大小的收益。

## 比较两个版本

每组导出旁建一份 UTF-8 JSON。下例展示清单格式，字段值按实际采集填写。每轮 CSV 的路径相对于该清单。对照两侧使用相同的 run ID；构建标识与实际样本允许不同。

```json
{
  "schema": "terrain.frames.v1",
  "build": "Illusion/MCDR revisions and artifact hashes",
  "column": "FrameDurationMs",
  "conditions": {
    "scenario": "border-edit", "world_route": "save-hash/route-v1",
    "cache": "warm", "gpu": "adapter", "driver": "version",
    "backend": "d3d12", "resolution": "2560x1440", "render_scale": "1.0",
    "resource_pack": "pack hash", "oit": "implementation/version",
    "sr": "off", "fg": "off", "frame_pacing": "vsync off, uncapped",
    "capture_source": "WPR GPU / DxgKrnl 184", "metric": "real_frame_interval_ms"
  },
  "runs": {"01": "route-01.csv", "02": "route-02.csv", "03": "route-03.csv"}
}
```

条件值用非空字符串，可增加画质、采样窗口、CPU、电源和日志设置等字段。GPU 整帧测量使用 `gpu_frame_duration_ms`。保留原始 capture 可核查 CSV 来源。

```powershell
python src/probes/terrain_validation/compare.py --baseline baseline/manifest.json --candidate candidate/manifest.json
```

结果是 JSON，列出每轮帧数、线性插值 P50/P95/P99、候选减基线的毫秒差以及各配对轮差值的中位数。负数表示该分位耗时下降。不同条件、未配对的轮次、空数据、缺列和非正或非有限样本返回非零；阈值由实测重复性决定。测试工具的合成样本须单独标记，性能报告引用实际采集。

区块遮挡检查要分别记录 BFS 可达区块、进视锥并进入绘制提取的区块、WG 候选及通过深度测试的 meshlet。缺测项留空。固定相机观察封闭洞穴、开洞、重新封堵，再跨区块边界编辑和飞行进未构建区域。Hi-Z 对照覆盖一像素洞、深度相等、跨近裁面、奇数尺寸和相机瞬移。两边用相同路线与画质，记录金字塔生成耗时、WG 派发次数和时间、draw 时间及真实帧间隔。

额外计数与性能采样分轮运行。[地形命令计数](../terrain_draw_counts/README.md)记录接管层的原版命令构造与写入，[模组兼容检查](../terrain_compat/README.md)记录追加几何与渲染阶段回调。
