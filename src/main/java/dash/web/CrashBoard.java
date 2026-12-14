package dash.web;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Open crash notices per server, shared between the watchdog and the fleet page: {title, summary}. */
public final class CrashBoard {
    private static final Map<Long, String[]> OPEN = new ConcurrentHashMap<>();

    private CrashBoard() {
    }

    public static void set(long serverId, String title, String summary) {
        OPEN.put(serverId, new String[]{title, summary});
    }

    public static void clear(long serverId) {
        OPEN.remove(serverId);
    }

    public static String[] get(long serverId) {
        return OPEN.get(serverId);
    }
}
