package com.github.groundbreakingmc.moderntags.debug;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.ScoreBoardTeamInfo;
import io.netty.channel.Channel;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * A file the plugin writes everything it sees and sends into while an administrator debugs a
 * problem, such as the tab-list order. Off by default; {@code /moderntags debug} switches it.
 * Callers check {@link #on()} before building a message, so a server without debugging pays
 * one volatile read per site.
 */
public final class DebugLog {

    /** A forgotten log stops itself instead of filling the disk. */
    private static final long MAX_BYTES = 256L << 20;
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private static final DateTimeFormatter LINE_TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private static volatile DebugLog current;

    private final Path file;
    private final BufferedWriter writer;
    /** Writes in order on one thread, so EventLoops never wait for the disk. */
    private final ExecutorService executor;
    private long written;

    private DebugLog(Path file) throws IOException {
        this.file = file;
        this.writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
        this.executor = Executors.newSingleThreadExecutor(task -> {
            final var thread = new Thread(task, "ModernTags debug log");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Whether a log is being written. Any thread. */
    public static boolean on() {
        return current != null;
    }

    /**
     * Starts a new log file in the folder.
     *
     * @param folder the folder for log files, created when missing
     * @return the new file
     * @throws IOException when the file cannot be created
     */
    public static synchronized @NotNull Path start(@NotNull Path folder) throws IOException {
        stop();
        Files.createDirectories(folder);
        final var log = new DebugLog(folder.resolve("debug-" + LocalDateTime.now().format(FILE_TIME) + ".log"));
        current = log;
        return log.file;
    }

    /**
     * Stops the log, writing out every queued line first.
     *
     * @return the finished file, or null when no log was written
     */
    public static synchronized @Nullable Path stop() {
        final var log = current;
        if (log == null) return null;
        current = null;
        log.executor.execute(log::close);
        log.executor.shutdown();
        try {
            log.executor.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return log.file;
    }

    /**
     * Writes one line with the time and the current thread.
     *
     * @param category a short word to search the file by, such as {@code team-in}
     * @param message  the line
     */
    public static void log(@NotNull String category, @NotNull String message) {
        final var log = current;
        if (log == null) return;
        final var line = LocalTime.now().format(LINE_TIME) + " [" + Thread.currentThread().getName() + "] "
                + category + ' ' + message;
        try {
            log.executor.execute(() -> log.write(line));
        } catch (RuntimeException ignored) {
            // The log was stopped meanwhile.
        }
    }

    /**
     * Writes a block of text, such as a configuration file, framed by its title.
     *
     * @param title what the block is
     * @param text  the lines
     */
    public static void block(@NotNull String title, @NotNull String text) {
        log("block", "===== " + title + " =====\n" + text + "\n===== end of " + title + " =====");
    }

    private void write(String line) {
        if (this.written > MAX_BYTES) return;
        try {
            this.writer.write(line);
            this.writer.newLine();
            this.written += line.length() + 1;
            if (this.written > MAX_BYTES) {
                this.writer.write("Log stopped: it reached " + (MAX_BYTES >> 20) + " MB.");
                this.writer.newLine();
            }
            this.writer.flush();
        } catch (IOException ignored) {
            // Nothing to report a failure of the debug log to.
        }
    }

    private void close() {
        try {
            this.writer.close();
        } catch (IOException ignored) {
            // Nothing to report a failure of the debug log to.
        }
    }

    /** Names the player of a connection for the log. */
    public static @NotNull String who(@NotNull Channel channel) {
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(channel);
        if (user == null || user.getName() == null) return "<" + channel.id().asShortText() + ">";
        return user.getName() + "(" + user.getClientVersion().getReleaseName() + ")";
    }

    /** Makes invisible characters of names visible: {@code \0} and colour codes. */
    public static @NotNull String text(@Nullable String text) {
        if (text == null) return "null";
        final var builder = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '\0') builder.append("\\0");
            else if (c == '§') builder.append('&');
            else if (c < ' ') builder.append(String.format("\\u%04x", (int) c));
            else builder.append(c);
        }
        return builder.append('"').toString();
    }

    /** Writes a component as legacy text, with {@code &} for colours. */
    public static @NotNull String text(@Nullable Component component) {
        return component == null ? "null" : text(LegacyComponentSerializer.legacySection().serialize(component));
    }

    /** Writes every property of a team. */
    public static @NotNull String text(@Nullable ScoreBoardTeamInfo info) {
        if (info == null) return "{}";
        return "{prefix=" + text(info.getPrefix()) + " suffix=" + text(info.getSuffix())
                + " display=" + text(info.getDisplayName()) + " visibility=" + info.getTagVisibility()
                + " collision=" + info.getCollisionRule() + " color=" + info.getColor()
                + " options=" + info.getOptionData() + "}";
    }
}
