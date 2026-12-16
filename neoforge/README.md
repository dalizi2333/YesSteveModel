# NeoForge 26.1.2 本地玩家渲染实验

这个 Fork 在本目录单独构建客户端模组，读取上游 YSM 文件夹模型的几何和第一张基础色贴图。根目录继续构建原来的 1.20 工程。这里的客户端没有加载上游的 Java 和 native 运行时，模型格式仍可能随上游变化。

## 试用

在独立测试实例中使用 Minecraft 26.1.2、NeoForge 26.1.2.126、Java 25 和适配该版本的 Flywheel 1.0.7。把 Flywheel 与本目录构建的 YSM JAR 一起放进 `mods`，不要同时装其他同 ID 的 YSM。请保留上游的[测试和备份注意事项](../README.md)。

1. 在实例内创建 UTF-8 文本文件 `config/yes_steve_model/active.txt`。填入一行 `@example` 可启用内置的 [CC0 Steve 示例](../src/main/resources/assets/ysm/builtin/misc/2_steve/ysm.json)。
2. 试自己的模型时，将包含 `ysm.json` 的文件夹放到 `config/yes_steve_model/custom/`。例如文件位于 `custom/alex/ysm.json` 时，文本只填 `alex`。保留清单引用的相对路径。
3. 进世界后用 F5 切换视角。修改配置或模型后用 F3 + T 重载。清空或删除选择文件再重载可恢复原版。

读取清单中的 `files.player.model.main`、可选的 `files.player.model.arm`、`files.player.texture[0]` 的路径或 `uv`，以及 `properties` 下的宽高缩放。支持首个 Bedrock 几何的立方体、盒式和逐面 UV。主模型和每条独立手臂各自最多 128 根骨骼。单份 JSON 上限 8 MiB，PNG 上限 32 MiB、每边最多 4096 像素。加载失败时保留原版，修好文件后可重载。

## 渲染范围

- 第三人称只替换本地玩家站立和潜行时的身体。头部、步态和潜行由基础姿态驱动，手臂可读取宿主装备层使用的旋转。手持物、装备和名牌继续由原版绘制，非标准比例的模型可能与装备错位。
- 第一人称按 `LeftArm` 和 `RightArm` 子树分别替换宿主请求绘制的手臂。缺少对应子树时保留该侧原版手臂。手持物沿用原版的显示规则。
- 加载时烘焙带骨骼索引的静态顶点，使用 Flywheel 的缓冲区和目标绑定。每帧 CPU 计算骨骼矩阵，GLSL 顶点着色器变换位置和法线。每根骨骼上传 128 字节。这里使用独立的绘制通道，未接入 Flywheel 的通用资产会话和实例批处理。
- 完全透明的像素被丢弃，不透明像素写入深度。半透明像素在单次模型绘制内使用加权混合顺序无关透明（WBOIT），与主目标共享深度。它近似合成同一模型内重叠的半透明面，无法统一排序水面、粒子和其他实体。
- 需要 OpenGL 3.3 和独立混合能力（OpenGL 4.0 或 `ARB_draw_buffers_blend`）。检测到外部光影包、目标不兼容或硬件能力不足时保留原版。
- 尚未迁入 YSM 动画控制器、Molang、物理、换装界面、联机同步、远端玩家、容器和加密模型。当前只采样基础色与 alpha，未接入 PBR 通道。

## 构建和验证

从仓库根目录进入本目录运行。默认从同级的 `Flywheel-gpu-item-vertices/neoforge/build/libs/` 读取 `flywheel-neoforge-1.0.7-mc26.1.jar`，也可以给每条命令传入 `-PflywheelJar` 指向自己的构建。

```powershell
Set-Location neoforge
$flywheel = 'C:/mods/flywheel-neoforge-1.0.7-mc26.1.jar'
.\gradlew.bat build "-PflywheelJar=$flywheel"
.\gradlew.bat runClient "-PflywheelJar=$flywheel"
.\gradlew.bat runProbe "-PflywheelJar=$flywheel"
```

- `build` 执行几何与姿态测试并输出 `build/libs/` 下的模组。JAR 只带示例的清单、主模型、手臂和基础色，以及代码许可和声明。自动创建世界的测试代码不随 JAR 分发。
- `runClient` 使用 `run/client`。默认没有模型选择文件。
- `runProbe` 使用独立目录 `run/probe`，缺少选择文件时填入 `@example`。它新建随机命名的平坦世界，检查第三人称全身绘制，重载资源后检查第一人称空右手。每个视角连续检查 60 帧绘制提交、手中物品和 GL 错误，保存两张 PNG，成功后输出 `YSM_GPU_PROBE_PASS` 并退出。检查截图时应看到第三人称副手的雕刻南瓜和第一人称副手的灯笼。测试会保留世界与截图，未做帧时间基准。
- Windows x64 上可运行 [独立像素测试](src/verification/tools/gpu/run.ps1)，用 `-FlywheelRoot` 指向已构建的 Flywheel 26.1.2 源码树，分别传 `-Context 33` 和 `-Context 41`。测试用隐藏的 OpenGL 窗口检查骨骼变换、透明度分组、半透明顺序、深度遮挡、绑定恢复和缓冲区释放。
