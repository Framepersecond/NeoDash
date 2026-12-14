package dash.ai;

import java.util.regex.Pattern;

public final class AiRedactor {
    // Covers plain "key: value" / "key=value" as well as JSON ("password": "x"), quoted YAML values and keys with a
    // prefix or suffix (bridge-secret, api_key_2). The value may be quoted, in which case the whole quoted string goes.
    // The match starts at the keyword (a prefix is not needed: only the value is replaced) and the suffix is bounded,
    // so no input makes the pattern cost more than a constant per position.
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)((?:api[_-]?key|token|secret|passw(?:or)?d|authorization|cookie|session|private[_-]?key|salt|hash)"
                    + "[A-Za-z0-9_.-]{0,48}[\"']?\\s*[:=]\\s*)(\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*'|[^\\s,;}\\]]+)");
    // Short keys that the pattern above does not cover: "db-pass=...", "pwd: ...", "webhook_url=...". The key must be
    // the whole word "pass" (not "bypass") so ordinary settings are not blanked. Prefix and suffix are bounded.
    private static final Pattern SHORT_SECRET_KEY = Pattern.compile(
            "(?i)(?<![A-Za-z0-9])([\"']?(?:[A-Za-z0-9_.-]{0,48}[_.-])?(?:pass|pwd|webhook(?:[_-]?url)?|passphrase|credentials?)(?:[_.-][A-Za-z0-9_.-]{0,48})?[\"']?\\s*[:=]\\s*)"
                    + "(\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*'|[^\\s,;}\\]]+)");
    // Well-known credential shapes that show up without a key name: API keys, GitHub/AWS tokens, JWTs,
    // user:password@ in URLs and Discord webhook URLs.
    private static final Pattern TOKEN_SHAPES = Pattern.compile(
            "\\bneodash_pat_[A-Za-z0-9_-]{16,}|\\bsk-[A-Za-z0-9_-]{16,}|\\bgh[pousr]_[A-Za-z0-9]{30,}|\\bAKIA[0-9A-Z]{16}\\b"
                    + "|\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}"
                    + "|(?i:discord(?:app)?\\.com/api/webhooks/)\\S+");
    private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)(://)[^/\\s:@]+:[^/\\s@]+@");
    private static final Pattern BEARER = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/-]{12,}");
    private static final Pattern EMAIL = Pattern.compile("(?i)\\b[A-Z0-9._%+-]{1,64}@[A-Z0-9.-]{1,255}\\.[A-Z]{2,24}\\b");
    private static final Pattern IPV4 = Pattern.compile("(?<![\\d.])(?:\\d{1,3}\\.){3}\\d{1,3}(?![\\d.])");
    private static final Pattern GOOGLE_KEY = Pattern.compile("\\bAIza[A-Za-z0-9_-]{20,}\\b");

    private AiRedactor() {
    }

    public static String redact(String input, int maxChars) {
        String value = input == null ? "" : input;
        // Bound the work to what can be returned: a huge value (a 1 MB log line) must not cost more than its share.
        // A secret cut in half stays masked: the part that is left still follows its key.
        int limit = Math.max(0, maxChars);
        if (value.length() > limit + 256) {
            value = value.substring(0, limit + 256);
        }
        // Bearer tokens first: "Authorization: Bearer abc..." must lose the token, not just the word "Bearer".
        value = BEARER.matcher(value).replaceAll("Bearer [REDACTED]");
        value = SECRET_ASSIGNMENT.matcher(value).replaceAll("$1[REDACTED]");
        value = SHORT_SECRET_KEY.matcher(value).replaceAll("$1[REDACTED]");
        value = URL_CREDENTIALS.matcher(value).replaceAll("$1[REDACTED]@");
        value = TOKEN_SHAPES.matcher(value).replaceAll("[REDACTED]");
        value = GOOGLE_KEY.matcher(value).replaceAll("[REDACTED_GOOGLE_KEY]");
        value = EMAIL.matcher(value).replaceAll("[REDACTED_EMAIL]");
        value = IPV4.matcher(value).replaceAll("[REDACTED_IP]");
        return value.length() <= limit ? value : value.substring(0, limit) + "\n[TRUNCATED]";
    }
}
