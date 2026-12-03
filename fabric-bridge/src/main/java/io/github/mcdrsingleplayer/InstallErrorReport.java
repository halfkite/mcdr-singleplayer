package io.github.mcdrsingleplayer;

import com.sun.jna.platform.win32.KnownFolders;
import com.sun.jna.platform.win32.Shell32Util;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/** 只导出安装和启动诊断，不读取配置、存档或游戏日志。 */
final class InstallErrorReport {
    private static final List<String> LOGS = List.of("install.log", "bootstrap.log", "controller.log");
    static final int LOG_TAIL_BYTES = 256 * 1024;

    private InstallErrorReport() { }

    static Path downloads() {
        Path home = Path.of(System.getProperty("user.home"));
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("windows")) {
            try {
                return Path.of(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_Downloads));
            } catch (RuntimeException | LinkageError ignored) {
                // 系统查询失败时，使用用户目录下的默认位置。
            }
        } else if (os.contains("linux")) {
            String config = System.getenv("XDG_CONFIG_HOME");
            Path directory = config == null || config.isBlank() ? home.resolve(".config") : Path.of(config);
            if (!directory.isAbsolute()) directory = home.resolve(".config");
            try {
                return xdgDownloads(home, Files.readAllLines(directory.resolve("user-dirs.dirs")));
            } catch (IOException | RuntimeException ignored) {
                // 没有桌面目录配置也可以导出。
            }
        }
        return home.resolve("Downloads");
    }

    static Path xdgDownloads(Path home, List<String> lines) {
        for (String line : lines) {
            String entry = line.strip();
            String prefix = "XDG_DOWNLOAD_DIR=\"";
            if (!entry.startsWith(prefix) || !entry.endsWith("\"") || entry.length() <= prefix.length()) continue;
            String value = entry.substring(prefix.length(), entry.length() - 1);
            if (value.equals("$HOME")) return home;
            if (value.startsWith("$HOME/")) return home.resolve(value.substring(6)).normalize();
            Path custom = Path.of(value);
            if (custom.isAbsolute()) return custom.normalize();
        }
        return home.resolve("Downloads");
    }

    static Path write(Path common, Path downloads, String bridgeVersion, InstallProgress progress,
                      Integer exitCode, String launchError, String bridgeToken) throws IOException {
        var report = new StringBuilder("MCDR Singleplayer setup error report\n")
                .append("exported_at: ").append(Instant.now()).append('\n')
                .append("bridge_version: ").append(bridgeVersion).append('\n')
                .append("os: ").append(System.getProperty("os.name")).append(' ')
                .append(System.getProperty("os.arch")).append('\n')
                .append("stage: ").append(progress.stage()).append('\n');
        if (progress.attempt() > 0) report.append("source_attempt: ").append(progress.attempt()).append('\n');
        if (exitCode != null) report.append("exit_code: ").append(exitCode).append('\n');
        if (launchError != null) report.append("launch_error: ").append(launchError).append('\n');
        Path logDirectory = common.resolve("log");
        for (String name : LOGS) {
            report.append("\n--- ").append(name).append(" ---\n");
            appendLog(report, logDirectory, name);
        }
        String text = report.toString();
        if (bridgeToken != null && !bridgeToken.isBlank()) text = text.replace(bridgeToken, "[redacted]");
        Files.createDirectories(downloads);
        Path target = Files.createTempFile(downloads, "mcdr-error-", ".txt");
        try {
            Files.writeString(target, text, StandardCharsets.UTF_8);
            return target.toAbsolutePath();
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException | RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private static void appendLog(StringBuilder report, Path logDirectory, String name) {
        Path source = logDirectory.resolve(name);
        if (Files.isSymbolicLink(logDirectory) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            report.append("[unavailable]\n");
            return;
        }
        try (var channel = FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long start = Math.max(0, channel.size() - LOG_TAIL_BYTES);
            channel.position(start);
            var buffer = ByteBuffer.allocate(LOG_TAIL_BYTES);
            while (buffer.hasRemaining() && channel.read(buffer) > 0) { }
            int offset = 0;
            if (start > 0) {
                report.append("[showing log tail]\n");
                while (offset < buffer.position() && buffer.get(offset++) != '\n') { }
            }
            report.append(new String(buffer.array(), offset, buffer.position() - offset, StandardCharsets.UTF_8))
                    .append('\n');
        } catch (IOException | RuntimeException e) {
            report.append("[unreadable: ").append(e.getClass().getSimpleName()).append("]\n");
        }
    }
}
