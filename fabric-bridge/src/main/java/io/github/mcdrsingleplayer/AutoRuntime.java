package io.github.mcdrsingleplayer;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Disk discovery is token-free; installation and process I/O never run on the render thread. */
final class AutoRuntime {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcdr_singleplayer_bridge");
    /** The tested MCDR release; the bundle's bootstrap.py declares the same version. */
    private static final String EXPECTED_MCDR = "2.16.0";
    /** Fallback for the materials folder when the mod container is unavailable; matches gradle.properties. */
    private static final String BRIDGE_VERSION = "0.8.1";
    private static final long SETUP_RECHECK_MILLIS = 3000;
    private final BridgeConfig config;
    private final Path gameConfig;
    private final Path stateFile;
    private final Path gameDirectory;
    private final Path common;
    private final String bridgeVersion;
    private final String clientId = UUID.randomUUID().toString();
    private final CountDownLatch installRequested = new CountDownLatch(1);
    private final com.google.gson.JsonArray setupRequests = new com.google.gson.JsonArray();
    private McdrSetup setup;
    private volatile int bridgePort;
    private String world;
    private String session;
    private String hostPlayer;
    private String language;
    private volatile boolean closing;
    private volatile PythonStatus pythonStatus = PythonStatus.CHECKING;
    private volatile InstallProgress installProgress = new InstallProgress("preparing", 0);
    private volatile Failure failure;

    private record Failure(InstallProgress progress, Integer exitCode, String launchError) { }
    /** Cached reading of the controller's retire status, refreshed when the file changes. */
    private long stalledModified;
    private int stalledValue;

    private enum PythonStatus { CHECKING, MISSING, PIP_MISSING, READY }

    private record SetupCheck(boolean ready, String reason) { }

    AutoRuntime(BridgeConfig config, Path gameConfig, Path gameDirectory) {
        this(config, gameConfig, gameDirectory, BRIDGE_VERSION);
    }

    AutoRuntime(BridgeConfig config, Path gameConfig, Path gameDirectory, String bridgeVersion) {
        this.config = config;
        this.bridgePort = config.port;
        this.gameConfig = gameConfig.toAbsolutePath();
        this.bridgeVersion = stableVersion(bridgeVersion);
        this.stateFile = BridgeConfig.runtimeForGame(gameDirectory).resolve("clients").resolve(clientId).resolve("session.json");
        this.gameDirectory = gameDirectory.toAbsolutePath();
        common = BridgeConfig.rootForGame(gameDirectory).toAbsolutePath().normalize();
        // Publish the initial "checking" state before the game can draw the menu.
        setup = new McdrSetup(stateFile.resolveSibling("setup-status.json"));
        setup.write();
    }

    synchronized void publish(String world, String session) {
        this.world = world;
        this.session = session;
        writeState();
    }

    synchronized void publish(String world, String session, String hostPlayer, String language) {
        this.hostPlayer = hostPlayer;
        this.language = language;
        publish(world, session);
    }

    synchronized void publish(String world, String session, String hostPlayer, String language, int port) {
        bridgePort = port;
        publish(world, session, hostPlayer, language);
    }

    synchronized void closing() {
        closing = true;
        // The setup thread may be waiting for the user; a closing game never installs.
        installRequested.countDown();
        writeState(); // Keep the live world until SERVER_STOPPED confirms saving finished.
    }

    boolean pythonMissing() { return pythonStatus == PythonStatus.MISSING; }
    /** An interpreter without pip cannot build the runtime, so it is reported on its own. */
    boolean pipMissing() { return pythonStatus == PythonStatus.PIP_MISSING; }
    boolean pythonReady() { return pythonStatus == PythonStatus.READY; }
    boolean pythonChecking() { return pythonStatus == PythonStatus.CHECKING; }
    boolean autoInstallEnabled() { return config.autoInstall; }
    InstallProgress installProgress(boolean connected) {
        return connected ? new InstallProgress("ready", 0) : installProgress;
    }

    McdrSetup setupStatus() { return setup; }

