package dash.fleet;

import dash.bridge.BridgeApiClient;
import dash.data.DatabaseManager;
import dash.fleet.FleetWatchModels.Item;
import dash.fleet.FleetWatchModels.Problem;
import dash.mcp.McpJson;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The daemon's {@link FleetWatchService.Source}: the Autopilot card over the bridge bearer (read-only view of Dash,
 * ForgeDash and FabricDash) and the installed plugin or mod inventory. The plugins do not offer an inventory over the
 * bridge yet, so the bridge endpoint {@code bridge/extensions} is tried first (once per hour per server, to pick it up as
 * soon as a plugin version has it) and the server folder (plugins and mods directories, same machine) is the fallback.
 * Nothing here ever writes to a server.
 */
public final class NeoFleetSource implements FleetWatchService.Source {
    public static final String INVENTORY_ENDPOINT = "bridge/extensions";
    private static final long UNSUPPORTED_MILLIS = 3_600_000L;
    private static final Duration CARD_TIMEOUT = Duration.ofSeconds(4);

    private final DatabaseManager database;
    private final BridgeApiClient bridge;
    private final Function<String, Path> resolvePath;
    private final InventoryScanner scanner = new InventoryScanner();
    private final Map<Long, Long> inventoryEndpointUnsupportedUntil = new ConcurrentHashMap<>();

    public NeoFleetSource(DatabaseManager database, BridgeApiClient bridge, Function<String, Path> resolvePath) {
        this.database = database;
        this.bridge = bridge;
        this.resolvePath = resolvePath;
    }

    @Override
    public List<Ref> servers() {
        List<Ref> out = new ArrayList<>();
        for (DatabaseManager.ServerRecord s : database.listServers()) {
            out.add(new Ref(s.id(), s.name(), ""));
        }
        return out;
    }

    @Override
    public Fetched fetch(Ref ref) {
        DatabaseManager.ServerRecord server = database.getServerById(ref.id()).orElse(null);
        if (server == null) {
            return Fetched.unreachable("server removed");
        }
        boolean reachable = true;
        boolean diagnosisKnown = false;
        Problem top = null;
        String error = "";
        boolean viaBridge = server.usePluginInterface() && server.bridgeSecret() != null && !server.bridgeSecret().isBlank();
        List<Item> inventory = null;
        String source = "";
        if (viaBridge) {
            try {
                BridgeApiClient.BridgeResponse card = bridge.get(server, "autopilot", CARD_TIMEOUT).get(6, TimeUnit.SECONDS);
                if (card.statusCode() >= 200 && card.statusCode() < 300) {
                    Map<String, Object> json = McpJson.parseObject(card.body());
                    diagnosisKnown = true;
                    top = problem(McpJson.asObject(json.get("top")));
                } else {
                    error = "Autopilot card not offered (HTTP " + card.statusCode() + ")";
                }
            } catch (Exception ex) {
                reachable = false;
                error = "bridge did not answer";
            }
            if (reachable && inventoryEndpointUnsupportedUntil.getOrDefault(ref.id(), 0L) <= System.currentTimeMillis()) {
                try {
                    BridgeApiClient.BridgeResponse inv = bridge.get(server, INVENTORY_ENDPOINT, CARD_TIMEOUT).get(6, TimeUnit.SECONDS);
                    if (inv.statusCode() >= 200 && inv.statusCode() < 300) {
                        inventory = parseInventory(inv.body());
                        source = inventory == null ? "" : "bridge";
                    } else {
                        inventoryEndpointUnsupportedUntil.put(ref.id(), System.currentTimeMillis() + UNSUPPORTED_MILLIS);
                    }
                } catch (Exception ex) {
                    // the card worked; the inventory falls back to the folder
                }
            }
        }
        if (inventory == null) {
            try {
                Path dir = resolvePath.apply(server.pathToDir());
                if (dir != null && Files.isDirectory(dir) && InventoryScanner.hasInventoryDir(dir)) {
                    inventory = scanner.scan(dir);
                    source = "server folder";
                }
            } catch (RuntimeException ex) {
                // no inventory
            }
        }
        return new Fetched(reachable, diagnosisKnown, top, inventory != null, inventory == null ? List.of() : inventory, source, error);
    }

    private static Problem problem(Map<String, Object> top) {
        if (top == null) {
            return null;
        }
        return new Problem(str(top.get("id")), str(top.get("title")), str(top.get("culprit")), str(top.get("severity")),
                str(top.get("status")), top.get("confidence") instanceof Number n ? n.intValue() : 0);
    }

    /** {@code {"items":[{name,version,sha256,loader,file}]}} (also accepted under "plugins" or "mods"). */
    static List<Item> parseInventory(String body) {
        Map<String, Object> json = McpJson.parseObject(body);
        List<Object> list = McpJson.asArray(json.get("items"));
        if (list == null) {
            list = McpJson.asArray(json.get("plugins"));
        }
        if (list == null) {
            list = McpJson.asArray(json.get("mods"));
        }
        if (list == null) {
            return null;
        }
        List<Item> out = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> m = McpJson.asObject(o);
            if (m == null || str(m.get("name")).isEmpty()) {
                continue;
            }
            out.add(new Item(str(m.get("name")), str(m.get("version")), str(m.get("sha256")), str(m.get("loader")), str(m.get("file"))));
            if (out.size() >= InventoryScanner.MAX_JARS) {
                break;
            }
        }
        return out;
    }

    private static String str(Object o) {
        return o instanceof String s ? s.trim() : o == null ? "" : String.valueOf(o);
    }
}
