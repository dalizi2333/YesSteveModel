package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.logging.LogUtils;
import dev.engine_room.flywheel.backend.engine.TextureBinder;
import dev.engine_room.flywheel.api.skin.ClientSkins;
import dev.engine_room.flywheel.api.skin.HandTarget;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.Pose;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.AddClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RenderArmEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.Logger;

import static org.lwjgl.opengl.GL33C.*;

/** Client-only local avatar. Prepared poses live from entity submission until the opaque feature pass ends. */
@Mod(value = "ysm", dist = Dist.CLIENT)
public final class PlayerModels {
    public enum SkinStatus { LOADING, READY, FAILED }

    /**
     * Body pose evaluated once before the first body draw per frame, on the render thread.
     * The input is valid only inside evaluate(). Rebind by name when the installation changes.
     */
    @FunctionalInterface
    public interface PoseSource {
        void evaluate(BoneAttributes bones);
    }

    private PoseSource poseSource;
    private boolean physicalQueries;

    private static final Logger LOG = LogUtils.getLogger();
    /** Render-thread diagnostics. An absent arm identifies a full-body submission. */
    interface DrawObserver {
        default boolean drawProbeBody(PlayerModels host, BonePalette mode, DrawInputs inputs, float width, float height) { return false; }
        default boolean startTiming(HumanoidArm side) { return false; }
        void checkPose(int gpuPalette, ByteBuffer reference, PoseRig rig, ByteBuffer cpu);
        void drawn(HumanoidArm arm, int bones, int solid, int translucent);
    }
    static DrawObserver observer;
    private static final Matrix4f LEVEL_PROJECTION = new Matrix4f();
    private static final Vector3f LIGHT0 = new Vector3f(0.2f, 1, -0.7f).normalize();
    private static final Vector3f LIGHT1 = new Vector3f(-0.2f, 1, 0.7f).normalize();
    private static final Matrix4f HAND_PROJECTION = new Matrix4f();
    private static PlayerModels active;
    private final Matrix4f pose = new Matrix4f();
    private final Matrix3f normal = new Matrix3f();
    private ModelPack pack;
    private boolean sessionBodyDrawn;
    private boolean openRequested;
    private final AvatarSkins variants = new AvatarSkins();
    private BonePipeline pipeline;

    private final SkinQueue<ModelPack.Prepared> skins =
        new SkinQueue<>(Thread::startVirtualThread, ModelPack.Prepared::close);
    private String installed = "";
    // A null session override follows active.txt. An empty override explicitly selects vanilla.
    private String sessionOverride;
    private String requested;
    private boolean notifyPlayer;
    private SkinStatus status = SkinStatus.READY;
    private boolean collecting;
    private boolean pending;
    private boolean armPoseReady;
    private final Vector3f leftArm = new Vector3f();
    private final Vector3f rightArm = new Vector3f();
    private long frame;
    private double tick, posX, posY, posZ;
    private float bodyYaw, scale;
    private float headYaw, headPitch, walkPhase, walkSpeed;
    private boolean crouching;
    private int light;
    private int overlay;
    private int tint;
    private boolean levelActive;

    public PlayerModels(IEventBus modBus) {
        modBus.addListener(AddClientReloadListenersEvent.class, event -> event.addListener(
            Identifier.fromNamespaceAndPath("ysm", "local_model"),
            (ResourceManagerReloadListener)manager -> reload()));
        active = this;
        ClientSkins.register(AvatarSkins.ADAPTER, variants);
        var bus = NeoForge.EVENT_BUS;
        bus.addListener(RegisterClientCommandsEvent.class, event -> event.getDispatcher().register(
            Commands.literal("ysm_skin")
                .executes(context -> command(""))
                .then(Commands.argument("folder", StringArgumentType.greedyString())
                    .executes(context -> command(StringArgumentType.getString(context, "folder"))))));
        bus.addListener(RegisterClientCommandsEvent.class, event -> event.getDispatcher().register(
            Commands.literal("ysm_skins").executes(context -> {
                openRequested = true;
                return 1;
            })));
        bus.addListener(net.neoforged.neoforge.client.event.ClientTickEvent.Post.class, event -> {
            if (!openRequested) return;
            openRequested = false;
            openSelector();
        });
        bus.addListener(RenderFrameEvent.Pre.class, this::updateSkin);
        bus.addListener(EventPriority.LOW, RenderFrameEvent.Pre.class, event -> {
            var mc = Minecraft.getInstance();
            if (mc.screen instanceof SkinSelector screen)
                screen.prepare(pack, variants, pipeline);
        });
        bus.addListener(RenderLevelStageEvent.AfterOpaqueBlocks.class, this::begin);
        bus.addListener(EventPriority.LOWEST, RenderArmEvent.class, this::arm);
        bus.addListener(RenderLevelStageEvent.AfterOpaqueFeatures.class, this::draw);
        bus.addListener(ClientPlayerNetworkEvent.LoggingIn.class, event -> select(null, false));
        bus.addListener(ClientPlayerNetworkEvent.LoggingOut.class, event -> reset());
        bus.addListener(GameShuttingDownEvent.class, event -> reset());
    }

