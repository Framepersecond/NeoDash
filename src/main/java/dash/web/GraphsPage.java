package dash.web;

import dash.bridge.ServerStateCache;
import dash.data.DatabaseManager;
import java.util.List;
import java.util.Locale;

public final class GraphsPage {
    private GraphsPage() {}

    public static String render(DatabaseManager db, List<DatabaseManager.ServerRecord> servers) {
        String[][] ranges = {{"1h", "Hour"}, {"6h", "6 hours"}, {"24h", "Day"}, {"7d", "Week"}};
        StringBuilder seg = new StringBuilder("<div role='group' aria-label='Time range' style='display:flex;gap:2px'>");
        for (int i = 0; i < ranges.length; i++) {
            boolean on = i == 0;
            seg.append("<button type='button' aria-pressed='").append(on).append("' data-range='").append(ranges[i][0]).append("' style='height:48px;padding:0 14px;border:0;font-weight:600;font-size:13px;cursor:pointer;border-radius:")
                    .append(M3.segRadius(i, ranges.length, on)).append(";background:").append(M3.segBg(on)).append(";color:").append(M3.segFg(on)).append("'>").append(ranges[i][1]).append("</button>");
        }
        seg.append("</div>");
        String controls = "<div style='display:flex;flex-wrap:wrap;align-items:center;gap:8px'>" + seg
                + "<button id='graph-csv' type='button' class='m3b' style='height:48px;padding:0 18px;border-radius:24px;border:1px solid var(--ol);background:transparent;color:var(--p);font-weight:600;display:inline-flex;align-items:center;gap:6px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:18px'>download</span>CSV</button></div>";
        String content = "<div data-screen-label=\"Graphs\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + "<section style='background:var(--scl);border-radius:32px;padding:20px;display:flex;flex-direction:column;gap:16px'>"
                + "<div style='display:flex;flex-wrap:wrap;align-items:center;gap:12px;justify-content:space-between'><div style='display:flex;align-items:center;gap:12px'>"
                + M3.shapeIcon(4, 44, "var(--pc)", "var(--opc)", "monitoring", 22, true)
                + "<div><div style='font-size:18px;font-weight:700'>Fleet over time</div><div id='graph-status' style='font-size:12px;color:var(--onv)'>NeoDash records every server every 30 seconds and keeps a week.</div></div></div>" + controls + "</div>"
                + "<div id='graph-metrics' style='display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:8px'></div></section>"
                + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(520px,100%),1fr));gap:16px'>"
                + chart("tps", "TPS", "speed", "20 is perfect; below 18 players notice lag.")
                + chart("players", "Players online", "group", null)
                + chart("cpu", "CPU", "developer_board", null)
                + chart("ram", "Memory used", "memory", null)
                + "</div></div>" + graphScript();
        return HtmlTemplate.page("Graphs", "/graphs", content);
    }

    private static String chart(String metric, String title, String icon, String hint) {
        return "<article style='min-width:0;background:var(--scl);border-radius:32px;padding:20px;display:flex;flex-direction:column;gap:12px'><div style='display:flex;align-items:center;gap:10px'>"
                + "<span class='material-symbols-rounded' style='color:var(--p)'>" + icon + "</span><div style='flex:1;min-width:0'><div style='font-size:16px;font-weight:700'>" + title + "</div>"
                + (hint == null ? "" : "<div style='font-size:12px;color:var(--onv)'>" + hint + "</div>") + "</div>"
                + "<span data-latest='" + metric + "' style='font-size:20px;font-weight:750'></span></div>"
                + "<m3-multichart data-metric='" + metric + "' height='220' empty='Collecting the first samples…'></m3-multichart></article>";
    }

    private static String graphScript() {
        return """
                <script>(function(){
                var range='1h',last=null,timer=0;
                var fmt={tps:{unit:'',dec:1,max:20},players:{unit:'',dec:0},cpu:{unit:'%',dec:1},ram:{unit:' MB',dec:0}};
                function n(v,d){return Number(v||0).toLocaleString('en-US',{minimumFractionDigits:d,maximumFractionDigits:d});}
                function apply(j){last=j;Object.keys(fmt).forEach(function(k){var el=document.querySelector('m3-multichart[data-metric="'+k+'"]');if(!el)return;var f=fmt[k];
                  el.data={series:(j.metrics[k]||[]).filter(function(s){return s.points.length;}),unit:f.unit,decimals:f.dec,max:f.max};});
                  var rows=j.servers||[],on=rows.filter(function(r){return r.online;}),sum=function(k){return rows.reduce(function(a,r){return a+(Number(r[k])||0);},0);};
                  var avg=on.length?on.reduce(function(a,r){return a+r.tps;},0)/on.length:0;
                  document.querySelector('[data-latest="tps"]').textContent=on.length?n(avg,1):'–';document.querySelector('[data-latest="players"]').textContent=n(sum('players'),0);
                  document.querySelector('[data-latest="cpu"]').textContent=on.length?n(sum('cpu')/on.length,1)+'%':'–';document.querySelector('[data-latest="ram"]').textContent=n(sum('ram')/1024,1)+' GB';
                  document.getElementById('graph-metrics').innerHTML=[['Servers online',on.length+' / '+rows.length],['Players',n(sum('players'),0)],['Average TPS',on.length?n(avg,1):'–'],['Memory in use',n(sum('ram')/1024,1)+' GB']]
                    .map(function(x){return '<div style="background:var(--bg);border-radius:20px;padding:12px 16px"><div style="font-size:12px;color:var(--onv)">'+x[0]+'</div><div style="font-size:22px;font-weight:700;margin-top:2px">'+x[1]+'</div></div>';}).join('');
                  document.getElementById('graph-status').textContent='Updated '+new Date().toLocaleTimeString([],{hour:'2-digit',minute:'2-digit',second:'2-digit'})+' · recorded every 30 seconds, kept for a week';}
                function load(){fetch('/graphs/history?range='+range,{credentials:'same-origin',cache:'no-store'}).then(function(r){if(!r.ok)throw 0;return r.json();}).then(apply).catch(function(){document.getElementById('graph-status').textContent='History is unavailable right now. Retrying…';});}
                var btns=[].slice.call(document.querySelectorAll('[data-range]'));btns.forEach(function(b){b.addEventListener('click',function(){range=b.dataset.range;var nn=btns.length;btns.forEach(function(x,i){var on=x===b;x.setAttribute('aria-pressed',on?'true':'false');x.style.background=on?'var(--p)':'var(--sch)';x.style.color=on?'var(--op)':'var(--onv)';x.style.borderRadius=on?'20px':i===0?'20px 6px 6px 20px':i===nn-1?'6px 20px 20px 6px':'6px';});if(window.m3&&m3.store)m3.store('nd.graphs.range',range);load();});});
                var savedRange=window.m3&&m3.store?m3.store('nd.graphs.range'):null,sb=btns.filter(function(x){return x.dataset.range===savedRange;})[0];if(sb&&sb!==btns[0])sb.click();
                function csvCell(v){v=String(v==null?'':v);if(/^[=+\\-@\\t\\r]/.test(v))v="'"+v;return '"'+v.replace(/"/g,'""')+'"';}
                document.getElementById('graph-csv').addEventListener('click',function(){if(!last){if(window.m3&&m3.toast)m3.toast('No graph data to export yet');return;}var lines=['timestamp,server,metric,value'];Object.keys(last.metrics).forEach(function(k){last.metrics[k].forEach(function(s){s.points.forEach(function(p){lines.push(new Date(p[0]).toISOString()+','+csvCell(s.name)+','+k+','+p[1]);});});});
                  var a=document.createElement('a');a.href=URL.createObjectURL(new Blob([lines.join('\\n')],{type:'text/csv'}));a.download='neodash-graphs-'+range+'.csv';a.click();setTimeout(function(){URL.revokeObjectURL(a.href);},1000);});
                load();if(window.m3&&m3.every)m3.every(load,30000);else timer=setInterval(load,30000);
                })();</script>
                """;
    }

    public static String snapshotJson(List<DatabaseManager.ServerRecord> servers) {
        StringBuilder json = new StringBuilder("[");
        List<DatabaseManager.ServerRecord> safe = servers == null ? List.of() : servers;
        for (int i = 0; i < safe.size(); i++) {
            DatabaseManager.ServerRecord server = safe.get(i);
            ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshot(server.id(), server);
            if (i > 0) json.append(',');
            json.append("{\"id\":").append(server.id()).append(",\"name\":\"").append(escapeJson(server.name())).append("\"")
                    .append(",\"online\":").append(snapshot.online() ? 1 : 0).append(",\"tps\":").append(String.format(Locale.ROOT, "%.2f", finite(snapshot.tps())))
                    .append(",\"ram\":").append(snapshot.ramUsedMb()).append(",\"cpu\":").append(String.format(Locale.ROOT, "%.2f", finite(snapshot.cpuUsage()))).append('}');
        }
        return json.append(']').toString();
    }

    private static String escapeJson(String text) {
        if (text == null) return "";
        StringBuilder escaped = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char value = text.charAt(i);
            switch (value) {
                case '\\' -> escaped.append("\\\\");
                case '"' -> escaped.append("\\\"");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (value < 0x20) escaped.append(String.format(Locale.ROOT, "\\u%04x", (int) value));
                    else escaped.append(value);
                }
            }
        }
        return escaped.toString();
    }

    private static double finite(double value) { return Double.isFinite(value) ? value : 0.0; }
}
