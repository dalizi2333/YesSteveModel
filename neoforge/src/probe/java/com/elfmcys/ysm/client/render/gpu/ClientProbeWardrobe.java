package com.elfmcys.ysm.client.render.gpu;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.ClientCommandHandler;

/** Two launches, real screen widgets. Only use with a disposable game directory and a local two-texture fixture. */
final class ClientProbeWardrobe {
    private final String folder;
    private final boolean resume = Boolean.getBoolean("ysm.gpu.resume");
    private int step, wait, startingFrames, selectorFrames;
    private CompletableFuture<Void> screenshot;
    int bodies;

    static ClientProbeWardrobe open() {
        String folder = System.getProperty("ysm.gpu.wardrobe", "").strip();
        return folder.isEmpty() ? null : new ClientProbeWardrobe(folder);
    }

    private ClientProbeWardrobe(String folder) { this.folder = folder; }

    boolean tick(Minecraft mc) {
        if (mc.player == null || mc.getSingleplayerServer() == null || mc.getOverlay() != null) return false;
        if (step == 0) {
            if (mc.screen != null || PlayerModels.skinStatus() == PlayerModels.SkinStatus.LOADING) return false;
            if (PlayerModels.skinStatus() == PlayerModels.SkinStatus.FAILED) throw new AssertionError("Initial model failed");
            if (resume != folder.equals(PlayerModels.currentSkin()) || PlayerModels.currentTextureIndex() != (resume ? 1 : -1))
                throw new AssertionError("Wrong initial model or texture index");
            mc.options.setCameraType(CameraType.THIRD_PERSON_FRONT);
            if (++wait < 32 || resume && bodies < 4) return false;
            if (!ClientCommandHandler.runCommand("ysm_skins")) throw new AssertionError("Missing wardrobe command");
            advance();
        } else if (step < 5) {
            if (!(mc.screen instanceof SkinSelector screen)) return false;
            if (++wait > 450) throw new AssertionError("Stalled wardrobe step " + step);
            if (step == 1) {
                if (wait < 10) return false;
                if (resume) {
                    if (screen.redraws < 4) return false;
                    if (click(screen, label("vanilla"), false)) advance();
                    else if (!click(screen, "<", false)) throw new AssertionError("Cannot page back to vanilla");
                } else {
                    var box = screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                        .findFirst().orElseThrow();
                    box.setValue(folder);
                    if (click(screen, folder, false)) {
                        startingFrames = screen.redraws;
                        advance();
                    }
                }
            } else if (step == 2) {
                if (resume) {
                    if (click(screen, label("restore"), false)) step = 5;
                } else if (screen.redraws > startingFrames + 4 && click(screen, ">", true)) {
                    if (!PlayerModels.currentSkin().isEmpty()) throw new AssertionError("Browsing installed a model");
                    startingFrames = screen.redraws;
                    advance();
                }
            } else if (step == 3) {
                if (wait > 24 && screen.redraws > startingFrames + 6 && screen.reused > 0) advance();
            } else if (screenshot != null && screenshot.isDone()) {
                screenshot.join();
                if (click(screen, label("apply"), false)) advance();
            }
        } else {
            if (mc.screen != null || ++wait < 24 || !resume && bodies < 4) return false;
            if ((resume ? !PlayerModels.currentSkin().isEmpty() : !folder.equals(PlayerModels.currentSkin()))
                    || PlayerModels.currentTextureIndex() != (resume ? -1 : 1)) throw new AssertionError("Wrong applied choice");
            try {
                var saved = LocalSelection.read(mc.gameDirectory.toPath().resolve("config/yes_steve_model"));
                if (!saved.equals(resume ? LocalSelection.VANILLA : new LocalSelection(folder, 1))) return false;
            } catch (IOException invalid) {
                throw new IllegalStateException(invalid);
            }
            LogUtils.getLogger().info("YSM_WARDROBE_PASS resume={} bodyDraws={} previewFrames={} storedTexture={}",
                resume, bodies, selectorFrames, PlayerModels.currentTextureIndex());
            mc.stop();
            return true;
        }
        return false;
    }

    private static String label(String id) {
        return Component.translatable("ysm_aic.selector." + id).getString();
    }

    private static boolean click(SkinSelector screen, String text, boolean rightmost) {
        var hit = screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
            .filter(b -> b.visible && b.active && b.getMessage().getString().equals(text))
            .max(Comparator.comparingInt(b -> rightmost ? b.getX() : -b.getX())).orElse(null);
        if (hit == null) return false;
        var event = new MouseButtonEvent(hit.getX() + hit.getWidth() / 2.0, hit.getY() + 7, new MouseButtonInfo(0, 0));
        if (!screen.mouseClicked(event, false)) throw new AssertionError("Button missed");
        screen.mouseReleased(event);
        return true;
    }

    private void advance() {
        step++;
        wait = 0;
    }

    void frame(Minecraft mc) {
        if (!(mc.screen instanceof SkinSelector screen)) return;
        selectorFrames = screen.redraws;
        if (step != 4 || screenshot != null) return;
        screenshot = new CompletableFuture<>();
        var path = mc.gameDirectory.toPath().resolve("local-wardrobe.png");
        Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> {
            try (image) {
                image.writeToFile(path);
                screenshot.complete(null);
            } catch (IOException | RuntimeException e) {
                screenshot.completeExceptionally(e);
            }
        });
    }
}
