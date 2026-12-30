package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonObject;
import com.elfmcys.ysm.model.BedrockGeometry;
import com.elfmcys.ysm.model.VisualConstraints;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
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
    static final int MAX_BONES = BedrockGeometry.MAX_BONES;
    static final int BONE_STRIDE = 128;
    static final int VERTEX_STRIDE = BedrockGeometry.VERTEX_STRIDE;
    private static final float CROUCH = 0.5f;
    private static final float KNEE = 0.4f;
    private final Arena storage;
    private final ByteBuffer vertices;
    private final int solidCount;
    private final int translucentCount;
    private final Bone[] bones, mapped;
    private final Matrix3f normal = new Matrix3f();
    private final float hipHeight;
    private PoseRig visualRig;

    private YsmModel(Bone[] bones, BedrockGeometry mesh, Arena storage) {
        this(bones, mesh.solidCount(), mesh.translucentCount(), storage);
        mesh.write(vertices);
        vertices.flip();
    }

    private YsmModel(Bone[] bones, int solid, int alpha, Arena storage) {
        this.bones = bones;
        mapped = joints(bones);
        this.storage = storage;
        solidCount = solid;
        translucentCount = alpha;
        vertices = storage.allocate((long)(solidCount + translucentCount) * VERTEX_STRIDE, 4)
            .asByteBuffer().order(ByteOrder.nativeOrder());
        float hip = 0.75f;
        for (var bone : bones) {
            if (bone.joint == Joint.RIGHT_LEG)
                hip = bone.pivot.y;
        }
        hipHeight = hip;
    }

    /** Consumes the selected main geometry only. The reader and the texture remain owned by the caller. */
    static YsmModel read(Reader geometry, int imageWidth, int imageHeight, IntBinaryOperator alphaAt) {
        return read(geometry, imageWidth, imageHeight, alphaAt, null, null);
    }

    static YsmModel readBody(Reader geometry, int width, int height, IntBinaryOperator alpha, JsonObject manifestPhysics) {
        return read(geometry, width, height, alpha, null, manifestPhysics);
    }

    /**
     * Reads one first-person subtree. As in FirstPersonModelState, the root name is case sensitive and the
     * opposite arm and Background do not contribute. A missing root returns null so the host can draw that hand.
     */
    static YsmModel readArm(Reader geometry, int imageWidth, int imageHeight, IntBinaryOperator alphaAt, boolean left) {
        return read(geometry, imageWidth, imageHeight, alphaAt, left ? "LeftArm" : "RightArm", null);
    }

    private static YsmModel read(Reader geometry, int imageWidth, int imageHeight, IntBinaryOperator alphaAt,
        String armRoot, JsonObject manifestPhysics) {
        var mesh = BedrockGeometry.read(geometry, imageWidth, imageHeight, alphaAt, armRoot);
        if (mesh == null) return null;
        var ordered = new Bone[mesh.nodes().size()];
        for (var node : mesh.nodes()) {
            var parent = node.parent() < 0 ? null : ordered[node.parent()];
            ordered[node.index()] = new Bone(node.index(), parent, node.name(), node);
        }
        var storage = Arena.ofShared();
        try {
            var result = new YsmModel(ordered, mesh, storage);
            if (VisualConstraints.requiresConstraints(manifestPhysics)) {
                if (ordered.length > 128)
                    throw new IllegalArgumentException("Visual constraints currently support up to 128 bones");
                var constraints = VisualConstraints.compile(mesh, manifestPhysics);
                result.visualRig = new PoseRig(constraints.skeleton(), constraints.dynamicBones(), constraints.constraints());
            }
            return result;
        } catch (RuntimeException | Error failure) {
            storage.close();
            throw failure;
        }
    }

    /** Native-order buffers are only usable with the matching local cache format. */
    void writeProduct(DataOutputStream out) throws IOException {
        out.writeInt(bones.length);
        for (var bone : bones) {
            out.writeUTF(bone.name);
            out.writeInt(bone.parent == null ? -1 : bone.parent.index);
            out.writeFloat(bone.pivot.x);
            out.writeFloat(bone.pivot.y);
            out.writeFloat(bone.pivot.z);
            out.writeFloat(bone.rotation.x);
            out.writeFloat(bone.rotation.y);
            out.writeFloat(bone.rotation.z);
        }
        out.writeInt(solidCount);
        out.writeInt(translucentCount);
        AvatarProduct.writeBytes(out, vertices);
    }

    static YsmModel readProduct(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count <= 0 || count > MAX_BONES || count * 30L > in.available())
            throw new IOException("Invalid cached bone count");
        var ordered = new Bone[count];
        for (int i = 0; i < count; i++) {
            String name = in.readUTF();
            int index = in.readInt();
            if (name.isBlank() || index < -1 || index >= i) throw new IOException("Invalid cached bone hierarchy");
            Bone parent = index == -1 ? null : ordered[index];
            var pivot = new Vector3f(in.readFloat(), in.readFloat(), in.readFloat());
            var rotation = new Vector3f(in.readFloat(), in.readFloat(), in.readFloat());
            if (!pivot.isFinite() || !rotation.isFinite()) throw new IOException("Invalid cached transform");
            var node = new BedrockGeometry.Node(i, index, parent == null ? 0 : parent.depth + 1, name, pivot, rotation);
            ordered[i] = new Bone(i, parent, name, node);
        }
        int solid = in.readInt(), alpha = in.readInt();
        if (solid < 0 || alpha < 0 || solid % 3 != 0 || alpha % 3 != 0
            || (solid + (long)alpha) * VERTEX_STRIDE > in.available())
            throw new IOException("Invalid cached mesh length");
        var arena = Arena.ofShared();
        try {
            var result = new YsmModel(ordered, solid, alpha, arena);
            AvatarProduct.readBytes(in, result.vertices);
            for (int at = 32; at < result.vertices.limit(); at += VERTEX_STRIDE)
                if ((result.vertices.getInt(at) & 0xffff) >= count) throw new IOException("Invalid cached bone index");
            return result;
        } catch (RuntimeException | Error | IOException failure) {
            arena.close();
            throw failure;
        }
    }

    void checkRig(ByteBuffer skeleton) throws IOException {
        for (var bone : bones) {
            int base = bone.index * PoseRig.STRIDE;
            if (skeleton.getInt(base + 12) != (bone.parent == null ? -1 : bone.parent.index)
                || skeleton.getInt(base + 44) != bone.depth)
                throw new IOException("Cached skeleton disagrees with pose hierarchy");
        }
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

    SessionFeatures.Motion[] motions;

    void applyMotions(ByteBuffer locals, double tick, float speed, boolean crouching, boolean preview) {
        if (motions == null || !Double.isFinite(tick)) return;
        for (var motion : motions) motion.sample(locals, tick, speed, crouching, preview);
    }

    int boneCount() {
        return bones.length;
    }

    String boneName(int i) {
        return bones[i].name;
    }

    PoseRig rig(JsonObject physics) {
        return rig(physics, false);
    }

    PoseRig rig(JsonObject physics, boolean fromManifest) {
        if (visualRig != null && fromManifest) return visualRig;
        var data = ByteBuffer.allocateDirect(bones.length * PoseRig.STRIDE).order(ByteOrder.nativeOrder());
        var indices = new HashMap<String, Integer>();
        for (var bone : bones) {
            int base = bone.index * PoseRig.STRIDE;
            indices.put(bone.name, bone.index);
            bone.pivot.get(base, data);
            data.putInt(base + 12, bone.parent == null ? -1 : bone.parent.index);
            data.putInt(base + 44, bone.depth);
        }
        return fromManifest ? PhysicsChains.compile(data, indices, physics, vertices())
            : PoseRig.build(data, indices, physics);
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
        writePose(out, headYaw, headPitch, walkPhase, walkSpeed, crouch, false, leftArm, rightArm, false);
    }

    /** Use only the first mapping of each anatomic joint. Artists can nest aliases and custom helpers. */
    private static Bone[] joints(Bone[] bones) {
        var mapped = new Bone[Joint.FIXED.ordinal()];
        for (var bone : bones) {
            if (bone.joint != Joint.FIXED && mapped[bone.joint.ordinal()] == null)
                mapped[bone.joint.ordinal()] = bone;
        }
        return mapped;
    }

    void humanoid(ByteBuffer out, HumanoidPose pose) {
        // Seed authored rest rotations and immutable palette metadata, without a second locomotion cycle.
        locals(out, 0, 0, 0, 0, false, null, null);
        pose.begin();
        for (var bone : mapped) {
            if (bone == null) continue;
            var parent = bone.parent;
            while (parent != null && (parent.joint == Joint.FIXED || mapped[parent.joint.ordinal()] != parent))
                parent = parent.parent;
            pose.write(out, bone.index, bone.pivot, bone.rotation, bone.joint.part(pose),
                parent == null ? null : parent.pivot, parent == null ? null : parent.joint.part(pose));
        }
    }

    /** Reuse host angles but leave hierarchy composition and normal matrices to Flywheel. */
    void locals(ByteBuffer out, float headYaw, float headPitch, float walkPhase, float walkSpeed, boolean crouch,
        Vector3f leftArm, Vector3f rightArm) {
        writePose(out, headYaw, headPitch, walkPhase, walkSpeed, crouch, false, leftArm, rightArm, true);
    }

    /** Preserves the arm's authored rest rotations. The host applies its current first-person hand transform. */
    /** Adjust only the sitting root and legs, keeping head and upper-body motion. */
    void seat(ByteBuffer out) {
        for (var bone : bones) {
            int base = bone.index * PoseRig.STRIDE;
            if (bone.parent == null) out.putFloat(base + 20, out.getFloat(base + 20) - hipHeight * 0.78f);
            if (bone.joint == Joint.RIGHT_LEG || bone.joint == Joint.LEFT_LEG) {
                out.putFloat(base, bone.rotation.x + 1.4137f);
                out.putFloat(base + 4, bone.rotation.y + (bone.joint == Joint.RIGHT_LEG ? -0.3142f : 0.3142f));
            }
        }
    }

    void armPose(ByteBuffer dst) {
        writePose(dst, 0, 0, 0, 0, false, true, null, null, false);
    }

    private void writePose(ByteBuffer out, float headYaw, float headPitch, float walkPhase, float walkSpeed,
        boolean crouch, boolean arm, Vector3f leftArm, Vector3f rightArm, boolean locals) {
        int stride = locals ? PoseRig.STRIDE : BONE_STRIDE;
        if (!out.isDirect() || out.isReadOnly() || out.order() != ByteOrder.nativeOrder()
            || out.limit() < bones.length * stride)
            throw new IllegalArgumentException("Invalid bone palette buffer");
        float swing = (float)Math.cos(walkPhase * 0.6662f) * walkSpeed;
        float lean = crouch ? CROUCH : 0;
        float leg = crouch ? KNEE : 0;
        for (int i = 0; i < bones.length; i++) {
            var bone = bones[i];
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
            int base = i * stride;
            boolean lower = bone.parent == null && crouch;
            float dy = lower ? hipHeight * ((float)Math.cos(leg) - 1) : 0;
            float dz = lower ? hipHeight * (float)Math.sin(leg) : 0;
            if (locals) {
                out.putFloat(base, rx).putFloat(base + 4, ry).putFloat(base + 8, rz);
                out.putFloat(base + 16, 0).putFloat(base + 20, dy).putFloat(base + 24, dz);
            } else {
                var matrix = bone.matrix;
                if (bone.parent != null) matrix.set(bone.parent.matrix);
                else if (arm) matrix.translation(-pivot.x, -pivot.y, -pivot.z);
                else matrix.translation(0, dy, dz);
                matrix.translate(pivot).rotateZYX(rz, ry, rx).translate(-pivot.x, -pivot.y, -pivot.z);
                matrix.get(base, out);
                // Bone transforms are rigid. The inverse transpose equals the rotation part.
                normal.set(matrix).get3x4(base + 64, out);
            }
            int info = base + stride - 16;
            out.putInt(info, -1);
            out.putInt(info + 4, bone.light);
            out.putInt(info + 8, 1);
            out.putInt(info + 12, bone.locator);
        }
    }

    @Override
    public void close() {
        discardVertices();
    }

    /** Pose generation only needs the skeleton once StaticMesh owns the vertices. */
    void discardVertices() {
        if (storage.scope().isAlive())
            storage.close();
    }

    private enum Joint {
        HEAD, TORSO, RIGHT_ARM, LEFT_ARM, RIGHT_LEG, LEFT_LEG, FIXED;

        HumanoidPose.Part part(HumanoidPose pose) {
            return switch (this) {
                case HEAD -> pose.head;
                case TORSO -> pose.torso;
                case RIGHT_ARM -> pose.rightArm;
                case LEFT_ARM -> pose.leftArm;
                case RIGHT_LEG -> pose.rightLeg;
                case LEFT_LEG -> pose.leftLeg;
                case FIXED -> throw new IllegalArgumentException("Unmapped bone");
            };
        }
    }

    // Same declaration order as PlayerLocator. UpstreamLayoutTest checks this on upstream updates.
    private static final List<String> LOCATORS = List.of("Head", "LeftHandLocator", "RightHandLocator",
        "BackpackLocator", "ElytraLocator", "PistolLocator", "RifleLocator", "LeftWaistLocator",
        "RightWaistLocator", "LeftShoulderLocator", "RightShoulderLocator", "BladeLocator", "SheathLocator");

    static int locatorId(String name) {
        int end = name.length();
        while (end > 0 && Character.isDigit(name.charAt(end - 1))) end--;
        return 1 + LOCATORS.indexOf(name.substring(0, end));
    }

    private static final class Bone {
        final Matrix4f matrix = new Matrix4f();
        final int index;
        final int depth;
        final String name;
        final Bone parent;
        final Vector3f pivot;
        final Vector3f rotation;
        final Joint joint;
        final boolean underTorso;
        final int light;
        final int locator;

        Bone(int index, Bone parent, String name, BedrockGeometry.Node node) {
            this.index = index;
            this.depth = parent == null ? 0 : parent.depth + 1;
            this.name = name;
            locator = locatorId(name);
            this.parent = parent;
            pivot = new Vector3f(node.pivot());
            rotation = new Vector3f(node.rotation());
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
