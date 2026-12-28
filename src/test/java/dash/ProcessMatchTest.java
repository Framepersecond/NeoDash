package dash;

/** A server folder must match its process completely: a similar name next to it would be stopped instead. */
public final class ProcessMatchTest {
    private ProcessMatchTest() {
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("ProcessMatchTest: " + what);
        }
    }

    public static void run() {
        String tag = "-Dneodash.server.dir=/srv/mc/survival";
        check(NativeMetricsCollector.runsIn(new String[] {"-Xmx2G", tag, "-jar", "paper.jar"}, "", tag), "exact folder");
        check(!NativeMetricsCollector.runsIn(new String[] {tag + "2", "-jar", "paper.jar"}, "", tag), "survival is not survival2");
        check(!NativeMetricsCollector.runsIn(new String[] {tag + " two", "-jar", "paper.jar"}, "", tag), "nor a name with a space");
        check(!NativeMetricsCollector.runsIn(new String[] {tag + "/old"}, "", tag), "nor a folder inside");
        check(NativeMetricsCollector.runsIn(new String[] {"-lc", "java -Dneodash.server.dir=\"/srv/mc/survival\" -jar paper.jar"}, "", tag), "the shell around it");
        check(!NativeMetricsCollector.runsIn(new String[] {"-lc", "java -Dneodash.server.dir=\"/srv/mc/survival2\" -jar paper.jar"}, "", tag), "but not the shell of another one");
        check(NativeMetricsCollector.runsIn(null, "/usr/bin/java " + tag + " -jar paper.jar", tag), "only the command line is known");
        check(NativeMetricsCollector.runsIn(null, "/usr/bin/java " + tag, tag), "at the end of it");
        check(!NativeMetricsCollector.runsIn(null, "/usr/bin/java " + tag + "2 -jar paper.jar", tag), "command line of another one");
        System.out.println("ProcessMatchTest: all checks passed");
    }
}
