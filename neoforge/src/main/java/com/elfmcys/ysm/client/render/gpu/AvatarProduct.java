package com.elfmcys.ysm.client.render.gpu;

import com.elfmcys.ysm.model.VisualConstraints;
import com.mojang.blaze3d.platform.NativeImage;
import dev.engine_room.flywheel.api.database.PackSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.lwjgl.system.MemoryUtil;

/** Local render product only. No manifest, scripts, texture paths, player identity or live solver state. */
final class AvatarProduct {
    static final String FORMAT = "ysm-avatar-2-" + ByteOrder.nativeOrder();
    private static final int MAGIC = 0x59415032;

    private AvatarProduct() {}

    static byte[] encode(ModelPack.Prepared local) throws IOException {
        if (local.session() || (local.normal() == null) != (local.specular() == null))
            throw new IOException("Expected a local folder asset");
        NativeImage image = local.image();
        int width = image.getWidth(), height = image.getHeight();
        var bytes = new LimitedOutput();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC);
            out.writeInt(width);
            out.writeInt(height);
            writeBytes(out, pixels(image));
            out.writeBoolean(local.normal() != null);
            if (local.normal() != null) {
                writeBytes(out, pixels(local.normal()));
                writeBytes(out, pixels(local.specular()));
            }
            writeGeometry(out, local.geometry());
        }
        return bytes.toByteArray();
    }

    static ModelPack.Prepared decode(String name, byte[] bytes) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != MAGIC) throw new IOException("Invalid local avatar product");
        int w = in.readInt(), h = in.readInt();
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096 || w * h * 4 > in.available())
            throw new IOException("Invalid cached texture size");
        var image = new NativeImage(w, h, false);
        NativeImage normal = null, specular = null;
        try {
            var pixels = pixels(image);
            readBytes(in, pixels);
            byte[] coverage = null;
            if (w <= 256 && h <= 256) {
                coverage = new byte[w * h];
                for (int i = 0; i < coverage.length; i++) coverage[i] = pixels.get(4 * i + 3);
            }
            if (in.readBoolean()) {
                if (8L * w * h > in.available()) throw new IOException("Truncated local material maps");
                normal = new NativeImage(w, h, false);
                readBytes(in, pixels(normal));
                specular = new NativeImage(w, h, false);
                readBytes(in, pixels(specular));
            }
            return new ModelPack.Prepared(name, image, readGeometry(in), coverage, false, normal, specular);
        } catch (RuntimeException | Error | IOException failure) {
            if (specular != null) specular.close();
            if (normal != null) normal.close();
            image.close();
            throw failure;
        }
    }

    private static ByteBuffer pixels(NativeImage image) throws IOException {
        if (image.format() != NativeImage.Format.RGBA) throw new IOException("Expected RGBA pixels");
        return MemoryUtil.memByteBuffer(image.getPointer(), image.getWidth() * image.getHeight() * 4);
    }

    static void writeGeometry(DataOutputStream out, BakedAvatar avatar) throws IOException {
        out.writeFloat(avatar.width());
        out.writeFloat(avatar.height());
        avatar.body().writeProduct(out);
        out.writeBoolean(avatar.left() != null);
        if (avatar.left() != null) avatar.left().writeProduct(out);
        out.writeBoolean(avatar.right() != null);
        if (avatar.right() != null) avatar.right().writeProduct(out);
        var rig = avatar.rig();
        out.writeInt(rig.springs());
        writeBytes(out, rig.skeleton());
        out.writeBoolean(rig.constraints() != null);
        if (rig.constraints() != null) writeBytes(out, rig.constraints());
    }

    static BakedAvatar readGeometry(DataInputStream in) throws IOException {
        float width = in.readFloat(), height = in.readFloat();
        if (!(width > 0 && width <= 16 && height > 0 && height <= 16))
            throw new IOException("Invalid cached avatar scale");
        YsmModel body = null, left = null, right = null;
        try {
            body = YsmModel.readProduct(in);
            if (in.readBoolean()) left = YsmModel.readProduct(in);
            if (in.readBoolean()) right = YsmModel.readProduct(in);
            int springs = in.readInt(), count = body.boneCount();
            if (springs < 0 || springs > count) throw new IOException("Invalid cached spring count");
            var skeleton = ByteBuffer.allocateDirect(count * PoseRig.STRIDE).order(ByteOrder.nativeOrder());
            readBytes(in, skeleton);
            body.checkRig(skeleton);
            ByteBuffer constraints = null;
            if (in.readBoolean()) {
                if (count > 128) throw new IOException("Invalid cached visual constraint rig");
                constraints = ByteBuffer.allocateDirect(count * VisualConstraints.STRIDE).order(ByteOrder.nativeOrder());
                readBytes(in, constraints);
                for (int base = 0; base < constraints.limit(); base += VisualConstraints.STRIDE) {
                    for (int offset = 32; offset <= 48; offset += 16) {
                        int link = constraints.getInt(base + offset);
                        if (link < -1 || link >= count) throw new IOException("Invalid visual constraint link");
                    }
                }
            }
            if (in.available() != 0) throw new IOException("Unexpected trailing avatar data");
            return new BakedAvatar(body, left, right, width, height, new PoseRig(skeleton, springs, constraints));
        } catch (RuntimeException | Error | IOException failure) {
            if (right != null) right.close();
            if (left != null) left.close();
            if (body != null) body.close();
            throw failure;
        }
    }

    static void writeBytes(DataOutputStream out, ByteBuffer source) throws IOException {
        var view = source.duplicate().rewind();
        byte[] buffer = new byte[Math.min(32 << 10, view.remaining())];
        while (view.hasRemaining()) {
            int size = Math.min(buffer.length, view.remaining());
            view.get(buffer, 0, size);
            out.write(buffer, 0, size);
        }
    }

    static void readBytes(DataInputStream in, ByteBuffer target) throws IOException {
        if (target.remaining() > in.available()) throw new IOException("Incomplete avatar product");
        byte[] buffer = new byte[Math.min(32 << 10, target.remaining())];
        while (target.hasRemaining()) {
            int size = Math.min(buffer.length, target.remaining());
            in.readFully(buffer, 0, size);
            target.put(buffer, 0, size);
        }
        target.flip();
    }

    private static final class LimitedOutput extends ByteArrayOutputStream {
        @Override public void write(int value) {
            require(1);
            super.write(value);
        }

        @Override public void write(byte[] input, int offset, int length) {
            require(length);
            super.write(input, offset, length);
        }

        private void require(int size) {
            if (size > PackSource.MAX_BYTES - count) throw new IllegalArgumentException("Avatar cache budget exceeded");
        }
    }
}
