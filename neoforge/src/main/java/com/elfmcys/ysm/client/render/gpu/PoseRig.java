package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.util.Map;

/** Parent-first rig and optional local visual springs. This sidecar is not part of the YSM schema. */
record PoseRig(ByteBuffer skeleton, int springs, ByteBuffer constraints) {
    static final int STRIDE = 48;

    PoseRig(ByteBuffer skeleton, int springs) {
        this(skeleton, springs, null);
    }

    static PoseRig build(ByteBuffer data, Map<String, Integer> indices, JsonObject config) {
        if (config == null) return new PoseRig(data, 0);
        number(config.get("version"), 1, 1);
        if (!config.has("springs")
            || !config.get("springs").isJsonArray())
            throw new IllegalArgumentException("Expected flywheel.physics.json v1 with a springs array");

        var springs = config.getAsJsonArray("springs");
        for (var element : springs) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Expected spring object");
            var spring = element.getAsJsonObject();
            var bone = spring.get("bone");
            Integer index = bone != null && bone.isJsonPrimitive() && bone.getAsJsonPrimitive().isString()
                ? indices.get(bone.getAsString()) : null;
            if (index == null) throw new IllegalArgumentException("Unknown spring bone " + bone);
            int base = index * STRIDE;
            if (data.getFloat(base + 28) != 0) throw new IllegalArgumentException("Duplicate spring " + bone);
            var tip = spring.get("tip");
            if (tip == null || !tip.isJsonArray() || tip.getAsJsonArray().size() != 3)
                throw new IllegalArgumentException("Expected tip [x,y,z] for " + bone);
            float lengthSquared = 0;
            for (int axis = 0; axis < 3; axis++) {
                float coordinate = number(tip.getAsJsonArray().get(axis), -4096, 4096);
                float offset = coordinate / (axis == 0 ? -16 : 16) - data.getFloat(base + 4 * axis);
                lengthSquared += offset * offset;
                data.putFloat(base + 16 + 4 * axis, offset);
            }
            if (!(lengthSquared > 1e-8f && Float.isFinite(lengthSquared)))
                throw new IllegalArgumentException("Degenerate spring " + bone);
            data.putFloat(base + 28, (float)Math.toRadians(number(spring.get("limit"), 0.01f, 80)));
            data.putFloat(base + 32, number(spring.get("stiffness"), 0, 10000));
            data.putFloat(base + 36, number(spring.get("drag"), 0, 1000));
            data.putFloat(base + 40, number(spring.get("gravity"), 0, 1000));
        }
        return new PoseRig(data, springs.size());
    }

    private static float number(JsonElement element, float min, float max) {
        if (element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) {
            float value = element.getAsFloat();
            if (value >= min && value <= max) return value;
        }
        throw new IllegalArgumentException("Expected a number in [" + min + ", " + max + "], got " + element);
    }
}
