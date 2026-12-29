package com.elfmcys.ysm.client.render.gpu;

import java.nio.ByteBuffer;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Six already blended, sibling parts in the host's player coordinate system. One snapshot per player.
 * No animated ModelPart, PAL controller or per-frame object escapes setupAnim.
 */
final class HumanoidPose {
    static final class Part {
        final Vector3f offset = new Vector3f();
        final Quaternionf rotation = new Quaternionf();
        final Vector3f scale = new Vector3f(1);

        boolean read(ModelPart part) {
            var rest = part.getInitialPose();
            // Vanilla points down and to the left. The rig uses blocks with X and Y reversed.
            offset.set((rest.x() - part.x) / 16, (rest.y() - part.y) / 16, (part.z - rest.z()) / 16);
            rotation.rotationZYX(part.zRot, -part.yRot, -part.xRot)
                .rotateXYZ(rest.xRot(), rest.yRot(), -rest.zRot());
            scale.set(part.xScale / rest.xScale(), part.yScale / rest.yScale(), part.zScale / rest.zScale());
            return rotation.isFinite() && offset.isFinite() && scale.isFinite();
        }
    }

    final Part head = new Part(), torso = new Part(), leftArm = new Part(), rightArm = new Part();
    final Part leftLeg = new Part(), rightLeg = new Part();

    private final Quaternionf orientation = new Quaternionf();
    private final Vector3f position = new Vector3f(), angles = new Vector3f(), scale = new Vector3f();
    private final int[] slots = new int[6];
    private final float[] factors = new float[18];
    private int scales;

    boolean capture(HumanoidModel<?> model) {
        return head.read(model.head) && torso.read(model.body) && leftArm.read(model.leftArm)
            && rightArm.read(model.rightArm) && leftLeg.read(model.leftLeg) && rightLeg.read(model.rightLeg);
    }

    void begin() { scales = 0; }
    boolean hasScale() { return scales > 0; }

    /**
     * Convert a flat part to an authored local joint. The root 'body' transform already lives on PoseStack.
     * Only cancel the host component of a mapped parent, leaving authored rotations, effects and springs in place.
     * The rig stores TRS. Relative scale is componentwise when rotating inside a non-uniform parent (no shear).
     */
    void write(ByteBuffer host, int slot, Vector3f pivot, Vector3f rest, Part part, Vector3f parentPivot, Part parent) {
        position.set(part.offset);
        scale.set(part.scale);
        if (parent == null) {
            orientation.set(part.rotation);
        } else {
            orientation.set(parent.rotation).conjugate();
            position.add(pivot).sub(parentPivot).sub(parent.offset).rotate(orientation);
            // Zero scale already suppresses descendants in the GPU solver. Keep the input finite.
            float x = divisor(parent.scale.x), y = divisor(parent.scale.y), z = divisor(parent.scale.z);
            position.div(x, y, z).add(parentPivot).sub(pivot);
            scale.div(x, y, z);
            orientation.mul(part.rotation);
        }
        // The authored bind axes can be tilted. Euler component addition is incorrect when
        // a clip turns about another axis, notably on rotated shoulders and bent wrists.
        if (rest.x != 0 || rest.y != 0 || rest.z != 0) orientation.rotateZYX(rest.z, rest.y, rest.x);
        orientation.getEulerAnglesZYX(angles);
        int base = slot * PoseRig.STRIDE;
        angles.get(base, host);
        position.get(base + 16, host);
        if (scale.x == 1 && scale.y == 1 && scale.z == 1) return;
        slots[scales] = slot;
        factors[scales * 3] = scale.x;
        factors[scales * 3 + 1] = scale.y;
        factors[scales * 3 + 2] = scale.z;
        scales++;
    }

    void applyScale(BoneAttributes target) {
        var values = target.values();
        for (int i = 0; i < scales; i++)
            System.arraycopy(factors, i * 3, values, slots[i] * BoneAttributes.SIZE + 6, 3);
    }

    private static float divisor(float v) { return Math.abs(v) < 1e-6f ? 1 : v; }
}
