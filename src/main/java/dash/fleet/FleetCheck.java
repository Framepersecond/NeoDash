package dash.fleet;

import dash.fleet.FleetWatchModels.Exposure;
import dash.fleet.FleetWatchModels.Item;
import dash.fleet.FleetWatchModels.Problem;
import dash.fleet.FleetWatchModels.Rating;
import dash.fleet.FleetWatchModels.ServerState;
import dash.fleet.FleetWatchModels.Warning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The cross-check engine (platform free, no clock, no I/O): for every active problem whose culprit is an installed
 * plugin or mod on one server, find the other servers with the same artifact and rate how exposed they are. It only
 * produces warnings with evidence and a recommended action as text; nothing here ever runs anything.
 */
public final class FleetCheck {

    /** How far back "the same problem already appeared there" looks (milliseconds). */
    public static final long HISTORY_WINDOW_MILLIS = 30L * 86_400_000L;

    private FleetCheck() {
    }

    /** Lower-case letters and digits only: "World-Edit" and "worldedit" are the same artifact. */
    public static String artifactKey(String name) {
        if (name == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = Character.toLowerCase(name.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Plugin loaders that run the same jars share one group. */
    public static String loaderGroup(String loader) {
        String l = loader == null ? "" : loader.trim().toLowerCase(Locale.ROOT);
        return switch (l) {
            case "paper", "spigot", "bukkit", "purpur", "folia", "pufferfish", "leaf" -> "bukkit";
            default -> l;
        };
    }

    /** Two loaders are compatible when either is unknown or they run the same kind of jar. */
    public static boolean loadersCompatible(String a, String b) {
        String x = loaderGroup(a);
        String y = loaderGroup(b);
        return x.isEmpty() || y.isEmpty() || x.equals(y);
    }

    /** The installed item that a culprit name or file name points at, or null. */
    public static Item find(List<Item> inventory, String culprit) {
        String key = artifactKey(culprit);
        if (key.isEmpty() || inventory == null) {
            return null;
        }
        for (Item item : inventory) {
            if (artifactKey(item.name()).equals(key)) {
                return item;
            }
        }
        // a culprit that is a jar name ("WorldEdit-7.3.0.jar") or a longer name that starts with the plugin name
        for (Item item : inventory) {
            String file = artifactKey(item.file().replaceAll("(?i)\\.jar$", ""));
            String name = artifactKey(item.name());
            if (name.length() >= 4 && (key.startsWith(name) || file.startsWith(key) && key.length() >= 4)) {
                return item;
            }
        }
        return null;
    }

    /** Stable key of a warning: the problem fingerprint id plus the artifact. */
    public static String warningKey(String problemId, String artifact) {
        return problemId + "|" + artifactKey(artifact);
    }

    /**
     * @param states   the last known state of every linked server
     * @param seenIdsByServer problem ids each server had as headline within {@link #HISTORY_WINDOW_MILLIS} (server id to ids)
     */
    public static List<Warning> evaluate(List<ServerState> states, Map<Long, Set<String>> seenIdsByServer) {
        List<Warning> out = new ArrayList<>();
        if (states == null) {
            return out;
        }
        for (ServerState source : states) {
            Problem problem = source.top();
            if (!source.diagnosisKnown() || problem == null || !problem.active()) {
                continue;
            }
            if (!source.inventoryKnown()) {
                continue;
            }
            Item artifact = find(source.inventory(), problem.culprit());
            if (artifact == null) {
                continue; // not a plugin or mod: nothing to look for on other servers
            }
            List<Exposure> exposures = new ArrayList<>();
            List<String> unchecked = new ArrayList<>();
            for (ServerState other : states) {
                if (other.id() == source.id()) {
                    continue;
                }
                boolean activeThere = other.diagnosisKnown() && other.top() != null && other.top().active()
                        && other.top().id().equals(problem.id());
                boolean before = activeThere || seenIdsByServer != null
                        && seenIdsByServer.getOrDefault(other.id(), Set.of()).contains(problem.id());
                Item there = other.inventoryKnown() ? findExact(other.inventory(), artifact) : null;
                if (there == null && !activeThere) {
                    if (!other.inventoryKnown()) {
                        unchecked.add(other.name());
                    }
                    continue;
                }
                exposures.add(rate(other, there, artifact, activeThere, before));
            }
            if (exposures.isEmpty()) {
                continue;
            }
            exposures.sort(Comparator.comparing((Exposure e) -> e.rating().ordinal()).reversed()
                    .thenComparing(Exposure::serverName, String.CASE_INSENSITIVE_ORDER));
            Rating level = exposures.get(0).rating();
            out.add(new Warning(warningKey(problem.id(), artifact.name()), problem.id(), problem.title(), artifact.name(),
                    artifact.version(), source.id(), source.name(), severity(problem.severity(), level), level, exposures,
                    unchecked, evidence(source, problem, artifact, exposures), recommendation(source.name(), artifact.name(), problem.title(), exposures)));
        }
        out.sort(Comparator.comparing((Warning w) -> severityRank(w.severity())).reversed()
                .thenComparing(Warning::level, Comparator.reverseOrder())
                .thenComparing(Warning::title, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    private static Item findExact(List<Item> inventory, Item artifact) {
        String key = artifactKey(artifact.name());
        for (Item item : inventory) {
            if (artifactKey(item.name()).equals(key) && loadersCompatible(item.loader(), artifact.loader())) {
                return item;
            }
        }
        return null;
    }

    private static Exposure rate(ServerState other, Item there, Item artifact, boolean activeThere, boolean before) {
        boolean sameJar = there != null && !artifact.sha256().isEmpty() && artifact.sha256().equals(there.sha256());
        String version = there == null ? "" : there.version();
        Rating rating;
        String reason;
        if (activeThere) {
            rating = Rating.AFFECTED;
            reason = "The same problem is open on this server right now.";
        } else if (sameJar) {
            rating = Rating.LIKELY;
            reason = "Identical jar (same checksum) - likely affected.";
        } else {
            FleetVersions.Relation relation = FleetVersions.relation(artifact.version(), version);
            switch (relation) {
                case SAME -> {
                    rating = Rating.LIKELY;
                    reason = "Same version (" + FleetVersions.normalize(version) + ") - likely affected.";
                }
                case CLOSE -> {
                    rating = Rating.CHECK;
                    reason = "Similar version (" + version + " against " + artifact.version() + ") - check it.";
                }
                case DIFFERENT -> {
                    int cmp = FleetVersions.compare(version, artifact.version());
                    rating = Rating.CHECK;
                    reason = "Different version (" + version + " against " + artifact.version() + ")"
                            + (cmp > 0 ? ", newer, it may already contain a fix - check it." : cmp < 0 ? ", older - check it." : " - check it.");
                }
                default -> {
                    rating = Rating.UNKNOWN;
                    reason = "The version of the artifact on this server is not known.";
                }
            }
        }
        if (before && !activeThere) {
            reason += " This problem appeared on this server before.";
            if (rating == Rating.CHECK || rating == Rating.UNKNOWN) {
                rating = Rating.LIKELY;
            }
        }
        if (other.stale() || !other.reachable()) {
            reason += " The server could not be reached; this uses the last known state.";
        }
        return new Exposure(other.id(), other.name(), rating, version, reason, sameJar, activeThere, before,
                other.stale() || !other.reachable());
    }

    private static String severity(String source, Rating level) {
        boolean strong = level == Rating.AFFECTED || level == Rating.LIKELY;
        if ("critical".equals(source)) {
            return strong ? "critical" : "warning";
        }
        return strong ? "warning" : "info";
    }

    static int severityRank(String severity) {
        return switch (severity == null ? "" : severity) {
            case "critical" -> 3;
            case "warning" -> 2;
            default -> 1;
        };
    }

    private static List<String> evidence(ServerState source, Problem problem, Item artifact, List<Exposure> exposures) {
        List<String> lines = new ArrayList<>();
        lines.add("Problem on " + source.name() + ": " + problem.title() + " (" + problem.severity() + ", confidence "
                + problem.confidence() + "%, status " + problem.status() + ").");
        lines.add("Blamed artifact: " + artifact.name() + (artifact.version().isEmpty() ? "" : " " + artifact.version())
                + (artifact.sha256().isEmpty() ? "" : ", jar sha256 " + artifact.sha256().substring(0, Math.min(12, artifact.sha256().length()))) + ".");
        for (Exposure e : exposures) {
            lines.add(e.serverName() + ": " + e.rating().label() + " - " + e.reason());
        }
        return lines;
    }

    /** The advice text for a warning (also used to rebuild it for a user who sees only some of the servers). */
    public static String recommendation(String sourceName, String artifactName, String problemTitle, List<Exposure> exposures) {
        List<String> strong = new ArrayList<>();
        List<String> look = new ArrayList<>();
        for (Exposure e : exposures) {
            (e.rating() == Rating.AFFECTED || e.rating() == Rating.LIKELY ? strong : look).add(e.serverName());
        }
        StringBuilder text = new StringBuilder();
        if (!strong.isEmpty()) {
            text.append("Look at ").append(String.join(", ", strong)).append(" soon: it runs the same ").append(artifactName)
                    .append(" as ").append(sourceName).append(", where \"").append(problemTitle).append("\" is open. ")
                    .append("Open its Intelligence page and the console, and plan the same remedy as on ").append(sourceName)
                    .append(" (update or temporarily disable the artifact) for a quiet moment. ");
        }
        if (!look.isEmpty()) {
            text.append("Check ").append(String.join(", ", look)).append(": ").append(artifactName)
                    .append(" is installed in another version there, so the problem may or may not apply. ");
        }
        text.append("NeoDash only warns; it changes nothing on any server.");
        return text.toString();
    }
}
