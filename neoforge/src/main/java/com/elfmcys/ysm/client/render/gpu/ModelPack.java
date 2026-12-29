package com.elfmcys.ysm.client.render.gpu;

import com.elfmcys.ysm.model.PlayerAsset;
import com.mojang.blaze3d.platform.NativeImage;
import dev.engine_room.flywheel.api.asset.RenderAssets;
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
    private final RenderAssets<String, Body>.Instance<Pose> instance;
    final RenderAssets<String, Body>.Asset shared;
    final YsmModel model;
    final StaticMesh mesh;
    final int texture;
    final int normalTexture;
    final int specularTexture;
    final int textureWidth;
    final int textureHeight;
    final byte[] coverage;
    final float width;
    final float height;
    final ByteBuffer palette;
    final PoseDriver driver;
    final Arm leftArm;
    final Arm rightArm;

    /** Shared GL objects and immutable rig. No tracked player, solver or animation history. */
    record Body(YsmModel model, StaticMesh mesh, int texture, int textureWidth, int textureHeight,
                float width, float height, PoseRig rig, BonePalette mode, int normalTexture, int specularTexture,
                Arm leftArm, Arm rightArm, byte[] coverage, long poseBytes, boolean session) {
        void close() {
            if (rightArm != null) rightArm.mesh().close();
            if (leftArm != null) leftArm.mesh().close();
            if (specularTexture != 0) glDeleteTextures(specularTexture);
            if (normalTexture != 0) glDeleteTextures(normalTexture);
            glDeleteTextures(texture);
            mesh.close();
            model.close();
        }
    }

    /** Owns all CPU upload buffers until adopted or discarded. Contains no GL resources. */
    record Prepared(String name, NativeImage image, BakedAvatar geometry, byte[] coverage, boolean session,
                    NativeImage normal, NativeImage specular) implements AutoCloseable {
        long staticBytes() {
            int w = image.getWidth(), h = image.getHeight();
            return geometry.staticBytes(w, h) + (normal == null ? 0 : 8L * w * h)
                + armBytes(geometry.left()) + armBytes(geometry.right());
        }

        private static long armBytes(YsmModel arm) {
            return arm == null ? 0 : (long)(arm.solidCount() + arm.translucentCount()) * YsmModel.VERTEX_STRIDE;
        }

        @Override
        public void close() {
            if (specular != null) specular.close();
            if (normal != null) normal.close();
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

    private record Pose(PoseDriver driver, ByteBuffer palette) {
        static Pose create(Body body) {
            var palette = ByteBuffer.allocateDirect(body.model.boneCount() * YsmModel.BONE_STRIDE)
                .order(ByteOrder.nativeOrder());
            return new Pose(new PoseDriver(body.rig, body.model, body.mode, body.session), palette);
        }

        void close() { driver.close(); }
    }

    /** The upload callback runs only on the first live instance of this key. */
    static ModelPack create(RenderAssets<String, Body> pool, String key, Prepared data, BonePalette mode) {
        var lease = pool.acquire(key, data.staticBytes(), () -> uploadBody(data, mode),
            data.geometry.poseBytes(mode), Pose::create, Pose::close);
        if (lease == null) throw new IllegalStateException("YSM render budget exhausted");
        return new ModelPack(lease);
    }

    static ModelPack share(RenderAssets<String, Body> pool, String key, Body body) {
        var lease = pool.share(key, body.poseBytes, Pose::create, Pose::close);
        if (lease == null) throw new IllegalStateException("No available YSM pose");
        return new ModelPack(lease);
    }

    private ModelPack(RenderAssets<String, Body>.Instance<Pose> instance) {
        this.instance = instance;
        shared = instance.asset();
        var body = instance.gpu();
        model = body.model;
        mesh = body.mesh;
        texture = body.texture;
        normalTexture = body.normalTexture;
        specularTexture = body.specularTexture;
        textureWidth = body.textureWidth;
        textureHeight = body.textureHeight;
        width = body.width;
        height = body.height;
        coverage = body.coverage;
        leftArm = body.leftArm;
        rightArm = body.rightArm;
        driver = instance.state().driver;
        palette = instance.state().palette;
    }

    private static Body uploadBody(Prepared data, BonePalette mode) {
        var geometry = data.geometry;
        var model = geometry.body();
        mode.requireCapacity(model.boneCount());
        if (geometry.left() != null) mode.requireCapacity(geometry.left().boneCount());
        if (geometry.right() != null) mode.requireCapacity(geometry.right().boneCount());
        var mesh = new StaticMesh(model.vertices(), model.solidCount(), model.translucentCount());
        Arm left = null, right = null;
        int base = 0, normal = 0, specular = 0;
        try {
            left = Arm.upload(geometry.left());
            right = Arm.upload(geometry.right());
            base = upload(data.image);
            normal = data.normal == null ? 0 : upload(data.normal);
            specular = data.specular == null ? 0 : upload(data.specular);
            return new Body(model, mesh, base, data.image.getWidth(), data.image.getHeight(),
                geometry.width(), geometry.height(), geometry.rig(), mode, normal, specular, left, right,
                data.coverage, geometry.poseBytes(mode), data.session);
        } catch (RuntimeException | Error failure) {
            if (specular != 0) glDeleteTextures(specular);
            if (normal != 0) glDeleteTextures(normal);
            if (base != 0) glDeleteTextures(base);
            if (right != null) right.mesh().close();
            if (left != null) left.mesh().close();
            mesh.close();
            throw failure;
        }
    }

    /** A null override selects active.txt. A null result explicitly selects the vanilla skin. */
    static String selection(Path local, String name) throws IOException {
        if (name == null) {
            Path selection = local.resolve("active.txt");
            if (Files.notExists(selection)) return null;
            name = new String(PlayerAsset.readLocal(local, "active.txt", 1024), StandardCharsets.UTF_8).strip();
        }
        if (name.isEmpty()) return null;
        return name;
    }

    static Prepared bakeLocal(Path local, String name) throws IOException {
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
        var surface = PlayerAsset.loadSurface(root, ModelPack.class);
        var asset = surface.asset();
        String arms = asset.arms() == null ? null : new String(asset.arms(), StandardCharsets.UTF_8);
        var image = NativeImage.read(asset.png());
        NativeImage normal = null, specular = null;
        try {
            if (surface.normal() != null) {
                normal = NativeImage.read(surface.normal());
                specular = NativeImage.read(surface.specular());
            }
            int w = image.getWidth(), h = image.getHeight();
            IntBinaryOperator alpha = (x, y) -> image.getPixel(x, y) >>> 24;
            byte[] coverage = null;
            if (w <= 256 && h <= 256) {
                coverage = new byte[w * h];
                for (int i = 0; i < coverage.length; i++) coverage[i] = (byte)alpha.applyAsInt(i % w, i / w);
            }
            var geometry = BakedAvatar.bake(asset.bodyJson(), arms, asset.widthScale(), asset.heightScale(),
                asset.physics(), asset.fromManifest(), w, h, alpha);
            return new Prepared(name, image, geometry, coverage, false, normal, specular);
        } catch (RuntimeException | Error | IOException failure) {
            if (specular != null) specular.close();
            if (normal != null) normal.close();
            image.close();
            throw failure;
        }
    }

    /** Worker only. FWY2 adds validated data, never manifest paths or executable controller scripts. */
    static Prepared prepare(SkinAsset asset, boolean arms) {
        var geometry = BakedAvatar.session(asset, arms);
        NativeImage image = null, normal = null, specular = null;
        try {
            image = ClientSkins.image(asset.palette());
            var effects = SessionFeatures.effects(asset);
            if (effects != null && effects.normal() != null) {
                normal = ClientSkins.image(effects.normal());
                specular = ClientSkins.image(effects.specular());
            }
            return new Prepared("@session", image, geometry, null, true, normal, specular);
        } catch (RuntimeException | Error failure) {
            if (specular != null) specular.close();
            if (normal != null) normal.close();
            if (image != null) image.close();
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
        instance.close();
    }
}
