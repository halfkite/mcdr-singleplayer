package io.github.mcdrsingleplayer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InstallErrorReportTest {
    @TempDir Path directory;

    @Test void exportsOnlyBootDiagnosticsWithoutTheBridgeToken() throws Exception {
        Path common = directory.resolve("common");
        Path logs = Files.createDirectories(common.resolve("log"));
        Path downloads = directory.resolve("用户下载");
        String token = "fixture-secret-token";
        Files.writeString(common.resolve("mcdr-singleplayer-config.yml"), "not-for-export");
        Files.writeString(logs.resolve("unrelated.log"), "not-for-export");
        Files.writeString(logs.resolve("install.log"), "obsolete\n" + "a".repeat(InstallErrorReport.LOG_TAIL_BYTES)
                + "\n最近的失败\n" + token);
        Files.writeString(logs.resolve("bootstrap.log"), "pip stderr");
        var progress = new InstallProgress("dependencies", 5);
        Path first = InstallErrorReport.write(common, downloads, "test-version", progress, 1, null, token);
        Path second = InstallErrorReport.write(common, downloads, "test-version", progress, null, "test launch failure", token);
        assertNotEquals(first, second);
        assertEquals(downloads, first.getParent());
        String text = Files.readString(first);
        for (String expected : List.of("test-version", "stage: dependencies", "source_attempt: 5", "exit_code: 1",
                "[showing log tail]", "最近的失败", "[redacted]", "pip stderr", "controller.log ---\n[unavailable]")) {
            assertTrue(text.contains(expected), expected);
        }
        for (String excluded : List.of("obsolete", "not-for-export", token)) assertFalse(text.contains(excluded), excluded);
        assertTrue(Files.readString(second).contains("launch_error: test launch failure"));
    }

    @Test void reportsAnUnwritableDestinationAsFailure() throws Exception {
        Path downloads = Files.writeString(directory.resolve("not-a-folder"), "keep me");
        assertThrows(IOException.class, () -> InstallErrorReport.write(directory, downloads, "test-version",
                new InstallProgress("preparing", 0), null, null, null));
        assertEquals("keep me", Files.readString(downloads));
    }

    @Test void respectsTheLinuxDesktopDownloadFolder() {
        Path home = directory.resolve("home");
        assertEquals(home.resolve("下载"), InstallErrorReport.xdgDownloads(home,
                List.of("XDG_DESKTOP_DIR=\"$HOME/Desktop\"", "XDG_DOWNLOAD_DIR=\"$HOME/下载\"")));
        assertEquals(home, InstallErrorReport.xdgDownloads(home, List.of("XDG_DOWNLOAD_DIR=\"$HOME\"")));
        assertEquals(home.resolve("Downloads"), InstallErrorReport.xdgDownloads(home, List.of()));
    }
}
