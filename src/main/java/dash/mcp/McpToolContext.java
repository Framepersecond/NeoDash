package dash.mcp;

import dash.api.ApiKey;

/** Everything a tool executor knows about the call: who (token), from where, the backend and a note for the audit. */
public final class McpToolContext {

    private final ApiKey key;
    private final String clientIp;
    private final FleetBackend backend;
    private final StringBuilder note = new StringBuilder();

    public McpToolContext(ApiKey key, String clientIp, FleetBackend backend) {
        this.key = key;
        this.clientIp = clientIp == null ? "" : clientIp;
        this.backend = backend;
    }

    public ApiKey key() {
        return key;
    }

    public String owner() {
        return key.owner();
    }

    public String clientIp() {
        return clientIp;
    }

    public FleetBackend backend() {
        return backend;
    }

    /** Text the audit line of this call carries (masked command, player, reason ...). */
    public StringBuilder note() {
        return note;
    }
}
