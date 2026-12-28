package com.elfmcys.ysm.client.render.gpu;

import dev.engine_room.flywheel.api.skin.SkinAsset;
import dev.engine_room.flywheel.backend.pose.GpuPose;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.lwjgl.opengl.GL33C.*;

/** Optional Mare-io FWY2 fixture. GPU readback belongs to this hidden-context probe only. */
final class PhysicsProbe {
    private static final int FRAMES = 120;
    private static final float STEP = 1f / 60;

    static void run(Path avatar) throws IOException {
        if (!GpuPose.supported()) throw new AssertionError("Compute backend required");
        SkinAsset asset;
        try (var input = Files.newInputStream(avatar)) {
            asset = SkinAsset.decode(input.readNBytes(SkinAsset.MAX_BYTES + 1));
        }
        var mode = BonePalette.current();
        try (var data = BakedAvatar.session(asset, false)) {
            var rig = data.rig();
            if (rig.springs() != 3 || data.body().motions == null || data.body().motions.length != 2)
                throw new AssertionError("Expected Mare-io FWY2 with three springs and two motion tracks");
            mode.requireCapacity(data.body().boneCount());
            int palette;
            try (var gpu = mode == BonePalette.SSBO ? GpuPose.storage(rig.skeleton(), false) : new GpuPose(rig.skeleton())) {
                palette = compare(data.body(), rig, gpu);
            }
            if (glIsBuffer(palette)) throw new AssertionError("Leaked compute palette");
        }
    }

    private static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    private static int bone(YsmModel model, String name) {
        for (int i = 0; i < model.boneCount(); i++)
            if (model.boneName(i).equals(name)) return i;
        throw new AssertionError("Missing fixture bone " + name);
    }

    private static int compare(YsmModel model, PoseRig rig, GpuPose gpu) {
        var mirror = new PoseSnapshot(rig);
        var animated = new PoseSnapshot(rig);
        var locals = buffer(rig.skeleton().remaining());
        var actual = buffer(model.boneCount() * GpuPose.PALETTE_STRIDE);
        var cpu = buffer(actual.capacity());
        var rigid = buffer(actual.capacity());
        int right = bone(model, "RightEar") * PoseRig.STRIDE;
        int left = bone(model, "LeftEar") * PoseRig.STRIDE + 8;
        int tail = bone(model, "Tail"), mid = bone(model, "TailMid"), end = bone(model, "TailEnd");
        float maxError = 0, peak = 0, resetError = 0;
        int palette = 0;
        for (int frame = 0; frame < FRAMES; frame++) {
            boolean reset = frame == 0 || frame == 90;
            float dx = frame == 20 ? 0.24f : 0;
            double tick = frame / 3.0;
            boolean preview = frame >= 60, crouch = frame == 47;
            float speed = frame == 48 ? 0.5f : 0;
            model.locals(locals, 0, 0, 0, speed, crouch, null, null);
            float restRight = locals.getFloat(right), restLeft = locals.getFloat(left);
            model.applyMotions(locals, tick, speed, crouch, preview);
            double sine = Math.sin(tick * 2 * Math.PI / 40);
            double idle = preview || crouch || speed > 0 ? 0 : Math.toRadians(12 * sine);
            double entrance = preview ? Math.toRadians(20 * sine) : 0;
            if (!(Math.abs(locals.getFloat(right) - restRight - idle) < 1e-6)
                || !(Math.abs(locals.getFloat(left) - restLeft - entrance) < 1e-6))
                throw new AssertionError("Unexpected IDLE / PREVIEW motion at " + frame);

            palette = gpu.solve(locals, STEP, dx, 0, 0, reset);
            int previous = glGetInteger(GL_COPY_READ_BUFFER);
            try {
                glBindBuffer(GL_COPY_READ_BUFFER, palette);
                glGetBufferSubData(GL_COPY_READ_BUFFER, 0, actual);
            } finally {
                glBindBuffer(GL_COPY_READ_BUFFER, previous);
            }
            // Identical authored animation, with and without a simulated history.
            mirror.begin(locals, false, true, STEP, dx, 0, 0, reset);
            mirror.write(cpu);
            animated.begin(locals, false, false, 0, 0, 0, 0, false);
            animated.write(rigid);
            for (int i = 0; i < model.boneCount(); i++) {
                int offset = i * GpuPose.PALETTE_STRIDE;
                boolean spring = i == tail || i == mid || i == end;
                if (spring != (rig.skeleton().getFloat(i * PoseRig.STRIDE + 28) > 0))
                    throw new AssertionError("Unexpected spring binding");
                for (int k = 0; k < 112; k += 4) {
                    if (k >= 64 && k % 16 == 12) continue; // std140 mat3 padding
                    float value = actual.getFloat(offset + k);
                    float error = Math.abs(value - cpu.getFloat(offset + k));
                    float delta = Math.abs(value - rigid.getFloat(offset + k));
                    if (!(error <= (spring ? 5e-4f : 1e-4f)) || !Float.isFinite(delta)
                        || (reset || !spring) && delta > 1e-4f)
                        throw new AssertionError("Pose mismatch at frame " + frame + " bone " + i + " byte " + k
                            + " error=" + error + " rigidDelta=" + delta);
                    maxError = Math.max(maxError, error);
                    if (reset) resetError = Math.max(resetError, delta);
                    if (spring && frame == 20) peak = Math.max(peak, delta);
                }
                for (int k = 112; k < 128; k += 4)
                    if (actual.getInt(offset + k) != cpu.getInt(offset + k)) throw new AssertionError("Bone attributes");
            }
        }
        if (peak < 0.1f) throw new AssertionError("Missing lateral impulse response");
        System.out.printf("FWY2_PHYSICS_PASS frames=%d springs=3 motions=2 maxError=%g impulseDelta=%g resetError=%g%n",
            FRAMES, maxError, peak, resetError);
        return palette;
    }
}
