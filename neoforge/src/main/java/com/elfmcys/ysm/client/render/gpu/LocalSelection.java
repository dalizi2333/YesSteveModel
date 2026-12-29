package com.elfmcys.ysm.client.render.gpu;

import com.elfmcys.ysm.model.PlayerAsset;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Only local folder names and a one-based texture ordinal may appear in the user preference. */
record LocalSelection(String folder, int texture) {
    static final LocalSelection VANILLA = new LocalSelection("", 0);

    LocalSelection {
        if (texture < 0 || folder.isEmpty() && texture != 0 || !folder.equals(folder.strip())
            || folder.startsWith("@") && !folder.equals("@example") || folder.equals(".") || folder.equals("..")
            || folder.contains("/") || folder.contains("\\") || folder.contains(":")
            || folder.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid local model selection");
    }

    static LocalSelection read(Path local) throws IOException {
        if (Files.notExists(local.resolve("active.txt"))) return VANILLA;
        String text = new String(PlayerAsset.readLocal(local, "active.txt", 1024), StandardCharsets.UTF_8).strip();
        if (text.isEmpty()) return VANILLA;
        var lines = text.lines().toList();
        try {
            int index = 0;
            if (lines.size() != 1) {
                if (lines.size() != 2 || !lines.get(1).matches("texture=[1-9][0-9]*"))
                    throw new IOException("Invalid local texture preference");
                index = Integer.parseInt(lines.get(1).substring("texture=".length())) - 1;
            }
            return new LocalSelection(lines.getFirst().strip(), index);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid local model preference", invalid);
        }
    }

    void write(Path local) throws IOException {
        Files.createDirectories(local);
        Path path = local.resolve("active.txt");
        String value = folder + (texture == 0 ? "" : "\ntexture=" + (texture + 1)) + "\n";
        if (value.getBytes(StandardCharsets.UTF_8).length > 1024) throw new IOException("Local preference too long");
        Path pending = Files.createTempFile(local, "active-", ".tmp");
        try {
            Files.writeString(pending, value);
            try {
                Files.move(pending, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(pending, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
