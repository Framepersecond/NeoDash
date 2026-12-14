package dash.web;

public class PlayerProfilePage {

    public static String render(String playerName) {
        String content = "<div data-screen-label=\"Player Profile\" style=\"background:var(--scl);border-radius:32px;padding:8px;max-width:720px\">"
                + M3.empty("person", "Player profiles are per server", "Open the server " + playerName + " plays on, then use its Players tab.")
                + "<div style='display:flex;justify-content:center;padding:0 0 24px'>" + M3.linkButton("tonal", "dns", "Open servers", "/", null) + "</div></div>";
        return HtmlTemplate.page("Player Profile", "/players", content);
    }
}
