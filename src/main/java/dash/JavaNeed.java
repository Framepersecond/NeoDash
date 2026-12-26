package dash;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Which Java a Minecraft version runs (and compiles) on. Newer Javas are not a safe substitute: old servers refuse them. */
public final class JavaNeed {
    /** Newest Minecraft version this table was checked against; anything newer is looked up at Mojang by the caller. */
    public static final String KNOWN_UP_TO = "26.4.1";
    /** Oldest Minecraft version the Dash panel plugin and mods run on. */
    public static final String PANEL_FROM = "1.21";
    private static final Pattern VERSION = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?.*");

    private JavaNeed() {
    }

    /** Java major version for a Minecraft version; blank or unreadable versions count as the newest. */
    public static int major(String minecraft) {
        Matcher m = VERSION.matcher(minecraft == null ? "" : minecraft.trim());
        if (!m.matches()) return 25;
        int year = number(m.group(1));
        int minor = number(m.group(2));
        int patch = number(m.group(3));
        if (year != 1) return 25;
        if (minor > 20 || (minor == 20 && patch >= 5)) return 21;
        if (minor >= 17) return 17;
        return 8;
    }

    /** Turns the version Mojang names into one that is still maintained (Java 16 was a short-term release, 17 runs the same servers). */
    public static int maintained(int mojangMajor) {
        if (mojangMajor <= 8) return 8;
        if (mojangMajor <= 17) return 17;
        if (mojangMajor <= 21) return 21;
        return Math.max(25, mojangMajor);
    }

    public static boolean beyondTable(String minecraft) {
        return minecraft != null && minecraft.trim().matches("\\d+\\.\\d+(\\.\\d+)?") && ManualUpdate.compare(minecraft.trim(), KNOWN_UP_TO) > 0;
    }

    /** False for Minecraft versions older than the Dash panel supports. */
    public static boolean panelSupports(String minecraft) {
        return minecraft == null || !minecraft.trim().matches("\\d+\\.\\d+(\\.\\d+)?") || ManualUpdate.compare(minecraft.trim(), PANEL_FROM) >= 0;
    }

    private static int number(String digits) {
        try {
            return digits == null ? 0 : Integer.parseInt(digits);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
