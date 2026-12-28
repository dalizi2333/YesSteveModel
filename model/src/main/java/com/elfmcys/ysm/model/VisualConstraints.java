package com.elfmcys.ysm.model;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Load-time approximation of a local spec 2 visual rig. No script evaluation or rigid-body world.
 * The host must suspend the whole rig during the extra animation's bind pose and reset on resume.
 * The point solver uses fixed lengths, angular limits, soft lateral links and body collision proxies.
 * Axial twist, gravity falloff, restitution and general collision masks are not simulated.
 */
public record VisualConstraints(ByteBuffer skeleton, ByteBuffer constraints, int dynamicBones, int links, int colliders) {
    public static final int SKELETON_STRIDE = 48;
    public static final int STRIDE = 160;
    private static final String ACTIVE = "!ctrl.playing_extra_animation || !v.field_bind_pose";

    /** Keep simple, local-space spring chains on the existing adapter. */
    public static boolean requiresConstraints(JsonObject physics) {
        if (physics == null) return false;
        for (String name : List.of("chain_links", "rigid_bodies", "colliders", "joints")) {
            if (physics.has(name) && (!physics.get(name).isJsonArray() || !physics.getAsJsonArray(name).isEmpty()))
                return true;
        }
        return false;
    }

    public static VisualConstraints compile(BedrockGeometry mesh, JsonObject physics) {
        return new Compiler(mesh.nodes()).compile(physics);
    }

    private static final class Compiler {
        final List<BedrockGeometry.Node> bones;
        final Map<String, Integer> names = new HashMap<>();
        final Map<Integer, List<Integer>> children = new HashMap<>(), chains = new HashMap<>();
        final Set<Integer> dynamic = new HashSet<>(), anchors = new HashSet<>();
        final ByteBuffer skeleton, constraints;
        int links, colliders;

        Compiler(List<BedrockGeometry.Node> bones) {
            this.bones = bones;
            skeleton = ByteBuffer.allocateDirect(bones.size() * SKELETON_STRIDE).order(ByteOrder.nativeOrder());
            constraints = ByteBuffer.allocateDirect(bones.size() * STRIDE).order(ByteOrder.nativeOrder());
            for (var bone : bones) {
                int i = bone.index(), s = i * SKELETON_STRIDE;
                names.put(bone.name(), i);
                children.computeIfAbsent(bone.parent(), k -> new ArrayList<>()).add(i);
                require(bone.pivot().isFinite(), "bone pivot");
                bone.pivot().get(s, skeleton);
                skeleton.putInt(s + 12, bone.parent()).putInt(s + 44, bone.depth());
                constraints.putInt(i * STRIDE + 32, -1).putInt(i * STRIDE + 48, -1);
            }
        }

        VisualConstraints compile(JsonObject json) {
            for (String field : json.keySet())
                require(Set.of("colliders", "chains", "rigid_bodies", "joints", "chain_links").contains(field), field);
            for (var c : items(json, "colliders")) collider(object(c));
            for (var c : items(json, "chains")) chain(object(c));
            hinges(json);
            for (var anchor : anchors) require(!dynamic.contains(anchor), "dynamic chain anchor");
            for (var entry : items(json, "chain_links")) connect(object(entry));
            return new VisualConstraints(skeleton, constraints, dynamic.size(), links, colliders);
        }

        int bone(String name) {
            Integer index = names.get(name);
            require(index != null, "unknown bone " + name);
            return index;
        }

        Vector3f pivot(int i) {
            return new Vector3f(bones.get(i).pivot());
        }

        void collider(JsonObject c) {
            active(c);
            int i = bone(text(c, "bone")), base = i * STRIDE;
            require(constraints.getFloat(base + 156) == 0 && !c.has("local_rotation"), "duplicate or rotated collider");
            var shape = object(c.get("shape"));
            String type = text(shape, "type");
            require(type.equals("CAPSULE") || type.equals("SPHERE"), "collider type");
            if (c.has("local_position")) vector(c, "local_position").get(base + 144, constraints);
            constraints.putFloat(base + 156, number(shape.get("radius"), Float.MIN_VALUE, 64));
            if (type.equals("CAPSULE"))
                constraints.putFloat(base + 88, number(shape.get("half_height"), 0, 64));
            anchors.add(i);
            colliders++;
        }

