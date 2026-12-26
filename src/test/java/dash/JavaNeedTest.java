package dash;

/** Which Java the installer picks for a Minecraft version, and which folders count as that Java. */
public final class JavaNeedTest {
    private JavaNeedTest() {
    }

    public static void main(String[] args) {
        Object[][] need = {{"1.8.8", 8}, {"1.12.2", 8}, {"1.16.5", 8}, {"1.17.1", 17}, {"1.18.2", 17}, {"1.20.1", 17}, {"1.20.4", 17}, {"1.20.5", 21},
                {"1.20.6", 21}, {"1.21", 21}, {"1.21.11", 21}, {"26.1", 25}, {"26.3", 25}, {"26.4.1", 25}, {"", 25}, {null, 25}};
        for (Object[] n : need) {
            check(JavaNeed.major((String) n[0]) == (Integer) n[1], n[0] + " needs Java " + n[1]);
        }
        check(!JavaNeed.beyondTable("26.4.1") && !JavaNeed.beyondTable("1.21") && JavaNeed.beyondTable("26.5") && JavaNeed.beyondTable("27.1"), "newer versions are looked up");
        check(!JavaNeed.panelSupports("1.20.6") && JavaNeed.panelSupports("1.21") && JavaNeed.panelSupports("26.4.1"), "the panel runs from 1.21 on");
        check(JavaNeed.maintained(16) == 17 && JavaNeed.maintained(8) == 8 && JavaNeed.maintained(29) == 29, "short-term Javas are replaced");
        Object[][] folders = {{"temurin-8u514-b01", 8}, {"java-1.8.0-openjdk", 8}, {"jdk1.8.0_301", 8}, {"temurin-17-jdk", 17}, {"jdk-17", 17}, {"java-21-openjdk-amd64", 21},
                {"temurin-21.0.13+2", 21}, {"temurin-25.0.5.1+2", 25}};
        for (Object[] f : folders) {
            for (int major : new int[]{1, 2, 8, 17, 21, 25}) {
                check(HostCheck.isJavaFolder((String) f[0], major) == (major == (Integer) f[1]), f[0] + " as Java " + major);
            }
        }
        System.out.println("JavaNeedTest: all checks passed");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
