package dash.web;

import dash.GithubUpdater;
import dash.bridge.ServerStateCache;
import dash.data.DatabaseManager;

import java.util.List;

public final class UpdatesPage {

    private UpdatesPage() {
    }

    public static String render(long currentUserId,
            String currentNeoVersion,
            List<DatabaseManager.ServerRecord> servers,
            String message,
            String error) {
        String latestNeo = safeVersion(GithubUpdater.LATEST_NEODASH_VERSION);
        String currentNeo = safeVersion(currentNeoVersion);
        boolean neoUpdateAvailable = GithubUpdater.isVersionOutdated(currentNeo, latestNeo);
        boolean updateReady = GithubUpdater.UPDATE_READY;
        boolean canWriteUpdates = HtmlTemplate.can("dash.web.updates.write");

        StringBuilder rows = new StringBuilder();
        int index = 0;
        List<DatabaseManager.ServerRecord> list = servers == null ? List.of() : servers;
        int outdatedCount = 0;
        for (DatabaseManager.ServerRecord server : list) {
            ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshot(server.id(), server);
            String packageName = bridgePackageLabel(server);
            String currentBridge = safeVersion(snapshot.dashVersion());
            String latestBridge = switch (packageName) {
                case "FabricDash" -> safeVersion(GithubUpdater.LATEST_FABRICDASH_VERSION);
                case "ForgeDash" -> safeVersion(GithubUpdater.LATEST_FORGEDASH_VERSION);
                default -> safeVersion(GithubUpdater.LATEST_DASH_VERSION);
            };
            boolean outdated = GithubUpdater.isVersionOutdated(currentBridge, latestBridge);
            if (outdated) outdatedCount++;
            String sub = escapeHtml(packageName) + " · <span style='font-family:JetBrains Mono,monospace'>" + escapeHtml(currentBridge.isBlank() ? "not reported" : currentBridge)
                    + "</span> → <span style='font-family:JetBrains Mono,monospace'>" + escapeHtml(latestBridge.isBlank() ? "unknown" : latestBridge) + "</span>";
            rows.append(M3.row("dns", "<a href='/server?id=" + server.id() + "' style='color:inherit;text-decoration:none'>" + escapeHtml(server.name()) + "</a>", sub,
                    "<span style='display:flex;gap:8px;align-items:center;flex-wrap:wrap;justify-content:flex-end'>"
                            + (outdated ? M3.chip("Update available", "warn") : currentBridge.isBlank() ? M3.chip("Unknown", "neutral") : M3.chip("Up to date", "ok"))
                            + (canWriteUpdates && server.usePluginInterface() ? "<button type='button' data-bu='" + server.id() + "' data-bu-out='" + outdated + "' data-bu-name='" + escapeHtml(server.name())
                            + "' style='height:48px;padding:0 12px;border:0;border-radius:24px;background:var(--sc2);color:var(--osc2);font-size:12px;font-weight:600;cursor:pointer'>Update</button>" : "")
                            + "</span>",
                    M3.stackRadius(index++, list.size())));
        }
        if (list.isEmpty()) {
            rows.append(M3.empty("dns", "No servers yet", "Add a server to track its bridge version."));
        }

        String state = updateReady ? "Ready to apply" : neoUpdateAvailable ? "Update available" : "Up to date";
        String heroBg = updateReady ? "var(--okc)" : neoUpdateAvailable ? "var(--warnc)" : "var(--pc)";
        String heroFg = updateReady ? "var(--onokc)" : neoUpdateAvailable ? "var(--onwarnc)" : "var(--opc)";
        String actions = "<form method='post' action='/updates/check' style='margin:0'>" + M3.button("tonal", "refresh", "Check now", null) + "</form>"
                + (canWriteUpdates && neoUpdateAvailable && !updateReady ? "<form method='post' action='/updates/download' style='margin:0'>" + M3.button("filled", "download", "Download update", null) + "</form>" : "")
                + (canWriteUpdates && updateReady && HtmlTemplate.canControlSystem() ? "<form method='post' action='/updates/apply' style='margin:0' " + M3.confirm("restart_alt", "Apply update and restart NeoDash?", "The panel is unavailable for a few seconds. Managed servers keep running.", "Apply", false) + ">"
                + M3.button("filled", "restart_alt", "Apply & restart", null) + "</form>" : "");
        String content = "<div data-screen-label=\"Updates\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + Nd.notice(message, error)
                + "<section style='background:" + heroBg + ";color:" + heroFg + ";border-radius:48px 48px 48px 16px;padding:28px;display:flex;flex-wrap:wrap;align-items:center;gap:24px;position:relative;overflow:hidden'>"
                + M3.shapeSvg(5, 260, "currentColor", "position:absolute;right:-70px;top:-90px;opacity:.08;pointer-events:none;animation:m3spin 60s linear infinite")
                + "<div style='flex:1 1 280px;min-width:0;position:relative'><div style='font-size:13px;font-weight:600;opacity:.85'>NeoDash</div>"
                + "<div style='font-size:32px;line-height:40px;font-weight:700'>" + state + "</div>"
                + "<div style='font-size:14px;opacity:.9;margin-top:4px'>Installed <b style='font-family:JetBrains Mono,monospace'>" + escapeHtml(currentNeo.isBlank() ? "unknown" : currentNeo)
                + "</b> · latest <b style='font-family:JetBrains Mono,monospace'>" + escapeHtml(latestNeo.isBlank() ? "unknown" : latestNeo) + "</b></div></div>"
                + "<div style='display:flex;gap:8px;flex-wrap:wrap;position:relative'>" + actions + "</div></section>"
                + systemSection(currentNeo)
                + bridgeLibrary()
                + M3.section("hub", "Bridge packages", (outdatedCount > 0 ? M3.chip(outdatedCount + " outdated", "warn") : M3.chip("All current", "ok"))
                        + (canWriteUpdates ? "<button type='button' data-bu-all style='margin-left:8px;height:48px;padding:0 14px;border:0;border-radius:24px;background:var(--p);color:var(--op);font-size:12px;font-weight:600;cursor:pointer'>"
                        + (outdatedCount > 0 ? "Update all outdated" : "Reinstall all") + "</button>" : ""),
                "<div style='font-size:13px;color:var(--onv)'>Compared with the latest Dash, FabricDash and ForgeDash releases.</div>"
                        + "<div style='display:flex;flex-direction:column;gap:2px'>" + rows + "</div>")
                + "</div>";
        content += "<script>(function(){var T=function(s){return window.__dashT?window.__dashT(s):s;};function run(id){var b=new URLSearchParams();b.set('id',id);return fetch('/fleet-ops/bridge-update',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:b.toString()}).then(function(r){return r.json();});}"
                + "function wait(id){return new Promise(function(res){(function tick(){fetch('/fleet-ops/info?id='+id,{credentials:'same-origin',cache:'no-store'}).then(function(r){return r.json();}).then(function(j){if(j.job&&j.job.state==='running')setTimeout(tick,1500);else res(j.job||{});}).catch(function(){res({});});})();});}"
                + "document.querySelectorAll('[data-bu]').forEach(function(b){b.addEventListener('click',function(){var id=b.getAttribute('data-bu');m3.ask({icon:'system_update',title:T('Update the panel of '+b.getAttribute('data-bu-name')+'?'),body:T('NeoDash installs the panel build for this server\\'s Minecraft version, keeps the old jar for going back and restarts a running server.'),cta:T('Update')}).then(function(ok){if(!ok)return;b.disabled=true;b.textContent='Updating…';run(id).then(function(j){if(!j.success){m3.toast(T(j.error||'Failed'));b.disabled=false;b.textContent='Update';return;}return wait(id).then(function(r){m3.toast(T(r.message||'Done'));b.textContent=r.state==='done'?'Done':'Failed';});});});});});"
                + "var all=document.querySelector('[data-bu-all]');if(all)all.addEventListener('click',function(){var list=[].slice.call(document.querySelectorAll('[data-bu]'));var out=list.filter(function(b){return b.getAttribute('data-bu-out')==='true';});if(out.length)list=out;"
                + "m3.ask({icon:'system_update',title:T('Update '+list.length+' panels?'),body:T('One server after the other: matching panel build, old jar kept, running servers restart.'),cta:T('Update all')}).then(function(ok){if(!ok)return;all.disabled=true;var i=0,okc=0;(function next(){if(i>=list.length){m3.toast(T(okc+' of '+list.length+' panels updated'));all.disabled=false;return;}var b=list[i++],id=b.getAttribute('data-bu');b.textContent='Updating…';"
                + "run(id).then(function(j){if(!j.success){b.textContent='Failed';next();return;}wait(id).then(function(r){if(r.state==='done')okc++;b.textContent=r.state==='done'?'Done':'Failed';next();});});})();});});})();</script>";
        return HtmlTemplate.page("Updates", "/updates", content);
    }

