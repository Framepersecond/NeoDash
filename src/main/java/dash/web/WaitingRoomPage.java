package dash.web;

/** Shown to SSO users that still wait for MAIN_ADMIN approval. */
public class WaitingRoomPage {

    public static String render(String pendingUser) {
        String content = AuthUi.cardStart("hourglass_top", "Approval pending", "An administrator must approve your access before you can continue.")
                + "<div style=\"position:relative;display:flex;align-items:center;gap:14px;padding:16px;border-radius:24px;background:var(--scl)\">"
                + M3.avatar(pendingUser == null || pendingUser.isBlank() ? "?" : pendingUser, 0, 48, 20, 700, null)
                + "<div style=\"min-width:0\"><div style=\"font-weight:700;overflow:hidden;text-overflow:ellipsis\">" + M3.esc(pendingUser) + "</div>"
                + "<div style=\"font-size:13px;color:var(--onv)\">Identity verified via SSO</div></div></div>"
                + "<a href=\"/login\" data-m3-full class=\"m3b\" style=\"position:relative;height:56px;border-radius:28px;background:var(--p);color:var(--op);font-size:16px;font-weight:600;display:flex;align-items:center;justify-content:center;gap:8px;text-decoration:none\" style-active=\"border-radius:14px\"><span class=\"material-symbols-rounded\">arrow_back</span>Back to login</a>"
                + AuthUi.cardEnd();
        return HtmlTemplate.authPage("Waiting Room", content);
    }
}
