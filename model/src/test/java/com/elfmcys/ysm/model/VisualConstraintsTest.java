package com.elfmcys.ysm.model;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.StringReader;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class VisualConstraintsTest {
    private static final float EPS = 1e-5f;
    private static final String MESH = """
        {"minecraft:geometry":[{"bones":[
          {"name":"body","cubes":[{"size":[1,1,1],"uv":[0,0]}]},
          {"name":"left","parent":"body","pivot":[8,16,0]},
          {"name":"right","parent":"body","pivot":[-8,16,0]},
          {"name":"endL","parent":"left","pivot":[16,8,0]},
          {"name":"endR","parent":"right","pivot":[-16,8,0]},
          {"name":"pin","parent":"left","pivot":[12,12,1]}
        ]}]}
        """;
    private static final String CHAINS = """
        {
          "colliders":[{"bone":"body","shape":{"type":"CAPSULE","radius":0.1,"half_height":0.2},
                        "local_position":[-0.3,0,0]}],
          "chains":[{"root_bones":["left","right"],"ignore_bones":["pin"],"mode":"MODE_2_PHYSICS_BONE",
                     "active":"!ctrl.playing_extra_animation || !v.field_bind_pose",
                     "endpoint_space":"MODEL","endpoint_offset":[0.2,-0.35,0.4],
                     "radius":[0.04,0.02],"mass":0.1,"pull":[0.7,0.5],"spring":0.1,
                     "angular_damping":0.2,"linear_damping":0.1,"immobile":0.75,"gravity":0.3,
                     "collide_with_body":true,"friction":0.4,
                     "swing_limit":{"normal":"radial","inward":2,"outward":[4,8],"side":3}}],
          "chain_links":[{"chains":["left","right"],"start_depth":1,"stretch":0.25,
                          "compress":0.1,"pull":0.5,"spring":0.2}]
        }
        """;
    private static final String HINGE = """
        {
          "rigid_bodies":[
            {"name":"fixed","bone":"body","mode":"MODE_0_BONE","shape":{"type":"NONE"}},
            {"name":"strip","bone":"left","mode":"MODE_2_PHYSICS_BONE","mass":0.1,"gravity_scale":0.2,
             "shape":{"type":"BOX","half_extents":[0.2,0.05,0.1]},"local_position":[0,-0.3,0],
             "local_rotation":[0,0,90],"collide_groups":[0],"angular_damping":0.1,
             "linear_damping":0.1,"immobile":0.5,"friction":0.3}],
          "joints":[{"body_a":"fixed","body_b":"strip","anchor_bone":"left","anchor_rotation":[90,0,0],
                     "translation_limit_min":[0,0,0],"translation_limit_max":[0,0,0],
                     "rotation_limit":{"type":"SWING_TWIST","twist_min":0,"twist_max":0,
                         "swing_y_min":-11,"swing_y_max":11,"swing_z_min":0,"swing_z_max":0},
                     "spring":{"type":"FREQUENCY","angular_frequency_hz":[0,3,0],
                               "angular_damping_ratio":[0,0.75,0]}}]
        }
        """;

    private final BedrockGeometry mesh = BedrockGeometry.read(new StringReader(MESH), 64, 64, (x,y) -> 255, null);

    private static JsonObject json(String source) {
        return JsonParser.parseString(source).getAsJsonObject();
    }

    @Test
    void encodesTipDistancesAndBothLinkDirectionsWithoutMutatingInputs() {
        var source = json(CHAINS);
        var rig = VisualConstraints.compile(mesh, source);
        assertEquals(4, rig.dynamicBones());
        assertEquals(1, rig.links());
        assertEquals(1, rig.colliders());
        var s = rig.skeleton();
        var c = rig.constraints();
        assertTrue(s.isDirect() && c.isDirect());
        assertEquals(ByteOrder.nativeOrder(), s.order());
        assertEquals(ByteOrder.nativeOrder(), c.order());
        assertEquals(6 * 48, s.remaining());
        assertEquals(6 * 160, c.remaining());
        assertEquals(-1, s.getInt(12));
        assertEquals(2, s.getInt(3 * 48 + 44));
        assertEquals(-0.5f, s.getFloat(48), EPS);
        assertEquals(-0.5f, s.getFloat(48 + 16), EPS);
        assertEquals(0.2f, s.getFloat(3 * 48 + 16), EPS);
        assertEquals(Math.toRadians(8), s.getFloat(3 * 48 + 28), EPS);
        assertEquals(2.943f, s.getFloat(3 * 48 + 40), EPS);
        assertEquals(-1f, c.getFloat(160 + 64), EPS);
        assertEquals(1f, c.getFloat(320 + 64), EPS);
        assertEquals(0.02f, c.getFloat(3 * 160 + 12), EPS);
        assertEquals(0.2f, c.getFloat(88), EPS);
        assertEquals(-0.3f, c.getFloat(144), EPS);
        assertEquals(0.1f, c.getFloat(156), EPS);
        assertEquals(-1, c.getInt(160 + 32));
        assertEquals(4, c.getInt(3 * 160 + 32));
        assertEquals(3, c.getInt(4 * 160 + 32));
        assertEquals(1.8f, c.getFloat(3 * 160 + 36), EPS);
        assertEquals(2.5f, c.getFloat(4 * 160 + 40), EPS);
        assertEquals(0.4f, c.getFloat(4 * 160 + 44), EPS);
        assertEquals(-1, c.getInt(4 * 160 + 48));
        assertEquals(0, s.getFloat(5 * 48 + 28), EPS);
        assertEquals(json(CHAINS), source);
        assertEquals(-0.5f, mesh.nodes().get(1).pivot().x(), EPS);
    }

    @Test
    void rotatesTheActualHingeAxisAndUsesTheBoxCenterForTheFreeEnd() {
        var rig = VisualConstraints.compile(mesh, json(HINGE));
        assertEquals(1, rig.dynamicBones());
        var c = rig.constraints();
        assertEquals(1, c.getFloat(160 + 8), EPS);
        assertEquals(0.05f, c.getFloat(160 + 12), EPS);
        assertEquals(-0.3f, c.getFloat(160 + 100), EPS);
        assertEquals(1, c.getFloat(160 + 108), EPS);
        assertEquals(0.2f, c.getFloat(160 + 112), EPS);
        assertEquals(Math.sqrt(0.5), c.getFloat(160 + 136), EPS);
        assertEquals(Math.sqrt(0.5), c.getFloat(160 + 140), EPS);
        assertEquals(-0.6f, rig.skeleton().getFloat(48 + 20), EPS);
        assertEquals(Math.toRadians(11), rig.skeleton().getFloat(48 + 28), EPS);
        assertEquals(Math.pow(6 * Math.PI, 2), rig.skeleton().getFloat(48 + 32), 1e-4);
    }

    @Test
    void rejectsExpressionsBrokenReferencesAndUnrepresentableConstraints() {
        for (String invalid : new String[] {
            CHAINS.replace("!ctrl.playing_extra_animation", "other.expression"),
            CHAINS.replace("right", "unknown"),
            CHAINS.replace("\"pin\"", "\"right\""),
            HINGE.replace("\"twist_max\":0", "\"twist_max\":15"),
            HINGE.replace("\"translation_limit_min\":[0", "\"translation_limit_min\":[-1")
        }) assertThrows(IllegalArgumentException.class, () -> VisualConstraints.compile(mesh, json(invalid)));
        var duplicate = json(CHAINS);
        var colliders = duplicate.getAsJsonArray("colliders");
        colliders.add(colliders.get(0));
        assertThrows(IllegalArgumentException.class, () -> VisualConstraints.compile(mesh, duplicate));
    }
}
