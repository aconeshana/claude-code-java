package com.claudecode.core.attachment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.claudecode.core.message.AttachmentPayload;
import com.claudecode.core.message.DynamicSkillAttachment;
import com.claudecode.core.util.FrontmatterParser;

/** Detects skills newly dropped into trigger directories. */
public final class DynamicSkillAttachmentProvider implements AttachmentProvider {

    private static final long MAX_SKILL_FILE_BYTES = 1_000_000L;

    @Override
    public String name() {
        return "dynamic_skill";
    }

    @Override
    public List<AttachmentPayload> collect(AttachmentContext ctx) {
        Set<String> triggers = ctx.dynamicSkillDirTriggers();
        if (triggers == null || triggers.isEmpty()) {
            return List.of();
        }
        List<AttachmentPayload> out = new ArrayList<>();
        try {
            for (String skillDir : List.copyOf(triggers)) {
                Path dir = Path.of(skillDir);
                if (!Files.isDirectory(dir)) continue;
                List<String> skillNames = new ArrayList<>();
                try (var stream = Files.list(dir)) {
                    for (Path entry : (Iterable<Path>) stream.filter(Files::isDirectory)::iterator) {
                        Path skillMd = entry.resolve("SKILL.md");
                        if (Files.isRegularFile(skillMd) && isModelInvocableSkill(skillMd)) {
                            skillNames.add(entry.getFileName().toString());
                        }
                    }
                } catch (IOException _) {
                    // Ignore unreadable trigger dirs.
                }
                if (!skillNames.isEmpty()) {
                    String displayPath = skillDir;
                    try {
                        if (ctx.workingDirectory() != null) {
                            displayPath = Path.of(ctx.workingDirectory())
                                .relativize(dir).toString();
                        }
                    } catch (RuntimeException _) {
                        // Non-relativizable; keep absolute path.
                    }
                    out.add(new DynamicSkillAttachment(skillDir, skillNames, displayPath));
                }
            }
        } finally {
            triggers.clear();
        }
        return out;
    }

    private static boolean isModelInvocableSkill(Path skillMd) {
        try {
            if (Files.size(skillMd) > MAX_SKILL_FILE_BYTES) return false;
            Map<String, Object> metadata =
                FrontmatterParser.shared().parse(Files.readString(skillMd)).metadata();
            return !FrontmatterParser.parseBooleanFrontmatter(
                    metadata.get("disable-model-invocation"))
                && !FrontmatterParser.parseBooleanFrontmatter(
                    metadata.get("disableModelInvocation"));
        } catch (IOException | RuntimeException _) {
            return false;
        }
    }
}
