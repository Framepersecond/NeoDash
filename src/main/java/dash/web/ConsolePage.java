package dash.web;

import dash.bridge.ServerStateCache;
import dash.data.DatabaseManager;

/** Live console of one fleet server (proxied through its Dash bridge) in the M3 design. */
public class ConsolePage {
    public static String render(long serverId, DatabaseManager.ServerRecord server) {
        return render(serverId, server, false);
    }

    /** {@code canConsole}: the user holds the console right of this server (history and favourites are shown). */
    public static String render(long serverId, DatabaseManager.ServerRecord server, boolean canConsole) {
        ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshot(serverId, server);
        String html = HtmlTemplate.statsHeader(snapshot, serverId)
                + "<section data-screen-label=\"Console\" style=\"background:var(--scl0);border-radius:32px;overflow:hidden;display:flex;flex-direction:column\">"
                + "<div style=\"display:flex;align-items:center;gap:10px;padding:16px 20px;flex-wrap:wrap\"><span class=\"material-symbols-rounded\" style=\"color:var(--p)\">terminal</span>"
                + "<span style=\"flex:1;font-size:16px;font-weight:600\">Live console</span>"
                + "<span id=\"console-state\" style=\"display:flex;align-items:center;gap:6px;font-size:12px;font-weight:600;color:var(--ok)\"><span style=\"width:8px;height:8px;border-radius:4px;background:currentColor;animation:m3pulse 2s infinite\"></span>Streaming</span></div>"
                + "<pre id=\"terminal-output\" style=\"margin:0;height:min(620px,calc(100dvh - 380px));min-height:280px;overflow-y:auto;padding:4px 20px 16px;font:13px/22px 'JetBrains Mono',monospace;color:var(--on);white-space:pre-wrap;word-break:break-word\">Loading console logs…</pre>"
                + (canConsole ? "<div style=\"padding:12px 12px 0;border-top:1px solid var(--olv)\">" + dash.qol.QolUi.consoleFavourites() + "</div>" : "")
                + "<div style=\"display:flex;gap:8px;padding:12px;" + (canConsole ? "" : "border-top:1px solid var(--olv)") + "\">"
                + "<label style=\"flex:1;min-width:0;display:flex;align-items:center;gap:8px;height:52px;border-radius:26px;background:var(--sch);padding:0 20px\"><span style=\"font:600 15px 'JetBrains Mono',monospace;color:var(--p)\">/</span>"
                + "<input type=\"text\" id=\"cmd-input\" autocomplete=\"off\" spellcheck=\"false\" placeholder=\"Enter a command…\" style=\"flex:1;min-width:0;border:0;background:none;outline:none;color:var(--on);font:14px 'JetBrains Mono',monospace;padding:0;box-shadow:none\"></label>"
                + (canConsole ? dash.qol.QolUi.consoleStarButton(52) : "")
                + "<button id=\"cmd-send\" type=\"button\" aria-label=\"Send command\" style=\"width:52px;height:52px;border-radius:26px;border:0;background:var(--p);color:var(--op);display:grid;place-items:center;cursor:pointer;flex:none\"><span class=\"material-symbols-rounded\">arrow_forward</span></button></div></section>"
                + (canConsole ? dash.qol.QolUi.consoleScript(String.valueOf(serverId), "cmd-input") : "")
                + "<script>(function(){\n"
                + "  const term=document.getElementById('terminal-output'),input=document.getElementById('cmd-input'),btn=document.getElementById('cmd-send'),state=document.getElementById('console-state');\n"
                + "  const sid=" + serverId + ";\n"
                + "  function setState(ok,text){if(!state)return;state.style.color=ok?'var(--ok)':'var(--e)';state.lastChild.textContent=text;}\n"
                + "  function loadLogs(){\n"
                + "    fetch('/api/proxy/console?id='+sid,{credentials:'same-origin',cache:'no-store'}).then(function(r){return r.ok?r.json():Promise.reject('HTTP '+r.status);}).then(function(data){\n"
                + "      if(Array.isArray(data)){var near=term.scrollHeight-term.scrollTop-term.clientHeight<80;term.textContent=data.join('\\n');if(near)term.scrollTop=term.scrollHeight;setState(true,'Streaming');}\n"
                + "      else{term.textContent='The bridge returned an unexpected format.';setState(false,'Error');}\n"
                + "    }).catch(function(e){setState(false,'Bridge unreachable');if(!term.textContent||term.textContent.indexOf('Loading')===0)term.textContent='Bridge error: '+e;});\n"
                + "  }\n"
                + "  m3.every(loadLogs,2000);loadLogs();\n"
                + "  function sendCmd(){var c=input.value.trim();if(!c)return;var fd=new URLSearchParams();fd.append('id',sid);fd.append('command',c);\n"
                + "    fetch('/api/proxy/console',{method:'POST',body:fd,credentials:'same-origin'}).then(function(r){if(!r.ok)m3.toast('The command was rejected.');else if(window.dashConsoleTools)window.dashConsoleTools.sent(c);input.value='';loadLogs();setTimeout(loadLogs,700);}).catch(function(){m3.toast('Request failed. Please try again.');});}\n"
                + "  btn.addEventListener('click',sendCmd);\n"
                + "  input.addEventListener('keydown',function(e){if(e.key==='Enter'){e.preventDefault();sendCmd();}});\n"
                + "  setTimeout(function(){input.focus({preventScroll:true});},300);\n"
                + "})();</script>";
        return HtmlTemplate.page("Console", "/console", html,
                new HtmlTemplate.Header("console", server == null ? "Console" : server.name(), "Live console", "/"));
    }
}
