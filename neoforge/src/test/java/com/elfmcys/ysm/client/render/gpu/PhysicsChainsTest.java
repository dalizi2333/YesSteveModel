package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public final class PhysicsChainsTest {
    private static final int STRIDE = PoseRig.STRIDE;
    private static final Map<String, Integer> BONES = Map.of("Body", 0, "Tail", 1, "Mid", 2, "End", 3, "Pin", 4);
    private static final String CHAIN = """
        {"root_bone":"Tail","radius":[0.04,0.02],"ignore_bones":["Pin"],"endpoint_offset":[0.1,-0.2,0.3],
         "pull":[0,1],"spring":0.5,"gravity":[[0.25,0],[0.75,1]],"limit_angle":[15,25],"self_collision":false}
        """;

    private static JsonObject json(String source) {
        return JsonParser.parseString(source).getAsJsonObject();
    }

    private static JsonObject physics(String chains) {
        return json("{\"gravity\":[0,-8,0],\"chains\":[" + chains + "]}");
    }

    private static ByteBuffer skeleton() {
        var rig = ByteBuffer.allocateDirect(STRIDE * BONES.size()).order(ByteOrder.nativeOrder());
        for (int i = 0; i < BONES.size(); ++i) {
            int base = i * STRIDE;
            rig.putFloat(base + 4, 1 - i * 0.25f);
            rig.putInt(base + 12, i == 4 ? 1 : i - 1).putInt(base + 44, i == 4 ? 2 : i);
        }
        return rig;
    }

    @Test
    void mapsDepthCurvesAndLocalOffsetsWithoutMovingCursor() {
        var data = skeleton().position(8);
        var result = PhysicsChains.compile(data, BONES, physics(CHAIN));
        assertEquals(3, result.springs());
        assertEquals(8, result.skeleton().position());
        assertEquals(0, data.getFloat(4 * STRIDE + 28));
        assertEquals(-0.25f, data.getFloat(STRIDE + 20));
        assertEquals(0.1f, data.getFloat(3 * STRIDE + 16));
        assertEquals(-0.2f, data.getFloat(3 * STRIDE + 20));
        assertEquals(0.3f, data.getFloat(3 * STRIDE + 24));
        assertEquals(Math.toRadians(20), data.getFloat(2 * STRIDE + 28), 1e-6);
        double omega = 5 * Math.PI;
        assertEquals(omega * omega, data.getFloat(2 * STRIDE + 32), 1e-4);
        assertEquals(2 * omega * 0.825 - Math.log(0.95 * 0.88), data.getFloat(2 * STRIDE + 36), 1e-5);
        assertEquals(0, data.getFloat(STRIDE + 40));
        assertEquals(4, data.getFloat(2 * STRIDE + 40));
        assertEquals(8, data.getFloat(3 * STRIDE + 40));
        assertEquals(3, data.getInt(3 * STRIDE + 44));
    }

    @Test
    void autoUsesOnlyDirectLeafVerticesInModelUnits() {
        var geometry = """
            {"minecraft:geometry":[{"bones":[{"name":"Body","pivot":[0,0,0]},
              {"name":"Tail","parent":"Body","pivot":[0,8,0],"cubes":[{"origin":[1,4,-1],"size":[2,4,2],"uv":[0,0]}]},
              {"name":"Bow","parent":"Body","pivot":[0,8,0],"cubes":[{"origin":[-3,6,-1],"size":[2,2,2],"uv":[0,0]}]}
            ]}]}
            """;
        try (var model = YsmModel.read(new StringReader(geometry), 16, 16, (x, y) -> 128)) {
            var config = physics("""
                {"root_bones":["Tail","Bow"],"radius":0.02,"endpoint_offset":"auto",
                 "inter_chain_collision":false,"limit_angle":[15,30]}
                """);
            var rig = model.rig(config, true);
            var data = rig.skeleton();
            assertEquals(2, rig.springs());
            assertEquals(-0.25f, data.getFloat(STRIDE + 16), 1e-6f);
            assertEquals(-0.25f, data.getFloat(STRIDE + 20), 1e-6f);
            assertEquals(0.25f, data.getFloat(2 * STRIDE + 16), 1e-6f);
            assertEquals(-0.125f, data.getFloat(2 * STRIDE + 20), 1e-6f);
            assertEquals(Math.toRadians(15), data.getFloat(2 * STRIDE + 28), 1e-6);
            assertEquals(0, model.vertices().position());
        }
    }

    @Test
    void acceptsCaseInsensitiveEnumsAndDefaultHiddenPolicy() {
        var config = physics(CHAIN);
        var chain = config.getAsJsonArray("chains").get(0).getAsJsonObject();
        chain.addProperty("mode", "mode_2_physics_bone");
        chain.addProperty("target_pose", "animation");
        chain.addProperty("limit_pose", "Animation");
        chain.addProperty("endpoint_space", "local");
        chain.addProperty("disable_when_hidden", true);
        assertEquals(3, PhysicsChains.compile(skeleton(), BONES, config).springs());
        chain.addProperty("disable_when_hidden", false);
        assertThrows(UnsupportedOperationException.class, () -> PhysicsChains.compile(skeleton(), BONES, config));
    }

    @Test
    void inactiveChainsAndZeroAngleDoNotConsumeSprings() {
        var disabled = CHAIN.replace("\"pull\"", "\"active\":false,\"pull\"");
        assertEquals(0, PhysicsChains.compile(skeleton(), BONES, physics(disabled)).springs());
        var fixed = PhysicsChains.compile(skeleton(), BONES, physics(CHAIN.replace("[15,25]", "[0,25]")));
        assertEquals(2, fixed.springs());
        assertEquals(0, fixed.skeleton().getFloat(STRIDE + 28));
    }

    @Test
    void rejectsOverlapsAndInvalidParametersBeforePublishingAnything() {
        for (var bad : new String[] {
            CHAIN + "," + CHAIN, CHAIN.replace("Tail", "Body"), CHAIN.replace("Tail", "Missing"),
            CHAIN.replace("\"Pin\"", "\"Body\""), CHAIN.replace("0.04", "0"),
            CHAIN.replace("[0,1]", "[[0,0],[0,1]]"), CHAIN.replace("0.75,1", "1.1,1"),
            CHAIN.replace("0.5", "1.00000001"), CHAIN.replace("0.04", "1e500"),
            CHAIN.replace("\"Tail\"", "\"Tail\",\"root_bones\":[\"Mid\"]")
        }) {
            var data = skeleton();
            assertThrows(IllegalArgumentException.class, () -> PhysicsChains.compile(data, BONES, physics(bad)), bad);
            assertEquals(-1, data.mismatch(skeleton()));
        }
    }

    @Test
    void unsupportedFeaturesAreNeverSilentlyDropped() {
        for (var config : new JsonObject[] {
            json("{\"colliders\":[{}]}"), json("{\"joints\":[{}]}"), json("{\"chain_links\":[{}]}"),
            physics(CHAIN.replace("[0,1]", "\"query.life_time\"")),
            physics(CHAIN.replace("[0,1]", "{\"base\":0.5,\"multiplier\":\"v.x\"}")),
            physics(CHAIN.replace("false", "true")), physics(CHAIN.replace("[\"Pin\"]", "[]")),
            physics(CHAIN.replace(",\"self_collision\":false", "")),
            physics(CHAIN.replace("0.75,1", "0.75,-1")),
            physics(CHAIN.replace("25]", "90]")), physics(CHAIN.replace("\"pull\"", "\"immobile\"")),
            physics(CHAIN.replace("\"pull\"", "\"endpoint_space\":\"MODEL\",\"pull\""))
        }) {
            assertThrows(UnsupportedOperationException.class, () -> PhysicsChains.compile(skeleton(), BONES, config));
        }
    }
}
