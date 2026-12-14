package dash.web;

/** "Add existing server": point at a folder, NeoDash recognises the server and fills in the rest. */
public class CreateServerPage {

    public static String render(long currentUserId, String message, String error) {
        String folder = M3.section("folder_open", "1 · Where is the server?", null,
                "<div style='font-size:13px;color:var(--onv)'>The folder that contains server.properties or the server jar. NeoDash reads it and fills in everything it can.</div>"
                        + "<div style='display:flex;gap:8px;align-items:flex-start;flex-wrap:wrap'><div style='flex:1 1 280px;min-width:0'>"
                        + Nd.field("Server folder", "<input type='text' id='nd-path' name='path_to_dir' required placeholder='/home/mc/servers/survival' spellcheck='false' autocomplete='off'>", null)
                        + "</div>" + M3.button("tonal", "search", "Check folder", "type='button' id='nd-inspect'") + "</div>"
                        + "<div id='nd-inspect-out'></div>");

        String server = M3.section("dns", "2 · Server", null, Nd.grid(
                Nd.field("Name", "<input type='text' id='nd-name' name='name' required placeholder='My Survival'>", "Shown on the server card.")
                        + Nd.field("Game port", "<input type='number' id='nd-port' name='server_port' min='1' max='65535' placeholder='25565'>", "Read from server.properties.")
                        + Nd.wide(Nd.field("Start command", "<input type='text' id='nd-start' name='start_command' required placeholder='./start.sh' spellcheck='false'>", "Script or command that starts the server in this folder."))));

        String bridge = M3.section("hub", "3 · Web panel", "<span id='nd-bridge-chip'></span>",
                Nd.toggle("Dash, FabricDash or ForgeDash runs on this server", "Turn on to get the server's own panel and one-click sign-in from NeoDash.", "use_plugin_interface", "nd-bridge", false, true)
                        + "<div id='nd-bridge-fields' style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:16px'>"
                        + Nd.field("Panel port", "<input type='number' id='nd-dport' name='dash_port' min='1' max='65535' value='8080'>", "Web port of the panel on the server.")
                        + Nd.field("Bridge port", "<input type='number' id='nd-bport' name='bridge_port' min='1' max='65535' value='8081'>", "Usually the same as the panel port.")
                        + Nd.wide(Nd.field("Bridge secret", "<input type='password' id='nd-secret' name='bridge_secret' autocomplete='off' placeholder='From the panel config'>", "Found automatically when NeoDash can read the panel config."))
                        + "</div>");

        String advanced = "<details style='background:var(--scl);border-radius:28px;padding:0 20px'><summary style='cursor:pointer;padding:16px 0;font-weight:600;display:flex;align-items:center;gap:10px'><span class='material-symbols-rounded' style='color:var(--p)'>tune</span>Advanced: runner, address, HTTPS</summary>"
                + "<div style='display:flex;flex-direction:column;gap:16px;padding-bottom:20px'>" + Nd.grid(
                Nd.field("Runner", "<select name='runner_type'><option value='SCREEN'>Screen (recommended)</option><option value='DOCKER'>Docker container</option></select>", "How NeoDash starts and stops it.")
                        + Nd.field("IP address", "<input type='text' name='ip_address' value='127.0.0.1'>", "Where the server and its panel are reachable.")
                        + Nd.wide(Nd.field("Public panel URL", "<input type='text' name='public_url' placeholder='https://panel.example.com'>", "Only if the panel sits behind a domain with HTTPS.")))
                + Nd.toggle("Use the public HTTPS URL for sign-in", "One-click sign-in opens the public URL instead of http://ip:port.", "ssl_enabled", "ssl_enabled_toggle", false, true)
                + "</div></details>";

        String content = "<div data-screen-label=\"Add server\" style=\"display:flex;flex-direction:column;gap:16px;max-width:980px\">"
                + Nd.notice(message, error)
                + "<p style='margin:0 4px;font-size:14px;color:var(--onv)'>For a server that already exists on this machine. New server? Use "
                + "<a href='/installServer' style='color:var(--p);font-weight:600'>Install server</a>. Not sure where it is? <a href='/scan-servers' style='color:var(--p);font-weight:600'>Scan</a> finds it.</p>"
                + "<form id='nd-add-form' method='post' action='/createServer' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                + folder + server + bridge + advanced
                + Nd.actions(M3.linkButton("text", null, "Cancel", "/", null) + M3.button("filled", "add", "Add server", "id='nd-add-submit'"))
                + "</form></div>"
                + "<script>(function(){var $=function(id){return document.getElementById(id);};var path=$('nd-path'),out=$('nd-inspect-out'),timer=0,last='';if(!path)return;"
                + "function esc(v){return String(v==null?'':v).replace(/[&<>\"']/g,function(c){return{'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;',\"'\":'&#39;'}[c];});}"
                + "function setBridge(on){var cb=$('nd-bridge'),sw=document.querySelector('[data-m3-checkbox=\"nd-bridge\"]');cb.checked=on;if(sw){sw.classList.toggle('is-on',on);sw.setAttribute('aria-checked',String(on));}$('nd-bridge-fields').style.opacity=on?'1':'.5';}"
                + "$('nd-bridge').addEventListener('change',function(){$('nd-bridge-fields').style.opacity=this.checked?'1':'.5';});setBridge(false);"
                + "function card(bg,fg,icon,title,body){return '<div style=\"display:flex;gap:12px;align-items:flex-start;padding:14px 16px;border-radius:24px;background:'+bg+';color:'+fg+'\"><span class=\"material-symbols-rounded\" style=\"font-size:28px\">'+icon+'</span><div style=\"flex:1;min-width:0\"><div style=\"font-weight:700;font-size:16px\">'+title+'</div><div style=\"font-size:13px;line-height:18px;margin-top:2px\">'+body+'</div></div></div>';}"
                + "function inspect(force){var p=path.value.trim();if(!p||(!force&&p===last))return;last=p;out.innerHTML='<div style=\"display:flex;align-items:center;gap:10px;color:var(--onv)\"><m3-loader size=\"24\" color=\"var(--p)\"></m3-loader>Reading the folder…</div>';"
                + "fetch('/api/install/assist/inspect?path='+encodeURIComponent(p),{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){"
                + "if(!j.success){out.innerHTML=card('var(--ec)','var(--oec)','error','Could not read the folder',esc(j.error||''));return;}"
                + "if(!j.exists){out.innerHTML=card('var(--warnc)','var(--onwarnc)','folder_off','This folder does not exist','Check the path. To create a new server, use <a href=\"/installServer\" style=\"color:inherit;font-weight:700\">Install server</a>.');return;}"
                + "if(!j.minecraft){out.innerHTML=card('var(--ec)','var(--oec)','block','No Minecraft server here','NeoDash found no server.properties, server jar, loader libraries or world in this folder, so it cannot be added. Pick the folder that contains the server files.');return;}"
                + "var name=$('nd-name');if(!name.value)name.value=j.name;if(j.port)$('nd-port').value=j.port;if(j.startCommand&&!$('nd-start').value)$('nd-start').value=j.startCommand;"
                + "if(j.bridge){setBridge(true);if(j.panelPort)$('nd-dport').value=j.panelPort;if(j.bridgePort)$('nd-bport').value=j.bridgePort;if(j.bridgeSecret)$('nd-secret').value=j.bridgeSecret;$('nd-bridge-chip').innerHTML='<span style=\"height:24px;padding:0 10px;border-radius:12px;background:var(--okc);color:var(--onokc);font-size:11.5px;font-weight:700;display:inline-flex;align-items:center\">Detected</span>';}"
                + "var title=esc(j.type&&j.type!=='Unknown'?j.type:'Minecraft')+' server'+(j.version?' '+esc(j.version):'')+' found';"
                + "var body='Recognised by '+(j.evidence||[]).map(esc).join(', ')+'.'+(j.startCommand?'':' No start script was found; enter the start command below.')+(j.alreadyAdded?' <b>It is already in NeoDash.</b>':'');"
                + "out.innerHTML=card(j.alreadyAdded?'var(--warnc)':'var(--okc)',j.alreadyAdded?'var(--onwarnc)':'var(--onokc)',j.alreadyAdded?'info':'check_circle',title,body);"
                + "}).catch(function(){out.innerHTML=card('var(--ec)','var(--oec)','error','Could not check the folder','NeoDash did not answer.');});}"
                + "path.addEventListener('input',function(){clearTimeout(timer);timer=setTimeout(function(){inspect(false);},600);});path.addEventListener('blur',function(){inspect(false);});$('nd-inspect').addEventListener('click',function(){inspect(true);});"
                + "var ssl=$('ssl_enabled_toggle'),pub=document.querySelector('input[name=\"public_url\"]'),ip=document.querySelector('input[name=\"ip_address\"]');function sync(){pub.required=ssl.checked;ip.required=ssl.checked;}ssl.addEventListener('change',sync);sync();"
                + "})();</script>";
        return HtmlTemplate.page("Add server", "/createServer", content);
    }
}
