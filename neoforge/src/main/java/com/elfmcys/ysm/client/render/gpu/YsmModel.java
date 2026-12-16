package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.Reader;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.IntBinaryOperator;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * One folder model's immutable triangle data and reusable render-thread pose scratch. The host supplies the
 * manifest's width/height scales and body yaw. Coordinates are in blocks, +Y up and -Z forward. The body
 * uses the feet as its origin. First-person subtrees use the selected shoulder as their origin.
 */
final class YsmModel implements AutoCloseable {
    static final int MAX_BONES = 128;
    static final int BONE_STRIDE = 128;
    static final int VERTEX_STRIDE = 36;
    private static final float CROUCH = 0.5f;
    private static final float KNEE = 0.4f;
    private final Arena storage;
    private final ByteBuffer vertices;
    private final int solidCount;
    private final int translucentCount;
    private final Bone[] bones;
    private final Matrix3f normal = new Matrix3f();
    private final float hipHeight;

    private YsmModel(Bone[] bones, BedrockMesh mesh, Arena storage) {
        this.bones = bones;
        this.storage = storage;
        solidCount = mesh.solidCount();
        translucentCount = mesh.translucentCount();
        vertices = storage.allocate((long)(solidCount + translucentCount) * VERTEX_STRIDE, 4)
            .asByteBuffer().order(ByteOrder.nativeOrder());
        mesh.write(vertices);
        vertices.flip();
        float hip = 0.75f;
        for (var bone : bones) {
            if (bone.joint == Joint.RIGHT_LEG)
                hip = bone.pivot.y;
        }
        hipHeight = hip;
    }

    /** Consumes the selected main geometry only. The reader and the texture remain owned by the caller. */
    static YsmModel read(Reader geometry, int imageWidth, int imageHeight, IntBinaryOperator alphaAt) {
        return read(geometry, imageWidth, imageHeight, alphaAt, null);
    }

    /**
     * Reads one first-person subtree. As in FirstPersonModelState, the root name is case sensitive and the
     * opposite arm and Background do not contribute. A missing root returns null so the host can draw that hand.
     */
    static YsmModel readArm(Reader geometry, int imageWidth, int imageHeight, IntBinaryOperator alphaAt, boolean left) {
        return read(geometry, imageWidth, imageHeight, alphaAt, left ? "LeftArm" : "RightArm");
    }

    private static YsmModel read(Reader geometry, int imageWidth, int imageHeight, IntBinaryOperator alphaAt,
        String armRoot) {
        JsonObject root;
        try {
            root = JsonParser.parseReader(geometry).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException failure) {
            throw new IllegalArgumentException("Invalid Bedrock geometry", failure);
        }
        var entries = root.getAsJsonArray("minecraft:geometry");
        if (entries == null || entries.isEmpty() || !entries.get(0).isJsonObject())
            throw new IllegalArgumentException("Missing minecraft:geometry");
        var source = entries.get(0).getAsJsonObject();
        var groups = source.getAsJsonArray("bones");
        if (groups == null || (armRoot == null && (groups.isEmpty() || groups.size() > MAX_BONES)))
            throw new IllegalArgumentException("Expected 1 to " + MAX_BONES + " bones");
        var byName = new LinkedHashMap<String, JsonObject>();
        for (var group : groups) {
            if (!group.isJsonObject() || !group.getAsJsonObject().has("name"))
                throw new IllegalArgumentException("Missing bone name");
            var bone = group.getAsJsonObject();
            var name = bone.get("name").getAsString();
            if (name.isBlank() || byName.putIfAbsent(name, bone) != null)
                throw new IllegalArgumentException("Invalid or duplicate bone: " + name);
        }
        if (armRoot != null) {
            if (!byName.containsKey(armRoot))
                return null;
            byName = subtree(byName, armRoot);
        }
        // Resolve parents before children, including files whose declaration order differs from traversal order.
        var mesh = new BedrockMesh(source.getAsJsonObject("description"), imageWidth, imageHeight, alphaAt);
        var ordered = new ArrayList<Bone>();
        var resolved = new LinkedHashMap<String, Bone>();
        while (!byName.isEmpty()) {
            int before = byName.size();
            var entriesLeft = byName.entrySet().iterator();
            while (entriesLeft.hasNext()) {
                var entry = entriesLeft.next();
                var json = entry.getValue();
                var parentName = !entry.getKey().equals(armRoot) && json.has("parent")
                    ? json.get("parent").getAsString() : "";
                var parent = resolved.get(parentName);
                if (!parentName.isEmpty() && parent == null)
                    continue;
                var bone = new Bone(parent, entry.getKey(), json);
                mesh.addBone(json, ordered.size());
                resolved.put(entry.getKey(), bone);
                ordered.add(bone);
                entriesLeft.remove();
            }
            if (before == byName.size())
                throw new IllegalArgumentException("Missing or cyclic parent for " + byName.keySet().iterator().next());
        }
        if (mesh.solidCount() + mesh.translucentCount() == 0)
            throw new IllegalArgumentException("Model contains no visible geometry");
        var storage = Arena.ofShared();
        try {
            return new YsmModel(ordered.toArray(Bone[]::new), mesh, storage);
        } catch (RuntimeException | Error failure) {
            storage.close();
            throw failure;
        }
    }

