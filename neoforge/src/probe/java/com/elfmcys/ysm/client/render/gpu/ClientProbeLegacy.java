package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.platform.NativeImage;
import dev.engine_room.flywheel.backend.pose.GpuPose;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL33C.*;

/**
 * Optional developer-only body fixture. The pinned 1.20.1 importer and its dependencies
 * live in a separate loader. No MC classes, GL handles or converted files cross that boundary.
 */
final class ClientProbeLegacy implements AutoCloseable {
    private final URLClassLoader loader;
    private final Map<?, ?> data;
    private final ByteBuffer locals;
    private final ByteBuffer readback;
    private final ToDoubleFunction<ByteBuffer> reference;
    private final int yaw;
    private final float rest;
    final int bones;
    final int vertices;
    private StaticMesh mesh;
    private GpuPose compute;
    private int texture;
    int minSamples = Integer.MAX_VALUE;

    static ClientProbeLegacy open() {
        String model = System.getProperty("ysm.probe.model");
        if (model == null) return null;
        try {
            var files = System.getProperty("ysm.probe.classpath").split(File.pathSeparator);
            URL[] urls = new URL[files.length];
            for (int i = 0; i < files.length; i++) urls[i] = Path.of(files[i]).toRealPath().toUri().toURL();
            var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
            var thread = Thread.currentThread();
            var previous = thread.getContextClassLoader();
            try {
                // Legacy SLF4J and other ServiceLoaders must only see providers from their own runtime.
                thread.setContextClassLoader(loader);
                var entry = loader.loadClass("dev.engine_room.flywheel.legacy.LegacyCheck");
                var preview = entry.getMethod("preview", Path.class, Path.class);
                var data = preview.invoke(null, Path.of(model), Path.of(System.getProperty("ysm.probe.dll")));
                return new ClientProbeLegacy(loader, (Map<?, ?>)data);
            } catch (Throwable t) {
                loader.close();
                throw t;
            } finally {
                thread.setContextClassLoader(previous);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Local YSM preview import failed", e);
        }
    }

    @SuppressWarnings("unchecked")
    private ClientProbeLegacy(URLClassLoader loader, Map<?, ?> data) {
        this.loader = loader;
        this.data = data;
        locals = (ByteBuffer)data.get("locals");
        reference = (ToDoubleFunction<ByteBuffer>)data.get("verify");
        bones = locals.remaining() / GpuPose.SCALED_LOCAL_STRIDE;
        vertices = ((ByteBuffer)data.get("triangles")).remaining() / YsmModel.VERTEX_STRIDE;
        yaw = (int)data.get("head") * GpuPose.SCALED_LOCAL_STRIDE + 4;
        if (bones <= 128 || yaw < 0) throw new IllegalArgumentException("Expected a wide skeleton with a Head bone");
        rest = locals.getFloat(yaw);
        readback = ByteBuffer.allocateDirect(bones * GpuPose.PALETTE_STRIDE).order(ByteOrder.nativeOrder());
    }

    private void upload() {
        var source = (ByteBuffer)data.get("triangles");
        // Treat legacy faces as double-sided cutouts. The fixture has binary alpha.
        for (int i = 32; i < source.limit(); i += YsmModel.VERTEX_STRIDE)
            source.putInt(i, source.getInt(i) | 1 << 16);
        mesh = new StaticMesh(source, vertices, 0);
        compute = GpuPose.storage((ByteBuffer)data.get("skeleton"), true);
        try (var image = new NativeImage((int)data.get("width"), (int)data.get("height"), false)) {
            var pixels = (ByteBuffer)data.get("rgba");
            MemoryUtil.memCopy(MemoryUtil.memAddress(pixels), image.getPointer(), pixels.remaining());
            texture = ModelPack.upload(image);
        }
    }

    float draw(PlayerModels host, BonePalette mode, DrawInputs d, float width, float height, float angle, boolean verify) {
        if (mode != BonePalette.SSBO) throw new AssertionError("Expected SSBO body");
        if (mesh == null) upload();
        locals.putFloat(yaw, rest + angle);
        int buffer = compute.solve(locals, 1f / 60, 0, 0, 0, false);
        if (buffer == 0) throw new AssertionError("No GPU pose");
        float xz = (float)data.get("widthScale") / width;
        var pose = new Matrix4f(d.pose()).scale(xz, (float)data.get("heightScale") / height, xz);
        var inputs = new DrawInputs(d.modelView(), d.projection(), pose, pose.normal(new Matrix3f()),
            d.light0(), d.light1(), d.argb(), d.packedLight(), d.packedOverlay(), d.fogColor(), d.fogStart(),
            d.fogEnd(), d.fogShape(), texture, d.overlayTexture(), d.lightTexture(), d.depthTexture(), d.width(), d.height());
        if (!verify) {
            if (!host.submit(mesh, readback, inputs, buffer)) throw new AssertionError("Legacy draw failed");
            return 0;
        }
        int query = glGenQueries();
        try {
            glBeginQuery(GL_SAMPLES_PASSED, query);
            try {
                if (!host.submit(mesh, readback, inputs, buffer)) throw new AssertionError("Legacy draw failed");
            } finally {
                glEndQuery(GL_SAMPLES_PASSED);
            }
            int samples = glGetQueryObjecti(query, GL_QUERY_RESULT);
            if (samples < 1000) throw new AssertionError("Missing visible body: " + samples);
            minSamples = Math.min(minSamples, samples);
        } finally {
            glDeleteQueries(query);
        }
        int previous = glGetInteger(GL_COPY_READ_BUFFER);
        try {
            glBindBuffer(GL_COPY_READ_BUFFER, buffer);
            if (glGetBufferParameteri(GL_COPY_READ_BUFFER, GL_BUFFER_SIZE) != readback.remaining())
                throw new AssertionError("Wrong SSBO size");
            glGetBufferSubData(GL_COPY_READ_BUFFER, 0, readback);
            return (float)reference.applyAsDouble(readback);
        } finally {
            glBindBuffer(GL_COPY_READ_BUFFER, previous);
        }
    }

    @Override
    public void close() {
        if (texture != 0) glDeleteTextures(texture);
        if (compute != null) compute.close();
        if (mesh != null) mesh.close();
        try {
            loader.close();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
