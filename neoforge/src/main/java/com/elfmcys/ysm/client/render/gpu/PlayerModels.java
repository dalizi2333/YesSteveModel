package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.logging.LogUtils;
import dev.engine_room.flywheel.backend.engine.TextureBinder;
import dev.engine_room.flywheel.api.asset.RenderAssets;
import dev.engine_room.flywheel.api.skin.ClientSkins;
import dev.engine_room.flywheel.api.skin.ArmSubmission;
import dev.engine_room.flywheel.api.skin.HandTarget;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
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
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.slf4j.Logger;

import static org.lwjgl.opengl.GL33C.*;

/** Client-only avatars. Prepared poses never outlive the world pass that collected them. */
@Mod(value = "ysm_aic", dist = Dist.CLIENT)
public final class PlayerModels {
    public enum SkinStatus { LOADING, READY, FAILED }

    /**
     * Body pose evaluated once before the first body draw per frame, on the render thread.
     * The input is valid only inside evaluate(). Rebind by name when the installation changes.
     */
    @FunctionalInterface
    public interface PoseSource {
        void evaluate(BoneAttributes bones);

        /** Resolve the active condition on the host. Return false while an extra animation holds a bind pose. */
        default boolean physicsActive() { return true; }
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
    // The selected folder and the optional self-session model have different generations.
    private final RenderAssets<String, ModelPack.Body> selected = new RenderAssets<>(Long.MAX_VALUE, ModelPack.Body::close);
    private long modelGeneration;
    final LocalAvatars localAvatars = new LocalAvatars();
    private ModelPack pack;
    private boolean sessionBodyDrawn;
    private boolean openRequested;
    private final AvatarSkins variants = new AvatarSkins();
    private BonePipeline pipeline;

    private final SkinQueue<LocalAvatars.Loaded> skins =
        new SkinQueue<>(Thread::startVirtualThread, LocalAvatars.Loaded::close);
    LocalSelection installed = LocalSelection.VANILLA;
    private int requestTexture;
    // A null session override follows active.txt. An empty override explicitly selects vanilla.
    private String sessionOverride;
    private String requested;
    private boolean notifyPlayer;
    private SkinStatus status = SkinStatus.READY;
    private boolean collecting, worldSubmission;
    private final LocalActors actors = new LocalActors();
    private final PackBodies packBodies = new PackBodies();
    private final Body local = new Body();
    private final ArrayList<Body> pending = new ArrayList<>();
    private Body lastBody;
    private boolean drawingExternalBody;
    private long pass;
    private long frame;
    private boolean levelActive, afterComposite;

    /** Mutable submission inputs are reused by one player only, including the captured arm rotations. */
    static class Body {
        final Matrix4f pose = new Matrix4f();
        final Matrix3f normal = new Matrix3f();
        final Vector3f leftArm = new Vector3f();
        final Vector3f rightArm = new Vector3f();
        long pass;
        int id, light, overlay, tint;
        boolean armPoseReady, crouching, animated;
        HumanoidPose humanoid;
        double tick, posX, posY, posZ;
        float bodyYaw, scale, headYaw, headPitch, walkPhase, walkSpeed;
    }

