package dash.web;

import java.nio.file.Path;

/**
 * "Install server": pick what to run, NeoDash fills in the rest (latest version, free ports, RAM, folder, bridge
 * secret), checks Java, finds modpacks and shows a plain-language progress view while it works.
 */
public class InstallServerPage {

    /** id, label, icon, one-line explanation, family (plugins|mods|vanilla), bridge package. */
    private static final String[][] TYPES = {
            {"PAPER", "Paper", "bolt", "Fast and stable. Runs plugins. The best choice for most servers.", "plugins", "Dash"},
            {"PURPUR", "Purpur", "auto_awesome", "Paper plus many extra gameplay settings.", "plugins", "Dash"},
            {"FABRIC", "Fabric", "texture", "Lightweight mods and modpacks.", "mods", "FabricDash"},
            {"QUILT", "Quilt", "layers", "Runs most Fabric mods, community-driven.", "mods", "FabricDash"},
            {"NEOFORGE", "NeoForge", "construction", "Big mods and classic modpacks.", "mods", "ForgeDash"},
            {"VANILLA", "Vanilla", "grass", "Pure Minecraft from Mojang. No plugins or mods.", "vanilla", ""},
            {"SPIGOT", "Spigot", "build", "Plugins, compiled locally with BuildTools (takes minutes).", "plugins", "Dash"},
            {"BUKKIT", "Bukkit", "history", "Legacy plugin server, also built with BuildTools.", "plugins", "Dash"},
            {"PUMPKIN", "Pumpkin", "nutrition", "Very fast server written in Rust. Runs some Paper plugins.", "plugins", "Dash"}};

