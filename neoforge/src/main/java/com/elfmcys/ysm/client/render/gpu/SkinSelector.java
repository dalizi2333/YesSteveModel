package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import dev.engine_room.flywheel.api.skin.AppearanceList;
import dev.engine_room.flywheel.api.skin.AppearanceMenu;
import dev.engine_room.flywheel.api.skin.AppearanceMenu.Status;
import dev.engine_room.flywheel.api.skin.ClientAppearance;
import dev.engine_room.flywheel.api.skin.PreviewSurface;
import dev.engine_room.flywheel.api.skin.PreviewTimeline;
import dev.engine_room.flywheel.backend.engine.TextureBinder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.MouseButtonEvent;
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

/** Local browsing never installs a model. Each visible preview owns an independent clock, pose and target. */
final class SkinSelector extends Screen {
    private final PlayerModels owner;
    private final LocalSelection initial;
    private final BiConsumer<String, Integer> actor;
    private final int count;
    private final ClientAppearance dialog;
    private final Button[] choices = new Button[2];
    private final Card[] cards = new Card[2];
    private final boolean[] hover = new boolean[2];
    private final float[] yaw = new float[2];
    private final SkinQueue<Preview> loads = new SkinQueue<>(Thread::startVirtualThread, Preview::close);
    private AppearanceList list;
    private Button localTab, serverTab, previous, next;
    private List<String> textures = List.of();
    private LocalSelection choice;
    private ModelPack template, sessionTemplate, preview;
    private AvatarSkins variants;
    private AppearanceMenu.Reply menu;
    private boolean server, loading, failed, clearing;
    private long revision, generation = -1;
    private int x, top, bottom, listWidth, w, h, cardY, serverIndex, dragging = -1;
    int redraws;
    int reused;

    private record Preview(List<String> textures, ModelPack.Prepared data) implements AutoCloseable {
        @Override public void close() { if (data != null) data.close(); }
    }

    SkinSelector(PlayerModels owner) {
        this(owner, label("title"), owner.installed, null);
    }

    SkinSelector(PlayerModels owner, Component title, LocalSelection initial, BiConsumer<String, Integer> actor) {
        super(title);
        this.owner = owner;
        this.actor = actor;
        this.count = actor == null ? 2 : 1;
        choice = this.initial = initial;
        dialog = actor != null ? null : ClientAppearance.open(AvatarSkins.ADAPTER, AvatarSkins.ACTIVE, AvatarSkins.ACTIVE, AppearanceMenu.SELF);
    }

    private static Component label(String id) { return Component.translatable("ysm_aic.selector." + id); }

    private Button button(Component text, int left, int y, int width, Runnable click) {
        return addRenderableWidget(Button.builder(text, b -> click.run()).bounds(left, y, width, 18).build());
    }

    @Override
    protected void init() {
        int span = Math.min(width - 20, 562);
        top = Math.max(7, (height - 330) / 2);
        bottom = height - top;
        x = (width - span) / 2;
        listWidth = Math.clamp(span / 3, 102, 158);
        w = actor == null ? (span - listWidth - 22) / 2 : span - listWidth - 13;
        cardY = top + 42;
        h = bottom - cardY - 48;
        int half = (listWidth - 3) / 2;
        localTab = button(label("local"), x, top + 24, actor == null ? half : listWidth, () -> tab(false));
        serverTab = button(label("server"), x + listWidth - half, top + 24, half, () -> tab(true));
        list = new AppearanceList(font, x, top + 48, listWidth, bottom - top - 48, label("search"),
            this::addRenderableWidget, this::pick);
        previous = button(Component.literal("<"), left(0), bottom - 43, 18, () -> texture(-1));
        next = button(Component.literal(">"), left(0) + w - 18, bottom - 43, 18, () -> texture(1));
        choices[0] = button(label("apply"), left(0), bottom - 18, w, this::apply);
        choices[1] = button(label("wear"), left(1), bottom - 18, w, this::wear);
        choices[0].active = choices[1].active = false;
        if (actor != null) choices[1].visible = serverTab.visible = false;
        button(Component.translatable("gui.done"), x + span - 60, top, 60, this::onClose);
        populate();
    }

