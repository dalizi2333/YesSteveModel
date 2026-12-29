package com.elfmcys.ysm.client.render.gpu;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class HumanoidPoseTest {
    private static final String MODEL = """
        {"minecraft:geometry":[{"description":{"texture_width":64,"texture_height":64},"bones":[
          {"name":"Root"},
          {"name":"Body","parent":"Root","pivot":[0,12,0]},
          {"name":"UpperBody","parent":"Body","pivot":[0,12,0]},
          {"name":"Head","parent":"UpperBody","pivot":[0,24,0],
           "cubes":[{"origin":[-4,24,-4],"size":[8,8,8],"uv":[0,0]}]},
          {"name":"HairTip","parent":"Head","pivot":[0,24,1],"rotation":[7,0,0]},
          {"name":"LeftArm","parent":"UpperBody","pivot":[5,22,0]},
          {"name":"RightArm","parent":"Body","pivot":[-5,22,0]},
          {"name":"RightLeg","parent":"Root","pivot":[-2,12,0]},
          {"name":"LeftLeg","parent":"Root","pivot":[2,12,0]}]}]}
        """;

    @Test
    void preservesTiltedRestAxesAndFiniteHiddenSubtrees() {
        var pose = new HumanoidPose();
        var host = ByteBuffer.allocateDirect(PoseRig.STRIDE).order(ByteOrder.nativeOrder());
        var rest = new Vector3f(.1f, -.25f, .2f);
        pose.leftArm.rotation.rotationZYX(.21f, .71f, -.12f);
        pose.begin();
        pose.write(host, 0, new Vector3f(), rest, pose.leftArm, null, null);
        var expected = new Matrix4f().rotation(pose.leftArm.rotation).rotateZYX(rest.z, rest.y, rest.x);
        var result = new Matrix4f().rotationZYX(host.getFloat(8), host.getFloat(4), host.getFloat(0));
        assertTrue(expected.equals(result, 1e-5f));

        pose.begin();
        pose.torso.scale.set(0);
        pose.write(host, 0, new Vector3f(.5f, 1, 0), rest, pose.leftArm, new Vector3f(), pose.torso);
        assertTrue(new Vector3f(16, host).isFinite());
        assertTrue(new Vector3f(0, host).isFinite());
    }

    @Test
    void flatHostPartsDoNotInheritTheSameTorsoMotionTwice() {
        try (var model = YsmModel.read(new StringReader(MODEL), 64, 64, (x, y) -> 255)) {
            var rig = model.rig(null);
            var host = ByteBuffer.allocateDirect(rig.skeleton().remaining()).order(ByteOrder.nativeOrder());
            var attributes = new BoneAttributes(model);
            var pose = new HumanoidPose();
            pose.torso.rotation.rotationZYX(.17f, -.37f, .41f);
            pose.torso.offset.set(.01f, -.0625f, .04f);
            pose.torso.scale.set(1.1f);
            pose.head.rotation.rotationZYX(-.13f, .25f, -.33f);
            pose.head.offset.set(0, -.125f, .03125f);
            pose.leftArm.rotation.rotationZYX(-.31f, .23f, 1.4f);
            pose.rightArm.rotation.rotationZYX(.21f, -.13f, 1.2f);
            pose.leftArm.offset.set(.15f, .125f, .025f);
            pose.rightArm.offset.set(-.05f, -.125f, .125f);
            pose.leftLeg.rotation.rotationX(.45f);
            pose.rightLeg.rotation.rotationX(-.23f);
            pose.rightLeg.scale.set(.93f, .83f, .74f);
            pose.leftLeg.offset.set(0, .17f, 0);
            pose.rightArm.scale.set(1.13f);
            model.humanoid(host, pose);
            assertTrue(pose.hasScale());
            attributes.fromHost(host);
            pose.applyScale(attributes);
            var matrices = new Matrix4f[model.boneCount()];
            for (int i = 0; i < matrices.length; i++) {
                int start = i * PoseRig.STRIDE;
                var skeleton = rig.skeleton();
                var pivot = new Vector3f(start, skeleton);
                var inverse = new Vector3f(pivot).negate();
                int parent = skeleton.getInt(start + 12);
                var current = matrices[i] = parent < 0 ? new Matrix4f() : new Matrix4f(matrices[parent]);
                int s = i * BoneAttributes.SIZE + 6;
                var values = attributes.values();
                current.translate(new Vector3f(start + 16, host)).translate(pivot)
                    .rotateZYX(host.getFloat(start + 8), host.getFloat(start + 4), host.getFloat(start))
                    .scale(values[s], values[s + 1], values[s + 2]).translate(inverse);
                var part = switch (model.boneName(i)) {
                    case "Body" -> pose.torso;
                    case "Head" -> pose.head;
                    case "LeftArm" -> pose.leftArm;
                    case "RightArm" -> pose.rightArm;
                    case "LeftLeg" -> pose.leftLeg;
                    case "RightLeg" -> pose.rightLeg;
                    default -> null;
                };
                if (part != null) {
                    var expected = new Matrix4f().translation(part.offset).translate(pivot).rotate(part.rotation)
                        .scale(part.scale).translate(inverse);
                    assertTrue(expected.equals(current, 2e-5f), model.boneName(i));
                }
                if ("HairTip".equals(model.boneName(i))) assertNotEquals(0, host.getFloat(start));
            }
            // A different player using the same rig must start with clean transforms.
            var idle = new HumanoidPose();
            model.humanoid(host, idle);
            assertFalse(idle.hasScale());
            assertEquals(0, host.getFloat(attributes.index("RightArm") * PoseRig.STRIDE), .00001f);
            assertEquals(0, host.getFloat(attributes.index("LeftArm") * PoseRig.STRIDE + 16), .00001f);
            // A new unscaled sample for the first player must clear stale slot scales.
            pose.torso.scale.set(1);
            pose.rightArm.scale.set(1);
            pose.rightLeg.scale.set(1);
            model.humanoid(host, pose);
            assertFalse(pose.hasScale());
        }
    }
}
