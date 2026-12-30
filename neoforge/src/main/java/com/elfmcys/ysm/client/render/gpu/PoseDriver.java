package com.elfmcys.ysm.client.render.gpu;

import com.mojang.logging.LogUtils;
import dev.engine_room.flywheel.backend.pose.GpuPose;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.slf4j.Logger;

/** Local render-thread owner of the two pose backends. No dependency on upstream native gfx or physics. */
final class PoseDriver implements AutoCloseable {
    private static final Logger LOG = LogUtils.getLogger();
    private static boolean backendMissing;
    private static final boolean FORCE_CPU = "cpu".equals(System.getProperty("ysm.gpu.pose"));
    final PoseRig rig;
    final BonePalette mode;
    final boolean session;
    final BoneAttributes attributes;
    final PoseSnapshot snapshot;
    final ByteBuffer host;
    private ByteBuffer extended;
    private GpuPose solver;
    private boolean scaled;
    private long lastFrame = -1;
    private double lastTick, lastX, lastY, lastZ;
    private int palette;
    private float lastYaw;
    private boolean mirrored;
    private PoseSnapshot reference;
    private ByteBuffer baseline;
    private PlayerModels.PoseSource failedSource;
    private PlayerModels.PoseSource lastSource;

    PoseDriver(PoseRig rig, YsmModel model, BonePalette mode, boolean session) {
        this.session = session;
        this.mode = mode;
        this.rig = rig;
        attributes = new BoneAttributes(model);
        snapshot = new PoseSnapshot(rig);
        host = ByteBuffer.allocateDirect(rig.skeleton().remaining()).order(ByteOrder.nativeOrder());
        configure(false);
    }

    private void configure(boolean extendedInput) {
        close();
        scaled = extendedInput;
        if (!FORCE_CPU && !backendMissing) {
            try {
                if (GpuPose.supported()) {
                    solver = rig.constraints() != null
                        ? GpuPose.constrained(rig.skeleton(), rig.constraints(), scaled, mode == BonePalette.SSBO)
                        : mode == BonePalette.SSBO ? GpuPose.storage(rig.skeleton(), scaled)
                        : scaled ? GpuPose.scaled(rig.skeleton(), 1) : new GpuPose(rig.skeleton());
                }
            } catch (NoClassDefFoundError missing) {
                backendMissing = true;
                if (!session) LOG.warn("Missing Flywheel pose backend ({}), using Java bone matrices", missing.getMessage());
            } catch (RuntimeException | LinkageError failure) {
                if (!session) LOG.warn("Flywheel compute unavailable, using Java bone matrices", failure);
            }
        }
        if (rig.constraints() != null) {
            if (solver == null) LOG.warn("Local visual constraints need GPU compute. Showing animation only");
            else LOG.info("Local visual constraint approximation enabled. Dynamic attachment queries unavailable");
        }
    }

    // A new actor pose can be created for every entity, preview or return from an override.
    // Report the local player's choice at installation, never on that render-time path.
    void logInstallation() {
        if (!session) LOG.info("YSM pose backend={} stride={} bones={} activeSprings={} palette={}", solver == null ? "cpu" : "compute",
            scaled ? BoneAttributes.STRIDE : PoseRig.STRIDE, attributes.count(), rig.springs(), mode == BonePalette.SSBO ? "ssbo" : "ubo");
    }

    boolean solved(long frame) {
        return frame == lastFrame;
    }

    int palette() { return palette; }

    void solve(long frame, double tick, double x, double y, double z, float yaw, float width, float height,
               PlayerModels.PoseSource source, boolean physicalQueries, ByteBuffer cpu, PlayerModels.DrawObserver observer) {
        solve(frame, tick, x, y, z, yaw, width, height, source, physicalQueries, cpu, observer, null);
    }

    // Stay on the wider solver after the first scaled host sample. Fading between actions must not
    // destroy the compute program, reset the physics history or reallocate buffers on each transition.
    private boolean hostScales;

