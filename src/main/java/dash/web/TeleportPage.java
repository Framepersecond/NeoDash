package dash.web;

public class TeleportPage {

    public static String render(String targetPlayerName) {
        String content = "<div data-screen-label=\"Teleport\" style=\"background:var(--scl);border-radius:32px;padding:8px;max-width:720px\">"
                + M3.empty("my_location", "Teleport from the server panel", "Teleport actions run on the server's Dash bridge. Open its Players tab for " + targetPlayerName + ".")
                + "<div style='display:flex;justify-content:center;padding:0 0 24px'>" + M3.linkButton("tonal", "dns", "Open servers", "/", null) + "</div></div>";
        return HtmlTemplate.page("Teleport", "/players", content);
    }
}
