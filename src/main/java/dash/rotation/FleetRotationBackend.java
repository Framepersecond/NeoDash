package dash.rotation;

import java.util.List;

/**
 * What the NeoDash secret rotation page needs from the daemon: the linked servers with their bridge secret state, a way to
 * write a new bridge secret for one server (live through the plugin's rotate endpoint, or into its config when it is
 * stopped) and a connection probe with the secret NeoDash currently stores. The web server installs one implementation.
 * No secret ever leaves this interface except to the code that generates and writes it. Platform free.
 */
public interface FleetRotationBackend {

    /** A server record as the page shows it. {@code fingerprint} is the 16 hex characters of the secret's SHA-256. */
    record ServerRow(long id, String name, boolean hasSecret, String fingerprint, boolean rotatable, String note) {
    }

    /** Result of a write. {@code mode} is {@code live} or {@code offline}; {@code message} is a plain sentence on failure. */
    record Applied(boolean ok, String mode, String message) {
        public static Applied failed(String message) {
            return new Applied(false, "", message == null ? "" : message);
        }
    }

    /** Result of a connection probe with the secret NeoDash stores for the server. */
    enum Probe {
        /** The bridge answered and accepted the stored secret. */
        OK,
        /** The bridge answered and rejected the stored secret. */
        REJECTED,
        /** No answer. */
        UNREACHABLE,
        /** The server is not running: the stored secret and the server's config agree, the bridge cannot be asked. */
        OFFLINE_AGREE,
        /** The server is not running and its config holds another secret than NeoDash. */
        OFFLINE_DIFFER
    }

    List<ServerRow> servers();

    /** The record for one server or null. */
    ServerRow server(long serverId);

    /** The secret NeoDash currently stores for the server (empty when none). Only the rotation code reads it. */
    String currentSecret(long serverId);

    /** Writes {@code newSecret} on both sides (the server and the NeoDash record). Atomic from the caller's view. */
    Applied apply(long serverId, String newSecret);

    Probe probe(long serverId);

    final class Holder {
        private static volatile FleetRotationBackend installed;

        private Holder() {
        }

        public static void install(FleetRotationBackend backend) {
            installed = backend;
        }

        public static void uninstall(FleetRotationBackend backend) {
            if (installed == backend) {
                installed = null;
            }
        }

        public static FleetRotationBackend current() {
            return installed;
        }
    }
}
