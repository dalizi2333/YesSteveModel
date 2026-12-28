package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.joml.Vector3f;

/**
 * Load-time translation of constant files.player.physics chains into the visual tip solver.
 * The solver follows the animated frame. Omitted pose settings assume unkeyed decorative bones.
 * A point has no collision volume, so radius is checked but never used as a collision proxy.
 */
final class PhysicsChains {
    private static final int STRIDE = PoseRig.STRIDE;
    private static final Set<String> FIELDS = Set.of("root_bone", "root_bones", "ignore_bones", "radius",
        "endpoint_offset", "endpoint_space", "mode", "active", "pull", "spring", "max_pull_frequency_hz",
        "linear_damping", "angular_damping", "gravity", "limit_angle", "target_pose", "limit_pose",
        "self_collision", "inter_chain_collision", "collide_with_body", "disable_when_hidden");

    private final Map<String, Integer> indices;
    private final ByteBuffer rig;
    private final ByteBuffer vertices;
    private final Set<Integer> occupied = new HashSet<>();
    private final Set<Integer> anchors = new HashSet<>();
    private Vector3f[] centers;
    private int roots;
    private boolean interCollision;
    private int springs;

    private PhysicsChains(ByteBuffer data, Map<String, Integer> indices, ByteBuffer vertices) {
        this.indices = indices;
        this.vertices = vertices;
        // Commit only after the whole file validates, including overlap between separately declared chains.
        rig = ByteBuffer.allocate(data.limit()).order(data.order()).put(0, data, 0, data.limit());
    }

    static PoseRig compile(ByteBuffer data, Map<String, Integer> indices, JsonObject physics) {
        return compile(data, indices, physics, null);
    }