    public static String render(long currentUserId, String message, String error, String warning, Path configuredServerRoot) {
        String root = configuredServerRoot == null ? "" : configuredServerRoot.toString().replace('\\', '/');
        StringBuilder cards = new StringBuilder();
        for (int i = 0; i < TYPES.length; i++) {
            String[] t = TYPES[i];
            cards.append("<label class='nd-type' data-family='").append(t[4]).append("' data-bridge='").append(t[5]).append("' data-label='").append(t[1]).append("'>")
                    .append("<input type='radio' name='server_type' value='").append(t[0]).append("'").append(i == 0 ? " checked" : "").append(" hidden>")
                    .append(M3.shapeIcon(i % 7, 44, "var(--sc2)", "var(--osc2)", t[2], 22, true))
                    .append("<span style='flex:1;min-width:0'><span style='display:flex;align-items:center;gap:6px;font-weight:700;font-size:15px'>").append(t[1])
                    .append(i == 0 ? M3.chip("Recommended", "primary") : "PUMPKIN".equals(t[0]) ? M3.chip("Experimental", "warn") : "").append("</span><span style='display:block;font-size:12.5px;line-height:17px;color:var(--onv);margin-top:2px'>")
                    .append(t[3]).append("</span></span><span class='material-symbols-rounded nd-type-check'>check_circle</span></label>");
        }

        String typeSection = M3.section("deployed_code", "1 · What do you want to run?", null,
                "<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(250px,100%),1fr));gap:8px'>" + cards + "</div>");

        String versionSection = M3.section("new_releases", "2 · Minecraft version", "<span id='nd-ver-state'>" + M3.chip("Loading…", "neutral") + "</span>",
                "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(220px,100%),1fr));gap:16px;align-items:start'>"
                        + Nd.field("Version", "<select id='nd-version' name='version' required><option value='26.3'>26.3</option></select>", null)
                        + "<div id='nd-java' style='min-height:48px;display:flex;align-items:center;gap:10px;padding:10px 14px;border-radius:16px;background:var(--bg);font-size:13px;color:var(--onv)'><span class='material-symbols-rounded'>coffee</span><span>Checking Java…</span></div>"
                        + "</div>"
                        + "<div id='nd-bt' hidden></div>"
                        + "<div id='nd-pk' hidden></div>"
                        + "<div id='nd-ver-beta' hidden>" + M3.banner("science", "Only beta builds exist for this Minecraft version yet. It usually works, but expect rough edges.", "warn") + "</div>");

        String placeSection = M3.section("folder_special", "3 · Name and place", null,
                "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(240px,100%),1fr));gap:16px'>"
                        + Nd.field("Server name", "<input type='text' id='nd-name' name='name' required maxlength='64' placeholder='My Survival Server' autocomplete='off'>", "Shown in NeoDash and in the panel.")
                        + Nd.field("Folder", "<input type='text' id='nd-dir' name='install_dir' required spellcheck='false' data-root='" + escapeHtml(root) + "'>", "Created inside " + (root.isBlank() ? "the server root" : escapeHtml(root)) + ".")
                        + "</div>");

        String resources = M3.section("memory", "4 · Memory and port", "<span id='nd-host'></span>",
                "<div style='display:flex;flex-direction:column;gap:6px'><div style='display:flex;justify-content:space-between;font-size:13px'><span style='font-weight:600'>Memory</span><span id='nd-ram-label' style='font-weight:700'>4 GB</span></div>"
                        + "<input type='range' id='nd-ram-range' min='1024' max='16384' step='512' value='4096' style='width:100%;accent-color:var(--p)'>"
                        + "<div style='font-size:12px;color:var(--onv)'>2–4 GB suits a few friends, 6–10 GB a modpack.</div></div>"
                        + "<input type='hidden' id='ram_mb' name='ram_mb' value='4096'>"
                        + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:16px'>"
                        + Nd.field("Game port", "<input type='number' id='nd-port' name='port' min='1' max='65535' required value='25565'>", "NeoDash picked a free one.")
                        + "</div>");

        String modpack = "<div id='modpack-section' hidden>" + M3.section("inventory_2", "Modpack (optional)", null,
                "<div style='font-size:13px;color:var(--onv)'>Search Modrinth and pick a pack, or leave it empty for a plain server.</div>"
                        + "<label style='display:flex;align-items:center;gap:8px;height:48px;padding:0 16px;border-radius:24px;border:1px solid var(--olv);color:var(--onv);box-sizing:border-box'><span class='material-symbols-rounded' style='font-size:20px'>search</span><input id='nd-mp-q' aria-label='Search modpacks' placeholder='Search modpacks, e.g. Fabulously Optimized' autocomplete='off' style='border:0;background:none;outline:none;color:var(--on);font-size:15px;flex:1;min-width:0;padding:0;box-shadow:none'></label>"
                        + "<div id='nd-mp-results' style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(260px,100%),1fr));gap:8px'></div>"
                        + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:16px'>"
                        + Nd.field("Modpack", "<input type='text' id='nd-mp-id' name='modpack_id' placeholder='slug or .mrpack URL' spellcheck='false'>", "Filled when you pick one above.")
                        + Nd.field("Pack version", "<input type='text' name='modpack_version' placeholder='latest'>", null) + "</div>"
                        + M3.banner("info", "Pack, loader and Minecraft version must match. NeoDash filters the search to your selection.", "info")) + "</div>";

        String bridge = "<div id='neobridge-section'>" + M3.section("hub", "Web panel on the server", null,
                Nd.toggle("Install the web panel", "Gives this server its own panel and one-click sign-in from NeoDash. Recommended.", "use_plugin_interface", "nd-bridge", true, true)
                        + "<div id='nd-bridge-state'></div>"
                        + "<details style='border-radius:20px;background:var(--bg);padding:0 16px'><summary style='cursor:pointer;padding:12px 0;font-weight:600;font-size:14px'>Bridge details</summary>"
                        + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:16px;padding-bottom:16px'>"
                        + Nd.field("Bridge port", "<input type='number' id='nd-bport' name='bridge_port' min='1' max='65535' value='8081'>", null)
                        + Nd.field("Bridge secret", "<input type='text' id='nd-secret' name='bridge_secret' autocomplete='off' spellcheck='false'>", "Generated for you. Keeps NeoDash and the server paired.")
                        + "</div></details>") + "</div>";

        String advanced = "<details style='background:var(--scl);border-radius:28px;padding:0 20px'><summary style='cursor:pointer;padding:16px 0;font-weight:600;display:flex;align-items:center;gap:10px'><span class='material-symbols-rounded' style='color:var(--p)'>tune</span>Advanced</summary>"
                + "<div style='padding-bottom:20px'>" + Nd.field("Custom download URL", "<input type='text' name='custom_download_url' placeholder='https://example.com/server.jar' spellcheck='false'>", "Only if you need a specific jar. Overrides the official download.") + "</div></details>";

        String summary = "<aside class='nd-summary' style='background:var(--pc);color:var(--opc);border-radius:32px;padding:24px;display:flex;flex-direction:column;gap:14px;position:relative;overflow:hidden'>"
                + M3.shapeSvg(4, 220, "currentColor", "position:absolute;right:-70px;top:-70px;opacity:.08;pointer-events:none;animation:m3spin 60s linear infinite")
                + "<div style='font-size:13px;font-weight:600;opacity:.85;position:relative'>You are about to install</div>"
                + "<div id='nd-sum-title' style='font-size:26px;line-height:32px;font-weight:750;position:relative'>Paper 26.3</div>"
                + "<div id='nd-sum-rows' style='display:flex;flex-direction:column;gap:6px;font-size:14px;position:relative'></div>"
                + "<label style='display:flex;gap:10px;align-items:center;min-height:48px;font-size:13px;line-height:18px;position:relative;cursor:pointer'><input type='checkbox' name='accept_eula' value='true' style='width:20px;height:20px;margin:0;flex:none;accent-color:var(--p)'>"
                + "<span>I accept the <a href='https://aka.ms/MinecraftEULA' target='_blank' rel='noopener' style='color:inherit;font-weight:700'>Minecraft EULA</a>. Every server needs this.</span></label>"
                + "<label style='display:flex;gap:10px;align-items:center;font-size:13px;position:relative;cursor:pointer'><input type='checkbox' name='start_after' value='true' checked style='width:20px;height:20px;margin:0;flex:none;accent-color:var(--p)'><span>Start the server when it is ready</span></label>"
                + "<button id='install-submit-btn' type='submit' style='position:relative;height:56px;border:0;border-radius:28px;background:var(--p);color:var(--op);font-size:16px;font-weight:700;display:flex;align-items:center;justify-content:center;gap:10px;cursor:pointer' style-active='border-radius:16px'><span class='material-symbols-rounded'>download</span>Install server</button>"
                + "</aside>";

        String content = "<style>"
                + ".nd-type{display:flex;align-items:center;gap:12px;padding:12px 14px;border-radius:24px;background:var(--bg);cursor:pointer;border:2px solid transparent;transition:border-color .2s,background .2s,border-radius .3s var(--exp)}"
                + ".nd-type:hover{background:var(--sch)}.nd-type:has(input:checked){border-color:var(--p);background:var(--sc2);border-radius:28px}"
                + ".nd-type .nd-type-check{color:var(--p);opacity:0;transform:scale(.6);transition:opacity .2s,transform .3s var(--exp)}.nd-type:has(input:checked) .nd-type-check{opacity:1;transform:none}"
                + ".nd-install-grid{display:grid;grid-template-columns:minmax(0,1fr) 340px;gap:16px;align-items:start}.nd-summary{position:sticky;top:8px}"
                + "@media(max-width:1100px){.nd-install-grid{grid-template-columns:1fr}.nd-summary{position:static}}"
                + ".nd-mp{display:flex;gap:10px;align-items:center;padding:10px;border-radius:20px;background:var(--bg);cursor:pointer;border:2px solid transparent;text-align:left;color:var(--on);font:inherit}.nd-mp:hover{background:var(--sch)}.nd-mp.is-on{border-color:var(--p);background:var(--sc2)}"
                + ".nd-step{display:flex;align-items:center;gap:12px;padding:8px 0;color:var(--onv)}.nd-step .material-symbols-rounded{font-size:22px}.nd-step.is-done{color:var(--on)}.nd-step.is-done .material-symbols-rounded{color:var(--ok)}.nd-step.is-active{color:var(--on);font-weight:700}"
                + "</style>"
                + "<div data-screen-label=\"Install server\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + Nd.notice(message, error)
                + (warning == null || warning.isBlank() ? "" : M3.banner("warning", escapeHtml(warning), "warn"))
                + "<div id='install-error-box' class='hidden'>" + M3.banner("error", "<span data-install-error></span>", "err") + "</div>"
                + "<form id='install-server-form' method='post' action='/installServer' class='nd-install-grid' style='margin:0'>"
                + "<div style='display:flex;flex-direction:column;gap:16px;min-width:0'>" + typeSection + versionSection + placeSection + resources + modpack + bridge + advanced + "</div>"
                + summary
                + "</form>"
                + progressModal()
                + "</div>"
                + script();
        return HtmlTemplate.page("Install server", "/installServer", content);
    }

