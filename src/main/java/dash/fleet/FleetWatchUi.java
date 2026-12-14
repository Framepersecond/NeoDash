package dash.fleet;

import dash.fleet.FleetWatchModels.Entry;
import dash.fleet.FleetWatchModels.Exposure;
import dash.fleet.FleetWatchModels.Rating;
import dash.web.M3;

import java.util.List;

/**
 * Small pieces of the fleet warnings that other pages embed: the card on the fleet dashboard, the badge on a server card
 * and the notice on the server detail page. Everything is computed for one user, so a viewer only ever sees warnings
 * about servers the user may see.
 */
public final class FleetWatchUi {

    private final FleetWatchService.View view;
    private final long now;
    private final boolean write;

    private FleetWatchUi(FleetWatchService.View view, long now, boolean write) {
        this.view = view;
        this.now = now;
        this.write = write;
    }

    /** The context for one page render; null when the feature is not running (nothing is rendered then). */
    public static FleetWatchUi forUser(String user, boolean mainAdmin, boolean canWrite) {
        FleetWatchService service = FleetWatchAccess.Holder.service();
        FleetWatchAccess access = FleetWatchAccess.Holder.access();
        if (service == null || access == null || !service.settings().enabled()) {
            return null;
        }
        return new FleetWatchUi(service.view(mainAdmin ? id -> true : access.visibleTo(user)), System.currentTimeMillis(), canWrite);
    }

    /** The card on the fleet dashboard (empty text when there is nothing to show). */
    public String card() {
        List<Entry> open = view.entries().stream().filter(e -> !e.snoozed(now)).toList();
        StringBuilder b = new StringBuilder();
        if (open.isEmpty()) {
            b.append("<div style=\"display:flex;align-items:center;gap:10px;color:var(--onv);font-size:14px\"><span class=\"material-symbols-rounded\" style=\"color:var(--ok)\">verified_user</span>")
                    .append("No plugin or mod problem on one server threatens another. ").append(view.polls().size())
                    .append(view.polls().size() == 1 ? " server" : " servers").append(" checked.</div>");
        }
        int shown = 0;
        for (Entry e : open) {
            if (shown++ >= 4) {
                break;
            }
            b.append(FleetWatchModule.warningBlock(e, now, write, false, true));
        }
        if (open.size() > 4) {
            b.append("<div style=\"font-size:12px;color:var(--onv)\">and ").append(open.size() - 4).append(" more</div>");
        }
        b.append("<div>").append(M3.linkButton("tonal", "open_in_new", "Open fleet warnings", FleetWatchModule.PAGE, null)).append("</div>");
        String chip = M3.chip(open.size() + " open", open.isEmpty() ? "ok" : "warn");
        return "<section data-fleet-warnings=\"card\" data-i18n-dyn style=\"display:contents\">"
                + M3.section("crisis_alert", "Fleet warnings", chip, b.toString()) + "</section>";
    }

    /** A small chip for the server card; empty when no open warning involves the server. */
    public String badge(long serverId) {
        List<Entry> open = view.openFor(serverId, now);
        if (open.isEmpty()) {
            return "";
        }
        Rating worst = Rating.UNKNOWN;
        boolean source = false;
        for (Entry e : open) {
            if (e.warning().sourceServerId() == serverId) {
                source = true;
                continue;
            }
            for (Exposure x : e.warning().exposures()) {
                if (x.serverId() == serverId && x.rating().ordinal() > worst.ordinal()) {
                    worst = x.rating();
                }
            }
        }
        String text = source && worst == Rating.UNKNOWN ? "Fleet warning source" : worst.label();
        String tone = source && worst == Rating.UNKNOWN ? "warn" : FleetWatchModule.tone(worst);
        return "<a href=\"" + FleetWatchModule.PAGE + "\" data-fleet-badge=\"" + serverId + "\" title=\"Fleet warning\" style=\"text-decoration:none\">"
                + M3.chip("Fleet: " + text, tone) + "</a>";
    }

    /** A block for the server detail page: every open warning that involves the server; empty when there is none. */
    public String detail(long serverId) {
        List<Entry> open = view.openFor(serverId, now);
        if (open.isEmpty()) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        for (Entry e : open) {
            b.append(FleetWatchModule.warningBlock(e, now, write, false, true));
        }
        return M3.section("crisis_alert", "Fleet warnings", M3.chip(open.size() + " open", "warn"), b.toString());
    }
}