    public PlayerModels(IEventBus modBus) {
        modBus.addListener(AddClientReloadListenersEvent.class, event -> event.addListener(
            Identifier.fromNamespaceAndPath("ysm", "local_model"),
            (PreparableReloadListener)(state, worker, barrier, game) ->
                CompletableFuture.runAsync(localAvatars::refresh, worker)
                    .thenCompose(barrier::wait).thenRunAsync(this::reload, game)));
        active = this;
        ClientSkins.register(AvatarSkins.ADAPTER, variants);
        var wardrobe = new net.minecraft.client.KeyMapping("key.ysm_aic.wardrobe",
            com.mojang.blaze3d.platform.InputConstants.UNKNOWN.getValue(), net.minecraft.client.KeyMapping.Category.MISC);
        modBus.addListener(net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent.class,
            event -> event.register(wardrobe));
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
            variants.others.trackingChanged();
            while (wardrobe.consumeClick())
                if (Minecraft.getInstance().screen == null) openRequested = true;
            if (!openRequested) return;
            openRequested = false;
            openSelector();
        });
        bus.addListener(RenderFrameEvent.Pre.class, this::updateSkin);
        bus.addListener(EventPriority.LOW, RenderFrameEvent.Pre.class, event -> {
            var mc = Minecraft.getInstance();
            if (mc.screen instanceof SkinSelector screen)
                screen.prepare(pack, variants);
        });
        bus.addListener(RenderLevelStageEvent.AfterOpaqueBlocks.class, this::begin);
        bus.addListener(EventPriority.LOWEST, RenderArmEvent.class, this::arm);
        bus.addListener(RenderLevelStageEvent.AfterOpaqueFeatures.class, event -> {
            worldSubmission = collecting = false;
            lastBody = null;
            if (!afterComposite) draw(event);
        });
        // Iris replaces the main colour during its final pass. AfterLevel runs after that
        // composite but before GameRenderer clears the shared world/hand depth texture.
        bus.addListener(RenderLevelStageEvent.AfterLevel.class, event -> {
            if (afterComposite && !pending.isEmpty()) draw(event);
        });
        bus.addListener(ClientPlayerNetworkEvent.LoggingIn.class, event -> select(null, false));
        bus.addListener(ClientPlayerNetworkEvent.LoggingOut.class, event -> reset());
        bus.addListener(GameShuttingDownEvent.class, event -> reset());
    }

    public static long sessionRevision() { return active.variants.revision(); }

    /** A complete session model is installed. A material-only overlay does not count. */
    public static boolean sessionModelActive() { return active.variants.hasModel(); }

    /** Successful world-body submission in this frame, observable at RenderFrameEvent.Post. */
    public static boolean sessionBodyDrawn() { return active.sessionBodyDrawn; }

    public static long remoteRevision(UUID player) {
        var entry = active.variants.others.visible(player);
        return entry == null ? 0 : entry.update.revision();
    }

    public static boolean remoteModelActive(UUID player) { return remoteModel(player) != null; }

    private static ModelPack remoteModel(UUID player) {
        var entry = active.variants.others.visible(player);
        return entry == null ? null : entry.model;
    }

    /** Client-thread result for an actor after the world submission stage of this frame. */
    public static boolean localActorDrawn(UUID id) {
        return active != null && active.actors.drawn(id, active.frame);
    }

    /** Successful submission of this exact tracked player in the current frame. */
    public static boolean remoteBodyDrawn(UUID player) {
        var entry = active.variants.others.visible(player);
        return entry != null && entry.lastDraw == active.frame;
    }

    /**
     * Browse local actor models with the regular 3D preview. The callback receives an exact
     * local catalog key (empty means restore) and zero-based texture index. This flow never
     * opens a session menu or changes the player's selection. Called on the client thread.
     */
    public static void openActorSelector(Component title, String folder, int texture,
                                         BiConsumer<String, Integer> apply) {
        var mc = Minecraft.getInstance();
        var self = active;
        if (self == null || mc.level == null) return;
        var initial = texture >= 0 && self.localAvatars.folders().contains(folder)
            ? new LocalSelection(folder, texture) : LocalSelection.VANILLA;
        mc.setScreen(new SkinSelector(self, title, initial, apply));
    }

    /**
     * Offer a tracked non-player body during the normal living-entity world submission.
     * The caller keeps its own equipment and labels and skips its body only on true.
     * Optional arm rotations are host-local XYZ radians for the two upper arms.
     * No host render state, entity, matrix or protected model is retained. A missing,
     * stale, unsupported or still loading model leaves the host renderer in control.
     */
    public static boolean submitLocalActor(int id, UUID identity, String folder, int texture,
                                            LivingEntityRenderState state, Matrix4fc hostPose,
                                            boolean seated, Vector3fc leftArm, Vector3fc rightArm, int light, int overlay) {
        return submitLocalActor(id, identity, folder, texture, state, hostPose, seated, leftArm, rightArm, light, overlay, null);
    }

    public static boolean submitLocalActor(int id, UUID identity, String folder, int texture,
                                            LivingEntityRenderState state, Matrix4fc hostPose,
                                            boolean seated, Vector3fc leftArm, Vector3fc rightArm, int light, int overlay,
                                            SubmitNodeCollector collector) {
        var self = active;
        boolean shadow = ShadersModHelper.isRenderingShadowPass();
        if (self == null || !shadow && !self.worldSubmission || state.isInvisible || state.outlineColor != 0
            || shadow && collector == null) return false;
        var level = Minecraft.getInstance().level;
        if (level == null || !(level.getEntity(id) instanceof LivingEntity entity) || entity instanceof Player
            || !entity.getUUID().equals(identity)) return false;
        var entry = self.actors.request(self.localAvatars, id, identity, folder, texture, self.frame);
        if (entry == null) return false;
        long pass = shadow ? ~self.frame : self.pass;
        if (entry.pass == pass) return true;
        entry.pass = pass;
        var model = entry.model;
        entry.pose.set(hostPose).translate(0, 1.501f, 0).scale(-model.width, -model.height, model.width);
        entry.pose.normal(entry.normal);
        entry.tick = level.getGameTime() + (double)state.partialTick;
        entry.posX = state.x;
        entry.posY = state.y;
        entry.posZ = state.z;
        entry.bodyYaw = state.bodyRot;
        entry.scale = state.scale;
        entry.headYaw = (float)Math.toRadians(state.yRot);
        entry.headPitch = (float)Math.toRadians(state.xRot);
        entry.walkPhase = state.walkAnimationPos;
        entry.walkSpeed = seated ? 0 : state.walkAnimationSpeed;
        entry.crouching = !seated && state.hasPose(Pose.CROUCHING);
        entry.light = light;
        entry.overlay = overlay;
        entry.tint = -1;
        if (entry.prepared != self.frame) {
            try {
                boolean arms = leftArm != null && rightArm != null && leftArm.isFinite() && rightArm.isFinite();
                var locals = model.driver.host;
                model.model.locals(locals, entry.headYaw, entry.headPitch, entry.walkPhase, entry.walkSpeed,
                    entry.crouching, arms ? entry.leftArm.set(leftArm) : null, arms ? entry.rightArm.set(rightArm) : null);
                model.model.applyMotions(locals, entry.tick, entry.walkSpeed, entry.crouching, false);
                if (seated) model.model.seat(locals);
                entry.prepared = self.frame;
            } catch (RuntimeException failure) {
                self.actors.disable(entry);
                LOG.warn("Local actor pose failed, restoring host appearance ({})", failure.getClass().getSimpleName());
                return false;
            }
        }
        if (!self.enqueue(entry, model, model.material.name, collector, shadow)) {
            entry.pass = 0;
            return false;
        }
        return true;
    }

    /**
     * Copy the current rigid hand locator relative to the host living-renderer pose.
     * Only valid after submitLocalActor in this world pass. On false, use the host grip.
     */
    public static boolean copyLocalActorHand(UUID id, boolean left, Matrix4f target) {
        var self = active;
        boolean shadow = ShadersModHelper.isRenderingShadowPass();
        return self != null && (shadow || self.worldSubmission)
            && self.actors.hand(id, left, self.frame, shadow ? ~self.frame : self.pass, target);
    }

    public static void openSelector() {
        var mc = Minecraft.getInstance();
        if (mc.level != null) mc.setScreen(new SkinSelector(active));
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
        if (sessionRevision() == 0) active.select(name.strip(), false);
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
        return active.variants.selected && sessionModelActive() ? "@session" : active.installed.folder();
    }

    /** Zero-based local texture set. Vanilla and independent session models have no local texture index. */
    public static int currentTextureIndex() {
        return active.pack == null || active.variants.selected && sessionModelActive() ? -1 : active.installed.texture();
    }

    /** Status of the most recent request. A failed replacement leaves currentSkin unchanged. */
    public static SkinStatus skinStatus() {
        return active.status;
    }

    private static int command(String name) {
        if (sessionRevision() != 0) {
            active.openRequested = true;
            return 0;
        }
        active.select(name.strip(), true);
        return 1;
    }

    private void select(String name, boolean feedback) {
        select(name, 0, feedback);
    }

    private void select(String name, int texture, boolean feedback) {
        requested = name;
        requestTexture = texture;
        notifyPlayer = feedback;
        status = SkinStatus.LOADING;
        if ("".equals(name)) {
            skins.clear();
            return;
        }
        skins.replace(() -> {
            try {
                return localAvatars.prepare(name, texture);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
    }

    private void reload() {
        packBodies.close();
        actors.clear();
        if (Minecraft.getInstance().level != null)
            select(status == SkinStatus.LOADING ? requested : sessionOverride,
                status == SkinStatus.LOADING ? requestTexture : installed.texture(), false);
    }

    private void reset() {
        skins.clear();
        levelActive = worldSubmission = collecting = false;
        pending.clear();
        lastBody = null;
        sessionBodyDrawn = false;
        openRequested = false;
        actors.clear();
        packBodies.close();
        variants.disconnect();
        if (pack != null) pack.close();
        selected.invalidate(false);
        if (pipeline != null) pipeline.close();
        pack = null;
        pipeline = null;
        installed = LocalSelection.VANILLA;
        requestTexture = 0;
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
        boolean ready = mc.level != null && mc.getOverlay() == null;
        variants.others.update(this, ready);
        actors.update(this, frame, ready);
        if (mc.level == null) return;
        if (status == SkinStatus.LOADING) updateLocal(mc);
        if (mc.getOverlay() == null) variants.upload(this);
        if (pack == null && !variants.hasModel() && !variants.others.hasModel() && !actors.loaded() && pipeline != null
                && !(mc.screen instanceof SkinSelector)) {
            packBodies.close();
            pipeline.close();
            pipeline = null;
        }
    }

    BonePipeline previewPipeline() {
        return pipeline;
    }

    /** Transfer the exact already-rendered preview. No second parse, upload or speculative write. */
    void apply(LocalSelection choice, ModelPack preview) {
        skins.clear();
        requested = choice.folder();
        requestTexture = choice.texture();
        notifyPlayer = true;
        installLocal(Minecraft.getInstance(), choice, preview);
        localAvatars.remember(choice).exceptionally(failure -> {
            LOG.warn("YSM could not save the local model selection", failure);
            var client = Minecraft.getInstance();
            client.execute(() -> client.gui.setOverlayMessage(Component.translatable("ysm_aic.selector.write_failed"), false));
            return null;
        });
    }

    ModelPack upload(ModelPack.Prepared prepared) {
        var mode = paletteMode(prepared.session());
        if (prepared.normal() != null) preparePbr();
        return ModelPack.create(selected, Long.toString(++modelGeneration), prepared, mode);
    }

    void preparePbr() {
        pipeline.preparePbr();
    }

    BonePalette paletteMode(boolean session) {
        if (!BonePipeline.supported())
            throw new IllegalStateException("Unsupported rendering backend");
        if (pipeline == null) pipeline = createPipeline(session);
        return pipeline.mode;
    }

    private void updateLocal(Minecraft mc) {
        // Commit a complete body, arms and texture before any view can consume this frame.
        ModelPack replacement = null;
        LocalSelection choice = LocalSelection.VANILLA;
        try {
            if (!"".equals(requested)) {
                if (!skins.ready()) return;
                try (var prepared = skins.take()) {
                    if (prepared != null) {
                        choice = prepared.selection();
                        replacement = upload(prepared.prepared());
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
        installLocal(mc, choice, replacement);
    }

    private void installLocal(Minecraft mc, LocalSelection choice, ModelPack replacement) {
        var previous = pack;
        String name = choice.folder();
        variants.attach(replacement, previous != null && installed.equals(choice));
        pack = replacement;
        installed = choice;
        sessionOverride = requested;
        status = SkinStatus.READY;
        if (previous != null && previous != replacement) previous.close();
        if (pack != null) {
            pack.driver.logInstallation();
            LOG.info("YSM loaded {}: {} bones, {} solid and {} alpha vertices, {} static bytes",
                name, pack.model.boneCount(), pack.mesh.solidCount, pack.mesh.translucentCount, pack.mesh.bytes());
        }
        if (notifyPlayer) mc.gui.setOverlayMessage(Component.literal("YSM: " + (pack == null ? "vanilla" : name)), false);
    }

    private void begin(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        levelActive = worldSubmission = collecting = false;
        pending.clear();
        lastBody = null;
        pass++;
        afterComposite = ShadersModHelper.isShaderPackInUse();
        if (!afterComposite) packBodies.close();
        if (afterComposite && (!ShadersModHelper.IS_IRIS_LOADED || ShadersModHelper.isRenderingShadowPass())
            || RenderSystem.outputColorTextureOverride != null
            || RenderSystem.outputDepthTextureOverride != null) return;
        var target = Minecraft.getInstance().getMainRenderTarget();
        if (!(target.getColorTexture() instanceof GlTexture) || !(target.getDepthTexture() instanceof GlTexture)) return;
        worldSubmission = true;
        variants.others.beforeBodies();
        levelActive = variants.visible() != null;
        collecting = levelActive || variants.others.hasModel();
    }

    public static boolean prepareBody(AvatarRenderState avatar, Matrix4f hostPose, int light, int overlay, int tint,
                                      SubmitNodeCollector collector) {
        var self = active;
        boolean shadow = ShadersModHelper.isRenderingShadowPass();
        if (self == null || !shadow && !self.collecting) return false;
        if (shadow) self.variants.others.beforeBodies();
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || avatar.isInvisible || avatar.isSpectator
            || avatar.outlineColor != 0 || (!avatar.hasPose(Pose.STANDING) && !avatar.hasPose(Pose.CROUCHING))
            || avatar.deathTime > 0 || avatar.isPassenger) return false;

        Body body;
        ModelPack pack;
        if (avatar.id == mc.player.getId()) {
            body = self.local;
            pack = self.variants.visible();
        } else {
            var entry = self.variants.others.resolve(mc.level.getEntity(avatar.id));
            if (entry == null) return false;
            body = entry;
            pack = entry.model;
        }
        long pass = shadow ? ~self.frame : self.pass;
        if (pack == null) return false;
        // A duplicate offer in the same pass must not reintroduce the vanilla body.
        if (body.pass == pass) return true;
        var mode = PalPass.mode(avatar);
        if (mode == PalPass.Mode.FIRST_PERSON) return false;
        body.animated = mode == PalPass.Mode.ANIMATED;
        body.pass = pass;
        body.id = avatar.id;
        // Undo the host's model-space offset and axis inversion. Keep world position, rotation and player scale.
        body.pose.set(hostPose).translate(0, 1.501f, 0).scale(-pack.width, -pack.height, pack.width);
        body.pose.normal(body.normal);
        body.tick = mc.level.getGameTime() + (double)avatar.partialTick;
        body.posX = avatar.x;
        body.posY = avatar.y;
        body.posZ = avatar.z;
        body.bodyYaw = avatar.bodyRot;
        body.scale = avatar.scale;
        body.headYaw = (float)Math.toRadians(avatar.yRot);
        body.headPitch = (float)Math.toRadians(avatar.xRot);
        body.walkPhase = avatar.walkAnimationPos;
        body.walkSpeed = avatar.walkAnimationSpeed;
        body.crouching = avatar.isCrouching;
        body.armPoseReady = false;
        body.light = light;
        body.overlay = overlay;
        body.tint = tint;
        var material = body == self.local ? self.variants.textureName() : pack.material.name;
        if (!self.enqueue(body, pack, material, collector, shadow)) {
            body.pass = 0;
            return false;
        }
        self.lastBody = body;
        return true;
    }

    private boolean enqueue(Body body, ModelPack model, Identifier material, SubmitNodeCollector collector, boolean shadow) {
        if (shadow || afterComposite) {
            if (packBodies.submit(this, body, model, material, collector, shadow)) return true;
            if (shadow) return false;
            ++packBodies.fallback;
        }
        pending.add(body);
        return true;
    }

    boolean current(Body body, ModelPack model) {
        if (body instanceof LocalActors.Entry actor) return actors.owns(actor) && actor.model == model;
        if (body instanceof RemoteAvatars.Entry remote) return variants.others.resolve(remote.player) == remote && remote.model == model;
        return body == local && variants.visible() == model;
    }

    void drew(Body body) {
        if (body instanceof LocalActors.Entry actor) actor.lastDraw = frame;
        else if (body instanceof RemoteAvatars.Entry remote) remote.lastDraw = frame;
        else sessionBodyDrawn = variants.selected && variants.hasModel();
    }

    public record PackStats(long world, long shadows, long transparent, long solved, long fallback, long hands) {}

    public static PackStats packStats() {
        var stats = active == null ? null : active.packBodies;
        return stats == null ? new PackStats(0, 0, 0, 0, 0, 0)
            : new PackStats(stats.world, stats.shadows, stats.transparent, stats.solved, stats.fallback, stats.hands);
    }

    /** Copy the host's final pose before equipment layers consume them. Never retain the shared model. */
    public static void capturePose(AvatarRenderState state, HumanoidModel<?> model) {
        var body = active == null ? null : active.lastBody;
        if (body == null || body.id != state.id) return;
        body.leftArm.set(model.leftArm.xRot, model.leftArm.yRot, model.leftArm.zRot);
        body.rightArm.set(model.rightArm.xRot, model.rightArm.yRot, model.rightArm.zRot);
        if (body.animated) {
            if (body.humanoid == null) body.humanoid = new HumanoidPose();
            body.animated = body.humanoid.capture(model);
        }
        body.armPoseReady = true;
        active.lastBody = null;
    }

    private void draw(RenderLevelStageEvent event) {
        for (int i = 0; i < pending.size(); i++) {
            var body = pending.get(i);
            if (body instanceof LocalActors.Entry actor) {
                if (!actors.owns(actor)) continue;
                drawingExternalBody = true;
                try {
                    if (drawBody(event, actor, actor.model, actor.model.texture)) actor.lastDraw = frame;
                    else actors.disable(actor);
                } catch (RuntimeException failure) {
                    actors.disable(actor);
                    LOG.warn("Local actor draw failed, restoring host appearance", failure);
                } finally {
                    drawingExternalBody = false;
                }
            } else if (body instanceof RemoteAvatars.Entry entry) {
                if (variants.others.resolve(entry.player) != entry) continue;
                drawingExternalBody = true;
                boolean success;
                try {
                    success = drawBody(event, entry, entry.model, entry.model.texture);
                } catch (RuntimeException failed) {
                    success = false;
                } finally {
                    drawingExternalBody = false;
                }
                if (success) entry.lastDraw = frame;
                else variants.others.reject(entry);
            } else if (drawBody(event, body, variants.visible(), variants.texture(variants.selected))) {
                sessionBodyDrawn = variants.selected && variants.hasModel();
            }
        }
        pending.clear();
    }

    private boolean drawBody(RenderLevelStageEvent event, Body body, ModelPack pack, int texture) {
        var mc = Minecraft.getInstance();
        var target = mc.getMainRenderTarget();
        var depth = (GlTexture)target.getDepthTexture();
        var renderer = mc.gameRenderer;
        var fog = event.getLevelRenderState().cameraRenderState.fogData;
        var inputs = new DrawInputs(new Matrix4f(event.getModelViewMatrix()), LEVEL_PROJECTION, body.pose, body.normal,
            LIGHT0, LIGHT1, body.tint, body.light, body.overlay, fog.color, Math.min(fog.environmentalStart, fog.renderDistanceStart),
            Math.min(fog.environmentalEnd, fog.renderDistanceEnd), 1, texture,
            ((GlTexture)renderer.overlayTexture().getTextureView().texture()).glId(),
            ((GlTexture)renderer.levelLightmap().texture()).glId(), depth.glId(), target.width, target.height,
            pack.normalTexture, pack.specularTexture);
        var probe = drawingExternalBody ? null : observer;
        if (probe != null && probe.drawProbeBody(this, pipeline.mode, inputs, pack.width, pack.height)) return false;
        boolean timed = probe != null && probe.startTiming(null);
        solve(body, pack, timed);
        if (!submit(pack.mesh, pack.palette, inputs, pack.driver.palette())) return false;
        if (probe != null) probe.drawn(null, pack.model.boneCount(), pack.mesh.solidCount, pack.mesh.translucentCount);
        return true;
    }

    boolean solve(Body body, ModelPack pack, boolean timed) {
        var driver = pack.driver;
        var left = body.armPoseReady ? body.leftArm : null;
        var right = body.armPoseReady ? body.rightArm : null;
        if (driver.solved(frame)) return false;
        boolean localBody = body == local;
        var pose = body.armPoseReady && body.animated ? body.humanoid : null;
        if (!(body instanceof LocalActors.Entry)) {
            if (pose != null) pack.model.humanoid(driver.host, pose);
            else pack.model.locals(driver.host, body.headYaw, body.headPitch, body.walkPhase, body.walkSpeed, body.crouching, left, right);
            pack.model.applyMotions(driver.host, body.tick, body.walkSpeed, body.crouching, false);
        }
        driver.solve(frame, body.tick, body.posX, body.posY, body.posZ, body.bodyYaw, body.scale * pack.width, body.scale * pack.height,
            localBody ? poseSource : null, localBody && physicalQueries, pack.palette, localBody && !timed ? observer : null, pose);
        return true;
    }

    boolean currentArm(ModelPack model, Identifier material) {
        return variants.visible() == model && variants.textureName().equals(material);
    }

    private void arm(RenderArmEvent event) {
        var mc = Minecraft.getInstance();
        if (!levelActive || event.getPlayer() != mc.player) return;
        var scope = ArmSubmission.matching(event.getPoseStack(), event.getArm());
        if (scope != null && !scope.enabled()) return;
        var pack = variants.visible();
        if (pack == null) return;
        boolean left = event.getArm() == HumanoidArm.LEFT;
        var part = left ? pack.leftArm : pack.rightArm;
        if (part == null) return;

        // Keep the host's equip/swing transform and YSM's authored arm spacing. Only replace this one arm.
        var transform = new Matrix4f(event.getPoseStack().last().pose())
            .translate(left ? 0.25f : -0.25f, 1.8f, 0).scale(-1, -1, 1)
            .translate(part.pivotX(), part.pivotY(), part.pivotZ());
        if (afterComposite) {
            if (packBodies.arm(this, pack, part, variants.textureName(), event.getSubmitNodeCollector(), transform, event.getPackedLight())) {
                if (scope != null) scope.acknowledge();
                event.setCanceled(true);
            }
            return;
        }
        var hand = HandTarget.capture(mc.getMainRenderTarget());
        if (hand == null) return;
        if (observer != null) observer.startTiming(event.getArm());
        var target = mc.getMainRenderTarget();
        var renderer = mc.gameRenderer;
        var inputs = new DrawInputs(new Matrix4f(RenderSystem.getModelViewMatrix()), HAND_PROJECTION, transform,
            transform.normal(new Matrix3f()), LIGHT0, LIGHT1, -1, event.getPackedLight(), OverlayTexture.NO_OVERLAY,
            new Vector4f(), 100, 101, 0, variants.texture(variants.selected),
            ((GlTexture)renderer.overlayTexture().getTextureView().texture()).glId(),
            ((GlTexture)renderer.levelLightmap().texture()).glId(),
            ((GlTexture)hand.depth().texture()).glId(), hand.width(), hand.height(), pack.normalTexture, pack.specularTexture);
        if (!submit(part.mesh(), part.palette(), inputs, 0)) return;
        if (scope != null) scope.acknowledge();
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
            if (drawingExternalBody) return false;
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
