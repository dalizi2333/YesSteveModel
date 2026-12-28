package com.elfmcys.ysm.client.render.gpu;

import com.elfmcys.ysm.model.PlayerAsset;
import com.mojang.blaze3d.platform.NativeImage;
import dev.engine_room.flywheel.api.skin.ClientSkins;
import dev.engine_room.flywheel.api.skin.SkinAsset;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntBinaryOperator;

import static org.lwjgl.opengl.GL33C.*;

/** CPU preparation and render-thread ownership for local or connection-scoped geometry. */
final class ModelPack implements AutoCloseable {
    final SharedBody<Body> shared;
    final YsmModel model;
    final StaticMesh mesh;
    final int texture;
    final int textureWidth;
    final int textureHeight;
    final byte[] coverage;
    final float width;
    final float height;
    final ByteBuffer palette;
    final PoseDriver driver;
    final Arm leftArm;
    final Arm rightArm;
    private boolean closed;

    /** No owner, player state, arm meshes or per-instance driver retained by the shared upload. */
    record Body(YsmModel model, StaticMesh mesh, int texture, int textureWidth, int textureHeight,
                float width, float height, PoseRig rig, BonePalette mode) {
        void close() {
            glDeleteTextures(texture);
            mesh.close();
            model.close();
        }
    }

    /** Owns all CPU upload buffers until adopted or discarded. Contains no GL resources. */
    record Prepared(String name, NativeImage image, BakedAvatar geometry, byte[] coverage, boolean session) implements AutoCloseable {
        @Override
        public void close() {
            geometry.close();
            image.close();
        }
    }

    record Arm(StaticMesh mesh, ByteBuffer palette, int bones, float pivotX, float pivotY, float pivotZ) {
        static Arm upload(YsmModel arm) {
            if (arm == null) return null;
            var palette = ByteBuffer.allocateDirect(arm.boneCount() * YsmModel.BONE_STRIDE)
                .order(ByteOrder.nativeOrder());
            arm.armPose(palette);
            return new Arm(new StaticMesh(arm.vertices(), arm.solidCount(), arm.translucentCount()),
                palette, arm.boneCount(), arm.armPivotX(), arm.armPivotY(), arm.armPivotZ());
        }
    }

    /** Render thread only. The skeleton remains usable after Prepared discards its static vertices. */
    ModelPack(Prepared data, BonePalette mode) {
        // Reject unsupported replacements before allocating any GL objects or retiring the existing model.
        var geometry = data.geometry;
        mode.requireCapacity(geometry.body().boneCount());
        if (geometry.left() != null) mode.requireCapacity(geometry.left().boneCount());
        if (geometry.right() != null) mode.requireCapacity(geometry.right().boneCount());
        model = geometry.body();
        textureWidth = data.image.getWidth();
        textureHeight = data.image.getHeight();
        // Only an eligible session template needs a coverage mask. Copy it once, never read back from GL.
        coverage = data.coverage;
        width = geometry.width();
        height = geometry.height();
        palette = ByteBuffer.allocateDirect(model.boneCount() * YsmModel.BONE_STRIDE)
            .order(ByteOrder.nativeOrder());
        mesh = new StaticMesh(model.vertices(), model.solidCount(), model.translucentCount());
        Arm left = null, right = null;
        PoseDriver candidate = null;
        try {
            driver = candidate = new PoseDriver(geometry.rig(), model, mode, data.session);
            leftArm = left = Arm.upload(geometry.left());
            rightArm = right = Arm.upload(geometry.right());
            texture = upload(data.image);
        } catch (RuntimeException | Error failure) {
            if (candidate != null) candidate.close();
            if (right != null) right.mesh().close();
            if (left != null) left.mesh().close();
            mesh.close();
            throw failure;
        }
        var body = new Body(model, mesh, texture, textureWidth, textureHeight, width, height, geometry.rig(), mode);
        shared = new SharedBody<>(body, geometry.staticBytes(textureWidth, textureHeight), geometry.poseBytes(mode), Body::close);
    }

    /** Another tracked player using a live remote upload. Its pose, history and palette remain private. */
    ModelPack(SharedBody<Body> shared) {
        this.shared = shared;
        var body = shared.data;
        model = body.model;
        mesh = body.mesh;
        texture = body.texture;
        textureWidth = body.textureWidth;
        textureHeight = body.textureHeight;
        width = body.width;
        height = body.height;
        coverage = null;
        leftArm = rightArm = null;
        palette = ByteBuffer.allocateDirect(model.boneCount() * YsmModel.BONE_STRIDE).order(ByteOrder.nativeOrder());
        shared.retain();
        try {
            driver = new PoseDriver(body.rig, model, body.mode, true);
        } catch (RuntimeException | Error failure) {
            shared.release();
            throw failure;
        }
    }

    /** A null override selects active.txt. A null result explicitly selects the vanilla skin. */
    static Prepared prepare(Path local, String name) throws IOException {
        if (name == null) {
            Path selection = local.resolve("active.txt");
            if (Files.notExists(selection)) return null;
            name = new String(PlayerAsset.readLocal(local, "active.txt", 1024), StandardCharsets.UTF_8).strip();
        }
        if (name.isEmpty()) return null;
        Path custom = local.resolve("custom");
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
        var asset = PlayerAsset.load(root, ModelPack.class);
        String arms = asset.arms() == null ? null : new String(asset.arms(), StandardCharsets.UTF_8);
        var image = NativeImage.read(asset.png());
        try {
            int w = image.getWidth(), h = image.getHeight();
            IntBinaryOperator alpha = (x, y) -> image.getPixel(x, y) >>> 24;
            byte[] coverage = null;
            if (w <= 256 && h <= 256) {
                coverage = new byte[w * h];
                for (int i = 0; i < coverage.length; i++) coverage[i] = (byte)alpha.applyAsInt(i % w, i / w);
            }
            var geometry = BakedAvatar.bake(asset.bodyJson(), arms, asset.widthScale(), asset.heightScale(),
                asset.physics(), asset.fromManifest(), w, h, alpha);
            return new Prepared(name, image, geometry, coverage, false);
        } catch (RuntimeException | Error failure) {
            image.close();
            throw failure;
        }
    }

    /** Worker only. The bounded avatar format carries no manifest, file references or physics. */
    static Prepared prepare(SkinAsset asset, boolean arms) {
        var geometry = BakedAvatar.session(asset, arms);
        try {
            return new Prepared("@session", ClientSkins.image(asset.palette()), geometry, null, true);
        } catch (RuntimeException | Error failure) {
            geometry.close();
            throw failure;
        }
    }

    static int upload(NativeImage image) {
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
            if (glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) != image.getWidth())
                throw new IllegalStateException("Cannot allocate the skin texture");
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
        if (closed) return;
        closed = true;
        driver.close();
        if (rightArm != null) rightArm.mesh().close();
        if (leftArm != null) leftArm.mesh().close();
        shared.release();
    }
}