    private static String progressModal() {
        String[][] steps = {{"prepare", "Preparing the folder"}, {"download", "Downloading the server"}, {"modpack", "Installing the modpack"},
                {"bridge", "Adding the web panel"}, {"configure", "Writing settings"}, {"register", "Adding it to NeoDash"}, {"start", "Starting"}};
        StringBuilder list = new StringBuilder();
        for (String[] step : steps) {
            list.append("<div class='nd-step' data-step='").append(step[0]).append("'><span class='material-symbols-rounded'>radio_button_unchecked</span><span>").append(step[1]).append("</span></div>");
        }
        return "<div id='install-progress-modal' class='hidden' style='position:fixed;inset:0;z-index:70;background:rgba(0,0,0,.45);align-items:center;justify-content:center;padding:24px'>"
                + "<div role='dialog' aria-modal='true' style='width:100%;max-width:520px;max-height:calc(100vh - 48px);overflow:auto;background:var(--sch);color:var(--on);border-radius:32px;padding:28px 24px 20px;display:flex;flex-direction:column;gap:12px;box-shadow:0 20px 60px rgba(0,0,0,.4);animation:m3pop .5s cubic-bezier(.38,1.21,.22,1)'>"
                + "<div style='display:flex;align-items:center;gap:16px'><m3-loader size='48' color='var(--p)'></m3-loader><div><div id='nd-prog-title' style='font-size:22px;font-weight:700'>Setting up your server</div><div id='nd-prog-time' style='font-size:13px;color:var(--onv)'>You can keep this open; it takes a minute or two.</div></div></div>"
                + "<div id='nd-steps' style='display:flex;flex-direction:column'>" + list + "</div>"
                + "<div id='nd-prog-now' style='font-size:12px;color:var(--onv);min-height:16px;overflow-wrap:anywhere'></div>"
                + "<details><summary style='cursor:pointer;font-size:13px;font-weight:600;color:var(--p)'>Show details</summary>"
                + "<pre id='install-progress-lines' style='margin:8px 0 0;max-height:200px;overflow-y:auto;border-radius:16px;background:var(--scl0);padding:12px 14px;font:12px/18px \"JetBrains Mono\",monospace;color:var(--on);white-space:pre-wrap'>Waiting to start…</pre></details>"
                + "</div></div>";
    }

