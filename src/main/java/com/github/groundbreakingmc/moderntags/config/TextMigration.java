package com.github.groundbreakingmc.moderntags.config;

import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Rewrites, in the files themselves, the look actions of GikyMessage 1.0.0-rc.2, which ModernTags
 * 3.0.0 shipped, so old tags keep loading and look the same. In rc.2 {@code gradient:},
 * {@code style:} and {@code color:} styled every letter of their segment, including letters with
 * codes of their own, which is what {@code force-style:} does now; {@code gradient:} and
 * {@code color:} no longer exist, and a plain {@code style:} now leaves such letters alone.
 *
 * <p>A segment may give one {@code force-style:} only, so the old values become one value in the
 * order gradient, style, color: a later color wins in a value, and in rc.2 the color won over the
 * style's color, which won over the gradient.
 *
 * <p>Only the actions of segments are touched: the list in parentheses right after a {@code ]}.
 * Everything else in the file, comments and formatting included, stays as it is. A file is
 * written only when something changed, after a copy of the old one is kept as a backup.
 */
final class TextMigration {

    private TextMigration() {
    }

    /**
     * Rewrites the dropped actions in every .yml file of a folder left by ModernTags 3.0.0,
     * backups excluded. Such a folder has a config.yml without {@code config-version}. Newer
     * files must stay as they are: their {@code style:} is the current action.
     *
     * <p>Call it before config.yml is updated, since the update adds the version.
     *
     * @param folder the plugin's data folder; nothing happens without a config.yml in it
     * @param logger reports rewritten files and their backups
     * @throws IOException if a file cannot be read or written
     */
    static void migrateFolder(@NotNull File folder, @NotNull Logger logger) throws IOException {
        final var config = folder.toPath().resolve("config.yml");
        if (!Files.exists(config) || Files.readString(config, StandardCharsets.UTF_8).lines()
                .anyMatch(line -> line.startsWith("config-version:"))) return;
        final List<File> files;
        try (final var paths = Files.walk(folder.toPath())) {
            files = paths.map(Path::toFile)
                    .filter(file -> file.isFile() && file.getName().endsWith(".yml")
                            && !file.getName().startsWith("backup_"))
                    .toList();
        }
        for (final var file : files) migrate(file, logger);
    }

    private static void migrate(File file, Logger logger) throws IOException {
        final String text = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        final String migrated = migrate(text);
        if (migrated.equals(text)) return;
        final File parent = file.getParentFile();
        final int n = Objects.requireNonNull(parent.listFiles()).length;
        final File backup = new File(parent, "backup_" + n + "_" + file.getName());
        Files.copy(file.toPath(), backup.toPath());
        Files.writeString(file.toPath(), migrated, StandardCharsets.UTF_8);
        logger.info("Updated text actions in " + file.getName() + " for the current GikyMessage;"
                + " the old file is kept as " + backup.getName());
    }

    /** Returns the text with the dropped actions of every segment rewritten. */
    static @NotNull String migrate(@NotNull String text) {
        final var result = new StringBuilder(text.length());
        int copied = 0;
        int search = 0;
        int open;
        while ((open = text.indexOf("](", search)) >= 0) {
            final int start = open + 2;
            search = start;
            // An escaped bracket does not end a segment.
            if (open > 0 && text.charAt(open - 1) == '\\') continue;
            final int end = actionsEnd(text, start);
            if (end < 0) continue;
            final String actions = text.substring(start, end);
            final String migrated = migrateActions(actions);
            if (!migrated.equals(actions)) {
                result.append(text, copied, start).append(migrated);
                copied = end;
            }
            search = end;
        }
        return copied == 0 ? text : result.append(text, copied, text.length()).toString();
    }

    /** Returns the index of the parenthesis that closes the actions, or -1 if the line has none. */
    private static int actionsEnd(String text, int start) {
        int depth = 0;
        for (int i = start; i < text.length(); i++) {
            switch (text.charAt(i)) {
                case '(' -> depth++;
                case ')' -> {
                    if (depth == 0) return i;
                    depth--;
                }
                case '\n' -> {
                    return -1;
                }
                default -> {
                }
            }
        }
        return -1;
    }

    /** The old look actions, in the order their values go into the new one. */
    private static final String[] OLD_ACTIONS = {"gradient:", "style:", "color:"};

    private static String migrateActions(String actions) {
        final List<String> parts = split(actions);
        final String[] values = new String[OLD_ACTIONS.length];
        int first = -1;
        for (int i = parts.size() - 1; i >= 0; i--) {
            final String name = parts.get(i).stripLeading();
            for (int action = 0; action < OLD_ACTIONS.length; action++) {
                if (!name.startsWith(OLD_ACTIONS[action])) continue;
                values[action] = unquote(name.substring(OLD_ACTIONS[action].length()).strip());
                if (first >= 0) parts.remove(first);
                first = i;
                break;
            }
        }
        if (first < 0) return actions;
        final var value = new StringBuilder();
        for (final String part : values) {
            if (part == null) continue;
            if (!value.isEmpty()) value.append(' ');
            value.append(part);
        }
        final String part = parts.get(first);
        final String indent = part.substring(0, part.length() - part.stripLeading().length());
        parts.set(first, indent + "force-style:" + value);
        return String.join(",", parts);
    }

    /** Splits actions at the commas between them, not at those inside parentheses. */
    private static List<String> split(String actions) {
        final var parts = new ArrayList<String>();
        int depth = 0;
        int from = 0;
        for (int i = 0; i < actions.length(); i++) {
            final char c = actions.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) {
                parts.add(actions.substring(from, i));
                from = i + 1;
            }
        }
        parts.add(actions.substring(from));
        return parts;
    }

    /**
     * Removes the quotes around a value, also escaped ones of a double-quoted YAML string. Style
     * values need none: they have no commas, and their spaces are kept unquoted.
     */
    private static String unquote(String value) {
        for (final String quote : new String[]{"\\\"", "\"", "'"}) {
            if (value.length() >= 2 * quote.length() && value.startsWith(quote) && value.endsWith(quote)) {
                return value.substring(quote.length(), value.length() - quote.length());
            }
        }
        return value;
    }
}
