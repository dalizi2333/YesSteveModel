package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import dev.engine_room.flywheel.api.skin.PreviewSurface;
import dev.engine_room.flywheel.api.skin.PreviewTimeline;
import dev.engine_room.flywheel.backend.engine.TextureBinder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.network.chat.Component;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import static org.lwjgl.opengl.GL33C.*;

/** Local and session previews. Each visible card owns a clock, pose and target. */
final class SkinSelector extends Screen {
    private static final int TOP = 29;
    private final Button[] choices = new Button[2];
    private final Card[] cards = new Card[2];
    private final boolean[] hover = new boolean[2];
    private ModelPack template;
    private AvatarSkins variants;
    private long revision;
    private int w, h;
    int redraws;
    int reused;

    SkinSelector() { super(Component.literal("YSM   /   SKINS")); }

    @Override
    protected void init() {
        h = Math.min(height - 72, 238);
        w = Math.min(width / 2 - 18, h * 4 / 5);
        for (int i = 0; i < 2; i++) {
            boolean session = i == 1;
            choices[i] = addRenderableWidget(Button.builder(Component.literal(session ? "Session" : "Local"), button -> {
                if (variants != null && (!session || variants.revision() != 0)) variants.selected = session;
                onClose();
            }).bounds(left(i), TOP + h + 5, w, 20).build());
        }
    }

    private int left(int i) { return width / 2 + (i == 0 ? -w - 5 : 5); }

    void prepare(ModelPack local, AvatarSkins skins, BonePipeline pipeline) {
        var session = skins.session();
        if ((local == null && session == null) || pipeline == null) { onClose(); return; }
        if (local != template) {
            release();
            template = local;
        }
        variants = skins;
        if (revision != skins.revision()) {
            if (cards[1] != null) cards[1].close();
            cards[1] = null;
            revision = skins.revision();
        }
        choices[1].active = revision > 0;
        // Invalidate any revoked preview even while an overlay blocks new draws.
        if (Minecraft.getInstance().getOverlay() != null) return;
        long now = System.nanoTime();
        try {
            for (int i = 0; i < 2; i++) {
                var pack = i == 0 ? local : session;
                if (pack == null) continue;
                if (cards[i] == null) cards[i] = new Card(pack);
                var card = cards[i];
                var sample = card.clock.advance(now, hover[i], choices[i].isFocused());
                if (sample == null) { reused++; continue; }
                card.render(pack, skins.texture(i == 1), pipeline, sample, i == 1);
                redraws++;
            }
        } catch (RuntimeException failure) {
            if (!skins.hasModel()) com.mojang.logging.LogUtils.getLogger().error("YSM preview unavailable", failure);
            onClose();
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
        gui.fill(0, 0, width, height, 0xe610141d);
        gui.centeredText(font, title, width / 2, 11, 0xffffdda0);
        for (int i = 0; i < 2; i++) {
            int x = left(i);
            hover[i] = mouseX >= x && mouseX < x + w && mouseY >= TOP && mouseY < TOP + h
                    || choices[i].isHovered();
            var card = cards[i];
            if (card != null) card.surface.blit(gui, x, TOP, w, h);
            else gui.centeredText(font, i == 0 ? "Vanilla" : "No session skin", x + w / 2, TOP + h / 2, 0xffb9c1cc);
            boolean selected = variants != null && variants.selected == (i == 1);
            gui.outline(x - 1, TOP - 1, w + 2, h + 2, selected ? 0xffffb65e : hover[i] ? 0xffbdc9df : 0xff445269);
        }
        super.extractRenderState(gui, mouseX, mouseY, partialTick);
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void removed() { release(); super.removed(); }

    private void release() {
        for (int i = 0; i < cards.length; i++) {
            if (cards[i] != null) cards[i].close();
            cards[i] = null;
        }
        template = null;
    }

    private static final class Card implements AutoCloseable {
        private static final Vector3f LIGHT_A = new Vector3f(0.2f, 1, -0.7f).normalize();
        private static final Vector3f LIGHT_B = new Vector3f(-0.2f, 1, 0.7f).normalize();
        final PreviewTimeline clock = new PreviewTimeline();
        final PreviewSurface surface;
        final PoseDriver driver;
        final ByteBuffer palette;

        Card(ModelPack pack) {
            palette = ByteBuffer.allocateDirect(pack.palette.capacity()).order(ByteOrder.nativeOrder());
            driver = new PoseDriver(pack.driver.rig, pack.model, pack.driver.mode, pack.driver.session);
            try {
                surface = new PreviewSurface(256, 320);
            } catch (RuntimeException | Error failure) {
                driver.close();
                throw failure;
            }
        }

        void render(ModelPack pack, int texture, BonePipeline pipeline, PreviewTimeline.Sample s, boolean session) {
            float phase = (float)s.seconds();
            float ease = 1 - s.entrance();
            float yaw = (session ? -1 : 1) * (17 + 58 * ease - 13 * s.hover() + 4 * (float)Math.sin(phase * 1.8));
            float zoom = 1 + 0.055f * s.focus() - ease * 0.23f;
            float bob = 0.014f * (float)Math.sin(phase * 3) - 0.11f * ease;
            float look = 0.11f * (float)Math.sin(phase * 2.5) - s.hover() * 0.18f;
            pack.model.locals(driver.host, look, -s.focus() * 0.13f, phase * 3, 0.06f + 0.3f * ease, false, null, null);
            pack.model.applyMotions(driver.host, phase * 20, 0, false, true);
            driver.solve(s.step(), phase * 20, 0, 0, 0, yaw, pack.width, pack.height, null, false, palette, null);
            var target = surface.begin(session ? 0xff253247 : 0xff362d35);
            var projection = new Matrix4f().setOrtho(-1.1f, 1.1f, -1.375f, 1.375f, -8, 8);
            var pose = new Matrix4f().translate(0, -1.12f + bob, 0).rotateY((float)Math.toRadians(180 + yaw))
                    .scale(zoom * pack.width, zoom * pack.height, zoom * pack.width);
            var renderer = Minecraft.getInstance().gameRenderer;
            var inputs = new DrawInputs(new Matrix4f(), projection, pose, pose.normal(new Matrix3f()),
                    LIGHT_A, LIGHT_B, -1, 0xf000f0, OverlayTexture.NO_OVERLAY, new Vector4f(), 100, 101, 0, texture,
                    ((GlTexture)renderer.overlayTexture().getTextureView().texture()).glId(),
                    ((GlTexture)renderer.levelLightmap().texture()).glId(),
                    ((GlTexture)target.getDepthTexture()).glId(), target.width, target.height,
                    pack.normalTexture, pack.specularTexture);
            int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            try {
                TextureBinder.bindRenderTarget(target);
                pipeline.draw(pack.mesh, palette, inputs, driver.palette());
            } finally {
                GlStateManager._glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                GlStateManager._glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            }
        }

        @Override public void close() { driver.close(); surface.close(); }
    }
}
