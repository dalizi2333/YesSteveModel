package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.lwjgl.opengl.GL33C.*;

/** A local, explicitly selected folder model. No server paths, scripts, archives or implicit model discovery. */
final class ModelPack implements AutoCloseable {
    private static final int MAX_JSON = 8 << 20;
    private static final int MAX_IMAGE = 32 << 20;
    private static final int PNG = 0x89504e47;

    final YsmModel model;
    final StaticMesh mesh;
    final int texture;
    final float width;
    final float height;
    final ByteBuffer palette;
    final Arm leftArm;
    final Arm rightArm;

    /** Hand bones are rigid in this path. Copy the initial pose once and release the upload data. */
    record Arm(StaticMesh mesh, ByteBuffer palette, int bones, float pivotX, float pivotY, float pivotZ) {
        static Arm load(byte[] data, NativeImage image, boolean left) {
            if (data == null) return null;
            try (var arm = YsmModel.readArm(new StringReader(new String(data, StandardCharsets.UTF_8)),
                    image.getWidth(), image.getHeight(), (x, y) -> image.getPixel(x, y) >>> 24, left)) {
                if (arm == null) return null;
                var palette = ByteBuffer.allocateDirect(arm.boneCount() * YsmModel.BONE_STRIDE)
                    .order(ByteOrder.nativeOrder());
                arm.armPose(palette);
                return new Arm(new StaticMesh(arm.vertices(), arm.solidCount(), arm.translucentCount()),
                    palette, arm.boneCount(), arm.armPivotX(), arm.armPivotY(), arm.armPivotZ());
            }
        }
    }

    private ModelPack(YsmModel model, NativeImage image, float width, float height, byte[] arms) {
        this.model = model;
        this.width = width;
        this.height = height;
        palette = ByteBuffer.allocateDirect(model.boneCount() * YsmModel.BONE_STRIDE)
            .order(ByteOrder.nativeOrder());
        mesh = new StaticMesh(model.vertices(), model.solidCount(), model.translucentCount());
        model.discardVertices();
        Arm left = null, right = null;
        try {
            leftArm = left = Arm.load(arms, image, true);
            rightArm = right = Arm.load(arms, image, false);
            texture = upload(image);
        } catch (RuntimeException | Error failure) {
            if (right != null) right.mesh().close();
            if (left != null) left.mesh().close();
            mesh.close();
            throw failure;
        }
    }

    static ModelPack load(Path custom, String name) throws IOException {
        Path root = null;
        if (!name.equals("@example")) {
            if (name.isBlank() || name.equals(".") || name.equals("..") || name.contains("/")
                || name.contains("\\") || name.contains(":"))
                throw new IOException("Expected a single model folder name");
            Path base = custom.toRealPath();
            root = base.resolve(name).toRealPath();
            if (!root.startsWith(base) || root.equals(base))
                throw new IOException("Model folder escapes the local catalog");
        }
        JsonObject manifest = JsonParser.parseString(new String(read(root, "ysm.json", MAX_JSON),
            StandardCharsets.UTF_8)).getAsJsonObject();
        var player = manifest.getAsJsonObject("files").getAsJsonObject("player");
        var properties = manifest.getAsJsonObject("properties");
        float width = scale(properties, "width_scale");
        float height = scale(properties, "height_scale");
        var models = player.getAsJsonObject("model");
        String geometry = models.get("main").getAsString();
        byte[] arms = models.has("arm") ? read(root, models.get("arm").getAsString(), MAX_JSON) : null;
        var skin = player.getAsJsonArray("texture").get(0);
        String diffuse = (skin.isJsonObject() ? skin.getAsJsonObject().get("uv") : skin).getAsString();
        byte[] png = read(root, diffuse, MAX_IMAGE);
        var header = ByteBuffer.wrap(png);
        if (png.length < 33 || header.getInt(0) != PNG || header.getInt(4) != 0x0d0a1a0a
            || header.getInt(8) != 13 || header.getInt(12) != 0x49484452 || header.getInt(16) < 1
            || header.getInt(20) < 1 || header.getInt(16) > 4096 || header.getInt(20) > 4096)
            throw new IOException("Expected a PNG texture up to 4096 x 4096");
        try (var image = NativeImage.read(png);
            var reader = new InputStreamReader(new ByteArrayInputStream(read(root, geometry, MAX_JSON)),
                StandardCharsets.UTF_8)) {
            var model = YsmModel.read(reader, image.getWidth(), image.getHeight(), (x, y) -> image.getPixel(x, y) >>> 24);
            try {
                return new ModelPack(model, image, width, height, arms);
            } catch (RuntimeException | Error failure) {
                model.close();
                throw failure;
            }
        }
    }

    private static float scale(JsonObject properties, String field) throws IOException {
        if (properties == null || !properties.has(field)) return 1;
        float value = properties.get(field).getAsFloat();
        if (!(value > 0 && value <= 16)) throw new IOException("Unsupported model scale");
        return value;
    }

    private static byte[] read(Path root, String file, int limit) throws IOException {
        InputStream source;
        if (root == null) {
            source = ModelPack.class.getResourceAsStream("/assets/ysm/example/" + file);
            if (source == null) throw new IOException("Missing example resource " + file);
        } else {
            Path relative = Path.of(file);
            if (relative.isAbsolute() || file.contains(":")) throw new IOException("Invalid local model path");
            Path input = root.resolve(relative).toRealPath();
            if (!input.startsWith(root) || !Files.isRegularFile(input))
                throw new IOException("Expected a regular file inside the model folder");
            source = Files.newInputStream(input);
        }
        try (source) {
            byte[] data = source.readNBytes(limit + 1);
            if (data.length > limit) throw new IOException("Model file exceeds size limit");
            return data;
        }
    }

    private static int upload(NativeImage image) {
        int previous = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int stride = glGetInteger(GL_UNPACK_ROW_LENGTH);
        int skipRows = glGetInteger(GL_UNPACK_SKIP_ROWS);
        int skipPixels = glGetInteger(GL_UNPACK_SKIP_PIXELS);
        int alignment = glGetInteger(GL_UNPACK_ALIGNMENT);
        int id = glGenTextures();
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glBindTexture(GL_TEXTURE_2D, id);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, image.getWidth(), image.getHeight(), 0,
                GL_RGBA, GL_UNSIGNED_BYTE, image.getPointer());
            return id;
        } catch (RuntimeException | Error failure) {
            glDeleteTextures(id);
            throw failure;
        } finally {
            glBindTexture(GL_TEXTURE_2D, previous);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, stride);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, skipRows);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, skipPixels);
            glPixelStorei(GL_UNPACK_ALIGNMENT, alignment);
        }
    }

    @Override
    public void close() {
        if (rightArm != null) rightArm.mesh().close();
        if (leftArm != null) leftArm.mesh().close();
        glDeleteTextures(texture);
        mesh.close();
        model.close();
    }
}
