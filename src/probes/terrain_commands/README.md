# 地形间接命令分段检查

执行 `./src/probes/terrain_commands/run.ps1`。脚本使用已有 GraalVM 25.1、缓存的 Kotlin 2.5 RC 和项目编译输出，不下载依赖；结果写入 `build/reports/workgraph/terrain-command-ranges/`。

用真实 section 顶点输入检查 17 个 quad 的分组与换代。通过生产 `Extraction` 按层和顶点缓冲分组，核对每批 section 顺序、局部编号及帧结束后分配的释放。测试只替代 native buffer 分配边界。

脚本先将受影响的生产源码与检查程序编译到独立目录，再运行检查。它不加载 native DLL、不运行 GPU、不启动游戏；GPU 可见表、间接绘制和资源 fence 行为由对应的独立检查负责。
