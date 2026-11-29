package net.midiandmore.jserv;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Daemon mode. Java cannot fork, so the launcher starts a detached copy of itself whose output goes to a log file
 * and returns immediately; the detached copy records its process id in a PID file.
 */
final class Daemon {
    private static final String CHILD_PROPERTY = "jserv.daemon";
    private static final long STARTUP_CHECK_MILLIS = 2000;

    private Daemon() {
    }

    static boolean isChild() {
        return Boolean.getBoolean(CHILD_PROPERTY);
    }

    /** Starts the detached copy and returns its process id. */
    static long launch(List<String> args, Path logFile, Path pidFile) throws IOException, InterruptedException {
        Optional<Long> running = runningPid(pidFile);
        if (running.isPresent()) {
            throw new IllegalStateException("JServ is already running with PID " + running.get()
                    + " (" + pidFile + ")");
        }
        List<String> command = new ArrayList<>();
        command.add(javaExecutable());
        command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.add("-D" + CHILD_PROPERTY + "=true");
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(Main.class.getName());
        command.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectInput(ProcessBuilder.Redirect.from(nullDevice().toFile()));
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        Process process = builder.start();
        if (process.waitFor(STARTUP_CHECK_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("JServ exited during startup with code " + process.exitValue()
                    + "; see " + logFile);
        }
        return process.pid();
    }

    /** Writes the PID file of this process and removes it again on shutdown. */
    static void writePidFile(Path pidFile) throws IOException {
        Files.writeString(pidFile, Long.toString(ProcessHandle.current().pid()) + System.lineSeparator(),
                StandardCharsets.US_ASCII);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                Files.deleteIfExists(pidFile);
            } catch (IOException ex) {
                // Nothing left to do while shutting down.
            }
        }, "jserv-pidfile"));
    }

    private static Optional<Long> runningPid(Path pidFile) {
        try {
            if (!Files.isRegularFile(pidFile)) {
                return Optional.empty();
            }
            long pid = Long.parseLong(Files.readString(pidFile, StandardCharsets.US_ASCII).trim());
            return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).map(handle -> pid);
        } catch (IOException | NumberFormatException ex) {
            return Optional.empty();
        }
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static Path nullDevice() {
        return Path.of(windows() ? "NUL" : "/dev/null");
    }

    /** javaw has no console, so the daemon survives the console that started it on Windows. */
    private static String javaExecutable() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        if (windows() && Files.isRegularFile(bin.resolve("javaw.exe"))) {
            return bin.resolve("javaw.exe").toString();
        }
        return bin.resolve(windows() ? "java.exe" : "java").toString();
    }
}
