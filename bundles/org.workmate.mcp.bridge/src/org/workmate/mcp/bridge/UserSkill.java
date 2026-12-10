package org.workmate.mcp.bridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

final class UserSkill {
    private static final String NAME = "mcp-servers";

    static void install(Path home) throws IOException {
        Path workmate = home.resolve(".workmate");
        Path target = workmate.resolve("skills").resolve(NAME);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return;
        Files.createDirectories(target.getParent());
        Path staging = Files.createTempDirectory(workmate, ".mcp-servers-");
        try {
            Files.createDirectory(staging.resolve("scripts"));
            for (String file : new String[] {"SKILL.md", "scripts/mcp_bridge.sbsl"}) {
                try (var in = UserSkill.class.getResourceAsStream("/skills/" + NAME + "/" + file)) {
                    if (in == null) throw new IOException("Missing bundled skill resource " + file);
                    Files.copy(in, staging.resolve(file));
                }
            }
            try {
                Files.move(staging, target);
            } catch (java.nio.file.FileAlreadyExistsException concurrentInstall) {
                // Another EDT instance installed the skill first.
            }
        } finally {
            Files.deleteIfExists(staging.resolve("scripts/mcp_bridge.sbsl"));
            Files.deleteIfExists(staging.resolve("scripts"));
            Files.deleteIfExists(staging.resolve("SKILL.md"));
            Files.deleteIfExists(staging);
        }
    }

    private UserSkill() {}
}