    private static String script() {
        return "<script>(function(){var form=document.getElementById('install-server-form');if(!form)return;"
                + "var $=function(id){return document.getElementById(id);};var verSel=$('nd-version'),verState=$('nd-ver-state'),java=$('nd-java'),name=$('nd-name'),dir=$('nd-dir'),port=$('nd-port'),bport=$('nd-bport'),secret=$('nd-secret'),range=$('nd-ram-range'),ram=$('ram_mb');"
                + "var root=(dir.getAttribute('data-root')||'').replace(/\\/$/,''),dirTouched=false,suggested=false;"
                + "function esc(v){return String(v==null?'':v).replace(/[&<>\"']/g,function(c){return{'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;',\"'\":'&#39;'}[c];});}"
                + "function chip(t,tone){var c={ok:['var(--okc)','var(--onokc)'],warn:['var(--warnc)','var(--onwarnc)'],err:['var(--ec)','var(--oec)']}[tone]||['var(--schh)','var(--onv)'];return '<span style=\"height:24px;padding:0 10px;border-radius:12px;background:'+c[0]+';color:'+c[1]+';font-size:11.5px;font-weight:700;display:inline-flex;align-items:center\">'+esc(t)+'</span>';}"
                + "function type(){var r=form.querySelector('input[name=server_type]:checked');return r?r.value:'PAPER';}function card(){var r=form.querySelector('input[name=server_type]:checked');return r?r.closest('.nd-type'):null;}"
                + "function slug(v){return (v||'').toLowerCase().normalize('NFKD').replace(/[^a-z0-9]+/g,'-').replace(/^-+|-+$/g,'').slice(0,40)||'my-server';}"
                + "function syncDir(){if(!dirTouched)dir.value=(root?root+'/':'')+slug(name.value);summary();}"
                + "name.addEventListener('input',syncDir);dir.addEventListener('input',function(){dirTouched=true;summary();});"
                + "function gb(mb){return (mb/1024).toFixed(mb%1024?1:0)+' GB';}"
                + "function setRam(v){range.value=v;ram.value=v;$('nd-ram-label').textContent=gb(+v);}"
                + "range.addEventListener('input',function(){setRam(range.value);summary();});"
                + "function loadVersions(){var t=type();verState.innerHTML=chip('Loading…');fetch('/api/install/assist/versions?type='+t,{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){if(!j.success)throw new Error(j.error);"
                + "var cur=verSel.value;verSel.innerHTML=j.versions.map(function(v,i){return '<option value=\"'+esc(v.id)+'\" data-note=\"'+esc(v.note)+'\">'+esc(v.id)+(i===0?' (newest)':'')+(v.note?' · beta':'')+'</option>';}).join('');"
                + "var first=j.versions.find(function(v){return !v.note;})||j.versions[0];verSel.value=j.versions.some(function(v){return v.id===cur&&!v.note;})?cur:(first?first.id:'');verState.innerHTML=chip(j.versions.length===1?'1 version':j.versions.length+' versions','ok');onVersion();})"
                + ".catch(function(){verState.innerHTML=chip('Offline list','warn');onVersion();});}"
                + "function onVersion(){var o=verSel.options[verSel.selectedIndex];$('nd-ver-beta').hidden=!(o&&o.getAttribute('data-note'));suggest();summary();}"
                + "verSel.addEventListener('change',onVersion);"
                + "function suggest(){fetch('/api/install/assist/suggest?type='+type()+'&version='+encodeURIComponent(verSel.value),{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){if(!j.success)return;"
                + "if(!suggested){suggested=true;port.value=j.port;bport.value=j.bridgePort;if(!secret.value)secret.value=j.secret;if(j.ramMb)setRam(j.ramMb);if(j.hostRamMb>0){range.max=Math.max(2048,Math.floor(j.hostRamMb*0.8/512)*512);$('nd-host').innerHTML=chip(gb(j.hostRamMb)+' RAM'+(j.freeDiskGb>=0?' · '+j.freeDiskGb+' GB free':''));}}"
                + "java.innerHTML=j.javaFound?'<span class=\"material-symbols-rounded\" style=\"color:var(--ok)\">check_circle</span><span>Runs on Java '+j.javaMajor+' <span style=\"font-family:JetBrains Mono,monospace;font-size:11px;overflow-wrap:anywhere\">'+esc(j.javaBinary)+'</span></span>'"
                + ":'<span class=\"material-symbols-rounded\" style=\"color:var(--p)\">download</span><span>Java '+j.javaMajor+' is installed automatically.</span>';bridgeState(j.bridgeSource,j.panelRuns);summary();});}"
                + "var panelRuns=true;function bridgeState(src,runs){panelRuns=runs!==false;var c=card(),name=c?c.getAttribute('data-bridge'):'',el=$('nd-bridge-state');if(!name){el.innerHTML='';return;}if(runs===false){el.innerHTML='<div style=\"padding:12px 14px;border-radius:16px;background:var(--warnc);color:var(--onwarnc);font-size:13px\">The web panel needs Minecraft 1.21 or newer. This server is installed without it.</div>';return;}var where={library:'from the NeoDash bridge library',github:'from the official GitHub release',modrinth:'from Modrinth',bundled:'in this NeoDash'}[src];el.innerHTML=where?'<div style=\"display:flex;gap:10px;align-items:center;font-size:13px;color:var(--onv)\"><span class=\"material-symbols-rounded\" style=\"color:var(--ok)\">check_circle</span>'+esc(name)+' for '+esc(verSel.value)+' is available '+where+'.</div>':'<div style=\"display:flex;gap:10px;align-items:flex-start;padding:12px 14px;border-radius:16px;background:var(--warnc);color:var(--onwarnc);font-size:13px\"><span class=\"material-symbols-rounded\">info</span><span>No '+esc(name)+' build for Minecraft '+esc(verSel.value)+' is published yet. The server installs and runs normally; add the panel later by dropping the jar into Updates → Bridge library.</span></div>';}"
                + "function buildTools(){var bt=$('nd-bt'),t=type();if(t!=='SPIGOT'&&t!=='BUKKIT'){bt.hidden=true;return;}bt.hidden=false;fetch('/api/install/assist/buildtools',{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){"
                + "bt.innerHTML=j.pinned?'<div style=\"display:flex;gap:10px;align-items:center;font-size:13px;color:var(--onv)\"><span class=\"material-symbols-rounded\" style=\"color:var(--ok)\">verified_user</span>BuildTools is trusted (SHA-256 '+esc(j.sha256.slice(0,12))+'…). Builds take a few minutes.</div>'"
                + ":'<div style=\"display:flex;flex-direction:column;gap:10px;padding:14px 16px;border-radius:20px;background:var(--warnc);color:var(--onwarnc);font-size:13px\"><div><b>Spigot and Bukkit are compiled on this machine with BuildTools.</b> NeoDash only runs a BuildTools version you trusted. Tip: Paper runs Spigot plugins without compiling.</div><div><button type=\"button\" data-bt-check style=\"height:36px;padding:0 14px;border:0;border-radius:18px;background:var(--p);color:var(--op);font-weight:600;cursor:pointer\">Check BuildTools</button></div></div>';});}"
                + "$('nd-bt').addEventListener('click',function(e){var b=e.target.closest('[data-bt-check]');if(!b)return;b.disabled=true;b.textContent='Downloading…';fetch('/api/install/assist/buildtools-trust',{method:'POST',credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){if(!j.success){m3.toast(j.error||'Check failed');b.disabled=false;b.textContent='Check BuildTools';return;}"
                + "m3.ask({icon:'verified_user',title:'Trust this BuildTools?',body:'SHA-256 of the current BuildTools from hub.spigotmc.org:\\n'+j.sha256+'\\n\\nNeoDash will only run exactly this file.',cta:'Trust'}).then(function(ok){if(!ok){b.disabled=false;b.textContent='Check BuildTools';return;}fetch('/api/install/assist/buildtools-trust?sha256='+j.sha256,{method:'POST',credentials:'same-origin'}).then(function(r){return r.json();}).then(function(k){m3.toast(k.trusted?'BuildTools trusted':'BuildTools changed meanwhile, check again');buildTools();});});});});"
                + "var pkReady=false;function pumpkin(){var el=$('nd-pk');el.hidden=type()!=='PUMPKIN';if(el.hidden)return;el.textContent='';fetch('/api/install/assist/pumpkin',{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){if(!j.success)return;pkReady=j.ready;"
                + "var row=function(icon,text){return '<div style=\"display:flex;gap:10px;align-items:flex-start\"><span class=\"material-symbols-rounded\" style=\"font-size:20px\">'+icon+'</span><span style=\"min-width:0;overflow-wrap:anywhere\">'+esc(text)+'</span></div>';};"
                + "el.innerHTML='<div style=\"display:flex;flex-direction:column;gap:10px;padding:14px 16px;border-radius:20px;background:var(--warnc);color:var(--onwarnc);font-size:13px\">'+row('science','Pumpkin is experimental. It can crash, and many plugins do not work yet. Do not use it for a world you care about.')"
                + "+(j.missing?row('block',j.missing):j.ready?row('check_circle','Pumpkin was already built on this machine, so the installation is quick.'):row('build','NeoDash builds Pumpkin on this machine the first time. That takes several minutes, needs internet and 8 GB of free disk space.'))+'</div>';});}"
                + "function summary(){var c=card(),fam=c?c.getAttribute('data-family'):'plugins',bridgeName=c?c.getAttribute('data-bridge'):'';"
                + "$('nd-sum-title').textContent=(c?c.getAttribute('data-label'):'Server')+' '+(verSel.value||'');"
                + "var rows=[['memory',gb(+ram.value)+' memory'],['lan','Port '+port.value],['folder',dir.value||'—']];var mp=$('nd-mp-id').value.trim();if(mp&&!$('modpack-section').hidden)rows.push(['inventory_2','Modpack '+mp]);"
                + "if(bridgeName&&panelRuns&&$('nd-bridge').checked)rows.push(['hub',bridgeName+' web panel']);$('nd-sum-rows').innerHTML=rows.map(function(r){return '<div style=\"display:flex;gap:8px;align-items:center;min-width:0\"><span class=\"material-symbols-rounded\" style=\"font-size:18px\">'+r[0]+'</span><span style=\"overflow:hidden;text-overflow:ellipsis;white-space:nowrap\">'+esc(r[1])+'</span></div>';}).join('');}"
                + "port.addEventListener('input',summary);$('nd-bridge').addEventListener('change',summary);"
                + "function onType(){var c=card(),t=type(),mp=$('modpack-section'),b=$('neobridge-section');mp.hidden=!(t==='FABRIC'||t==='QUILT');b.hidden=!c.getAttribute('data-bridge');"
                + "b.querySelectorAll('input').forEach(function(i){i.disabled=b.hidden;});mp.querySelectorAll('input').forEach(function(i){i.disabled=mp.hidden;});buildTools();pumpkin();loadVersions();}"
                + "form.querySelectorAll('input[name=server_type]').forEach(function(r){r.addEventListener('change',onType);});"
                + "var mpTimer=0;$('nd-mp-q').addEventListener('input',function(){clearTimeout(mpTimer);var q=this.value.trim();mpTimer=setTimeout(function(){if(q.length<2){$('nd-mp-results').innerHTML='';return;}"
                + "fetch('/api/install/assist/modpacks?q='+encodeURIComponent(q)+'&loader='+type().toLowerCase()+'&version='+encodeURIComponent(verSel.value),{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){var hits=j.hits||[];"
                + "$('nd-mp-results').innerHTML=hits.length?hits.map(function(h){return '<button type=\"button\" class=\"nd-mp\" data-slug=\"'+esc(h.slug)+'\">'+(h.icon_url?'<img src=\"'+esc(h.icon_url)+'\" alt=\"\" style=\"width:40px;height:40px;border-radius:10px;flex:none\">':'<span class=\"material-symbols-rounded\" style=\"font-size:32px\">inventory_2</span>')+'<span style=\"min-width:0\"><span style=\"display:block;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis\">'+esc(h.title)+'</span><span style=\"font-size:12px;color:var(--onv);overflow:hidden;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical\">'+esc(h.description)+'</span></span></button>';}).join(''):'<div style=\"color:var(--onv);font-size:13px\">No modpack for '+esc(type())+' '+esc(verSel.value)+' matches.</div>';});},300);});"
                + "$('nd-mp-results').addEventListener('click',function(e){var b=e.target.closest('.nd-mp');if(!b)return;$('nd-mp-results').querySelectorAll('.nd-mp').forEach(function(x){x.classList.toggle('is-on',x===b);});$('nd-mp-id').value=b.getAttribute('data-slug');if((+ram.value)<6144)setRam(6144);summary();});"
                + "$('nd-mp-id').addEventListener('input',summary);"
                + "var modal=$('install-progress-modal'),out=$('install-progress-lines'),submit=$('install-submit-btn'),errorBox=$('install-error-box'),poller=null;"
                + "var order=['prepare','download','modpack','bridge','configure','register','start'];"
                + "function stepFor(l){if(/Starting the server/.test(l))return 'start';if(/Step 12:/.test(l))return 'register';if(/Step 1[01]:/.test(l))return 'configure';if(/Step 8:|Dash|FabricDash|ForgeDash/.test(l))return 'bridge';if(/Step [5-7]:|[Mm]odpack/.test(l))return 'modpack';if(/Step 4:|Downloading|Fetching|BuildTools|NeoForge|Pumpkin/.test(l))return 'download';if(/Step [1-3]:/.test(l))return 'prepare';return null;}"
                + "function paint(lines,done){var hasMp=!!$('nd-mp-id').value.trim()&&!$('modpack-section').hidden,hasBridge=!$('neobridge-section').hidden&&$('nd-bridge').checked,start=form.start_after.checked;"
                + "var cur='prepare';lines.forEach(function(l){var s=stepFor(l);if(s&&order.indexOf(s)>order.indexOf(cur))cur=s;});"
                + "document.querySelectorAll('.nd-step').forEach(function(el){var s=el.getAttribute('data-step'),i=order.indexOf(s),c=order.indexOf(cur),isDone=done||i<c;el.hidden=(s==='modpack'&&!hasMp)||(s==='bridge'&&!hasBridge)||(s==='start'&&!start);el.classList.toggle('is-done',isDone);el.classList.toggle('is-active',!isDone&&i===c);el.querySelector('.material-symbols-rounded').textContent=isDone?'check_circle':(i===c?'pending':'radio_button_unchecked');});"
                + "$('nd-prog-now').textContent=lines.length?lines[lines.length-1].replace(/^Step \\d+: /,''):'';}"
                + "function showError(msg){errorBox.querySelector('[data-install-error]').textContent=msg||'Installation failed. Please retry.';errorBox.classList.remove('hidden');errorBox.scrollIntoView({block:'nearest'});}"
                + "function reset(){if(poller){clearInterval(poller);poller=null;}modal.classList.add('hidden');modal.style.display='';submit.disabled=false;}"
                + "function poll(){fetch('/api/install/progress',{credentials:'same-origin'}).then(function(r){return r.ok?r.json():null;}).then(function(d){if(!d||!Array.isArray(d.lines))return;out.textContent=d.lines.join('\\n')||'Preparing…';out.scrollTop=out.scrollHeight;paint(d.lines,d.done&&!d.error);"
                + "if(d.done){clearInterval(poller);poller=null;if(d.error){reset();showError(d.error);}else{$('nd-prog-title').textContent='Done!';setTimeout(function(){location.href=d.redirect||'/';},700);}}}).catch(function(){});}"
                + "form.addEventListener('submit',function(e){e.preventDefault();errorBox.classList.add('hidden');if(!form.accept_eula.checked){showError('Please accept the Minecraft EULA first.');return;}if(!verSel.value){showError('Choose a Minecraft version.');return;}"
                + "modal.classList.remove('hidden');modal.style.display='flex';submit.disabled=true;$('nd-prog-time').textContent=type()==='PUMPKIN'&&!pkReady?'Building Pumpkin takes several minutes. You can close this page; NeoDash keeps working.':'You can keep this open; it takes a minute or two.';out.textContent='Starting…';paint([],false);"
                + "var data=new URLSearchParams();new FormData(form).forEach(function(v,k){data.append(k,v);});"
                + "fetch('/installServer',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:data.toString(),credentials:'same-origin'}).then(function(resp){if(resp.ok){poll();poller=setInterval(poll,1200);return;}return resp.json().then(function(p){reset();showError(p&&p.error);},function(){reset();showError();});}).catch(function(){reset();showError('Could not reach NeoDash.');});});"
                + "syncDir();onType();})();</script>";
    }

    private static String escapeHtml(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
