package dash.web;

/**
 * Server page tools: crash banner with a reviewed fix, web panel update/rollback, Minecraft upgrade with a
 * compatibility report, Java per server, internet reachability and the crash watchdog. Everything loads from
 * /fleet-ops/info, so the server page itself stays fast.
 */
public final class ServerToolsPanel {

    private ServerToolsPanel() {
    }

    public static String crashBanner() {
        return "<div id='nd-crash' data-i18n-dyn></div><div id='nd-job' data-i18n-dyn></div>";
    }

    public static String render(long serverId) {
        String panel = M3.section("hub", "Web panel", "<span id='nd-t-pkg'></span>",
                "<div style='font-size:13px;color:var(--onv)'>Install the newest panel build that matches this server's Minecraft version. The old jar is kept so you can go back.</div>"
                        + "<div style='display:flex;gap:8px;flex-wrap:wrap'>" + M3.button("tonal", "system_update", "Update web panel", "type='button' data-t='bridge-update'")
                        + M3.button("text", "undo", "Go back", "type='button' data-t='bridge-rollback' hidden") + "</div>");
        String upgrade = M3.section("upgrade", "Minecraft version", "<span id='nd-t-mc'></span>",
                "<div style='font-size:13px;color:var(--onv)'>Move this server to another Minecraft version. NeoDash checks every plugin and mod first, makes a full backup, and can undo it.</div>"
                        + "<div style='display:flex;gap:8px;flex-wrap:wrap;align-items:flex-end'><div style='flex:1 1 180px;min-width:0'>"
                        + Nd.field("Target version", "<select id='nd-t-ver'><option>Loading…</option></select>", null) + "</div>"
                        + M3.button("tonal", "fact_check", "Check compatibility", "type='button' data-t='plan'") + "</div>"
                        + "<div id='nd-t-plan'></div>"
                        + "<div style='display:flex;gap:8px;flex-wrap:wrap'>" + M3.button("text", "history", "Undo last upgrade", "type='button' data-t='upgrade-undo' hidden") + "</div>");
        String java = M3.section("coffee", "Java", "<span id='nd-t-java'></span>",
                "<div style='font-size:13px;color:var(--onv)'>Which Java starts this server. Auto picks the right one for its Minecraft version and installs it if needed.</div>"
                        + "<div style='display:flex;gap:8px;flex-wrap:wrap;align-items:flex-end'><div style='flex:1 1 180px;min-width:0'>"
                        + Nd.field("Java", "<select id='nd-t-javasel'><option value='auto'>Auto (recommended)</option><option value='21'>Java 21</option><option value='25'>Java 25</option><option value='custom'>Other path…</option></select>", null)
                        + "</div><div id='nd-t-javapath' hidden style='flex:2 1 220px;min-width:0'>" + Nd.field("Java binary", "<input id='nd-t-javabin' placeholder='/usr/lib/jvm/…/bin/java' spellcheck='false'>", null) + "</div>"
                        + M3.button("tonal", "check", "Apply", "type='button' data-t='java'") + "</div>");
        String reach = M3.section("public", "Can players reach it?", null,
                "<div style='font-size:13px;color:var(--onv)'>Checks the game port on this machine and from the internet (via api.mcsrvstat.us).</div>"
                        + "<div>" + M3.button("tonal", "travel_explore", "Test now", "type='button' data-t='reach'") + "</div><div id='nd-t-reach'></div>");
        String watchdog = M3.section("monitor_heart", "Watchdog", null,
                Nd.toggle("Restart after a crash", "Up to 3 times in 10 minutes. When NeoDash recognises the cause it suggests a fix instead and waits for you.", "watchdog", "nd-t-wd", true, true));
        return "<section id='nd-tools' data-i18n-dyn data-sid='" + serverId + "' style='display:flex;flex-direction:column;gap:12px'>"
                + "<div style='display:flex;align-items:center;gap:10px;padding:4px 4px 0'><span class='material-symbols-rounded' style='color:var(--p)'>construction</span><span style='font-size:18px;font-weight:700'>Server tools</span></div>"
                + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(340px,100%),1fr));gap:16px;align-items:start'>"
                + panel + upgrade + java + reach + watchdog
                + M3.section("delete_forever", "Delete server", null,
                "<div style='font-size:13px;color:var(--onv)'>Removes the server from NeoDash and deletes its folder. A last backup zip is kept in NeoDash's data folder (deleted-servers). Admins only.</div>"
                        + "<div>" + M3.button("danger", "delete_forever", "Delete server and files", "type='button' data-t='delete-files'") + "</div>")
                + "</div></section>"
                + script();
    }

    private static String script() {
        return """
                <script>(function(){
                var box=document.getElementById('nd-tools');if(!box)return;var sid=box.getAttribute('data-sid'),info=null,poll=0;
                function $(id){return document.getElementById(id);}
                function T(s){return window.__dashT?window.__dashT(s):s;}
                function esc(v){return String(v==null?'':v).replace(/[&<>"']/g,function(c){return{'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c];});}
                function chip(t,bg,fg){return '<span style="height:24px;padding:0 10px;border-radius:12px;background:'+bg+';color:'+fg+';font-size:11.5px;font-weight:700;display:inline-flex;align-items:center">'+esc(t)+'</span>';}
                function get(u){return fetch(u,{credentials:'same-origin',cache:'no-store'}).then(function(r){return r.json();});}
                function post(u,data){var b=new URLSearchParams(data||{});b.set('id',sid);return fetch(u,{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:b.toString()}).then(function(r){return r.json();});}
                function start(u,data,label){return post(u,data).then(function(j){if(!j.success){m3.toast(T(j.error||'Failed'));return;}m3.toast(T(label+' started'));load();});}
                function crash(c){var el=$('nd-crash');if(!c){el.innerHTML='';return;}
                  var fix=c.fix,title=fix?'Fix found for server crash':(c.startup?'Server failed to start':'Server crashed');
                  var auto={restarted:'The watchdog restarted it.',loop:'It crashed several times in a row, so the watchdog stopped restarting it.',off:'The watchdog is off for this server.',waiting:'The server stays off until you decide.',startup:'It stays off until the cause is fixed.'}[c.autoAction]||'';
                  var h='<section style="background:'+(fix?'var(--warnc)':'var(--ec)')+';color:'+(fix?'var(--onwarnc)':'var(--oec)')+';border-radius:32px;padding:20px 22px;display:flex;flex-direction:column;gap:12px">'
                    +'<div style="display:flex;gap:12px;align-items:flex-start"><span class="material-symbols-rounded" style="font-size:32px">'+(fix?'healing':'report')+'</span><div style="flex:1;min-width:0"><div style="font-size:20px;font-weight:750">'+title+'</div>'
                    +'<div style="font-size:14px;margin-top:2px"><span>'+esc(c.summary)+'</span> <span>'+esc(auto)+'</span></div><div style="font-size:12px;opacity:.8;margin-top:2px">'+new Date(c.at).toLocaleString()+'</div></div></div>';
                  if(fix){h+='<div style="background:color-mix(in srgb,currentColor 10%,transparent);border-radius:20px;padding:14px 16px;display:flex;flex-direction:column;gap:6px"><div style="font-weight:700">'+esc(fix.title)+'</div><div style="font-size:13px">'+esc(fix.explanation)+'</div>'
                    +'<ol style="margin:4px 0 0;padding-left:20px;font-size:13px">'+fix.steps.map(function(s){return '<li>'+esc(s)+'</li>';}).join('')+'</ol></div>';}
                  if(c.excerpt)h+='<details><summary style="cursor:pointer;font-size:13px;font-weight:600">Log lines</summary><pre style="margin:8px 0 0;max-height:180px;overflow:auto;white-space:pre-wrap;font:11px/16px JetBrains Mono,monospace;background:var(--bg);color:var(--on);border-radius:14px;padding:10px">'+esc(c.excerpt)+'</pre></details>';
                  h+='<div style="display:flex;gap:8px;flex-wrap:wrap;justify-content:flex-end">'+(info&&info.canManage?'<button type="button" data-t="crash-dismiss" style="height:40px;padding:0 16px;border:0;border-radius:20px;background:transparent;color:inherit;font-weight:600;cursor:pointer">Dismiss</button>'+(fix?'<button type="button" data-t="crash-fix" style="height:40px;padding:0 18px;border:0;border-radius:20px;background:var(--p);color:var(--op);font-weight:600;cursor:pointer">Apply fix and start</button>':''):'')+'</div></section>';
                  el.innerHTML=h;}
                var adding=false;function job(j){var el=$('nd-job'),none=$('nd-no-dash');if(!j){el.innerHTML='';return;}var run=j.state==='running';
                  if(none){if(!run&&adding&&j.state==='done'){location.reload();return;}none.hidden=run;if(run)adding=true;}
                  el.innerHTML='<section style="background:var(--scl);border-radius:28px;padding:16px 18px;display:flex;flex-direction:column;gap:8px"><div style="display:flex;align-items:center;gap:10px">'+(run?'<m3-loader size="28" color="var(--p)"></m3-loader>':'<span class="material-symbols-rounded" style="color:'+(j.state==='done'?'var(--ok)':'var(--e)')+'">'+(j.state==='done'?'check_circle':'error')+'</span>')
                    +'<b style="flex:1">'+esc(j.title)+'</b>'+(run?'':'<button type="button" data-t="job-close" style="height:32px;padding:0 12px;border:0;border-radius:16px;background:transparent;color:var(--p);font-weight:600;cursor:pointer">Close</button>')+'</div>'
                    +'<div style="font-size:13px">'+esc(run?(j.lines[j.lines.length-1]||'Working…'):j.message)+'</div><details><summary style="cursor:pointer;font-size:12px;color:var(--p)">Details</summary><pre style="margin:6px 0 0;max-height:160px;overflow:auto;white-space:pre-wrap;font:11px/16px JetBrains Mono,monospace">'+esc(j.lines.join('\\n'))+'</pre></details></section>';
                  clearTimeout(poll);if(run)poll=setTimeout(load,1500);}
                function load(){get('/fleet-ops/info?id='+sid).then(function(j){if(!j.success)return;var first=!info;info=j;
                  $('nd-t-pkg').innerHTML=j.bridgePackage?chip(j.bridgePackage,'var(--sc2)','var(--osc2)'):chip('none','var(--schh)','var(--onv)');
                  $('nd-t-mc').innerHTML=chip((j.type||'').charAt(0)+(j.type||'').slice(1).toLowerCase()+' '+(j.minecraft||'?'),'var(--sc2)','var(--osc2)');
                  $('nd-t-java').innerHTML=chip(j.java==='auto'?'Auto':(/^\\d+$/.test(j.java)?'Java '+j.java:'Custom'),'var(--sc2)','var(--osc2)');
                  box.querySelector('[data-t=bridge-rollback]').hidden=!j.bridgeRollback;box.querySelector('[data-t=upgrade-undo]').hidden=!j.upgradeBackup;
                  var wd=$('nd-t-wd'),sw=document.querySelector('[data-m3-checkbox="nd-t-wd"]');wd.checked=j.watchdog;if(sw){sw.classList.toggle('is-on',j.watchdog);sw.setAttribute('aria-checked',String(j.watchdog));}
                  if(!j.canManage)box.querySelectorAll('button,select,input').forEach(function(b){b.disabled=true;});
                  if(!j.bridgePackage)box.querySelector('[data-t=bridge-update]').disabled=true;var del=box.querySelector('[data-t=delete-files]');if(del)del.closest('section').hidden=!j.canDelete;
                  if(first){var jsel=$('nd-t-javasel');jsel.value=/^(auto|21|25)$/.test(j.java)?j.java:'custom';$('nd-t-javapath').hidden=jsel.value!=='custom';if(jsel.value==='custom')$('nd-t-javabin').value=j.java;loadVersions(j);}
                  crash(j.crash);job(j.job);});}
                function loadVersions(j){get('/api/install/assist/versions?type='+encodeURIComponent(j.type||'PAPER')).then(function(v){var sel=$('nd-t-ver');sel.innerHTML=(v.versions||[]).map(function(x){return '<option value="'+esc(x.id)+'"'+(x.id===j.minecraft?' disabled':'')+'>'+esc(x.id)+(x.id===j.minecraft?' (current)':'')+(x.note?' · beta':'')+'</option>';}).join('');var n=(v.versions||[]).find(function(x){return x.id!==j.minecraft&&!x.note;});if(n)sel.value=n.id;}).catch(function(){});}
                $('nd-t-javasel').addEventListener('change',function(){$('nd-t-javapath').hidden=this.value!=='custom';});
                $('nd-t-wd').addEventListener('change',function(){post('/fleet-ops/watchdog',{enabled:this.checked?'true':''}).then(function(j){m3.toast(T(j.watchdog?'Watchdog on':'Watchdog off'));});});
                document.addEventListener('click',function(e){var b=e.target.closest('[data-t]');if(!b||!box.isConnected)return;var t=b.getAttribute('data-t');
                  if(t==='job-close'){$('nd-job').innerHTML='';return;}
                  if(t==='bridge-update')m3.ask({icon:'system_update',title:T('Update the web panel?'),body:T('NeoDash installs the newest '+(info.bridgePackage||'panel')+' for Minecraft '+(info.minecraft||'?')+' and keeps the current jar for going back. A running server restarts to load it.'),cta:T('Update')}).then(function(ok){if(ok)start('/fleet-ops/bridge-update',{},'Panel update');});
                  if(t==='panel-install')m3.ask({icon:'download',title:T('Install Dash?'),body:T('NeoDash adds Dash to this server and connects it. A running server restarts to load it.'),cta:T('Install')}).then(function(ok){if(ok){adding=true;start('/fleet-ops/bridge-update',{},'Installation');}});
                  if(t==='bridge-rollback')m3.ask({icon:'undo',title:T('Go back to the previous panel?'),body:T('The jar that was installed before the last update comes back. A running server restarts.'),cta:T('Go back')}).then(function(ok){if(ok)start('/fleet-ops/bridge-rollback',{},'Rollback');});
                  if(t==='upgrade-undo')m3.ask({icon:'history',title:T('Undo the last upgrade?'),body:T('NeoDash stops the server and restores the backup '+info.upgradeBackup+' made right before the upgrade.'),cta:T('Undo'),danger:true}).then(function(ok){if(ok)start('/fleet-ops/upgrade-undo',{},'Undo');});
                  if(t==='java'){var v=$('nd-t-javasel').value;if(v==='custom')v=$('nd-t-javabin').value.trim();start('/fleet-ops/java',{java:v},'Java switch');}
                  if(t==='reach'){var out=$('nd-t-reach');out.innerHTML='<div style="display:flex;gap:8px;align-items:center;color:var(--onv);font-size:13px"><m3-loader size="22" color="var(--p)"></m3-loader>Testing…</div>';
                    get('/fleet-ops/reachability?id='+sid).then(function(r){var row=function(ok,txt){return '<div style="display:flex;gap:10px;align-items:flex-start;font-size:13px;padding:6px 0"><span class="material-symbols-rounded" style="font-size:20px;color:'+(ok===true?'var(--ok)':ok===false?'var(--e)':'var(--onv)')+'">'+(ok===true?'check_circle':ok===false?'cancel':'help')+'</span><span>'+txt+'</span></div>';};
                      out.innerHTML=row(r.localListening,r.localListening?'The server listens on port '+r.port+'.':'Nothing listens on port '+r.port+' – is the server running?')
                        +(r.internetError?row(null,'Internet test unavailable: '+esc(r.internetError)):row(r.internet,r.internet?'Reachable from the internet at <b>'+esc(r.publicIp)+':'+r.port+'</b>'+(r.players!=null?' · '+r.players+' online':'')+'.':'Not reachable from the internet at '+esc(r.publicIp)+':'+r.port+'. Open TCP port '+r.port+' in the firewall and forward it in your router.'));});}
                  if(t==='plan'){var ver=$('nd-t-ver').value,pl=$('nd-t-plan');pl.innerHTML='<div style="display:flex;gap:8px;align-items:center;color:var(--onv);font-size:13px"><m3-loader size="22" color="var(--p)"></m3-loader>Checking every plugin and mod against Minecraft '+esc(ver)+'…</div>';
                    get('/fleet-ops/upgrade-plan?id='+sid+'&version='+encodeURIComponent(ver)).then(function(p){if(!p.success){pl.innerHTML='<div style="color:var(--e)">'+esc(p.error)+'</div>';return;}
                      var icon={update:['upgrade','var(--p)'],keep:['check','var(--ok)'],panel:['hub','var(--p)'],disable:['block','var(--warn)'],'keep-risky':['warning','var(--warn)'],unknown:['help','var(--onv)']};
                      var rows=p.addons.map(function(a){var i=icon[a.action]||icon.unknown;return '<div style="display:flex;gap:10px;align-items:flex-start;padding:8px 10px;border-radius:14px;background:var(--bg)"><span class="material-symbols-rounded" style="font-size:20px;color:'+i[1]+'">'+i[0]+'</span><div style="min-width:0;flex:1"><div style="font-weight:600;overflow-wrap:anywhere">'+esc(a.name||a.file)+'</div><div style="font-size:12px;color:var(--onv)">'+esc(a.detail)+'</div></div></div>';}).join('');
                      var warn=[];if(p.downgrade)warn.push('This is a downgrade: worlds opened in a newer version may not load in an older one.');if(!p.javaFound)warn.push('Java '+p.javaMajor+' is installed automatically.');if(p.bridgePackage&&!p.bridgeSource)warn.push('No '+p.bridgePackage+' build for '+ver+' is published yet; the panel stays as it is.');
                      pl.innerHTML='<div style="display:flex;flex-direction:column;gap:8px">'+warn.map(function(w){return '<div style="padding:10px 12px;border-radius:14px;background:var(--warnc);color:var(--onwarnc);font-size:13px">'+esc(w)+'</div>';}).join('')
                        +'<div style="font-size:13px;color:var(--onv)">'+esc((p.type||'').charAt(0)+(p.type||'').slice(1).toLowerCase())+' '+esc(p.current||'?')+' → '+esc(p.target)+' · Java '+p.javaMajor+' · '+p.addons.length+' '+esc(p.addonsFolder)+'</div>'
                        +(rows||'<div style="font-size:13px;color:var(--onv)">No plugins or mods to check.</div>')
                        +'<label style="display:flex;gap:10px;align-items:center;font-size:13px;cursor:pointer"><input type="checkbox" id="nd-t-addons" checked style="width:20px;height:20px;accent-color:var(--p)">Update and disable '+esc(p.addonsFolder)+' as listed</label>'
                        +'<div style="display:flex;justify-content:flex-end"><button type="button" data-t="upgrade" data-ver="'+esc(ver)+'" style="height:44px;padding:0 20px;border:0;border-radius:22px;background:var(--p);color:var(--op);font-weight:600;cursor:pointer">Upgrade to '+esc(ver)+'</button></div></div>';});}
                  if(t==='upgrade'){var ver2=b.getAttribute('data-ver'),add=$('nd-t-addons').checked;var steps=['Full backup of the server','Stop the server','Download the new server files and the right Java','Update the web panel'].concat(add?['Update or disable plugins/mods as listed']:[]).concat(['Start it again if it was running']);m3.ask({icon:'upgrade',title:T('Upgrade to Minecraft '+ver2+'?'),body:steps.map(function(x,i){return (i+1)+'. '+T(x);}).join('\\n')+'\\n\\n'+T('"Undo last upgrade" restores the backup.'),cta:T('Upgrade')}).then(function(ok){if(ok)start('/fleet-ops/upgrade',{version:ver2,addons:add?'true':''},'Upgrade');});}
                  if(t==='crash-fix'){var f=info.crash&&info.crash.fix;if(!f)return;m3.ask({icon:'healing',title:T(f.title)+'?',body:T(f.explanation)+'\\n\\n'+f.steps.map(function(s,i){return (i+1)+'. '+T(s);}).join('\\n'),cta:T('Apply fix')}).then(function(ok){if(ok)start('/fleet-ops/crash-fix',{},'Fix crash');});}
                  if(t==='crash-dismiss')post('/fleet-ops/crash-dismiss').then(load);
                  if(t==='delete-files')m3.ask({icon:'delete_forever',title:T('Delete this server and its files?'),body:T('The server is stopped, zipped into the deleted-servers folder, and its folder is deleted. Type the server name to confirm.'),input:'line',inputLabel:T('Server name'),cta:T('Delete'),danger:true}).then(function(name){if(!name||typeof name!=='string')return;
                    var f=new URLSearchParams();f.set('id',sid);f.set('delete_files','true');f.set('confirm_name',name);fetch('/server/delete',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:f.toString()}).then(function(r){location.href=r.url||'/';});});});
                load();if(window.m3&&m3.every)m3.every(function(){if(!info||!info.job||info.job.state!=='running')load();},20000);
                })();</script>
                """;
    }
}
