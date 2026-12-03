package io.github.mcdrsingleplayer;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The startup probe decides what the main menu offers. A marker that does not record the adapted
 * release must ask for a download; the earlier build also reported a download reason while the
 * runtime was ready, so the menu asked for an update on every launch.
 */
class McdrProbeTest {
    /** The adapted release; the bundle declares the same value in bootstrap.py. */
    private static final String ADAPTED_MCDR = "2.16.0";

    @Test void anAbsentEnvironmentAsksForTheDownload(@TempDir Path game) throws Exception {
        assertEquals("missing", unpack(probe(game)).reason());
    }

    @Test void anEnvironmentWithoutAnInstallerMarkerAsksForTheDownload(@TempDir Path game) throws Exception {
        environment(game);
        var result = unpack(probe(game));
        assertFalse(result.ready());
        assertEquals("missing", result.reason());
    }

    @Test void aDamagedMarkerAsksForRepairWithoutWritingIt(@TempDir Path game) throws Exception {
        Path marker = environment(game).resolve("runtime/runtime-install.json");
        for (String damaged : new String[]{"", "{\"mcdr\":", "[]", "{\"mcdr\":123}"}) {
            Files.writeString(marker, damaged);
            assertEquals(new Result(false, "broken"), unpack(probe(game)));
            assertEquals(damaged, Files.readString(marker));
        }
    }

    @Test void anOlderMcdrReleaseAsksForAnUpdate(@TempDir Path game) throws Exception {
        Path common = environment(game);
        writeMarker(common, "2.15.0");
        var result = unpack(probe(game));
        assertFalse(result.ready());
        assertEquals("outdated", result.reason());
    }

    @Test void aMarkerThatRecordsTheAdaptedReleaseIsNotOutdated(@TempDir Path game) throws Exception {
        Path common = environment(game);
        writeMarker(common, ADAPTED_MCDR);
        // The environment has no real interpreter, so the deep check reports a broken runtime.
        // It must never report the stale-version reason that made every launch ask for an update.
        String reason = unpack(probe(game)).reason();
        assertNotEquals("outdated", reason, "A current marker must not report a stale release");
        assertNotEquals(McdrSetup.READY, reason);
    }

    private static Object probe(Path game) throws Exception {
        var runtime = new AutoRuntime(new BridgeConfig(), config(game), game);
        Method probe = AutoRuntime.class.getDeclaredMethod("probe");
        probe.setAccessible(true);
        return probe.invoke(runtime);
    }

    private record Result(boolean ready, String reason) { }

    /** The setup check is package private, so unpack it through its accessors. */
    private static Result unpack(Object check) throws Exception {
        Method ready = check.getClass().getDeclaredMethod("ready");
        Method reason = check.getClass().getDeclaredMethod("reason");
        ready.setAccessible(true);
        reason.setAccessible(true);
        return new Result((Boolean) ready.invoke(check), (String) reason.invoke(check));
    }

    @Test void thePackedPluginReportsItsOwnVersion(@TempDir Path directory) throws Exception {
        Path plugin = directory.resolve("singleplayer_bridge.mcdr");
        try (java.util.zip.ZipOutputStream archive = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(plugin))) {
            archive.putNextEntry(new java.util.zip.ZipEntry("mcdreforged.plugin.json"));
            archive.write("{\"version\": \"0.6.1\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            archive.closeEntry();
        }
        assertEquals("0.6.1", AutoRuntime.pluginVersion(plugin));
        assertNull(AutoRuntime.pluginVersion(directory.resolve("absent.mcdr")));
    }

    @Test void thePipProbeReadsTheExitCodeOfTheInterpreter() {
        // Python without pip must be reported separately, so the probe cannot rely on the
        // interpreter existing: it asks that interpreter to report pip and trusts the exit code.
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("windows");
        Path interpreter = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        assertTrue(AutoRuntime.pipAvailable(java.util.List.of(interpreter.toString(), "-version"), 20));
        assertFalse(AutoRuntime.pipAvailable(java.util.List.of(interpreter.toString(), "--not-a-real-flag"), 20));
        assertFalse(AutoRuntime.pipAvailable(java.util.List.of(
                interpreter.resolveSibling("absent-python").toString(), "-m", "pip", "--version"), 5));
    }

    private static Path config(Path game) {
        return game.resolve("mcdr-singleplayer/mcdr-singleplayer-config.yml");
    }

    private static Path environment(Path game) throws Exception {
        Path common = game.resolve("mcdr-singleplayer");
        // The probe looks for the interpreter where each platform keeps it, so the fixture has to
        // create the same path or the test only passes on Windows.
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .contains("windows");
        Path python = common.resolve("runtime/.bridge-venv")
                .resolve(windows ? "Scripts/python.exe" : "bin/python");
        Files.createDirectories(python.getParent());
        Files.writeString(python, "");
        return common;
    }

    private static void writeMarker(Path common, String mcdr) throws Exception {
        JsonObject marker = new JsonObject();
        marker.addProperty("mcdr", mcdr);
        Files.writeString(common.resolve("runtime/runtime-install.json"), marker.toString());
    }
}
