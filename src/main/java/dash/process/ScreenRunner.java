package dash.process;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

public class ScreenRunner implements ServerProcessRunner {

    /** Dash and the mods write this file in the server folder to ask for a restart; its path is passed to them in {@link #RESTART_ENV}. */
    public static final String RESTART_FILE = ".neodash-restart";
    public static final String RESTART_ENV = "NEODASH_RESTART_FILE";
    /** Tells Dash under which address NeoDash opens its panel, for the link of the first owner. */
    public static final String PANEL_ENV = "NEODASH_PANEL_URL";
    /** That address for a server directory, or "". */
    public static volatile java.util.function.Function<Path, String> panelUrl = directory -> "";

    private final String serverId;
    private final String startScript;
    private final Path workingDirectory;

    public ScreenRunner(String serverId, String startScript, Path workingDirectory) {
        this.serverId = serverId;
        this.startScript = startScript;
        this.workingDirectory = workingDirectory;
    }

    @Override
    public void start() throws IOException {
        // Verify screen is available before attempting to launch, so the user gets a
        // clear error instead of a cryptic "No such file or directory" from the OS.
        try {
            new ProcessBuilder("screen", "--version").redirectErrorStream(true).start().waitFor();
        } catch (Exception e) {
            throw new IOException(
                    "The 'screen' utility is not installed or not on PATH. "
                    + "Install it (e.g. 'sudo apt install screen' / 'sudo pacman -S screen') "
                    + "and restart NeoDash.", e);
        }
        Path logDir = workingDirectory.resolve("logs");
        Files.createDirectories(logDir);
        Path startupLog = logDir.resolve("neodash-screen.log");
        Files.writeString(startupLog, "", StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        Files.deleteIfExists(workingDirectory.resolve(RESTART_FILE)); // a request from before this start is settled by it
        dash.pumpkin.PumpkinServer.refreshStartScript(workingDirectory);
        run("screen", "-L", "-Logfile", startupLog.toString(),
                "-dmS", serverId, "bash", "-lc", resolveLaunchCommand());
        try {
            TimeUnit.MILLISECONDS.sleep(600);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while checking started screen session.", e);
        }
        if (!isSessionRunning()) {
            throw new IOException("Start command exited immediately. Check logs/neodash-screen.log and logs/latest.log.");
        }
    }

    @Override
    public void stop() throws IOException {
        sendCommand(stopCommandFor(workingDirectory));
    }

    /**
     * Paper 1.21+ can fail with `/stop` from terminal input in some environments, so Bukkit-family servers get the
     * namespaced command. Vanilla, Fabric, Quilt and NeoForge do not know namespaced commands and need plain `stop`.
     */
    public static String stopCommandFor(Path root) {
        if (dash.pumpkin.PumpkinServer.is(root)) return "stop"; // has a plugins folder, but its own console
        if (root != null && (Files.isRegularFile(root.resolve("bukkit.yml")) || Files.isRegularFile(root.resolve("spigot.yml"))
                || Files.isDirectory(root.resolve("plugins")) && !Files.isDirectory(root.resolve("mods")))) {
            return "minecraft:stop";
        }
        return "stop";
    }

    @Override
    public void kill() throws IOException {
        run("screen", "-S", serverId, "-X", "quit");
    }

    @Override
    public void sendCommand(String command) throws IOException {
        run("screen", "-S", serverId, "-p", "0", "-X", "stuff", escapeStuff(command) + "\r");
    }

    /**
     * GNU screen interprets {@code ^X}, {@code \ooo} and {@code $VAR} inside a {@code stuff} argument, so console text
     * such as {@code say hi^Mop attacker} would type a second command. Control characters are dropped and the three
     * special characters are escaped so the text reaches the server literally.
     */
    public static String escapeStuff(String command) {
        String text = command == null ? "" : command;
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c)) {
                out.append(' ');
            } else if (c == '\\' || c == '^' || c == '$') {
                out.append('\\').append(c);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    @Override
    public InputStream getLogStream() throws IOException {
        Path latestLog = dash.pumpkin.PumpkinServer.consoleLog(workingDirectory);
        if (!Files.exists(latestLog)) {
            Path parent = latestLog.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.createFile(latestLog);
        }
        Process tailProcess = new ProcessBuilder("tail", "-n", "100", "-F", latestLog.toString())
                .directory(workingDirectory.toFile())
                .redirectErrorStream(true)
                .start();
        return tailProcess.getInputStream();
    }

    private void run(String... command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(workingDirectory.toFile())
                .redirectErrorStream(true);
        builder.environment().put(RESTART_ENV, workingDirectory.resolve(RESTART_FILE).toAbsolutePath().normalize().toString());
        String panel = panelUrl.apply(workingDirectory);
        if (panel == null || panel.isBlank()) builder.environment().remove(PANEL_ENV);
        else builder.environment().put(PANEL_ENV, panel);
        Process process = builder.start();
        try {
            int exit = process.waitFor();
            if (exit != 0) {
                throw new IOException("Command failed with exit code " + exit + ": " + String.join(" ", command));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Command interrupted: " + String.join(" ", command), e);
        }
    }

    private String resolveLaunchCommand() {
        return startScript == null || startScript.isBlank() ? "./start.sh" : startScript.trim();
    }

    private boolean isSessionRunning() {
        try {
            Process process = new ProcessBuilder("screen", "-ls")
                    .redirectErrorStream(true)
                    .start();
            String output;
            try (InputStream in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            process.waitFor(2, TimeUnit.SECONDS);
            return output.contains("." + serverId);
        } catch (Exception ex) {
            return false;
        }
    }
}