    /**
     * How long MCDR has been finishing work it must not be interrupted in, or 0 when it is idle.
     * The controller publishes this next to the session state; the menu turns it into a prompt.
     */
    int stalledSeconds() {
        Path status = stateFile.resolveSibling("retire-status.json");
        try {
            long modified = Files.getLastModifiedTime(status).toMillis();
            if (modified == stalledModified) return stalledValue;
            JsonObject record = com.google.gson.JsonParser.parseString(Files.readString(status)).getAsJsonObject();
            boolean stalled = record.has("stalled") && record.get("stalled").getAsBoolean();
            stalledValue = stalled && record.has("seconds") ? record.get("seconds").getAsInt() : 0;
            stalledModified = modified;
            return stalledValue;
        } catch (IOException | RuntimeException e) {
            stalledModified = 0;
            stalledValue = 0;
            return 0;
        }
    }

    /** Ask the controller to end MCDR even though it is still finishing tasks. */
    void requestTerminate() {
        try {
            Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile.resolveSibling("terminate.request"), "",
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.warn("Could not ask the controller to stop MCDR", e);
        }
    }

    /** The newest console lines the controller mirrored for this client. */
    List<String> consoleTail(int limit) {
        Path path = stateFile.resolveSibling("console.log");
        try {
            // Only the tail is needed, and this runs on the render thread: read at most 64 KiB and
            // drop the partial first line so a line boundary is never cut in half.
            byte[] data;
            try (var channel = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ)) {
                long size = channel.size();
                int read = (int) Math.min(size, 64 * 1024);
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(read);
                channel.position(Math.max(0, size - read));
                while (buffer.hasRemaining() && channel.read(buffer) > 0) {
                    // keep filling
                }
                data = buffer.array();
            }
            String text = new String(data, java.nio.charset.StandardCharsets.UTF_8);
            if (data.length == 64 * 1024) {
                int boundary = text.indexOf('\n');
                if (boundary >= 0) text = text.substring(boundary + 1);
            }
            String[] all = text.split("\r?\n");
            int from = Math.max(0, all.length - limit);
            return List.of(all).subList(from, all.length);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    /** Hand a console command to the controller, which types it into the running MCDR. */
    void consoleCommand(String command) {
        String line = command.replace("\r", "").replace("\n", "");
        if (line.isBlank()) return;
        try {
            Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile.resolveSibling("console-command.txt"), line + "\n",
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOGGER.warn("Could not send a command to the MCDR console", e);
        }
    }

    /**
     * Open the console window: MCDR output on screen, and what is typed there goes back to MCDR.
     *
     * The controller owns MCDR's stdin, so a window cannot attach to it directly. This runs the
     * bridge's console front-end, which mirrors the recorded console and forwards every typed line
     * to the controller — interactive, without handing a second process control of the server.
     */
    boolean openConsoleWindow() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")) return false;
        Path script = consoleScript();
        Path python = consolePython();
        if (python == null || script == null) return false;
        Path launcher = common.resolve("runtime/console-window.cmd");
        String command = String.join(" ",
                quote(python.toString()), quote(script.toString()),
                "--console", quote(stateFile.resolveSibling("console.log").toString()),
                "--commands", quote(stateFile.resolveSibling("console-command.txt").toString()),
                "--watch", quote(gameDirectory.resolve("logs/latest.log").toString()),
                "--title", quote("MCDR console"));
        try {
            Files.createDirectories(launcher.getParent());
            Files.writeString(launcher, "@echo off\r\nchcp 65001 > nul\r\n" + command + "\r\n",
                    java.nio.charset.StandardCharsets.UTF_8);
            // start 让控制台窗口独立存在；/k 让前端口退出后窗口仍然留着。
            //
            // 这里必须把整条命令拼成一个字符串交给 cmd.exe，不能拆成参数数组：
            // ProcessBuilder 会把 /k "路径" 当成两个参数交给外层 cmd，而 start 还要
            // 再解析一次引号，两层解析叠加会把含空格的路径拆断（实例路径里就有空格），
            // 结果新窗口刚出现就退出。start 的第一个引号参数是窗口标题，不能省。
            new ProcessBuilder("cmd.exe", "/c",
                    "start \"MCDR console\" cmd.exe /k \"" + launcher + "\"").start();
            return true;
        } catch (IOException e) {
            LOGGER.warn("Could not open the MCDR console window", e);
            return false;
        }
    }

