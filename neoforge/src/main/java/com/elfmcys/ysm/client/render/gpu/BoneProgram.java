package com.elfmcys.ysm.client.render.gpu;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL33C.*;

/** Programs use bundled shader sources and never compile model-supplied text. */
final class BoneProgram implements AutoCloseable {
    private final int id;
    private final int modelView, projection, pose, normal, light0, light1, tint, light, overlay;
    private final int fogColor, fogStart, fogEnd, fogShape;

    BoneProgram(boolean resolve, boolean oit, BonePalette mode) {
        this(resolve, oit, mode, false);
    }

    BoneProgram(boolean resolve, boolean oit, BonePalette mode, boolean pbr) {
        id = glCreateProgram();
        try {
            attach(GL_VERTEX_SHADER, resolve ? "fullscreen.vert" : "bones.vert", false, mode, pbr);
            attach(GL_FRAGMENT_SHADER, resolve ? "resolve.frag" : "surface.frag", oit, mode, pbr);
            glLinkProgram(id);
            if (glGetProgrami(id, GL_LINK_STATUS) == GL_FALSE)
                throw new IllegalStateException(glGetProgramInfoLog(id));
            glUseProgram(id);
            if (resolve) {
                glUniform1i(location("Accum"), 0);
                glUniform1i(location("Reveal"), 1);
            } else {
                glUniform1i(location("Base"), 0);
                glUniform1i(location("Overlay"), 1);
                glUniform1i(location("Lightmap"), 2);
                if (pbr) {
                    glUniform1i(location("NormalMap"), 3);
                    glUniform1i(location("SpecularMap"), 4);
                }
                if (mode == BonePalette.UBO) {
                    int block = glGetUniformBlockIndex(id, "Bones");
                    if (block == GL_INVALID_INDEX || glGetActiveUniformBlocki(id, block, GL_UNIFORM_BLOCK_DATA_SIZE)
                        != mode.maxBones * YsmModel.BONE_STRIDE)
                        throw new IllegalStateException("Unexpected bone palette layout");
                    glUniformBlockBinding(id, block, 0);
                }
            }
            modelView = location("ModelView");
            projection = location("Projection");
            pose = location("Pose");
            normal = location("PoseNormal");
            light0 = location("Light0");
            light1 = location("Light1");
            tint = location("Tint");
            light = location("PackedLight");
            overlay = location("PackedOverlay");
            fogColor = location("FogColor");
            fogStart = location("FogStart");
            fogEnd = location("FogEnd");
            fogShape = location("FogShape");
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private void attach(int stage, String file, boolean oit, BonePalette mode, boolean pbr) {
        String text;
        try (var source = BoneProgram.class.getResourceAsStream("/assets/ysm/shaders/gpu/" + file)) {
            if (source == null)
                throw new IllegalStateException("Missing " + file);
            text = new String(source.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        if (pbr)
            text = text.replace("#version 330 core", "#version 330 core\n#define LAB_PBR");
        if (mode == BonePalette.SSBO && file.equals("bones.vert"))
            text = text.replace("#version 330 core", org.lwjgl.opengl.GL.getCapabilities().OpenGL43
                ? "#version 430 core\n#define STORAGE"
                : "#version 330 core\n"
                + "#extension GL_ARB_shader_storage_buffer_object : require\n"
                + "#extension GL_ARB_shading_language_420pack : require\n#define STORAGE");
        if (oit)
            text = text.replace("#version 330 core", "#version 330 core\n#define OIT");
        int shader = glCreateShader(stage);
        try {
            glShaderSource(shader, text);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE)
                throw new IllegalStateException(file + ": " + glGetShaderInfoLog(shader));
            glAttachShader(id, shader);
        } finally {
            glDeleteShader(shader);
        }
    }

    private int location(String name) {
        return glGetUniformLocation(id, name);
    }

    void bind() {
        glUseProgram(id);
    }

    void bind(DrawInputs d) {
        bind();
        try (var stack = MemoryStack.stackPush()) {
            var matrix = stack.mallocFloat(16);
            glUniformMatrix4fv(modelView, false, d.modelView().get(matrix));
            glUniformMatrix4fv(projection, false, d.projection().get(matrix));
            glUniformMatrix4fv(pose, false, d.pose().get(matrix));
            glUniformMatrix3fv(normal, false, d.normal().get(matrix.limit(9)));
        }
        glUniform3f(light0, d.light0().x, d.light0().y, d.light0().z);
        glUniform3f(light1, d.light1().x, d.light1().y, d.light1().z);
        int c = d.argb();
        glUniform4f(tint, (c >> 16 & 255) / 255f, (c >> 8 & 255) / 255f, (c & 255) / 255f, (c >>> 24) / 255f);
        glUniform1i(light, d.packedLight());
        glUniform1i(overlay, d.packedOverlay());
        var fog = d.fogColor();
        glUniform4f(fogColor, fog.x, fog.y, fog.z, fog.w);
        glUniform1f(fogStart, d.fogStart());
        glUniform1f(fogEnd, d.fogEnd());
        glUniform1i(fogShape, d.fogShape());
    }

    @Override
    public void close() {
        glDeleteProgram(id);
    }
}
