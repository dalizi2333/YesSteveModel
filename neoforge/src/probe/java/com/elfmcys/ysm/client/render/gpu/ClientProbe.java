package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlStateManager;
import java.io.IOException;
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
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Opt-in development client. Only counts completed submissions inside measured render frames. */
@EventBusSubscriber(modid = "ysm", value = Dist.CLIENT)
public final class ClientProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("YSM GPU probe");
    private static final int FRAMES = 60;
    private boolean measuring;

    private final String world = "ysm-probe-" + UUID.randomUUID();
    private final long start = System.nanoTime();
    private CompletableFuture<Void> saved;
    private CompletableFuture<Void> reload;
    private CameraType originalView;
    private boolean originalHudHidden;
    private boolean started;
    private boolean arm;
    private boolean finished;
    private int ticks;
    private int frames;
    private int draws;
    private int before;
    private int bones;
    private int solid;
    private int translucent;

    @SubscribeEvent
    public static void setup(FMLClientSetupEvent event) {
        if (!Boolean.getBoolean("ysm.gpu.probe") || FMLEnvironment.isProduction()) return;
        event.enqueueWork(() -> { new ClientProbe(); });
    }

    private ClientProbe() {
        PlayerModels.observer = this::recordDraw;
        var bus = NeoForge.EVENT_BUS;
        bus.addListener(ClientTickEvent.Post.class, this::tick);
        bus.addListener(EventPriority.LOWEST, RenderFrameEvent.Pre.class, this::begin);
        bus.addListener(EventPriority.HIGHEST, RenderFrameEvent.Post.class, this::end);
        bus.addListener(GameShuttingDownEvent.class, event -> restore(Minecraft.getInstance()));
    }

    // A left arm or body submission cannot satisfy the right-hand check.
    private void recordDraw(HumanoidArm side, int boneCount, int solidCount, int translucentCount) {
        if (!measuring || side != (arm ? HumanoidArm.RIGHT : null)) return;
        if (boneCount <= 0 || solidCount + translucentCount <= 0)
            throw new IllegalStateException("Empty YSM probe submission");
        bones = boneCount;
        solid = solidCount;
        translucent = translucentCount;
        draws++;
    }

    private String imageName() {
        return world + (arm ? "-arm.png" : ".png");
    }

    private void tick(ClientTickEvent.Post event) {
        if (finished) return;
        var mc = Minecraft.getInstance();
        if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(90)) {
            restore(mc);
            throw new IllegalStateException("YSM GPU probe timed out: arm=" + arm + ", frames=" + frames + ", draws=" + draws);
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
        if (!started || mc.player == null || mc.screen != null) return;
        var server = mc.getSingleplayerServer();
        if (server == null || !world.equals(server.getWorldData().getLevelName()))
            throw new IllegalStateException("Unexpected world in YSM GPU probe");
        if (saved != null && saved.isDone()) {
            saved.join();
            LOGGER.info("YSM GPU {}: frames={}, draws={}, bones={}, solid={}, translucent={}, image={}",
                arm ? "right arm" : "body", frames, draws, bones, solid, translucent, imageName());
            if (arm) {
                finished = true;
                restore(mc);
                mc.disconnectWithSavingScreen();
                LOGGER.info("YSM_GPU_PROBE_PASS bodyFrames={} rightArmFrames={} world={}", FRAMES, frames, world);
                mc.stop();
                return;
            }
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
        if (++ticks == 1 && !arm) {
            originalView = mc.options.getCameraType();
            originalHudHidden = mc.options.hideGui;
            mc.options.setCameraType(CameraType.THIRD_PERSON_FRONT);
            mc.options.hideGui = true;
            mc.getToastManager().clear();
            var id = mc.player.getUUID();
            server.execute(() -> {
                var player = server.getPlayerList().getPlayer(id);
                if (player != null)
                    player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.CARVED_PUMPKIN));
            });
        }
        mc.player.setYRot(0);
        mc.player.setYHeadRot(0);
        // Show the off-hand block and the arm in profile.
        mc.player.setYBodyRot(arm ? 0 : -35);
        mc.player.yBodyRotO = mc.player.yBodyRot;
        mc.player.setXRot(0);
    }

    private void begin(RenderFrameEvent.Pre event) {
        if (ticks < (arm ? 40 : 80) || saved != null || finished) return;
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.screen != null || mc.getOverlay() != null
            || mc.options.getCameraType() != (arm ? CameraType.FIRST_PERSON : CameraType.THIRD_PERSON_FRONT)
            || mc.options.hideGui == arm)
            throw new IllegalStateException("Interrupted YSM GPU probe view");
        if (arm && (mc.player.getMainArm() != HumanoidArm.RIGHT || !mc.player.getMainHandItem().isEmpty()))
            throw new IllegalStateException("YSM GPU probe requires an empty right main hand");
        if (!mc.player.getOffhandItem().is(arm ? Items.LANTERN : Items.CARVED_PUMPKIN))
            throw new IllegalStateException("Missing off-hand item");
        before = draws;
        measuring = true;
    }

    private void end(RenderFrameEvent.Post event) {
        if (!measuring) return;
        measuring = false;
        int error = GlStateManager._getError();
        if (error != 0) throw new IllegalStateException("YSM frame GL error 0x" + Integer.toHexString(error));
        if (draws == before)
            throw new IllegalStateException("Missing YSM " + (arm ? "right arm" : "body") + " draw at frame " + frames);
        if (++frames < FRAMES) return;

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
        measuring = false;
        if (originalView != null) {
            mc.options.setCameraType(originalView);
            mc.options.hideGui = originalHudHidden;
            originalView = null;
        }
    }
}
