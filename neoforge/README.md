# NeoForge 26.1.2 玩家渲染实验

这个 Fork 在本目录单独构建 26.1.2 模组，支持本地 YSM 文件夹模型与 Flywheel-AIC 下发的内存会话模型。[通用模型库](../model/README.md)的源码随此模组编译打包，无需另装模型 JAR。根目录继续构建原来的 1.20 工程。这里的客户端没有加载上游的 Java 和 native 运行时，模型格式仍可能随上游变化。

## 试用

在独立测试实例中使用 Minecraft 26.1.2、NeoForge 26.1.2.126、Java 25 和含 `AppearanceMenu` 和 `ArmSubmission` 的[配套 Flywheel-AIC](https://github.com/dalizi2333/Flywheel-AIC/tree/26.1.2/gpu-item-vertices)。客户端和专服均需安装独立的后端 JAR（`flywheel_aic [1.0.7.5,1.1)`）以及本目录的 YSM-AIC。模组 ID 仅为 `ysm_aic`，与 `ysm` 和 `yes_steve_model` 互斥。旧绘制接口没有兼容承诺。模型键、`ysm:avatar` 适配器、`ysm:active` 目标与本地配置目录保留原名。TaCZ-AIC 仍然负责枪身，适用时 YSM 在单臂提交成功后通过 `ArmSubmission` 确认绘制权。请保留上游的[测试和备份注意事项](../README.md)。

1. 把带 `ysm.json` 的明文模型目录放到 `config/yes_steve_model/custom/`，保留清单引用的相对路径。首次启动不需要创建配置，附带 [CC0 Steve 示例](../src/main/resources/assets/ysm/builtin/misc/2_steve/ysm.json)。新增或修改模型后用 F3 + T 重新扫描。
2. 进世界输入 `/ysm_skins`，或在按键设置中绑定“打开 YSM 角色衣橱”。本地列表支持搜索、滚轮和翻页。选择目录后用左右箭头切换清单里的纹理，拖动旋转预览，点击“应用并记住”才替换角色。选“原版皮肤”后点“恢复原版”可以清除选择。
3. 本地偏好保存在 UTF-8 的 `config/yes_steve_model/active.txt`。第一行是文件夹名或 `@example`，第二行可用 `texture=2` 指定从 1 开始的纹理编号。空文件或无文件表示原版。启动时索引各文件夹的默认材质，另为当前选中的非默认纹理保留一个编译条目。首次选中这种纹理后，下次启动会增编该项，偏好与源文件未变时可直接命中。恢复原版后会清理多余的纹理条目。
4. 快捷命令 `/ysm_skin alex`、`/ysm_skin @example` 和 `/ysm_skin` 只修改本次连接的本地选择。会话外观生效时，快捷命令打开衣橱。用 F5 检查人物。客户端不会把本地角色文件上传给服务器。

### 本地编译与服务器输入

资源重载的准备阶段扫描内置示例和 `custom/<名字>/ysm.json`，以整个明文目录作为依赖集合。配套 Flywheel-AIC 的 `.cache/flywheel-aic/ysm_local.sqlite` 保存可重建的产物。命中时不重读 JSON 语义或烘焙顶点，只在后台读取选中的模型。基础色可配对使用同尺寸的 `normal` 和 `specular` PNG。可在选中此类模型后运行 `runProbe -PprobePose=compute -PprobePbr=true`，检查新进程和资源重载的 `YSM local render index`、`YSM_LOCAL_PBR_PASS` 和身体、手臂的实际绘制。

网格和纹理由 Flywheel-AIC 的渲染资产池按需持有。上传后释放临时顶点和像素。角色独立持有姿态、碰撞历史与动画时间，同一远端模型可共用静态上传。YSM 仍管理选择、动作、局部姿态和必要的骨架后备信息。重建资源时从有效来源重新申请。会话包不能送进本地编译器。本地 SQLite 编译库与服务端授权库各自独立，桌面应用仍直接读文件。可选目录编译失败时，整批变更回滚，仍可使用本轮已经核对过的旧产物。

服主可将本 JAR 和配套 Flywheel-AIC 一起装到 26.1.2 独立服务器，在启用的数据包中提供 `data/<命名空间>/flywheel/ysm/<名字>/ysm.json`。服务器只注册[服务端编译器](src/main/java/com/elfmcys/ysm/server/AvatarCompiler.java)，不会创建客户端渲染器。输入为 spec 2 的 `files.player.model.main`、`arm` 及单套 `texture`，使用 Bedrock 1.12.0 方块和单独面 UV。可选法线及高光必须成对。可选 `flywheel.physics.json` 和 `flywheel.motion.json` 限于 FWY2 受限数据。完整 `files.player.physics`、任意脚本和控制器不在网络编译范围。未编译的模型不会自动获得简化版本。

启动或全服重载后，可在服务器本地用 Flywheel-AIC 管理工具的 `catalog` 查询产物，再按明确的版本和摘要调用 `equip-index`。重建缓存不创建授权，也不会改变既有绑定。只使用已经打包的角色时，服务端无需安装这个编译器。

### 会话外观与选择器

从原版也能打开衣橱。左卡展示本地候选，右卡展示已下发的会话外观。切到“服务器”只查询获准的名字，选择并点“使用该外观”后由服务端复核和下发。切回本地需要清除自选，服主直接指定的外观不能在衣橱中覆盖。选择由服务端玩家数据记忆，客户端不保存目录、标签或模型。详情见[授权与服主管理](https://github.com/dalizi2333/Flywheel-AIC/blob/26.1.2/gpu-item-vertices/docs/appearance-selection.md)。

每张预览卡使用独立姿态和时钟驱动入场、悬停、焦点和退出悬停。关闭页面释放临时 GPU 资源。预览使用内置动作和可用的 FWY2 轨道，尚未执行上游完整的 Molang 预览图。

本机玩家的两个实验通道共用 `ysm:avatar` 适配器、`ysm:active` 目标和递增的连接内版本号。协议尚未冻结。

- **完整模型**通过 `SkinAvatarUpdate` 接收 FWY1 或 FWY2，包含受限的身体与手臂方块几何、骨架、缩放和基础色贴图，不要求本地模板。Flywheel 验证字节后，YSM 在后台展开模型并烘焙几何，帧首一次安装网格和贴图。协议不接受文件路径、脚本、原始物理文件或旧版 YSM 容器。TaCZ 使用的 FWS1 刚性部件包不适用于这个入口。
- **FWY2** 需配套的 Flywheel-AIC，支持成对的法线及高光图、每类最多 32 条的身体骨骼弹簧和正弦动作。按身体骨名一次绑定。游戏内按行走、蹲伏或待机选择轨道，选择器以卡片自己的时间驱动 PREVIEW，ALWAYS 两处生效。旧服务器可继续发送 FWY1。共享数据库须先升级所有读服再发布 FWY2。
- **材质**在身体、手臂和选择器使用相同的线性附图。法线 RG、AO B、高光 R 的平滑度、G 的 F0 或金属编码及 A 自发光进入双光源 GGX 近似。金色使用编码 231，其他金属以底色近似。未处理视差置换。本地目录也支持所选纹理条目的成对 LabPBR 附图。
- **RGB 外观**通过 `SkinUpdate` 接收与当前本地模板同尺寸的贴图，图标参数留空，单边最多 256 像素。复用本地网格及本地透明覆盖。换到其他本地模型时释放覆盖，重载同一模型会重新核对尺寸并恢复选择。

有效的新版本自动选中 Session。完整模型驻留内存期间，F3 + T 重载只更新本地备选模型。被替换或撤销的会话模型立即退出绘制，在途结果完成后直接回收。安装失败会告知 Flywheel，交由服务端重新核对授权。撤销恢复当前本地模型或原版，断线释放本次连接的资源。模组不把远端模型、贴图或预览写入文件。此机制不防止运行中的客户端自行复制内容。

联机验收时，可让两名玩家在相同绑定、不同授权下登录。获权端安装成功后 `PlayerModels.sessionModelActive()` 为真，`currentSkin()` 在会话模型可见时返回 `@session`。切到第三人称并在 `RenderFrameEvent.Post` 读取 `sessionBodyDrawn()` 可检查本帧是否成功提交身体。未获权端及撤销后的 `sessionRevision()` 应为零。仅由客户端状态无法证明服务端从未向未获权连接发包，还须核对发送与解码计数。

### 按观察者显示其他玩家

在 `ysm:avatar` 下，`ysm:player/<小写带连字符的 UUID>` 为观察者正在跟踪的其他玩家指定 FWY1 身体。观察者 A 获权查看 B，不会改变 B 自己的外观选择。客户端只绑定当前世界正在跟踪的那个玩家对象。即使重入后 UUID 或实体编号相同，也要等新的授权更新。每个身体独立采集宿主姿态并求解骨骼，不调用本机的姿态回调，不加载其第一人称手臂，也不进本机选择器。

同一连接内，A 获准查看使用相同 FWY1 摘要的 B 和 C 时，只烘焙和上传一次静态身体网格及 RGBA8 贴图。两人分别持有姿态驱动、历史和调色板，按各自的世界变换绘制。撤权或失去跟踪会取消该目标的待安装任务并释放其姿态。最后一名引用者离开时删除共享资源。断线清空全部引用。本机模型和其他连接不参与共享。

**远端换肤**需要客户端和专服的 Flywheel 都支持 `skin_remote_avatar_swap_v1`。只有服务端确认观察者仍可查看原模型、同时授权新模型，且指定的上一版本仍由同一玩家实体显示时，YSM 才能在后台烘焙期间继续画旧模型。此时只允许一份在途替换。新结果就绪后，在同一帧首先释放旧实例，再安装新实例。无需等待后台任务，也不会同时绘制两个版本。

从 Flywheel 客户端接收更新起，旧模型最多再显示 3 帧，时间上限为 100 毫秒。帧首和实体提交前都会检查期限。超时、队列繁忙或未获过渡许可时，等待期间可能暂时显示原版。收到清除、失去跟踪或断开连接会取消过渡。计时从客户端收包开始，数据库轮询和传输另有延迟。

所有远端玩家共用一条串行烘焙队列，最多保留 Flywheel 一个注册表页的请求（含在途共 128 个），同一 UUID 仅保留最新请求。每帧最多安装一个远端身体。远端模型另设与 Flywheel 会话驻留预算等额的 64 MiB 显存估算额度。顶点每个 36 字节、贴图每像素 4 字节，同摘要只计一次。每个实例按刚性计算路径预留三份每骨骼 48 字节的记录，超过 128 骨骼时每骨骼另计 4 字节索引。调色板每槽 128 字节，SSBO 按骨骼数分配，UBO 固定 128 槽。额度不含驱动开销、着色器程序及公共绘制目标。排队或显存超额、接收时找不到对应玩家、模型安装或提交失败都会向 Flywheel 报告该版本，由服务器重查并决定重试。

验收时让 A 用第一人称看向 B，在 A 的 `RenderFrameEvent.Post` 检查 `PlayerModels.remoteModelActive(B的UUID)`、`remoteRevision(B的UUID)` 和 `remoteBodyDrawn(B的UUID)`。最后一项仅表示该帧成功提交过 B 的身体。未获权、撤权及离开跟踪范围后应依次返回 `false`、`0`、`false`。同时检查本机的 `sessionRevision()` 与 `currentSkin()` 未因 B 而改变。

验收共享时，让 B、C 同时入镜并做不同动作，逐个检查身体提交和深度测试采样。两人的顶点缓冲和贴图句柄应相同，姿态缓冲应不同。撤销 B 后 C 的静态句柄应保持有效，撤销 C 后两个句柄才应失效。重新下发相同摘要仍须重新验证权限。

### 非玩家角色的本地模型

从 `3.0.1-gpu-dev+mc26.1.2` 起，客户端模组可把已经受跟踪的非玩家生物接到[本地角色入口](src/main/java/com/elfmcys/ysm/client/render/gpu/PlayerModels.java)。车万女仆的测试分支使用这条路径。

- 用 `openActorSelector` 打开独立的本地目录页，回调只收到目录名和纹理序号。空串恢复宿主外观。这个页面没有服务器选项，不改玩家的 `active.txt`。宿主如需同步选择，应在确认前告知玩家。女仆服主会保存名称和序号，跟踪该女仆的玩家也会收到这两个标识。不同客户端只有安装相同内容才会看见相同外观。
- 在生物世界提交阶段调用 `submitLocalActor`，交入实体编号、UUID、目录名、纹理序号、当前状态、宿主变换、坐姿、可选左右臂局部 XYZ 弧度、光照和覆盖层。需要光影包支持时使用最后一个参数为 `SubmitNodeCollector` 的重载，并在主视角和阴影阶段分别提出请求。返回 true 时由 YSM 负责身体，宿主仍处理装备和标签。目录缺失、加载中、上次上传失败、不可见、轮廓或不适用的渲染阶段均保留宿主路径。不要在同一视图重复提交一个角色。
- 仅在同一轮提交成功后用 `copyLocalActorHand` 取刚性握持点。缺少定位骨、父链有物理或姿态无效时会返回 false，此时忽略输出并使用宿主握点。查询读取当帧局部矩阵，不等待 GPU。可用 `localActorDrawn` 观察当帧实际出图。
- 本地目录与纹理相同时共享上传，每个实体有自己的姿态、弹簧历史和时钟。离开跟踪、切换世界或资源重载时回收，持续超过 120 帧未提交也会退出活动集合。目录来自本地索引，角色入口不能访问会话模型。物理与动作仍受本分支本地模型支持范围限制。

### 本机模型接口与开发样例

在已有 `marigold_chain` 开发样例的独立配置中，使用 `runProbe -PprobeSkin=marigold_chain -PprobeSession=true -PprobePose=compute`。内置服务器对测试资源做配色替换并下发，随后发送过期撤销。探针核对双卡片复用、重载和手臂绘制，成功标志为 `YSM_SESSION_PREVIEW_PASS` 和 `YSM_GPU_PROBE_PASS`。该测试夹具不随 JAR 分发。

模组代码可在客户端主线程使用 `PlayerModels.requestSkin(name)` 请求替换本地模型，传空串让本地角色恢复原版。会话外观生效时此入口忽略本地请求。可用 `skinStatus()` 查询最近的本地请求，用 `currentSkin()` 查询当前显示的名字。本地与会话各有独立的后台队列，每个队列一次准备一套几何与贴图，排队请求只保留最后一个。渲染线程在帧开始时一起提交全身、左右臂和纹理。准备本地模型期间和本地加载失败时仍保留上一次成功安装的本地模型。此路径会重新烘焙几何，透明像素覆盖范围变化时也能重建可见面。

读取清单中的 `files.player.model.main`、可选的 `files.player.model.arm`、`files.player.texture[0]` 的路径或 `uv`，以及 `properties` 下的宽高缩放。支持首个 Bedrock 几何的立方体、盒式和逐面 UV。主模型和每条独立手臂分别使用 16 位骨骼索引，SSBO 模式最多各 65,536 根，UBO 模式最多各 128 根。单份 JSON 上限 8 MiB，PNG 上限 32 MiB、每边最多 4096 像素。修好文件后可重新发出换肤命令。

## 渲染范围

- 世界内替换本机玩家和获准显示的其他玩家站立和潜行时的身体。头部、步态和潜行由基础姿态驱动，手臂可读取宿主装备层使用的旋转。手持物、装备和名牌继续由原版绘制，非标准比例的模型可能与装备错位。
- 第一人称按 `LeftArm` 和 `RightArm` 子树分别替换宿主请求绘制的手臂。缺少对应子树时保留该侧原版手臂。手持物沿用原版的显示规则。
- 加载时烘焙带骨骼索引的静态顶点，使用 Flywheel 的缓冲区和目标绑定。第三人称优先用 Flywheel 的 `GpuPose` 计算骨骼层级和法线矩阵，由顶点着色器变换位置和法线。CPU 仍负责读取宿主动作和生成每根骨骼的局部旋转。第一人称沿用加载时生成的手臂静态姿态。渲染器接入了 Flywheel 的手部目标和会话贴图。绘制通道仍独立，未合并不同玩家的 draw。
- 完全透明的像素被丢弃，不透明像素写入深度。半透明像素在单次模型绘制内使用加权混合顺序无关透明（WBOIT），与主目标共享深度。它近似合成同一模型内重叠的半透明面，无法统一排序水面、粒子和其他实体。
- Iris 开启光影包时，兼容的角色在世界合成前进入光影包的实体与阴影阶段。第一人称手臂进入 Iris 的手部阶段。手持物仍归宿主。实体光照、阴影和景深按当前光影包及其选项生效。需要法线和高光时在包内启用对应资源包选项，YSM 会提供成对贴图。Colorwheel 为可选客户端模组。
- 该路径要求计算着色器、SSBO 以及兼容的 Iris 实体顶点布局。Flywheel 在 GPU 上把原三角网格和本帧骨骼结果转换为实体顶点，复用一次动画与物理解算。阴影使用光源投影，主画面写入场景深度。半透明分组按光影包自身的材质、深度及排序规则绘制。
- 计算或布局不支持时，角色身体沿用合成后绘制，阴影与手臂退回宿主。该降级路径没有完整光影效果。渲染异常后重载资源可以重试。具体测试和限制见 [Flywheel-AIC 的 Iris 接入记录](https://github.com/dalizi2333/Flywheel-AIC/blob/26.1.2/gpu-item-vertices/docs/ysm-iris.md)。
- 需要 OpenGL 3.3 和独立混合能力（OpenGL 4.0 或 `ARB_draw_buffers_blend`）。其他外部光影后端、目标不兼容或硬件能力不足时保留原版。
- 尚未迁入 YSM 动画控制器、Molang、上游完整物理、换装界面、上游联机同步协议、容器和加密模型。

### 可选玩家动作

安装 [Player Animation Library 1.3.1](https://modrinth.com/mod/player-animation-library/version/akwsPdPB)（PAL）后，客户端可以复用 TaCZ 的四个动画层和 Better Combat 合成的玩家动作。只有 PAL 动画活动时，YSM 才读取宿主 `setupAnim` 后的头、躯干、双臂和双腿。未安装或接口不匹配时保留基础动作。PAL 不随 YSM 分发，单独使用这项兼容功能无需给专服装 PAL。其他模组的双端依赖仍按其要求安装。

- 每个部位接入最外层匹配的骨骼。用宿主初始姿态作参照，换算局部偏移、旋转和缩放，扣除父部位已包含的宿主变换。玩家整体旋转和位移由宿主变换栈处理。子骨骼的转动叠加不均匀父级缩放时只近似表达剪切。
- 局部输入依次结合模型自带动作和可选 `PoseSource`，再交给 Flywheel 求解。该适配无需重新播放 PAL 或从 GPU 取回结果。运行时模型的耳朵、头发等装饰骨骼仍使用原有动作及物理规则。设备能力、约束和降级范围见下文。
- TaCZ 第一人称持枪时，单臂只有成功提交后才接管。PAL 专用第一人称通道保留宿主部件可见性，不提交一整套角色身体。这里未替换 PAL 通道内的武器或全部手臂几何。服主授权仍按观察者判定，观察到其他玩家的动作不会取得其模型。

## 跟随上游的边界

26.1.2 的本地全身绘制和装饰骨链在 Java 与 Flywheel 中执行。该子工程不调用 `com.elfmcys.ysm.natives.render`。上游 Forge 工程、Native 库和动画管理、存储、编解码、旧格式转换等实现均保持原样。构建检查只限制渲染与物理包，允许今后接回其他官方模块。

### 读取上游姿态

`PlayerModels.setPoseSource(source)` 接受一个同步回调，每帧第一次绘制全身时执行一次。默认填好宿主动作。传 `null` 恢复内置动作。断线时注销。调用方可在获得上游姿态读权限的时间内提交与 `AnimatedGeoModel.getBoneAttributes()` 布局一致的数组，每骨骼 14 个数，按烘焙顺序或先按名字映射。不要把共享回调对象或其数组留到下一帧。

```java
// Register once per session on the client thread. Resolve the source names in getSortedBones() order.
final class PoseInput implements PlayerModels.PoseSource {
    private BoneAttributes.Binding order;
    private final String[] names;
    private final java.util.function.Supplier<float[]> evaluated;

    PoseInput(String[] names, java.util.function.Supplier<float[]> evaluated) {
        this.names = names;
        this.evaluated = evaluated;
    }

    public void evaluate(BoneAttributes pose) {
        if (order == null || !order.matches(pose)) order = pose.bind(names);
        pose.copyFrom(evaluated.get(), order);
    }
}
```

模型替换或资源重载会使旧映射失效。上游骨序变化时调用方也需重建输入对象。回调抛出异常时当前安装会停用该输入，沿用宿主动作。该入口只接收已求值的姿态，尚未集成上游控制器或 Molang。内置挂点顺序取自 `PlayerLocator`，名字末尾允许数字。骨骼位移单位为模型像素，换算到模型空间为 `(-x, y, z) / 16`。旋转单位为弧度。缩放支持非均匀和负值。自身隐藏与子树隐藏各自独立，两者都打开时重置该分支的物理历史。

本帧全身提交完成后，客户端线程可调用 `PlayerModels.copyBonePose(name, target, atPivot)` 或 `copyLocator(id, occurrence, target)`，将模型空间矩阵写入自己的 JOML `Matrix4f`。后者定位到骨骼枢轴，同一 ID 按烘焙顺序从 0 数起。无本帧姿态、骨骼隐藏或结果不可用时返回 `false`，不写入目标。刚性挂点只在查询时合成祖先链。使用计算着色器时，若要查询物理骨或其后代，先调用 `setPhysicsPoseQueries(true)`。开启会重置模拟并从同一初态在 Java 侧维护弹簧及其祖先。默认关闭，无需为每帧读取 GPU 缓冲而等待。CPU 回退已有完整姿态。

## 骨骼计算和局部弹簧

默认使用 `auto`。OpenGL 4.3 或支持计算着色器、SSBO、420pack、显式 uniform 位置和图像读写屏障的 3.3 驱动可启用计算路径。每帧每根骨骼写入 48 字节局部数据，接入外部姿态时改用 64 字节并支持缩放和子树显隐，GPU 按骨骼层级合成，输出的缓冲直接绑定给绘制通道。正常客户端不读回矩阵。低版本驱动缺少扩展、旧版 Flywheel 缺少后端或计算程序初始化失败时，由 Java 求解骨骼和弹簧，再上传每骨骼 128 字节的矩阵与属性。可用 JVM 参数 `-Dysm.gpu.pose=cpu` 强制使用此路径。玩家安装本地模型时，控制台的 `YSM pose backend` 给出实际选择。创建预览、普通生物姿态或会话角色时不会重复写出这条诊断。

### 骨骼缓冲对照测试

配套 Flywheel-AIC 版本需提供 `GpuPose.storage`。默认用 SSBO，计算输出按实际骨骼数分配并直接供顶点着色器读取。支持 OpenGL 4.3 或带顶点 SSBO 和 420pack 的 3.3 驱动。第一人称手臂和 CPU 回退共用按需扩容的上传缓冲。计算和绘制的后端独立选择，可在日志 `YSM pose backend` 查看两者。

显式指定 `-Dysm.gpu.palette=ubo` 可启用兼容路径。顶点 SSBO 不可用或 SSBO 着色器初始化失败时，也会回退到 UBO。任何一份骨架超过当前上限时，换模请求失败，保留原皮肤。

在本目录执行 `.\gradlew.bat runProbe -PprobeSkin=marigold -PprobePose=compute -PprobePalette=ssbo -PprobeTiming=true`，需预先把测试角色放在 run/probe/config/yes_steve_model/custom/marigold，并让 active.txt 指向另一个有效模型。对照组改用 `-PprobePalette=ubo`。每视角先检查 60 帧，随后计时 300 帧并丢弃前 60 帧。计时阶段关闭同步读回和探针的 CPU 对照。YSM_TIMING 输出每轮中位数和 P95，单位为纳秒。gpuNs 覆盖当前角色通道，submitNs 为主线程提交用时，frameNs 为连续两次该通道结束时的墙钟间隔。不同计时范围会重叠。

`src/verification/tools/gpu/run.ps1 -Palette ssbo` 额外验证透明混合、深度与 SSBO 绑定恢复。默认测试 SSBO 第 573 根骨骼，`-Palette ubo` 测试 UBO 第 128 根骨骼。

开发客户端可通过 `-PprobeLegacy=<本机文件>` 在 marigold 宿主上验证封装旧模型的第三人称渲染。需配套 Flywheel 工程 `standalone/legacy-probe/run.ps1 -CompileOnly` 准备官方导入器，并按该目录 README 设置 `YSM_PROBE_CP`、`YSM_PROBE_DLL`。用 `-PprobeHide=<逗号分隔的骨骼名>` 选择预览外观。探针检查存储缓冲的大小、矩阵、显隐和通过深度测试的采样数。首帧数值姿态不包含完整控制器，手臂仍沿用宿主。发布包排除探针和旧运行库。

### 官方骨链配置的子集

优先读取清单中 `files.player.physics` 指向的相对路径。支持[上游物理配置](../docs/snapshot-release-notes/physics-guide.md)的无碰撞直链、常量及按深度插值的参数。以下是 Mare-io 的三节尾巴。

```json
{
  "chains": [{
    "root_bone": "Tail", "radius": [0.04, 0.02],
    "endpoint_offset": [-0.004375, -0.32, 0.10375],
    "pull": [0.472, 0.285], "spring": [0.49, 0.53],
    "gravity": [0.12, 0.25], "limit_angle": [12, 25],
    "limit_pose": "ANIMATION", "target_pose": "ANIMATION",
    "self_collision": false, "inter_chain_collision": false, "collide_with_body": false
  }]
}
```

- 链根必须有动画父骨，支持 `root_bones` 和 `ignore_bones`。中间段使用子骨枢轴，末端使用以米为单位的局部向量或 `"auto"`。自动估算使用叶骨可见顶点的重心，可能与上游按方块计算的结果有差异。
- 用单位质量阻尼弹簧近似回正和余摆，按当前动画姿态限位。省略姿态设置时假设装饰骨没有独立关键帧。动画骨请显式选 `ANIMATION`。支持的锥半角为 0 至 80 度，0 表示保持动画方向。重力仅沿负 Y。半径仅校验，不产生接触力。
- 本地清单含非空身体碰撞体、链间拉结、刚体或关节时，尝试 [VisualConstraints](../model/src/main/java/com/elfmcys/ysm/model/VisualConstraints.java)。此路径限 128 骨，单独使用一个工作组。支持选定的 MODEL 链、相邻链软连接、球与胶囊、固定锚点、带方向的 BOX、锁平移单轴 SWING_TWIST。关节响应和碰撞为视觉近似，无法保证不穿模或与 Jolt 逐帧一致。不能执行任意表达式、分叉、自碰撞或完整刚体世界。
- 宿主可用 `PoseSource.physicsActive()` 传递额外动画的绑定姿态开关。关闭时输出纯动画，重启首帧复位。没有 GPU compute 时带约束的配置只显示动画并发出警告。动态骨及其子骨没有 CPU 镜像，附着查询返回不可用。普通视觉弹簧仍有 CPU 回退。

### 旧实验配置

没有声明 `files.player.physics` 时，可在自定义模型的 `ysm.json` 旁放置可选的 `flywheel.physics.json`（最多 64 KiB）。这是本实验自己的配置，示例中的骨骼名和末端坐标取自 Mare-io 测试模型。

```json
{
  "version": 1,
  "springs": [
    {"bone":"Tail", "tip":[-0.55,11.2,4.88], "limit":12, "stiffness":220, "drag":25, "gravity":1.2}
  ]
}
```

- `bone` 是区分大小写的唯一骨骼名。每节独立配置，父子关系取自主模型。用子骨骼的枢轴作为上节 `tip` 即可连成链。末端为静止时 Bedrock 模型的绝对坐标，单位与 pivot 相同，每格 16 单位。末端不能和本节枢轴重合。
- `limit` 为偏离初始方向的最大半角（0.01 至 80 度）。`stiffness` 为回复系数（0 至 10000 s⁻²），`drag` 为阻尼系数（0 至 1000 s⁻¹），`gravity` 为向下加速度（0 至 1000 格/s²）。配置无效时拒绝换肤。
- 普通视觉弹簧保留末端位置和速度，按游戏时间、角色平移、转身和父级姿态更新。暂停时冻结，重新加载、长时间未绘制或瞬移后重置。仅做定长与锥角约束。远端 FWY1 和 FWY2 身体逐个求解，尚未使用 Flywheel 的 `solveBatch` 合并同一骨架的多个角色。

## 构建和验证

从仓库根目录进入本目录运行。默认从同级的 `Flywheel-gpu-item-vertices/neoforge/build/libs/` 读取 `flywheel-neoforge-1.0.7-mc26.1.jar`，也可以给每条命令传入 `-PflywheelJar` 指向自己的构建。编译需要带上述资产和绘制接口、`dev.engine_room.flywheel.backend.pose.GpuPose` 和 `assets/flywheel/pose/solve.comp` 的 Flywheel 实验构建。

```powershell
Set-Location neoforge
$flywheel = (Resolve-Path '../../Flywheel-gpu-item-vertices/neoforge/build/libs/flywheel-neoforge-1.0.7-mc26.1.jar').Path
.\gradlew.bat build "-PflywheelJar=$flywheel"
.\gradlew.bat runClient "-PflywheelJar=$flywheel"
.\gradlew.bat runProbe "-PflywheelJar=$flywheel"
```

- `build` 对照上游代码检查骨骼字段和挂点顺序，扫描产物对旧渲染包的引用，执行几何、姿态和物理测试并输出 `build/libs/` 下的模组。JAR 只带示例的清单、主模型、手臂和基础色，以及代码许可和声明。自动创建世界的测试代码不随 JAR 分发。
- `runClient` 使用 `run/client`。默认没有模型选择文件。
- `runProbe` 使用独立目录 `run/probe`，缺少选择文件时填入 `@example`。它新建随机命名的平坦世界，检查第三人称全身绘制，重载资源后检查第一人称空右手。每个视角连续检查 60 帧绘制提交、手中物品和 GL 错误，保存两张 PNG，成功后输出 `YSM_GPU_PROBE_PASS` 并退出。检查截图时应看到第三人称副手的雕刻南瓜和第一人称副手的灯笼。测试会保留世界与截图，未做帧时间基准。
- 可选的 `runProbe -PprobeSkin=alex` 会先故意请求一个不存在的目录，检查失败时逐帧保留旧模型，再用客户端命令替换另一个排队请求。目标文件夹须位于测试实例的 `custom/`，与初始皮肤不同，且包含右臂。此模式下第三人称空手拍正面和背面，重载后拍第一人称。控制台应有预期的目录缺失错误、`YSM_SKIN_SWITCH_PASS` 和 `YSM_GPU_PROBE_PASS`。
- 加 `-PprobePose=compute` 强制验收 GPU 路径，发生回退即失败。加 `-PprobePose=cpu` 验收 CPU 路径。测试端逐帧读回 GPU 骨骼矩阵缓冲，检查刚性矩阵和尾端枢轴坐标与 Java 参考值的最大绝对误差不超过 0.0001，带物理历史的矩阵元素误差不超过 0.0005，并核对每根骨骼的附加属性。`runProbe -PprobeSkin=marigold_spring -PprobePose=compute` 还会给玩家一次横向速度，检查实际位移、三节尾巴与刚性姿态的偏移，输出 `YSM_MOTION_PASS`。使用 `-PprobeSkin=marigold_chain` 可测上述清单模式，额外注入非均匀缩放并核对尾端挂点与头部默认挂点。查找 `YSM_POSE_PASS` 查看各视角的结果。
- Windows x64 上可运行 [独立像素测试](src/verification/tools/gpu/run.ps1)，用 `-FlywheelRoot` 指向已构建的 Flywheel 26.1.2 源码树，分别传 `-Context 33 -Palette ssbo`、`-Context 41 -Palette ubo` 和 `-Context 43 -Palette ssbo`。SSBO 对照额外运行 `YSM_GROUP_PASS`，用两份不同的骨骼缓冲交换顺序，比较逐个和分组提交时的颜色、深度及 OpenGL 绑定。测试用隐藏的 OpenGL 窗口检查骨骼变换、透明度分组、半透明顺序、深度遮挡、绑定恢复和缓冲区释放。
