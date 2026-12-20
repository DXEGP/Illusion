# 普通绘制的描述符检查

在 `rebuild/Illusion` 运行 `./src/probes/draw_descriptors/run.ps1`。脚本用 Visual Studio 的 x64 C++ 工具、`../MCDR/target/x64_Release/` 的 DLL 和导入库，以及 `run/dxrmc/` 中的 Agility 和 DXC 运行库。`-NativeArtifacts` 和 `-RuntimeDirectory` 可覆盖对应目录。工作区 `temp/draw-descriptors/` 保存实际加载的 DLL 校验值、编译日志和 GPU 日志。

同一 encoder 连续提交六帧，按 A/B/A 顺序采样纹理并切换 CBV 偏移。第四列使用另一条声明 15 个 CBV 的管线，读取末尾 CBV 和非连续的 t35。其间插入一次使用三个 SRV 的 compute，随后通过命令流设置裁剪、绘制、结束 pass。等待最后一帧 Fence 后逐像素核对所有输出。首帧另绑定 272 个不同的纹理视图。