    /** The console front-end, from the installed runtime or straight from the extracted bundle. */
    private Path consoleScript() {
        Path installed = common.resolve("runtime/bridge-runtime/console_window.py");
        if (Files.isRegularFile(installed)) return installed;
        Path bundled = common.resolve("runtime/bootstrap-resources-" + bridgeVersion)
                .resolve("runtime/singleplayer_bridge/console_window.py");
        return Files.isRegularFile(bundled) ? bundled : null;
    }

    /** The interpreter that already runs the bridge, falling back to the detected one. */
    private Path consolePython() {        Path environment = common.resolve("runtime/.bridge-venv")
                .resolve(isWindows() ? "Scripts/python.exe" : "bin/python");
        if (Files.isRegularFile(environment)) return environment;
        String detected = findPython();
        return detected == null ? null : Path.of(detected);
    }

    private static String quote(String value) {
        return '"' + value.replace("\"", "") + '"';
    }

    /** 用户同意后安装；上次失败时直接重启已经退出的安装流程。 */
    synchronized void requestInstall() {
        if (closing || setup == null) return;
        boolean retry = failure != null;
        if (!retry && installRequested.getCount() == 0) return;
        failure = null;
        installProgress = new InstallProgress("preparing", 0);
        setup.installing();
        setup.write();
        if (retry) Thread.ofVirtual().name("mcdr-install-retry").start(this::startController);
        else installRequested.countDown();
    }

    Path exportInstallError() throws IOException {
        Failure snapshot = failure;
        return InstallErrorReport.write(common, InstallErrorReport.downloads(), bridgeVersion,
                snapshot == null ? installProgress : snapshot.progress(),
                snapshot == null ? null : snapshot.exitCode(), snapshot == null ? null : snapshot.launchError(),
                config.token);
    }

    private synchronized void recordFailure(InstallProgress progress, Integer exitCode, String launchError) {
        if (closing) return;
        failure = new Failure(progress, exitCode, launchError);
        installProgress = new InstallProgress("failed", 0);
        setup.check("failed");
        setup.write();
    }

    synchronized void requestSetup(String action, String player) {
        JsonObject request = new JsonObject();
        request.addProperty("id", UUID.randomUUID().toString());
        request.addProperty("session", session);
        request.addProperty("action", action);
        request.addProperty("player", player);
        if (setupRequests.size() >= 64) setupRequests.remove(0);
        setupRequests.add(request);
        writeState();
    }

    private void writeState() {
        JsonObject data = new JsonObject();
        data.addProperty("client_id", clientId);
        data.addProperty("client_pid", ProcessHandle.current().pid());
        data.addProperty("closing", closing);
        data.addProperty("world_path", world);
        data.addProperty("session", session);
        data.addProperty("host_player", hostPlayer);
        data.addProperty("language", language);
        data.addProperty("bridge_port", bridgePort);
        data.add("setup_requests", setupRequests.deepCopy());
        try {
            Files.createDirectories(stateFile.getParent());
            Path temporary = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.writeString(temporary, data.toString());
            Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) { LOGGER.error("Could not publish MCDR client state ({})", e.getClass().getSimpleName()); }
    }

    void start() {
        setup.write();
        publish(null, null);
        Thread.ofVirtual().name("mcdr-python-detect").start(this::run);
    }

