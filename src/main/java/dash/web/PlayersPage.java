package dash.web;

import dash.bridge.BridgeApiClient;
import dash.bridge.ServerStateCache;
import dash.data.DatabaseManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

public class PlayersPage {

    public static String render(long serverId, DatabaseManager.ServerRecord server) {
        return render(serverId, server, false);
    }

    /** {@code canConsole}: the user holds the console right of this server, so the bulk actions are offered. */
    public static String render(long serverId, DatabaseManager.ServerRecord server, boolean canConsole) {
        List<PlayerView> players = List.of();
        String error = "";

        if (server == null) {
            error = "Server not found.";
        } else {
            try {
                BridgeApiClient client = new BridgeApiClient();
                BridgeApiClient.BridgeResponse response = client.get(server, "players").join();
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    players = parsePlayersArray(response.body());
                } else {
                    error = "Bridge API returned HTTP " + response.statusCode() + ".";
                }
            } catch (CompletionException ex) {
                Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                error = "Bridge request failed: " + safeMessage(cause.getMessage());
            } catch (Exception ex) {
                error = "Bridge request failed: " + safeMessage(ex.getMessage());
            }
        }

        boolean bulk = canConsole && dash.qol.QolPlatform.Holder.current() != null && !players.isEmpty();
        String playerRows = renderPlayerCards(players, bulk);
        long onlineCount = players.stream().filter(PlayerView::online).count();
        ServerStateCache.ServerStateSnapshot headerStats = ServerStateCache.getSnapshot(serverId, server);
        String content = HtmlTemplate.statsHeader(headerStats, serverId)
                + "<div data-screen-label=\"Players\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + "<div style=\"display:flex;align-items:center;gap:12px;flex-wrap:wrap\">"
                + M3.chip(onlineCount + " online", onlineCount > 0 ? "ok" : "neutral") + M3.chip(players.size() + " shown", "neutral")
                + "<span style=\"flex:1\"></span>"
                + "<label class=\"m3-grow-m\" style=\"display:flex;align-items:center;gap:8px;height:48px;padding:0 16px;border-radius:24px;border:1px solid var(--ol);flex:1 1 220px;max-width:320px;min-width:0;color:var(--onv);box-sizing:border-box\"><span class=\"material-symbols-rounded\" style=\"font-size:20px\">person_search</span>"
                + "<input id=\"nd-pl-q\" autocomplete=\"off\" placeholder=\"Search players…\" style=\"border:0;background:none;outline:none;color:var(--on);font-size:15px;flex:1;min-width:0;padding:0;box-shadow:none\"></label></div>"
                + (bulk ? dash.qol.QolUi.bulkBar(String.valueOf(serverId), true, true, true) : "")
                + (error == null || error.isBlank()
                    ? M3.banner("check_circle", "Bridge connection OK · " + onlineCount + " online, " + players.size() + " including linked accounts.", "ok")
                    : M3.banner("error", escapeHtml(error), "err"))
                + "<div id=\"nd-pl-grid\" style=\"display:grid;grid-template-columns:repeat(auto-fill,minmax(min(340px,100%),1fr));gap:16px\">" + playerRows + "</div>"
                + "</div>" + skinScript();
        return HtmlTemplate.page("Players", "/players", content,
                new HtmlTemplate.Header("players", server == null ? "Players" : server.name(), "Players on this server", "/"));
    }

    private static String renderPlayerCards(List<PlayerView> players, boolean bulk) {
        if (players == null || players.isEmpty()) {
            return "<div style=\"grid-column:1/-1;background:var(--scl);border-radius:32px;padding:8px\">" + M3.empty("group_off", "No players online", "Players appear here as soon as they join.") + "</div>";
        }
        StringBuilder rows = new StringBuilder();
        for (PlayerView player : players) {
            String name = escapeHtml(player.name());
            String uuid = escapeHtml(player.uuid());
            String[] pal = M3.AV[Math.floorMod(M3.indexFor(player.name()), M3.AV.length)];
            rows.append("<article data-pl-name=\"").append(escapeHtml((player.name() + " " + player.uuid()).toLowerCase(java.util.Locale.ROOT)))
                    .append("\" style=\"background:var(--scl);border-radius:28px;padding:20px;display:flex;flex-direction:column;gap:16px;transition:border-radius .3s var(--std),background .2s\" style-hover=\"border-radius:32px;background:var(--scn)\">")
                    .append("<div style=\"display:flex;align-items:center;gap:14px\">")
                    .append(bulk ? dash.qol.QolUi.bulkCheckbox(player.name()) : "")
                    .append("<button type=\"button\" class=\"skin-preview\" data-skin-uuid=\"").append(uuid).append("\" data-skin-name=\"").append(name)
                    .append("\" title=\"3D skin preview\" aria-label=\"Preview skin of ").append(name).append("\" style=\"position:relative;width:64px;height:64px;flex:none;border:0;padding:0;background:none;cursor:zoom-in\">")
                    .append(M3.shapeSvg(M3.indexFor(player.name()), 64, pal[0], "position:absolute;inset:0"))
                    .append("<span style=\"position:absolute;inset:0;display:grid;place-items:center;font-weight:800;font-size:24px;color:").append(pal[1]).append("\">")
                    .append(escapeHtml(player.name().isEmpty() ? "?" : player.name().substring(0, 1).toUpperCase(java.util.Locale.ROOT))).append("</span>")
                    .append("<img data-m3-head=\"").append(name).append("\" data-m3-uuid=\"").append(uuid).append("\" alt=\"\" style=\"position:absolute;left:16px;top:16px;width:32px;height:32px;border-radius:7px;image-rendering:pixelated;box-shadow:0 1px 3px rgba(0,0,0,.35);opacity:0;transition:opacity .3s\">")
                    .append("<span style=\"position:absolute;right:2px;bottom:2px;width:16px;height:16px;border-radius:8px;background:").append(player.online() ? "var(--ok)" : "var(--ol)").append(";border:3px solid var(--scl)\"></span></button>")
                    .append("<div style=\"flex:1;min-width:0\"><div style=\"display:flex;align-items:center;gap:8px;flex-wrap:wrap\"><span style=\"font-size:17px;font-weight:650\">").append(name).append("</span>")
                    .append(player.online() ? M3.chip("Online", "ok") : M3.chip("Offline", "neutral")).append("</div>")
                    .append("<div style=\"font:12px 'JetBrains Mono',monospace;color:var(--onv);white-space:nowrap;overflow:hidden;text-overflow:ellipsis\" title=\"").append(uuid).append("\">").append(uuid).append("</div></div></div>");
            if (!player.linkedUser().isBlank()) {
                rows.append("<a href=\"/users\" class=\"m3b\" style=\"align-self:flex-start;height:28px;padding:0 12px;border-radius:14px;background:var(--tc);color:var(--otc);font-size:12px;font-weight:700;display:flex;align-items:center;gap:6px\"><span class=\"material-symbols-rounded\" style=\"font-size:16px\">link</span>Dash user ")
                        .append(escapeHtml(player.linkedUser())).append("</a>");
            }
            rows.append("<div style=\"display:grid;grid-template-columns:1fr 1fr;gap:8px\">")
                    .append(stat("WORLD", player.world())).append(stat("PING", player.ping())).append("</div></article>");
        }
        return rows.toString();
    }

    private static String stat(String label, String value) {
        return "<div style=\"background:var(--bg);border-radius:16px;padding:10px 12px;min-width:0\"><div style=\"font-size:11px;font-weight:600;letter-spacing:.5px;color:var(--onv)\">" + label
                + "</div><div style=\"font-size:14px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis\">" + escapeHtml(value) + "</div></div>";
    }

    private static String skinScript() {
        return "<script>(function(){var q=document.getElementById('nd-pl-q'),grid=document.getElementById('nd-pl-grid');\n"
                + "if(q)q.addEventListener('input',function(){var t=q.value.trim().toLowerCase();[].forEach.call(grid.querySelectorAll('[data-pl-name]'),function(c){c.style.display=!t||c.getAttribute('data-pl-name').indexOf(t)>=0?'':'none';});});\n"
                + "if(grid)grid.addEventListener('click',function(e){var b=e.target.closest('.skin-preview');if(!b)return;e.preventDefault();open(b.getAttribute('data-skin-uuid'),b.getAttribute('data-skin-name'));});\n"
                + "function open(uuid,name){var host=document.getElementById('m3-root')||document.body,scrim=document.createElement('div'),wrap=document.createElement('div'),viewer=null;\n"
                + " scrim.style.cssText='position:absolute;inset:0;background:rgba(0,0,0,.45);z-index:60;animation:m3fade .25s';wrap.style.cssText='position:absolute;inset:0;z-index:61;display:flex;align-items:center;justify-content:center;padding:24px;pointer-events:none';\n"
                + " wrap.innerHTML='<div role=\"dialog\" aria-modal=\"true\" aria-labelledby=\"pl-skin-title\" style=\"pointer-events:auto;width:100%;max-width:360px;background:var(--sch);border-radius:32px;padding:20px;display:flex;flex-direction:column;align-items:center;gap:12px;box-shadow:0 20px 60px rgba(0,0,0,.4);animation:m3pop .5s cubic-bezier(.38,1.21,.22,1)\"><div data-n style=\"font-size:22px;font-weight:700\"></div><canvas width=\"280\" height=\"340\" style=\"cursor:grab;touch-action:none\"></canvas><img hidden alt=\"\" style=\"max-height:320px;image-rendering:pixelated\"><button type=\"button\" data-x style=\"height:40px;padding:0 18px;border:0;border-radius:20px;background:var(--p);color:var(--op);font-weight:600;cursor:pointer\">Close</button></div>';\n"
                + " wrap.querySelector('[data-n]').textContent=name;host.appendChild(scrim);host.appendChild(wrap);\n"
                + " m3.skin3d({canvas:wrap.querySelector('canvas'),img:wrap.querySelector('img'),name:name,uuid:/^[0-9a-f-]{32,36}$/i.test(uuid||'')?uuid:'',width:280,height:340}).then(function(v){viewer=v;});\n"
                + " var opener=document.activeElement;function close(){if(viewer){try{viewer.dispose();}catch(_){}}document.removeEventListener('keydown',key);var rm=m3.reduced();if(!rm&&wrap.firstChild.animate){wrap.firstChild.animate([{opacity:1,transform:'none'},{opacity:0,transform:'scale(.92)'}],{duration:160,easing:'cubic-bezier(.3,0,1,1)',fill:'forwards'});scrim.animate([{opacity:1},{opacity:0}],{duration:160,fill:'forwards'});setTimeout(function(){scrim.remove();wrap.remove();},160);}else{scrim.remove();wrap.remove();}if(opener&&opener.focus&&opener.isConnected)opener.focus({preventScroll:true});}function key(e){if(e.key==='Escape')close();}\n"
                + " document.addEventListener('keydown',key);scrim.addEventListener('click',close);wrap.querySelector('[data-x]').addEventListener('click',close);m3.onLeave(close);}\n"
                + "})();</script>";
    }

    private static List<PlayerView> parsePlayersArray(String json) {
        List<PlayerView> players = new ArrayList<>();
        if (json == null) {
            return players;
        }

        String trimmed = json.trim();
        if (trimmed.isBlank() || "[]".equals(trimmed)) {
            return players;
        }
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            return players;
        }

        String body = trimmed.substring(1, trimmed.length() - 1).trim();
        if (body.isEmpty()) {
            return players;
        }

        for (String item : splitTopLevelEntries(body)) {
            String entry = item.trim();
            if (entry.isEmpty()) {
                continue;
            }
            if (entry.startsWith("{") && entry.endsWith("}")) {
                players.add(parsePlayerObject(entry));
            } else if (entry.startsWith("\"") && entry.endsWith("\"")) {
                String name = unescapeJsonString(entry.substring(1, entry.length() - 1));
                players.add(new PlayerView(name, "-", "-", "-", "", true));
            }
        }
        return players;
    }

    private static List<String> splitTopLevelEntries(String body) {
        List<String> entries = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            current.append(c);

            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            } else if (c == ',' && depth == 0) {
                current.setLength(current.length() - 1);
                entries.add(current.toString());
                current.setLength(0);
            }
        }

        if (!current.isEmpty()) {
            entries.add(current.toString());
        }
        return entries;
    }

    private static PlayerView parsePlayerObject(String objectJson) {
        Map<String, String> fields = parseFlatJsonObject(objectJson);

        String name = firstNonBlank(fields.get("name"), fields.get("player"), fields.get("username"), "Unknown");
        String uuid = firstNonBlank(fields.get("uuid"), "-");
        String world = firstNonBlank(fields.get("world"), fields.get("level"), "-");
        String ping = firstNonBlank(fields.get("ping"), fields.get("latency"), "-");
        String linkedUser = firstNonBlank(fields.get("linkeduser"), fields.get("linked_user"));
        boolean online = !"false".equalsIgnoreCase(fields.get("online"));

        return new PlayerView(name, uuid, world, ping, linkedUser, online);
    }

    private static Map<String, String> parseFlatJsonObject(String objectJson) {
        Map<String, String> fields = new LinkedHashMap<>();
        String inner = objectJson.substring(1, objectJson.length() - 1).trim();
        if (inner.isEmpty()) {
            return fields;
        }

        List<String> pairs = splitTopLevelEntries(inner);
        for (String pair : pairs) {
            int sep = indexOfTopLevelColon(pair);
            if (sep <= 0) {
                continue;
            }

            String rawKey = pair.substring(0, sep).trim();
            String rawValue = pair.substring(sep + 1).trim();
            if (rawKey.length() < 2 || !rawKey.startsWith("\"") || !rawKey.endsWith("\"")) {
                continue;
            }

            String key = unescapeJsonString(rawKey.substring(1, rawKey.length() - 1)).toLowerCase();
            String value = normalizeJsonValue(rawValue);
            fields.put(key, value);
        }

        return fields;
    }

    private static int indexOfTopLevelColon(String value) {
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (!inString && c == ':') {
                return i;
            }
        }
        return -1;
    }

    private static String normalizeJsonValue(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return "";
        }
        String v = rawValue.trim();
        if ("null".equals(v)) {
            return "";
        }
        if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) {
            return unescapeJsonString(v.substring(1, v.length() - 1));
        }
        return v;
    }

    private static String unescapeJsonString(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                sb.append(c);
                continue;
            }

            char next = value.charAt(++i);
            switch (next) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (i + 4 < value.length()) {
                        String hex = value.substring(i + 1, i + 5);
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                            i += 4;
                        } catch (NumberFormatException ex) {
                            sb.append('u').append(hex);
                            i += 4;
                        }
                    } else {
                        sb.append('u');
                    }
                }
                default -> sb.append(next);
            }
        }
        return sb.toString();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static String safeMessage(String message) {
        return message == null || message.isBlank() ? "Unknown error" : message;
    }

    private static String escapeHtml(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private record PlayerView(String name, String uuid, String world, String ping, String linkedUser, boolean online) {
    }

    private static String urlPath(String value) {
        return java.net.URLEncoder.encode(value == null ? "" : value, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }
}
