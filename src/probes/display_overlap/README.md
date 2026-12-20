# 显示帧交叠和取消验证

在有 D3D12 GPU 的 Windows 上，从 Illusion 工程运行。先编译 `compileKotlin compileJava`，并将开发版 `MCDR.dll`、`D3D12Core.dll`、`dxcompiler.dll`、`dxil.dll` 放在 `run/dxrmc/`。JVM 测试用 PATH 上的 Java 25 或更新版本，ABI 测试用 Python 3。

```powershell
.\src\probes\display_overlap\run-cancellation.ps1
python src/probes/display_overlap/run.py
```

`run-cancellation.ps1` 分别用独立 JVM 调用同步和异步的生产帧协调器、交换链后端、命令编码器和真实 MCDR。宿主只提供尺寸、GUI 入口和设备接线。同步测试先在首帧提交前取消，再提交一帧、跳过 Present 并打开后续命令列表。取消后 context fence 前进，显示回执保留较早的提交 fence。

异步测试在未配置的 surface 上触发延迟获取失败，用已配置的隐藏交换链保持异步提交，再从生产 `present()` 入口走跳过路径。测试核对回执已消费、获取失败仍能上报，接着用已配置的 surface 完成下一帧。

`run.py` 通过真实 DXGI 交换链检查五次同步、五次异步的交叠录制、按序回执和退出清理。它还检查无 blit 的异步提交返回 `NOT_CALLED`，保留原提交 fence、输出帧数为零，并可继续呈现下一帧。两个测试均独立于游戏运行。

JVM 脚本在工作区 `temp/display-cancellation/` 下保留日志。`-SubmissionMode SYNCHRONOUS` 或 `ASYNCHRONOUS` 可只跑一种模式。`-NativeDirectory` 可指定另一份 DLL 目录，`-CoordinatorClasses` 可优先加载对照用的已编译 Coordinator 类。
