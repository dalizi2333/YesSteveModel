# YSM Model

Java 21 桌面应用可用 `dev.flywheel.aic:ysm-model:0.1.0-SNAPSHOT` 读取明文文件夹模型并烘焙 Bedrock 方块几何。运行依赖只有 Gson 和 JOML。应用负责 PNG 解码、动画、物理和绘制。没有包含模型资产、Minecraft、YSM Native、旧版容器导入器或 OpenGL 运行时。

## 构建与接入

在仓库根目录使用 NeoForge 子工程附带的 Gradle Wrapper。参数 `-p model` 只配置模型库。

```powershell
.\neoforge\gradlew.bat -p model build
.\neoforge\gradlew.bat -p model publishToMavenLocal
```

第一条命令执行单元测试并在 `model/build/libs` 生成二进制包与源码包。第二条将这两个 JAR 和依赖说明安装到本机 Maven 仓库。应用可通过 Gradle 引用。

```groovy
repositories {
    mavenLocal()
    mavenCentral()
}
dependencies {
    implementation 'dev.flywheel.aic:ysm-model:0.1.0-SNAPSHOT'
}
```

[NeoForge 适配层](../neoforge/README.md)从同一个源目录编译。模组只需安装自己的 JAR 与配套 Flywheel-AIC。此处版本号仅标识桌面库，API 仍可能变化。

## 在应用中烘焙

以下片段在加载模型时执行，`folder` 是包含 `ysm.json` 的 `Path`。示例用 JDK 的 ImageIO 解码首张基础色贴图。

```java
import com.elfmcys.ysm.model.BedrockGeometry;
import com.elfmcys.ysm.model.PlayerAsset;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import javax.imageio.ImageIO;

// Inside a method that can throw IOException
var asset = PlayerAsset.load(folder);
var image = ImageIO.read(new ByteArrayInputStream(asset.png()));
if (image == null) throw new IOException("Unsupported image");
var mesh = BedrockGeometry.read(new StringReader(asset.bodyJson()),
    image.getWidth(), image.getHeight(), (x, y) -> image.getRGB(x, y) >>> 24, null);
int vertices = mesh.solidCount() + mesh.translucentCount();
var buffer = ByteBuffer.allocateDirect(vertices * BedrockGeometry.VERTEX_STRIDE)
    .order(ByteOrder.nativeOrder());
mesh.write(buffer);
buffer.flip();
```

`mesh.nodes()` 按父骨骼在前的顺序给出骨架。顶点流先写实体面，再写半透明面，两段的计数单位都是顶点。每顶点依次写入位置 XYZ、UV、法线 XYZ（均为 float）和一个 32 位标记，低 16 位是骨骼索引。宿主在提交后自行管理网格和纹理的寿命。需要独立手臂时可用手臂几何作为输入，将最后一个参数换为子树根名，未找到该子树时返回 `null`。
