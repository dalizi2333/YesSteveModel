package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

public final class YsmModelTest {
    @Test
    void upstreamModels() throws IOException {
        var builtin = Path.of(System.getProperty("ysm.builtin"));
        checkPack(builtin.resolve("misc/2_steve"), 61, 7, 1, 26.75f);
        checkPack(builtin.resolve("default"), 64, 3, 1.15f, 29.775f);
    }

    @Test
    void boxAndPose() {
        checkBoxAndPose();
    }

    private static void checkPack(Path path, int expectedBones, int armBones, float shoulderX, float shoulderY)
        throws IOException {
        var data = JsonParser.parseString(Files.readString(path.resolve("ysm.json"))).getAsJsonObject()
            .getAsJsonObject("files").getAsJsonObject("player");
        var geometry = path.resolve(data.getAsJsonObject("model").get("main").getAsString());
        var arms = path.resolve(data.getAsJsonObject("model").get("arm").getAsString());
        for (var image : data.getAsJsonArray("texture")) {
            var texture = image.isJsonObject() ? image.getAsJsonObject().get("uv").getAsString() : image.getAsString();
            var albedo = ImageIO.read(path.resolve(texture).toFile());
            checkArm(arms, albedo, true, armBones, -shoulderX, shoulderY);
            checkArm(arms, albedo, false, armBones, shoulderX, shoulderY);
            try (var reader = Files.newBufferedReader(geometry);
                var model = YsmModel.read(reader, albedo.getWidth(), albedo.getHeight(),
                    (x, y) -> albedo.getRGB(x, y) >>> 24)) {
                check(model.boneCount() == expectedBones, "Unexpected skeleton");
                int count = model.solidCount() + model.translucentCount();
                var bytes = model.vertices();
                check(bytes.isDirect() && bytes.remaining() == count * 36, "Invalid vertex buffer");
                for (int i = 0; i < count; i++) {
                    int offset = i * 36;
                    int meta = bytes.getInt(offset + 32);
                    check((meta & 65535) < expectedBones, "Invalid bone index");
                    check((meta >>> 16) < 4 && ((meta >>> 16) < 2) == (i < model.solidCount()), "Partition order");
                    for (int j = 0; j < 32; j += 4)
                        check(Float.isFinite(bytes.getFloat(offset + j)), "Non-finite vertex");
                    for (int j = 12; j <= 16; j += 4) {
                        float uv = bytes.getFloat(offset + j);
                        check(uv >= 0 && uv <= 1, "UV outside normalized range");
                    }
                }
                var palette = ByteBuffer.allocateDirect(expectedBones * 128).order(ByteOrder.nativeOrder());
                model.pose(palette, 0.4f, 0.3f, 2.5f, 0.8f, true);
                for (int i = 0; i < expectedBones; i++) {
                    check(new Matrix4f().set(i * 128, palette).isFinite(), "Non-finite pose");
                    check(palette.getInt(i * 128 + 120) == 1, "Inactive bone");
                }
                System.out.printf("%s %s bones=%d solid=%d translucent=%d%n", path.getFileName(), texture,
                    expectedBones, model.solidCount(), model.translucentCount());
            }
        }
    }

    private static void checkArm(Path file, BufferedImage albedo, boolean left, int expectedBones,
        float shoulderX, float shoulderY) throws IOException {
        try (var reader = Files.newBufferedReader(file);
            var arm = YsmModel.readArm(reader, albedo.getWidth(), albedo.getHeight(),
                (x, y) -> albedo.getRGB(x, y) >>> 24, left)) {
            check(arm != null && arm.boneCount() == expectedBones, "Expected only the requested arm");
            var palette = ByteBuffer.allocateDirect(expectedBones * 128).order(ByteOrder.nativeOrder()).position(8);
            arm.armPose(palette);
            check(palette.position() == 8, "Arm palette moved the upload cursor");
            var transform = new Matrix4f().set(0, palette);
            var shoulder = new Vector3f(shoulderX, shoulderY, 0).div(16);
            check(shoulder.distance(arm.armPivotX(), arm.armPivotY(), arm.armPivotZ()) < 1e-5f,
                "Missing authored shoulder offset");
            check(transform.transformPosition(shoulder).length() < 1e-5f, "Incorrect shoulder origin");
            var bytes = arm.vertices();
            float minY = Float.POSITIVE_INFINITY;
            float maxY = Float.NEGATIVE_INFINITY;
            var point = new Vector3f();
            for (int offset = 0; offset < bytes.remaining(); offset += 36) {
                int bone = bytes.getInt(offset + 32) & 65535;
                check(bone < expectedBones, "Arm still refers to a global bone index");
                transform.set(bone * 128, palette).transformPosition(point.set(offset, bytes));
                minY = Math.min(minY, point.y);
                maxY = Math.max(maxY, point.y);
            }
            check(minY < -0.5f && maxY < 0.25f, "Hand must extend downward from the shoulder");
            System.out.printf("%s %s bones=%d solid=%d translucent=%d y=[%.4f, %.4f]%n",
                file.getParent().getParent().getFileName(), left ? "left" : "right", expectedBones,
                arm.solidCount(), arm.translucentCount(), minY, maxY);
        }
    }

