package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL43C.*;

/** Independent driver smoke test. Compiles the production renderer with JOML and LWJGL. */
public final class RenderProbe {
    private static final int SIZE = 32;
    private static final int CENTER = SIZE / 2;
    private final BonePalette mode = BonePalette.current();
    private final int boneIndex = mode == BonePalette.SSBO ? 572 : 127;
    private static final int WHITE = 0, CLEAR = 1, RED = 2, BLUE = 3, GREEN = 4;
    private static final float HALF = 128f / 255f;
    private final ByteBuffer bones = BufferUtils.createByteBuffer((boneIndex + 1) * YsmModel.BONE_STRIDE);

    public static void main(String[] args) throws Exception {
        if (!glfwInit()) throw new IllegalStateException("GLFW init failed");
        try {
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            int context = Integer.getInteger("probe.context", 33);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, context / 10);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, context % 10);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            long window = glfwCreateWindow(SIZE, SIZE, "YSM render probe", 0, 0);
            if (window == 0) throw new IllegalStateException("Requested OpenGL context unavailable");
            try {
                glfwMakeContextCurrent(window);
                var caps = GL.createCapabilities();
                System.out.printf("%s / %s / GL40=%s ARB_draw_buffers_blend=%s%n",
                    glGetString(GL_RENDERER), glGetString(GL_VERSION), caps.OpenGL40, caps.GL_ARB_draw_buffers_blend);
                RenderSystem.initRenderThread();
                long initialBytes = FlwMemoryTracker.getGpuMemory();
                new RenderProbe().run();
                if (args.length == 1) PhysicsProbe.run(java.nio.file.Path.of(args[0]));
                if (FlwMemoryTracker.getGpuMemory() != initialBytes)
                    throw new AssertionError("Flywheel GPU memory was not released");
                checkError("cleanup");
                System.out.println("PASS: GPU bone transforms, labPBR, alpha split, OIT order, depth and draw state");
            } finally {
                glfwDestroyWindow(window);
            }
        } finally {
            glfwTerminate();
        }
    }

    private void run() {
        System.out.printf("palette=%s testBone=%d%n", mode, boneIndex);
        int color = texture(GL_RGBA8, GL_RGBA);
        int depth = texture(GL_DEPTH_COMPONENT24, GL_DEPTH_COMPONENT);
        int base = texture(GL_RGBA8, GL_RGBA,
            1, 1, 1, 1,   1, 1, 1, 0,   1, 0, 0, HALF,   0, 0, 1, HALF,   0, 1, 0, 1);
        int overlay = texture(GL_RGBA8, GL_RGBA, 0, 0, 0, 1);
        int light = texture(GL_RGBA8, GL_RGBA, 1, 1, 1, 1);
        int target = glGenFramebuffers();
        int vao = glGenVertexArrays();
        int hostBuffer = glGenBuffers();
        int hostSampler = glGenSamplers();
        try {
            glBindFramebuffer(GL_FRAMEBUFFER, target);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("Incomplete probe FBO");
            // Test a nonzero range and an independent generic binding for either palette path.
            glViewport(1, 2, SIZE - 2, SIZE - 5);
            glBindVertexArray(vao);
            int alignment = glGetInteger(mode == BonePalette.SSBO
                ? GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT : GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT);
            int bufferTarget = mode.target;
            glBindBuffer(bufferTarget, hostBuffer);
            glBufferData(bufferTarget, alignment + 64L, GL_DYNAMIC_DRAW);
            glBindBufferRange(bufferTarget, 0, hostBuffer, alignment, 64L);
            glBindBuffer(bufferTarget, 0);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, hostBuffer);
            glBindBuffer(GL_COPY_WRITE_BUFFER, hostBuffer);
            glBindSampler(1, hostSampler);
            for (int i = 3; i <= 4; i++) {
                glActiveTexture(GL_TEXTURE0 + i);
                glBindTexture(GL_TEXTURE_2D, i == 3 ? base : overlay);
                glBindSampler(i, hostSampler);
            }
            glActiveTexture(GL_TEXTURE5);
            glEnable(GL_DEPTH_TEST);
            glEnable(GL_CULL_FACE);
            glColorMaski(1, true, false, true, false);
            glBlendFunc(GL_ONE, GL_ZERO);
            var inputs = new DrawInputs(new Matrix4f(), new Matrix4f(), new Matrix4f(), new Matrix3f(),
                new Vector3f(0, 0, 1), new Vector3f(1, 0, 0), 0xffffffff, 0, 0,
                new Vector4f(), 10, 20, 0, base, overlay, light, depth, SIZE, SIZE);
            try (var pipeline = new BonePipeline(mode)) {
                checkError("pipeline init");
                checkBones(pipeline, inputs);
                checkTransparency(pipeline, inputs);
                checkMaterials(pipeline, inputs);
                if (mode == BonePalette.SSBO) checkGroup(pipeline, inputs);
            }
        } finally {
            glDeleteSamplers(hostSampler);
            glDeleteBuffers(hostBuffer);
            glDeleteVertexArrays(vao);
            glDeleteFramebuffers(target);
            glDeleteTextures(new int[] {color, depth, base, overlay, light});
        }
    }

    private void checkMaterials(BonePipeline pipeline, DrawInputs inputs) {
        int[] before = state();
        pipeline.preparePbr();
        if (!Arrays.equals(before, state())) throw new AssertionError("Material program init changed draw state");
        int normal = glGenTextures(), specular = glGenTextures();
        try (var solid = mesh(1, WHITE); var mixed = mesh(0, RED)) {
            var pbr = new DrawInputs(inputs.modelView(), inputs.projection(), inputs.pose(), inputs.normal(),
                inputs.light0(), inputs.light1(), inputs.argb(), inputs.packedLight(), inputs.packedOverlay(),
                inputs.fogColor(), inputs.fogStart(), inputs.fogEnd(), inputs.fogShape(), inputs.baseTexture(),
                inputs.overlayTexture(), inputs.lightTexture(), inputs.depthTexture(), SIZE, SIZE, normal, specular);
            bone(0xffffffff, 0, true);
            // White dielectric with one front light, the other tangent. 255 disables emission.
            material(normal, 128, 128, 255, 255);
            material(specular, 0, 0, 0, 255);
            draw(pipeline, solid, pbr);
            float flat = (float)Math.sqrt(0.16 + 0.78);
            pixel("flat dielectric", CENTER, flat, flat, flat, 1);
            material(normal, 128, 255, 255, 255);
            float tilted = (float)Math.sqrt(0.16 + 0.78 * Math.sqrt(255) / 128);
            draw(pipeline, solid, pbr);
            pixel("tangent-space normal", CENTER, tilted, tilted, tilted, 1);
            draw(pipeline, mixed, pbr);
            pixel("translucent material", CENTER, tilted * HALF, 0, 0, HALF);
            depth("translucent material depth", 1);
            material(specular, 0, 0, 0, 254);
            draw(pipeline, mixed, pbr);
            pixel("emissive material", CENTER, HALF, 0, 0, HALF);

            material(normal, 128, 128, 255, 255);
            material(specular, 0, 231, 0, 255);
            draw(pipeline, solid, pbr);
            float gold = (float)Math.sqrt(0.66 + 0.78 * 0.25);
            pixel("gold", CENTER, gold, gold * (float)Math.sqrt(0.766), gold * (float)Math.sqrt(0.336), 1);
            material(specular, 200, 231, 0, 255);
            draw(pipeline, solid, pbr);
            pixel("polished gold at reflection peak", CENTER, 1, 1, 1, 1);
            draw(pipeline, solid, inputs);
            pixel("plain after material", CENTER, 1, 1, 1, 1);
        } finally {
            glDeleteTextures(normal);
            glDeleteTextures(specular);
        }
    }

    private static void material(int id, int r, int g, int b, int a) {
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        glBindTexture(GL_TEXTURE_2D, id);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 1, 1, 0, GL_RGBA, GL_FLOAT,
            new float[]{r / 255f, g / 255f, b / 255f, a / 255f});
        glBindTexture(GL_TEXTURE_2D, texture);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
    }

    private void checkBones(BonePipeline pipeline, DrawInputs inputs) {
        // The same immutable mesh must move when only the palette changes.
        try (var mesh = mesh(1, WHITE)) {
            if (mesh.bytes() != 6 * 36 || FlwMemoryTracker.getGpuMemory() < mesh.bytes())
                throw new AssertionError("Expected a resident six-vertex Flywheel mesh");
            bone(0xff0000ff, 0, true);
            draw(pipeline, mesh, inputs);
            pixel("opaque red", CENTER, 1, 0, 0, 1);
            depth("solid depth", 0.5f);
            bone(0xff0000ff, 0, false);
            draw(pipeline, mesh, inputs);
            pixel("hidden", CENTER, 0, 0, 0, 0);
            depth("hidden depth", 1);
            bone(0x00ff0000, 0.5f, true);
            draw(pipeline, mesh, inputs);
            pixel("vacated", CENTER, 0, 0, 0, 0);
            pixel("translated blue, opaque ignores bone alpha", CENTER + SIZE / 4, 0, 0, 1, 1);
        }
    }

    private void checkGroup(BonePipeline pipeline, DrawInputs inputs) {
        int[] palettes = new int[2];
        int saved = glGetInteger(GL_COPY_WRITE_BUFFER_BINDING);
        glGenBuffers(palettes);
        try (var opaque = mesh(1, WHITE); var translucent = mesh(0, RED, BLUE)) {
            try {
                for (int i = 0; i < palettes.length; i++) {
                    // Distinct SSBOs move and tint the *same* mesh to opposite sides of the FBO.
                    bone(i == 0 ? 0xff0000ff : 0xffff0000, i == 0 ? -.5f : .5f, true);
                    glBindBuffer(GL_COPY_WRITE_BUFFER, palettes[i]);
                    glBufferData(GL_COPY_WRITE_BUFFER, bones, GL_STATIC_DRAW);
                }
            } finally {
                glBindBuffer(GL_COPY_WRITE_BUFFER, saved);
            }
            var actors = new DrawInputs[]{inputs, inputs};
            var expected = new int[SIZE * SIZE];
            var expectedDepth = new float[SIZE * SIZE];
            var actual = new int[SIZE * SIZE];
            var actualDepth = new float[SIZE * SIZE];
            for (var selected : new StaticMesh[]{opaque, translucent}) {
                for (int round = 0; round < 2; round++) {
                    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
                    int[] before = state();
                    for (int palette : palettes) pipeline.draw(selected, bones, inputs, palette);
                    glReadPixels(0, 0, SIZE, SIZE, GL_RGBA, GL_UNSIGNED_BYTE, expected);
                    glReadPixels(0, 0, SIZE, SIZE, GL_DEPTH_COMPONENT, GL_FLOAT, expectedDepth);
                    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
                    pipeline.drawGroup(selected, actors, palettes);
                    glReadPixels(0, 0, SIZE, SIZE, GL_RGBA, GL_UNSIGNED_BYTE, actual);
                    glReadPixels(0, 0, SIZE, SIZE, GL_DEPTH_COMPONENT, GL_FLOAT, actualDepth);
                    if (!Arrays.equals(before, state()) || !Arrays.equals(expected, actual)
                            || !Arrays.equals(expectedDepth, actualDepth))
                        throw new AssertionError("Group changed host pixels, depth or GL bindings");
                    int left = actual[CENTER * SIZE + CENTER / 2];
                    int right = actual[CENTER * SIZE + CENTER * 3 / 2];
                    if (left == 0 || right == 0 || left == right || actual[CENTER * SIZE + CENTER] != 0)
                        throw new AssertionError("Missing, shared or stale actor palette");
                    if (selected == opaque) {
                        pixel("group left", CENTER / 2, 1, 0, 0, 1);
                        pixel("group right", CENTER * 3 / 2, 0, 0, 1, 1);
                    }
                    checkError("independent group palettes");
                    int swap = palettes[0];
                    palettes[0] = palettes[1];
                    palettes[1] = swap;
                }
            }
            System.out.println("YSM_GROUP_PASS actors=2 distinctPalettes=true opaque=true oit=true orders=2");
        } finally {
            glDeleteBuffers(palettes);
        }
    }

    private void checkTransparency(BonePipeline pipeline, DrawInputs inputs) {
        bone(0xffffffff, 0, true);
        try (var mesh = mesh(0, CLEAR)) {
            draw(pipeline, mesh, inputs);
            pixel("alpha zero", CENTER, 0, 0, 0, 0);
            depth("alpha zero depth", 1);
        }
        try (var mesh = mesh(0, GREEN)) {
            draw(pipeline, mesh, inputs);
            pixel("solid in translucent partition", CENTER, 0, 1, 0, 1);
            depth("mixed face writes solid depth", 0.5f);
            bone(0x80ffffff, 0, true);
            draw(pipeline, mesh, inputs);
            pixel("bone alpha", CENTER, 0, HALF, 0, HALF);
            depth("bone alpha depth", 1);
        }
        bone(0xffffffff, 0, true);
        float channel = (1 - (1 - HALF) * (1 - HALF)) / 2;
        // Both layers have equal depth and coverage, so they must contribute equally.
        for (int first : new int[] {RED, BLUE}) {
            try (var mesh = mesh(0, first, first == RED ? BLUE : RED)) {
                draw(pipeline, mesh, inputs);
                pixel(first == RED ? "red then blue" : "blue then red", CENTER, channel, 0, channel, 2 * channel);
                depth("OIT does not write depth", 1);
            }
        }
        try (var mesh = mesh(1, GREEN, RED)) {
            draw(pipeline, mesh, inputs);
            pixel("opaque blocks translucent", CENTER, 0, 1, 0, 1);
            depth("opaque foreground", 0.25f);
        }
    }

    private void bone(int abgr, float x, boolean visible) {
        int offset = boneIndex * YsmModel.BONE_STRIDE;
        new Matrix4f().translation(x, 0, 0).get(offset, bones);
        new Matrix3f().get3x4(offset + 64, bones);
        bones.putInt(offset + 112, abgr).putInt(offset + 116, -1).putInt(offset + 120, visible ? 1 : 0);
    }

    private StaticMesh mesh(int solidFaces, int... texels) {
        var vertices = BufferUtils.createByteBuffer(texels.length * 6 * 36);
        for (int i = 0; i < texels.length; i++) {
            int partition = i < solidFaces ? 0 : 2;
            float z = partition == 0 && texels.length > 1 ? -0.5f : 0;
            for (int corner : new int[] {0, 1, 3, 3, 2, 0}) {
                vertices.putFloat((corner & 1) == 0 ? -0.25f : 0.25f);
                vertices.putFloat((corner & 2) == 0 ? -0.25f : 0.25f).putFloat(z);
                // Span the interior of one texel so derivative-based normal mapping has a real UV basis.
                vertices.putFloat((texels[i] + ((corner & 1) == 0 ? 0.1f : 0.9f)) / 5)
                    .putFloat((corner & 2) == 0 ? 0.1f : 0.9f);
                vertices.putFloat(0).putFloat(0).putFloat(1).putInt(partition << 16 | boneIndex);
            }
        }
        int previousCopy = glGetInteger(GL_COPY_WRITE_BUFFER);
        var mesh = new StaticMesh(vertices.flip(), solidFaces * 6, (texels.length - solidFaces) * 6);
        if (previousCopy != glGetInteger(GL_COPY_WRITE_BUFFER)) {
            mesh.close();
            throw new AssertionError("Upload changed the host copy buffer");
        }
        return mesh;
    }

    private void draw(BonePipeline pipeline, StaticMesh mesh, DrawInputs inputs) {
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        int[] before = state();
        pipeline.draw(mesh, bones, inputs);
        int[] after = state();
        if (!Arrays.equals(before, after))
            throw new AssertionError("Draw leaked GL state: " + Arrays.toString(before) + " -> " + Arrays.toString(after));
        checkError("draw");
    }

    private int[] state() {
        int[] viewport = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewport);
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        int[] slots = new int[10];
        for (int i = 0; i < 5; i++) {
            glActiveTexture(GL_TEXTURE0 + i);
            slots[2 * i] = glGetInteger(GL_TEXTURE_BINDING_2D);
            slots[2 * i + 1] = glGetInteger(GL_SAMPLER_BINDING);
        }
        glActiveTexture(active);
        var mask = BufferUtils.createByteBuffer(4);
        glGetBooleani_v(GL_COLOR_WRITEMASK, 1, mask);
        return new int[] {
            viewport[0], viewport[1], viewport[2], viewport[3], mask.getInt(0),
            slots[0], slots[1], slots[2], slots[3], slots[4], slots[5],
            slots[6], slots[7], slots[8], slots[9],
            glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
            glGetInteger(GL_CURRENT_PROGRAM), glGetInteger(GL_VERTEX_ARRAY_BINDING), active,
            glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING),
            mode == BonePalette.SSBO ? glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING) : 0,
            mode == BonePalette.SSBO ? glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0) : 0,
            mode == BonePalette.SSBO ? glGetIntegeri(GL_SHADER_STORAGE_BUFFER_START, 0) : 0,
            mode == BonePalette.SSBO ? glGetIntegeri(GL_SHADER_STORAGE_BUFFER_SIZE, 0) : 0,
            glGetIntegeri(GL_UNIFORM_BUFFER_START, 0), glGetIntegeri(GL_UNIFORM_BUFFER_SIZE, 0),
            glGetInteger(GL_TEXTURE_BINDING_2D), glGetInteger(GL_UNIFORM_BUFFER_BINDING),
            glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, 0), glGetInteger(GL_DEPTH_FUNC),
            glGetInteger(GL_DEPTH_WRITEMASK), glGetInteger(GL_CULL_FACE), glGetInteger(GL_DEPTH_TEST),
            glGetInteger(GL_BLEND), glGetInteger(GL_BLEND_SRC_RGB), glGetInteger(GL_BLEND_DST_RGB)
        };
    }

    private static int texture(int internal, int format, float... rgba) {
        int id = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, id);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        if (rgba.length == 0)
            glTexImage2D(GL_TEXTURE_2D, 0, internal, SIZE, SIZE, 0, format, GL_FLOAT, 0L);
        else
            glTexImage2D(GL_TEXTURE_2D, 0, internal, rgba.length / 4, 1, 0, format, GL_FLOAT, rgba);
        return id;
    }

    private static void pixel(String label, int x, float r, float g, float b, float a) {
        float[] rgba = new float[4];
        glReadPixels(x, CENTER, 1, 1, GL_RGBA, GL_FLOAT, rgba);
        checkError(label);
        float[] expected = {r, g, b, a};
        for (int i = 0; i < expected.length; i++)
            if (!(Math.abs(rgba[i] - expected[i]) <= 1.5f / 255))
                throw new AssertionError(label + ": expected " + Arrays.toString(expected) + ", got " + Arrays.toString(rgba));
        System.out.println(label + ": " + Arrays.toString(rgba));
    }

    private static void depth(String label, float expected) {
        float[] value = new float[1];
        glReadPixels(CENTER, CENTER, 1, 1, GL_DEPTH_COMPONENT, GL_FLOAT, value);
        checkError(label);
        if (!(Math.abs(value[0] - expected) < 1e-5f))
            throw new AssertionError(label + ": expected " + expected + ", got " + value[0]);
    }

    private static void checkError(String label) {
        int error = glGetError();
        if (error != GL_NO_ERROR)
            throw new AssertionError(label + ": GL error 0x" + Integer.toHexString(error));
    }
}
