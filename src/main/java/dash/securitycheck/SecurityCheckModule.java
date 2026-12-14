package dash.securitycheck;

import dash.api.ApiKey;
import dash.api.ApiKeyStore;
import dash.feature.FeatureHost;
import dash.feature.FeatureModule;
import dash.feature.FeatureRequest;
import dash.feature.FeatureResponse;
import dash.mfa.TwoFactorPolicy;
import dash.mfa.TwoFactorService;
import dash.rotation.FleetRotationBackend;
import dash.sessions.SessionAccess;
import dash.web.M3;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * NeoDash "Security check" (fleet level): the same traffic-light list as the Dash panels (admins without a second factor,
 * proxy and client address, plain HTTP on a public address, secret age, NeoDash version, Java, open ports, risky
 * defaults) plus the age of every linked server's bridge secret, each with a link to where it is fixed. Read only, no
 * network calls. The server list comes from {@link FleetRotationBackend} (fingerprints only, never a secret).
 */
public final class SecurityCheckModule implements FeatureModule {
    public static final String ID = "security-check";
    public static final String PERMISSION = "dash.web.settings.read";
    public static final String KEY_MAX_AGE = "features.security-check.secret-max-age-days";
    public static final int DEFAULT_MAX_AGE = 90;
    static final String PAGE = "/security-check";
    static final String INTRO = "A quick look at the settings that most often weaken a panel. Nothing here is changed automatically; follow the links to fix an item.";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);

    private final LongSupplier clock;
    private volatile FeatureHost host;
    private volatile SecretAges ages;

    public SecurityCheckModule() {
        this(System::currentTimeMillis);
    }

    public SecurityCheckModule(LongSupplier clock) {
        this.clock = clock;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Security check";
    }

    @Override
    public void onEnable(FeatureHost host) {
        this.host = host;
        this.ages = new SecretAges(host.moduleDataDir(ID).resolve("secret-ages.txt"), clock);
    }

    @Override
    public List<Route> routes() {
        return List.of(Route.get(PAGE, PERMISSION, this::page));
    }

    @Override
    public List<NavItem> navItems() {
        return List.of(NavItem.of("Security check", PAGE, "health_and_safety", PERMISSION).inGroup("Admin"));
    }

    @Override
    public List<String> translations() {
        List<String> out = new ArrayList<>(SecurityCheck.TEXTS);
        out.addAll(List.of(INTRO, "This page is not available right now.", "Bridge secrets of the servers", "No servers are linked.",
                "No bridge secret", "Rotate", "Open secret rotation"));
        return out;
    }

    private record ServerAge(String name, boolean hasSecret, long days, long since) {
    }

    private FeatureResponse page(FeatureRequest r) {
        FeatureHost h = host;
        if (h == null) {
            return FeatureResponse.page("Security check", M3.banner("info", "This page is not available right now.", "info"));
        }
        List<ServerAge> servers = new ArrayList<>();
        List<SecurityCheck.Item> items = items(h, servers);
        int maxAge = maxAge(h);
        StringBuilder rows = new StringBuilder();
        if (servers.isEmpty()) {
            rows.append(M3.empty("dns", "No servers are linked.", null));
        }
        for (int i = 0; i < servers.size(); i++) {
            ServerAge s = servers.get(i);
            String sub;
            String chip;
            if (!s.hasSecret()) {
                sub = "No bridge secret";
                chip = M3.chip("Info", "info");
            } else {
                sub = s.days() + (s.days() == 1 ? " day" : " days") + " unchanged (known since " + STAMP.format(Instant.ofEpochMilli(s.since())) + ")";
                chip = s.days() >= maxAge ? M3.chip("Rotate", "warn") : M3.chip("Good", "ok");
            }
            rows.append("<div data-server-secret=\"").append(i).append("\">")
                    .append(M3.row("key", M3.esc(s.name()), M3.esc(sub), chip, M3.stackRadius(i, servers.size()))).append("</div>");
        }
        rows.append("<div>").append(M3.linkButton("tonal", "autorenew", "Open secret rotation", "/secret-rotation", null)).append("</div>");
        String body = "<div style=\"display:flex;flex-direction:column;gap:16px;max-width:900px\">" + SecurityCheck.render(items, INTRO)
                + M3.section("hub", "Bridge secrets of the servers", null, rows.toString()) + "</div>";
        return FeatureResponse.page("Security check", body);
    }

    private static int maxAge(FeatureHost h) {
        return (int) Math.max(1, Math.min(3650, h.configLong(KEY_MAX_AGE, DEFAULT_MAX_AGE)));
    }

    /** All checks with the facts of this NeoDash; {@code serversOut} receives the per-server bridge secret ages. */
    List<SecurityCheck.Item> items(FeatureHost h, List<ServerAge> serversOut) {
        long now = clock.getAsLong();
        int maxAge = maxAge(h);
        boolean https = h.configBoolean("ssl_enabled", false);
        String panelUrl = h.configString("panel_url", "");
        boolean allowList = h.configBoolean("features.ip-allowlist.enabled", false);
        List<SecurityCheck.Item> items = new ArrayList<>();

        TwoFactorService twoFactor = null;
        try {
            twoFactor = TwoFactorService.forDir(h.dataDir());
        } catch (RuntimeException ex) {
            h.warn("Security check: two-factor state not available", ex);
        }
        int admins = 0;
        int protectedAdmins = 0;
        String mainAdmin = "";
        if (twoFactor != null) {
            TwoFactorService.Directory dir = twoFactor.directory();
            for (String user : dir.users()) {
                if (dir.bridgeUser(user)) {
                    continue;
                }
                boolean main = dir.mainAdmin(user);
                String role = dir.roleOf(user) == null ? "" : dir.roleOf(user);
                if (main) {
                    mainAdmin = user;
                }
                if (main || role.equalsIgnoreCase("ADMIN") || role.equalsIgnoreCase("MAIN_ADMIN")) {
                    admins++;
                    if (twoFactor.hasAnyMethod(user)) {
                        protectedAdmins++;
                    }
                }
            }
        }
        items.add(SecurityCheck.twoFactor(admins, protectedAdmins, twoFactor != null && twoFactor.usable(), "/security"));

        List<String> ips = new ArrayList<>();
        SessionAccess sessions = SessionAccess.Holder.current();
        if (sessions != null) {
            for (SessionAccess.Entry e : sessions.listAll()) {
                if (e.ip() != null && !e.ip().isBlank() && !e.bridge()) {
                    ips.add(e.ip());
                }
            }
        }
        items.add(SecurityCheck.proxy(new SecurityCheck.ProxyFacts(h.configString("proxy.client-ip", "auto"),
                h.configBoolean("proxy.trust-forwarded-headers", false), h.configString("proxy.trusted-proxies", ""), panelUrl, https,
                allowList, ips), "/ip-allowlist"));
        items.add(SecurityCheck.transport(panelUrl, https, "/settings"));

        // secrets: every linked server's bridge secret plus the API tokens
        List<SecurityCheck.Secret> secrets = new ArrayList<>();
        FleetRotationBackend backend = FleetRotationBackend.Holder.current();
        if (backend != null) {
            try {
                for (FleetRotationBackend.ServerRow row : backend.servers()) {
                    long since = ages.since("server-" + row.id(), row.hasSecret() ? row.fingerprint() : "");
                    long days = ages.ageDays(since);
                    String name = row.name() == null || row.name().isBlank() ? "Server #" + row.id() : row.name();
                    secrets.add(new SecurityCheck.Secret("Bridge secret of " + name, row.hasSecret(), true, days, since));
                    serversOut.add(new ServerAge(name, row.hasSecret(), days, since));
                }
            } catch (RuntimeException ex) {
                h.warn("Security check: server list not available", ex);
            }
        }
        int tokens = 0;
        int oldTokens = 0;
        try {
            for (ApiKey key : ApiKeyStore.forFile(h.dataDir().resolve("api-tokens.txt")).list()) {
                if (!key.isToken() || key.revoked()) {
                    continue;
                }
                tokens++;
                if ((now - key.createdAtEpochMillis()) / 86_400_000L >= maxAge) {
                    oldTokens++;
                }
            }
        } catch (RuntimeException ex) {
            h.warn("Security check: API tokens not available", ex);
        }
        items.add(SecurityCheck.secrets(secrets, tokens, oldTokens, maxAge, "/secret-rotation"));

        SecurityPlatform platform = SecurityPlatform.Holder.current();
        items.add(platform == null
                ? new SecurityCheck.Item("version", "system_update", "Panel version", SecurityCheck.Status.INFO,
                        "The update state is not available on this platform.", "Open updates", "/updates")
                : SecurityCheck.version(platform.panelVersion(), platform.updateCheckEnabled(), platform.lastUpdateCheck(), platform.lastUpdateError(),
                        platform.updateAvailable(), platform.latestKnownVersion(), now, "/updates"));
        items.add(javaItem(now));

        int port = platform != null && platform.panelPort() > 0 ? platform.panelPort() : (int) h.configLong("port", 8080);
        items.add(SecurityCheck.ports(List.of(new SecurityCheck.Listener("Panel", "0.0.0.0", port)), allowList, "/ip-allowlist"));

        List<String> findings = new ArrayList<>();
        if (twoFactor != null && twoFactor.usable() && twoFactor.policy().mode() == TwoFactorPolicy.Mode.OFF) {
            findings.add("a second factor is optional for everybody");
        }
        if (mainAdmin.toLowerCase(Locale.ROOT).matches("admin|administrator|root|owner")) {
            findings.add("the main admin has the guessable name \"" + mainAdmin + "\"");
        }
        if (h.configBoolean("proxy.trust-forwarded-headers", false)) {
            findings.add("the old switch proxy.trust-forwarded-headers is on");
        }
        items.add(SecurityCheck.defaults(findings, "/security"));
        return items;
    }

    static SecurityCheck.Item javaItem(long now) {
        Runtime.Version v = Runtime.version();
        java.time.LocalDate built = null;
        try {
            String date = System.getProperty("java.version.date");
            built = date == null || date.isBlank() ? null : java.time.LocalDate.parse(date.trim());
        } catch (RuntimeException ignored) {
            // unknown build date
        }
        return SecurityCheck.java(v.feature(), v.toString(), built, Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate());
    }
}
