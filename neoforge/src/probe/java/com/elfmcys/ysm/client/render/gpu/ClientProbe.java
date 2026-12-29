package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlStateManager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.client.ClientCommandHandler;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.lwjgl.opengl.GL33C.*;

/** Opt-in development client. Only counts completed submissions inside measured render frames. */
@EventBusSubscriber(modid = "ysm_aic", value = Dist.CLIENT)
public final class ClientProbe implements PlayerModels.DrawObserver {
    private static final Logger LOGGER = LoggerFactory.getLogger("YSM GPU probe");
    private static final int CHECK = 60;
    private static final int SAMPLES = Boolean.getBoolean("ysm.gpu.timing") ? 300 : 0;
    private static final int FRAMES = CHECK + SAMPLES;
    private final int[] queries = new int[SAMPLES * 2];
    private final long[] cpu = new long[SAMPLES], interval = new long[SAMPLES];
    private long submitStart, previousFrame;
    private int timed;
    private boolean timing;

    // Warm up and check the actual palette first. During timing avoid synchronous pose readback.
    @Override
    public boolean startTiming(HumanoidArm side) {
        if (SAMPLES == 0 || !measuring || frames < CHECK || side != (arm ? HumanoidArm.RIGHT : null)) return false;
        if (timed == 0) glGenQueries(queries);
        if (timed >= SAMPLES || timing) throw new IllegalStateException("Unexpected repeated probe draw");
        timing = true;
        glQueryCounter(queries[timed * 2], GL_TIMESTAMP);
        submitStart = System.nanoTime();
        return true;
    }

    private void reportTimes() {
        if (timed != SAMPLES) throw new IllegalStateException("Missing timing samples " + timed);
        long[] gpu = new long[timed];
        for (int i = 0; i < timed; i++) {
            gpu[i] = glGetQueryObjectui64(queries[2*i+1], GL_QUERY_RESULT)
                   - glGetQueryObjectui64(queries[2*i], GL_QUERY_RESULT);
        }
        glDeleteQueries(queries);
        // Discard the first 60 frames after turning off CPU reference checks.
        for (long[] data : new long[][]{gpu, cpu, interval}) java.util.Arrays.sort(data, 60, timed);
        int p50 = 60 + (timed-60)/2, p95 = 60 + (timed-60)*95/100;
        LOGGER.info("YSM_TIMING {} n={} gpuNs={}/{} submitNs={}/{} frameNs={}/{}",
            arm ? "arm" : rear ? "rear" : "body", timed-60, gpu[p50], gpu[p95], cpu[p50], cpu[p95],
            interval[p50], interval[p95]);
        timed = 0;
    }
    private boolean measuring;

    private final String world = "ysm-probe-" + UUID.randomUUID();
    private final long start = System.nanoTime();
    private CompletableFuture<Void> saved;
    private CompletableFuture<Void> reload;
    private CameraType originalView;
    private boolean originalHudHidden;
    private boolean started;
    private final ClientProbeWardrobe wardrobe = ClientProbeWardrobe.open();
    private final String switchTo = System.getProperty("ysm.gpu.probeSkin", "").strip();
    private int originalFov;
    private boolean rear;
    private int switchStage;
    private final boolean testSession = Boolean.getBoolean("ysm.gpu.session");
    private int sessionTicks;
    private boolean sessionDone;
    private CompletableFuture<Void> sessionSent, sessionImage;

