package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.engine_room.flywheel.api.skin.AvatarEffects;
import dev.engine_room.flywheel.api.skin.SkinAsset;
import java.nio.ByteBuffer;

/** Bind the validated wire data once. No executable expressions or per-frame bone lookups. */
final class SessionFeatures {
    static AvatarEffects effects(SkinAsset asset) {
        try {
            return asset.effects();
        } catch (NoSuchMethodError legacyFlywheel) {
            // An earlier host can only decode FWY1 and never negotiates the new payload.
            return null;
        }
    }

    static JsonObject physics(AvatarEffects effects) {
        if (effects == null || effects.springs().isEmpty()) return null;
        var config = new JsonObject();
        var springs = new JsonArray();
        config.addProperty("version", 1);
        config.add("springs", springs);
        for (var s : effects.springs()) {
            var spec = new JsonObject();
            var tip = new JsonArray();
            tip.add(s.x());
            tip.add(s.y());
            tip.add(s.z());
            spec.addProperty("bone", s.bone());
            spec.add("tip", tip);
            spec.addProperty("limit", s.limit());
            spec.addProperty("stiffness", s.stiffness());
            spec.addProperty("drag", s.drag());
            spec.addProperty("gravity", s.gravity());
            springs.add(spec);
        }
        return config;
    }

    record Motion(int offset, AvatarEffects.Motion track) {
        void sample(ByteBuffer locals, double tick, float speed, boolean crouching, boolean preview) {
            boolean active = switch (track.trigger()) {
                case ALWAYS -> true;
                case PREVIEW -> preview;
                case CROUCH -> !preview && crouching;
                case WALK -> !preview && !crouching && speed > .01f;
                case IDLE -> !preview && !crouching && speed <= .01f;
            };
            if (!active) return;
            double cycle = (tick % track.periodTicks()) / track.periodTicks() + track.phase();
            float scale = (float)Math.toRadians(Math.sin(cycle * (2 * Math.PI)));
            locals.putFloat(offset, locals.getFloat(offset) + scale * track.x());
            locals.putFloat(offset + 4, locals.getFloat(offset + 4) + scale * track.y());
            locals.putFloat(offset + 8, locals.getFloat(offset + 8) + scale * track.z());
        }
    }

    static Motion[] bind(YsmModel model, AvatarEffects effects) {
        var result = new Motion[effects.motions().size()];
        int count = 0;
        for (var track : effects.motions()) {
            int i = 0;
            while (i < model.boneCount() && !track.bone().equals(model.boneName(i))) i++;
            if (i == model.boneCount()) throw new IllegalArgumentException("Unknown motion bone");
            result[count++] = new Motion(i * PoseRig.STRIDE, track);
        }
        return result;
    }
}
