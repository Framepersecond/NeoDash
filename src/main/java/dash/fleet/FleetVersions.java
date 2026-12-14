package dash.fleet;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Version strings of plugins and mods are free text ("v7.3.0", "7.3.0+build.5", "7.3-SNAPSHOT", "2.0.1-b123", "1.21.8-R0.1").
 * This normalises them just enough to answer "same", "close" (same major.minor) or "different". Platform free.
 */
public final class FleetVersions {

    public enum Relation { SAME, CLOSE, DIFFERENT, UNKNOWN }

    private static final Pattern CORE = Pattern.compile("(\\d+(?:\\.\\d+){0,5})");
    private static final Pattern QUALIFIER = Pattern.compile("(?i)(alpha|beta|rc|pre|snapshot|dev|nightly|preview)");

    private FleetVersions() {
    }

    /** A parsed version: numeric core without trailing zeros and a pre-release word (empty for releases). */
    public record Parsed(List<Integer> core, String qualifier, String raw) {
        public boolean valid() {
            return !core.isEmpty();
        }
    }

    public static Parsed parse(String raw) {
        String text = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return new Parsed(List.of(), "", "");
        }
        // Build metadata after '+' never matters; leading "v" and a name prefix ("worldedit-7.3.0") are skipped by the search.
        int plus = text.indexOf('+');
        String head = plus >= 0 ? text.substring(0, plus) : text;
        Matcher m = CORE.matcher(head);
        if (!m.find()) {
            return new Parsed(List.of(), "", text);
        }
        List<Integer> core = new ArrayList<>();
        for (String part : m.group(1).split("\\.")) {
            try {
                core.add(Integer.parseInt(part.length() > 9 ? part.substring(0, 9) : part));
            } catch (NumberFormatException ex) {
                core.add(0);
            }
        }
        while (core.size() > 1 && core.get(core.size() - 1) == 0) {
            core.remove(core.size() - 1);
        }
        String rest = head.substring(m.end());
        Matcher q = QUALIFIER.matcher(rest);
        return new Parsed(List.copyOf(core), q.find() ? q.group(1).toLowerCase(Locale.ROOT) : "", text);
    }

    /** Normalised display form: "7.3.0-beta" becomes "7.3-beta" (trailing zeros dropped), unparseable text is returned trimmed. */
    public static String normalize(String raw) {
        Parsed p = parse(raw);
        if (!p.valid()) {
            return raw == null ? "" : raw.trim();
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < p.core().size(); i++) {
            out.append(i == 0 ? "" : ".").append(p.core().get(i));
        }
        if (!p.qualifier().isEmpty()) {
            out.append('-').append(p.qualifier());
        }
        return out.toString();
    }

    /** Relation of {@code other} to {@code reference}. */
    public static Relation relation(String reference, String other) {
        Parsed a = parse(reference);
        Parsed b = parse(other);
        if (a.raw().isEmpty() || b.raw().isEmpty()) {
            return Relation.UNKNOWN;
        }
        if (a.raw().equals(b.raw())) {
            return Relation.SAME;
        }
        if (!a.valid() || !b.valid()) {
            return Relation.UNKNOWN;
        }
        if (a.core().equals(b.core()) && a.qualifier().equals(b.qualifier())) {
            return Relation.SAME;
        }
        int a0 = a.core().get(0);
        int b0 = b.core().get(0);
        int a1 = a.core().size() > 1 ? a.core().get(1) : 0;
        int b1 = b.core().size() > 1 ? b.core().get(1) : 0;
        return a0 == b0 && a1 == b1 ? Relation.CLOSE : Relation.DIFFERENT;
    }

    /** Negative when {@code a} is older than {@code b}, positive when newer, zero when equal or not comparable. */
    public static int compare(String a, String b) {
        Parsed x = parse(a);
        Parsed y = parse(b);
        if (!x.valid() || !y.valid()) {
            return 0;
        }
        int n = Math.max(x.core().size(), y.core().size());
        for (int i = 0; i < n; i++) {
            int p = i < x.core().size() ? x.core().get(i) : 0;
            int q = i < y.core().size() ? y.core().get(i) : 0;
            if (p != q) {
                return Integer.compare(p, q);
            }
        }
        if (x.qualifier().equals(y.qualifier())) {
            return 0;
        }
        // a release is newer than its own pre-release
        return x.qualifier().isEmpty() ? 1 : y.qualifier().isEmpty() ? -1 : 0;
    }
}