    private void preview(Minecraft mc) {
        if (!"marigold_chain".equals(switchTo)) throw new IllegalStateException("Session probe needs marigold_chain");
        if (sessionTicks == 0) PlayerModels.openSelector();
        if (!(mc.screen instanceof SkinSelector screen)) throw new IllegalStateException("Missing skin selector");
        sessionTicks++;
        if (sessionTicks == 12) {
            var server = mc.getSingleplayerServer();
            var id = mc.player.getUUID();
            sessionSent = CompletableFuture.runAsync(() -> {
                var player = server.getPlayerList().getPlayer(id);
                try {
                    // Trusted input of the disposable integrated-server test only. The packet contains pixels only.
                    var source = javax.imageio.ImageIO.read(server.getServerDirectory()
                        .resolve("config/yes_steve_model/custom/marigold_chain/textures/marigold.png").toFile());
                    int[] data = source.getRGB(0, 0, 128, 64, null, 0, 128);
                    for (int i = 0; i < data.length; i++) {
                        int c = data[i];
                        int r = c >> 16 & 255, g = c >> 8 & 255, b = c & 255;
                        if (r > b + 38 && g < 170) data[i] = 0xff000000 | b << 16 | g << 8 | r;
                    }
                    var pixels = new dev.engine_room.flywheel.api.skin.SkinPixels(128, 64, data);
                    var packet = new dev.engine_room.flywheel.api.skin.SkinUpdate(
                        AvatarSkins.ADAPTER, AvatarSkins.ACTIVE, 2, pixels, null);
                    if (!packet.sendTo(player)) throw new IllegalStateException("No session channel");
                    new dev.engine_room.flywheel.api.skin.SkinUpdate(AvatarSkins.ADAPTER, AvatarSkins.ACTIVE,
                        1, null, null).sendTo(player);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            }, server);
        }
        if (sessionSent != null && sessionSent.isDone()) sessionSent.join();
        if (sessionImage != null && sessionImage.isDone()) {
            sessionImage.join();
            if (screen.redraws < 6 || screen.reused < 1 || PlayerModels.sessionRevision() != 2)
                throw new IllegalStateException("Invalid session previews");
            LOGGER.info("YSM_SESSION_PREVIEW_PASS redraws={} reused={} image={}-selector.png", screen.redraws, screen.reused, world);
            screen.onClose();
            sessionDone = true;
        }
    }
    private String initialSkin;
    private boolean arm;
    private boolean finished;
    private int ticks;
    private int frames;
    private int draws;
    private int before;
    private int bones;
    private int solid;
    private int translucent;
    private final String expected = System.getProperty("ysm.gpu.pose", "auto");
    private ByteBuffer readback;
    private boolean[] simulated = new boolean[0];
    private boolean identified;
    private final boolean requirePbr = Boolean.getBoolean("ysm.gpu.requirePbr");
    private int pbrFrames;
    private int computeDraws;
    private int springs;
    private float maxRigidError;
    private float maxSpringDelta;
    private float maxPoseError;
    private float maxLocatorError;
    // Rigid and attachment position limits are in model units. Projected spring directions
    // accumulate float rounding across substeps. Bound the basis separately from the pivot.
    private static final float RIGID_EPS = 1e-4f;
    private static final float SPRING_BASIS_EPS = 5e-4f;
    private final Matrix4f expectedPivot = new Matrix4f();
    private final Matrix4f observedPivot = new Matrix4f();
    private int tip = -1;

    private boolean springSkin() {
        return switchTo.equals("marigold_spring") || switchTo.equals("marigold_chain");
    }

    private void applyAttributes(BoneAttributes input) {
        tip = input.index("TailEnd");
        var attributes = input.values();
        int root = input.index("Tail") * BoneAttributes.SIZE;
        attributes[root + 6] = 1.04f;
        attributes[root + 7] = 0.98f;
        attributes[tip * BoneAttributes.SIZE + 11] = 42;
    }
    private double initialX;
    private boolean moving;

    @SubscribeEvent
    public static void setup(FMLClientSetupEvent event) {
        if (!Boolean.getBoolean("ysm.gpu.probe") || FMLEnvironment.isProduction()) return;
        event.enqueueWork(() -> { new ClientProbe(); });
    }

    private ClientProbeLegacy legacy;

    @Override
    public boolean drawProbeBody(PlayerModels host, BonePalette mode, DrawInputs d, float width, float height) {
        if (requirePbr && measuring && !arm && (switchTo.isEmpty() || switchStage >= 3)) {
            if (!d.pbr() || d.normalTexture() == d.specularTexture() || d.baseTexture() == d.normalTexture()
                || d.baseTexture() == d.specularTexture() || !glIsTexture(d.normalTexture()) || !glIsTexture(d.specularTexture()))
                throw new IllegalStateException("Expected distinct live base, normal and specular textures");
            pbrFrames++;
        }
        if (legacy == null || switchStage < 3 || arm) return false;
        boolean verify = measuring && !startTiming(null);
        float angle = .25f * (float)Math.sin(frames * .1);
        float error = legacy.draw(host, mode, d, width, height, angle, verify);
        if (verify) {
            maxPoseError = Math.max(maxPoseError, error);
            computeDraws++;
        }
        drawn(null, legacy.bones, legacy.vertices, 0);
        return true;
    }

    private ClientProbe() {
        legacy = ClientProbeLegacy.open();
        if (legacy != null && (!switchTo.equals("marigold") || testSession))
            throw new IllegalArgumentException("Use marigold as the probe host with session probing off");
        if (!expected.equals("cpu") && !expected.equals("compute") && !expected.equals("auto"))
            throw new IllegalArgumentException("Expected -PprobePose=auto|cpu|compute");
        PlayerModels.observer = this;
        var bus = NeoForge.EVENT_BUS;
        bus.addListener(ClientTickEvent.Post.class, this::tick);
        bus.addListener(EventPriority.LOWEST, RenderFrameEvent.Pre.class, this::begin);
        bus.addListener(EventPriority.HIGHEST, RenderFrameEvent.Post.class, this::end);
        bus.addListener(GameShuttingDownEvent.class, event -> restore(Minecraft.getInstance()));
    }

    // A left arm or body submission cannot satisfy the right-hand check.
    @Override
    public void drawn(HumanoidArm side, int boneCount, int solidCount, int translucentCount) {
        if (wardrobe != null && side == null && boneCount > 0 && solidCount > 0) wardrobe.bodies++;
        if (!measuring || side != (arm ? HumanoidArm.RIGHT : null)) return;
        if (timing) {
            long end = System.nanoTime();
            glQueryCounter(queries[2*timed+1], GL_TIMESTAMP);
            cpu[timed] = end - submitStart;
            interval[timed] = end - previousFrame;
            previousFrame = end;
            timed++;
            timing = false;
        }
        if (boneCount <= 0 || solidCount + translucentCount <= 0)
            throw new IllegalStateException("Empty YSM probe submission");
        bones = boneCount;
        solid = solidCount;
        translucent = translucentCount;
        draws++;
    }

    /** Dev client only. Synchronizes the real draw palette against an independent CPU reference. */
    @Override
    public void checkPose(int buffer, ByteBuffer reference, PoseRig rig, ByteBuffer cpu) {
        if (readback == null || readback.capacity() < reference.remaining()) {
            readback = ByteBuffer.allocateDirect(reference.remaining()).order(ByteOrder.nativeOrder());
            simulated = new boolean[reference.remaining() / YsmModel.BONE_STRIDE];
        }
        if (!identified) {
            LOGGER.info("YSM pose device={} GL={}", glGetString(GL_RENDERER), glGetString(GL_VERSION));
            identified = true;
        }
        if (expected.equals("compute") && buffer == 0 || expected.equals("cpu") && buffer != 0)
            throw new IllegalStateException("Expected pose backend " + expected + ", palette=" + buffer);
        if (!measuring || arm || !switchTo.isEmpty() && switchStage < 3) return;
        springs = rig.springs();
        ByteBuffer actual = cpu;
        if (buffer != 0) {
            computeDraws++;
            int previous = glGetInteger(GL_COPY_READ_BUFFER);
            try {
                glBindBuffer(GL_COPY_READ_BUFFER, buffer);
                readback.clear().limit(reference.remaining());
                glGetBufferSubData(GL_COPY_READ_BUFFER, 0, readback);
            } finally {
                glBindBuffer(GL_COPY_READ_BUFFER, previous);
            }
            actual = readback;
        }
        var skeleton = rig.skeleton();
        if (springSkin()) {
            if (!PlayerModels.copyLocator(1, 0, expectedPivot)
                || !PlayerModels.copyBonePose("Head", observedPivot, true)
                || !expectedPivot.equals(observedPivot, 1e-5f))
                throw new IllegalStateException("Default head locator mismatch");
        }
        if (switchTo.equals("marigold_chain")) {
            int p = tip * PoseRig.STRIDE;
            if (tip < 0 || actual.getInt(tip * YsmModel.BONE_STRIDE + 124) != 42)
                throw new IllegalStateException("Missing tail locator");
            expectedPivot.set(tip * YsmModel.BONE_STRIDE, actual)
                .translate(skeleton.getFloat(p), skeleton.getFloat(p + 4), skeleton.getFloat(p + 8));
            if (!PlayerModels.copyBonePose("TailEnd", observedPivot, true))
                throw new IllegalStateException("Missing tail pose");
            checkTip();
            if (!PlayerModels.copyLocator(42, 0, observedPivot))
                throw new IllegalStateException("Missing tail attachment");
            checkTip();
        }
        for (int i = 0; i < reference.remaining() / YsmModel.BONE_STRIDE; i++) {
            int offset = i * PoseRig.STRIDE;
            int parent = skeleton.getInt(offset + 12);
            simulated[i] = skeleton.getFloat(offset + 28) > 0 || parent >= 0 && simulated[parent];
            int base = i * YsmModel.BONE_STRIDE;
            for (int k = 0; k < 112; k += 4) {
                if (k >= 64 && k % 16 == 12) continue; // std140 mat3 padding
                float delta = Math.abs(actual.getFloat(base + k) - cpu.getFloat(base + k));
                if (!Float.isFinite(delta) || delta > (simulated[i] ? SPRING_BASIS_EPS : RIGID_EPS))
                    throw new IllegalStateException("GPU and Java disagree for bone " + i + " at " + k + ": " + delta);
                maxPoseError = Math.max(maxPoseError, delta);
                float error = Math.abs(actual.getFloat(base + k) - reference.getFloat(base + k));
                if (!Float.isFinite(error)) throw new IllegalStateException("Invalid pose for bone " + i);
                if (simulated[i]) maxSpringDelta = Math.max(maxSpringDelta, error);
                else maxRigidError = Math.max(maxRigidError, error);
            }
            for (int k = 112; k < 128; k += 4)
                if (actual.getInt(base + k) != reference.getInt(base + k))
                    throw new IllegalStateException("Bone attributes differ for " + i);
        }
        if (maxRigidError > RIGID_EPS) throw new IllegalStateException("Rigid error " + maxRigidError);
    }

    private void checkTip() {
        float positionError = Math.max(Math.abs(expectedPivot.m30() - observedPivot.m30()),
            Math.max(Math.abs(expectedPivot.m31() - observedPivot.m31()), Math.abs(expectedPivot.m32() - observedPivot.m32())));
        if (!(positionError <= RIGID_EPS) || !expectedPivot.equals(observedPivot, SPRING_BASIS_EPS))
            throw new IllegalStateException("Tail attachment mismatch, position error " + positionError
                + ", expected " + expectedPivot + " versus " + observedPivot);
        maxLocatorError = Math.max(maxLocatorError, positionError);
    }

    private String imageName() {
        return world + (arm ? "-arm.png" : rear ? "-rear.png" : ".png");
    }

    private void tick(ClientTickEvent.Post event) {
        if (finished) return;
        var mc = Minecraft.getInstance();
        if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(360)) {
            restore(mc);
            throw new IllegalStateException("YSM GPU probe timed out: sessionTicks=" + sessionTicks + " revision=" + PlayerModels.sessionRevision() + " arm=" + arm + ", frames=" + frames + ", draws=" + draws);
        }
        if (!mc.isGameLoadFinished() || mc.getOverlay() != null) return;
        if (reload != null) {
            if (!reload.isDone()) return;
            reload.join();
            reload = null;
        }
        if (!started && mc.screen instanceof TitleScreen) {
            if (mc.getLevelSource().levelExists(world))
                throw new IllegalStateException("Probe world already exists");
            started = true;
            var difficulty = new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false);
            var settings = new LevelSettings(world, GameType.CREATIVE, difficulty, true, WorldDataConfiguration.DEFAULT);
            mc.createWorldOpenFlows().createFreshLevel(world, settings, new WorldOptions(811L, false, false),
                WorldPresets::createFlatWorldDimensions, mc.screen);
            return;
        }
        if (wardrobe != null && started) {
            finished = wardrobe.tick(mc);
            return;
        }
        if (testSession && rear && !arm && saved != null && saved.isDone() && !sessionDone) {
            preview(mc);
            return;
        }
        if (!started || mc.player == null || mc.screen != null) return;
        var server = mc.getSingleplayerServer();
        if (server == null || !world.equals(server.getWorldData().getLevelName()))
            throw new IllegalStateException("Unexpected world in YSM GPU probe");
        if (saved != null && saved.isDone()) {
            saved.join();
            LOGGER.info("YSM GPU {}: frames={}, draws={}, bones={}, solid={}, translucent={}, image={}",
                arm ? "right arm" : rear ? "rear" : "body", frames, draws, bones, solid, translucent, imageName());
            if (!arm) {
                if (legacy != null) {
                    if (bones != legacy.bones || computeDraws != CHECK) throw new AssertionError("Missing wide body");
                    LOGGER.info("YSM_LEGACY_SSBO_PASS bones={} frames={} maxError={} minSamples={}", bones, computeDraws, maxPoseError, legacy.minSamples);
                    legacy.minSamples = Integer.MAX_VALUE;
                }
                if (expected.equals("compute") && computeDraws != draws - SAMPLES)
                    throw new IllegalStateException("Missing compute poses");
                if (springSkin() && (springs != 3 || maxSpringDelta < 1e-4f))
                    throw new IllegalStateException("Expected three active tail springs");
                if (moving) {
                    double distance = Math.abs(mc.player.getX() - initialX);
                    if (distance < 0.1 || maxSpringDelta < 0.1f)
                        throw new IllegalStateException("Missing lateral motion response " + distance + ", " + maxSpringDelta);
                    LOGGER.info("YSM_MOTION_PASS displacement={} springDelta={}", distance, maxSpringDelta);
                }
                LOGGER.info("YSM_POSE_PASS compute={} cpu={} rigidError={} springs={} springDelta={} poseError={} locator={} pivotError={}",
                    computeDraws, draws - SAMPLES - computeDraws, maxRigidError, springs, maxSpringDelta, maxPoseError, tip >= 0, maxLocatorError);
                computeDraws = 0;
                maxLocatorError = maxPoseError = maxRigidError = maxSpringDelta = 0;
            }
            if (arm) {
                if (testSession && (!sessionDone || PlayerModels.sessionRevision() != 2))
                    throw new IllegalStateException("Session skin lost on reload");
                finished = true;
                restore(mc);
                mc.disconnectWithSavingScreen();
                if (requirePbr) {
                    if (pbrFrames < FRAMES) throw new IllegalStateException("PBR not active throughout body measurement");
                    LOGGER.info("YSM_LOCAL_PBR_PASS bodyFrames={}", pbrFrames);
                }
                LOGGER.info("YSM_GPU_PROBE_PASS bodyFrames={} rightArmFrames={} world={}", FRAMES, frames, world);
                mc.stop();
                return;
            }
            if (!switchTo.isEmpty() && !rear) {
                rear = true;
                saved = null;
                ticks = frames = draws = 0;
                mc.options.setCameraType(CameraType.THIRD_PERSON_BACK);
                return;
            }
            mc.options.fov().set(originalFov);
            reload = mc.reloadResourcePacks();
            arm = true;
            ticks = frames = draws = 0;
            saved = null;
            mc.options.setCameraType(CameraType.FIRST_PERSON);
            // Minecraft suppresses hand rendering when the HUD is hidden.
            mc.options.hideGui = false;
            var id = mc.player.getUUID();
            server.execute(() -> {
                var player = server.getPlayerList().getPlayer(id);
                if (player != null) {
                    player.setMainArm(HumanoidArm.RIGHT);
                    player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                    player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.LANTERN));
                }
            });
            return;
        }
        if (++ticks == 1 && !arm && !rear) {
            originalView = mc.options.getCameraType();
            originalHudHidden = mc.options.hideGui;
            originalFov = mc.options.fov().get();
            if (!switchTo.isEmpty()) mc.options.fov().set(49);
            mc.options.setCameraType(CameraType.THIRD_PERSON_FRONT);
            mc.options.hideGui = true;
            mc.getToastManager().clear();
            var id = mc.player.getUUID();
            server.execute(() -> {
                var player = server.getPlayerList().getPlayer(id);
                if (player != null && switchTo.isEmpty())
                    player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.CARVED_PUMPKIN));
            });
        }
        if (!switchTo.isEmpty() && switchStage < 3 && ticks >= 55 && saved == null) {
            var status = PlayerModels.skinStatus();
            String current = PlayerModels.currentSkin();
            if (status == PlayerModels.SkinStatus.FAILED && switchStage != 1)
                throw new IllegalStateException("Probe skin failed to load");
            if (switchStage == 0 && status == PlayerModels.SkinStatus.READY && !current.isEmpty()) {
                if (switchTo.equals(current)) throw new IllegalStateException("Choose a different probe skin");
                initialSkin = current;
                switchStage = 1;
                PlayerModels.requestSkin("missing-" + world);
            } else if (switchStage == 1 && status == PlayerModels.SkinStatus.FAILED) {
                if (!initialSkin.equals(current)) throw new IllegalStateException("Failed skin replaced current model");
                switchStage = 2;
                PlayerModels.requestSkin("superseded-" + world);
                if (!ClientCommandHandler.runCommand("ysm_skin " + switchTo))
                    throw new IllegalStateException("Local /ysm_skin command was not handled");
            } else if (switchStage == 2 && status == PlayerModels.SkinStatus.READY && switchTo.equals(current)) {
                switchStage = 3;
                if (switchTo.equals("marigold_chain")) {
                    PlayerModels.setPhysicsPoseQueries(true);
                    PlayerModels.setPoseSource(this::applyAttributes);
                }
                frames = draws = 0;
                ticks = 60;
                LOGGER.info("YSM_SKIN_SWITCH_PASS from={} to={} retainedOldOnFailure=true", initialSkin, current);
            }
        }
        if (rear && !arm && springSkin() && ticks == 77) {
            // A small lateral impulse in the disposable world exercises actor displacement and settling.
            moving = true;
            initialX = mc.player.getX();
            mc.player.setDeltaMovement(0.24, mc.player.getDeltaMovement().y, 0);
        }
        mc.player.setYRot(0);
        mc.player.setYHeadRot(0);
        // Show the off-hand block and the arm in profile.
        mc.player.setYBodyRot(arm ? 0 : switchTo.isEmpty() ? -35 : rear ? 28 : -12);
        mc.player.yBodyRotO = mc.player.yBodyRot;
        mc.player.setXRot(0);
    }

    private void begin(RenderFrameEvent.Pre event) {
        if (saved != null || finished) return;
        boolean switching = !switchTo.isEmpty() && switchStage < 3;
        if (switching ? switchStage == 0 : ticks < (arm ? 40 : 80)) return;
        if (!switching && PlayerModels.skinStatus() == PlayerModels.SkinStatus.LOADING) return;
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.screen != null || mc.getOverlay() != null
            || mc.options.getCameraType() != (arm ? CameraType.FIRST_PERSON : rear ? CameraType.THIRD_PERSON_BACK : CameraType.THIRD_PERSON_FRONT)
            || mc.options.hideGui == arm)
            throw new IllegalStateException("Interrupted YSM GPU probe view");
        if (arm && (mc.player.getMainArm() != HumanoidArm.RIGHT || !mc.player.getMainHandItem().isEmpty()))
            throw new IllegalStateException("YSM GPU probe requires an empty right main hand");
        var offhand = mc.player.getOffhandItem();
        boolean itemMatches = arm ? offhand.is(Items.LANTERN)
            : switchTo.isEmpty() ? offhand.is(Items.CARVED_PUMPKIN) : offhand.isEmpty();
        if (!itemMatches) throw new IllegalStateException("Unexpected off-hand item");
        before = draws;
        measuring = true;
    }

    private void end(RenderFrameEvent.Post event) {
        if (wardrobe != null && !finished) wardrobe.frame(Minecraft.getInstance());
        if (testSession && sessionTicks > 40 && !sessionDone && sessionImage == null
                && PlayerModels.sessionRevision() == 2) {
            var mc = Minecraft.getInstance();
            var output = mc.gameDirectory.toPath().resolve(world + "-selector.png");
            var ready = new CompletableFuture<Void>();
            sessionImage = ready;
            Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> {
                try (image) {
                    image.writeToFile(output);
                    ready.complete(null);
                } catch (IOException | RuntimeException failure) {
                    ready.completeExceptionally(failure);
                }
            });
        }
        if (!measuring) return;
        measuring = false;
        int error = GlStateManager._getError();
        if (error != 0) throw new IllegalStateException("YSM frame GL error 0x" + Integer.toHexString(error));
        if (draws == before)
            throw new IllegalStateException("Missing YSM " + (arm ? "right arm" : "body") + " draw at frame " + frames);
        if (!switchTo.isEmpty()) {
            String active = PlayerModels.currentSkin();
            if (switchStage < 3) {
                if (!initialSkin.equals(active) && !switchTo.equals(active))
                    throw new IllegalStateException("Unexpected intermediate skin " + active);
                return;
            }
            if (!switchTo.equals(active)) throw new IllegalStateException("Lost skin selection " + active);
        }
        if (++frames < FRAMES) return;
        if (SAMPLES > 0) reportTimes();

        var write = new CompletableFuture<Void>();
        saved = write;
        var mc = Minecraft.getInstance();
        var output = mc.gameDirectory.toPath().resolve(imageName());
        Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> {
            try (image) {
                image.writeToFile(output);
            } catch (IOException | RuntimeException ex) {
                write.completeExceptionally(ex);
                return;
            }
            write.complete(null);
        });
    }

    private void restore(Minecraft mc) {
        if (legacy != null) {
            legacy.close();
            legacy = null;
        }
        measuring = false;
        if (originalView != null) {
            mc.options.setCameraType(originalView);
            mc.options.hideGui = originalHudHidden;
            mc.options.fov().set(originalFov);
            originalView = null;
        }
    }
}
