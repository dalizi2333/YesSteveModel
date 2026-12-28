package com.elfmcys.ysm.client.render.gpu;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class VisualSpringsTest {
    private static final float DT = 1f / 60;
    private static final float EPS = 1e-5f;

    /** Two unit-length springs along X followed by an unsimulated terminal bone. */
    private static VisualSprings chain(float gravity, float limit) {
        var data = ByteBuffer.allocateDirect(3 * PoseRig.STRIDE).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 3; ++i) {
            int base = i * PoseRig.STRIDE;
            data.putFloat(base, i).putInt(base + 12, i - 1).putInt(base + 44, i);
            if (i < 2) {
                data.putFloat(base + 16, 1).putFloat(base + 28, limit);
                data.putFloat(base + 32, 36).putFloat(base + 36, 8).putFloat(base + 40, gravity);
            }
        }
        return new VisualSprings(new PoseRig(data, 2));
    }

    private static Matrix4f root(VisualSprings springs, float seconds, float z, boolean reset) {
        var world = new Matrix4f();
        springs.begin(seconds, 0, 0, z, reset);
        springs.apply(0, world);
        return world;
    }

    @Test
    void gravityIntegratesAndLargeFramesAreCapped() {
        var springs = chain(9.81f, 0.9f);
        assertEquals(new Matrix4f(), root(springs, DT, 0.5f, false));
        float h = 1f / 160;
        float y = -9.81f * h * h / (1 + h * (8 + h * 36));
        var world = root(springs, h, 0, false);
        assertEquals(y / Math.sqrt(1 + y * y), world.m01(), 1e-7);
        var capped = root(springs, 1f / 15, 0, false);
        assertTrue(capped.m01() < world.m01());
        root(springs, DT, 0, true);
        root(springs, h, 0, false);
        assertTrue(capped.equals(root(springs, 4, 0, false), EPS));
    }

    @Test
    void impulsePausesResumesSettlesAndResets() {
        var springs = chain(0, 1.2f);
        root(springs, DT, 0, false);
        var impulse = root(springs, DT, 0.2f, false);
        assertTrue(impulse.m02() < -0.1f);
        assertTrue(impulse.equals(root(springs, 0, -0.2f, false), EPS));
        var uninterrupted = chain(0, 1.2f);
        root(uninterrupted, DT, 0, false);
        root(uninterrupted, DT, 0.2f, false);
        var result = root(springs, DT, 0, false);
        assertTrue(result.equals(root(uninterrupted, DT, 0, false), EPS));
        for (int i = 0; i < 120; ++i)
            result = root(springs, DT, 0, false);
        assertTrue(result.equals(new Matrix4f(), 0.005f));
        root(springs, DT, 0.2f, false);
        springs.reset();
        assertEquals(new Matrix4f(), root(springs, DT, 0.2f, false));
        root(springs, DT, -0.2f, false);
        assertEquals(new Matrix4f(), root(springs, DT, 0.2f, true));
    }

    @Test
    void chainKeepsItsJointAndOnlySkippedBoneLosesHistory() {
        var springs = chain(0, 1.2f);
        springs.apply(1, root(springs, DT, 0, false));
        var parent = root(springs, DT, 0.2f, false);
        var child = new Matrix4f(parent);
        springs.apply(1, child);
        var joint = parent.transformPosition(new Vector3f(1, 0, 0));
        assertTrue(joint.equals(child.transformPosition(new Vector3f(1, 0, 0)), EPS));
        assertEquals(1, joint.distance(child.transformPosition(new Vector3f(2, 0, 0))), EPS);
        assertTrue(Math.abs(child.m02() - parent.m02()) > 0.01f);
        var rigid = new Matrix4f(child);
        springs.apply(2, rigid);
        assertEquals(child, rigid);

        root(springs, DT, 0, false); // No child for this pose.
        parent = root(springs, DT, 0, false);
        assertTrue(parent.m02() < -0.1f);
        child.set(parent);
        springs.apply(1, child);
        assertEquals(parent, child);
    }

    @Test
    void coneLimitsMotionWithoutChangingScaleShearOrPivot() {
        float limit = 0.22f;
        var springs = chain(0, limit);
        var rest = new Matrix4f().translation(1, -2, 0.3f).scale(2, 1.2f, 0.4f).rotateZ(0.4f);
        var posed = new Matrix4f(rest);
        springs.begin(DT, 0, 0, 0, true);
        springs.apply(1, posed);
        springs.begin(DT, 0, 0, 1.5f, false);
        springs.apply(1, posed);

        var anchor = rest.transformPosition(new Vector3f(1, 0, 0));
        assertTrue(anchor.equals(posed.transformPosition(new Vector3f(1, 0, 0)), EPS));
        var before = rest.transformDirection(new Vector3f(1, 0, 0));
        var after = posed.transformDirection(new Vector3f(1, 0, 0));
        assertEquals(limit, before.angle(after), EPS);
        for (int i = 0; i < 3; ++i) {
            for (int j = 0; j < 3; ++j) {
                var a = new Vector3f().setComponent(i, 1);
                var b = new Vector3f().setComponent(j, 1);
                float dot = rest.transformDirection(a, new Vector3f()).dot(rest.transformDirection(b, new Vector3f()));
                assertEquals(dot, posed.transformDirection(a).dot(posed.transformDirection(b)), EPS);
            }
        }
    }

    @Test
    void yawCarriesHistoryBetweenReferenceFrames() {
        var springs = chain(0, 1.2f);
        root(springs, DT, 0, true);
        var world = new Matrix4f();
        springs.begin(0, 0, 0, 0, 0.5f, false);
        springs.apply(0, world);
        assertTrue(world.equals(new Matrix4f(), EPS));
        springs.begin(DT, 0, 0, 0, 0.5f, false);
        springs.apply(0, world);
        assertTrue(world.m02() < -0.4f);
        assertEquals(1, world.transformDirection(new Vector3f(1, 0, 0)).length(), EPS);
        assertThrows(IllegalArgumentException.class, () -> springs.begin(DT, 0, 0, 0, Float.NaN, false));
    }

    @Test
    void rejectsInvalidSteps() {
        var springs = chain(0, 1);
        assertThrows(IllegalArgumentException.class, () -> springs.begin(-DT, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> springs.begin(Float.NaN, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> springs.begin(DT, Float.POSITIVE_INFINITY, 0, 0, false));
    }
}