    public static long sessionRevision() { return active.variants.revision(); }

    /** A complete session model is installed. A material-only overlay does not count. */
    public static boolean sessionModelActive() { return active.variants.hasModel(); }

    /** Successful world-body submission in this frame, observable at RenderFrameEvent.Post. */
    public static boolean sessionBodyDrawn() { return active.sessionBodyDrawn; }

    public static void openSelector() {
        var mc = Minecraft.getInstance();
        if ((active.pack != null || sessionModelActive()) && mc.level != null) mc.setScreen(new SkinSelector());
    }

    public static void captureProjection(Matrix4f projection) {
        LEVEL_PROJECTION.set(projection);
    }

    public static void captureHandProjection(Projection projection) {
        projection.getMatrix(HAND_PROJECTION);
    }

    /** Selects a local folder for this session. Blank restores vanilla. Call on the Minecraft thread. */
    public static void requestSkin(String name) {
        if (!Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Expected the client thread");
        active.select(name.strip(), false);
    }

    /** Supply evaluated local transforms for the current session. Null restores the built-in pose. */
    public static void setPoseSource(PoseSource source) {
        if (!Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Expected the client thread");
        active.poseSource = source;
    }

    /**
     * Keep a Java history for attachments on simulated bones when using compute. Enabling this
     * starts both histories from the same rest pose. Leave off for ordinary rigid attachments.
     */
    public static void setPhysicsPoseQueries(boolean enabled) {
        if (!Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Expected the client thread");
        active.physicalQueries = enabled;
    }

    private static PoseDriver lastPose() {
        if (!Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Expected the client thread");
        if (active == null || active.variants.visible() == null) return null;
        var driver = active.variants.visible().driver;
        return driver.solved(active.frame) ? driver : null;
    }

    /** Copy a visible bone after the body pass this frame, in model space. No GPU readback. */
    public static boolean copyBonePose(String name, Matrix4f target, boolean atPivot) {
        var driver = lastPose();
        return driver != null && driver.snapshot.copy(driver.attributes.index(name), target, atPivot);
    }

    /** Copy a visible locator at its pivot. Occurrences start at zero in baked traversal order. */
    public static boolean copyLocator(int id, int occurrence, Matrix4f target) {
        var driver = lastPose();
        return driver != null && driver.snapshot.locator(id, occurrence, target);
    }

    /** The visible local folder, @session for an in-memory model, or an empty string for vanilla. */
    public static String currentSkin() {
        return active.variants.selected && sessionModelActive() ? "@session" : active.installed;
    }

    /** Status of the most recent request. A failed replacement leaves currentSkin unchanged. */
    public static SkinStatus skinStatus() {
        return active.status;
    }

    private static int command(String name) {
        active.select(name.strip(), true);
        return 1;
    }

    private void select(String name, boolean feedback) {
        requested = name;
        notifyPlayer = feedback;
        status = SkinStatus.LOADING;
        if ("".equals(name)) {
            skins.clear();
            return;
        }
        var local = FMLPaths.CONFIGDIR.get().resolve("yes_steve_model");
        skins.replace(() -> {
            try {
                return ModelPack.prepare(local, name);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
    }

    private void reload() {
        if (Minecraft.getInstance().level != null)
            select(status == SkinStatus.LOADING ? requested : sessionOverride, false);
    }

    private void reset() {
        skins.clear();
        levelActive = collecting = pending = false;
        sessionBodyDrawn = false;
        openRequested = false;
        variants.disconnect();
        if (pack != null) pack.close();
        if (pipeline != null) pipeline.close();
        pack = null;
        pipeline = null;
        installed = "";
        sessionOverride = requested = null;
        poseSource = null;
        physicalQueries = false;
        status = SkinStatus.READY;
    }

    private static BonePipeline createPipeline(boolean session) {
        var mode = BonePalette.current();
        try {
            return new BonePipeline(mode);
        } catch (RuntimeException failure) {
            if (mode != BonePalette.SSBO) throw failure;
            if (!session) LOG.warn("Vertex SSBO initialization failed, falling back to a 128-bone UBO", failure);
            return new BonePipeline(BonePalette.UBO);
        }
    }

    private void updateSkin(RenderFrameEvent.Pre event) {
        frame++;
        sessionBodyDrawn = false;
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        if (status == SkinStatus.LOADING) updateLocal(mc);
        if (mc.getOverlay() == null) variants.upload(this);
        if (pack == null && !variants.hasModel() && pipeline != null) {
            pipeline.close();
            pipeline = null;
        }
    }

    ModelPack upload(ModelPack.Prepared prepared) {
        if (!BonePipeline.supported() || ShadersModHelper.isShaderPackInUse())
            throw new IllegalStateException("Unsupported rendering backend or external shader pack");
        if (pipeline == null) pipeline = createPipeline(prepared.session());
        return new ModelPack(prepared, pipeline.mode);
    }

    private void updateLocal(Minecraft mc) {
        // Commit a complete body, arms and texture before any view can consume this frame.
        ModelPack replacement = null;
        String name = "";
        try {
            if (!"".equals(requested)) {
                if (!skins.ready()) return;
                try (var prepared = skins.take()) {
                    if (prepared != null) {
                        name = prepared.name();
                        replacement = upload(prepared);
                    }
                }
            }
        } catch (RuntimeException failure) {
            if (replacement != null) replacement.close();
            status = SkinStatus.FAILED;
            LOG.error("Cannot replace the local YSM model. Keeping the previous skin", failure);
            if (notifyPlayer) mc.gui.setOverlayMessage(Component.literal("YSM: skin load failed"), false);
            return;
        }
        var previous = pack;
        variants.attach(replacement, previous != null && installed.equals(name));
        pack = replacement;
        installed = name;
        sessionOverride = requested;
        status = SkinStatus.READY;
        if (previous != null) previous.close();
        if (pack != null) {
            LOG.info("YSM loaded {}: {} bones, {} solid and {} alpha vertices, {} static bytes",
                name, pack.model.boneCount(), pack.mesh.solidCount, pack.mesh.translucentCount, pack.mesh.bytes());
        }
        if (notifyPlayer) mc.gui.setOverlayMessage(Component.literal("YSM: " + (pack == null ? "vanilla" : name)), false);
    }

    private void begin(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        levelActive = collecting = pending = false;
        if (ShadersModHelper.isShaderPackInUse() || RenderSystem.outputColorTextureOverride != null
            || RenderSystem.outputDepthTextureOverride != null) return;
        var target = Minecraft.getInstance().getMainRenderTarget();
        if (!(target.getColorTexture() instanceof GlTexture) || !(target.getDepthTexture() instanceof GlTexture)) return;
        levelActive = collecting = variants.visible() != null;
    }

    public static boolean prepareBody(AvatarRenderState avatar, Matrix4f hostPose, int light, int overlay, int tint) {
        var self = active;
        if (self == null || !self.collecting || self.pending) return false;
        var mc = Minecraft.getInstance();
        if (mc.player == null || avatar.id != mc.player.getId() || avatar.isInvisible || avatar.isSpectator
            || avatar.outlineColor != 0 || (!avatar.hasPose(Pose.STANDING) && !avatar.hasPose(Pose.CROUCHING))
            || avatar.deathTime > 0 || avatar.isPassenger) return false;

        var pack = self.variants.visible();
        // Undo the host's model-space offset and axis inversion. Keep world position, rotation and player scale.
        self.pose.set(hostPose).translate(0, 1.501f, 0).scale(-pack.width, -pack.height, pack.width);
        self.pose.normal(self.normal);
        self.tick = mc.level.getGameTime() + (double)avatar.partialTick;
        self.posX = avatar.x;
        self.posY = avatar.y;
        self.posZ = avatar.z;
        self.bodyYaw = avatar.bodyRot;
        self.scale = avatar.scale;
        self.headYaw = (float)Math.toRadians(avatar.yRot);
        self.headPitch = (float)Math.toRadians(avatar.xRot);
        self.walkPhase = avatar.walkAnimationPos;
        self.walkSpeed = avatar.walkAnimationSpeed;
        self.crouching = avatar.isCrouching;
        self.armPoseReady = false;
        self.light = light;
        self.overlay = overlay;
        self.tint = tint;
        self.pending = true;
        return true;
    }

    /** Copy the host's angles before equipment layers consume them. Never retain the shared model. */
    public static void captureArms(AvatarRenderState state, HumanoidModel<?> model) {
        var self = active;
        if (self == null || !self.pending || self.armPoseReady) return;
        var player = Minecraft.getInstance().player;
        if (player == null || state.id != player.getId()) return;
        self.leftArm.set(model.leftArm.xRot, model.leftArm.yRot, model.leftArm.zRot);
        self.rightArm.set(model.rightArm.xRot, model.rightArm.yRot, model.rightArm.zRot);
        self.armPoseReady = true;
    }

    private void draw(RenderLevelStageEvent.AfterOpaqueFeatures event) {
        collecting = false;
        if (!pending) return;
        pending = false;
        var pack = variants.visible();
        var mc = Minecraft.getInstance();
        var target = mc.getMainRenderTarget();
        var depth = (GlTexture)target.getDepthTexture();
        var renderer = mc.gameRenderer;
        var fog = event.getLevelRenderState().cameraRenderState.fogData;
        var inputs = new DrawInputs(new Matrix4f(event.getModelViewMatrix()), LEVEL_PROJECTION, pose, normal,
            LIGHT0, LIGHT1, tint, light, overlay, fog.color, Math.min(fog.environmentalStart, fog.renderDistanceStart),
            Math.min(fog.environmentalEnd, fog.renderDistanceEnd), 1, variants.texture(variants.selected),
            ((GlTexture)renderer.overlayTexture().getTextureView().texture()).glId(),
            ((GlTexture)renderer.levelLightmap().texture()).glId(), depth.glId(), target.width, target.height);
        if (observer != null && observer.drawProbeBody(this, pipeline.mode, inputs, pack.width, pack.height)) return;
        var driver = pack.driver;
        var left = armPoseReady ? leftArm : null;
        var right = armPoseReady ? rightArm : null;
        boolean timed = observer != null && observer.startTiming(null);
        if (!driver.solved(frame)) {
            pack.model.locals(driver.host, headYaw, headPitch, walkPhase, walkSpeed, crouching, left, right);
            driver.solve(frame, tick, posX, posY, posZ, bodyYaw, scale * pack.width, scale * pack.height,
                poseSource, physicalQueries, pack.palette, timed ? null : observer);
        }
        int gpuPalette = driver.palette();
        if (!submit(pack.mesh, pack.palette, inputs, gpuPalette)) return;
        sessionBodyDrawn = variants.selected && variants.hasModel();
        if (observer != null) observer.drawn(null, pack.model.boneCount(), pack.mesh.solidCount, pack.mesh.translucentCount);
    }

    private void arm(RenderArmEvent event) {
        var mc = Minecraft.getInstance();
        if (!levelActive || event.getPlayer() != mc.player) return;
        var hand = HandTarget.capture(mc.getMainRenderTarget());
        if (hand == null) return;
        var pack = variants.visible();
        boolean left = event.getArm() == HumanoidArm.LEFT;
        var part = left ? pack.leftArm : pack.rightArm;
        if (part == null) return;

        if (observer != null) observer.startTiming(event.getArm());
        // Keep the host's equip/swing transform and YSM's authored arm spacing. Only replace this one arm.
        var transform = new Matrix4f(event.getPoseStack().last().pose())
            .translate(left ? 0.25f : -0.25f, 1.8f, 0).scale(-1, -1, 1)
            .translate(part.pivotX(), part.pivotY(), part.pivotZ());
        var target = mc.getMainRenderTarget();
        var renderer = mc.gameRenderer;
        var inputs = new DrawInputs(new Matrix4f(RenderSystem.getModelViewMatrix()), HAND_PROJECTION, transform,
            transform.normal(new Matrix3f()), LIGHT0, LIGHT1, -1, event.getPackedLight(), OverlayTexture.NO_OVERLAY,
            new Vector4f(), 100, 101, 0, variants.texture(variants.selected),
            ((GlTexture)renderer.overlayTexture().getTextureView().texture()).glId(),
            ((GlTexture)renderer.levelLightmap().texture()).glId(),
            ((GlTexture)hand.depth().texture()).glId(), hand.width(), hand.height());
        if (!submit(part.mesh(), part.palette(), inputs, 0)) return;
        event.setCanceled(true);
        if (observer != null) observer.drawn(event.getArm(), part.bones(), part.mesh().solidCount, part.mesh().translucentCount);
    }

    boolean submit(StaticMesh mesh, ByteBuffer bones, DrawInputs inputs, int gpuPalette) {
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int previousRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        try {
            TextureBinder.bindRenderTarget(Minecraft.getInstance().getMainRenderTarget());
            pipeline.draw(mesh, bones, inputs, gpuPalette);
            return true;
        } catch (IllegalStateException | IllegalArgumentException failure) {
            // A body may already have been suppressed. Do not replay a partially drawn pass.
            boolean session = variants.hasModel() && variants.selected;
            reset();
            status = SkinStatus.FAILED;
            if (!session) LOG.error("YSM GPU pass failed, keeping the vanilla player until reload", failure);
            return false;
        } finally {
            GlStateManager._glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
            GlStateManager._glBindFramebuffer(GL_READ_FRAMEBUFFER, previousRead);
        }
    }
}
