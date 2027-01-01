package dash.bridge;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shows the panel of a server on this machine under NeoDash's own address ({@code /panel/<id>/}).
 *
 * <p>NeoDash behind HTTPS tells the browser to use only HTTPS for its host name, and that counts for every port. The panel of a server
 * speaks plain HTTP on a port of its own, so a link to it could never open. The caller checks who may see the panel.
 *
 * <p>The cookies of the two programs stay apart: the browser gets the panel's cookies under another name, and the panel never sees
 * NeoDash's session.
 */
public final class PanelProxy {
    public static final String PATH = "/panel/";
    /** Belong to one connection, or are written new here. */
    private static final Set<String> DROPPED = Set.of("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "te", "trailer",
            "content-length", "host", "expect", "cookie", "set-cookie", "authorization", "proxy-authorization", "forwarded", "origin", "sec-fetch-site", "date");
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(4)).build();

    /** Ports that have proven to be the panel, with the time of the proof. */
    private static final Map<String, Long> PROVEN = new ConcurrentHashMap<>();
    private static final long PROOF_MS = 10 * 60_000L;

    private PanelProxy() {
    }

    /**
     * True when the port belongs to a panel that knows the shared secret. Somebody who may only edit a server's settings could otherwise
     * enter the port of any other program on this machine and look at it through NeoDash.
     */
    public static boolean isPanel(int port, String secret) {
        if (port < 1 || port > 65535 || secret == null || secret.isBlank()) return false;
        String key = port + "|" + BridgeSecurity.sha256Hex(secret.trim());
        Long proven = PROVEN.get(key);
        if (proven != null && System.currentTimeMillis() - proven < PROOF_MS) return true;
        boolean ok = consoleStatus(port, null) == 401 && consoleStatus(port, secret.trim()) == 200;
        if (ok) PROVEN.put(key, System.currentTimeMillis());
        else PROVEN.remove(key);
        return ok;
    }

    private static int consoleStatus(int port, String secret) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/bridge/console")).timeout(Duration.ofSeconds(5));
            if (secret != null) request.header("Authorization", "Bearer " + secret);
            HttpResponse<InputStream> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            response.body().close();
            return response.statusCode();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return -1;
        } catch (IOException | IllegalArgumentException ex) {
            return -1;
        }
    }

    /** The server's id in {@code /panel/<id>/…}, or -1. */
    public static long serverId(String path) {
        if (path == null || !path.startsWith(PATH)) return -1;
        int end = path.indexOf('/', PATH.length());
        String id = path.substring(PATH.length(), end < 0 ? path.length() : end);
        return id.matches("[0-9]{1,18}") ? Long.parseLong(id) : -1;
    }

    /**
     * True when the browser still holds a session the panel no longer knows, as after a restart of the server. The cookie is taken back at the
     * same time, so this happens once per lost session, and never after somebody signed out in the panel.
     */
    public static boolean sessionLost(HttpExchange exchange, long serverId, int port, String basePath) {
        String cookies = cookiesForPanel(exchange.getRequestHeaders().get("Cookie"), serverId);
        if (!("; " + cookies).contains("; dash_auth=")) return false;
        try {
            HttpResponse<InputStream> response = CLIENT.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/restart-info"))
                    .timeout(Duration.ofSeconds(5)).header("Cookie", cookies).build(), HttpResponse.BodyHandlers.ofInputStream());
            response.body().close();
            if (response.statusCode() != 401) return false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | IllegalArgumentException ex) {
            return false;
        }
        exchange.getResponseHeaders().add("Set-Cookie", cookieForBrowser("dash_auth=; Max-Age=0; HttpOnly; SameSite=Lax", serverId, basePath + PATH + serverId));
        return true;
    }

    /**
     * Passes one request on to the panel and its answer back.
     *
     * @param basePath path NeoDash itself is mounted under, or ""
     * @return false when the panel does not answer; nothing was sent to the browser then
     */
    public static boolean pass(HttpExchange exchange, long serverId, int port, String basePath, String clientIp, boolean https) throws IOException {
        String mount = PATH + serverId;
        String rest = exchange.getRequestURI().getRawPath().substring(mount.length());
        String query = exchange.getRequestURI().getRawQuery();
        URI target = URI.create("http://127.0.0.1:" + port + (rest.isEmpty() ? "/" : rest) + (query == null ? "" : "?" + query));
        String prefix = basePath + mount;

        HttpRequest.Builder request = HttpRequest.newBuilder(target).timeout(Duration.ofMinutes(10));
        for (Map.Entry<String, List<String>> header : exchange.getRequestHeaders().entrySet()) {
            String name = header.getKey().toLowerCase(Locale.ROOT);
            if (DROPPED.contains(name) || name.startsWith("x-forwarded-") || name.equals("x-real-ip")) continue;
            for (String value : header.getValue()) request.header(header.getKey(), value);
        }
        String cookies = cookiesForPanel(exchange.getRequestHeaders().get("Cookie"), serverId);
        if (!cookies.isEmpty()) request.header("Cookie", cookies);
        request.header("X-Forwarded-Prefix", prefix).header("X-Forwarded-Proto", https ? "https" : "http");
        if (clientIp != null && clientIp.matches("[0-9A-Fa-f:.]{2,45}")) request.header("X-Forwarded-For", clientIp);
        // NeoDash has already refused requests that come from another site; the panel cannot judge it, it only knows its own port
        request.header("Sec-Fetch-Site", "same-origin");
        request.method(exchange.getRequestMethod(), body(exchange));

        HttpResponse<InputStream> response;
        try {
            response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException ex) {
            PROVEN.keySet().removeIf(key -> key.startsWith(port + "|"));
            return false;
        }
        try (InputStream in = response.body()) {
            response.headers().map().forEach((name, values) -> {
                if (!DROPPED.contains(name.toLowerCase(Locale.ROOT)) && !name.startsWith(":")) exchange.getResponseHeaders().put(name, new java.util.ArrayList<>(values));
            });
            for (String cookie : response.headers().allValues("Set-Cookie")) {
                exchange.getResponseHeaders().add("Set-Cookie", cookieForBrowser(cookie, serverId, prefix));
            }
            int status = response.statusCode();
            boolean empty = "HEAD".equalsIgnoreCase(exchange.getRequestMethod()) || status == 204 || status == 304;
            long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            exchange.sendResponseHeaders(status, empty || length == 0 ? -1 : Math.max(0, length));
            if (!empty && length != 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        out.write(buffer, 0, read);
                        out.flush();
                    }
                }
            }
        } finally {
            exchange.close();
        }
        return true;
    }

    private static HttpRequest.BodyPublisher body(HttpExchange exchange) {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        boolean chunked = exchange.getRequestHeaders().getFirst("Transfer-Encoding") != null;
        if (!chunked && (length == null || length.isBlank() || "0".equals(length.trim()))) return HttpRequest.BodyPublishers.noBody();
        HttpRequest.BodyPublisher stream = HttpRequest.BodyPublishers.ofInputStream(exchange::getRequestBody);
        try {
            return chunked ? stream : HttpRequest.BodyPublishers.fromPublisher(stream, Long.parseLong(length.trim()));
        } catch (NumberFormatException ex) {
            return stream;
        }
    }

    private static String mark(long serverId) {
        return "panel" + serverId + "_";
    }

    /** Only the cookies this panel has set, under their own names, and the language both programs share. */
    static String cookiesForPanel(List<String> headers, long serverId) {
        StringBuilder out = new StringBuilder();
        if (headers == null) return "";
        for (String header : headers) {
            for (String part : header.split(";")) {
                String cookie = part.trim();
                String own = cookie.startsWith(mark(serverId)) ? cookie.substring(mark(serverId).length()) : cookie.startsWith("dash_lang=") ? cookie : "";
                if (!own.isEmpty()) out.append(out.isEmpty() ? "" : "; ").append(own);
            }
        }
        return out.toString();
    }

    /** Renames a cookie of the panel and limits it to the panel's path, so it can never replace one of NeoDash or of another panel. */
    static String cookieForBrowser(String cookie, long serverId, String prefix) {
        StringBuilder out = new StringBuilder();
        String[] parts = cookie.split(";");
        out.append(mark(serverId)).append(parts[0].trim());
        for (int i = 1; i < parts.length; i++) {
            String attribute = parts[i].trim();
            String lower = attribute.toLowerCase(Locale.ROOT);
            if (!lower.startsWith("path=") && !lower.startsWith("domain=")) out.append("; ").append(attribute);
        }
        return out.append("; Path=").append(prefix).append('/').toString();
    }
}