    void solve(long frame, double tick, double x, double y, double z, float yaw, float width, float height,
               PlayerModels.PoseSource source, boolean physicalQueries, ByteBuffer cpu, PlayerModels.DrawObserver observer,
               HumanoidPose humanoid) {
        if (solved(frame)) return;
        if (humanoid != null && humanoid.hasScale()) hostScales = true;
        ByteBuffer input = host;
        boolean physicsActive = true;
        if (source != failedSource) failedSource = null;
        boolean evaluate = source != null && failedSource == null;
        if (evaluate || hostScales) {
            if (extended == null)
                extended = ByteBuffer.allocateDirect(attributes.count() * BoneAttributes.STRIDE).order(ByteOrder.nativeOrder());
            attributes.fromHost(host);
            if (humanoid != null) humanoid.applyScale(attributes);
            try {
                if (evaluate) {
                    source.evaluate(attributes);
                    physicsActive = source.physicsActive();
                }
                attributes.pack(extended);
                input = extended;
            } catch (RuntimeException failure) {
                if (!evaluate) throw failure;
                failedSource = source;
                physicsActive = true;
                if (!session) LOG.warn("Invalid pose source for this installation, using the host animation", failure);
                if (hostScales) {
                    attributes.fromHost(host);
                    if (humanoid != null) humanoid.applyScale(attributes);
                    attributes.pack(extended);
                    input = extended;
                }
            }
        }
        boolean change = scaled != (input == extended);
        if (change) configure(!scaled);
        double dx = x - lastX, dy = y - lastY, dz = z - lastZ;
        double elapsed = tick - lastTick;
        boolean constrained = rig.constraints() != null;
        boolean mirror = !constrained && (physicalQueries || observer != null);
        boolean reset = change || mirror && !mirrored || lastSource != source || lastFrame < 0 || frame != lastFrame + 1
            || elapsed < 0 || elapsed > 5 || dx * dx + dy * dy + dz * dz > 4 || !(width > 0 && height > 0);
        double angle = Math.toRadians(180 - yaw);
        double c = Math.cos(angle), s = Math.sin(angle);
        float seconds = reset ? 0 : (float)(elapsed / 20);
        float mx = reset ? 0 : (float)((dx * c - dz * s) / width);
        float my = reset ? 0 : (float)(dy / height);
        float mz = reset ? 0 : (float)((dx * s + dz * c) / width);
        // Map last frame's actor-space history to the new local axes, before subtracting motion.
        float turn = reset ? 0 : (float)Math.toRadians(yaw - lastYaw);
        palette = 0;
        if (solver != null) {
            try {
                palette = constrained
                    ? solver.solveConstrained(input, seconds, mx, my, mz, turn, reset, physicsActive, true)
                    : solver.solve(input, seconds, mx, my, mz, turn, reset);
            } catch (RuntimeException | LinkageError failure) {
                close();
                reset = true;
                if (!session) LOG.warn(constrained ? "GPU visual constraints failed, showing animation only"
                    : "Disabling compute for the current skin, using Java pose and physics", failure);
            }
        }
        // Keep a Java history only for the CPU fallback, consumers of animated attachments or the test probe.
        snapshot.begin(input, scaled, !constrained && (palette == 0 || mirror), seconds, mx, my, mz, turn, reset);
        mirrored = mirror;
        lastYaw = yaw;
        if (palette == 0 || observer != null) snapshot.write(cpu);
        lastX = x;
        lastY = y;
        lastZ = z;
        lastTick = tick;
        lastFrame = frame;
        lastSource = source;
        if (observer != null) {
            if (reference == null) {
                reference = new PoseSnapshot(rig);
                baseline = ByteBuffer.allocateDirect(cpu.capacity()).order(ByteOrder.nativeOrder());
            }
            reference.begin(input, scaled, false, 0, 0, 0, 0, false);
            reference.write(baseline);
            observer.checkPose(palette, baseline, rig, cpu);
        }
    }

    @Override
    public void close() {
        if (solver != null) solver.close();
        solver = null;
    }
}
