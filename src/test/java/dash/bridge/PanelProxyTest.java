package dash.bridge;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

/** Run from {@code SecurityRegressionTest}. */
public final class PanelProxyTest {
    private PanelProxyTest() {
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("PanelProxyTest: " + what);
    }

    public static void runAll() throws Exception {
        check(PanelProxy.serverId("/panel/8/sso") == 8 && PanelProxy.serverId("/panel/12") == 12 && PanelProxy.serverId("/panel/x/") == -1
                && PanelProxy.serverId("/panel/") == -1 && PanelProxy.serverId("/panels/8/") == -1, "id in the path");
        check(PanelProxy.cookiesForPanel(List.of("neo_session=secret; panel8_dash_auth=a=b; panel88_dash_auth=x; dash_lang=de"), 8).equals("dash_auth=a=b; dash_lang=de"),
                "the panel sees only its own cookies");
        check(PanelProxy.cookieForBrowser("neo_session=evil; Path=/; Domain=example.org; HttpOnly", 8, "/base/panel/8").equals("panel8_neo_session=evil; HttpOnly; Path=/base/panel/8/"),
                "a panel cannot set NeoDash's cookies");

        HttpServer panel = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        panel.createContext("/", t -> {
            String got = t.getRequestMethod() + " " + t.getRequestURI() + " prefix=" + t.getRequestHeaders().getFirst("X-Forwarded-Prefix") + " cookie=" + t.getRequestHeaders().getFirst("Cookie")
                    + " auth=" + t.getRequestHeaders().getFirst("Authorization") + " body=" + new String(t.getRequestBody().readAllBytes());
            t.getResponseHeaders().add("Set-Cookie", "dash_auth=1; Path=/");
            if (t.getRequestURI().getPath().equals("/api/restart-info")) {
                t.sendResponseHeaders("dash_auth=1".equals(t.getRequestHeaders().getFirst("Cookie")) ? 204 : 401, -1);
            } else if (t.getRequestURI().getPath().equals("/api/bridge/console")) {
                t.sendResponseHeaders("Bearer right".equals(t.getRequestHeaders().getFirst("Authorization")) ? 200 : 401, -1);
            } else if (t.getRequestURI().getPath().equals("/go")) {
                t.getResponseHeaders().set("Location", "/panel/8/");
                t.sendResponseHeaders(302, -1);
            } else {
                t.sendResponseHeaders(200, 0);
                t.getResponseBody().write(got.getBytes());
            }
            t.close();
        });
        panel.start();
        HttpServer front = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int[] port = {panel.getAddress().getPort()};
        front.createContext("/", t -> {
            if (t.getRequestURI().getPath().endsWith("/lost")) {
                t.sendResponseHeaders(PanelProxy.sessionLost(t, 8, port[0], "") ? 205 : 204, -1);
                t.close();
                return;
            }
            if (!PanelProxy.pass(t, 8, port[0], "", "203.0.113.9", true)) {
                t.sendResponseHeaders(502, -1);
                t.close();
            }
        });
        front.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + front.getAddress().getPort() + "/panel/8";
            HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create(base + "/a%20b?x=%26")).header("Cookie", "neo_session=s; panel8_dash_auth=1")
                    .header("Authorization", "Bearer t").POST(HttpRequest.BodyPublishers.ofString("hello")).build(), HttpResponse.BodyHandlers.ofString());
            check(r.body().equals("POST /a%20b?x=%26 prefix=/panel/8 cookie=dash_auth=1 auth=null body=hello"), "request as sent: " + r.body());
            check(r.headers().allValues("Set-Cookie").equals(List.of("panel8_dash_auth=1; Path=/panel/8/")), "cookie of the answer");
            r = client.send(HttpRequest.newBuilder(URI.create(base + "/go")).build(), HttpResponse.BodyHandlers.ofString());
            check(r.statusCode() == 302 && r.headers().firstValue("Location").orElse("").equals("/panel/8/"), "redirects are passed on");
            for (String[] c : new String[][]{{"panel8_dash_auth=1", "204"}, {"panel8_dash_auth=old", "205"}, {"neo_session=s", "204"}}) {
                r = client.send(HttpRequest.newBuilder(URI.create(base + "/lost")).header("Cookie", c[0]).build(), HttpResponse.BodyHandlers.ofString());
                check(r.statusCode() == Integer.parseInt(c[1]) && r.headers().firstValue("Set-Cookie").orElse("").contains("Max-Age=0") == c[1].equals("205"), "lost session: " + c[0]);
            }
            check(PanelProxy.isPanel(port[0], "right") && !PanelProxy.isPanel(port[0], "wrong") && !PanelProxy.isPanel(front.getAddress().getPort(), "right"), "only a panel with the secret");
            panel.stop(0);
            r = client.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString());
            check(r.statusCode() == 502, "a panel that is off");
        } finally {
            front.stop(0);
            panel.stop(0);
        }
        System.out.println("PanelProxyTest: all checks passed");
    }
}