        void chain(JsonObject c) {
            active(c);
            require(text(c, "mode").equals("MODE_2_PHYSICS_BONE") && text(c, "endpoint_space").equals("MODEL"),
                "expected a mode 2 chain in MODEL space");
            require(!flag(c, "self_collision", false) && !flag(c, "inter_chain_collision", false), "chain collision");
            var ignored = new HashSet<Integer>();
            for (var value : items(c, "ignore_bones")) ignored.add(bone(string(value)));
            // BedrockMesh already mirrors X and converts pivots to metres. MODEL offsets are in that space.
            var endpoint = vector(c, "endpoint_offset");
            var roots = items(c, "root_bones");
            require(!roots.isEmpty(), "root_bones");
            for (var value : roots) {
                int root = bone(string(value)), parent = bones.get(root).parent();
                require(parent >= 0 && !ignored.contains(root), "unanchored or ignored chain");
                anchors.add(parent);
                var path = new ArrayList<Integer>();
                require(chains.put(root, path) == null, "duplicate chain");
                for (int i = root; i >= 0;) {
                    path.add(i);
                    int next = -1;
                    for (int child : children.getOrDefault(i, List.of())) {
                        if (ignored.contains(child)) continue;
                        require(next == -1, "branched chain");
                        next = child;
                    }
                    i = next;
                }
                for (int d = 0; d < path.size(); d++) {
                    int i = path.get(d), base = i * STRIDE;
                    float t = d / (float)Math.max(1, path.size() - 1);
                    var tip = d + 1 < path.size() ? pivot(path.get(d + 1)).sub(pivot(i)) : endpoint;
                    float angle;
                    if (c.has("swing_limit")) {
                        require(!c.has("limit_angle"), "conflicting limits");
                        var swing = object(c.get("swing_limit"));
                        var normal = swing.get("normal");
                        var axis = normal == null || normal.isJsonPrimitive() && string(normal).equals("radial")
                            ? pivot(root).sub(pivot(parent)).mul(1, 0, 1) : vector(swing, "normal");
                        require(axis.lengthSquared() > 1e-8f, "swing normal");
                        axis.normalize().get(base + 64, constraints);
                        float in = angle(swing, "inward", t), out = angle(swing, "outward", t), side = angle(swing, "side", t);
                        constraints.putFloat(base + 76, in).putFloat(base + 80, out).putFloat(base + 84, side);
                        angle = Math.max(in, Math.max(out, side));
                    } else angle = angle(c, "limit_angle", t);
                    float hz = 5 * curve(c, "pull", t, 0, 1);
                    float damping = 1.5f - 1.35f * curve(c, "spring", t, 0, 1);
                    spring(c, i, t, tip, angle, hz, damping, "gravity");
                    constraints.putFloat(base + 12, curve(c, "radius", t, Float.MIN_VALUE, 64));
                    constraints.putFloat(base + 20, flag(c, "collide_with_body", false) ? 1 : 0);
                }
            }
        }

        void spring(JsonObject c, int i, float t, Vector3f tip, float angle, float hz, float ratio, String gravity) {
            require(dynamic.add(i) && dynamic.size() <= 512, "overlapping or excessive dynamic bones");
            require(tip.lengthSquared() > 1e-8f && Float.isFinite(tip.lengthSquared()) && angle > 0, "degenerate tip");
            int s = i * SKELETON_STRIDE, base = i * STRIDE;
            double omega = 2 * Math.PI * hz;
            double drag = 2 * omega * ratio
                - Math.log1p(-curve(c, "linear_damping", t, 0, Math.nextDown(1f)))
                - Math.log1p(-curve(c, "angular_damping", t, 0, Math.nextDown(1f)));
            tip.get(s + 16, skeleton);
            skeleton.putFloat(s + 28, angle).putFloat(s + 32, (float)(omega * omega))
                .putFloat(s + 36, (float)drag).putFloat(s + 40, 9.81f * curve(c, gravity, t, 0, 100));
            constraints.putFloat(base + 16, curve(c, "immobile", t, 0, 1))
                .putFloat(base + 24, curve(c, "mass", t, 1e-6f, 10000))
                .putFloat(base + 28, curve(c, "friction", t, 0, 1));
        }

