package dash.fleet;

import java.util.List;
import java.util.Locale;

/** Value types of the fleet cross-check (A3). Platform free; nothing here talks to a server. */
public final class FleetWatchModels {

    private FleetWatchModels() {
    }

    /** One installed plugin or mod. {@code loader} is bukkit, fabric, forge, neoforge or empty when unknown. */
    public record Item(String name, String version, String sha256, String loader, String file) {
        public Item {
            name = name == null ? "" : name.trim();
            version = version == null ? "" : version.trim();
            sha256 = sha256 == null ? "" : sha256.trim().toLowerCase(Locale.ROOT);
            loader = loader == null ? "" : loader.trim().toLowerCase(Locale.ROOT);
            file = file == null ? "" : file.trim();
        }
    }

    /** The headline problem of a server's Autopilot card: id is the stable problem fingerprint id. */
    public record Problem(String id, String title, String culprit, String severity, String status, int confidence) {
        public Problem {
            id = id == null ? "" : id.trim();
            title = title == null ? "" : title.trim();
            culprit = culprit == null ? "" : culprit.trim();
            severity = severity == null || severity.isBlank() ? "warning" : severity.trim().toLowerCase(Locale.ROOT);
            status = status == null || status.isBlank() ? "OPEN" : status.trim().toUpperCase(Locale.ROOT);
        }

        public boolean active() {
            return !id.isEmpty() && !status.equals("RESOLVED") && !status.equals("CLOSED");
        }
    }

    /** One linked server as the engine sees it after a poll (or the last poll that worked). */
    public record ServerState(long id, String name, boolean reachable, boolean diagnosisKnown, Problem top,
            boolean inventoryKnown, List<Item> inventory, String inventorySource, long checkedAt, String error,
            boolean stale) {
        public ServerState {
            name = name == null ? "" : name;
            inventory = inventory == null ? List.of() : List.copyOf(inventory);
            inventorySource = inventorySource == null ? "" : inventorySource;
            error = error == null ? "" : error;
        }
    }

    /** How strongly another server is exposed to the same problem. Order = strength. */
    public enum Rating {
        /** Unknown version or the server could not be checked. */
        UNKNOWN,
        /** Another version of the artifact: look at it. */
        CHECK,
        /** Same version (or the very same jar): probably affected. */
        LIKELY,
        /** The same problem is active there right now. */
        AFFECTED;

        public String label() {
            return switch (this) {
                case AFFECTED -> "Already affected";
                case LIKELY -> "Likely affected";
                case CHECK -> "Check";
                default -> "Unknown";
            };
        }
    }

    public record Exposure(long serverId, String serverName, Rating rating, String targetVersion, String reason,
            boolean sameJar, boolean problemActive, boolean problemSeenBefore, boolean stale) {
    }

    /** A fleet warning: problem on a source server with the exposure of the other servers. */
    public record Warning(String key, String problemId, String title, String artifact, String artifactVersion,
            long sourceServerId, String sourceServerName, String severity, Rating level, List<Exposure> exposures,
            List<String> unchecked, List<String> evidence, String recommendation) {
        public Warning {
            exposures = exposures == null ? List.of() : List.copyOf(exposures);
            unchecked = unchecked == null ? List.of() : List.copyOf(unchecked);
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }
    }

    /** A warning with its bookkeeping: when it was first and last seen, whether it is snoozed, the notification state. */
    public record Entry(Warning warning, long firstSeen, long lastSeen, long snoozedUntil, String snoozedBy, boolean notified) {
        public boolean snoozed(long now) {
            return snoozedUntil > now;
        }
    }

    /** One line of the history list. {@code kind}: RAISED, ESCALATED, RE_RAISED, CLEARED, SNOOZED, UNSNOOZED. */
    public record HistoryEvent(long at, String kind, String key, String artifact, String title, long sourceServerId,
            String sourceServerName, String level, int exposed, String note) {
    }

    /** Last poll state of one server for the status table. */
    public record ServerPoll(long id, String name, boolean reachable, boolean diagnosisKnown, boolean inventoryKnown,
            int items, String inventorySource, long checkedAt, long nextAttemptAt, int failures, String error) {
    }
}