    /** Reindex only the requested branch. A large unselected sibling must not consume palette slots. */
    private static LinkedHashMap<String, JsonObject> subtree(LinkedHashMap<String, JsonObject> source, String root) {
        var children = new HashMap<String, List<String>>();
        source.forEach((name, bone) -> {
            if (bone.has("parent"))
                children.computeIfAbsent(bone.get("parent").getAsString(), ignored -> new ArrayList<>()).add(name);
        });
        var branch = new LinkedHashMap<String, JsonObject>();
        var queue = new ArrayList<String>();
        queue.add(root);
        for (int i = 0; i < queue.size(); i++) {
            var name = queue.get(i);
            if (branch.put(name, source.get(name)) != null)
                throw new IllegalArgumentException("Cyclic arm hierarchy: " + root);
            var next = children.getOrDefault(name, List.of());
            if (next.size() > MAX_BONES - queue.size())
                throw new IllegalArgumentException("Too many bones in " + root);
            queue.addAll(next);
        }
        return branch;
    }

    /** Borrowed through upload. Do not close the model concurrently with a buffer read. */
    ByteBuffer vertices() {
        return vertices;
    }

    int solidCount() {
        return solidCount;
    }

    int translucentCount() {
        return translucentCount;
    }

    int boneCount() {
        return bones.length;
    }

    /** Shoulder in authored model space, in blocks, before armPose recenters the selected subtree. */
    float armPivotX() {
        return bones[0].pivot.x;
    }

    float armPivotY() {
        return bones[0].pivot.y;
    }

    float armPivotZ() {
        return bones[0].pivot.z;
    }

    /**
     * Copies one std140 palette starting at absolute byte zero. Head yaw is relative to the body, pitch is
     * positive down, both in radians. Walk phase and speed are the unmodified humanoid render-state values.
     */
    void pose(ByteBuffer out, float headYaw, float headPitch, float walkPhase, float walkSpeed, boolean crouch) {
        pose(out, headYaw, headPitch, walkPhase, walkSpeed, crouch, null, null);
    }

    void pose(ByteBuffer out, float headYaw, float headPitch, float walkPhase, float walkSpeed, boolean crouch,
        Vector3f leftArm, Vector3f rightArm) {
        writePose(out, headYaw, headPitch, walkPhase, walkSpeed, crouch, false, leftArm, rightArm);
    }

    /** Preserves the arm's authored rest rotations. The host applies its current first-person hand transform. */
    void armPose(ByteBuffer dst) {
        writePose(dst, 0, 0, 0, 0, false, true, null, null);
    }