    private static String bridgeLibrary() {
        if (!HtmlTemplate.can("dash.web.updates.write") || !HtmlTemplate.canControlSystem()) return "";
        java.nio.file.Path dir = dash.NeoDash.getDataRoot().resolve("bridges");
        java.util.List<java.nio.file.Path> jars = new java.util.ArrayList<>();
        try (var files = java.nio.file.Files.list(dir)) {
            files.filter(f -> f.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")).sorted().forEach(jars::add);
        } catch (java.io.IOException ignored) {
            // empty library
        }
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < jars.size(); i++) {
            String name = jars.get(i).getFileName().toString();
            long size = 0;
            try {
                size = java.nio.file.Files.size(jars.get(i));
            } catch (java.io.IOException ignored) {
            }
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            String what = lower.startsWith("fabricdash") ? "FabricDash · Fabric/Quilt" : lower.startsWith("forgedash") ? "ForgeDash · NeoForge" : "Dash · Paper/Purpur/Spigot";
            rows.append(M3.row("extension", "<span style='font-family:JetBrains Mono,monospace'>" + M3.esc(name) + "</span>", what + " · " + (size / 1024) + " KB",
                    "<button type='button' data-bl-del='" + M3.esc(name) + "' title='Remove' aria-label='Remove " + M3.esc(name) + "' style='width:48px;height:48px;border:0;border-radius:24px;background:transparent;color:var(--onv);display:grid;place-items:center;cursor:pointer'><span class='material-symbols-rounded' style='font-size:20px'>delete</span></button>",
                    M3.stackRadius(i, jars.size())));
        }
        if (jars.isEmpty()) {
            rows.append("<div style='font-size:13px;color:var(--onv);padding:4px'>Empty. NeoDash downloads panels from the official releases.</div>");
        }
        return M3.section("library_books", "Bridge library", M3.chip(jars.size() + (jars.size() == 1 ? " jar" : " jars"), "neutral"),
                "<div style='font-size:13px;color:var(--onv)'>Jars here are used first when NeoDash installs a server panel: handy offline, or for a Minecraft version that has no published release yet. Names: dash-4.5.jar, fabricdash-mc26.3-4.5.jar, forgedash-mc26.3-4.5.jar.</div>"
                        + "<div style='display:flex;flex-direction:column;gap:2px'>" + rows + "</div>"
                        + "<label style='display:flex;align-items:center;justify-content:center;gap:8px;height:48px;border:2px dashed var(--olv);border-radius:24px;cursor:pointer;color:var(--p);font-weight:600;position:relative' id='nd-bl-drop'><input type='file' id='nd-bl-file' accept='.jar' multiple style='position:absolute;width:1px;height:1px;opacity:0;overflow:hidden'><span class='material-symbols-rounded'>add</span>Add jars</label>"
                        + "<script>(function(){var drop=document.getElementById('nd-bl-drop'),file=document.getElementById('nd-bl-file');if(!drop)return;"
                        + "function send(list){var files=[].slice.call(list||[]);if(!files.length)return;var done=0,errs=[];files.forEach(function(f){fetch('/system/bridges/add?name='+encodeURIComponent(f.name),{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/java-archive'},body:f}).then(function(r){return r.json();}).then(function(j){if(!j.success)errs.push(f.name+': '+j.error);}).catch(function(){errs.push(f.name);}).then(function(){if(++done===files.length){if(errs.length)m3.toast(errs[0]);else m3.toast(files.length+' jar'+(files.length>1?'s':'')+' added');m3.go(location.pathname);}});});}"
                        + "file.addEventListener('change',function(){send(file.files);file.value='';});['dragenter','dragover'].forEach(function(n){drop.addEventListener(n,function(e){e.preventDefault();drop.style.background='var(--sc2)';});});"
                        + "['dragleave','drop'].forEach(function(n){drop.addEventListener(n,function(e){e.preventDefault();drop.style.background='';});});drop.addEventListener('drop',function(e){send(e.dataTransfer.files);});"
                        + "document.querySelectorAll('[data-bl-del]').forEach(function(b){b.addEventListener('click',function(){var n=b.getAttribute('data-bl-del');m3.ask({icon:'delete',title:'Remove '+n+'?',body:'New installs download the panel from the official release again.',cta:'Remove',danger:true}).then(function(ok){if(!ok)return;fetch('/system/bridges/delete?name='+encodeURIComponent(n),{method:'POST',credentials:'same-origin'}).then(function(){m3.go(location.pathname);});});});});})();</script>");
    }