    private int left(int card) { return x + listWidth + 13 + card * (w + 9); }

    private void tab(boolean remote) {
        if (clearing) return;
        server = remote;
        if (remote && menu != null && (menu.status() == Status.STALE || menu.status() == Status.UNAVAILABLE))
            dialog.refresh();
        populate();
    }

    private void populate() {
        var labels = new ArrayList<String>();
        if (server) {
            if (menu != null) labels.addAll(menu.labels());
            list.entries(labels, serverIndex - 1);
        } else {
            labels.add(label("vanilla").getString());
            for (String name : owner.localAvatars.folders())
                labels.add(name.equals("@example") ? label("example").getString() : name.replace("§", ""));
            list.entries(labels, currentIndex());
        }
        localTab.active = server;
        serverTab.active = actor == null && (!server || menu != null && menu.status() != Status.READY);
    }

    private int currentIndex() {
        return choice.folder().isEmpty() ? 0 : owner.localAvatars.folders().indexOf(choice.folder()) + 1;
    }

    private void pick(int index) {
        if (clearing) return;
        if (server) {
            serverIndex = index + 1;
            list.selected(index);
            return;
        }
        var folders = owner.localAvatars.folders();
        if (index > folders.size()) return;
        LocalSelection picked = index == 0 ? LocalSelection.VANILLA : new LocalSelection(folders.get(index - 1), 0);
        var current = actor == null ? owner.installed : initial;
        if (picked.folder().equals(current.folder())) picked = current;
        browse(picked);
    }

    private void texture(int direction) {
        if (textures.size() > 1)
            browse(new LocalSelection(choice.folder(), Math.floorMod(choice.texture() + direction, textures.size())));
    }