        void hinges(JsonObject json) {
            var bodies = new HashMap<String, Integer>();
            var boxes = new HashMap<Integer, JsonObject>();
            for (var body : items(json, "rigid_bodies")) {
                var b = object(body);
                active(b);
                int i = bone(text(b, "bone"));
                require(bodies.put(text(b, "name"), i) == null, "duplicate rigid body");
                var shape = object(b.get("shape"));
                String type = text(shape, "type");
                if (text(b, "mode").equals("MODE_0_BONE")) {
                    require(type.equals("NONE"), "animated anchor");
                    anchors.add(i);
                } else {
                    require(text(b, "mode").equals("MODE_2_PHYSICS_BONE") && type.equals("BOX")
                        && boxes.put(i, b) == null, "dynamic box");
                }
            }
            var joints = new HashMap<Integer, JsonObject>();
            var child = new HashMap<Integer, Integer>();
            for (var value : items(json, "joints")) {
                var j = object(value);
                active(j);
                var parent = bodies.get(text(j, "body_a"));
                var i = bodies.get(text(j, "body_b"));
                require(parent != null && i != null && boxes.containsKey(i) && bones.get(i).parent() == parent
                    && bone(text(j, "anchor_bone")) == i && child.put(parent, i) == null && joints.put(i, j) == null,
                    "expected a linear parent-to-child hinge");
                require(vector(j, "translation_limit_min").lengthSquared() == 0
                    && vector(j, "translation_limit_max").lengthSquared() == 0, "joint translation");
            }
            require(boxes.size() == joints.size(), "unattached rigid body");
            for (var entry : joints.entrySet()) {
                int i = entry.getKey(), base = i * STRIDE;
                var j = entry.getValue();
                var b = boxes.get(i);
                var limit = object(j.get("rotation_limit"));
                var spring = object(j.get("spring"));
                require(text(limit, "type").equals("SWING_TWIST") && text(spring, "type").equals("FREQUENCY"),
                    "joint limit or spring type");
                var frequency = vector(spring, "angular_frequency_hz");
                var damping = vector(spring, "angular_damping_ratio");
                int axis = -1;
                float degrees = 0;
                for (int a = 0; a < 3; a++) {
                    String key = List.of("twist", "swing_y", "swing_z").get(a);
                    float min = number(limit.get(key + "_min"), -80, 0);
                    float max = number(limit.get(key + "_max"), 0, 80);
                    require(min == -max, "asymmetric hinge");
                    if (max == 0) continue;
                    require(axis == -1, "multi-axis hinge");
                    axis = a;
                    degrees = max;
                }
                require(axis >= 0 && frequency.get(axis) > 0 && frequency.get(axis) <= 15
                    && damping.get(axis) >= 0 && damping.get(axis) <= 5, "hinge oscillator");
                var direction = new Vector3f().setComponent(axis, 1);
                rotation(j, "anchor_rotation").transform(direction).normalize().get(base, constraints);
                var center = vector(b, "local_position");
                var extents = vector(object(b.get("shape")), "half_extents");
                require(extents.x > 0 && extents.y > 0 && extents.z > 0, "box extents");
                constraints.putFloat(base + 12, Math.min(extents.x, Math.min(extents.y, extents.z)));
                var groups = items(b, "collide_groups");
                require(groups.size() == 1 && number(groups.get(0), 0, 0) == 0, "expected collision with the body group");
                constraints.putFloat(base + 20, 1);
                center.get(base + 96, constraints);
                constraints.putFloat(base + 108, 1);
                extents.get(base + 112, constraints);
                var orientation = rotation(b, "local_rotation");
                constraints.putFloat(base + 128, orientation.x).putFloat(base + 132, orientation.y)
                    .putFloat(base + 136, orientation.z).putFloat(base + 140, orientation.w);
                var tip = child.containsKey(i) ? pivot(child.get(i)).sub(pivot(i)) : center.mul(2);
                spring(b, i, 0, tip, (float)Math.toRadians(degrees), frequency.get(axis), damping.get(axis), "gravity_scale");
            }
        }