    @Test
    void armRetainsLocalRotationsAndIgnoresAncestorsAndBackground() {
        var json = """
            {"minecraft:geometry":[{"bones":[
             {"name":"Finger","parent":"LeftArm","pivot":[-2,8,0],"rotation":[0,0,90],
              "cubes":[{"origin":[-1,6,0],"size":[1,1,1],"uv":[0,0]}]},
             {"name":"Background","cubes":[{"size":[1,1,1],"uv":[0,0]}]},
             {"name":"LeftArm","parent":"Body","pivot":[-2,16,0],"rotation":[0,0,90]},
             {"name":"Body","rotation":[0,90,0]}]}]}
            """;
        assertNull(YsmModel.readArm(new StringReader(json), 1, 1, (x, y) -> 255, false));
        try (var arm = YsmModel.readArm(new StringReader(json), 1, 1, (x, y) -> 255, true)) {
            check(arm.boneCount() == 2 && arm.solidCount() == 36, "Unexpected arm subtree");
            var palette = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
            arm.armPose(palette);
            var finger = new Matrix4f().set(128, palette);
            var base = finger.transformPosition(new Vector3f(2, 8, 0).div(16));
            check(base.distance(0.5f, 0, 0) < 1e-5f, "Root rotation or ancestor isolation");
            var direction = finger.transformDirection(new Vector3f(0, -1, 0));
            check(direction.distance(0, 1, 0) < 1e-5f, "Child rest rotation lost");
            assertThrows(IllegalArgumentException.class, () -> arm.armPose(palette.limit(255)));
        }
    }

    @Test
    void heldItemArmsFollowHostAfterUpload() {
        var json = skeleton("""
            {"name":"LeftArm","pivot":[5,22,0],"cubes":[{"origin":[4,12,-2],"size":[4,12,4],"uv":[0,0]}]},
            {"name":"RightArm","pivot":[-5,22,0]}
            """);
        try (var model = YsmModel.read(new StringReader(json), 64, 64, (x, y) -> 255)) {
            model.discardVertices();
            var palette = ByteBuffer.allocateDirect(2 * YsmModel.BONE_STRIDE).order(ByteOrder.nativeOrder());
            var left = new Vector3f(-(float)Math.PI / 10, 0, 0);
            model.pose(palette, 0, 0, 1, 1, false, left, new Vector3f());
            var held = new Matrix4f().set(0, palette);
            var down = new Vector3f(0, -1, 0);
            check(held.transformDirection(down).z < -0.3f, "Off-hand must reach forward");
            check(new Matrix4f().set(128, palette).equals(new Matrix4f(), 1e-6f), "Main arm must use its own pose");
        }
    }

    @Test
    void rejectsBrokenHierarchyAndInvalidGeometry() {
        for (var json : new String[] {
            "{", "{}", "{\"minecraft:geometry\":[]}",
            skeleton("{}"),
            skeleton("{\"name\":\"A\"},{\"name\":\"A\"}"),
            skeleton("{\"name\":\"A\",\"parent\":\"missing\"}"),
            skeleton("{\"name\":\"A\",\"parent\":\"B\"},{\"name\":\"B\",\"parent\":\"A\"}")
        }) {
            assertThrows(IllegalArgumentException.class,
                () -> YsmModel.read(new StringReader(json), 1, 1, (x, y) -> 255));
        }
        var cycle = skeleton("{\"name\":\"LeftArm\",\"parent\":\"A\"},{\"name\":\"A\",\"parent\":\"LeftArm\"}");
        assertThrows(IllegalArgumentException.class,
            () -> YsmModel.readArm(new StringReader(cycle), 1, 1, (x, y) -> 255, true));
    }

