package dash;

import dash.securitycheck.SecurityPlatform;

/**
 * NeoDash side of {@link SecurityPlatform}: the daemon version, the cached state of the NeoDash release check
 * ({@link GithubUpdater}'s statics, never a new request) and the panel port. NeoDash has no game, so no operator chat.
 */
final class NeoSecurityPlatform implements SecurityPlatform {
    private final int port;

    NeoSecurityPlatform(int port) {
        this.port = port;
    }

    @Override
    public String panelVersion() {
        String fromProperty = System.getProperty("neodash.version", "").trim();
        if (!fromProperty.isBlank()) {
            return fromProperty;
        }
        Package pkg = NeoDash.class.getPackage();
        String impl = pkg == null ? null : pkg.getImplementationVersion();
        return impl == null ? "" : impl.trim();
    }

    @Override
    public boolean updateCheckEnabled() {
        return GithubUpdater.CHECK_ENABLED;
    }

    @Override
    public long lastUpdateCheck() {
        return GithubUpdater.LAST_CHECK_AT;
    }

    @Override
    public String lastUpdateError() {
        return "";
    }

    @Override
    public boolean updateAvailable() {
        return GithubUpdater.UPDATE_AVAILABLE;
    }

    @Override
    public String latestKnownVersion() {
        String latest = GithubUpdater.LATEST_NEODASH_VERSION;
        return latest == null || latest.equals("unknown") ? "" : latest;
    }

    @Override
    public int panelPort() {
        return port;
    }
}