    static PoseRig compile(ByteBuffer data, Map<String, Integer> indices, JsonObject physics, ByteBuffer vertices) {
        for (var field : physics.keySet()) {
            switch (field) {
                case "gravity", "chains" -> {}
                case "rigid_bodies", "colliders", "joints", "distance_joints", "chain_links", "collision_groups" -> {
                    if (!physics.get(field).isJsonArray() || !physics.getAsJsonArray(field).isEmpty())
                        throw unsupported(field);
                }
                default -> throw new IllegalArgumentException("Unknown physics field " + field);
            }
        }
        var gravity = physics.has("gravity") ? vector(physics.get("gravity"), "gravity") : new Vector3f(0, -9.81f, 0);
        if (gravity.lengthSquared() > 10000) throw new IllegalArgumentException("Gravity exceeds 100 m/s²");
        if (gravity.x != 0 || gravity.z != 0 || gravity.y > 0) throw unsupported("non-downward gravity");
        var compiler = new PhysicsChains(data, indices, vertices);
        for (var element : array(physics.get("chains"), "chains")) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Expected a physics chain object");
            compiler.chain(element.getAsJsonObject(), -gravity.y);
        }
        if (compiler.roots > 1 && compiler.interCollision)
            throw unsupported("multiple roots require inter_chain_collision=false");
        data.put(0, compiler.rig, 0, data.limit());
        return new PoseRig(data, compiler.springs);
    }

    private void chain(JsonObject chain, float gravity) {
        for (var field : chain.keySet()) {
            if (!FIELDS.contains(field)) throw unsupported("chain field " + field);
        }
        if (chain.has("root_bone") == chain.has("root_bones"))
            throw new IllegalArgumentException("Expected exactly one of root_bone or root_bones");
        var roots = chain.has("root_bone") ? Set.of(resolve(chain.get("root_bone")))
            : names(chain.get("root_bones"), "root_bones");
        if (roots.isEmpty()) throw new IllegalArgumentException("Empty root_bones");
        var ignored = chain.has("ignore_bones") ? names(chain.get("ignore_bones"), "ignore_bones") : Set.<Integer>of();
        only(chain, "mode", "MODE_2_PHYSICS_BONE");
        only(chain, "limit_pose", "ANIMATION");
        only(chain, "target_pose", "ANIMATION");
        boolean active = flag(chain, "active", true);
        if (!flag(chain, "disable_when_hidden", true)) throw unsupported("disable_when_hidden=false");
        if (flag(chain, "collide_with_body", false)) throw unsupported("collide_with_body");
        if (flag(chain, "self_collision", false)) throw unsupported("self_collision");
        if (flag(chain, "inter_chain_collision", false)) throw unsupported("inter_chain_collision");
        // Upstream enables both collision modes by default. They have no effect on short, isolated chains.
        interCollision |= !chain.has("inter_chain_collision");
        var offset = chain.get("endpoint_offset");
        if (offset == null) throw unsupported("a spherical leaf needs endpoint_offset for the tip solver");
        boolean auto = isString(offset) && offset.getAsString().equalsIgnoreCase("auto");
        if (auto && chain.has("endpoint_space")) throw new IllegalArgumentException("endpoint_space requires a vector");
        only(chain, "endpoint_space", "LOCAL");
        Vector3f endpoint = auto ? null : vector(offset, "endpoint_offset");

        curve(chain, "radius", null, Float.MIN_VALUE, Float.MAX_VALUE);
        float hz = chain.has("max_pull_frequency_hz")
            ? number(chain.get("max_pull_frequency_hz"), "max_pull_frequency_hz", Float.MIN_VALUE, 15) : 5;
        var pull = curve(chain, "pull", 0.35f, 0, 1);
        var spring = curve(chain, "spring", 0.25f, 0, 1);
        var linear = curve(chain, "linear_damping", 0.05f, 0, Math.nextDown(1f));
        var angular = curve(chain, "angular_damping", 0.12f, 0, Math.nextDown(1f));
        var factor = curve(chain, "gravity", 1f, -Float.MAX_VALUE, Float.MAX_VALUE);
        var angle = curve(chain, "limit_angle", 45f, 0, 180);
        // Validate all keys, including those a particular chain length happens not to sample.
        for (var key : factor.keys) {
            if (key.value < 0 || gravity * key.value > 1000)
                throw unsupported("chain gravity must be downward and at most 1000 m/s²");
        }
        for (var key : angle.keys) {
            if (key.value > 80) throw unsupported("limit_angle exceeds the 80 degree tip solver limit");
        }

        for (int root : roots) {
            ++this.roots;
            var bones = trace(root, ignored);
            if (!chain.has("self_collision") && bones.size() > 2)
                throw unsupported("long chains require self_collision=false");
            for (int i = 0; i < bones.size(); i++) {
                int bone = bones.get(i);
                var tip = i + 1 < bones.size() ? pivot(bones.get(i + 1)).sub(pivot(bone))
                    : auto ? autoTip(bone) : endpoint;
                if (!(tip.lengthSquared() > 1e-8f && Float.isFinite(tip.lengthSquared())))
                    throw unsupported("degenerate tip at bone " + bone + ", check pivots and endpoint_offset");

                double depth = bones.size() == 1 ? 0 : (double)i / (bones.size() - 1);
                double omega = 2 * Math.PI * hz * pull.sample(depth);
                // YSM PhysicsParameters maps pull to Hz and spring to damping ratio. Approximate a
                // unit-mass oscillator with k=ω², c=2ζω and two independent velocity decay rates.
                double drag = 2 * omega * (1.5 - 1.35 * spring.sample(depth))
                    - Math.log1p(-linear.sample(depth)) - Math.log1p(-angular.sample(depth));
                float degrees = angle.sample(depth);
                if (!active || degrees == 0) continue;
                int base = bone * STRIDE;
                rig.putFloat(base + 16, tip.x).putFloat(base + 20, tip.y).putFloat(base + 24, tip.z);
                rig.putFloat(base + 28, (float)Math.toRadians(degrees));
                rig.putFloat(base + 32, (float)(omega * omega));
                rig.putFloat(base + 36, (float)drag);
                rig.putFloat(base + 40, gravity * factor.sample(depth));
                ++springs;
            }
        }
    }

    private List<Integer> trace(int root, Set<Integer> ignored) {
        int anchor = parent(root);
        if (anchor < 0) throw new IllegalArgumentException("Physics root needs an animated parent");
        for (int ancestor = root; ancestor >= 0; ancestor = parent(ancestor)) {
            if (ignored.contains(ancestor)) throw new IllegalArgumentException("ignore_bones excludes a chain root");
        }
        if (occupied.contains(anchor)) throw new IllegalArgumentException("Dynamic parent of physics root");
        anchors.add(anchor);
        var path = new ArrayList<Integer>();
        for (int bone = root; bone < indices.size(); bone++) {
            if (bone != root && (ignored.contains(bone) || !path.contains(parent(bone)))) continue;
            if (bone != root && parent(bone) != path.getLast())
                throw unsupported("branched chain at bone " + parent(bone) + ", use separate root_bones");
            if (anchors.contains(bone) || !occupied.add(bone))
                throw new IllegalArgumentException("Overlapping physics chains at bone " + bone);
            path.add(bone);
        }
        return path;
    }

    private int parent(int bone) {
        return rig.getInt(bone * STRIDE + 12);
    }

    private Vector3f pivot(int bone) {
        int base = bone * STRIDE;
        return new Vector3f(rig.getFloat(base), rig.getFloat(base + 4), rig.getFloat(base + 8));
    }

    /** Approximate twice the direct-cube centroid offset using the visible, unskinned mesh. */
    private Vector3f autoTip(int bone) {
        if (vertices == null) throw unsupported("endpoint_offset auto needs mesh vertices");
        if (centers == null) {
            centers = new Vector3f[indices.size()];
            var counts = new int[centers.length];
            for (int base = 0; base < vertices.limit(); base += YsmModel.VERTEX_STRIDE) {
                int owner = vertices.getInt(base + 32) & 0xffff;
                if (centers[owner] == null) centers[owner] = new Vector3f();
                centers[owner].add(vertices.getFloat(base), vertices.getFloat(base + 4), vertices.getFloat(base + 8));
                ++counts[owner];
            }
            for (int i = 0; i < centers.length; i++) {
                if (centers[i] != null) centers[i].div(counts[i]);
            }
        }
        if (centers[bone] == null) throw unsupported("no visible geometry for endpoint_offset auto at bone " + bone);
        return new Vector3f(centers[bone]).sub(pivot(bone)).mul(2);
    }

    private Set<Integer> names(JsonElement source, String field) {
        var result = new HashSet<Integer>();
        for (var item : array(source, field)) {
            if (!result.add(resolve(item))) throw new IllegalArgumentException("Duplicate bone in " + field);
        }
        return result;
    }

    private int resolve(JsonElement name) {
        Integer index = isString(name) ? indices.get(name.getAsString()) : null;
        if (index == null) throw new IllegalArgumentException("Unknown physics bone " + name);
        return index;
    }

    private static void only(JsonObject chain, String field, String supported) {
        if (!chain.has(field)) return;
        if (!isString(chain.get(field))) throw new IllegalArgumentException("Expected string for " + field);
        if (!supported.equalsIgnoreCase(chain.get(field).getAsString())) throw unsupported(field + " requires " + supported);
    }

    private static boolean flag(JsonObject chain, String field, boolean fallback) {
        if (!chain.has(field)) return fallback;
        var value = chain.get(field);
        if (isString(value) || value.isJsonObject()) throw unsupported("dynamic " + field);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException("Expected boolean for " + field);
        return value.getAsBoolean();
    }

    private static JsonArray array(JsonElement value, String field) {
        if (value == null || !value.isJsonArray()) throw new IllegalArgumentException("Expected array for " + field);
        return value.getAsJsonArray();
    }

    private static Vector3f vector(JsonElement value, String field) {
        if (isString(value) || value.isJsonObject()) throw unsupported("dynamic " + field);
        var items = array(value, field);
        if (items.size() != 3) throw new IllegalArgumentException("Expected [x, y, z] for " + field);
        var result = new Vector3f();
        for (int i = 0; i < 3; i++)
            result.setComponent(i, number(items.get(i), field, -Float.MAX_VALUE, Float.MAX_VALUE));
        return result;
    }

    private static boolean isString(JsonElement item) {
        return item != null && item.isJsonPrimitive() && item.getAsJsonPrimitive().isString();
    }

    private static float number(JsonElement item, String field, float min, float max) {
        if (isString(item) || item != null && item.isJsonObject()) throw unsupported("dynamic " + field);
        if (item != null && item.isJsonPrimitive() && item.getAsJsonPrimitive().isNumber()) {
            double value = item.getAsDouble();
            if (value >= min && value <= max) return (float)value;
        }
        throw new IllegalArgumentException("Expected " + field + " in [" + min + ", " + max + "]");
    }

    private record Key(double position, float value) {}

    private record Curve(List<Key> keys) {
        float sample(double depth) {
            var left = keys.getFirst();
            if (depth <= left.position) return left.value;
            for (int i = 1; i < keys.size(); ++i) {
                var right = keys.get(i);
                if (depth <= right.position) {
                    double t = (depth - left.position) / (right.position - left.position);
                    return (float)((1 - t) * left.value + t * right.value);
                }
                left = right;
            }
            return left.value;
        }
    }

    private static Curve curve(JsonObject chain, String field, Float fallback, float min, float max) {
        var item = chain.get(field);
        if (item == null && fallback != null) return new Curve(List.of(new Key(0, fallback)));
        if (item == null || !item.isJsonArray())
            return new Curve(List.of(new Key(0, number(item, field, min, max))));
        var samples = item.getAsJsonArray();
        if (samples.isEmpty()) throw new IllegalArgumentException("Empty curve for " + field);
        if (samples.size() == 2 && !samples.get(0).isJsonArray())
            return new Curve(List.of(new Key(0, number(samples.get(0), field, min, max)),
                new Key(1, number(samples.get(1), field, min, max))));
        var keys = new ArrayList<Key>();
        double previous = -1;
        for (var sample : samples) {
            var pair = array(sample, field);
            if (pair.size() != 2) throw new IllegalArgumentException("Expected [depth, value] for " + field);
            number(pair.get(0), field, 0, 1);
            double position = pair.get(0).getAsDouble();
            if (position <= previous) throw new IllegalArgumentException("Non-increasing depth in " + field);
            keys.add(new Key(position, number(pair.get(1), field, min, max)));
            previous = position;
        }
        return new Curve(keys);
    }

    private static UnsupportedOperationException unsupported(String reason) {
        return new UnsupportedOperationException("Unsupported YSM physics: " + reason);
    }
}
