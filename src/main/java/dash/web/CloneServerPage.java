package dash.web;

/**
 * "Clone server": copies a managed server into a new instance (new folder, name, ports and bridge secret). The copy
 * runs in the background; progress is shown with the same dialog and progress feed as "Install server".
 */
public final class CloneServerPage {

    private CloneServerPage() {
    }

    /** What the page shows about the source server and the suggested values for the copy. */
    public record Source(long id, String name, String path, String runnerType, String startCommand, boolean running,
                         boolean bridge, String suggestedName, String suggestedFolder, int suggestedPort,
                         int suggestedBridgePort, String serverRoot) {
    }

    public static String render(Source s, String message, String error) {
        String source = M3.section("dns", "Source", null,
                "<div style='display:flex;flex-direction:column;gap:2px'>"
                        + Nd.kv("Server", M3.esc(s.name()), 0, 4)
                        + Nd.kv("Folder", "<span style='font:12px \"JetBrains Mono\",monospace'>" + M3.esc(s.path()) + "</span>", 1, 4)
                        + Nd.kv("Runner and start command", M3.esc(s.runnerType()) + " · <span style='font:12px \"JetBrains Mono\",monospace'>" + M3.esc(s.startCommand()) + "</span>", 2, 4)
                        + Nd.kv("Size of the copy", "<span id='nd-cl-size'>Measuring…</span>", 3, 4)
                        + "</div>"
                        + (s.running() ? "<div id='nd-cl-running'>" + M3.banner("warning", "This server is running. Stop it first for a consistent copy, or tick \"Copy anyway\" below.", "warn") + "</div>" : ""));

        String target = M3.section("content_copy", "Copy", null, Nd.grid(
                Nd.field("Name", "<input type='text' id='nd-cl-name' name='name' required maxlength='64' value='" + M3.esc(s.suggestedName()) + "'>", "Shown on the server card.")
                        + Nd.field("Game port", "<input type='number' id='nd-cl-port' name='server_port' min='1' max='65535' value='" + s.suggestedPort() + "'>", "A free port; written to the copy's server.properties.")
                        + (s.bridge() ? Nd.field("Bridge port", "<input type='number' id='nd-cl-bport' name='bridge_port' min='1' max='65535' value='" + s.suggestedBridgePort() + "'>",
                        "The copy's panel gets this port and a new bridge secret.") : "")
                        + Nd.wide(Nd.field("Folder", "<input type='text' id='nd-cl-dir' name='target' required spellcheck='false' autocomplete='off' data-root='" + M3.esc(s.serverRoot()) + "' value='" + M3.esc(s.suggestedFolder()) + "'>",
                        "A new folder" + (s.serverRoot().isBlank() ? "" : " inside " + M3.esc(s.serverRoot())) + ". Logs, crash reports and caches are not copied.")))
                        + Nd.toggle("Copy the worlds", "Off: the copy starts with a fresh world.", "include_worlds", "nd-cl-worlds", true, true)
                        + (s.running() ? Nd.toggle("Copy anyway (may be inconsistent)", "The server keeps writing while it is copied; the copied world can be damaged.", "copy_running", "nd-cl-force", false, true) : ""));

        String content = "<div data-screen-label=\"Clone server\" style=\"display:flex;flex-direction:column;gap:16px;max-width:980px\">"
                + Nd.notice(message, error)
                + "<div id='nd-cl-error' class='hidden'>" + M3.banner("error", "<span data-cl-error></span>", "err") + "</div>"
                + "<p style='margin:0 4px;font-size:14px;color:var(--onv)'>Makes a second server from this one: the files are copied into a new folder, the copy gets its own ports"
                + (s.bridge() ? " and a new bridge secret" : "") + ", and NeoDash takes over the runner, the start command and the memory settings.</p>"
                + "<form id='nd-cl-form' method='post' action='/server/clone' style='display:flex;flex-direction:column;gap:16px;margin:0' data-id='" + s.id() + "'>"
                + "<input type='hidden' name='id' value='" + s.id() + "'>"
                + source + target
                + Nd.actions(M3.linkButton("text", null, "Cancel", "/", null) + M3.button("filled", "content_copy", "Clone server", "id='nd-cl-submit'"))
                + "</form>"
                + progressModal()
                + "</div>"
                + SCRIPT;
        return HtmlTemplate.page("Clone server", "/server/clone", content);
    }

