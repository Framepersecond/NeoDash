package dash.web;

public class PluginsPage {

    public static String render() {
        String content = "<div data-screen-label=\"Plugins\" style=\"background:var(--scl);border-radius:32px;padding:8px;max-width:720px\">"
                + M3.empty("extension", "Plugins live on each server", "Open a server and choose the Plugins tab to manage its plugins or mods.")
                + "<div style='display:flex;justify-content:center;padding:0 0 24px'>" + M3.linkButton("tonal", "dns", "Open servers", "/", null) + "</div></div>";
        return HtmlTemplate.page("Plugins", "/plugins", content);
    }
}
