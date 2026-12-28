package com.elfmcys.ysm.client.render.gpu;

import java.nio.ByteBuffer;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Java equivalent of the Flywheel visual spring pass. One instance per actor and pose source.
 * A single pose evaluator owns the history and all scratch vectors.
 */
final class VisualSprings {
    private final Spring[] bones;
    private final Vector3f movement = new Vector3f();
    private final Vector3f axis = new Vector3f();
    private final Vector3f anchor = new Vector3f();
    private final Vector3f subAnchor = new Vector3f();
    private final Vector3f direction = new Vector3f();
    private final Vector3f scratch = new Vector3f();
    private final Quaternionf turn = new Quaternionf();
    private long frame;
    private int steps;
    private float h;
    private float cos, sin;

    VisualSprings(PoseRig rig) {
        var data = rig.skeleton();
        bones = new Spring[data.remaining() / PoseRig.STRIDE];
        for (int i = 0; i < bones.length; i++) {
            int base = data.position() + i * PoseRig.STRIDE;
            if (data.getFloat(base + 28) > 0)
                bones[i] = new Spring(data, base);
        }
    }

    /** Start one pose. Motion is the actor displacement in model axes, in blocks. */
    void begin(float seconds, float moveX, float moveY, float moveZ, boolean reset) {
        begin(seconds, moveX, moveY, moveZ, 0, reset);
    }

    void begin(float seconds, float moveX, float moveY, float moveZ, float yaw, boolean reset) {
        movement.set(moveX, moveY, moveZ);
        if (seconds < 0 || !Float.isFinite(seconds) || !movement.isFinite() || !Float.isFinite(yaw))
            throw new IllegalArgumentException("Invalid spring step");
        if (reset) reset();
        cos = (float) Math.cos(yaw);
        sin = (float) Math.sin(yaw);
        frame++;
        float elapsed = Math.min(seconds, 1f / 15);
        steps = Math.min(8, (int) Math.ceil(elapsed * 120));
        h = steps == 0 ? 0 : Math.max(elapsed / steps, 1e-5f);
    }

    /** Forget all history so the next pose establishes a fresh rest state. */
    void reset() {
        for (var spring : bones)
            if (spring != null) spring.lastFrame = -1;
    }

    /**
     * Apply once per active bone in parent-first order, after composing its affine world
     * transform and before using it for children. Skipping a bone breaks its history.
     */
    void apply(int bone, Matrix4f world) {
        var spring = bones[bone];
        if (spring == null) return;
        world.transformDirection(spring.offset, axis);
        float length = axis.length();
        if (!(length > 1e-8f) || !Float.isFinite(length)) {
            spring.lastFrame = -1;
            return;
        }
        axis.div(length);
        world.transformPosition(spring.pivot, anchor);
        boolean fresh = spring.lastFrame != frame - 1;
        spring.lastFrame = frame;
        if (fresh) {
            spring.anchor.set(anchor);
            spring.tip.set(anchor).fma(length, axis);
            spring.velocity.zero();
            return;
        }
        if (steps == 0) {
            // Freeze the simulation, even if the current animated pose moves.
            direction.set(spring.tip).sub(spring.anchor);
            constrain(spring);
        } else {
            advance(spring, length);
        }

        // Shortest arc. Pre-rotation retains the animated scale and shear about the pivot.
        axis.cross(direction, scratch);
        turn.set(scratch.x, scratch.y, scratch.z, 1 + axis.dot(direction)).normalize();
        world.rotateLocal(turn);
        world.transformDirection(spring.pivot, scratch);
        world.setTranslation(anchor.sub(scratch));
    }

    void invalidate(int bone) {
        if (bones[bone] != null) bones[bone].lastFrame = -1;
    }

    private void rotateHistory(Vector3f v) {
        v.set(cos * v.x + sin * v.z, v.y, cos * v.z - sin * v.x);
    }

    private void advance(Spring spring, float length) {
        if (cos != 1 || sin != 0) {
            rotateHistory(spring.anchor);
            rotateHistory(spring.tip);
            rotateHistory(spring.velocity);
        }
        var start = spring.anchor.sub(movement);
        var pos = spring.tip.sub(movement);
        var velocity = spring.velocity;
        float denominator = 1 + h * (spring.drag + h * spring.stiffness);
        for (int i = 1; i <= steps; i++) {
            start.lerp(anchor, (float) i / steps, subAnchor);
            // Backward Euler for the damped spring. Project onto the cone and rest length.
            scratch.set(subAnchor).fma(length, axis).sub(pos).mul(spring.stiffness);
            scratch.y -= spring.gravity;
            velocity.fma(h, scratch).div(denominator);
            direction.set(pos).fma(h, velocity).sub(subAnchor);
            constrain(spring);
            scratch.set(subAnchor).fma(length, direction);
            velocity.set(scratch).sub(pos).div(h);
            pos.set(scratch);
        }
        spring.anchor.set(anchor);
    }

    private void constrain(Spring spring) {
        float d2 = direction.lengthSquared();
        if (!(d2 > 1e-16f) || !Float.isFinite(d2)) {
            direction.set(axis);
            return;
        }
        direction.div((float) Math.sqrt(d2));
        float axial = direction.dot(axis);
        if (axial >= spring.cos) return;
        direction.fma(-axial, axis);
        if (direction.lengthSquared() < 1e-12f) direction.set(axis);
        else direction.normalize(spring.sin).fma(spring.cos, axis);
    }

    private static final class Spring {
        final Vector3f pivot;
        final Vector3f offset;
        final float stiffness, drag, gravity, cos, sin;
        final Vector3f anchor = new Vector3f();
        final Vector3f tip = new Vector3f();
        final Vector3f velocity = new Vector3f();
        long lastFrame = -1;

        Spring(ByteBuffer data, int base) {
            pivot = new Vector3f(data.getFloat(base), data.getFloat(base + 4), data.getFloat(base + 8));
            offset = new Vector3f(data.getFloat(base + 16), data.getFloat(base + 20), data.getFloat(base + 24));
            float cone = data.getFloat(base + 28);
            cos = (float) Math.cos(cone);
            sin = (float) Math.sin(cone);
            stiffness = data.getFloat(base + 32);
            drag = data.getFloat(base + 36);
            gravity = data.getFloat(base + 40);
        }
    }
}