    /** Detect Python, then wait for the download decision before touching the shared MCDR directory. */
    private void run() {
        SetupCheck check;
        try {
            check = awaitSetupDecision();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (check == null || closing) return;
        if (!check.ready()) {
            LOGGER.info("MCDR needs installation ({}); waiting for the main menu download", check.reason());
            try {
                installRequested.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (closing) return;
            setup.installing();
            setup.write();
        }
        startController();
    }

    /**
     * Whether a configured interpreter is actually there; a bare command name is left to the
     * detector, which already resolved it before it reached the configuration.
     */
    private boolean pythonUsable(String python) {
        try {
            Path path = Path.of(python);
            return !path.isAbsolute() && !python.contains("/") && !python.contains("\\")
                    || Files.isRegularFile(path);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Poll the installed runtime; Python has to exist before MCDR can be verified or installed. */
    private SetupCheck awaitSetupDecision() throws InterruptedException {
        while (!closing) {
            String python = config.pythonExecutable.isBlank() ? detectPython() : config.pythonExecutable;
            // A configured path that no longer exists is just as unusable as a missing interpreter,
            // and reporting it from the menu keeps the world from pausing over it later.
            if (python == null || !pythonUsable(python)) {
                pythonStatus = PythonStatus.MISSING;
                // A published reason is what makes the main menu offer help, so a missing Python is
                // reported there instead of waiting for the player to open a world.
                setup.check(McdrSetup.PYTHON_MISSING);
                setup.write();
                Thread.sleep(SETUP_RECHECK_MILLIS);
                continue;
            }
            if (!pythonHasPip(python)) {
                pythonStatus = PythonStatus.PIP_MISSING;
                // The interpreter alone is not enough: without pip the runtime cannot be installed.
                setup.check(McdrSetup.PIP_MISSING);
                setup.write();
                Thread.sleep(SETUP_RECHECK_MILLIS);
                continue;
            }
            pythonStatus = PythonStatus.READY;
            SetupCheck check = probe();
            setup.check(check.reason());
            setup.write();
            if (check.ready() || installRequested.await(SETUP_RECHECK_MILLIS, TimeUnit.MILLISECONDS)) return check;
        }
        return null;
    }

    /**
     * Report the setup state the menu needs: the published reason is either {@code ready} or the
     * concrete reason to download. A ready runtime must never also carry a download reason.
     */
    private SetupCheck probe() {
        Path runtimeRoot = common.resolve("runtime");
        Path environmentPython = runtimeRoot.resolve(".bridge-venv")
                .resolve(isWindows() ? "Scripts/python.exe" : "bin/python");
        if (!Files.isRegularFile(environmentPython)) return new SetupCheck(false, "missing");
        Path marker = runtimeRoot.resolve("runtime-install.json");
        String installed;
        try {
            String text = Files.readString(marker);
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            var version = com.google.gson.JsonParser.parseString(text).getAsJsonObject().get("mcdr");
            if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isString()
                    || version.getAsString().isBlank()) return new SetupCheck(false, "broken");
            installed = version.getAsString();
        } catch (NoSuchFileException e) {
            return new SetupCheck(false, "missing");
        } catch (IOException | RuntimeException e) {
            return new SetupCheck(false, "broken");
        }
        if (!EXPECTED_MCDR.equals(installed)) return new SetupCheck(false, "outdated");
        String reported = mcdrVersion(environmentPython);
        if (reported == null) return new SetupCheck(false, "broken");
        if (!EXPECTED_MCDR.equals(reported)) return new SetupCheck(false, "outdated");
        // The bundled plugin has to match this jar as well: upgrading the mod used to leave the old
        // plugin in place, which then never connected and looked like a runtime that refused to load.
        String plugin = pluginVersion(common.resolve("plugins/singleplayer_bridge.mcdr"));
        if (plugin == null) return new SetupCheck(false, "missing");
        if (!bridgeVersion.equals(plugin)) return new SetupCheck(false, "plugin");
        return new SetupCheck(true, McdrSetup.READY);
    }

    /** The version declared inside a packed MCDR plugin, or null when it cannot be read. */
    static String pluginVersion(Path plugin) {
        if (!Files.isRegularFile(plugin)) return null;
        try (java.util.zip.ZipFile archive = new java.util.zip.ZipFile(plugin.toFile())) {
            java.util.zip.ZipEntry entry = archive.getEntry("mcdreforged.plugin.json");
            if (entry == null) return null;
            String text = new String(archive.getInputStream(entry).readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            return com.google.gson.JsonParser.parseString(text).getAsJsonObject().get("version").getAsString();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Ask the isolated environment itself; a half-installed venv answers with a failure exit. */
    private String mcdrVersion(Path python) {
        try {
            Process process = new ProcessBuilder(python.toString(), "-c",
                    "import importlib.metadata as m; print(m.version('mcdreforged'))").redirectErrorStream(true).start();
            if (!process.waitFor(6, TimeUnit.SECONDS)) { process.destroyForcibly(); return null; }
            if (process.exitValue() != 0) return null;
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
            return output.lines().reduce((first, last) -> last).orElse(output);
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private void startController() {
        try {
            Files.createDirectories(common);
            Path resources = common.resolve("runtime/bootstrap-resources-" + bridgeVersion);
            extract(resources);
            String python = findPython();
            if (python == null) {
                pythonStatus = PythonStatus.MISSING;
                // Keep the menu honest: without an interpreter nothing can be installed.
                setup.check(McdrSetup.PYTHON_MISSING);
                setup.write();
                return;
            }
            if (!pythonHasPip(python)) {
                // Starting the installer without pip would only produce a failed install.
                pythonStatus = PythonStatus.PIP_MISSING;
                setup.check(McdrSetup.PIP_MISSING);
                setup.write();
                return;
            }
            pythonStatus = PythonStatus.READY;
            List<String> command;
            if (config.autoInstall) command = new ArrayList<>(List.of(python, resources.resolve("bridge_bootstrap.py").toString(),
                    "--resources", resources.toString(), "--common", common.toString(), "--expected-mcdr", EXPECTED_MCDR));
            else command = new ArrayList<>(List.of(python, common.resolve("runtime/bridge-runtime/bridge_supervisor.py").toString(), "--common", common.toString()));
            command.addAll(List.of("--config", gameConfig.toString(), "--state", stateFile.toString(),
                    "--client-id", clientId, "--parent-pid", Long.toString(ProcessHandle.current().pid())));
            Files.createDirectories(common.resolve("log"));
            LOGGER.info("MCDR controller starting; shared directory: {}. Installation progress: bootstrap.log", common);
            Path progressFile = stateFile.resolveSibling("install-progress.json");
            while (!closing) {
                Files.deleteIfExists(progressFile);
                Process process = new ProcessBuilder(command).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(common.resolve("log/bootstrap.log").toFile())).start();
                if (!config.autoInstall) installProgress = new InstallProgress("starting", 0);
                while (!closing) {
                    boolean exited = process.waitFor(500, TimeUnit.MILLISECONDS);
                    try {
                        if (Files.isRegularFile(progressFile) && Files.size(progressFile) <= 4096) {
                            InstallProgress value = InstallProgress.parse(Files.readString(progressFile), clientId);
                            // 失败是终态，保留最后观察到的工作阶段给诊断报告。
                            if (value != null && !value.stage().equals("failed")) installProgress = value;
                        }
                    } catch (IOException ignored) { /* 保留原子替换前的进度。 */ }
                    if (exited) break;
                }
                if (closing) return;
                int exitCode = process.exitValue();
                if (exitCode != 2) {
                    recordFailure(installProgress, exitCode, null);
                    return;
                }
                installProgress = new InstallProgress("waiting_instance", 0);
                Thread.sleep(1000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOGGER.error("Automatic MCDR installation failed ({})", e.getMessage());
            recordFailure(installProgress, null, e.toString());
        }
    }

    private void extract(Path destination) throws IOException {
        Files.createDirectories(destination);
        try (var stream = AutoRuntime.class.getResourceAsStream("/mcdr-install.zip")) {
            if (stream == null) throw new IOException("Missing bundled installer resources");
            try (var zip = new ZipInputStream(stream)) {
                java.util.zip.ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    Path target = destination.resolve(entry.getName()).normalize();
                    if (!target.startsWith(destination) || entry.isDirectory()) continue;
                    Files.createDirectories(target.getParent());
                    Path temporary = Files.createTempFile(target.getParent(), "mcdr-resource-", ".tmp");
                    try {
                        Files.copy(zip, temporary, StandardCopyOption.REPLACE_EXISTING);
                        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } finally { Files.deleteIfExists(temporary); }
                }
            }
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows");
    }

    /**
     * Development builds share the stable materials folder of the release they belong to, so a
     * locally built jar reuses the materials a published build already extracted.
     */
    private static String stableVersion(String version) {
        int development = version.indexOf("-dev.");
        return development > 0 ? version.substring(0, development) : version;
    }

    /** Repeating the full search keeps a later Python installation from requiring a game restart. */
    private String detectPython() {
        String python = findPython();
        if (python == null && pythonStatus != PythonStatus.MISSING) {
            LOGGER.info("Python 3.10 or newer was not found; waiting for installation");
        }
        return python;
    }

    /**
     * Whether that interpreter can install packages. A pip-less Python used to look exactly like a
     * missing one, because the old probe imported pip to qualify a candidate at all.
     */
    private boolean pythonHasPip(String python) {
        return pipAvailable(List.of(python, "-m", "pip", "--version"), 6);
    }

    /** Run a probe command and report its exit code; anything unusual counts as "not available". */
    static boolean pipAvailable(List<String> command, long timeoutSeconds) {
        try {
            Process check = new ProcessBuilder(command).redirectErrorStream(true).start();
            check.getInputStream().readAllBytes();
            if (!check.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                check.destroyForcibly();
                return false;
            }
            return check.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private String findPython() {
        List<List<String>> candidates = new ArrayList<>();
        if (!config.pythonExecutable.isBlank()) candidates.add(List.of(config.pythonExecutable));
        Path owned = common.resolve("runtime/python-runtime/python.exe");
        if (Files.isRegularFile(owned)) candidates.add(List.of(owned.toString()));
        addWindowsInstallations(candidates);
        candidates.add(List.of("py", "-3"));
        candidates.add(List.of("python3"));
        candidates.add(List.of("python"));
        for (var candidate : candidates) {
            List<String> command = new ArrayList<>(candidate);
            command.addAll(List.of("-c", "import sys; assert sys.version_info >= (3, 10); print(sys.executable)"));
            try {
                Process check = new ProcessBuilder(command).redirectErrorStream(true).start();
                if (!check.waitFor(4, TimeUnit.SECONDS)) { check.destroyForcibly(); continue; }
                if (check.exitValue() == 0) {
                    String output = new String(check.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
                    if (!output.isBlank()) return output.lines().reduce((first, last) -> last).orElse(output);
                }
            } catch (IOException ignored) { }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        }
        return null;
    }

    private static void addWindowsInstallations(List<List<String>> candidates) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")) return;
        String local = System.getenv("LOCALAPPDATA");
        if (local != null) {
            Path launcher = Path.of(local, "Programs", "Python", "Launcher", "py.exe");
            if (Files.isRegularFile(launcher)) candidates.add(List.of(launcher.toString(), "-3"));
            addInstalledPythonDirectories(candidates, Path.of(local, "Programs", "Python"));
        }
        addInstalledPythonDirectories(candidates, Path.of(System.getenv().getOrDefault("ProgramFiles", "C:\\Program Files")));
        String programFilesX86 = System.getenv("ProgramFiles(x86)");
        if (programFilesX86 != null) addInstalledPythonDirectories(candidates, Path.of(programFilesX86));
        String windows = System.getenv("WINDIR");
        if (windows != null) {
            Path launcher = Path.of(windows, "py.exe");
            if (Files.isRegularFile(launcher)) candidates.add(List.of(launcher.toString(), "-3"));
        }
    }

    private static void addInstalledPythonDirectories(List<List<String>> candidates, Path directory) {
        if (!Files.isDirectory(directory)) return;
        try (var entries = Files.list(directory)) {
            entries.filter(Files::isDirectory).filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("python"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString(), Comparator.reverseOrder()))
                    .map(path -> path.resolve("python.exe")).filter(Files::isRegularFile)
                    .forEach(path -> candidates.add(List.of(path.toString())));
        } catch (IOException ignored) { }
    }
}