    private static String systemSection(String currentNeo) {
        if (!HtmlTemplate.canControlSystem()) {
            return M3.banner("lock", "Uploading a NeoDash jar, restarting and stopping NeoDash is reserved for the main admin and the people they trusted with it.", "info");
        }
        dash.ManualUpdate.Staged staged = dash.ManualUpdate.staged();
        java.nio.file.Path jar = dash.ManualUpdate.runningJar();
        String stagedJson = staged == null ? "null" : "{\"version\":" + M3.json(staged.version()) + ",\"size\":" + staged.size() + ",\"sha256\":" + M3.json(staged.sha256())
                + ",\"compare\":" + dash.ManualUpdate.compare(staged.version(), dash.ManualUpdate.runningVersion()) + "}";
        String upload = M3.section("upload_file", "Manual update", null,
                "<div style='font-size:13px;color:var(--onv)'>Got a NeoDash jar from a release page or a colleague? Drop it here. NeoDash checks that it really is NeoDash before anything changes.</div>"
                        + "<label id='nd-up-drop' style='position:relative;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:8px;min-height:150px;border:2px dashed var(--olv);border-radius:28px;padding:20px;text-align:center;cursor:pointer;transition:background .2s,border-color .2s'>"
                        + "<input id='nd-up-file' type='file' accept='.jar,application/java-archive' style='position:absolute;width:1px;height:1px;opacity:0;overflow:hidden'>"
                        + "<span class='material-symbols-rounded' style='font-size:40px;color:var(--p)'>deployed_code_update</span>"
                        + "<span style='font-weight:600'>Drop NeoDash-x.y.z.jar here</span><span style='font-size:13px;color:var(--onv)'>or click to choose a file · max 256 MB</span></label>"
                        + "<div id='nd-up-progress' hidden style='height:8px;border-radius:4px;background:var(--sch);overflow:hidden'><div style='height:100%;width:100%;transform:scaleX(0);transform-origin:left;background:var(--p);border-radius:4px;transition:transform .2s var(--std)'></div></div>"
                        + "<div id='nd-up-result' hidden></div>");
        String process = M3.section("power_settings_new", "NeoDash process", M3.chip("v" + (currentNeo.isBlank() ? dash.ManualUpdate.runningVersion() : currentNeo), "neutral"),
                M3.row("deployed_code", "Running jar", jar == null ? "Not running from a jar (development mode)" : "<span style='font-family:JetBrains Mono,monospace'>" + M3.esc(jar.toString()) + "</span>", null, M3.stackRadius(0, 2))
                        + M3.row("info", "Restart behaviour", "Restart exits with code 1 so systemd or Docker starts NeoDash again. Stop exits with code 0; with systemd (Restart=on-failure) it stays off, Docker's unless-stopped policy starts it again.", null, M3.stackRadius(1, 2))
                        + "<div style='display:flex;gap:8px;flex-wrap:wrap;justify-content:flex-end'>"
                        + M3.button("text", "stop_circle", "Stop NeoDash", "type='button' data-nd-system='stop'")
                        + M3.button("tonal", "restart_alt", "Restart NeoDash", "type='button' data-nd-system='restart'") + "</div>");
        return "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(440px,100%),1fr));gap:16px;align-items:start'>" + upload + process + "</div>"
                + "<script>(function(){var staged=" + stagedJson + ";var drop=document.getElementById('nd-up-drop'),file=document.getElementById('nd-up-file'),prog=document.getElementById('nd-up-progress'),out=document.getElementById('nd-up-result');if(!drop)return;"
                + "function esc(v){return String(v).replace(/[&<>\"']/g,function(c){return{'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;',\"'\":'&#39;'}[c];});}"
                + "function size(b){return b>1048576?(b/1048576).toFixed(1)+' MB':Math.round(b/1024)+' KB';}"
                + "function show(j){var tone=j.compare>0?['var(--okc)','var(--onokc)','Newer than the running version']:j.compare===0?['var(--sc2)','var(--osc2)','Same version as the running one']:['var(--warnc)','var(--onwarnc)','Older than the running version (downgrade)'];"
                + "out.hidden=false;out.innerHTML='<div style=\"display:flex;flex-direction:column;gap:12px;padding:16px;border-radius:24px;background:'+tone[0]+';color:'+tone[1]+'\"><div style=\"display:flex;align-items:center;gap:12px\"><span class=\"material-symbols-rounded\" style=\"font-size:32px\">verified</span><div style=\"flex:1;min-width:0\"><div style=\"font-size:18px;font-weight:700\">NeoDash '+esc(j.version)+'</div><div style=\"font-size:13px\">'+tone[2]+' · '+size(j.size)+'</div><div style=\"font:11px JetBrains Mono,monospace;opacity:.8;overflow-wrap:anywhere\">SHA-256 '+esc(j.sha256)+'</div></div></div>'"
                + "+'<div style=\"display:flex;gap:8px;flex-wrap:wrap;justify-content:flex-end\"><button type=\"button\" data-up=\"discard\" style=\"height:48px;padding:0 16px;border:0;border-radius:24px;background:transparent;color:inherit;font-weight:600;cursor:pointer\">Discard</button><button type=\"button\" data-up=\"install\" style=\"height:48px;padding:0 16px;border:1px solid currentColor;border-radius:24px;background:transparent;color:inherit;font-weight:600;cursor:pointer\">Install only</button><button type=\"button\" data-up=\"install-restart\" style=\"height:48px;padding:0 18px;border:0;border-radius:24px;background:var(--p);color:var(--op);font-weight:600;cursor:pointer\">Install &amp; restart</button></div></div>';}"
                + "function post(u){return fetch(u,{method:'POST',credentials:'same-origin'}).then(function(r){return r.json();});}"
                + "function waitBack(title){var o=document.createElement('div');o.style.cssText='position:fixed;inset:0;z-index:90;background:color-mix(in srgb,var(--bg) 82%,transparent);backdrop-filter:blur(8px);display:flex;align-items:center;justify-content:center;padding:24px';"
                + "o.innerHTML='<div style=\"background:var(--sch);border-radius:32px;padding:32px;max-width:420px;width:100%;display:flex;flex-direction:column;align-items:center;gap:16px;text-align:center\"><m3-loader size=\"56\" color=\"var(--p)\"></m3-loader><div style=\"font-size:22px;font-weight:700\">'+title+'</div><div data-wait-msg style=\"color:var(--onv)\">NeoDash is starting again. This page reloads by itself.</div></div>';document.body.appendChild(o);"
                + "var t0=Date.now(),down=false;(function tick(){fetch('/login',{cache:'no-store'}).then(function(r){if(r.ok&&(down||Date.now()-t0>8000)){location.reload();}else setTimeout(tick,1000);}).catch(function(){down=true;setTimeout(tick,1000);});if(Date.now()-t0>120000){o.querySelector('[data-wait-msg]').textContent='This takes longer than usual. Check that the NeoDash service is set to restart automatically.';}})();}"
                + "function upload(f){if(!f)return;if(!/\\.jar$/i.test(f.name)){m3.toast('Please choose a .jar file');return;}prog.hidden=false;out.hidden=true;var bar=prog.firstChild,x=new XMLHttpRequest();x.open('POST','/system/update/upload');x.setRequestHeader('Content-Type','application/java-archive');"
                + "x.upload.onprogress=function(e){if(e.lengthComputable)bar.style.transform='scaleX('+(e.loaded/e.total)+')';};x.onload=function(){prog.hidden=true;bar.style.transform='scaleX(0)';var j={};try{j=JSON.parse(x.responseText);}catch(_){}if(j.success){staged=j;show(j);}else{out.hidden=false;out.innerHTML='<div style=\"padding:14px 16px;border-radius:20px;background:var(--ec);color:var(--oec);display:flex;gap:10px;align-items:center\"><span class=\"material-symbols-rounded\">error</span><span>'+esc(j.error||'Upload failed')+'</span></div>';}};x.onerror=function(){prog.hidden=true;m3.toast('Upload failed');};x.send(f);}"
                + "file.addEventListener('change',function(){upload(file.files[0]);file.value='';});"
                + "['dragenter','dragover'].forEach(function(n){drop.addEventListener(n,function(e){e.preventDefault();drop.style.background='var(--sc2)';drop.style.borderColor='var(--p)';});});"
                + "['dragleave','drop'].forEach(function(n){drop.addEventListener(n,function(e){e.preventDefault();drop.style.background='';drop.style.borderColor='';});});"
                + "drop.addEventListener('drop',function(e){upload(e.dataTransfer.files[0]);});"
                + "out.addEventListener('click',function(e){var b=e.target.closest('[data-up]');if(!b)return;var a=b.getAttribute('data-up');"
                + "if(a==='discard'){post('/system/update/discard').then(function(){out.hidden=true;staged=null;});return;}"
                + "m3.ask({icon:'deployed_code_update',title:a==='install'?'Install NeoDash '+staged.version+'?':'Install NeoDash '+staged.version+' and restart?',body:a==='install'?'The new jar replaces the current one and is used from the next restart. The old jar is kept as NeoDash-previous.jar.':'The panel is unavailable for a few seconds. Managed Minecraft servers keep running.',cta:a==='install'?'Install':'Install & restart'}).then(function(ok){if(!ok)return;"
                + "post('/system/update/install').then(function(j){if(!j.success){m3.toast(j.error||'Install failed');return;}if(a==='install'){out.innerHTML='<div style=\"padding:14px 16px;border-radius:20px;background:var(--okc);color:var(--onokc);display:flex;gap:10px;align-items:center\"><span class=\"material-symbols-rounded\">check_circle</span><span>NeoDash '+esc(j.version)+' is installed. Restart NeoDash to use it.</span></div>';return;}"
                + "post('/system/restart').then(function(){waitBack('Restarting NeoDash');});});});});"
                + "document.querySelectorAll('[data-nd-system]').forEach(function(b){b.addEventListener('click',function(){var stop=b.getAttribute('data-nd-system')==='stop';"
                + "m3.ask({icon:stop?'stop_circle':'restart_alt',title:stop?'Stop NeoDash?':'Restart NeoDash?',body:stop?'The panel goes offline until someone starts the NeoDash service again. Minecraft servers keep running.':'The panel is unavailable for a few seconds. Minecraft servers keep running.',cta:stop?'Stop':'Restart',danger:stop}).then(function(ok){if(!ok)return;"
                + "post(stop?'/system/stop':'/system/restart').then(function(j){if(!j.success){m3.toast(j.error||'Not allowed');return;}if(stop){document.body.innerHTML='<div style=\"min-height:100vh;display:flex;align-items:center;justify-content:center;font:600 20px Roboto Flex,sans-serif;color:var(--on);background:var(--bg)\">NeoDash was stopped.</div>';}else waitBack('Restarting NeoDash');});});});});"
                + "if(staged)show(staged);})();</script>";
    }

    private static String safeVersion(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim();
        if (normalized.equalsIgnoreCase("unknown")) {
            return "";
        }
        return normalized;
    }

    private static String bridgePackageLabel(DatabaseManager.ServerRecord server) {
        if (server == null) {
            return "Dash";
        }
        String combined = (server.name() == null ? "" : server.name()) + " "
                + (server.pathToDir() == null ? "" : server.pathToDir()) + " "
                + (server.startCommand() == null ? "" : server.startCommand());
        String lower = combined.toLowerCase();
        if (lower.contains("neoforge") || lower.contains("forge")) {
            return "ForgeDash";
        }
        if (lower.contains("fabric") || lower.contains("quilt")) {
            return "FabricDash";
        }
        return "Dash";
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
}
