package com.elfmcys.ysm.client.render.gpu;

import java.nio.ByteBuffer;
import java.util.Arrays;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

/**
 * Model-space output for a single installed body. Rigid attachment queries need only their
 * ancestor chains. A read of a GPU-only spring is unavailable without a matching CPU history.
 * No frame or GL pointer escapes through copy operations.
 */
final class PoseSnapshot {
    private final Matrix4f[] world;
    private final Matrix3f normal = new Matrix3f();
    private final boolean[] computed, excluded, physical;
    private final int[] ancestors;
    private final ByteBuffer skeleton;
    private final VisualSprings springs;
    private ByteBuffer locals;
    private boolean scaled;
    private boolean simulate;
    private int stride;

    PoseSnapshot(PoseRig rig) {
        skeleton = rig.skeleton();
        int count = skeleton.remaining() / PoseRig.STRIDE;
        world = new Matrix4f[count];
        ancestors = new int[count];
        computed = new boolean[count];
        excluded = new boolean[count];
        physical = new boolean[count];
        for (int i = 0; i < count; i++) {
            world[i] = new Matrix4f();
            int parent = parent(i);
            physical[i] = isSpring(i) || parent >= 0 && physical[parent];
        }
        springs = rig.springs() == 0 || rig.constraints() != null ? null : new VisualSprings(rig);
    }

    private boolean isSpring(int i) {
        return skeleton.getFloat(i * PoseRig.STRIDE + 28) != 0;
    }

    private int parent(int i) {
        return skeleton.getInt(i * PoseRig.STRIDE + 12);
    }

    void begin(ByteBuffer input, boolean extended, boolean simulate, float dt, float dx, float dy, float dz, boolean reset) {
        begin(input, extended, simulate, dt, dx, dy, dz, 0, reset);
    }

    void begin(ByteBuffer input, boolean extended, boolean simulate, float dt, float dx, float dy, float dz,
               float yaw, boolean reset) {
        locals = input;
        scaled = extended;
        stride = extended ? BoneAttributes.STRIDE : PoseRig.STRIDE;
        Arrays.fill(computed, false);
        boolean restart = reset || !this.simulate;
        this.simulate = simulate;
        if (springs != null && simulate) {
            springs.begin(dt, dx, dy, dz, yaw, restart);
            // Only maintain the time-dependent subset. Everything else can be evaluated lazily.
            for (int i = 0; i < world.length; i++)
                if (isSpring(i)) evaluate(i);
        }
    }

    private boolean evaluate(int i) {
        if (computed[i]) return !excluded[i];
        // An attachment can query the final bone of an arbitrarily deep chain first.
        int pending = 0;
        for (int p = parent(i); p >= 0 && !computed[p]; p = parent(p))
            ancestors[pending++] = p;
        while (pending > 0) evaluateReady(ancestors[--pending]);
        return evaluateReady(i);
    }

    private boolean evaluateReady(int i) {
        computed[i] = true;
        var m = world[i];
        int base = i * stride, pivot = i * PoseRig.STRIDE;
        int parent = parent(i);
        boolean skip = parent >= 0 && (excluded[parent] || scaled && locals.getFloat(parent * stride + 60) != 0);
        if (scaled) skip |= locals.getFloat(base + 48) == 0 || locals.getFloat(base + 52) == 0
            || locals.getFloat(base + 56) == 0 || locals.getInt(base + 40) == 0 && locals.getFloat(base + 60) != 0;
        if (!skip) {
            if (parent < 0) m.identity();
            else m.set(world[parent]);
            applyLocal(locals, base, pivot, scaled, m);
            if (springs != null && simulate && isSpring(i)) springs.apply(i, m);
            skip = !m.isFinite();
            if (!skip && scaled) {
                float det = m.determinant3x3();
                skip = det == 0 || !Float.isFinite(det) || !m.normal(normal).isFinite();
            }
        }
        excluded[i] = skip;
        if (skip) {
            if (springs != null && simulate) springs.invalidate(i);
            m.identity();
        }
        return !skip;
    }

    /**
     * Append one non-physical attachment to the caller's model transform. The host locals
     * are the same compact input that will reach solve(), not a second simulation. Never
     * start a new snapshot here or disturb a CPU spring fallback from the previous frame.
     */
    boolean appendHostAnchor(ByteBuffer input, int slot, Matrix4f target) {
        if (slot < 0 || slot >= world.length || physical[slot]) return false;
        int count = 0;
        for (int p = slot; p >= 0; p = parent(p)) {
            if (input.getInt(p * PoseRig.STRIDE + 40) == 0) return false;
            ancestors[count++] = p;
        }
        while (count != 0) {
            int base = ancestors[--count] * PoseRig.STRIDE;
            applyLocal(input, base, base, false, target);
        }
        int at = slot * PoseRig.STRIDE;
        target.translate(skeleton.getFloat(at), skeleton.getFloat(at + 4), skeleton.getFloat(at + 8));
        return target.isFinite();
    }

    private void applyLocal(ByteBuffer data, int base, int pivot, boolean hasScale, Matrix4f matrix) {
        float x = skeleton.getFloat(pivot), y = skeleton.getFloat(pivot + 4), z = skeleton.getFloat(pivot + 8);
        matrix.translate(x + data.getFloat(base + 16), y + data.getFloat(base + 20), z + data.getFloat(base + 24));
        matrix.rotateZYX(data.getFloat(base + 8), data.getFloat(base + 4), data.getFloat(base));
        if (hasScale) matrix.scale(data.getFloat(base + 48), data.getFloat(base + 52), data.getFloat(base + 56));
        matrix.translate(-x, -y, -z);
    }

    boolean copy(int i, Matrix4f target, boolean atPivot) {
        if (locals == null || i < 0 || i >= world.length || physical[i] && !simulate
            || locals.getInt(i * stride + 40) == 0 || !evaluate(i)) return false;
        target.set(world[i]);
        if (atPivot) {
            int k = i * PoseRig.STRIDE;
            target.translate(skeleton.getFloat(k), skeleton.getFloat(k + 4), skeleton.getFloat(k + 8));
        }
        return true;
    }

    boolean locator(int id, int occurrence, Matrix4f target) {
        if (locals == null || id <= 0 || id > 255 || occurrence < 0) return false;
        for (int i = 0; i < world.length; i++) {
            if (locals.getInt(i * stride + 44) != id || locals.getInt(i * stride + 40) == 0
                || physical[i] && !simulate || !evaluate(i)) continue;
            if (occurrence-- == 0) return copy(i, target, true);
        }
        return false;
    }

    void write(ByteBuffer palette) {
        if (!palette.isDirect() || palette.isReadOnly() || palette.order() != java.nio.ByteOrder.nativeOrder()
            || palette.limit() < world.length * YsmModel.BONE_STRIDE)
            throw new IllegalArgumentException("Invalid bone palette buffer");
        for (int i = 0; i < world.length; i++) {
            int dst = i * YsmModel.BONE_STRIDE, src = i * stride + 32;
            boolean active = evaluate(i);
            world[i].get(dst, palette);
            if (scaled) world[i].normal(normal);
            else normal.set(world[i]);
            normal.get3x4(dst + 64, palette);
            palette.putLong(dst + 112, locals.getLong(src));
            palette.putInt(dst + 120, active ? locals.getInt(src + 8) : 0);
            palette.putInt(dst + 124, locals.getInt(src + 12));
        }
    }
}
