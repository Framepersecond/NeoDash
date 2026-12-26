package dash;

import dash.data.DatabaseManager;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class FeatureFlags {
    /** Legacy key of the removed beta opt-in; only read once by {@link #migrateBeta()}. */
    private static final String LEGACY_BETA_KEY = "beta.features.enabled";
    public static final List<String> IDS = List.of("tickets", "notifications", "graphs", "intelligence", "maintenance", "guardian");
    private static final Set<String> FORMER_GATED_IDS = Set.of("intelligence", "maintenance", "guardian");
    private FeatureFlags() {}
    public static boolean enabled(String feature){String id=n(feature);if(!IDS.contains(id))return true;DatabaseManager db=NeoDash.getDatabaseManager();return db!=null&&Boolean.parseBoolean(db.getGlobalSetting("features."+id+".enabled",String.valueOf(defaultEnabled(id))));}
    public static boolean configured(String feature){String id=n(feature);DatabaseManager db=NeoDash.getDatabaseManager();return db!=null&&Boolean.parseBoolean(db.getGlobalSetting("features."+id+".enabled",String.valueOf(defaultEnabled(id))));}
    public static void save(Map<String,Boolean> values){DatabaseManager db=NeoDash.getDatabaseManager();if(db==null)return;for(String id:IDS)db.setGlobalSetting("features."+id+".enabled",String.valueOf(values!=null&&Boolean.TRUE.equals(values.get(id))));}
    public static void applySetupPreset(String requested){DatabaseManager db=NeoDash.getDatabaseManager();if(db==null)return;String profile=switch(n(requested)){case "minimal","full"->n(requested);default->"normal";};db.setGlobalSetting("setup.profile",profile);for(String id:IDS)db.setGlobalSetting("features."+id+".enabled",String.valueOf(!"minimal".equals(profile)));db.setGlobalSetting("features.advanced.enabled",String.valueOf("full".equals(profile)));}
    public static boolean pageVisibleForSetupProfile(String path){DatabaseManager db=NeoDash.getDatabaseManager();String profile=db==null?"full":n(db.getGlobalSetting("setup.profile","full"));String page=path==null?"":path.split("\\?",2)[0];if("full".equals(profile))return true;Set<String> light=Set.of("/","/settings","/updates");if("minimal".equals(profile))return light.contains(page);return !Set.of("/permissions").contains(page);}
    /** The page selection of the first setup or of the settings page: minimal, normal or full. */
    public static String setupProfile(){DatabaseManager db=NeoDash.getDatabaseManager();String profile=db==null?"full":n(db.getGlobalSetting("setup.profile","full"));return List.of("minimal","normal").contains(profile)?profile:"full";}
    public static String featureForPath(String path){if(path==null)return null;if(path.startsWith("/api/guardian"))return "guardian";if(path.startsWith("/maintenance/staff/"))return "tickets";if(path.startsWith("/maintenance/"))return "maintenance";if(path.startsWith("/notifications/"))return "notifications";if(path.startsWith("/graphs/"))return "graphs";return switch(path){case "/staff","/tickets","/report"->"tickets";case "/notifications"->"notifications";case "/graphs"->"graphs";case "/intelligence","/status"->"intelligence";case "/maintenance"->"maintenance";case "/guardian"->"guardian";default->null;};}
    public static boolean defaultEnabled(String feature){return true;}
    /**
     * Beta gating was removed (all features are stable). Installs that had the opt-in off still carry
     * {@code features.<id>.enabled=false} for Intelligence, Maintenance and Guardian, written by the old settings form:
     * once, those three are switched on again (an install that had opted in keeps its choices).
     */
    public static void migrateBeta(){DatabaseManager db=NeoDash.getDatabaseManager();if(db==null)return;String legacy=db.getGlobalSetting(LEGACY_BETA_KEY,"absent");if("absent".equals(legacy)||"migrated".equals(legacy))return;if(!"true".equalsIgnoreCase(legacy)){for(String id:FORMER_GATED_IDS)db.setGlobalSetting("features."+id+".enabled","true");}db.setGlobalSetting(LEGACY_BETA_KEY,"migrated");}
    private static String n(String value){return value==null?"":value.trim().toLowerCase(Locale.ROOT);}
}