    private void writePose(ByteBuffer out, float headYaw, float headPitch, float walkPhase, float walkSpeed,
        boolean crouch, boolean arm, Vector3f leftArm, Vector3f rightArm) {
        if (!out.isDirect() || out.isReadOnly() || out.order() != ByteOrder.nativeOrder()
            || out.limit() < bones.length * BONE_STRIDE)
            throw new IllegalArgumentException("Invalid bone palette buffer");
        float swing = (float)Math.cos(walkPhase * 0.6662f) * walkSpeed;
        float lean = crouch ? CROUCH : 0;
        float leg = crouch ? KNEE : 0;
        for (int i = 0; i < bones.length; i++) {
            var bone = bones[i];
            var matrix = bone.matrix;
            if (bone.parent == null) {
                matrix.identity();
                if (arm)
                    matrix.translate(-bone.pivot.x, -bone.pivot.y, -bone.pivot.z);
                else if (crouch)
                    matrix.translate(0, hipHeight * ((float)Math.cos(leg) - 1), hipHeight * (float)Math.sin(leg));
            } else {
                matrix.set(bone.parent.matrix);
            }
            float rx = bone.rotation.x;
            float ry = bone.rotation.y;
            float rz = bone.rotation.z;
            switch (bone.joint) {
                case HEAD -> {
                    ry -= headYaw;
                    rx += (bone.underTorso ? lean : 0) - headPitch;
                }
                case TORSO -> rx -= lean;
                case RIGHT_ARM, LEFT_ARM -> {
                    boolean left = bone.joint == Joint.LEFT_ARM;
                    var host = left ? leftArm : rightArm;
                    rx += bone.underTorso ? lean : 0;
                    if (host == null) {
                        rx += (left ? -swing : swing) - leg;
                    } else {
                        // The host's model space reverses X and Y relative to the baked skeleton.
                        rx -= host.x;
                        ry -= host.y;
                        rz += host.z;
                    }
                }
                case RIGHT_LEG -> rx += leg - swing * 1.4f;
                case LEFT_LEG -> rx += leg + swing * 1.4f;
                case FIXED -> {}
            }
            var pivot = bone.pivot;
            matrix.translate(pivot).rotateZYX(rz, ry, rx).translate(-pivot.x, -pivot.y, -pivot.z);
            int base = i * BONE_STRIDE;
            matrix.get(base, out);
            // Bone transforms are rigid. The inverse transpose equals the rotation part.
            normal.set(matrix).get3x4(base + 64, out);
            out.putInt(base + 112, -1);
            out.putInt(base + 116, bone.light);
            out.putInt(base + 120, 1);
            out.putInt(base + 124, 0);
        }
    }

    @Override
    public void close() {
        discardVertices();
    }

    /** The CPU pose only needs the skeleton once StaticMesh owns the vertices. */
    void discardVertices() {
        if (storage.scope().isAlive())
            storage.close();
    }

    private enum Joint {
        HEAD, TORSO, RIGHT_ARM, LEFT_ARM, RIGHT_LEG, LEFT_LEG, FIXED
    }

    private static final class Bone {
        final Matrix4f matrix = new Matrix4f();
        final Bone parent;
        final Vector3f pivot;
        final Vector3f rotation;
        final Joint joint;
        final boolean underTorso;
        final int light;

        Bone(Bone parent, String name, JsonObject json) {
            this.parent = parent;
            pivot = BedrockMesh.pivot(json);
            rotation = BedrockMesh.rotation(json);
            light = name.startsWith("ysmGlow") ? 0x00f000f0 : -1;
            underTorso = parent != null && (parent.joint == Joint.TORSO || parent.underTorso);
            joint = switch (name.toLowerCase(Locale.ROOT).replace("_", "")) {
                case "allhead", "head" -> hasHeadParent() ? Joint.FIXED : Joint.HEAD;
                case "body", "upbody", "upperbody" -> underTorso ? Joint.FIXED : Joint.TORSO;
                case "rightarm" -> Joint.RIGHT_ARM;
                case "leftarm" -> Joint.LEFT_ARM;
                case "rightleg" -> Joint.RIGHT_LEG;
                case "leftleg" -> Joint.LEFT_LEG;
                default -> Joint.FIXED;
            };
        }

        private boolean hasHeadParent() {
            for (var ancestor = parent; ancestor != null; ancestor = ancestor.parent) {
                if (ancestor.joint == Joint.HEAD)
                    return true;
            }
            return false;
        }
    }
}