    private void browse(LocalSelection requested) {
        releaseLocal();
        choice = requested;
        if (!server) list.selected(currentIndex());
        failed = false;
        textures = List.of();
        yaw[0] = 0;
        if (choice.folder().isEmpty()) return;
        boolean reuse = template != null && choice.equals(owner.installed);
        loading = true;
        var catalog = owner.localAvatars;
        loads.replace(() -> {
            try {
                var names = catalog.textures(requested.folder());
                return new Preview(names, reuse ? null : catalog.prepare(requested));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private void receiveLocal() {
        if (!loading || !loads.ready()) return;
        loading = false;
        try (var data = loads.take()) {
            textures = data.textures();
            if (data.data() != null) preview = owner.upload(data.data());
        } catch (RuntimeException invalid) {
            failed = true;
            com.mojang.logging.LogUtils.getLogger().warn("Cannot preview local YSM folder", invalid);
        }
    }

    private void apply() {
        if (!choices[0].active || clearing) return;
        if (actor != null) {
            actor.accept(choice.folder(), choice.texture());
            onClose();
            return;
        }
        if (dialog.menu() != menu) return;
        if (menu != null && menu.status() == Status.READY) {
            clearing = true;
            dialog.choose(AppearanceMenu.CLEAR);
        } else commit();
    }

    private void commit() {
        var model = localModel();
        if (model == null && !choice.folder().isEmpty()) return;
        owner.apply(choice, model);
        preview = null; // ownership passed to the player
        onClose();
    }

    private void wear() {
        if (menu == null) return;
        if (menu.status() == Status.STALE || menu.status() == Status.UNAVAILABLE) {
            dialog.refresh();
        } else if (server && serverIndex > 0 && serverIndex <= menu.labels().size()) {
            dialog.choose(serverIndex);
        } else tab(true);
    }

    private ModelPack localModel() {
        return preview != null ? preview : choice.equals(owner.installed) ? template : null;
    }

    private void controls() {
        var latest = dialog == null ? null : dialog.menu();
        if (latest != menu) {
            menu = latest;
            if (latest != null) {
                serverIndex = menu.selected() != 0 ? menu.selected() : menu.labels().isEmpty() ? 0 : 1;
                if (clearing) {
                    clearing = false;
                    if (latest.status() == Status.READY && latest.selected() == 0) {
                        commit();
                        return;
                    }
                }
            }
            if (server) populate();
        }
        boolean locked = menu != null && menu.status() == Status.LOCKED;
        boolean offline = menu != null && menu.status() == Status.UNAVAILABLE;
        boolean ready = menu != null && menu.status() == Status.READY;
        boolean retry = offline || menu != null && menu.status() == Status.STALE;
        previous.active = next.active = textures.size() > 1 && !loading && !clearing;
        choices[0].active = !loading && !failed && !clearing && (actor != null || ready || offline && variants.revision() == 0)
            && (choice.folder().isEmpty() || localModel() != null);
        choices[1].active = !clearing && (retry || ready && !menu.labels().isEmpty() && (!server || serverIndex != menu.selected()));
        choices[1].setMessage(label(locked ? "forced" : retry ? "refresh" : server ? "wear" : "server"));
        choices[0].setMessage(label(choice.folder().isEmpty() ? "restore" : "apply"));
    }

    void prepare(ModelPack local, AvatarSkins skins) {
        var session = actor == null ? skins.session() : null;
        variants = skins;
        if (actor == null && (revision != skins.revision() || sessionTemplate != session)) {
            boolean revoked = revision != 0 && skins.revision() == 0;
            releaseCard(1);
            sessionTemplate = session;
            revision = skins.revision();
            if (revoked && !clearing && local == null && choice.folder().isEmpty()) {
                onClose();
                return;
            }
            if (revoked && !clearing) dialog.refresh();
        }
        if (generation != owner.localAvatars.revision() || local != template) {
            generation = owner.localAvatars.revision();
            template = local;
            browse(choice);
            populate();
        }
        if (Minecraft.getInstance().getOverlay() != null) return;
        receiveLocal();
        controls();
        if (Minecraft.getInstance().screen != this) return;
        long now = System.nanoTime();
        try {
            for (int i = 0; i < count; i++) {
                var pack = i == 0 ? localModel() : session;
                if (pack == null) continue;
                if (cards[i] == null) cards[i] = new Card(pack);
                var card = cards[i];
                var sample = card.clock.advance(now, hover[i], choices[i].isFocused());
                if (sample == null) { reused++; continue; }
                card.rotation = yaw[i];
                card.render(pack, i == 1 ? skins.texture(true) : pack.texture, owner.previewPipeline(), sample, i == 1);
                redraws++;
            }
        } catch (RuntimeException failure) {
            if (!skins.hasModel()) com.mojang.logging.LogUtils.getLogger().error("YSM preview unavailable", failure);
            onClose();
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double dx, double dy) {
        return list.scroll(mouseX, mouseY, dy) || super.mouseScrolled(mouseX, mouseY, dx, dy);
    }

    private int cardAt(double mx, double my) {
        if (my >= cardY && my < cardY + h)
            for (int i = 0; i < count; i++) if (mx >= left(i) && mx < left(i) + w) return i;
        return -1;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean twice) {
        if (event.button() == 0) {
            dragging = cardAt(event.x(), event.y());
            if (dragging >= 0) {
                if (twice) yaw[dragging] = 0;
                return true;
            }
        }
        return super.mouseClicked(event, twice);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (event.button() != 0 || dragging < 0) return super.mouseDragged(event, dx, dy);
        yaw[dragging] = (yaw[dragging] + (float)dx * 2) % 360;
        return true;
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        dragging = -1;
        return super.mouseReleased(event);
    }

    private String sessionName() {
        if (menu == null) return label("waiting").getString();
        if (menu.status() == Status.LOCKED) return label("forced").getString();
        if (menu.status() == Status.STALE) return label("stale").getString();
        if (menu.status() == Status.UNAVAILABLE) return label("offline").getString();
        if (serverIndex > 0 && serverIndex <= menu.labels().size())
            return (serverIndex == menu.selected() ? "" : "→ ") + menu.labels().get(serverIndex - 1).replace('_', ' ');
        return label("empty").getString();
    }

    private String modelName() {
        if (choice.folder().isEmpty()) return label("vanilla").getString();
        return choice.folder().equals("@example") ? label("example").getString() : choice.folder().replace("§", "");
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
        gui.fillGradient(0, 0, width, height, 0xf0121924, 0xf0090e17);
        int right = left(count - 1) + w;
        gui.fill(x, top + 3, x + 3, top + 15, 0xffffb65e);
        gui.text(font, title, x + 9, top + 5, 0xffffd397, false);
        gui.fill(x, top + 20, right, top + 21, 0xff445269);
        list.draw(gui);
        for (int i = 0; i < count; i++) {
            int pos = left(i);
            hover[i] = cardAt(mouseX, mouseY) == i || choices[i].isHovered();
            var card = cards[i];
            boolean selected = actor != null ? choice.equals(initial) : variants != null && (i == 1 ? variants.selected :
                !variants.selected && choice.equals(owner.installed));
            int accent = i == 0 ? 0xffffbb6d : 0xff86d6cf;
            int cx = pos + w / 2;
            String name = i == 0 ? modelName() : label("session").getString();
            gui.centeredText(font, AppearanceList.clip(font, name, w - 8), cx, cardY - 13, accent);
            gui.fill(pos, cardY, pos + w, cardY + h, i == 0 ? 0xff362d35 : 0xff253247);
            if (card != null) {
                int bw = Math.min(w, h * 4 / 5), bh = bw * 5 / 4;
                card.surface.blit(gui, cx - bw / 2, cardY + (h - bh) / 2, bw, bh);
            } else {
                String hint = i == 1 ? "session_hint" : failed ? "failed" : loading ? "loading" : "vanilla";
                gui.centeredText(font, AppearanceList.clip(font, label(hint).getString(), w - 5),
                    cx, cardY + h / 2 - 4, 0xffbac7d9);
            }
            gui.outline(pos - 1, cardY - 1, w + 2, h + 2, selected ? accent : hover[i] ? 0xffbdc9df : 0xff445269);
            if (selected) gui.fill(pos, cardY, pos + Math.min(22, w), cardY + 2, accent);
            String text = i == 1 ? sessionName() : textures.size() > choice.texture()
                ? textures.get(choice.texture()) : "–";
            gui.centeredText(font, AppearanceList.clip(font, text, w - (i == 1 ? 6 : 40)), cx,
                bottom - 38, 0xffdee6ee);
        }
        super.extractRenderState(gui, mouseX, mouseY, partialTick);
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void removed() {
        if (dialog != null) dialog.close();
        menu = null;
        releaseLocal();
        releaseCard(1);
        template = sessionTemplate = null;
        variants = null;
        super.removed();
    }

    private void releaseLocal() {
        loads.clear();
        loading = false;
        releaseCard(0);
        if (preview != null) preview.close();
        preview = null;
    }

    private void releaseCard(int i) {
        if (cards[i] != null) cards[i].close();
        cards[i] = null;
    }

    private static final class Card implements AutoCloseable {
        private static final Vector3f LIGHT_A = new Vector3f(0.2f, 1, -0.7f).normalize();
        private static final Vector3f LIGHT_B = new Vector3f(-0.2f, 1, 0.7f).normalize();
        float rotation;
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
            float yaw = rotation + (session ? -1 : 1) * (17 + 58 * ease - 13 * s.hover() + 4 * (float)Math.sin(phase * 1.8));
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
