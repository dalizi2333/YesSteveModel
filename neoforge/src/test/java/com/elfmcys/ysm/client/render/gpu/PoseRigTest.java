package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class PoseRigTest {
    private static final int STRIDE = 48;
    private static final String SPRING = """
        {"bone":"Tail","tip":[6,7,10],"limit":25,"stiffness":80,"drag":14,"gravity":2.5}
        """;

    private static YsmModel model() {
        // Declare the tail before its parent to exercise resolved palette indices.
        var geometry = """
            {"minecraft:geometry":[{"bones":[
              {"name":"Tail","parent":"Body","pivot":[2,13,4],"rotation":[5,-12,13]},
              {"name":"Root","pivot":[0,1,0],"rotation":[1,2,3]},
              {"name":"Body","parent":"Root","pivot":[0,13,1],"rotation":[-3,9,14],
               "cubes":[{"origin":[-1,13,0],"size":[2,2,2],"uv":[0,0]}]},
              {"name":"Head","parent":"Body","pivot":[0,25,0],"rotation":[11,5,-4]},
              {"name":"LeftArm","parent":"Body","pivot":[-5,23,1],"rotation":[0,5,-12]},
              {"name":"RightArm","parent":"Body","pivot":[5,23,1],"rotation":[1,0,15]},
              {"name":"LeftLeg","parent":"Root","pivot":[-2,13,0]},
              {"name":"RightLeg","parent":"Root","pivot":[2,13,0]},
              {"name":"ysmGlowTip","parent":"Tail","pivot":[6,7,10]}
            ]}]}
            """;
        return YsmModel.read(new StringReader(geometry), 16, 16, (x, y) -> 255);
    }

    private static JsonObject config(String springs) {
        return JsonParser.parseString("{\"version\":1,\"springs\":[" + springs + "]}").getAsJsonObject();
    }

    @Test
    void compactPoseReconstructsCpuPalette() {
        try (var model = model()) {
            var rig = model.rig(null);
            assertEquals(0, rig.springs());
            var skeleton = rig.skeleton();
            assertTrue(skeleton.isDirect());
            assertEquals(ByteOrder.nativeOrder(), skeleton.order());
            assertEquals(0, skeleton.position());
            assertEquals(model.boneCount() * STRIDE, skeleton.remaining());
            var locals = ByteBuffer.allocateDirect(model.boneCount() * STRIDE).order(ByteOrder.nativeOrder());
            locals.position(8); // Absolute writes must not advance the caller's cursor.
            var cpu = ByteBuffer.allocateDirect(model.boneCount() * YsmModel.BONE_STRIDE).order(ByteOrder.nativeOrder());
            for (boolean crouch : new boolean[] {true, false}) {
                for (boolean host : new boolean[] {true, false}) {
                    var left = host ? new Vector3f(-1, 0.3f, 0.2f) : null;
                    var right = host ? new Vector3f(0.4f, -0.5f, 0.1f) : null;
                    model.pose(cpu, -0.42f, 0.28f, 1.7f, 0.8f, crouch, left, right);
                    model.locals(locals, -0.42f, 0.28f, 1.7f, 0.8f, crouch, left, right);
                    assertEquals(8, locals.position());
                    compare(skeleton, locals, cpu, model.boneCount());
                }
            }
        }
    }

    private static void compare(ByteBuffer skeleton, ByteBuffer locals, ByteBuffer cpu, int count) {
        var world = new Matrix4f[count];
        for (int i = 0; i < count; i++) {
            int base = i * STRIDE;
            int palette = i * YsmModel.BONE_STRIDE;
            int parent = skeleton.getInt(base + 12);
            assertTrue(parent >= -1 && parent < i);
            int depth = parent < 0 ? 0 : skeleton.getInt(parent * STRIDE + 44) + 1;
            assertEquals(depth, skeleton.getInt(base + 44));
            var pivot = new Vector3f().set(base, skeleton);
            var rotation = new Vector3f().set(base, locals);
            var translation = new Vector3f().set(base + 16, locals);
            var matrix = parent < 0 ? new Matrix4f() : new Matrix4f(world[parent]);
            world[i] = matrix.translate(translation).translate(pivot)
                .rotateZYX(rotation.z, rotation.y, rotation.x).translate(-pivot.x, -pivot.y, -pivot.z);
            assertTrue(world[i].equals(new Matrix4f().set(palette, cpu), 1e-5f), "World matrix for bone " + i);
            for (int word = 0; word < 4; word++)
                assertEquals(cpu.getInt(palette + 112 + 4 * word), locals.getInt(base + 32 + 4 * word));
        }
    }

    @Test
    void bindsTipInModelPixelsToResolvedPivotInBlocks() {
        try (var model = model()) {
            var rig = model.rig(config(SPRING));
            assertEquals(1, rig.springs());
            var skeleton = rig.skeleton();
            int simulated = 0;
            for (int base = 0; base < skeleton.limit(); base += STRIDE) {
                var offset = new Vector3f().set(base + 16, skeleton);
                if (offset.lengthSquared() == 0)
                    continue;
                simulated++;
                assertEquals(new Vector3f(-2, 13, 4).div(16), new Vector3f().set(base, skeleton));
                assertEquals(new Vector3f(-4, -6, 6).div(16), offset);
                assertEquals((float)Math.toRadians(25), skeleton.getFloat(base + 28), 1e-6f);
                assertEquals(80f, skeleton.getFloat(base + 32));
                assertEquals(14f, skeleton.getFloat(base + 36));
                assertEquals(2.5f, skeleton.getFloat(base + 40));
            }
            assertEquals(1, simulated);
        }
    }

    @Test
    void rejectsInvalidSpringAssets() {
        try (var model = model()) {
            for (var invalid : new String[] {
                SPRING.replace("Tail", "Unknown"),
                SPRING + "," + SPRING,
                SPRING.replace("[6,7,10]", "[2,13,4]"),
                SPRING.replace("[6,7,10]", "[6,7,1e80]"),
                SPRING.replace("25", "81"),
                SPRING.replace("80", "-1"),
                SPRING.replace("2.5", "1e80")
            }) {
                var config = config(invalid);
                assertThrows(IllegalArgumentException.class, () -> model.rig(config), invalid);
            }
        }
    }
}
