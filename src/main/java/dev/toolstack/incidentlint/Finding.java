package dev.toolstack.incidentlint;

import java.nio.file.Path;

/** One problem found in one place. */
public record Finding(String ruleId, Path file, int line, String message, String fix, String learnMore) {

    public String format(Path root) {
        Path shown = root == null ? file : root.relativize(file);
        return "%s:%d  [%s]%n    %s%n    fix: %s%n    learn: %s".formatted(
                shown.toString().replace('\\', '/'), line, ruleId, message, fix, learnMore);
    }
}