    private static String progressModal() {
        String[][] steps = {{"check", "Checking size and free space"}, {"copy", "Copying the files"}, {"configure", "Writing new ports and secret"}, {"register", "Adding it to NeoDash"}};
        StringBuilder list = new StringBuilder();
        for (String[] step : steps) {
            list.append("<div class='nd-step' data-step='").append(step[0]).append("'><span class='material-symbols-rounded'>radio_button_unchecked</span><span>").append(step[1]).append("</span></div>");
        }
        return "<style>.nd-step{display:flex;align-items:center;gap:12px;padding:8px 0;color:var(--onv)}.nd-step .material-symbols-rounded{font-size:22px}.nd-step.is-done{color:var(--on)}.nd-step.is-done .material-symbols-rounded{color:var(--ok)}.nd-step.is-active{color:var(--on);font-weight:700}</style>"
                + "<div id='nd-cl-modal' class='hidden' style='position:fixed;inset:0;z-index:70;background:rgba(0,0,0,.45);align-items:center;justify-content:center;padding:24px'>"
                + "<div role='dialog' aria-modal='true' aria-labelledby='nd-cl-title' style='width:100%;max-width:520px;max-height:calc(100vh - 48px);overflow:auto;background:var(--sch);color:var(--on);border-radius:32px;padding:28px 24px 20px;display:flex;flex-direction:column;gap:12px;box-shadow:0 20px 60px rgba(0,0,0,.4);animation:m3pop .5s cubic-bezier(.38,1.21,.22,1)'>"
                + "<div style='display:flex;align-items:center;gap:16px'><m3-loader size='48' color='var(--p)'></m3-loader><div><div id='nd-cl-title' style='font-size:22px;font-weight:700'>Cloning the server</div><div style='font-size:13px;color:var(--onv)'>Large worlds take a while; you can keep this open.</div></div></div>"
                + "<div style='display:flex;flex-direction:column'>" + list + "</div>"
                + "<div id='nd-cl-now' style='font-size:12px;color:var(--onv);min-height:16px;overflow-wrap:anywhere'></div>"
                + "<details><summary style='cursor:pointer;font-size:13px;font-weight:600;color:var(--p)'>Show details</summary>"
                + "<pre id='nd-cl-lines' style='margin:8px 0 0;max-height:200px;overflow-y:auto;border-radius:16px;background:var(--scl0);padding:12px 14px;font:12px/18px \"JetBrains Mono\",monospace;color:var(--on);white-space:pre-wrap'>Waiting to start…</pre></details>"
                + "</div></div>";
    }

    private static final String SCRIPT = """
            <script>(function(){
            var form=document.getElementById('nd-cl-form');if(!form)return;
            var $=function(id){return document.getElementById(id);};
            var T=function(s){return window.__dashT?window.__dashT(s):s;};
            var id=form.getAttribute('data-id'),modal=$('nd-cl-modal'),out=$('nd-cl-lines'),submit=$('nd-cl-submit'),errBox=$('nd-cl-error'),poller=null;
            var name=$('nd-cl-name'),dir=$('nd-cl-dir'),root=(dir.getAttribute('data-root')||'').replace(/[\\/\\\\]$/,''),dirTouched=false;
            function slug(v){return (v||'').toLowerCase().normalize('NFKD').replace(/[^a-z0-9]+/g,'-').replace(/^-+|-+$/g,'').slice(0,40)||'server-copy';}
            name.addEventListener('input',function(){if(!dirTouched&&root)dir.value=root+'/'+slug(name.value);});
            dir.addEventListener('input',function(){dirTouched=true;});
            function size(){var w=$('nd-cl-worlds');fetch('/server/clone?id='+encodeURIComponent(id)+'&preview=1&include_worlds='+(w&&w.checked?'1':'0'),{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){
              $('nd-cl-size').textContent=j.success?(j.size+' · '+j.files+' '+T('files')+' · '+j.free+' '+T('free')):(j.error||'?');}).catch(function(){$('nd-cl-size').textContent='?';});}
            var wcb=$('nd-cl-worlds');if(wcb)wcb.addEventListener('change',size);size();
            var order=['check','copy','configure','register'];
            function stepFor(l){if(/^Step 4:/.test(l))return 'register';if(/^Step 3:/.test(l))return 'configure';if(/^Step 2:|^Copied /.test(l))return 'copy';if(/^Step 1:/.test(l))return 'check';return null;}
            function paint(lines,done){var cur='check';lines.forEach(function(l){var s=stepFor(l);if(s&&order.indexOf(s)>order.indexOf(cur))cur=s;});
              document.querySelectorAll('#nd-cl-modal .nd-step').forEach(function(el){var i=order.indexOf(el.getAttribute('data-step')),c=order.indexOf(cur),ok=done||i<c;el.classList.toggle('is-done',ok);el.classList.toggle('is-active',!ok&&i===c);el.querySelector('.material-symbols-rounded').textContent=ok?'check_circle':(i===c?'pending':'radio_button_unchecked');});
              $('nd-cl-now').textContent=lines.length?lines[lines.length-1].replace(/^Step \\d+: /,''):'';}
            function showError(msg){errBox.querySelector('[data-cl-error]').textContent=msg||T('Cloning failed.');errBox.classList.remove('hidden');errBox.scrollIntoView({block:'nearest'});}
            function reset(){if(poller){clearInterval(poller);poller=null;}modal.classList.add('hidden');modal.style.display='';submit.disabled=false;}
            function poll(){fetch('/api/install/progress',{credentials:'same-origin'}).then(function(r){return r.ok?r.json():null;}).then(function(d){if(!d||!Array.isArray(d.lines))return;
              out.textContent=d.lines.join('\\n')||'…';out.scrollTop=out.scrollHeight;paint(d.lines,d.done&&!d.error);
              if(d.done){clearInterval(poller);poller=null;if(d.error){reset();showError(d.error);}else{$('nd-cl-title').textContent=T('Done!');setTimeout(function(){location.href=d.redirect||'/';},700);}}}).catch(function(){});}
            form.addEventListener('submit',function(e){e.preventDefault();errBox.classList.add('hidden');
              var data=new URLSearchParams();new FormData(form).forEach(function(v,k){data.append(k,v);});submit.disabled=true;
              fetch('/server/clone',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:data.toString(),credentials:'same-origin'}).then(function(resp){
                return resp.json().then(function(p){if(!resp.ok||!p||p.error){submit.disabled=false;showError(p&&p.error);return;}
                  modal.classList.remove('hidden');modal.style.display='flex';out.textContent=T('Starting…');paint([],false);poll();poller=setInterval(poll,1200);});
              }).catch(function(){reset();showError(T('Could not reach NeoDash.'));});});
            })();</script>
            """;
}
