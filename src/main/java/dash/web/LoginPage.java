package dash.web;

/** NeoDash login screen in the "Dash M3 Expressive v2" design. */
public class LoginPage {

    /** Whether any passkey exists on this panel (set by the web server); the button stays hidden otherwise. */
    public static volatile java.util.function.BooleanSupplier passkeyAvailable = () -> false;

    public static String render() {
        return render("");
    }

    public static String render(String errorMessage) {
        String notice = errorMessage == null || errorMessage.isBlank() ? "" : AuthUi.notice("error", errorMessage, true);
        String content = AuthUi.cardStart("hub", "NeoDash Login", "Sign in to manage your server fleet.")
                + notice
                + "<form action=\"/action\" method=\"post\" id=\"login-form\" data-m3-full style=\"display:flex;flex-direction:column;gap:28px;margin:0;position:relative\">"
                + "<input type=\"hidden\" name=\"action\" value=\"login\">"
                + "<div style=\"display:flex;flex-direction:column;gap:20px\">"
                + AuthUi.field("Username", "<input id=\"username\" type=\"text\" name=\"username\" required autocomplete=\"username\" autofocus spellcheck=\"false\">")
                + AuthUi.field("Password", "<input id=\"password\" type=\"password\" name=\"password\" required autocomplete=\"current-password\">")
                + "</div>"
                + "<button type=\"submit\" id=\"login-btn\" style=\"height:64px;border-radius:32px;border:0;background:var(--p);color:var(--op);font-size:18px;font-weight:600;display:flex;align-items:center;justify-content:center;gap:12px;cursor:pointer\" style-active=\"border-radius:16px\"><span>Login</span><span class=\"material-symbols-rounded\">arrow_forward</span></button>"
                + "</form>"
                + passkeyButton()
                + AuthUi.cardEnd()
                + "<script>(function(){var f=document.getElementById('login-form'),b=document.getElementById('login-btn');if(!f||!b)return;var idle=b.innerHTML;f.addEventListener('submit',function(){b.style.pointerEvents='none';b.setAttribute('aria-busy','true');b.innerHTML='<m3-loader size=\"30\" color=\"currentColor\"></m3-loader><span>Signing in…</span>';});window.addEventListener('pageshow',function(e){if(e.persisted){b.style.pointerEvents='';b.removeAttribute('aria-busy');b.innerHTML=idle;}});})();</script>";
        return HtmlTemplate.authPage("Login", content);
    }

    private static String passkeyButton() {
        if (!passkeyAvailable.getAsBoolean()) {
            return "";
        }
        return "<button type=\"button\" id=\"passkey-btn\" hidden style=\"margin-top:12px;height:56px;width:100%;border-radius:28px;border:1px solid var(--ol);background:transparent;color:var(--p);font-size:15px;font-weight:600;display:flex;align-items:center;justify-content:center;gap:8px;cursor:pointer\" style-hover=\"background:var(--scl)\" style-active=\"border-radius:14px\">"
                + "<span class=\"material-symbols-rounded\" style=\"font-size:20px\">passkey</span>Sign in with a passkey</button>"
                + "<div id=\"passkey-msg\" role=\"alert\" hidden style=\"margin-top:12px;padding:14px 16px;border-radius:20px;background:var(--ec);color:var(--oec);font-weight:500\">The passkey was not accepted.</div>"
                + dash.mfa.PasskeyScript.SCRIPT
                + "<script>(function(){var b=document.getElementById('passkey-btn');if(!b||!window.DashPasskey||!DashPasskey.supported)return;b.hidden=false;"
                + "b.addEventListener('click',function(){b.disabled=true;document.getElementById('passkey-msg').hidden=true;DashPasskey.login().then(function(r){"
                + "if(!r||!r.ok){b.disabled=false;if(!r||r.reason!=='cancelled')document.getElementById('passkey-msg').hidden=false;}});});})();</script>";
    }
}
