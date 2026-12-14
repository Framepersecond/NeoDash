package dash.fleet;

import java.util.function.LongPredicate;

/**
 * What the pages and the fleet MCP tool need from the daemon besides the service: which servers a panel user may see.
 * The web server installs one implementation together with the service. Platform free.
 */
public interface FleetWatchAccess {

    /** The servers the user may see (assigned servers, or all for administrators). */
    LongPredicate visibleTo(String user);

    final class Holder {
        private static volatile FleetWatchService service;
        private static volatile FleetWatchAccess access;

        private Holder() {
        }

        public static void install(FleetWatchService s, FleetWatchAccess a) {
            service = s;
            access = a;
        }

        public static void uninstall(FleetWatchService s) {
            if (service == s) {
                service = null;
                access = null;
            }
        }

        public static FleetWatchService service() {
            return service;
        }

        public static FleetWatchAccess access() {
            return access;
        }
    }
}