    private static String skeleton(String bones) {
        return "{\"minecraft:geometry\":[{\"bones\":[" + bones + "]}]}";
    }

    @Test
    void seatedActorDoesNotMoveAnotherPoseOrOverwriteHead() {
        var geometry = """
            {"minecraft:geometry":[{"description":{"texture_width":64,"texture_height":64},"bones":[
              {"name":"Root","pivot":[0,0,0]},
              {"name":"Head","parent":"Root","pivot":[0,24,0],
               "cubes":[{"origin":[-4,24,-4],"size":[8,8,8],"uv":[0,0]}]},
              {"name":"RightLeg","parent":"Root","pivot":[-2,12,0]},
              {"name":"LeftLeg","parent":"Root","pivot":[2,12,0]}]}]}
            """;
        try (var model = YsmModel.read(new StringReader(geometry), 64, 64, (x, y) -> 255)) {
            int stride = PoseRig.STRIDE;
            var a = ByteBuffer.allocateDirect(4 * stride).order(ByteOrder.nativeOrder());
            var b = ByteBuffer.allocateDirect(4 * stride).order(ByteOrder.nativeOrder());
            model.locals(a, 0.3f, 0.4f, 0, 0, false, null, null);
            model.locals(b, 0.3f, 0.4f, 0, 0, false, null, null);
            model.seat(a);
            check(a.getFloat(20) < -0.5f && b.getFloat(20) == 0, "Only the seated pelvis lowers");
            check(a.getFloat(stride) == b.getFloat(stride) && a.getFloat(stride) != 0, "Head pose preserved");
            check(a.getFloat(2 * stride) > 1.4f && a.getFloat(3 * stride) > 1.4f, "Both legs bend");
            check(a.getFloat(2 * stride + 4) * a.getFloat(3 * stride + 4) < 0, "Legs splay");
            model.locals(a, 0.3f, 0.4f, 0, 0, false, null, null);
            check(a.equals(b), "Standing restores the base pose");
        }
    }

    private static void checkBoxAndPose() {
        var geometry = """
            {"minecraft:geometry":[{"description":{"texture_width":64,"texture_height":64},"bones":[
              {"name":"Head","parent":"Root","pivot":[0,24,0],
               "cubes":[{"origin":[-4,24,-4],"size":[8,8,8],"uv":[0,0]}]},
              {"name":"Root"},{"name":"RightArm","parent":"Root","pivot":[-5,22,0]},
              {"name":"RightLeg","parent":"Root","pivot":[-2,12,0]}]}]}
            """;
        try (var model = YsmModel.read(new StringReader(geometry), 64, 64, (x, y) -> x == 9 && y == 10 ? 0 : 255)) {
            check(model.solidCount() == 30 && model.translucentCount() == 6, "Binary cutout partition");
            var bytes = model.vertices();
            for (int i = 0; i < 36; i += 3) {
                int offset = i * 36;
                var a = new Vector3f().set(offset, bytes);
                var b = new Vector3f().set(offset + 36, bytes);
                var c = new Vector3f().set(offset + 72, bytes);
                var normal = new Vector3f().set(offset + 20, bytes);
                check(b.sub(a).cross(c.sub(a)).dot(normal) > 0, "Incorrect triangle winding");
            }
            var palette = ByteBuffer.allocateDirect(512).order(ByteOrder.nativeOrder()).position(8);
            model.pose(palette, 0.5f, 0.3f, 0, 1, false);
            check(palette.position() == 8, "Palette moved the uploader's cursor");
            var head = new Matrix4f().set((bytes.getInt(32) & 65535) * 128, palette);
            var forward = head.transformDirection(new Vector3f(0, 0, -1));
            check(forward.x > 0 && forward.y < 0, "Head yaw or pitch reversed");
            check(head.transformPosition(new Vector3f(0, 1.5f, 0)).distance(0, 1.5f, 0) < 1e-5f, "Pivot moved");
            check(new Matrix4f().set(128, palette).m12() * new Matrix4f().set(256, palette).m12() < 0,
                "Arm and leg must swing in opposite directions");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}
