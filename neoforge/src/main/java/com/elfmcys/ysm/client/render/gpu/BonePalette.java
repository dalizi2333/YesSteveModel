package com.elfmcys.ysm.client.render.gpu;

import org.lwjgl.opengl.GL;

import static org.lwjgl.opengl.GL43C.*;

/** Selected once for a render context and shared by the pose solver, the shaders and state restoration. */
enum BonePalette {
    SSBO(GL_SHADER_STORAGE_BUFFER, GL_SHADER_STORAGE_BUFFER_BINDING, GL_SHADER_STORAGE_BUFFER_START,
        GL_SHADER_STORAGE_BUFFER_SIZE, YsmModel.MAX_BONES),
    UBO(GL_UNIFORM_BUFFER, GL_UNIFORM_BUFFER_BINDING, GL_UNIFORM_BUFFER_START, GL_UNIFORM_BUFFER_SIZE, 128);

    final int target, binding, start, size, maxBones;

    BonePalette(int target, int binding, int start, int size, int maxBones) {
        this.target = target;
        this.binding = binding;
        this.start = start;
        this.size = size;
        this.maxBones = maxBones;
    }

    static BonePalette current() {
        var caps = GL.getCapabilities();
        boolean storage = (caps.OpenGL43 || caps.GL_ARB_shader_storage_buffer_object
            && caps.GL_ARB_shading_language_420pack) && glGetInteger(GL_MAX_VERTEX_SHADER_STORAGE_BLOCKS) > 0;
        return choose(System.getProperty("ysm.gpu.palette", "ssbo"), storage);
    }

    static BonePalette choose(String preference, boolean storage) {
        return switch (preference) {
            case "ubo" -> UBO;
            case "ssbo", "auto" -> storage ? SSBO : UBO;
            default -> throw new IllegalArgumentException("Unknown ysm.gpu.palette: " + preference);
        };
    }

    void requireCapacity(int count) {
        if (count < 1 || count > maxBones)
            throw new IllegalArgumentException(this + " supports 1.." + maxBones + " bones, got " + count);
    }
}