        void connect(JsonObject c) {
            active(c);
            var roots = items(c, "chains");
            require(roots.size() >= 2, "link roots");
            float start = number(c.get("start_depth"), 0, 511);
            require(start == (int)start, "link depth");
            float stretch = number(c.get("stretch"), 0, 10);
            float compress = number(c.get("compress"), 0, 1);
            float strength = number(c.get("pull"), 0, 1) * (1 - number(c.get("spring"), 0, 1));
            List<Integer> previous = null;
            for (var root : roots) {
                var path = chains.get(bone(string(root)));
                require(path != null && start < path.size(), "unknown chain or link depth");
                if (previous != null) {
                    for (int depth = (int)start; depth < Math.min(previous.size(), path.size()); depth++) {
                        int a = previous.get(depth), b = path.get(depth);
                        float length = end(a).distance(end(b));
                        require(length > 1e-5f && Float.isFinite(length) && ++links <= 1024, "invalid link");
                        link(a, b, length * (1 - compress), length * (1 + stretch), strength);
                        link(b, a, length * (1 - compress), length * (1 + stretch), strength);
                    }
                }
                previous = path;
            }
        }

        Vector3f end(int i) {
            return pivot(i).add(new Vector3f(i * SKELETON_STRIDE + 16, skeleton));
        }

        void link(int i, int other, float min, float max, float strength) {
            int pos = i * STRIDE + 32;
            require(constraints.getInt(pos) != other && constraints.getInt(pos + 16) == -1, "duplicate or excess links");
            if (constraints.getInt(pos) != -1) pos += 16;
            constraints.putInt(pos, other).putFloat(pos + 4, min).putFloat(pos + 8, max).putFloat(pos + 12, strength);
        }
    }

    private static Quaternionf rotation(JsonObject json, String key) {
        var angles = vector(json, key).mul((float)(Math.PI / 180));
        return new Quaternionf().rotationZYX(angles.z, angles.y, angles.x);
    }

    private static Vector3f vector(JsonObject json, String key) {
        var a = items(json, key);
        require(a.size() == 3, key);
        return new Vector3f(number(a.get(0), -4096, 4096), number(a.get(1), -4096, 4096), number(a.get(2), -4096, 4096));
    }

    private static float angle(JsonObject obj, String field, float t) {
        return (float)Math.toRadians(curve(obj, field, t, 0, 80));
    }

    private static float curve(JsonObject obj, String field, float t, float min, float max) {
        var value = obj.get(field);
        if (value == null || !value.isJsonArray()) return number(value, min, max);
        var keys = value.getAsJsonArray();
        require(keys.size() == 2, field);
        float start = number(keys.get(0), min, max);
        return start + t * (number(keys.get(1), min, max) - start);
    }

    private static float number(JsonElement v, float min, float max) {
        require(v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber(), "expected constant");
        float n = v.getAsFloat();
        require(n >= min && n <= max, "constant out of range");
        return n;
    }

    private static JsonArray items(JsonObject obj, String field) {
        if (!obj.has(field)) return new JsonArray();
        require(obj.get(field).isJsonArray(), field);
        return obj.getAsJsonArray(field);
    }

    private static JsonObject object(JsonElement v) {
        require(v != null && v.isJsonObject(), "expected object");
        return v.getAsJsonObject();
    }

    private static String text(JsonObject obj, String key) {
        return string(obj.get(key));
    }

    private static String string(JsonElement v) {
        require(v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString(), "expected name");
        return v.getAsString();
    }

    private static boolean flag(JsonObject obj, String key, boolean fallback) {
        if (!obj.has(key)) return fallback;
        var v = obj.get(key);
        require(v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean(), key);
        return v.getAsBoolean();
    }

    private static void active(JsonObject obj) {
        var v = obj.get("active");
        if (v == null) return;
        require(v.isJsonPrimitive() && (v.getAsJsonPrimitive().isBoolean() && v.getAsBoolean()
            || v.getAsJsonPrimitive().isString() && ACTIVE.equals(v.getAsString())), "unsupported active condition");
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalArgumentException("Invalid or unsupported visual constraint: " + reason);
    }
}
