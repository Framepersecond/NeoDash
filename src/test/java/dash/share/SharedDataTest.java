package dash.share;

import dash.mcp.McpJson;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** The shared data of the Dash modules: adding up, joining, repeating and wrong requests. */
public final class SharedDataTest {
    private static final String ANNA = "ea283120-d753-3479-9032-9e51bbc1b8c0";
    private static int checks;

    private SharedDataTest() {
    }

    private static void same(Object expected, Object actual, String what) {
        checks++;
        if (!String.valueOf(expected).equals(String.valueOf(actual))) {
            throw new AssertionError("SharedData: " + what + ": expected " + expected + " but was " + actual);
        }
    }

    private static Map<String, Object> op(long n, String k, String t, Object v) {
        return McpJson.obj("n", n, "k", k, "p", ANNA, "name", "Anna", "t", t, "v", v);
    }

    private static Map<String, Object> sync(SharedData d, long server, String epoch, long since, Object... ops) throws Exception {
        return McpJson.parseObject(d.sync(server, McpJson.write(McpJson.obj("client", "c", "epoch", epoch, "since", since, "ops", List.of(ops)))));
    }

    private static Object value(Map<String, Object> answer) {
        List<Object> changes = McpJson.asArray(answer.get("changes"));
        return changes.isEmpty() ? "none" : McpJson.asObject(changes.get(changes.size() - 1)).get("v");
    }

    private static void refused(SharedData d, Object... ops) {
        checks++;
        try {
            sync(d, 9, "", 0, ops);
        } catch (IllegalArgumentException ex) {
            return;
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
        throw new AssertionError("SharedData: accepted " + List.of(ops));
    }

    public static void run() throws Exception {
        Path folder = Files.createTempDirectory("shared");
        try (SharedData d = new SharedData(folder.resolve("s.db"))) {
            Map<String, Object> a = sync(d, 1, "", 0, op(1, "$money", "init", 100));
            same(100.0, value(a), "the first amount");
            String epoch = (String) a.get("epoch");
            same(250.0, value(sync(d, 2, epoch, 0, op(1, "$money", "init", 250))), "the higher amount counts");
            same(250.0, value(sync(d, 3, epoch, 0, op(1, "$money", "init", 5))), "not the lower one");
            sync(d, 1, epoch, 0, op(2, "$money", "add", -50));
            same(200.0, value(sync(d, 1, epoch, 0, op(2, "$money", "add", -50))), "a repeated change counts once");
            same(230.5, value(sync(d, 2, epoch, 0, op(2, "$money", "add", 30.5))), "changes of two servers add up");
            same(-769.5, value(sync(d, 2, epoch, 0, op(3, "$money", "add", -1000))), "money spent twice is a debt");
            a = sync(d, 1, epoch, 0);
            same("none", value(sync(d, 1, epoch, ((Number) a.get("seq")).longValue())), "nothing new");
            sync(d, 1, epoch, 0, op(3, "daily", "init", Map.of("day", 5)));
            same("{day=5}", value(sync(d, 2, epoch, 0, op(4, "daily", "init", Map.of("day", 1)))), "what is there already stays");
            same("{day=6}", value(sync(d, 2, epoch, 0, op(5, "daily", "set", Map.of("day", 6)))), "a new value replaces it");
            a = McpJson.asObject(McpJson.asArray(sync(d, 2, epoch, 0, op(6, "gone", "set", Map.of("x", 1)), op(7, "gone", "forget", Map.of())).get("changes")).stream().filter(c -> McpJson.asObject(c).get("k").equals("gone")).findFirst().orElseThrow());
            same("{}", a.get("v"), "erased values");
            same("", a.get("name"), "go with the name");
            sync(d, 2, epoch, 0, op(8, "daily", "set", Map.of("day", 6)));
            a = sync(d, 1, "another", 7, op(99, "daily", "set", Map.of("day", 9)));
            same(true, a.get("reset"), "a server that knows another database starts again");
            same("{day=6}", value(sync(d, 1, epoch, 0)), "and its changes are not used");
            refused(d, op(1, "$money", "add", "1"));
            refused(d, op(1, "$money", "set", 1));
            refused(d, op(1, "../x", "set", Map.of()));
            refused(d, op(1, "daily", "set", Map.of("x", "y".repeat(70_000))));
            same("{day=6}", value(sync(d, 1, epoch, 0, op(4, "homes", "set", Map.of("a", 1)), op(5, "daily", "set", Map.of("day", 6)))), "several at once");
            refused(d, op(1, "homes", "set", Map.of("a", 7)), op(2, "$money", "add", "x"));
            same("[1.0]", McpJson.asArray(sync(d, 1, epoch, 0).get("changes")).stream().map(McpJson::asObject).filter(c -> c.get("k").equals("homes")).map(c -> ((Number) McpJson.asObject(c.get("v")).get("a")).doubleValue()).toList(),
                    "a wrong request changes nothing at all");
        }
        try (SharedData d = new SharedData(folder.resolve("s.db"))) {
            same("5", String.valueOf(((Number) sync(d, 1, "", 0).get("last")).longValue()), "kept after a restart");
        }
        System.out.println("SharedDataTest: " + checks + " checks passed");
    }

    public static void main(String[] args) throws Exception {
        run();
    }
}
