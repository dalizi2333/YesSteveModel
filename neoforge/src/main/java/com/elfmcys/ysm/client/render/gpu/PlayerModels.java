package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import dev.engine_room.flywheel.backend.engine.TextureBinder;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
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
import net.neoforged.neoforge.client.event.RenderArmEvent;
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
    private static final Logger LOG = LogUtils.getLogger();
    /** Render-thread diagnostics. An absent arm identifies a full-body submission. */
    interface DrawObserver {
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
    private BonePipeline pipeline;
    private boolean reload = true;
    private boolean collecting;
    private boolean pending;
    private boolean armPoseReady;
    private final Vector3f leftArm = new Vector3f();
    private final Vector3f rightArm = new Vector3f();
    private float headYaw, headPitch, walkPhase, walkSpeed;
    private boolean crouching;
    private int light;
    private int overlay;
    private int tint;
    private boolean levelActive;

    public PlayerModels(IEventBus modBus) {
        modBus.addListener(AddClientReloadListenersEvent.class, event -> event.addListener(
            Identifier.fromNamespaceAndPath("ysm", "local_model"),
            (ResourceManagerReloadListener)manager -> reset()));
        active = this;
        var bus = NeoForge.EVENT_BUS;
        bus.addListener(RenderLevelStageEvent.AfterOpaqueBlocks.class, this::begin);
        bus.addListener(EventPriority.LOWEST, RenderArmEvent.class, this::arm);
        bus.addListener(RenderLevelStageEvent.AfterOpaqueFeatures.class, this::draw);
        bus.addListener(ClientPlayerNetworkEvent.LoggingOut.class, event -> reset());
        bus.addListener(GameShuttingDownEvent.class, event -> reset());
    }

    public static void captureProjection(Matrix4f projection) {
        LEVEL_PROJECTION.set(projection);
    }

    public static void captureHandProjection(Projection projection) {
        projection.getMatrix(HAND_PROJECTION);
    }

    private void reset() {
        levelActive = collecting = pending = false;
        if (pack != null) pack.close();
        if (pipeline != null) pipeline.close();
        pack = null;
        pipeline = null;
        reload = true;
    }

    private void load() {
        reload = false;
        try {
            Path local = FMLPaths.CONFIGDIR.get().resolve("yes_steve_model");
            Path selection = local.resolve("active.txt");
            if (!Files.isRegularFile(selection)) return;
            if (Files.size(selection) > 1024) throw new IOException("Model selection is too long");
            String name = Files.readString(selection).strip();
            if (name.isEmpty() || !BonePipeline.supported()) return;
            pipeline = new BonePipeline();
            pack = ModelPack.load(local.resolve("custom"), name);
            LOG.info("YSM loaded {}: {} bones, {} solid and {} alpha vertices, {} static bytes",
                name, pack.model.boneCount(), pack.mesh.solidCount, pack.mesh.translucentCount, pack.mesh.bytes());
        } catch (IOException | RuntimeException failure) {
            reset();
            reload = false;
            LOG.error("Cannot load local YSM model, keeping the vanilla player until reload", failure);
        }
    }

    private void begin(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        levelActive = collecting = pending = false;
        if (ShadersModHelper.isShaderPackInUse() || RenderSystem.outputColorTextureOverride != null
            || RenderSystem.outputDepthTextureOverride != null) return;
        var target = Minecraft.getInstance().getMainRenderTarget();
        if (!(target.getColorTexture() instanceof GlTexture) || !(target.getDepthTexture() instanceof GlTexture)) return;
        if (reload) load();
        levelActive = collecting = pack != null;
    }

    public static boolean prepareBody(AvatarRenderState avatar, Matrix4f hostPose, int light, int overlay, int tint) {
        var self = active;
        if (self == null || !self.collecting || self.pending) return false;
        var mc = Minecraft.getInstance();
        if (mc.player == null || avatar.id != mc.player.getId() || avatar.isInvisible || avatar.isSpectator
            || avatar.outlineColor != 0 || (!avatar.hasPose(Pose.STANDING) && !avatar.hasPose(Pose.CROUCHING))
            || avatar.deathTime > 0 || avatar.isPassenger) return false;

        var pack = self.pack;
        // Undo the host's model-space offset and axis inversion. Keep world position, rotation and player scale.
        self.pose.set(hostPose).translate(0, 1.501f, 0).scale(-pack.width, -pack.height, pack.width);
        self.pose.normal(self.normal);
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
        pack.model.pose(pack.palette, headYaw, headPitch, walkPhase, walkSpeed, crouching,
            armPoseReady ? leftArm : null, armPoseReady ? rightArm : null);
        var mc = Minecraft.getInstance();
        var target = mc.getMainRenderTarget();
        var depth = (GlTexture)target.getDepthTexture();
        var renderer = mc.gameRenderer;
        var fog = event.getLevelRenderState().cameraRenderState.fogData;
        var inputs = new DrawInputs(new Matrix4f(event.getModelViewMatrix()), LEVEL_PROJECTION, pose, normal,
            LIGHT0, LIGHT1, tint, light, overlay, fog.color, Math.min(fog.environmentalStart, fog.renderDistanceStart),
            Math.min(fog.environmentalEnd, fog.renderDistanceEnd), 1, pack.texture,
            ((GlTexture)renderer.overlayTexture().getTextureView().texture()).glId(),
            ((GlTexture)renderer.levelLightmap().texture()).glId(), depth.glId(), target.width, target.height);
        if (!submit(pack.mesh, pack.palette, inputs)) return;
        if (observer != null) observer.drawn(null, pack.model.boneCount(), pack.mesh.solidCount, pack.mesh.translucentCount);
    }

    private void arm(RenderArmEvent event) {
        var mc = Minecraft.getInstance();
        if (!levelActive || event.getPlayer() != mc.player || RenderSystem.outputColorTextureOverride != null
            || RenderSystem.outputDepthTextureOverride != null) return;
        boolean left = event.getArm() == HumanoidArm.LEFT;
        var part = left ? pack.leftArm : pack.rightArm;
        if (part == null) return;

        // Keep the host's equip/swing transform and YSM's authored arm spacing. Only replace this one arm.
        var transform = new Matrix4f(event.getPoseStack().last().pose())
            .translate(left ? 0.25f : -0.25f, 1.8f, 0).scale(-1, -1, 1)
            .translate(part.pivotX(), part.pivotY(), part.pivotZ());
        var target = mc.getMainRenderTarget();
        var renderer = mc.gameRenderer;
        var inputs = new DrawInputs(new Matrix4f(RenderSystem.getModelViewMatrix()), HAND_PROJECTION, transform,
            transform.normal(new Matrix3f()), LIGHT0, LIGHT1, -1, event.getPackedLight(), OverlayTexture.NO_OVERLAY,
            new Vector4f(), 100, 101, 0, pack.texture,
            ((GlTexture)renderer.overlayTexture().getTextureView().texture()).glId(),
            ((GlTexture)renderer.levelLightmap().texture()).glId(),
            ((GlTexture)target.getDepthTexture()).glId(), target.width, target.height);
        if (!submit(part.mesh(), part.palette(), inputs)) return;
        event.setCanceled(true);
        if (observer != null) observer.drawn(event.getArm(), part.bones(), part.mesh().solidCount, part.mesh().translucentCount);
    }

    private boolean submit(StaticMesh mesh, ByteBuffer bones, DrawInputs inputs) {
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int previousRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        try {
            TextureBinder.bindRenderTarget(Minecraft.getInstance().getMainRenderTarget());
            pipeline.draw(mesh, bones, inputs);
            return true;
        } catch (IllegalStateException | IllegalArgumentException failure) {
            // A body may already have been suppressed. Do not replay a partially drawn pass.
            reset();
            reload = false;
            LOG.error("YSM GPU pass failed, keeping the vanilla player until reload", failure);
            return false;
        } finally {
            GlStateManager._glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
            GlStateManager._glBindFramebuffer(GL_READ_FRAMEBUFFER, previousRead);
        }
    }
}
