package dash;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dash.util.YamlConfiguration;
import dash.bridge.BridgeApiClient;
import dash.bridge.MetricsCache;
import dash.bridge.ServerStateCache;
import dash.data.AuditDataManager;
import dash.data.DatabaseManager;
import dash.data.IntelligenceManager;
import dash.data.NotificationCenter;
import dash.data.OperationsManager;
import dash.data.ServerInsightsManager;
import dash.data.StaffWorkflowManager;
import dash.process.DockerRunner;
import dash.process.ScreenRunner;
import dash.process.ServerProcessRunner;
import dash.security.BasePath;
import dash.security.PathSecurity;
import dash.security.SetupTokenManager;
import dash.security.HttpSecurity;
import dash.security.LoginRateLimiter;
import dash.security.ArchiveSecurity;
import dash.security.SafeHttpDownloads;
import dash.web.DashboardPage;
import dash.web.CreateServerPage;
import dash.web.CloneServerPage;
import dash.clone.ServerClone;
import dash.web.ScanServersPage;
import dash.web.InstallServerPage;
import dash.web.HtmlTemplate;
import dash.web.BundledM3;
import dash.web.M3;
import dash.web.IntelligencePage;
import dash.web.LoginPage;
import dash.web.MaintenancePage;
import dash.web.PermissionsPage;
import dash.web.PlayersPage;
import dash.web.ServerSettingsPage;
import dash.web.SetupPage;
import dash.web.SettingsPage;
import dash.web.UpdatesPage;
import dash.web.UsersPage;
import dash.web.AuditLogPage;
import dash.web.BundledMotion;
import dash.web.Nd;
import dash.web.ConsolePage;
import dash.web.ScheduledTasksPage;
import dash.web.PluginSettingsPage;
import dash.web.NotificationSettingsPage;
import dash.web.ServerGroupsPage;
import dash.web.GraphsPage;
import dash.web.GuardrailChallengePage;
import dash.web.GuardianPage;
import dash.web.SsoAuthHandler;
import dash.web.WaitingRoomPage;
import dash.web.AiAccessPage;
import dash.web.ApiAccessPage;
import dash.data.ScheduledTaskManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class AdminWebServer {

    private static final long SESSION_TTL_MS = Duration.ofHours(12).toMillis();
    private static final long OAUTH_STATE_TTL_MS = Duration.ofMinutes(10).toMillis();
    private static final int MAX_CONSOLE_LINES = 1000;
    private static final String PACKWIZ_INSTALLER_URL =
            "https://github.com/packwiz/packwiz-installer-bootstrap/releases/latest/download/packwiz-installer-bootstrap.jar";
    private static final String DASH_MODRINTH_PROJECT = "dash-dashboard";
    private static final Path SETUP_COMPLETED_FLAG = Path
            .of(System.getProperty("neodash.setupFlag", "setup.completed"))
            .toAbsolutePath()
            .normalize();
    private static final Path SETUP_TOKEN_FILE = Path
            .of(System.getProperty("neodash.setupTokenFile", "setup.token"))
            .toAbsolutePath()
            .normalize();
    private static final ThreadLocal<String> REQUEST_URI_CONTEXT = new ThreadLocal<>();
    private static final int LOCAL_RESTART_MAX_POLLS = 240;
    private static final long FRESH_CRASH_WINDOW_MS = Duration.ofDays(14).toMillis();
    private static final long MAX_MAINTENANCE_BACKUP_ENTRY_BYTES = 8L * 1024L * 1024L * 1024L;
    private static final long MAX_MAINTENANCE_BACKUP_TOTAL_BYTES = 64L * 1024L * 1024L * 1024L;
    private static final int MAX_MAINTENANCE_BACKUP_ENTRIES = 1_000_000;
    private static final long MAINTENANCE_UPDATE_REPORT_TTL_MS = Duration.ofMinutes(30).toMillis();

    private final Logger logger;
    private final int port;
    private final Path serverRoot;
    private final Path intelligenceDataRoot;
    private final ExecutorService httpExecutor;
    private final ExecutorService actionExecutor;
    private final ScheduledExecutorService scheduler;
    private final dash.data.FleetHistory fleetHistory = new dash.data.FleetHistory(NeoDash.getDataRoot());
    private final dash.data.FleetUptime fleetUptime = new dash.data.FleetUptime(NeoDash.getDataRoot());
    private final ServerProcessRunner runner;
    private final WebAuth auth;
    private final DatabaseManager databaseManager;
    private final StaffWorkflowManager staffWorkflowManager;
    private final SetupTokenManager setupTokenManager;
    private final LoginRateLimiter loginRateLimiter = new LoginRateLimiter(
            5, Duration.ofMinutes(15), Duration.ofMinutes(15));
    /** Wrong guesses of the bridge-secret hint are budgeted per signed-in user (20 per 10 minutes). */
    private final LoginRateLimiter bridgeSecretCheckLimiter = new LoginRateLimiter(
            20, Duration.ofMinutes(10), Duration.ofMinutes(10));
    /** Per-client-IP failure budget across all user names, so one address cannot spray passwords over many accounts. */
    // Many addresses (proxies, an IPv6 /64) against one account: a per-name budget independent of the address.
    private final LoginRateLimiter loginUserRateLimiter = new LoginRateLimiter(
            50, Duration.ofMinutes(15), Duration.ofMinutes(5));
    private final LoginRateLimiter loginIpRateLimiter = new LoginRateLimiter(
            30, Duration.ofMinutes(15), Duration.ofMinutes(15));
    private final HttpServer server;
    private final Gson gson = new Gson();
    private final BridgeApiClient bridgeApiClient = new BridgeApiClient();
    private final ModpackManager modpackManager = new ModpackManager();
    private final ModrinthService modrinthService = new ModrinthService();
    private final Map<String, SessionInfo> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> publicReportTokens = new ConcurrentHashMap<>();
    private final Map<String, Long> publicReportLastSubmit = new ConcurrentHashMap<>();
    private final Map<Long, ServerProcessRunner> runners = new ConcurrentHashMap<>();
    private final Map<Long, Deque<String>> consoleLinesByServer = new ConcurrentHashMap<>();
    private final Map<Long, List<String>> installProgressByUser = new ConcurrentHashMap<>();
    private final Map<Long, Boolean> installDoneByUser = new ConcurrentHashMap<>();
    private final Map<Long, String> installErrorByUser = new ConcurrentHashMap<>();
    private final Map<Long, String> installRedirectByUser = new ConcurrentHashMap<>();
    private final Map<Long, NativeLogState> nativeLogStates = new ConcurrentHashMap<>();
    private final Map<Long, OperationsManager> operationsManagers = new ConcurrentHashMap<>();
    private final Map<Long, IntelligenceManager> intelligenceManagers = new ConcurrentHashMap<>();
    private final IntelligenceManager fleetIntelligenceManager;
    private dash.api.ApiKeyStore apiKeyStore;
    private dash.mcp.McpState mcpState;
    private dash.mcp.McpService mcpService;
    // Wave 2 security (H1 2FA + passkeys, H2 sessions, H3 allow-list + audit chain, H4 rotation): module framework + services.
    private final dash.feature.FeatureRegistry features;
    private dash.fleet.FleetWatchService fleetWatch;
    private java.util.concurrent.ExecutorService fleetPool;
    private final NeoFeatureHost featureHost;
    private NeoQolPlatform qolPlatform;
    private final dash.feature.FeatureHttp featureHttp;
    private final dash.mfa.TwoFactorService twoFactor;
    private final dash.mfa.TwoFactorHttp twoFactorHttp;
    private final dash.sessions.DeviceTracker deviceTracker;
    private final dash.sessions.SessionAccess sessionAccess = new WebSessionAccess();
    private final dash.access.PanelAccess panelAccess;
    private final dash.rotation.FleetRotationBackend rotationBackend = new FleetRotationBackendImpl();
    private final dash.rotation.WebhookStore webhookStore = new NeoWebhookStore();
    private final Map<String, ScheduledFuture<?>> operationsSchedules = new ConcurrentHashMap<>();
    private static final Pattern MC_VERSION_PATTERN = Pattern.compile("Starting minecraft server version\\s+(.+)$");
    private static final Pattern PLAYER_JOIN_PATTERN = Pattern.compile("\\]:\\s*([a-zA-Z0-9_]{3,16}) joined the game");
    private static final Pattern PLAYER_LEAVE_PATTERN = Pattern.compile("\\]:\\s*([a-zA-Z0-9_]{3,16}) left the game");
    private static final Pattern VERSION_FALLBACK_PATTERN = Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+)?)");
    private static final Pattern COMMAND_TOKEN_PATTERN = Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)");
    private static final Pattern SCREEN_LAUNCH_LINE_PATTERN =
            Pattern.compile("(?m)^\\s*(?!#)(?:exec\\s+)?screen\\b|[;&|]\\s*screen\\b");
    private static final Pattern SCREEN_STY_GUARD_PATTERN = Pattern.compile("\\bSTY\\b");

    private record BridgeConfigAutoDetection(
            Optional<Integer> panelPort,
            Optional<Integer> bridgePort,
            Optional<String> bridgeSecret,
            Path sourcePath) {
    }

    public AdminWebServer(
            Logger logger,
            int port,
            Path serverRoot,
            ExecutorService httpExecutor,
            ExecutorService actionExecutor,
            ScheduledExecutorService scheduler,
            ServerProcessRunner runner,
            WebAuth auth,
            DatabaseManager databaseManager) {
        this.logger = logger;
        this.port = port;
        this.serverRoot = serverRoot == null ? Path.of(".").toAbsolutePath().normalize() : serverRoot.toAbsolutePath().normalize();
        Path stateRoot = SETUP_TOKEN_FILE.getParent() == null
                ? Path.of(".").toAbsolutePath().normalize()
                : SETUP_TOKEN_FILE.getParent().toAbsolutePath().normalize();
        this.intelligenceDataRoot = stateRoot.resolve("intelligence").normalize();
        Path fleetRoot = this.intelligenceDataRoot.resolve("fleet-root").normalize();
        try {
            Files.createDirectories(fleetRoot);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to create NeoDash intelligence storage.", ex);
        }
        this.fleetIntelligenceManager = new IntelligenceManager(
                this.intelligenceDataRoot.resolve("fleet"), fleetRoot, "NeoDash Fleet");
        this.httpExecutor = httpExecutor;
        this.actionExecutor = actionExecutor;
        this.scheduler = scheduler;
        this.runner = runner;
        this.auth = auth;
        this.databaseManager = databaseManager;
        this.staffWorkflowManager = new StaffWorkflowManager(databaseManager);
        this.setupTokenManager = new SetupTokenManager(SETUP_TOKEN_FILE, Duration.ofMinutes(30));
        this.featureHost = new NeoFeatureHost(logger, stateRoot, this.serverRoot, databaseManager,
                this::userHasWebPermission, auth::isMainAdmin, name -> auth.getUserByUsername(name).isPresent());
        this.features = dash.feature.FeatureRegistry.production(name -> false);
        this.featureHttp = new dash.feature.FeatureHttp(features, featureHost, new FeatureServices());
        this.twoFactor = dash.mfa.TwoFactorService.forDir(stateRoot);
        this.twoFactor.setAudit((action, detail, actor, ip) -> WebActionLogger.log(action, detail,
                actor == null || actor.isBlank() ? null : actor, ip == null || ip.isBlank() ? null : ip));
        this.twoFactor.setPasswordCheck(auth::check);
        this.twoFactor.setDirectory(new TwoFactorDirectory());
        this.twoFactorHttp = new dash.mfa.TwoFactorHttp(twoFactor, new TwoFactorServices());
        dash.web.LoginPage.passkeyAvailable = twoFactor::anyPasskey;
        this.deviceTracker = new dash.sessions.DeviceTracker(stateRoot.resolve("devices.dat"), new SessionDirectory(),
                (action, detail, actor, ip) -> WebActionLogger.log(action, detail,
                        actor == null || actor.isBlank() ? null : actor, ip == null || ip.isBlank() ? null : ip),
                this::notifySecurityEvent);
        // A reset of somebody's second factor ends all their sessions: whoever held the old state loses it.
        this.twoFactor.setOnReset(user -> {
            int ended = sessionAccess.revokeAll(user);
            WebActionLogger.log("SESSIONS_ENDED_2FA_RESET", "user=" + user + " count=" + ended, null, null);
        });
        this.panelAccess = new dash.access.PanelAccess(new SettingsPanelAccessStore(),
                (action, detail, ip) -> WebActionLogger.log(action, detail, "anonymous", ip), System::currentTimeMillis);
        dash.access.PanelAccess.Holder.install(panelAccess);
        dash.access.AllowlistSwitch.applyAtStart(panelAccess);
        dash.sessions.SessionAccess.Holder.install(sessionAccess);
        try {
            // IP allow-list: every context of this server runs the allow-list filter before its handler.
            this.server = dash.access.PanelAccessFilter.guard(HttpServer.create(new InetSocketAddress(port), 0),
                    this::clientIpMode);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to create admin HTTP server on port " + port, ex);
        }
        initAiAccess(stateRoot);
        initFleetWatch(stateRoot);
        registerRoutes();
        this.server.setExecutor(httpExecutor);
        restoreOperationsAutomations();
    }

    public void start() {
        server.start();
        dash.rotation.FleetRotationBackend.Holder.install(rotationBackend);
        dash.rotation.WebhookStore.Holder.install(webhookStore);
        dash.fleet.FleetWatchAccess.Holder.install(fleetWatch, this::fleetVisible);
        startFeatures();
        scheduler.scheduleWithFixedDelay(() -> dash.access.AllowlistSwitch.poll(panelAccess), 5L, 5L,
                java.util.concurrent.TimeUnit.SECONDS);
        dash.web.UptimeStrip.Holder.install(fleetUptime);
        scheduler.scheduleAtFixedRate(this::recordFleetHistory, 15L, 30L, java.util.concurrent.TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::watchdogTick, 20L, 15L, java.util.concurrent.TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::restartRequestTick, 5L, 2L, java.util.concurrent.TimeUnit.SECONDS);
        logger.info("NeoDash admin web server started on port " + port);
    }

    public void stop() {
        dash.sessions.SessionAccess.Holder.uninstall(sessionAccess);
        dash.access.PanelAccess.Holder.uninstall(panelAccess);
        dash.rotation.FleetRotationBackend.Holder.uninstall(rotationBackend);
        dash.rotation.WebhookStore.Holder.uninstall(webhookStore);
        dash.fleet.FleetWatchAccess.Holder.uninstall(fleetWatch);
        if (fleetPool != null) {
            fleetPool.shutdownNow();
        }
        stopFeatures();
        fleetHistory.save();
        fleetUptime.save();
        if (apiKeyStore != null) {
            apiKeyStore.flush();
        }
        operationsSchedules.values().forEach(future -> future.cancel(false));
        operationsSchedules.clear();
        try {
            server.stop(0);
        } catch (Exception ignored) {
        }
    }

    private void registerRoutes() {
        server.createContext(BundledMotion.SCRIPT_PATH, withRequestLogging(this::serveBundledMotionScript));
        server.createContext(BundledMotion.STYLE_PATH, withRequestLogging(this::serveBundledMotionStyle));
        server.createContext(BundledM3.STYLE_PATH, withRequestLogging(t -> serveBundledAsset(t, BundledM3.style(), "text/css; charset=utf-8", "Design stylesheet unavailable")));
        server.createContext(BundledM3.ELEMENTS_PATH, withRequestLogging(t -> serveBundledAsset(t, BundledM3.elements(), "text/javascript; charset=utf-8", "Design elements unavailable")));
        server.createContext(BundledM3.RUNTIME_PATH, withRequestLogging(t -> serveBundledAsset(t, BundledM3.runtime(), "text/javascript; charset=utf-8", "Design runtime unavailable")));
        server.createContext(dash.web.I18n.runtimePath(), withRequestLogging(t -> serveBundledAsset(t, dash.web.I18n.runtime(), "text/javascript; charset=utf-8", "Language runtime unavailable")));
        server.createContext(dash.web.I18n.ASSET_PREFIX, withRequestLogging(t -> serveBundledAsset(t, dash.web.I18n.dictionaryForPath(t.getRequestURI().getPath()), "text/javascript; charset=utf-8", "Language pack unavailable")));
        server.createContext("/setup", withRequestLogging(new SetupHandler()));
        server.createContext("/health", withRequestLogging(new HealthHandler()));
        server.createContext("/status", withRequestLogging(new PublicStatusHandler()));
        server.createContext("/logout", withSetupGate(new LogoutHandler()));
        server.createContext("/intelligence", withSetupGate(new PageHandler()));
        server.createContext("/ai", withSetupGate(new PageHandler()));
        server.createContext("/doctor", withSetupGate(new PageHandler()));
        server.createContext("/", withSetupGate(new PageHandler()));
        server.createContext("/server", withSetupGate(new PageHandler()));
        server.createContext("/login", withSetupGate(new PageHandler()));
        server.createContext("/action", withSetupGate(new ActionHandler()));

        server.createContext("/api/console", withSetupGate(new ConsoleApiHandler()));
        server.createContext("/api/proxy/console", withSetupGate(new ProxyConsoleApiHandler()));
        server.createContext("/api/server", withSetupGate(new NativeServerApiHandler()));
        server.createContext("/api/servers", withSetupGate(new ServersApiHandler()));
        server.createContext("/api/guardian", withSetupGate(new GuardianProxyHandler()));
        server.createContext("/api/stats", withSetupGate(new StatsApiHandler()));
        server.createContext("/api/fleet/summary", withSetupGate(this::handleFleetSummary));
        server.createContext("/api/metrics", withSetupGate(new MetricsApiHandler()));
        server.createContext("/api/files/upload", withSetupGate(new FileUploadApiHandler()));
        server.createContext("/api/install/progress", withSetupGate(new InstallProgressApiHandler()));
        server.createContext("/api/install/assist", withSetupGate(new InstallAssistApiHandler()));
        server.createContext("/api/restart", withSetupGate(new RestartApiHandler()));
        // Dash panels push a rotated bridge secret here (Bearer = the current secret of that server record).
        server.createContext("/api/bridge/peer-rotate", withRequestLogging(new PeerSecretHandler(true)));
        server.createContext("/api/bridge/peer-check", withRequestLogging(new PeerSecretHandler(false)));

        server.createContext("/server/settings", withSetupGate(new ServerSettingsHandler()));
        server.createContext("/server/permissions", withSetupGate(new ServerPermissionsHandler()));
        server.createContext("/server/create", withSetupGate(new ServerCreateHandler()));
        server.createContext("/server/install", withSetupGate(new ServerInstallHandler()));
        server.createContext("/createServer", withSetupGate(new ServerCreateHandler()));
        server.createContext("/installServer", withSetupGate(new ServerInstallHandler()));
        server.createContext("/server/clone", withSetupGate(new ServerCloneHandler()));
        server.createContext("/scan-servers", withSetupGate(new ScanServersHandler()));
        server.createContext("/server/delete", withSetupGate(new ServerDeleteHandler()));
        server.createContext("/server/action", withSetupGate(new ServerActionHandler()));
        server.createContext("/server/plugin-dashboard", withSetupGate(new PluginDashboardOpenHandler()));
        server.createContext("/server/restart-from-plugin", withSetupGate(new ServerRestartFromPluginHandler()));
        server.createContext("/server/files/edit", withSetupGate(new ServerFileEditHandler()));
        server.createContext("/server/files/delete", withSetupGate(new ServerFileDeleteHandler()));
        server.createContext("/server/files/rename", withSetupGate(new ServerFileRenameHandler()));
        server.createContext("/server/files/download", withSetupGate(new ServerFileDownloadHandler()));
        server.createContext("/server/properties/save", withSetupGate(new ServerPropertiesSaveHandler()));

        server.createContext("/users/create", withSetupGate(new UsersCreateHandler()));
        server.createContext("/users/update-role", withSetupGate(new UsersUpdateRoleHandler()));
        server.createContext("/users/delete", withSetupGate(new UsersDeleteHandler()));
        server.createContext("/users/assign-server", withSetupGate(new UsersAssignServerHandler()));
        server.createContext("/users/revoke-server", withSetupGate(new UsersRevokeServerHandler()));
        server.createContext("/users/transfer-main-admin", withSetupGate(new UsersTransferMainAdminHandler()));

        server.createContext("/permissions/create", withSetupGate(new PermissionsCreateHandler()));
        server.createContext("/permissions/update", withSetupGate(new PermissionsUpdateHandler()));
        server.createContext("/permissions/delete", withSetupGate(new PermissionsDeleteHandler()));

        server.createContext("/updates/download", withSetupGate(new UpdatesDownloadHandler()));
        server.createContext("/updates/apply", withSetupGate(new UpdatesApplyHandler()));
        server.createContext("/system", withSetupGate(new SystemControlHandler()));
        server.createContext("/fleet-ops", withSetupGate(new FleetOpsHandler()));
        server.createContext("/updates/check", withSetupGate(new UpdatesCheckHandler()));
        server.createContext("/maintenance/backup", withSetupGate(new MaintenanceBackupHandler()));
        server.createContext("/maintenance/restore", withSetupGate(new MaintenanceRestoreHandler()));
        server.createContext("/maintenance/rollback-preview", withSetupGate(new MaintenanceRestorePreviewHandler()));
        server.createContext("/maintenance/crash/review", withSetupGate(new MaintenanceCrashActionHandler(false)));
        server.createContext("/maintenance/crash/delete", withSetupGate(new MaintenanceCrashActionHandler(true)));
        server.createContext("/maintenance/install-modrinth", withSetupGate(new MaintenanceInstallModrinthHandler()));
        server.createContext("/maintenance/check-updates", withSetupGate(new MaintenanceCheckUpdatesHandler()));
        server.createContext("/maintenance/apply-update", withSetupGate(new MaintenanceApplyUpdateHandler()));
        server.createContext("/maintenance/notifications/read", withSetupGate(new MaintenanceNotificationReadHandler()));
        server.createContext("/maintenance/notifications/clear", withSetupGate(new MaintenanceNotificationClearHandler()));
        server.createContext("/maintenance/staff/note", withSetupGate(new MaintenanceStaffNoteHandler()));
        server.createContext("/maintenance/staff/ticket", withSetupGate(new MaintenanceStaffTicketHandler()));
        server.createContext("/maintenance/staff/ticket-status", withSetupGate(new MaintenanceStaffTicketStatusHandler()));
        server.createContext("/maintenance/staff/task", withSetupGate(new MaintenanceStaffTaskHandler()));
        server.createContext("/maintenance/staff/task-status", withSetupGate(new MaintenanceStaffTaskStatusHandler()));
        server.createContext("/maintenance/staff/chat", withSetupGate(new MaintenanceStaffChatHandler()));
        server.createContext("/settings", withSetupGate(new SettingsHandler()));
        server.createContext("/settings/destruct", withSetupGate(new DestructHandler()));
        server.createContext("/notifications/save", withSetupGate(new NotificationsSaveHandler()));
        server.createContext("/cloud/gdrive/connect", withSetupGate(new GoogleDriveConnectHandler()));
        server.createContext("/cloud/gdrive/callback", withSetupGate(new GoogleDriveCallbackHandler()));
        server.createContext("/cloud/gdrive/disconnect", withSetupGate(new GoogleDriveDisconnectHandler()));
        server.createContext("/graphs/export", withSetupGate(new GraphsExportHandler()));
        server.createContext("/graphs/history", withSetupGate(new GraphsHistoryHandler()));
        server.createContext("/groups/create", withSetupGate(new GroupsCreateHandler()));
        server.createContext("/groups/assign", withSetupGate(new GroupsAssignHandler()));
        server.createContext("/groups/delete", withSetupGate(new GroupsDeleteHandler()));
        server.createContext("/guardian", withSetupGate(new PageHandler()));
        server.createContext("/api/ui-language", withSetupGate(new UiLanguageHandler()));
        server.createContext("/mcp", withRequestLogging(new dash.mcp.McpHttpHandler(mcpService, apiKeyStore,
                this::configuredPublicPanelOrigin, this::configuredHttps)));
        server.createContext("/api-access", withSetupGate(new AccessHandler()));
        server.createContext("/ai-access", withSetupGate(new AccessHandler()));
        server.createContext("/api/check-bridge-secret", withSetupGate(new BridgeSecretCheckHandler()));
        server.createContext("/save", withSetupGate(new FileSaveHandler()));

        // SSO / Bridge user endpoints
        server.createContext("/sso", withRequestLogging(new SsoAuthHandler(auth, this, databaseManager)));
        // Feature modules (2FA/security page, sessions, IP allow-list, audit integrity, secret rotation); a path the
        // panel already serves switches that module off.
        featureHttp.mount(server, this::withSetupGate);
        server.createContext("/webauthn", withRequestLogging(twoFactorHttp));
        server.createContext("/waiting-room", withRequestLogging(new WaitingRoomHandler()));
        server.createContext("/bridge-users/approve", withSetupGate(new BridgeUserApproveHandler()));
        server.createContext("/bridge-users/deny", withSetupGate(new BridgeUserDenyHandler()));
    }

    private HttpHandler withSetupGate(HttpHandler delegate) {
        return exchange -> {
            setRequestContextAndLog(exchange);
            applyUiLanguageFor(exchange);
            applyUiUserFor(exchange);
            applyUiPermissionsFor(exchange);
            if (ensureSetupGate(exchange)) {
                REQUEST_URI_CONTEXT.remove();
                HtmlTemplate.clearUiLanguage();
                HtmlTemplate.clearUiUserId();
                HtmlTemplate.clearUiPermissions();
                return;
            }
            if (isAuthenticated(exchange) && !ensureSameOriginMutation(exchange)) {
                REQUEST_URI_CONTEXT.remove();
                HtmlTemplate.clearUiLanguage();
                HtmlTemplate.clearUiUserId();
                HtmlTemplate.clearUiPermissions();
                return;
            }
            if (isAuthenticated(exchange) && ensureFeatureGate(exchange)) {
                REQUEST_URI_CONTEXT.remove();
                HtmlTemplate.clearUiLanguage();
                HtmlTemplate.clearUiUserId();
                HtmlTemplate.clearUiPermissions();
                return;
            }
            try {
                delegate.handle(exchange);
            } finally {
                REQUEST_URI_CONTEXT.remove();
                HtmlTemplate.clearUiLanguage();
                HtmlTemplate.clearUiUserId();
                HtmlTemplate.clearUiPermissions();
            }
        };
    }

    private HttpHandler withRequestLogging(HttpHandler delegate) {
        return exchange -> {
            setRequestContextAndLog(exchange);
            applyUiLanguageFor(exchange);
            applyUiUserFor(exchange);
            applyUiPermissionsFor(exchange);
            try {
                delegate.handle(exchange);
            } finally {
                REQUEST_URI_CONTEXT.remove();
                HtmlTemplate.clearUiLanguage();
                HtmlTemplate.clearUiUserId();
                HtmlTemplate.clearUiPermissions();
            }
        };
    }

    private void setRequestContextAndLog(HttpExchange exchange) {
        String uri = exchange.getRequestURI() == null ? "" : exchange.getRequestURI().getPath();
        REQUEST_URI_CONTEXT.set(uri);
        // Intentionally quiet in normal operation to avoid request log spam.
    }

    private void logQueryKeys(HttpExchange exchange) {
        if (exchange == null || exchange.getRequestURI() == null) {
            return;
        }
        // Intentionally quiet in normal operation to avoid request log spam.
    }

    private Map<String, String> parseQueryParams(String query) {
        Map<String, String> map = new LinkedHashMap<>();
        if (query == null || query.isBlank()) {
            return map;
        }
        for (String part : query.split("&")) {
            if (part == null || part.isBlank()) {
                continue;
            }
            String[] pair = part.split("=", 2);
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
            if (!key.isBlank()) {
                map.put(key, value);
            }
        }
        return map;
    }

    private void sendMissingRequiredId(HttpExchange exchange, String handlerClass, Map<String, String> knownParams)
            throws IOException {
        Map<String, String> params = knownParams == null ? parseQueryParams(exchange.getRequestURI().getRawQuery()) : knownParams;
        logger.warning("[Debug] Handler '" + handlerClass + "' failed with missing ID. Path: "
                + exchange.getRequestURI().getPath() + ", parameter keys: " + params.keySet());
        sendResponseWithStatus(exchange, 400,
                Nd.errorPage("Missing required id parameter."));
    }

    private boolean ensureSetupGate(HttpExchange exchange) throws IOException {
        if (!isSetupRequired()) {
            return false;
        }
        String path = exchange.getRequestURI().getPath();
        if ("/setup".equals(path) || "/health".equals(path)) {
            return false;
        }
        if (hasAnyAdminUser() && ("/login".equals(path) || "/action".equals(path))) {
            return false;
        }
        redirect(exchange, "/setup");
        return true;
    }

    private boolean ensureFeatureGate(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String feature = FeatureFlags.featureForPath(path);
        if (feature == null || FeatureFlags.enabled(feature)) {
            return false;
        }
        redirect(exchange, "/settings?message=" + encodeForQuery("The " + feature + " feature is disabled in Settings."));
        return true;
    }

    /** One panel session. Id = public handle (random, unrelated to the cookie token), safe to put in forms. */
    private static final class SessionInfo {
        final String id;
        final long userId;
        final String username;
        final long expiresAt;
        final boolean bridgeUser;
        final long createdAt;
        final String userAgent;
        final String ip;
        volatile long lastSeen;

        SessionInfo(String id, long userId, String username, long expiresAt, boolean bridgeUser, long createdAt,
                String userAgent, String ip) {
            this.id = id;
            this.userId = userId;
            this.username = username;
            this.expiresAt = expiresAt;
            this.bridgeUser = bridgeUser;
            this.createdAt = createdAt;
            this.userAgent = userAgent == null ? "" : userAgent;
            this.ip = ip == null ? "" : ip;
            this.lastSeen = createdAt;
        }

        long userId() {
            return userId;
        }

        String username() {
            return username;
        }

        long expiresAt() {
            return expiresAt;
        }
    }

    private static String newSessionId() {
        byte[] bytes = new byte[12];
        new java.security.SecureRandom().nextBytes(bytes);
        StringBuilder out = new StringBuilder(24);
        for (byte b : bytes) {
            out.append(String.format("%02x", b));
        }
        return out.toString();
    }

    private record ServerContext(long serverId, DatabaseManager.ServerRecord server, Path rootPath,
            ServerProcessRunner runner) {
    }

    private static final class IdentityAccumulator {
        private final String uuid;
        private String name;
        private long firstJoin;
        private long lastJoin;
        private long totalPlaytime;
        private int sessions;
        private final Set<String> servers = new java.util.LinkedHashSet<>();

        private IdentityAccumulator(String uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }

        private void merge(IntelligenceManager.PlayerIdentity identity, String serverName) {
            if (identity == null) return;
            if (identity.name() != null && !identity.name().isBlank()) name = identity.name();
            if (identity.firstJoin() > 0 && (firstJoin == 0 || identity.firstJoin() < firstJoin)) {
                firstJoin = identity.firstJoin();
            }
            lastJoin = Math.max(lastJoin, identity.lastJoin());
            totalPlaytime += Math.max(0L, identity.totalPlaytime());
            sessions += Math.max(0, identity.sessions());
            if (serverName != null && !serverName.isBlank()) servers.add(serverName);
        }

        private IntelligenceManager.PlayerIdentity snapshot() {
            return new IntelligenceManager.PlayerIdentity(uuid, name, firstJoin, lastJoin, totalPlaytime, sessions,
                    String.join(", ", servers));
        }
    }

    private record PluginArtifactEntry(String name, String relativePath, long sizeBytes, long modifiedMillis,
            boolean directory, String kind) {
    }

    private boolean isSetupRequired() {
        return !isSetupCompleted();
    }

    private boolean isSetupCompleted() {
        return Files.exists(SETUP_COMPLETED_FLAG);
    }

    private boolean hasAnyAdminUser() {
        if (databaseManager == null) {
            return false;
        }
        try {
            for (DatabaseManager.UserRecord user : databaseManager.listUsers()) {
                if ("ADMIN".equalsIgnoreCase(user.globalRole())) {
                    return true;
                }
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void markSetupCompleted() {
        try {
            Path parent = SETUP_COMPLETED_FLAG.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(SETUP_COMPLETED_FLAG, "completed=true\n", StandardCharsets.UTF_8);
            setupTokenManager.invalidate();
        } catch (IOException ex) {
            logger.warning("Failed to persist setup completion flag: " + ex.getMessage());
        }
    }

    private String getClientIp(HttpExchange exchange) {
        // One rule for the whole panel (audit, rate limits, sessions, allow-list): the configured trusted proxies.
        return dash.security.ClientIp.resolve(exchange, clientIpMode(), panelAccess.trustedRule());
    }

    private dash.security.ClientIp.Mode clientIpMode() {
        boolean legacy = databaseManager != null
                && "true".equalsIgnoreCase(databaseManager.getGlobalSetting("proxy.trust-forwarded-headers", "false"));
        String configured = databaseManager == null ? "auto" : databaseManager.getGlobalSetting("proxy.client-ip", "auto");
        return dash.security.ClientIp.mode(configured, legacy);
    }

    private boolean isAuthenticated(HttpExchange exchange) {
        return getSession(exchange).isPresent();
    }

    private Optional<SessionInfo> getSession(HttpExchange exchange) {
        String token = extractSessionToken(exchange);
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        SessionInfo session = sessions.get(token);
        if (session == null || session.expiresAt <= System.currentTimeMillis()) {
            return Optional.empty();
        }
        if (twoFactorBlocked(exchange, session.username)) {
            return Optional.empty();
        }
        session.lastSeen = System.currentTimeMillis();
        NeoFeatureHost.setActor(session.username);
        return Optional.of(session);
    }

    private boolean twoFactorEnforced(String user) {
        if (user == null || twoFactor.policy().mode() == dash.mfa.TwoFactorPolicy.Mode.OFF || !twoFactor.usable()) {
            return false;
        }
        Optional<DatabaseManager.UserRecord> info = auth.getUserByUsername(user);
        return twoFactor.standing(user, info.map(DatabaseManager.UserRecord::globalRole).orElse(""),
                info.map(DatabaseManager.UserRecord::bridgeUser).orElse(false))
                == dash.mfa.TwoFactorPolicy.Standing.ENFORCED;
    }

    /** Pages and calls a user may still use while 2FA is required and not yet set up. */
    private boolean twoFactorBlocked(HttpExchange exchange, String user) {
        if (!twoFactorEnforced(user)) {
            return false;
        }
        String path = exchange.getRequestURI().getPath();
        return !(path.equals("/security") || path.startsWith("/security/") || path.startsWith("/webauthn/")
                || path.equals("/action") || path.equals("/logout") || path.equals("/login") || path.equals("/status")
                || path.equals("/health") || path.equals("/api/ui-language") || path.startsWith("/assets/"));
    }

    /** Start page after a sign-in: the security page while a required second factor is missing. */
    private String landingAfterLogin(String user) {
        Optional<DatabaseManager.UserRecord> info = auth.getUserByUsername(user);
        dash.mfa.TwoFactorPolicy.Standing standing = twoFactor.standing(user,
                info.map(DatabaseManager.UserRecord::globalRole).orElse(""),
                info.map(DatabaseManager.UserRecord::bridgeUser).orElse(false));
        return standing == dash.mfa.TwoFactorPolicy.Standing.GRACE || standing == dash.mfa.TwoFactorPolicy.Standing.ENFORCED
                ? "/security" : "/";
    }

    private void sendTwoFactorPage(HttpExchange exchange, String ticket, String error, int status) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        sendResponseWithStatus(exchange, status, dash.web.TwoFactorLoginPage.render(ticket == null ? "" : ticket, error,
                twoFactor.ticketHasTotp(ticket), twoFactor.ticketHasPasskey(ticket)));
    }

    private String extractSessionToken(HttpExchange exchange) {
        if (exchange == null) {
            return null;
        }

        List<String> authHeaders = exchange.getRequestHeaders().get("Authorization");
        if (authHeaders != null) {
            for (String header : authHeaders) {
                if (header == null) {
                    continue;
                }
                String value = header.trim();
                if (value.regionMatches(true, 0, "Bearer ", 0, 7) && value.length() > 7) {
                    return value.substring(7).trim();
                }
            }
        }

        List<String> cookieHeaders = exchange.getRequestHeaders().get("Cookie");
        if (cookieHeaders == null) {
            return null;
        }
        for (String cookieHeader : cookieHeaders) {
            if (cookieHeader == null || cookieHeader.isBlank()) {
                continue;
            }
            String neoSession = extractCookieValue(cookieHeader, "neo_session");
            if (neoSession != null && !neoSession.isBlank()) {
                return neoSession;
            }
            // Backward compatibility for older cookie name.
            String legacySession = extractCookieValue(cookieHeader, "session");
            if (legacySession != null && !legacySession.isBlank()) {
                return legacySession;
            }
        }
        return null;
    }

    private String extractCookieValue(String cookieHeader, String cookieName) {
        if (cookieHeader == null || cookieName == null || cookieName.isBlank()) {
            return null;
        }
        String prefix = cookieName + "=";
        String[] parts = cookieHeader.split(";");
        for (String part : parts) {
            String item = part == null ? "" : part.trim();
            if (item.startsWith(prefix)) {
                return item.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    private long getSessionUserId(HttpExchange exchange) {
        return getSession(exchange).map(s -> s.userId).orElse(-1L);
    }

    private String getSessionUser(HttpExchange exchange) {
        return getSession(exchange).map(s -> s.username).orElse(null);
    }

    private void setSession(HttpExchange exchange, long userId, String username) {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(entry -> entry.getValue().expiresAt < now);
        String token = HttpSecurity.newSessionToken();
        String userAgent = exchange.getRequestHeaders().getFirst("User-Agent");
        if (userAgent != null && userAgent.length() > 300) {
            userAgent = userAgent.substring(0, 300);
        }
        String clientIp = getClientIp(exchange);
        boolean bridge = auth.getUserByUsername(username).map(DatabaseManager.UserRecord::bridgeUser).orElse(false);
        sessions.put(token, new SessionInfo(newSessionId(), userId, username, now + SESSION_TTL_MS, bridge, now,
                userAgent, clientIp));
        try {
            deviceTracker.observe(username, userAgent, clientIp);
        } catch (RuntimeException ex) {
            logger.warning("New-device check failed: " + ex.getMessage());
        }
        exchange.getResponseHeaders().add("Set-Cookie",
                "neo_session=" + token + "; Path=/; Max-Age=43200; HttpOnly; SameSite=Lax"
                        + HttpSecurity.secureCookieSuffix(exchange, configuredHttps()));
    }

    /** Creates an authenticated session for SSO users (called by SsoAuthHandler). */
    /** Finishes an SSO sign-in: asks for the second factor when the user has one, like the password login does. */
    public void completeSsoLogin(HttpExchange exchange, String username) throws IOException {
        if (!twoFactor.usable()) {
            redirect(exchange, "/login?error=2fa_unavailable");
            return;
        }
        String ticket = twoFactor.beginLogin(username);
        if (ticket != null) {
            sendTwoFactorPage(exchange, ticket, null, 200);
            return;
        }
        createAuthenticatedSession(exchange, username);
        WebActionLogger.logLogin(username, getClientIp(exchange));
        redirect(exchange, landingAfterLogin(username));
    }

    public void createAuthenticatedSession(HttpExchange exchange, String username) {
        if (username == null || username.isBlank()) {
            return;
        }
        java.util.Optional<DatabaseManager.UserRecord> user = databaseManager.getUserByUsername(username);
        long userId = user.map(DatabaseManager.UserRecord::id).orElse(-1L);
        setSession(exchange, userId, username);
    }

    /**
     * Drops every session belonging to a user. Permission lookups already fail
     * closed once the account is gone, but without this the deleted user keeps
     * an authenticated session — and the panel around it — until the token's
     * own TTL runs out.
     */
    private void invalidateSessionsFor(String username) {
        if (username == null || username.isBlank()) {
            return;
        }
        sessions.values().removeIf(session -> username.equalsIgnoreCase(session.username()));
    }

    private void clearSession(HttpExchange exchange) {
        String token = extractSessionToken(exchange);
        if (token != null && !token.isBlank()) {
            sessions.remove(token);
        }
        String secureSuffix = HttpSecurity.secureCookieSuffix(exchange, configuredHttps());
        exchange.getResponseHeaders().add("Set-Cookie",
                "neo_session=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax" + secureSuffix);
        exchange.getResponseHeaders().add("Set-Cookie",
                "session=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax" + secureSuffix);
    }

    // ====================================================================== Wave 2 security glue (H1-H4)

    /** Enables the feature modules (onEnable, background jobs) once the web server is up. */
    public synchronized void startFeatures() {
        try {
            dash.feature.FeatureRegistry.install(features);
            // Console history, bulk player actions and announcements act on one fleet server through its console.
            qolPlatform = new NeoQolPlatform(databaseManager, name -> auth == null ? Optional.empty() : auth.getUserByUsername(name),
                    (serverId, command, auditAction, detail) -> {
                        runServerCommandAction(serverId, command, auditAction, detail, "panel");
                        return true;
                    });
            dash.qol.QolPlatform.Holder.install(qolPlatform);
            features.start(featureHost);
        } catch (RuntimeException | LinkageError ex) {
            logger.log(java.util.logging.Level.WARNING, "Feature modules could not start: " + ex.getMessage(), ex);
        }
    }

    /** Stops the module jobs and calls onDisable (reverse order). Safe to call twice. */
    public synchronized void stopFeatures() {
        try {
            features.stop();
        } catch (RuntimeException | LinkageError ex) {
            logger.log(java.util.logging.Level.WARNING, "Feature modules did not stop cleanly: " + ex.getMessage(), ex);
        } finally {
            dash.feature.FeatureRegistry.uninstall(features);
            if (qolPlatform != null) {
                dash.qol.QolPlatform.Holder.uninstall(qolPlatform);
                qolPlatform = null;
            }
            featureHost.close();
        }
    }

    /** Console / CLI access for the allow-list emergency switch and the 2FA recovery commands. */
    public dash.access.PanelAccess panelAccess() {
        return panelAccess;
    }

    public dash.mfa.TwoFactorService twoFactorService() {
        return twoFactor;
    }

    private String rawSessionUser(HttpExchange exchange) {
        String token = extractSessionToken(exchange);
        if (token == null || token.isBlank()) {
            return null;
        }
        SessionInfo session = sessions.get(token);
        return session == null || session.expiresAt <= System.currentTimeMillis() ? null : session.username;
    }

    private String safeReturnTarget(String value) {
        String candidate = value == null ? "" : value.trim();
        if (candidate.startsWith("/") && !candidate.startsWith("//") && !candidate.contains("\\")
                && !candidate.contains("\r") && !candidate.contains("\n")) {
            return candidate;
        }
        return "/";
    }

    private String withActionMessage(String returnTarget, String message) {
        String target = safeReturnTarget(returnTarget);
        int queryIndex = target.indexOf('?');
        String path = queryIndex < 0 ? target : target.substring(0, queryIndex);
        return path + "?msg=" + encodeForQuery(message == null ? "" : message);
    }

    private void completeTwoFactorLogin(HttpExchange exchange, String user, String method) {
        long userId = auth.getUserByUsername(user).map(DatabaseManager.UserRecord::id).orElse(-1L);
        setSession(exchange, userId, user);
        warmServerStatesForUser(userId);
        String ip = getClientIp(exchange);
        WebActionLogger.log("LOGIN_2FA", "user=" + user + " method=" + method + " from " + ip, user, ip);
        WebActionLogger.logLogin(user, ip);
    }

    /** Webhook event {@code security}: new devices and similar security news. */
    private void notifySecurityEvent(String title, String message) {
        try {
            DiscordWebhookManager hooks = NeoDash.getDiscordWebhookManager();
            if (hooks != null) {
                hooks.dispatchEmbed(DiscordWebhookManager.EVENT_SECURITY, title, message, 0xF59E0B);
            }
        } catch (RuntimeException ex) {
            logger.warning("Security notification could not be sent: " + ex.getMessage());
        }
    }

    private boolean isAdminAccount(String user) {
        if (auth.isMainAdmin(user)) {
            return true;
        }
        return auth.getUserByUsername(user).map(u -> "ADMIN".equalsIgnoreCase(u.globalRole())).orElse(false);
    }

    private final class SessionDirectory implements dash.sessions.DeviceTracker.Directory {
        @Override
        public boolean isAdmin(String user) {
            return isAdminAccount(user);
        }

        @Override
        public String mainAdmin() {
            for (DatabaseManager.UserRecord user : databaseManager.listUsers()) {
                if (user.mainAdmin()) {
                    return user.username();
                }
            }
            return "";
        }
    }

    /** The live sessions as the overview module sees them. */
    private final class WebSessionAccess implements dash.sessions.SessionAccess {
        private List<Entry> collect(String onlyUser) {
            long now = System.currentTimeMillis();
            List<Entry> out = new ArrayList<>();
            sessions.forEach((token, s) -> {
                if (s.expiresAt > now && (onlyUser == null || onlyUser.equalsIgnoreCase(s.username))) {
                    out.add(new Entry(s.id, s.username, s.userAgent, s.ip, s.createdAt, s.lastSeen, s.expiresAt, s.bridgeUser));
                }
            });
            out.sort((a, b) -> Long.compare(b.lastSeen(), a.lastSeen()));
            return out;
        }

        @Override
        public List<Entry> list(String user) {
            return user == null ? List.of() : collect(user);
        }

        @Override
        public List<Entry> listAll() {
            return collect(null);
        }

        @Override
        public boolean revoke(String id) {
            return id != null && !id.isBlank() && sessions.entrySet().removeIf(e -> e.getValue().id.equals(id));
        }

        @Override
        public int revokeOthers(String user, String exceptId) {
            return endSessions(user, exceptId);
        }

        @Override
        public int revokeAll(String user) {
            return endSessions(user, null);
        }

        @Override
        public dash.sessions.DeviceTracker devices() {
            return deviceTracker;
        }
    }

    /** Ends the sessions of {@code user} except the one with id {@code exceptId}; returns how many were ended. */
    private int endSessions(String user, String exceptId) {
        if (user == null || user.isBlank()) {
            return 0;
        }
        int[] ended = {0};
        sessions.entrySet().removeIf(e -> {
            boolean hit = user.equalsIgnoreCase(e.getValue().username) && !e.getValue().id.equals(exceptId);
            if (hit) {
                ended[0]++;
            }
            return hit;
        });
        return ended[0];
    }

    /** Allow-list settings in the NeoDash database ({@code features.ip-allowlist.*}, {@code proxy.trusted-proxies}). */
    private final class SettingsPanelAccessStore implements dash.access.PanelAccess.Store {
        @Override
        public dash.access.PanelAccess.Settings load() {
            return new dash.access.PanelAccess.Settings(
                    "true".equalsIgnoreCase(databaseManager.getGlobalSetting("features.ip-allowlist.enabled", "false")),
                    databaseManager.getGlobalSetting("features.ip-allowlist.entries", ""),
                    databaseManager.getGlobalSetting("proxy.trusted-proxies", ""));
        }

        @Override
        public void save(dash.access.PanelAccess.Settings settings) {
            databaseManager.setGlobalSetting("features.ip-allowlist.enabled", Boolean.toString(settings.enabled()));
            databaseManager.setGlobalSetting("features.ip-allowlist.entries", settings.entries());
            databaseManager.setGlobalSetting("proxy.trusted-proxies", settings.trustedProxies());
        }
    }

    private final class TwoFactorDirectory implements dash.mfa.TwoFactorService.Directory {
        @Override
        public List<String> roles() {
            return new ArrayList<>(auth.getRoleNames());
        }

        @Override
        public List<String> users() {
            return new ArrayList<>(auth.getUsers().keySet());
        }

        @Override
        public String roleOf(String user) {
            return auth.getUserByUsername(user).map(DatabaseManager.UserRecord::globalRole).orElse("");
        }

        @Override
        public boolean bridgeUser(String user) {
            return auth.getUserByUsername(user).map(DatabaseManager.UserRecord::bridgeUser).orElse(false);
        }

        @Override
        public boolean mainAdmin(String user) {
            return auth.isMainAdmin(user);
        }

        @Override
        public boolean hasPassword(String user) {
            // Accounts created through the Dash SSO have no password of their own to re-confirm with.
            return auth.getUserByUsername(user).map(u -> !u.bridgeUser()).orElse(false);
        }
    }

    private final class TwoFactorServices implements dash.mfa.TwoFactorHttp.Services {
        @Override
        public String sessionUser(HttpExchange t) {
            return getSessionUser(t);
        }

        @Override
        public boolean sameOrigin(HttpExchange t) {
            return HttpSecurity.isSameOriginMutation(t, configuredPublicPanelOrigin());
        }

        @Override
        public String clientIp(HttpExchange t) {
            return getClientIp(t);
        }

        @Override
        public void send(HttpExchange t, int status, String body) throws IOException {
            sendResponseWithStatus(t, status, body);
        }

        @Override
        public String publicUrl() {
            return configuredPublicPanelUrl();
        }

        @Override
        public boolean https() {
            return configuredHttps();
        }

        @Override
        public void startSession(HttpExchange t, String user, String method) {
            completeTwoFactorLogin(t, user, method);
        }

        @Override
        public String landingFor(String user) {
            return landingAfterLogin(user);
        }
    }

    /** The configured public panel URL (scheme://host[:port]) or empty; passkeys bind to its host. */
    private String configuredPublicPanelUrl() {
        String panelUrl = databaseManager == null ? "" : databaseManager.getGlobalSetting("panel_url",
                System.getProperty("neodash.panel-url", System.getProperty("panel-url", "")));
        return normalizePublicPanelUrl(panelUrl, configuredHttps());
    }

    /** The panel services the feature module gate needs; every method delegates to the helper the pages already use. */
    private final class FeatureServices implements dash.feature.FeatureHttp.Services {
        @Override
        public String sessionUser(HttpExchange exchange) {
            return getSessionUser(exchange);
        }

        @Override
        public boolean sameOriginMutation(HttpExchange exchange) {
            return HttpSecurity.isSameOriginMutation(exchange, configuredPublicPanelOrigin());
        }

        @Override
        public String clientIp(HttpExchange exchange) {
            return getClientIp(exchange);
        }

        @Override
        public void send(HttpExchange exchange, int status, String body) throws IOException {
            sendResponseWithStatus(exchange, status, body);
        }

        @Override
        public void redirect(HttpExchange exchange, String location) throws IOException {
            AdminWebServer.this.redirect(exchange, location);
        }

        @Override
        public String withMessage(String returnTarget, String message) {
            return withActionMessage(returnTarget, message);
        }

        @Override
        public String renderPage(HttpExchange exchange, String user, String title, String crumb, String path, String bodyHtml) {
            return HtmlTemplate.page(title, path, bodyHtml,
                    new HtmlTemplate.Header(HtmlTemplate.routeFor(path), title, crumb, null));
        }

        @Override
        public void loginPage(HttpExchange exchange) throws IOException {
            sendResponse(exchange, renderLoginPage());
        }

        @Override
        public boolean guardrailChallenge(HttpExchange exchange, String message, Map<String, String> params) {
            return false;
        }

        @Override
        public String sessionId(HttpExchange exchange) {
            String token = extractSessionToken(exchange);
            SessionInfo session = token == null ? null : sessions.get(token);
            return session == null ? "" : session.id;
        }
    }

    private boolean ensureAuthenticated(HttpExchange exchange, boolean jsonResponse) throws IOException {
        if (isAuthenticated(exchange)) {
            return true;
        }
        if (jsonResponse) {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Forbidden\"}");
        } else {
            redirect(exchange, "/login");
        }
        return false;
    }

    private boolean ensureWebPermission(HttpExchange exchange, String permission, boolean jsonResponse)
            throws IOException {
        if (!ensureAuthenticated(exchange, jsonResponse)) {
            return false;
        }
        String username = getSessionUser(exchange);
        boolean allowed = userHasWebPermission(username, permission);
        if (allowed) {
            return true;
        }
        WebActionLogger.log("WEB_PERMISSION_DENIED",
                "user=" + username + " permission=" + permission + " path=" + exchange.getRequestURI());
        if (jsonResponse) {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Forbidden\"}");
        } else {
            sendResponseWithStatus(exchange, 403,
                    Nd.errorPage("Missing permission: "
                            + escapeHtml(permission)
                            + ""));
        }
        return false;
    }

    private boolean ensureAnyWebPermission(HttpExchange exchange, boolean jsonResponse, String... permissions)
            throws IOException {
        if (!ensureAuthenticated(exchange, jsonResponse)) {
            return false;
        }
        String username = getSessionUser(exchange);
        if (username != null) {
            for (String permission : permissions) {
                if (permission != null && !permission.isBlank() && userHasWebPermission(username, permission)) {
                    return true;
                }
            }
        }
        String required = String.join(" OR ", java.util.Arrays.stream(permissions)
                .filter(p -> p != null && !p.isBlank())
                .toList());
        WebActionLogger.log("WEB_PERMISSION_DENIED",
                "user=" + username + " permission=" + required + " path=" + exchange.getRequestURI());
        if (jsonResponse) {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Forbidden\"}");
        } else {
            sendResponseWithStatus(exchange, 403,
                    Nd.errorPage("Missing permission: "
                            + escapeHtml(required)
                            + ""));
        }
        return false;
    }

    private boolean userHasWebPermission(String username, String permission) {
        if (username == null || username.isBlank() || permission == null || permission.isBlank()) return false;
        // Own security page and own sessions: every account that exists.
        if (dash.mfa.TwoFactorModule.PERMISSION.equals(permission)) {
            return auth != null && auth.getUserByUsername(username).isPresent();
        }
        if ((auth != null && auth.userHasPermission(username, permission))
                || fleetIntelligenceManager.hasTemporaryGrant(username, permission)) return true;
        // Console history and bulk player actions (dash.qol modules) act on one server: the gate only asks for a fleet
        // account that may see servers, the module then checks the console right of that server (NeoQolPlatform.allowsScope).
        if ("dash.web.console.command".equals(permission) || "dash.web.players.read".equals(permission)) {
            return auth != null && auth.userHasPermission(username, "dash.web.stats.read");
        }
        if ("dash.web.intelligence.read".equals(permission)) {
            return auth != null && (auth.userHasPermission(username, "dash.web.stats.read")
                    || auth.userHasPermission(username, "dash.web.settings.read"));
        }
        if ("dash.web.intelligence.write".equals(permission)) {
            return auth != null && auth.userHasPermission(username, "dash.web.settings.write");
        }
        return false;
    }

    private boolean ensureAdminOrWebPermission(HttpExchange exchange, String permission, boolean jsonResponse)
            throws IOException {
        if (!ensureAuthenticated(exchange, jsonResponse)) {
            return false;
        }
        if (isAdminSession(exchange)) {
            return true;
        }
        return ensureWebPermission(exchange, permission, jsonResponse);
    }

    private Optional<ServerContext> resolveServerContext(long serverId) {
        if (serverId <= 0 || databaseManager == null) {
            return Optional.empty();
        }
        Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
        if (server.isEmpty()) {
            return Optional.empty();
        }

        Path rootPath = resolveHostPath(server.get().pathToDir());

        ServerProcessRunner runner = getRunnerForServer(server.get());
        return Optional.of(new ServerContext(serverId, server.get(), rootPath, runner));
    }

    private ServerProcessRunner getRunnerForServer(DatabaseManager.ServerRecord server) {
        return runners.computeIfAbsent(server.id(), id -> {
            String type = server.runnerType() == null ? "SCREEN" : server.runnerType().trim().toUpperCase(Locale.ROOT);
            if ("DOCKER".equals(type)) {
                String containerId = server.startCommand() == null || server.startCommand().isBlank()
                        ? server.name()
                        : server.startCommand().trim();
                return new DockerRunner(containerId);
            }
            return new ScreenRunner(buildScreenSessionName(server.id(), server.name()), server.startCommand(),
                    resolveHostPath(server.pathToDir()));
        });
    }

    private String buildScreenSessionName(long serverId, String serverName) {
        String safeName = trimToEmpty(serverName)
                .replace(' ', '_')
                .replaceAll("[^A-Za-z0-9_-]", "_")
                .replaceAll("_+", "_")
                .replaceAll("^_+|_+$", "");
        if (safeName.isBlank()) {
            safeName = "Server";
        }
        return serverId + "." + safeName;
    }

    private boolean ensureServerAccess(HttpExchange exchange, long serverId, boolean jsonResponse) throws IOException {
        if (!ensureAuthenticated(exchange, jsonResponse)) {
            return false;
        }
        long userId = getSessionUserId(exchange);
        boolean allowed = databaseManager != null && databaseManager.hasPermissionForServer(userId, serverId);
        if (allowed) {
            return true;
        }
        if (jsonResponse) {
            sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Access denied\"}");
        } else {
            sendResponseWithStatus(exchange, 403,
                    Nd.errorPage("Access denied for server #"
                            + serverId + ""));
        }
        return false;
    }

    /** The console right of one server (as {@link #ensureServerCapability} checks it), without sending an answer. */
    private boolean serverConsoleRight(HttpExchange exchange, long serverId) {
        try {
            return databaseManager != null
                    && databaseManager.hasPermissionForServer(getSessionUserId(exchange), serverId, false, true, false);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean ensureServerCapability(HttpExchange exchange, long serverId,
            boolean requireStartStop, boolean requireConsole, boolean requireFiles, boolean jsonResponse)
            throws IOException {
        if (!ensureAuthenticated(exchange, jsonResponse)) {
            return false;
        }
        long userId = getSessionUserId(exchange);
        boolean allowed = databaseManager != null
                && databaseManager.hasPermissionForServer(userId, serverId, requireStartStop, requireConsole,
                        requireFiles);
        if (allowed) {
            return true;
        }
        if (jsonResponse) {
            sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Access denied\"}");
        } else {
            sendResponseWithStatus(exchange, 403,
                    Nd.errorPage("Missing permission for server #" + serverId));
        }
        return false;
    }

    private boolean ensureServerStartupLogAccess(HttpExchange exchange, long serverId, boolean jsonResponse)
            throws IOException {
        if (!ensureAuthenticated(exchange, jsonResponse)) {
            return false;
        }
        long userId = getSessionUserId(exchange);
        boolean allowed = databaseManager != null
                && (databaseManager.hasPermissionForServer(userId, serverId, true, false, false)
                        || databaseManager.hasPermissionForServer(userId, serverId, false, true, false));
        if (allowed) {
            return true;
        }
        if (jsonResponse) {
            sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Access denied\"}");
        } else {
            sendResponseWithStatus(exchange, 403,
                    Nd.errorPage("Missing permission for startup log."));
        }
        return false;
    }

    private long parseServerId(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    private int parseIntOr(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private long serverIdFromQuery(HttpExchange exchange) {
        return parseServerId(getQueryParam(exchange.getRequestURI().getQuery(), "id"));
    }

    private long serverIdFromParams(Map<String, String> params) {
        String raw = params.get("id");
        if (raw == null) {
            raw = params.get("serverId");
        }
        if (raw == null) {
            raw = params.get("server_id");
        }
        return parseServerId(raw);
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private boolean isChecked(Map<String, String> params, String key) {
        String value = params == null ? null : params.get(key);
        return "1".equals(value)
                || "true".equalsIgnoreCase(trimToEmpty(value))
                || "on".equalsIgnoreCase(trimToEmpty(value));
    }

    private String normalizePublicPanelUrl(String raw, boolean sslEnabled) {
        String url = trimToEmpty(raw);
        if (url.isBlank()) {
            return "";
        }
        if (sslEnabled && url.regionMatches(true, 0, "http://", 0, 7)) {
            url = "https://" + url.substring(7);
        } else if (!url.regionMatches(true, 0, "http://", 0, 7)
                && !url.regionMatches(true, 0, "https://", 0, 8)) {
            url = (sslEnabled ? "https://" : "http://") + url;
        }
        while (url.endsWith("/") && url.length() > "https://".length()) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private Path resolveHostPath(String rawPath) {
        String expanded = expandHostPath(rawPath);
        if (expanded.isBlank()) {
            return serverRoot.toAbsolutePath().normalize();
        }
        Path path = Path.of(expanded);
        if (path.isAbsolute()) {
            return path.toAbsolutePath().normalize();
        }

        Path cwdCandidate = path.toAbsolutePath().normalize();
        if (Files.exists(cwdCandidate)) {
            return cwdCandidate;
        }
        return serverRoot.resolve(path).toAbsolutePath().normalize();
    }

    private String normalizeHostPathForStorage(String rawPath) {
        return resolveHostPath(rawPath).toString();
    }

    private boolean isInsideServerRoot(Path dir) {
        if (dir == null || serverRoot == null) {
            return false;
        }
        try {
            Path root = serverRoot.toRealPath();
            Path real = Files.exists(dir) ? dir.toRealPath() : dir.toAbsolutePath().normalize();
            return real.startsWith(root);
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * Registering a folder as a server lets the panel run its start command. The Main-Admin may use any folder
     * and command (as before); every other settings.write holder is limited to folders below the configured server
     * root and to plain commands (no shell syntax). Returns null when allowed, otherwise a message without host paths.
     */
    private String checkServerRegistration(String actor, Path dir, String startCommand) {
        if (auth != null && auth.isMainAdmin(actor)) {
            return null;
        }
        if (!isInsideServerRoot(dir)) {
            return "Only the Main-Admin can use folders outside the server root.";
        }
        if (overlapsRegisteredServer(dir)) {
            return "This folder already belongs to a server. Only the Main-Admin can add it again.";
        }
        if (startCommand != null && !startCommand.matches("[A-Za-z0-9_./:=@+, -]{1,500}")) {
            return "Only the Main-Admin can use shell syntax in start commands.";
        }
        String launchProblem = startCommandLaunchProblem(startCommand);
        if (launchProblem != null) {
            return launchProblem;
        }
        return null;
    }

    /** A second entry for the folder of another server would hand its files, console and start command to whoever adds it. */
    private boolean overlapsRegisteredServer(Path dir) {
        if (databaseManager == null) {
            return false;
        }
        Path wanted = realOrNormalized(dir);
        for (DatabaseManager.ServerRecord server : databaseManager.listServers()) {
            if (trimToEmpty(server.pathToDir()).isEmpty()) {
                continue;
            }
            Path known = realOrNormalized(resolveHostPath(server.pathToDir()));
            if (wanted.startsWith(known) || known.startsWith(wanted)) {
                return true;
            }
        }
        return false;
    }

    private static Path realOrNormalized(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException ex) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static final java.util.regex.Pattern START_SCRIPT = java.util.regex.Pattern.compile("(\\./)?[A-Za-z0-9_-]{1,64}\\.sh");
    private static final java.util.regex.Pattern JAVA_BINARY = java.util.regex.Pattern.compile("(/[A-Za-z0-9_.+-]+)*/?java");

    /**
     * The start command runs through "bash -lc" as the NeoDash OS user, so for everybody but the Main-Admin it may only
     * start Java or a start script in the server folder: "nc -e /bin/sh ..." or "curl ... -o x" passed the character
     * check before and gave a host shell to anyone with the settings right. JVM agents and OnError hooks are refused.
     */
    public static String startCommandLaunchProblem(String startCommand) {
        String command = startCommand == null ? "" : startCommand.trim();
        if (command.isEmpty()) {
            return null;
        }
        String[] words = command.split("\\s+");
        String first = words[0];
        boolean java = JAVA_BINARY.matcher(first).matches() && !first.contains("..");
        boolean script = START_SCRIPT.matcher(first).matches();
        boolean shellScript = ("bash".equals(first) || "sh".equals(first)) && words.length >= 2
                && START_SCRIPT.matcher(words[1]).matches();
        if (!java && !script && !shellScript) {
            return "Only the Main-Admin can use start commands other than java or a ./start script in the server folder.";
        }
        for (String word : words) {
            String lower = word.toLowerCase(Locale.ROOT);
            if (word.contains("..") || lower.startsWith("-javaagent") || lower.startsWith("-agentlib") || lower.startsWith("-agentpath")
                    || lower.startsWith("-xx:onerror") || lower.startsWith("-xx:onoutofmemoryerror")
                    || lower.startsWith("-xx:+startattachlistener")) {
                return "Only the Main-Admin can use \"" + word + "\" in a start command.";
            }
        }
        return null;
    }

    /** Server names end up in titles, logs and CSV exports: bounded length, no markup characters or control codes. */
    private String validateServerName(String name) {
        String value = name == null ? "" : name.trim();
        if (value.isEmpty() || value.length() > 64) {
            return "Server name must be 1-64 characters.";
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '<' || c == '>' || c == '"' || c == '`') {
                return "Server name may not contain < > \" ` or control characters.";
            }
        }
        return null;
    }

    private String validateScreenStartConfiguration(String runnerType, String pathToDir, String startCommand) {
        if (!"SCREEN".equalsIgnoreCase(trimToEmpty(runnerType))) {
            return null;
        }

        String command = trimToEmpty(startCommand);
        if (command.isBlank()) {
            return "Start command is required.";
        }

        List<String> tokens = tokenizeCommand(command);
        if (!tokens.isEmpty() && "screen".equalsIgnoreCase(tokens.get(0))) {
            return "For SCREEN runner, start command must not call screen directly. Use the real server command (for example ./run.sh --nogui).";
        }

        Optional<Path> scriptPath = resolveScreenStartScriptPath(pathToDir, tokens);
        if (scriptPath.isEmpty() || !Files.isRegularFile(scriptPath.get())) {
            return null;
        }

        try {
            String scriptContent = Files.readString(scriptPath.get(), StandardCharsets.UTF_8);
            boolean launchesScreen = SCREEN_LAUNCH_LINE_PATTERN.matcher(scriptContent).find();
            boolean hasStyGuard = SCREEN_STY_GUARD_PATTERN.matcher(scriptContent).find();
            if (launchesScreen && !hasStyGuard) {
                return "Start script '" + scriptPath.get().getFileName()
                        + "' starts screen itself. Remove nested screen logic or add an STY guard before adding this server.";
            }
        } catch (IOException ex) {
            return "Could not read start script '" + scriptPath.get().getFileName() + "' to validate SCREEN runner safety.";
        }

        return null;
    }

    private Optional<Path> resolveScreenStartScriptPath(String pathToDir, List<String> commandTokens) {
        if (commandTokens == null || commandTokens.isEmpty()) {
            return Optional.empty();
        }

        String first = trimToEmpty(commandTokens.get(0));
        String scriptToken = null;
        if ("sh".equalsIgnoreCase(first) || "bash".equalsIgnoreCase(first)) {
            for (int i = 1; i < commandTokens.size(); i++) {
                String token = trimToEmpty(commandTokens.get(i));
                if (token.isBlank() || token.startsWith("-")) {
                    continue;
                }
                scriptToken = token;
                break;
            }
        } else if (looksLikeShellScriptReference(first)) {
            scriptToken = first;
        }

        if (scriptToken == null || scriptToken.contains("${") || scriptToken.contains("$(")) {
            return Optional.empty();
        }

        Path scriptPath = Path.of(scriptToken);
        if (!scriptPath.isAbsolute()) {
            scriptPath = resolveHostPath(pathToDir).resolve(scriptPath);
        }
        return Optional.of(scriptPath.toAbsolutePath().normalize());
    }

    private List<String> tokenizeCommand(String rawCommand) {
        List<String> tokens = new ArrayList<>();
        if (rawCommand == null || rawCommand.isBlank()) {
            return tokens;
        }

        Matcher matcher = COMMAND_TOKEN_PATTERN.matcher(rawCommand);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (token == null) token = matcher.group(2);
            if (token == null) token = matcher.group(3);
            if (token != null && !token.isBlank()) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    private boolean looksLikeShellScriptReference(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String normalized = token.trim();
        return normalized.endsWith(".sh")
                || normalized.startsWith("./")
                || normalized.startsWith("../")
                || normalized.contains("/")
                || "start.sh".equalsIgnoreCase(normalized)
                || "run.sh".equalsIgnoreCase(normalized);
    }

    private String expandHostPath(String rawPath) {
        String value = rawPath == null ? "" : rawPath.trim();
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
            value = value.substring(1, value.length() - 1).trim();
        }
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            if ("~".equals(value)) {
                return home;
            }
            if (value.startsWith("~/")) {
                return home + value.substring(1);
            }
            if (value.startsWith("$HOME/")) {
                return home + value.substring("$HOME".length());
            }
            if (value.startsWith("${HOME}/")) {
                return home + value.substring("${HOME}".length());
            }
        }
        return value;
    }

    private String resolveAssignableRole(String requestedRole) {
        String normalized = trimToEmpty(requestedRole).toUpperCase(Locale.ROOT);
        if (normalized.isBlank()) {
            return "USER";
        }

        for (String available : availableAssignableRoles()) {
            if (available.equalsIgnoreCase(normalized)) {
                return available;
            }
        }
        return normalized;
    }

    private boolean isKnownAssignableRole(String role) {
        String normalized = trimToEmpty(role).toUpperCase(Locale.ROOT);
        if (normalized.isBlank()) {
            return false;
        }
        return availableAssignableRoles().contains(normalized);
    }

    private Set<String> availableAssignableRoles() {
        Set<String> roles = new java.util.LinkedHashSet<>();
        if (databaseManager != null) {
            Map<String, Integer> fromDb = databaseManager.getRoleValuesMap();
            if (fromDb != null) {
                for (String roleName : fromDb.keySet()) {
                    String normalized = trimToEmpty(roleName).toUpperCase(Locale.ROOT);
                    if (!normalized.isBlank()) {
                        roles.add(normalized);
                    }
                }
            }
        }
        if (roles.isEmpty()) {
            roles.add("ADMIN");
            roles.add("USER");
        }
        return roles;
    }

    private String normalizeServerRole(String role) {
        if (role == null || role.isBlank()) {
            return "VIEWER";
        }
        String normalized = role.trim().toUpperCase(Locale.ROOT);
        if (!"VIEWER".equals(normalized) && !"OPERATOR".equals(normalized) && !"ADMIN".equals(normalized)) {
            return "VIEWER";
        }
        return normalized;
    }

    private String sanitizeServerDirectoryParam(DatabaseManager.ServerRecord server, String rawDir) {
        if (server == null) {
            return null;
        }

        String normalizedDir = rawDir == null ? "" : rawDir.trim().replace('\\', '/');
        if (normalizedDir.startsWith("/")) {
            normalizedDir = normalizedDir.substring(1);
        }
        if (normalizedDir.isBlank()) {
            return "";
        }

        try {
            Path rootPath = resolveHostPath(server.pathToDir());
            Path resolved = resolveSafePath(rootPath, normalizedDir);
            if (resolved == null || !Files.isDirectory(resolved)) {
                return null;
            }
            return rootPath.relativize(resolved).toString().replace('\\', '/');
        } catch (Exception ex) {
            return null;
        }
    }

    private final class SetupHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (isSetupCompleted()) {
                redirect(exchange, "/login");
                return;
            }

            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                handleGet(exchange);
                return;
            }
            if ("POST".equalsIgnoreCase(method)) {
                handlePost(exchange);
                return;
            }
            sendResponseWithStatus(exchange, 405, "Method Not Allowed");
        }

        private void handleGet(HttpExchange exchange) throws IOException {
            boolean adminExists = hasAnyAdminUser();
            if (adminExists && !isAuthenticated(exchange)) {
                redirect(exchange, "/login?setup=1");
                return;
            }
            int step = adminExists ? 2 : parseStep(getQueryParam(exchange.getRequestURI().getQuery(), "step"));
            String message = getQueryParam(exchange.getRequestURI().getQuery(), "message");
            if (!adminExists) {
                try {
                    setupTokenManager.ensureTokenFile();
                } catch (IOException ex) {
                    logger.warning("Failed to create the one-time setup token file: " + ex.getMessage());
                    sendResponseWithStatus(exchange, 500, "Setup token could not be created.");
                    return;
                }
            }
            sendResponse(exchange, SetupPage.render(step, message, setupTokenManager.tokenFile().toString()));
        }

        private void handlePost(HttpExchange exchange) throws IOException {
            if (databaseManager == null) {
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Database unavailable."));
                return;
            }

            byte[] requestBytes = readRequestBodyOrReject(exchange, 1024L * 1024L);
            if (requestBytes == null) {
                return;
            }
            String requestBody = new String(requestBytes, StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(requestBody);

            int step = parseStep(params.get("step"));
            String intent = trimToEmpty(params.get("intent")).toLowerCase(Locale.ROOT);

            switch (step) {
                case 1 -> handleSetupStepAdmin(exchange, params, intent);
                case 2 -> handleSetupStepServer(exchange, params, intent);
                default -> redirect(exchange, "/setup?step=1");
            }
        }

        private void handleSetupStepAdmin(HttpExchange exchange, Map<String, String> params, String intent)
                throws IOException {
            if (!"create_admin".equals(intent)) {
                redirect(exchange, "/setup?step=1");
                return;
            }
            if (hasAnyAdminUser()) {
                sendResponseWithStatus(exchange, 409, "An administrator already exists. Sign in to finish setup.");
                return;
            }

            String username = trimToEmpty(params.get("admin_username"));
            String password = trimToEmpty(params.get("admin_password"));
            String passwordConfirm = trimToEmpty(params.get("admin_password_confirm"));
            String setupToken = trimToEmpty(params.get("setup_token"));

            if (username.isBlank() || password.isBlank()) {
                redirectSetupMessage(exchange, 1, "Username and password are required.");
                return;
            }
            if (password.length() < 12) {
                redirectSetupMessage(exchange, 1, "Password must contain 12-256 characters. The setup token is still valid.");
                return;
            }
            if (password.length() > 256) { redirectSetupMessage(exchange, 1, "Password must contain 12-256 characters. The setup token is still valid."); return; }
            if (!username.matches("[A-Za-z0-9_.-]{3,32}")) { redirectSetupMessage(exchange, 1, "Username must contain 3-32 letters, numbers, dots, underscores or hyphens. The setup token is still valid."); return; }
            if (!password.equals(passwordConfirm)) {
                redirectSetupMessage(exchange, 1, "Passwords do not match.");
                return;
            }
            if (databaseManager.getUserByUsername(username).isPresent()) {
                redirectSetupMessage(exchange, 1, "Username already exists.");
                return;
            }
            if (!setupTokenManager.consumeIfValid(setupToken)) {
                redirectSetupMessage(exchange, 1, "The setup token is invalid, expired or already used.");
                return;
            }

            long adminId;
            try {
                adminId = databaseManager.createUser(username, WebAuth.hashPassword(password), "ADMIN", true);
            } catch (Exception ex) {
                setupTokenManager.regenerate();
                redirectSetupMessage(exchange, 1, "Failed to create admin account.");
                return;
            }

            setSession(exchange, adminId, username);
            FeatureFlags.applySetupPreset(params.get("setup_profile"));
            WebActionLogger.log("SETUP_ADMIN_CREATED", "username=" + username + " from " + getClientIp(exchange));
            redirectSetupMessage(exchange, 2, "Main-Admin account created.");
        }

        private void handleSetupStepServer(HttpExchange exchange, Map<String, String> params, String intent)
                throws IOException {
            if (!isAuthenticated(exchange) || auth == null || !auth.isMainAdmin(getSessionUser(exchange))) {
                sendResponseWithStatus(exchange, 403, "Only the authenticated main administrator can finish setup.");
                return;
            }
            if (!ensureSameOriginMutation(exchange)) {
                return;
            }
            if ("finish".equals(intent) || "skip".equals(intent)) {
                markSetupCompleted();
                redirect(exchange, "/");
                return;
            }
            if (!"create_server".equals(intent)) {
                redirect(exchange, "/setup?step=2");
                return;
            }

            String name = trimToEmpty(params.get("name"));
            String pathToDir = trimToEmpty(params.get("path_to_dir"));
            String startCommand = trimToEmpty(params.get("start_command"));
            String bridgeHost = trimToEmpty(params.get("bridge_host"));
            if (bridgeHost.isBlank()) {
                bridgeHost = "127.0.0.1";
            }
            boolean sslEnabled = isChecked(params, "ssl_enabled");
            String publicUrl = normalizePublicPanelUrl(params.get("public_url"), sslEnabled);
            if (sslEnabled && (bridgeHost.isBlank() || publicUrl.isBlank())) {
                redirectSetupMessage(exchange, 2, "Server Host / IP and Public SSL Panel URL are required when SSL is enabled.");
                return;
            }
            Optional<BridgeConfigAutoDetection> detectedBridge = Optional.empty();
            try {
                if (!pathToDir.isBlank()) {
                    pathToDir = normalizeHostPathForStorage(pathToDir);
                    detectedBridge = detectBridgeConfig(resolveHostPath(pathToDir));
                }
            } catch (Exception ignored) {
            }
            String bridgeSecret = trimToEmpty(params.get("bridge_secret"));
            if (bridgeSecret.isBlank()) {
                bridgeSecret = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgeSecret).orElse("");
            }
            String portRaw = trimToEmpty(params.get("port"));
            String bridgePortRaw = trimToEmpty(params.get("bridge_port"));
            int port;
            try {
                port = portRaw.isBlank() ? 25565 : Integer.parseInt(portRaw);
                if (port < 1 || port > 65535) {
                    throw new NumberFormatException("port-range");
                }
            } catch (NumberFormatException ex) {
                redirectSetupMessage(exchange, 2, "Server port must be between 1 and 65535.");
                return;
            }

            Integer bridgeApiPort;
            try {
                if (bridgePortRaw.isBlank()) {
                    Optional<Integer> inferredBridgePort = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgePort);
                    if (inferredBridgePort.isEmpty()) {
                        inferredBridgePort = detectedBridge.flatMap(BridgeConfigAutoDetection::panelPort);
                    }
                    bridgeApiPort = inferredBridgePort.orElse(8081);
                } else {
                    int parsedBridgePort = Integer.parseInt(bridgePortRaw);
                    if (parsedBridgePort < 1 || parsedBridgePort > 65535) {
                        throw new NumberFormatException("bridge-port-range");
                    }
                    bridgeApiPort = parsedBridgePort;
                }
            } catch (NumberFormatException ex) {
                redirectSetupMessage(exchange, 2, "Bridge port must be between 1 and 65535.");
                return;
            }

            if (name.isBlank() || pathToDir.isBlank() || startCommand.isBlank()) {
                redirectSetupMessage(exchange, 2, "Name, path and start command are required.");
                return;
            }
            String setupNameError = validateServerName(name);
            if (setupNameError != null) {
                redirectSetupMessage(exchange, 2, setupNameError);
                return;
            }
            String screenConfigError = AdminWebServer.this.validateScreenStartConfiguration("SCREEN", pathToDir, startCommand);
            if (screenConfigError != null) {
                redirectSetupMessage(exchange, 2, screenConfigError);
                return;
            }
            if (new ScanServersHandler().minecraftEvidence(resolveHostPath(pathToDir)).isEmpty()) {
                redirectSetupMessage(exchange, 2, "This folder does not contain a Minecraft server. Finish setup without a server and use Install server instead.");
                return;
            }

            try {
                long userId = getSessionUserId(exchange);
                logParsedBridgeTarget(exchange, userId, bridgeHost, bridgeApiPort);
                Optional<Integer> inferredDashPort = detectedBridge.flatMap(BridgeConfigAutoDetection::panelPort);
                if (inferredDashPort.isEmpty()) {
                    inferredDashPort = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgePort);
                }
                int dashPort = inferredDashPort.orElse(8080);

                long serverId = databaseManager.createServer(
                        name,
                        pathToDir,
                        "SCREEN",
                        startCommand,
                        port,
                        bridgeApiPort,
                        bridgeSecret.isBlank() ? null : bridgeSecret,
                        bridgeHost,
                        dashPort,
                        null,
                        null,
                        sslEnabled,
                        publicUrl);

                for (DatabaseManager.UserRecord user : databaseManager.listUsers()) {
                    if ("ADMIN".equalsIgnoreCase(user.globalRole())) {
                        databaseManager.upsertServerPermission(user.id(), serverId, true, true, true);
                    }
                }
                WebActionLogger.log("SETUP_SERVER_CREATED",
                        "serverId=" + serverId + " name=" + name + " from " + getClientIp(exchange));
            } catch (Exception ex) {
                redirectSetupMessage(exchange, 2, "Failed to create server.");
                return;
            }

            markSetupCompleted();
            redirect(exchange, "/");
        }

        private int parseStep(String rawStep) {
            try {
                int step = Integer.parseInt(trimToEmpty(rawStep));
                return Math.max(1, Math.min(step, 2));
            } catch (NumberFormatException ex) {
                return 1;
            }
        }

        private String trimToEmpty(String value) {
            return value == null ? "" : value.trim();
        }

        private void redirectSetupMessage(HttpExchange exchange, int step, String message) throws IOException {
            redirect(exchange, "/setup?step=" + step + "&message=" + encodeForQuery(message));
        }
    }

    private final class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            sendResponse(exchange, "{\"status\":\"ok\"}");
        }
    }

    private final class PublicStatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            List<DatabaseManager.ServerRecord> servers = databaseManager == null
                    ? List.of()
                    : databaseManager.listServers();
            long requestedId = parseServerId(getQueryParam(exchange.getRequestURI().getRawQuery(), "id"));
            DatabaseManager.ServerRecord selected = servers.stream()
                    .filter(item -> item.id() == requestedId)
                    .findFirst()
                    .orElse(servers.isEmpty() ? null : servers.get(0));
            IntelligenceManager manager = selected == null
                    ? fleetIntelligenceManager
                    : intelligenceManagerFor(selected);
            sendResponse(exchange, IntelligencePage.renderPublicStatus(
                    manager.publicStatus(),
                    selected == null ? "NeoDash Fleet" : selected.name(),
                    selected == null ? 0L : selected.id(),
                    intelligenceServerOptions(servers)));
        }
    }

    private final class PublicReportHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!FeatureFlags.enabled("tickets")) {
                sendResponseWithStatus(exchange, 404, "Reports are disabled");
                return;
            }
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                sendResponse(exchange, renderPublicReportPage(null, false));
                return;
            }
            if (!"POST".equalsIgnoreCase(method)) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }

            Map<String, String> params = parseFormData(new String(
                    readRequestBodyStrict(exchange, 16L * 1024L), StandardCharsets.UTF_8));
            String token = trimToEmpty(params.get("form_token"));
            Long expiresAt = publicReportTokens.remove(token);
            if (expiresAt == null || expiresAt < System.currentTimeMillis()) {
                sendResponseWithStatus(exchange, 400, renderPublicReportPage(
                        "This report form expired. Please open a new report page.", false));
                return;
            }
            if (!trimToEmpty(params.get("website")).isBlank()) {
                sendResponseWithStatus(exchange, 400, renderPublicReportPage("Report rejected.", false));
                return;
            }

            String client = getClientIp(exchange);
            long now = System.currentTimeMillis();
            Long previous = publicReportLastSubmit.put(client, now);
            if (previous != null && now - previous < Duration.ofSeconds(20).toMillis()) {
                sendResponseWithStatus(exchange, 429, renderPublicReportPage(
                        "Please wait before submitting another report.", false));
                return;
            }

            long serverId = parseServerId(params.get("server_id"));
            DatabaseManager.ServerRecord server = databaseManager == null ? null : databaseManager.listServers().stream()
                    .filter(candidate -> candidate.id() == serverId).findFirst().orElse(null);
            String reporter = trimToEmpty(params.get("reporter"));
            String target = trimToEmpty(params.get("target_player"));
            String title = trimToEmpty(params.get("title"));
            String body = trimToEmpty(params.get("body"));
            if (server == null || title.isBlank() || body.length() < 8
                    || reporter.length() > 64 || target.length() > 64
                    || title.length() > 120 || body.length() > 4_000) {
                sendResponseWithStatus(exchange, 400, renderPublicReportPage(
                        "Please complete all required fields within their limits.", false));
                return;
            }

            staffWorkflowManager.createTicket(serverId,
                    reporter.isBlank() ? "Public report" : reporter,
                    "player_report", "normal", target, title, body, "");
            WebActionLogger.log("PUBLIC_REPORT_SUBMIT",
                    "serverId=" + serverId + " title=" + title.replaceAll("[^A-Za-z0-9 _.-]", "")
                            + " from " + client);
            sendResponse(exchange, renderPublicReportPage(null, true));
        }
    }

    private String renderPublicReportPage(String error, boolean submitted) {
        List<DatabaseManager.ServerRecord> servers = databaseManager == null ? List.of() : databaseManager.listServers();
        String token = UUID.randomUUID().toString() + UUID.randomUUID();
        publicReportTokens.entrySet().removeIf(entry -> entry.getValue() < System.currentTimeMillis());
        publicReportTokens.put(token, System.currentTimeMillis() + Duration.ofMinutes(30).toMillis());
        StringBuilder options = new StringBuilder();
        for (DatabaseManager.ServerRecord server : servers) {
            options.append("<option value='").append(server.id()).append("'>")
                    .append(escapeHtml(server.name())).append("</option>");
        }
        String notice = error == null || error.isBlank() ? ""
                : "<div class='notice error'>" + escapeHtml(error) + "</div>";
        String panel = submitted
                ? "<section class='panel done'><div class='mark'>✓</div><p class='eyebrow'>Report received</p><h1>Thank you</h1><p>Your report is now available to authorized Dash staff.</p></section>"
                : "<section class='panel'><div class='mark'>D</div><p class='eyebrow'>Dash secure report</p><h1>Report an issue</h1><p class='lead'>This page only submits a report. It does not provide access to the dashboard.</p>"
                + notice + (servers.isEmpty() ? "<div class='notice error'>No report destination is currently available.</div>"
                : "<form method='post' action='/report'><input type='hidden' name='form_token' value='" + token + "'>"
                + "<label>Server<select name='server_id' required>" + options + "</select></label>"
                + "<label>Your Minecraft name<input name='reporter' maxlength='64' autocomplete='nickname' placeholder='Optional'></label>"
                + "<label>Player involved<input name='target_player' maxlength='64' placeholder='Optional'></label>"
                + "<label>Short title<input name='title' required maxlength='120' placeholder='What happened?'></label>"
                + "<label>Details<textarea name='body' required minlength='8' maxlength='4000' rows='7' placeholder='Include the time, place and relevant details.'></textarea></label>"
                + "<label class='trap' aria-hidden='true'>Website<input name='website' tabindex='-1' autocomplete='off'></label>"
                + "<button>Submit report</button><p class='privacy'>Do not include passwords, access tokens or unrelated personal information.</p></form>") + "</section>";
        return "<!doctype html><html lang='en'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>Report - Dash</title>"
                + "<style>*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:22px;background:#080b14;color:#e8edf7;font-family:Inter,system-ui,sans-serif}.panel{width:min(100%,620px);border:1px solid #273044;border-radius:8px;background:#101624;padding:clamp(22px,5vw,40px);box-shadow:0 24px 70px #0008}.mark{display:grid;place-items:center;width:40px;height:40px;border-radius:7px;background:#22d3ee;color:#04212a;font-weight:900}.eyebrow{margin:18px 0 6px;color:#67e8f9;font-size:12px;font-weight:800;text-transform:uppercase}.panel h1{margin:0;font-size:clamp(25px,5vw,36px);line-height:1.08}.lead,.done p{color:#94a3b8;line-height:1.6}.notice{margin-top:16px;border:1px solid #22d3ee44;border-radius:7px;background:#22d3ee12;padding:11px 13px}.notice.error{border-color:#fb718544;background:#fb718512;color:#fecdd3}form{display:grid;gap:15px;margin-top:24px}label{display:grid;gap:7px;color:#cbd5e1;font-size:13px;font-weight:700}input,select,textarea{width:100%;min-height:43px;border:1px solid #334155;border-radius:7px;background:#070b15;padding:11px 12px;color:#e2e8f0;font:inherit;outline:none}textarea{resize:vertical}input:focus,select:focus,textarea:focus{border-color:#22d3ee;box-shadow:0 0 0 3px #22d3ee1c}button{min-height:45px;border:0;border-radius:7px;background:#22d3ee;color:#05202a;font-weight:900;cursor:pointer}.privacy{margin:0;color:#64748b;font-size:11px;line-height:1.5}.trap{position:absolute;left:-10000px}</style></head><body>"
                + panel + "</body></html>";
    }

    private final class LogoutHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if (!"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method)) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            cleanupKnownBridgeSessions(getSessionUserId(exchange));
            clearSession(exchange);
            WebActionLogger.logLogout(getClientIp(exchange));
            redirect(exchange, "/login");
        }
    }

    private final class PageHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                String path = exchange.getRequestURI().getPath();
                String query = exchange.getRequestURI().getQuery();

                if ("/login".equals(path)) {
                    if (isAuthenticated(exchange)) {
                        redirect(exchange, "/");
                    } else {
                        Map<String, String> qp = parseQueryParams(query);
                        String ssoError = qp.get("error");
                        if ("sso_expired".equals(ssoError)) {
                            sendResponse(exchange, renderLoginPageWithError("SSO link has expired. Please try again."));
                        } else if ("sso_invalid".equals(ssoError)) {
                            sendResponse(exchange, renderLoginPageWithError("SSO authentication failed. Invalid or replayed link."));
                        } else if ("2fa_unavailable".equals(ssoError)) {
                            sendResponse(exchange, renderLoginPageWithError(
                                    "Two-step verification is unavailable. Ask an administrator to reset it from the NeoDash console."));
                        } else if ("2fa_expired".equals(ssoError)) {
                            sendResponse(exchange, renderLoginPageWithError("The sign-in took too long. Please sign in again."));
                        } else {
                            sendResponse(exchange, renderLoginPage());
                        }
                    }
                    return;
                }

                if (!isAuthenticated(exchange)) {
                    String rawUser = rawSessionUser(exchange);
                    if (rawUser != null && twoFactorEnforced(rawUser)) {
                        redirect(exchange, "/security");
                        return;
                    }
                    sendResponse(exchange, renderLoginPage());
                    return;
                }

                if ("/".equals(path)) {
                    long userId = getSessionUserId(exchange);
                    warmServerStatesForUser(userId);
                    String message = getQueryParam(query, "message");
                    sendResponse(exchange,
                            DashboardPage.renderForUser(userId, getSessionUser(exchange), message));
                    return;
                }

                if ("/createServer".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                        return;
                    }
                    String message = getQueryParam(query, "message");
                    String error = getQueryParam(query, "error");
                    sendResponse(exchange, CreateServerPage.render(getSessionUserId(exchange), message, error));
                    return;
                }

                if ("/installServer".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                        return;
                    }
                    String message = getQueryParam(query, "message");
                    String error = getQueryParam(query, "error");
                    String warning = getQueryParam(query, "warning");
                    sendResponse(exchange, InstallServerPage.render(getSessionUserId(exchange), message, error, warning, serverRoot));
                    return;
                }

                if ("/users".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.users.manage", false)) {
                        return;
                    }
                    String actorUsername = getSessionUser(exchange);
                    boolean actorIsMainAdmin = auth != null && auth.isMainAdmin(actorUsername);
                    String generatedCode = getQueryParam(query, "code");
                    String message = getQueryParam(query, "message");
                    List<RegistrationApprovalManager.PendingRegistration> pendingRegistrations =
                            NeoDash.getRegistrationApprovalManager() == null
                                    ? List.of()
                                    : NeoDash.getRegistrationApprovalManager().listPending();

                    Map<String, List<DatabaseManager.UserServerAssignment>> assignmentsByUser = new HashMap<>();
                    for (DatabaseManager.UserRecord user : databaseManager.listUsers()) {
                        assignmentsByUser.put(user.username(), databaseManager.getServerAssignmentsForUser(user.id()));
                    }

                    sendResponse(exchange, UsersPage.render(
                            getSessionUserId(exchange),
                            auth == null ? Map.of() : auth.getUsers(),
                            auth == null ? List.of("ADMIN", "USER") : auth.getRoleNames(),
                            auth == null ? Map.of("ADMIN", 1000, "USER", 100) : auth.getRoleValues(),
                            actorUsername,
                            actorIsMainAdmin,
                            generatedCode,
                            message,
                            pendingRegistrations,
                            databaseManager.listServers(),
                            assignmentsByUser,
                            auth == null ? List.of() : auth.getPendingBridgeUsers()));
                    return;
                }

                if ("/permissions".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.permissions.manage", false)) {
                        return;
                    }
                    String selectedRole = getQueryParam(query, "role");
                    String message = getQueryParam(query, "message");
                    String actorUsername = getSessionUser(exchange);
                    boolean actorIsMainAdmin = auth != null && auth.isMainAdmin(actorUsername);
                    int actorRoleValue = auth == null ? 0 : auth.getActorRoleValue(actorUsername);

                    sendResponse(exchange, PermissionsPage.render(
                            getSessionUserId(exchange),
                            auth == null ? Map.of("ADMIN", List.of("*"), "USER", List.of()) : rolesWithPermissionsAsLists(),
                            auth == null ? Map.of("ADMIN", 1000, "USER", 100) : auth.getRoleValues(),
                            selectedRole,
                            message,
                            actorIsMainAdmin,
                            actorRoleValue));
                    return;
                }

                if ("/audit".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.audit.read", false)) {
                        return;
                    }
                    String search = getQueryParam(query, "q");
                    String export = getQueryParam(query, "export");
                    if ("csv".equalsIgnoreCase(export) || "json".equalsIgnoreCase(export)) {
                        sendAuditExport(exchange, search, export);
                        return;
                    }
                    sendResponse(exchange, AuditLogPage.render(getSessionUserId(exchange), search));
                    return;
                }

                if ("/scheduled-tasks".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.tasks.write", false)) {
                        return;
                    }
                    String message = getQueryParam(query, "message");
                    sendResponse(exchange, ScheduledTasksPage.render(message));
                    return;
                }

                if ("/plugin-settings".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                        return;
                    }
                    String message = getQueryParam(query, "message");
                    sendResponse(exchange, PluginSettingsPage.render(message));
                    return;
                }

                if ("/updates".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.updates.read", false)) {
                        return;
                    }
                    long currentUserId = getSessionUserId(exchange);
                    String message = getQueryParam(query, "message");
                    String error = getQueryParam(query, "error");
                    List<DatabaseManager.ServerRecord> servers = databaseManager == null
                            ? List.of()
                            : databaseManager.getServersForUser(currentUserId);
                    sendResponse(exchange, UpdatesPage.render(
                            currentUserId,
                            resolveCurrentNeoDashVersion(),
                            servers,
                            message,
                            error));
                    return;
                }

                if ("/ai".equals(path)) {
                    // The internal AI was removed; its address leads to the page for external AI assistants.
                    redirect(exchange, "/ai-access");
                    return;
                }

                if ("/doctor".equals(path)) {
                    redirect(exchange, "/ai-access");
                    return;
                }

                if ("/notifications".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                        return;
                    }
                    sendResponse(exchange, NotificationSettingsPage.render(
                            databaseManager,
                            getQueryParam(query, "message"),
                            googleDriveRedirectUri(exchange)));
                    return;
                }

                if ("/groups".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.stats.read", false)) {
                        return;
                    }
                    long currentUserId = getSessionUserId(exchange);
                    List<DatabaseManager.ServerRecord> servers = databaseManager == null
                            ? List.of()
                            : databaseManager.getServersForUser(currentUserId);
                    sendResponse(exchange, ServerGroupsPage.render(
                            databaseManager,
                            servers,
                            getQueryParam(query, "message")));
                    return;
                }

                if ("/guardian".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.guardian.read", false)) {
                        return;
                    }
                    long currentUserId = getSessionUserId(exchange);
                    List<DatabaseManager.ServerRecord> servers = databaseManager == null
                            ? List.of()
                            : databaseManager.getServersForUser(currentUserId);
                    long selectedId = parseServerId(getQueryParam(query, "id"));
                    if (selectedId <= 0 && !servers.isEmpty()) {
                        selectedId = servers.get(0).id();
                    }
                    sendResponse(exchange, GuardianPage.render(
                            currentUserId,
                            servers,
                            selectedId,
                            getQueryParam(query, "message"),
                            getQueryParam(query, "error")));
                    return;
                }

                if ("/graphs".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.stats.read", false)) {
                        return;
                    }
                    long currentUserId = getSessionUserId(exchange);
                    List<DatabaseManager.ServerRecord> servers = databaseManager == null
                            ? List.of()
                            : databaseManager.getServersForUser(currentUserId);
                    sendResponse(exchange, GraphsPage.render(databaseManager, servers));
                    return;
                }

                if ("/operations".equals(path)) {
                    redirect(exchange, "/intelligence");
                    return;
                }

                if ("/intelligence".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.intelligence.read", false)) {
                        return;
                    }
                    long currentUserId = getSessionUserId(exchange);
                    List<DatabaseManager.ServerRecord> servers = databaseManager == null
                            ? List.of()
                            : databaseManager.getServersForUser(currentUserId);
                    long requestedId = parseServerId(getQueryParam(query, "id"));
                    Optional<DatabaseManager.ServerRecord> requested = servers.stream()
                            .filter(item -> item.id() == requestedId)
                            .findFirst();
                    boolean denied = requestedId > 0 && requested.isEmpty();
                    DatabaseManager.ServerRecord selected = requested
                            .orElse(servers.isEmpty() ? null : servers.get(0));
                    IntelligenceManager manager = selected == null
                            ? fleetIntelligenceManager
                            : intelligenceManagerFor(selected);
                    String message = firstNonBlank(getQueryParam(query, "message"), getQueryParam(query, "msg"));
                    if (denied) {
                        message = "No access to the selected server.";
                    } else if (selected == null && message.isBlank()) {
                        message = "Add or assign a server to activate server-scoped intelligence workflows.";
                    }
                    String search = getQueryParam(query, "q");
                    String player = getQueryParam(query, "player");
                    String intelligenceHtml;
                    try {
                        intelligenceHtml = IntelligencePage.render(
                                manager,
                                fleetIntelligenceManager,
                                message,
                                query,
                                selected != null && userHasWebPermission(getSessionUser(exchange), "dash.web.intelligence.write"),
                                userHasWebPermission(getSessionUser(exchange), "dash.web.users.manage"),
                                getSessionUser(exchange),
                                selected == null ? 0L : selected.id(),
                                intelligenceServerOptions(servers),
                                intelligenceRuntimeMetrics(selected),
                                fleetIntelligenceSearch(servers, search),
                                fleetPlayerIdentities(servers, player));
                    } catch (RuntimeException | LinkageError ex) {
                        String incident = java.util.UUID.randomUUID().toString().substring(0, 8);
                        logger.log(java.util.logging.Level.SEVERE,
                                "Intelligence page render failed (incident " + incident + ")", ex);
                        intelligenceHtml = IntelligencePage.renderUnavailable(incident);
                    }
                    sendResponse(exchange, intelligenceHtml);
                    return;
                }

                if ("/maintenance".equals(path)) {
                    if (!ensureWebPermission(exchange, "dash.web.stats.read", false)) {
                        return;
                    }
                    long currentUserId = getSessionUserId(exchange);
                    List<DatabaseManager.ServerRecord> servers = databaseManager == null
                            ? List.of()
                            : databaseManager.getServersForUser(currentUserId);
                    refreshSmartAlertNotifications(servers);
                    Set<Long> visibleServerIds = servers.stream()
                            .map(DatabaseManager.ServerRecord::id)
                            .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
                    NotificationCenter notificationCenter = new NotificationCenter(databaseManager);
                    List<NotificationCenter.Notification> notifications =
                            notificationCenter.listForServers(visibleServerIds, 40);
                    int unreadNotifications = notificationCenter.unreadCountForServers(visibleServerIds);
                    long selectedId = parseServerId(getQueryParam(query, "id"));
                    Optional<DatabaseManager.ServerRecord> selected = Optional.empty();
                    if (selectedId > 0) {
                        selected = servers.stream().filter(server -> server.id() == selectedId).findFirst();
                    }
                    String error = getQueryParam(query, "error");
                    if (selectedId > 0 && selected.isEmpty() && (error == null || error.isBlank())) {
                        error = "No access to the selected server.";
                    }
                    if (selected.isEmpty() && !servers.isEmpty()) {
                        selected = Optional.of(servers.get(0));
                    }
                    Path selectedRoot = null;
                    if (selected.isPresent()) {
                        try {
                            selectedRoot = resolveHostPath(selected.get().pathToDir());
                        } catch (RuntimeException ex) {
                            error = "The selected server path is invalid.";
                        }
                    }
                    List<MaintenancePage.UpdateCandidate> updateCandidates = selected
                            .map(server -> loadMaintenanceUpdateCandidates(server.id()))
                            .orElse(List.of());
                    StaffWorkflowManager.ServerWorkflow staffWorkflow = selected
                            .map(server -> staffWorkflowManager.forServer(server.id(), 40))
                            .orElse(StaffWorkflowManager.ServerWorkflow.empty());
                    Path insightsRoot = selectedRoot;
                    ServerInsightsManager.ServerInsights serverInsights = selected
                            .map(server -> new ServerInsightsManager(databaseManager).recordAndSummarize(
                                    server.id(),
                                    insightsRoot,
                                    ServerStateCache.getSnapshot(server.id(), server)))
                            .orElse(ServerInsightsManager.ServerInsights.empty());
                    boolean canManageFiles = selected.isPresent()
                            && databaseManager != null
                            && databaseManager.hasPermissionForServer(
                                    currentUserId, selected.get().id(), false, false, true);
                    sendResponse(exchange, MaintenancePage.render(
                            currentUserId,
                            servers,
                            selected.orElse(null),
                            selectedRoot,
                            notifications,
                            unreadNotifications,
                            updateCandidates,
                            staffWorkflow,
                            serverInsights,
                            canManageFiles,
                            getQueryParam(query, "message"),
                            error,
                            getQueryParam(query, "tab")));
                    return;
                }

                if (!isServerContextPagePath(path)) {
                    sendResponse(exchange, DashboardPage.renderForUser(getSessionUserId(exchange), getSessionUser(exchange)));
                    return;
                }

                long serverId = serverIdFromQuery(exchange);
                if (serverId <= 0) {
                    sendMissingRequiredId(exchange, "PageHandler", null);
                    return;
                }
                if (!ensureServerAccess(exchange, serverId, false)) {
                    return;
                }

                String html;
                if ("/server".equals(path)) {
                    Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
                    if (server.isEmpty()) {
                        sendResponseWithStatus(exchange, 404,
                                Nd.errorPage("Server not found."));
                        return;
                    }
                    DatabaseManager.ServerRecord serverRecord = server.get();
                    String selectedDir = sanitizeServerDirectoryParam(serverRecord,
                            getQueryParam(exchange.getRequestURI().getQuery(), "dir"));
                    if (selectedDir == null) {
                        sendResponseWithStatus(exchange, 403,
                                Nd.errorPage("Invalid directory path."));
                        return;
                    }
                    long currentUserId = getSessionUserId(exchange);
                    ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshot(serverId, serverRecord);
                    String forceNativeRaw = getQueryParam(query, "native");
                    boolean forceNative = "1".equals(forceNativeRaw)
                            || "true".equalsIgnoreCase(forceNativeRaw);
                    boolean canUseBridge = canUsePluginInterface(currentUserId, serverId);
                    if (!forceNative && canUseBridge && serverRecord.usePluginInterface() && snapshot.online()
                            && pluginInterfaceReachable(serverRecord)) {
                        String ssoUrl = buildSsoRedirectUrl(exchange, serverRecord, getSessionUser(exchange));
                        if (ssoUrl != null) {
                            redirect(exchange, ssoUrl);
                            return;
                        }
                    }
                    boolean canStart = databaseManager.hasOfflineStartPermission(currentUserId, serverId);
                    boolean canFiles = databaseManager.hasOfflineFilesPermission(currentUserId, serverId);
                    boolean canProperties = databaseManager.hasOfflinePropertiesPermission(currentUserId, serverId);
                    String processRunningRaw = getQueryParam(query, "processRunning");
                    String startupLogRaw = getQueryParam(query, "startupLog");
                    boolean processRunning = isLocalServerProcessRunning(serverRecord)
                            || "1".equals(processRunningRaw)
                            || "true".equalsIgnoreCase(processRunningRaw);
                    boolean showStartupLog = "1".equals(startupLogRaw)
                            || "true".equalsIgnoreCase(startupLogRaw);
                    html = DashboardPage.renderServer(serverId, serverRecord, selectedDir, canStart, canFiles,
                            canProperties, processRunning, showStartupLog);
                } else if ("/files".equals(path)) {
                    if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                        return;
                    }
                    String rel = getQueryParam(query, "path");
                    html = renderFilesPage(serverId, rel == null ? "" : rel);
                } else if ("/files/edit".equals(path)) {
                    if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                        return;
                    }
                    String rel = getQueryParam(query, "path");
                    if (rel == null || rel.isBlank()) {
                        redirect(exchange, "/files?id=" + serverId);
                        return;
                    }
                    html = renderFileEditor(serverId, rel);
                } else if ("/settings".equals(path)) {
                    redirect(exchange, "/server/settings?id=" + serverId);
                    return;
                } else if ("/players".equals(path)) {
                    Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
                    if (server.isEmpty()) {
                        sendResponseWithStatus(exchange, 404,
                                Nd.errorPage("Server not found."));
                        return;
                    }
                    html = PlayersPage.render(serverId, server.get(), serverConsoleRight(exchange, serverId));
                } else if ("/console".equals(path)) {
                    Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
                    if (server.isEmpty()) {
                        sendResponseWithStatus(exchange, 404,
                                Nd.errorPage("Server not found."));
                        return;
                    }
                    html = ConsolePage.render(serverId, server.get(), serverConsoleRight(exchange, serverId));
                } else if ("/plugins".equals(path)) {
                    if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                        return;
                    }
                    html = renderPluginsPage(serverId);
                } else {
                    html = DashboardPage.renderForUser(getSessionUserId(exchange), getSessionUser(exchange));
                }
                sendResponse(exchange, html);
            } catch (Exception e) {
                if (isClientDisconnect(e)) {
                    logger.fine("Client disconnected during page response: " + e.getMessage());
                } else {
                    e.printStackTrace();
                    try {
                        String errorHtml = "<h1>Dashboard Render Error</h1><pre>"
                                + escapeHtml(String.valueOf(e.getMessage())) + "</pre>";
                        sendResponseWithStatus(exchange, 500, errorHtml);
                    } catch (IOException ignored) {
                        // Response stream already closed — nothing more we can do
                    }
                }
            }
        }
    }

    /** Sets the HtmlTemplate UI language ThreadLocal from the session user's DB preference. */
    private void applyUiLanguageFor(HttpExchange exchange) {
        String cookie = exchange.getRequestHeaders().getFirst("Cookie");
        String accept = exchange.getRequestHeaders().getFirst("Accept-Language");
        try {
            long uid = getSessionUserId(exchange);
            String saved = databaseManager == null || uid <= 0 ? null : databaseManager.getUserLanguage(uid);
            HtmlTemplate.setUiLanguagePreference(saved);
            HtmlTemplate.setUiLanguage(dash.web.I18n.resolve(saved, cookie, accept));
        } catch (Exception ignored) {
            HtmlTemplate.setUiLanguage(dash.web.I18n.resolve(null, cookie, accept));
        }
    }

    private void applyUiUserFor(HttpExchange exchange) {
        try {
            HtmlTemplate.setUiUserId(getSessionUserId(exchange));
        } catch (Exception ignored) {
            HtmlTemplate.setUiUserId(-1L);
        }
    }

    private void applyUiPermissionsFor(HttpExchange exchange) {
        try {
            String username = getSessionUser(exchange);
            if (username == null || username.isBlank() || auth == null) {
                HtmlTemplate.setUiPermissions(Set.of());
                return;
            }
            Set<String> grants = new java.util.LinkedHashSet<>(auth.getEffectivePermissions(username));
            grants.add(dash.mfa.TwoFactorModule.PERMISSION);
            if (auth.isMainAdmin(username)) {
                grants.add("MAIN_ADMIN");
            }
            grants.remove("SYSTEM_CONTROL");
            if (canControlSystem(username)) {
                grants.add("SYSTEM_CONTROL");
            }
            if (auth.userHasPermission(username, "dash.web.stats.read")
                    || auth.userHasPermission(username, "dash.web.settings.read")) {
                grants.add("dash.web.intelligence.read");
            }
            if (auth.userHasPermission(username, "dash.web.settings.write")) {
                grants.add("dash.web.intelligence.write");
            }
            if (auth.userHasPermission(username, "dash.web.stats.read")) {
                grants.add("dash.web.console.read");
                grants.add("dash.web.players.read");
                grants.add("dash.web.plugins.read");
                grants.add("dash.web.backups.read");
                grants.add("dash.web.files.read");
            }
            if (auth.userHasPermission(username, "dash.web.settings.write")) {
                grants.add("dash.web.backups.create");
                grants.add("dash.web.server.control");
                grants.add("dash.web.players.kick");
                grants.add("dash.web.players.ban");
                grants.add("dash.web.whitelist.manage");
                grants.add("dash.web.plugins.manage");
            }
            fleetIntelligenceManager.temporaryGrants(true).stream()
                    .filter(grant -> grant.username().equalsIgnoreCase(username))
                    .map(IntelligenceManager.TemporaryGrant::permission)
                    .forEach(grants::add);
            HtmlTemplate.setUiPermissions(grants);
        } catch (Exception ignored) {
            HtmlTemplate.setUiPermissions(Set.of());
        }
    }

    private boolean isServerContextPagePath(String path) {
        // Pages listed here require a ?id= server parameter.
        // /installServer, /createServer, and other top-level pages must NOT be listed here.
        return "/server".equals(path)
                || "/files".equals(path)
                || "/files/edit".equals(path)
                || "/console".equals(path)
                || "/settings".equals(path)
                || "/players".equals(path)
                || "/plugins".equals(path)
                || "/server/permissions".equals(path);
    }

    private final class ConsoleApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400, "{\"success\":false,\"error\":\"Missing id\"}");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, true, false, true)) {
                return;
            }
            startLogPumpForServer(serverId);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            sendResponse(exchange, getConsoleOutput(serverId));
        }
    }

    private final class ProxyConsoleApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                handleGet(exchange);
                return;
            }
            if ("POST".equalsIgnoreCase(method)) {
                handlePost(exchange);
                return;
            }
            sendResponseWithStatus(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
        }

        private void handleGet(HttpExchange exchange) throws IOException {
            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                sendProxyJson(exchange, 400, "{\"success\":false,\"error\":\"Missing id\"}");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, true, false, true)) {
                return;
            }

            Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
            if (server.isEmpty()) {
                sendProxyJson(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }

            try {
                String json = bridgeApiClient.fetchConsoleLogs(server.get()).join();
                sendProxyJson(exchange, 200, normalizeConsoleArrayPayload(json));
            } catch (Exception ex) {
                sendProxyJson(exchange, 200, "[]");
            }
        }

        private void handlePost(HttpExchange exchange) throws IOException {
            byte[] requestBody = readRequestBodyOrReject(exchange, 1024L * 1024L);
            if (requestBody == null) {
                return;
            }
            Map<String, String> params = parseFormData(new String(requestBody, StandardCharsets.UTF_8));

            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                serverId = serverIdFromQuery(exchange);
            }
            if (serverId <= 0) {
                sendProxyJson(exchange, 400, "{\"success\":false,\"error\":\"Missing id\"}");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, true, false, true)) {
                return;
            }

            Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
            if (server.isEmpty()) {
                sendProxyJson(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }

            String command = params.getOrDefault("command", "").trim();
            if (command.isBlank()) {
                sendProxyJson(exchange, 400, "{\"success\":false,\"error\":\"Missing command\"}");
                return;
            }

            boolean ok;
            try {
                ok = bridgeApiClient.sendConsoleCommand(server.get(), command).join();
            } catch (Exception ex) {
                ok = false;
            }

            if (ok) {
                sendProxyJson(exchange, 200, "{\"success\":true}");
            } else {
                sendProxyJson(exchange, 502, "{\"success\":false,\"error\":\"Bridge command failed\"}");
            }
        }

        private void sendProxyJson(HttpExchange exchange, int status, String json) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, status, json == null ? "[]" : json);
        }

        private String normalizeConsoleArrayPayload(String json) {
            if (json == null) {
                return "[]";
            }
            String trimmed = json.trim();
            if (trimmed.isEmpty()) {
                return "[]";
            }
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                return trimmed;
            }
            StringBuilder out = new StringBuilder("[");
            String[] lines = trimmed.split("\\R", -1);
            boolean first = true;
            for (String line : lines) {
                if (line == null || line.isEmpty()) {
                    continue;
                }
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append('"').append(escapeJson(line)).append('"');
            }
            out.append(']');
            return out.toString();
        }
    }

    private final class GuardianProxyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod() == null ? "GET" : exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            if (!"GET".equals(method) && !"POST".equals(method)) {
                sendGuardianProxyJson(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }

            String requestBody = "";
            Map<String, String> formParams = Map.of();
            if ("POST".equals(method)) {
                requestBody = new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8);
                formParams = parseFormData(requestBody);
            }

            String path = exchange.getRequestURI() == null ? "" : exchange.getRequestURI().getPath();
            // Only plain, already-normalised guardian routes are forwarded to the bridge: no dot segments, no
            // percent-encoding, no empty segments. The permission check below keys on the route text, so a
            // path like /api/guardian/../x must never reach the bridge.
            String rawGuardianPath = exchange.getRequestURI() == null ? "" : exchange.getRequestURI().getRawPath();
            if (rawGuardianPath == null || !rawGuardianPath.equals(path) || path.contains("..")
                    || !path.matches("/api/guardian(/[A-Za-z0-9_-][A-Za-z0-9._-]*)*/?")) {
                sendGuardianProxyJson(exchange, 400, "{\"success\":false,\"error\":\"Invalid guardian path\"}");
                return;
            }
            if ("/api/guardian/bridge-health".equals(path)) {
                handleGuardianBridgeHealth(exchange, method);
                return;
            }
            if ("/api/guardian/cross-search".equals(path)) {
                handleGuardianCrossSearch(exchange, method);
                return;
            }

            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                serverId = serverIdFromParams(formParams);
            }
            if (serverId <= 0) {
                sendGuardianProxyJson(exchange, 400, "{\"success\":false,\"error\":\"Missing id\"}");
                return;
            }

            if (!ensureGuardianPermission(exchange, method, exchange.getRequestURI().getPath())) {
                return;
            }
            if (!ensureServerAccess(exchange, serverId, true)) {
                return;
            }
            String guardianRoute = path == null ? "" : path.toLowerCase(Locale.ROOT);
            if ("POST".equals(method) && !guardianRoute.contains("plan") && !guardianRoute.contains("preview")) {
                String guardianAction = guardianRoute.contains("/rollback") ? "guardian_rollback"
                        : guardianRoute.contains("/restore") ? "guardian_restore"
                        : guardianRoute.contains("/purge") ? "guardian_purge" : null;
                if (guardianAction != null) {
                    Map<String, String> guardPayload = new LinkedHashMap<>(
                            parseQueryParams(exchange.getRequestURI().getRawQuery()));
                    guardPayload.putAll(formParams);
                    guardPayload.put("action", guardianAction);
                    if (!enforceGuardrail(exchange, serverId, guardianAction, guardPayload, true, "/guardian")) {
                        return;
                    }
                }
            }

            Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
            if (server.isEmpty()) {
                sendGuardianProxyJson(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }
            DatabaseManager.ServerRecord targetServer = server.get();
            if (!targetServer.usePluginInterface()) {
                sendGuardianProxyJson(exchange, 400, "{\"success\":false,\"error\":\"Plugin interface is disabled for this server\"}");
                return;
            }

            String endpoint = guardianEndpoint(exchange);
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            Duration timeout = "POST".equals(method) ? Duration.ofSeconds(15) : Duration.ofSeconds(5);
            try {
                BridgeApiClient.BridgeResponse response = bridgeApiClient.sendAuthenticatedRequest(
                        targetServer,
                        endpoint,
                        method,
                        "POST".equals(method) ? requestBody : null,
                        contentType == null || contentType.isBlank()
                                ? "application/x-www-form-urlencoded"
                                : contentType,
                        timeout).join();
                String body = response.body() == null || response.body().isBlank()
                        ? "{}"
                        : response.body();
                if (endpoint.startsWith("guardian/export/")) {
                    exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=utf-8");
                } else {
                    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                }
                sendResponseWithStatus(exchange, response.statusCode(), body);
            } catch (Exception ex) {
                // The exception text (class names, hosts) stays in the log, not in the response.
                logger.fine("Guardian bridge request failed: " + rootMessage(ex));
                sendGuardianProxyJson(exchange, 502,
                        "{\"success\":false,\"error\":\"Guardian bridge failed: the bridge could not be reached.\"}");
            }
        }

        private void handleGuardianBridgeHealth(HttpExchange exchange, String method) throws IOException {
            if (!"GET".equals(method)) {
                sendGuardianProxyJson(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureAnyWebPermission(exchange, true, "dash.web.guardian.read", "dash.web.guardian.manage")) {
                return;
            }
            long userId = getSessionUserId(exchange);
            List<DatabaseManager.ServerRecord> servers = userId <= 0 || databaseManager == null
                    ? List.of()
                    : databaseManager.getServersForUser(userId);

            JsonObject root = new JsonObject();
            JsonArray rows = new JsonArray();
            for (DatabaseManager.ServerRecord server : servers) {
                JsonObject row = new JsonObject();
                row.addProperty("id", server.id());
                row.addProperty("name", server.name());
                row.addProperty("sslEnabled", server.sslEnabled());
                row.addProperty("usePluginInterface", server.usePluginInterface());
                row.addProperty("publicUrl", normalizePublicPanelUrl(server.publicUrl(), server.sslEnabled()));
                row.addProperty("ipHost", trimToEmpty(server.ipAddress()));
                row.addProperty("bridgePort", server.bridgeApiPort() == null ? 0 : server.bridgeApiPort());

                String publicUrl = normalizePublicPanelUrl(server.publicUrl(), server.sslEnabled());
                String ipTarget = trimToEmpty(server.ipAddress());
                if (server.bridgeApiPort() != null && server.bridgeApiPort() > 0) {
                    ipTarget += ":" + server.bridgeApiPort();
                }
                row.addProperty("target", server.sslEnabled() && !publicUrl.isBlank() ? publicUrl : ipTarget);

                String state = "unknown";
                int statusCode = 0;
                String error = "";
                if (!server.usePluginInterface()) {
                    state = "bridge_disabled";
                } else if (trimToEmpty(server.bridgeSecret()).isBlank()) {
                    state = "secret_missing";
                } else if (server.sslEnabled() && publicUrl.isBlank()) {
                    state = "ssl_missing";
                } else {
                    try {
                        BridgeApiClient.BridgeResponse response = bridgeApiClient
                                .get(server, "guardian/status", Duration.ofSeconds(4))
                                .join();
                        statusCode = response.statusCode();
                        state = statusCode >= 200 && statusCode < 300 ? "healthy" : "http_" + statusCode;
                    } catch (Exception ex) {
                        state = "offline";
                        error = rootMessage(ex);
                    }
                }
                row.addProperty("state", state);
                row.addProperty("statusCode", statusCode);
                row.addProperty("error", error);
                rows.add(row);
            }
            root.addProperty("success", true);
            root.add("servers", rows);
            sendGuardianProxyJson(exchange, 200, gson.toJson(root));
        }

        private void handleGuardianCrossSearch(HttpExchange exchange, String method) throws IOException {
            if (!"GET".equals(method)) {
                sendGuardianProxyJson(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureAnyWebPermission(exchange, true, "dash.web.guardian.read", "dash.web.guardian.manage")) {
                return;
            }
            Map<String, String> query = parseQueryParams(exchange.getRequestURI() == null
                    ? ""
                    : exchange.getRequestURI().getRawQuery());
            int limit = boundedInt(query.get("limit"), 25, 1, 100);
            String endpoint = guardianTimelineEndpoint(query, limit);
            long userId = getSessionUserId(exchange);
            List<DatabaseManager.ServerRecord> servers = userId <= 0 || databaseManager == null
                    ? List.of()
                    : databaseManager.getServersForUser(userId);

            JsonObject root = new JsonObject();
            JsonArray rows = new JsonArray();
            for (DatabaseManager.ServerRecord server : servers) {
                JsonObject row = new JsonObject();
                row.addProperty("id", server.id());
                row.addProperty("name", server.name());
                row.addProperty("sslEnabled", server.sslEnabled());
                row.addProperty("usePluginInterface", server.usePluginInterface());
                row.add("events", new JsonArray());
                if (!server.usePluginInterface()) {
                    row.addProperty("error", "Plugin interface disabled");
                    rows.add(row);
                    continue;
                }
                try {
                    BridgeApiClient.BridgeResponse response = bridgeApiClient
                            .get(server, endpoint, Duration.ofSeconds(6))
                            .join();
                    row.addProperty("statusCode", response.statusCode());
                    if (response.statusCode() >= 200 && response.statusCode() < 300) {
                        row.add("events", parseGuardianEventArray(response.body()));
                    } else {
                        row.addProperty("error", "HTTP " + response.statusCode());
                    }
                } catch (Exception ex) {
                    row.addProperty("statusCode", 0);
                    row.addProperty("error", rootMessage(ex));
                }
                rows.add(row);
            }
            root.addProperty("success", true);
            root.add("servers", rows);
            sendGuardianProxyJson(exchange, 200, gson.toJson(root));
        }

        private String guardianTimelineEndpoint(Map<String, String> query, int limit) {
            StringBuilder endpoint = new StringBuilder("guardian/timeline/events?limit=")
                    .append(encodeForQuery(String.valueOf(limit)));
            appendGuardianQuery(endpoint, "hours", query.get("hours"));
            appendGuardianQuery(endpoint, "q", query.get("q"));
            appendGuardianQuery(endpoint, "player", query.get("player"));
            appendGuardianQuery(endpoint, "world", query.get("world"));
            appendGuardianQuery(endpoint, "action", query.get("action"));
            appendGuardianQuery(endpoint, "include", query.get("include"));
            appendGuardianQuery(endpoint, "exclude", query.get("exclude"));
            return endpoint.toString();
        }

        private void appendGuardianQuery(StringBuilder endpoint, String key, String value) {
            String safe = trimToEmpty(value);
            if (!safe.isBlank()) {
                endpoint.append('&').append(key).append('=').append(encodeForQuery(safe));
            }
        }

        private int boundedInt(String raw, int fallback, int min, int max) {
            try {
                int parsed = Integer.parseInt(trimToEmpty(raw));
                return Math.max(min, Math.min(max, parsed));
            } catch (NumberFormatException ex) {
                return fallback;
            }
        }

        private JsonArray parseGuardianEventArray(String body) {
            if (body == null || body.isBlank()) {
                return new JsonArray();
            }
            try {
                JsonElement element = JsonParser.parseString(body);
                if (element != null && element.isJsonArray()) {
                    return element.getAsJsonArray();
                }
                if (element != null && element.isJsonObject()) {
                    JsonObject object = element.getAsJsonObject();
                    if (object.has("events") && object.get("events").isJsonArray()) {
                        return object.getAsJsonArray("events");
                    }
                    if (object.has("rows") && object.get("rows").isJsonArray()) {
                        return object.getAsJsonArray("rows");
                    }
                }
            } catch (Exception ignored) {
            }
            return new JsonArray();
        }

        private boolean ensureGuardianPermission(HttpExchange exchange, String method, String path) throws IOException {
            String route = path == null ? "" : path.toLowerCase(Locale.ROOT);
            if (route.contains("/rollback")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.rollback", "dash.web.guardian.manage");
            }
            if (route.contains("/restore")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.restore", "dash.web.guardian.manage");
            }
            if (route.contains("/purge")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.purge", "dash.web.guardian.manage");
            }
            if (route.contains("/coreprotect/import")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.import", "dash.web.guardian.manage");
            }
            if (route.contains("/player-notes")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.notes", "dash.web.guardian.manage");
            }
            if ("POST".equals(method) && route.contains("/protected-regions")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.manage");
            }
            if ("POST".equals(method) && route.contains("/alert-rules")) {
                if (route.contains("/evaluate")) {
                    return ensureAnyWebPermission(exchange, true,
                            "dash.web.guardian.cases", "dash.web.guardian.manage");
                }
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.manage");
            }
            if ("POST".equals(method) && route.contains("/retention")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.purge", "dash.web.guardian.manage");
            }
            if ("POST".equals(method) && route.contains("/cases")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.cases", "dash.web.guardian.manage");
            }
            if ("POST".equals(method) && route.contains("/saved-filters")) {
                return ensureAnyWebPermission(exchange, true,
                        "dash.web.guardian.filters", "dash.web.guardian.manage");
            }
            return ensureAnyWebPermission(exchange, true,
                    "dash.web.guardian.read", "dash.web.guardian.manage");
        }

        private String guardianEndpoint(HttpExchange exchange) {
            String path = exchange.getRequestURI() == null ? "/api/guardian" : exchange.getRequestURI().getPath();
            String prefix = "/api/";
            String endpoint = path.startsWith(prefix) ? path.substring(prefix.length()) : "guardian";
            String query = exchange.getRequestURI() == null ? "" : exchange.getRequestURI().getRawQuery();
            if (query == null || query.isBlank()) {
                return endpoint;
            }
            return endpoint + "?" + query;
        }

        private void sendGuardianProxyJson(HttpExchange exchange, int status, String json) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, status, json == null ? "{\"success\":false}" : json);
        }
    }

    private final class NativeServerApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI() == null ? "" : exchange.getRequestURI().getPath();
            // Expected path: /api/server/{id}/...
            String prefix = "/api/server/";
            if (path == null || !path.startsWith(prefix)) {
                sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Not Found\"}");
                return;
            }

            String remainder = path.substring(prefix.length());
            String[] segments = remainder.split("/");
            if (segments.length < 2) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Invalid server API path\"}");
                return;
            }

            long serverId = parseServerId(segments[0]);
            if (serverId <= 0) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Missing id\"}");
                return;
            }

            if (segments.length >= 3 && "console".equals(segments[1]) && "log".equals(segments[2])) {
                handleNativeConsoleLog(exchange, serverId);
                return;
            }
            if (segments.length >= 3 && "console".equals(segments[1]) && "command".equals(segments[2])) {
                handleNativeConsoleCommand(exchange, serverId);
                return;
            }
            if (segments.length >= 2 && "status".equals(segments[1])) {
                handleNativeStatus(exchange, serverId);
                return;
            }

            sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Unknown native server API route\"}");
        }

        private void handleNativeConsoleLog(HttpExchange exchange, long serverId) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureServerStartupLogAccess(exchange, serverId, true)) {
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }

            Path root = contextOpt.get().rootPath();
            List<String> lines = readNativeConsoleLines(root, 100);
            String actionLines = getConsoleOutput(serverId);
            if (actionLines != null && !actionLines.isBlank()) {
                List<String> merged = new ArrayList<>();
                for (String line : actionLines.split("\\R")) {
                    if (!line.isBlank()) {
                        merged.add(line);
                    }
                }
                merged.addAll(lines);
                int from = Math.max(0, merged.size() - 100);
                lines = new ArrayList<>(merged.subList(from, merged.size()));
            }
            StringBuilder json = new StringBuilder();
            json.append("{\"success\":true,\"lines\":[");
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                json.append('"').append(escapeJson(lines.get(i))).append('"');
            }
            json.append("]}");
            sendJsonResponse(exchange, 200, json.toString());
        }

        private void handleNativeConsoleCommand(HttpExchange exchange, long serverId) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, true, false, true)) {
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }

            String body = new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            String command = trimToEmpty(params.get("command"));
            if (command.isBlank()) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Missing command\"}");
                return;
            }

            String sanitized = command.replace("\r", " ").replace("\n", " ").trim();
            String screenSessionName = buildScreenSessionName(serverId, contextOpt.get().server().name());
            ProcessBuilder pb = new ProcessBuilder(
                    "screen",
                    "-S",
                    screenSessionName,
                    "-p",
                    "0",
                    "-X",
                    "stuff",
                    dash.process.ScreenRunner.escapeStuff(sanitized) + "\r");
            try {
                Process process = pb.start();
                int exit = process.waitFor();
                if (exit == 0) {
                    sendJsonResponse(exchange, 200, "{\"success\":true}");
                    return;
                }
                sendJsonResponse(exchange, 502,
                        "{\"success\":false,\"error\":\"Failed to send command to screen session\"}");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                sendJsonResponse(exchange, 500,
                        "{\"success\":false,\"error\":\"Command dispatch interrupted\"}");
            } catch (IOException ex) {
                sendJsonResponse(exchange, 500,
                        "{\"success\":false,\"error\":\"" + escapeJson(ex.getMessage()) + "\"}");
            }
        }

        private void handleNativeStatus(HttpExchange exchange, long serverId) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureServerAccess(exchange, serverId, true)) {
                return;
            }

            Optional<DatabaseManager.ServerRecord> serverOpt = databaseManager.getServerById(serverId);
            if (serverOpt.isEmpty()) {
                sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }

            DatabaseManager.ServerRecord server = serverOpt.get();
            NativeStatusData statusData = collectNativeStatusData(server.id(), server);
            boolean online = statusData.online();
            String status = online ? "ONLINE" : "OFFLINE";

            String json = String.format(Locale.ROOT,
                    "{\"success\":true,\"status\":\"%s\",\"online\":%s,\"pid\":%d,\"tps\":%.2f,\"cpu\":%.2f,\"ram\":%d,\"maxRamObserved\":%d,\"version\":\"%s\",\"playerCount\":%d,\"chunks\":%d,\"players\":%s}",
                    status,
                    online,
                    statusData.pid(),
                    statusData.tps(),
                    Math.max(0.0d, statusData.cpu()),
                    Math.max(0L, statusData.ramMb()),
                    Math.max(0L, statusData.maxRamObserved()),
                    escapeJson(statusData.version()),
                    statusData.playerCount(),
                    statusData.chunks(),
                    toJsonArray(statusData.players()));
            sendJsonResponse(exchange, 200, json);
        }
    }

    private final class FileUploadApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }

            String query = exchange.getRequestURI() == null ? "" : exchange.getRequestURI().getQuery();
            long serverId = parseServerId(getQueryParam(query, "serverId"));
            if (serverId <= 0) {
                serverId = parseServerId(getQueryParam(query, "id"));
            }
            if (serverId <= 0) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Missing id\"}");
                return;
            }
            if (!ensureAuthenticated(exchange, true)) {
                return;
            }
            long userId = getSessionUserId(exchange);
            boolean canUpload = databaseManager != null
                    && (databaseManager.hasPermissionForServer(userId, serverId, false, false, true)
                            || databaseManager.hasOfflineFilesPermission(userId, serverId));
            if (!canUpload) {
                sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"Access denied\"}");
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }

            String pathParam = getQueryParam(query, "path");
            if (pathParam == null || pathParam.isBlank()) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Missing path\"}");
                return;
            }

            Path serverDir = contextOpt.get().rootPath();
            Path targetPath = resolveSafePath(serverDir, pathParam);
            if (targetPath == null) {
                sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"Forbidden upload path\"}");
                return;
            }
            if (isProtectedLockFile(targetPath)) {
                sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"Protected lock file\"}");
                return;
            }

            try {
                try (InputStream is = exchange.getRequestBody()) {
                    ArchiveSecurity.copyFileAtomically(is, targetPath, 512L * 1024L * 1024L);
                }
            } catch (IOException ex) {
                int status = ex.getMessage() != null && ex.getMessage().contains("exceeds") ? 413 : 500;
                sendJsonResponse(exchange, status,
                        "{\"success\":false,\"error\":\"" + escapeJson(ex.getMessage()) + "\"}");
                return;
            }

            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            sendResponseWithStatus(exchange, 200, "Uploaded");
        }
    }

    private final class ServerSettingsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                handleGet(exchange);
                return;
            }
            if ("POST".equalsIgnoreCase(method)) {
                handlePost(exchange);
                return;
            }
            sendResponseWithStatus(exchange, 405, "Method Not Allowed");
        }

        private void handleGet(HttpExchange exchange) throws IOException {
            try {
                long serverId = serverIdFromQuery(exchange);
                if (serverId <= 0) {
                    sendMissingRequiredId(exchange, "ServerSettingsHandler", null);
                    return;
                }
                if (!ensureServerAccess(exchange, serverId, false)) {
                    return;
                }
                if (!ensureServerSettingsPermission(exchange, serverId, false)) {
                    return;
                }

                Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
                if (server.isEmpty()) {
                    sendResponseWithStatus(exchange, 404,
                            Nd.errorPage("Server not found."));
                    return;
                }

                try {
                    DatabaseManager.ServerRecord record = server.get();
                    String pathToDir = record.pathToDir();
                    if (pathToDir != null && !pathToDir.isBlank()) {
                        Path serverDir = resolveHostPath(pathToDir);
                        if (!Files.isDirectory(serverDir)) {
                            return;
                        }
                        Path propertiesPath = serverDir.resolve("server.properties").toAbsolutePath().normalize();
                        Path parent = propertiesPath.getParent();
                        if (!Files.exists(propertiesPath)) {
                            Files.writeString(propertiesPath, "server-port=" + record.port() + "\n",
                                    StandardCharsets.UTF_8);
                        }
                    }
                } catch (Exception ignored) {
                    ignored.printStackTrace();
                    // Settings page remains available even if server.properties cannot be prepared yet.
                }

                String successRaw = getQueryParam(exchange.getRequestURI().getQuery(), "success");
                boolean success = "true".equalsIgnoreCase(successRaw) || "1".equals(successRaw);
                String error = getQueryParam(exchange.getRequestURI().getQuery(), "error");

                boolean canEditRuntime = auth != null && auth.isMainAdmin(getSessionUser(exchange));
                sendResponse(exchange,
                        ServerSettingsPage.render(getSessionUserId(exchange), serverId, server.get(), success,
                                error, List.of(), canEditRuntime));
            } catch (Exception ex) {
                logger.warning("Failed to load server settings: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Error loading settings."));
            }
        }

        private void handlePost(HttpExchange exchange) throws IOException {
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));

            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                serverId = serverIdFromQuery(exchange);
            }
            if (serverId <= 0) {
                String referer = exchange.getRequestHeaders().getFirst("Referer");
                if (referer != null && referer.contains("id=")) {
                    String after = referer.substring(referer.indexOf("id=") + 3);
                    String idRaw = after.contains("&") ? after.substring(0, after.indexOf('&')) : after;
                    serverId = parseServerId(idRaw);
                }
            }
            if (serverId <= 0) {
                sendMissingRequiredId(exchange, "ServerSettingsHandler", params);
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            if (!ensureServerSettingsPermission(exchange, serverId, false)) {
                return;
            }

            Optional<DatabaseManager.ServerRecord> existing = databaseManager.getServerById(serverId);
            if (existing.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            String name = trimToEmpty(params.get("name"));
            // Existing legacy names stay usable; a changed name has to pass the same check as a new one.
            if (!name.equals(existing.get().name()) && !name.isBlank() && validateServerName(name) != null) {
                redirectSettingsError(exchange, serverId, validateServerName(name));
                return;
            }
            String ipAddress = trimToEmpty(params.get("ip_address"));
            if (ipAddress.isBlank()) {
                ipAddress = "127.0.0.1";
            }
            boolean sslEnabled = isChecked(params, "ssl_enabled");
            String publicUrl = normalizePublicPanelUrl(params.get("public_url"), sslEnabled);
            if (sslEnabled && (ipAddress.isBlank() || publicUrl.isBlank())) {
                redirectSettingsError(exchange, serverId, "Server IP Address and Public SSL Panel URL are required when SSL is enabled.");
                return;
            }
            String pathToDir = trimToEmpty(params.get("path_to_dir"));
            String runnerType = trimToEmpty(params.get("runner_type")).toUpperCase(Locale.ROOT);
            String startCommand = trimToEmpty(params.get("start_command"));
            String portRaw = trimToEmpty(params.get("port"));
            String dashPortRaw = trimToEmpty(params.get("dash_port"));
            String bridgeApiPortRaw = trimToEmpty(params.get("bridge_api_port"));
            String bridgeSecretRaw = params.get("bridge_secret");
            Optional<BridgeConfigAutoDetection> detectedBridge = Optional.empty();
            try {
                if (!pathToDir.isBlank()) {
                    pathToDir = normalizeHostPathForStorage(pathToDir);
                    detectedBridge = detectBridgeConfig(resolveHostPath(pathToDir));
                }
            } catch (Exception ignored) {
            }
            boolean usePluginInterface = "1".equals(params.get("use_plugin_interface"))
                    || "true".equalsIgnoreCase(trimToEmpty(params.get("use_plugin_interface")))
                    || "on".equalsIgnoreCase(trimToEmpty(params.get("use_plugin_interface")));

            if (name.isBlank() || pathToDir.isBlank() || startCommand.isBlank()) {
                redirectSettingsError(exchange, serverId, "Name, path, and start command are required.");
                return;
            }

            String directoryError = validateServerDirectory(pathToDir);
            if (directoryError != null) {
                redirectSettingsError(exchange, serverId, directoryError);
                return;
            }

            if (!"DOCKER".equals(runnerType) && !"SCREEN".equals(runnerType)) {
                redirectSettingsError(exchange, serverId, "Runner type must be DOCKER or SCREEN.");
                return;
            }
            boolean canEditRuntime = auth != null && auth.isMainAdmin(getSessionUser(exchange));
            DatabaseManager.ServerRecord current = existing.get();
            boolean runtimeChanged = !sameHostPath(pathToDir, current.pathToDir())
                    || !runnerType.equalsIgnoreCase(trimToEmpty(current.runnerType()))
                    || !startCommand.equals(trimToEmpty(current.startCommand()));
            if (!canEditRuntime && (runtimeChanged
                    || (bridgeSecretRaw != null && !bridgeSecretRaw.trim().isEmpty()))) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden. Only the Main-Admin may change the host path, process runner, start command, or bridge secret."));
                return;
            }
            String screenConfigError = AdminWebServer.this.validateScreenStartConfiguration(runnerType, pathToDir, startCommand);
            if (screenConfigError != null) {
                redirectSettingsError(exchange, serverId, screenConfigError);
                return;
            }

            int port;
            try {
                port = parsePort(portRaw, "Server Port", true);
            } catch (IllegalArgumentException ex) {
                redirectSettingsError(exchange, serverId, ex.getMessage());
                return;
            }

            int bridgeApiPort;
            try {
                bridgeApiPort = parsePort(bridgeApiPortRaw, "Bridge API Port", false);
            } catch (IllegalArgumentException ex) {
                redirectSettingsError(exchange, serverId, ex.getMessage());
                return;
            }
            if (bridgeApiPort <= 0) {
                Optional<Integer> inferredBridgePort = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgePort);
                if (inferredBridgePort.isEmpty()) {
                    inferredBridgePort = detectedBridge.flatMap(BridgeConfigAutoDetection::panelPort);
                }
                bridgeApiPort = inferredBridgePort.orElse(existing.get().bridgeApiPort() == null ? 0 : existing.get().bridgeApiPort());
            }

            int dashPort;
            if (dashPortRaw.isBlank()) {
                dashPort = 0;
            } else {
                try {
                    dashPort = parsePort(dashPortRaw, "Dash/FabricDash Port", false);
                } catch (IllegalArgumentException ex) {
                    redirectSettingsError(exchange, serverId, ex.getMessage());
                    return;
                }
            }
            if (dashPort <= 0) {
                Optional<Integer> inferredDashPort = detectedBridge.flatMap(BridgeConfigAutoDetection::panelPort);
                if (inferredDashPort.isEmpty()) {
                    inferredDashPort = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgePort);
                }
                dashPort = inferredDashPort.orElse(existing.get().dashPort() == null ? 8080 : existing.get().dashPort());
            }

            String bridgeSecret = bridgeSecretRaw == null ? "" : bridgeSecretRaw.trim();
            if (bridgeSecret.isEmpty()) {
                bridgeSecret = existing.get().bridgeSecret();
            }
            if (bridgeSecret == null || bridgeSecret.isBlank()) {
                bridgeSecret = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgeSecret).orElse(bridgeSecret);
            }

            if (!canEditRuntime) {
                // NeoDash sends the bridge secret and signed logins to this address: only the Main-Admin may move it.
                String currentIp = trimToEmpty(current.ipAddress()).isBlank() ? "127.0.0.1" : trimToEmpty(current.ipAddress());
                int currentDashPort = current.dashPort() == null || current.dashPort() <= 0 ? 8080 : current.dashPort();
                int currentBridgePort = current.bridgeApiPort() == null ? 0 : current.bridgeApiPort();
                if (dashPortRaw.isBlank()) dashPort = currentDashPort;
                if (bridgeApiPortRaw.isBlank()) bridgeApiPort = currentBridgePort;
                if (!ipAddress.equals(currentIp) || sslEnabled != current.sslEnabled() || dashPort != currentDashPort
                        || bridgeApiPort != currentBridgePort
                        || !trimToEmpty(publicUrl).equals(trimToEmpty(normalizePublicPanelUrl(current.publicUrl(), current.sslEnabled())))) {
                    sendResponseWithStatus(exchange, 403,
                            Nd.errorPage("Forbidden. Only the Main-Admin may change the address, panel port, bridge port, or public URL."));
                    return;
                }
            }

            databaseManager.updateServer(serverId, name, pathToDir, runnerType, startCommand, port, dashPort,
                    bridgeApiPort, bridgeSecret, ipAddress, usePluginInterface, sslEnabled, publicUrl);
            runners.remove(serverId);
            redirect(exchange, "/server/settings?id=" + serverId + "&success=true");
        }

        private boolean sameHostPath(String left, String right) {
            try {
                return resolveHostPath(left).equals(resolveHostPath(right));
            } catch (Exception ex) {
                return trimToEmpty(left).equals(trimToEmpty(right));
            }
        }

        private int parsePort(String raw, String fieldName, boolean required) {
            if (raw == null || raw.isBlank()) {
                if (required) {
                    throw new IllegalArgumentException(fieldName + " is required.");
                }
                return 0;
            }
            try {
                int port = Integer.parseInt(raw);
                if (port < 1 || port > 65535) {
                    throw new IllegalArgumentException(fieldName + " must be between 1 and 65535.");
                }
                return port;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException(fieldName + " must be a valid number.");
            }
        }

        private String trimToEmpty(String value) {
            return value == null ? "" : value.trim();
        }

        private String validateServerDirectory(String rawPath) {
            try {
                Path path = resolveHostPath(rawPath);
                if (!Files.exists(path)) {
                    return "Base directory path does not exist: " + path;
                }
                if (!Files.isDirectory(path)) {
                    return "Base directory path must point to a directory: " + path;
                }
                if (!Files.isReadable(path) || !Files.isWritable(path)) {
                    return "Base directory must be readable and writable by NeoDash: " + path;
                }
                return null;
            } catch (Exception ex) {
                return "Base directory path is invalid.";
            }
        }

        private void redirectSettingsError(HttpExchange exchange, long serverId, String message) throws IOException {
            redirect(exchange, "/server/settings?id=" + serverId + "&error=" + encodeForQuery(message));
        }
    }

    private final class ServerPermissionsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                handleGet(exchange);
                return;
            }
            if ("POST".equalsIgnoreCase(method)) {
                handlePost(exchange);
                return;
            }
            sendResponseWithStatus(exchange, 405, "Method Not Allowed");
        }

        private void handleGet(HttpExchange exchange) throws IOException {
            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                sendMissingRequiredId(exchange, "ServerPermissionsHandler", null);
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.permissions.manage", false)) {
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            Optional<DatabaseManager.ServerRecord> server = databaseManager.getServerById(serverId);
            if (server.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }
            String successRaw = getQueryParam(exchange.getRequestURI().getQuery(), "success");
            boolean success = "true".equalsIgnoreCase(successRaw) || "1".equals(successRaw);
            String error = getQueryParam(exchange.getRequestURI().getQuery(), "error");
            sendResponse(exchange, ServerSettingsPage.renderPermissions(
                    getSessionUserId(exchange),
                    serverId,
                    server.get(),
                    success,
                    error,
                    databaseManager.listServerUserPermissions(serverId)));
        }

        private void handlePost(HttpExchange exchange) throws IOException {
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                serverId = serverIdFromQuery(exchange);
            }
            if (serverId <= 0) {
                sendMissingRequiredId(exchange, "ServerPermissionsHandler", params);
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.permissions.manage", false)) {
                return;
            }
            // The caller must have access to this server, and it must exist (no rows for made-up ids).
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            if (databaseManager.getServerById(serverId).isEmpty()) {
                sendResponseWithStatus(exchange, 404, Nd.errorPage("Server not found."));
                return;
            }
            String permissionActor = getSessionUser(exchange);
            boolean actorIsMain = auth != null && auth.isMainAdmin(permissionActor);
            boolean actorIsAdminRole = databaseManager.getUserById(getSessionUserId(exchange))
                    .map(u -> "ADMIN".equalsIgnoreCase(u.globalRole())).orElse(false);
            DatabaseManager.ServerPermissionRecord actorPermission = databaseManager
                    .getServerPermission(getSessionUserId(exchange), serverId).orElse(null);

            long mainAdminId = databaseManager.getMainAdminId().orElse(-1L);
            for (DatabaseManager.UserRecord user : databaseManager.listUsers()) {
                long targetUserId = user.id();
                boolean isMainAdmin = targetUserId == mainAdminId;

                boolean requestedStart = "1".equals(params.get("perm_start_" + targetUserId));
                boolean requestedFiles = "1".equals(params.get("perm_files_" + targetUserId));
                boolean requestedProperties = "1".equals(params.get("perm_props_" + targetUserId));
                boolean requestedSettings = "1".equals(params.get("perm_settings_" + targetUserId));

                boolean canStart = isMainAdmin || requestedStart;
                boolean canFiles = isMainAdmin || requestedFiles;
                boolean canProperties = isMainAdmin || requestedProperties;
                boolean canServerSettings = isMainAdmin || requestedSettings;

                Optional<DatabaseManager.ServerPermissionRecord> existingRow = databaseManager
                        .getServerPermission(targetUserId, serverId);
                DatabaseManager.ServerPermissionRecord existingPermission = existingRow
                        .orElse(new DatabaseManager.ServerPermissionRecord(
                                false,
                                false,
                                false,
                                false,
                                false,
                                false,
                                false));

                if (!actorIsMain) {
                    // Only users below the caller's rank can be changed, and only flags the caller holds on this
                    // server can be switched on; everything else keeps its stored value.
                    if (auth == null || auth.checkCanManageUser(permissionActor, user.username()) != null) {
                        continue;
                    }
                    boolean holdStart = actorIsAdminRole || (actorPermission != null && (actorPermission.canStart() || actorPermission.canStartStop()));
                    boolean holdFiles = actorIsAdminRole || (actorPermission != null && (actorPermission.canFiles() || actorPermission.canManageFiles()));
                    boolean holdProps = actorIsAdminRole || (actorPermission != null && (actorPermission.canProperties() || actorPermission.canManageFiles()));
                    boolean holdSettings = actorIsAdminRole || (actorPermission != null && actorPermission.canServerSettings());
                    if (canStart && !existingPermission.canStart() && !holdStart) canStart = false;
                    if (canFiles && !existingPermission.canFiles() && !holdFiles) canFiles = false;
                    if (canProperties && !existingPermission.canProperties() && !holdProps) canProperties = false;
                    if (canServerSettings && !existingPermission.canServerSettings() && !holdSettings) canServerSettings = false;
                }
                if (existingRow.isEmpty() && !canStart && !canFiles && !canProperties && !canServerSettings) {
                    continue;
                }

                databaseManager.upsertServerPermission(
                        targetUserId,
                        serverId,
                        existingPermission.canStartStop(),
                        existingPermission.canUseConsole(),
                        existingPermission.canManageFiles(),
                        canStart,
                        canFiles,
                        canProperties,
                        canServerSettings);
            }

            WebActionLogger.log("SERVER_PERMISSIONS_UPDATE",
                    "serverId=" + serverId + " by user=" + getSessionUser(exchange)
                            + " ip=" + getClientIp(exchange));
            redirect(exchange, "/server/permissions?id=" + serverId + "&success=true");
        }
    }

    private final class ServerCreateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }

            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("/server/create".equals(path) && "GET".equalsIgnoreCase(method)) {
                redirect(exchange, "/createServer");
                return;
            }
            if ("GET".equalsIgnoreCase(method)) {
                String message = getQueryParam(exchange.getRequestURI().getQuery(), "message");
                String error = getQueryParam(exchange.getRequestURI().getQuery(), "error");
                sendResponse(exchange, CreateServerPage.render(getSessionUserId(exchange), message, error));
                return;
            }
            if (!"POST".equalsIgnoreCase(method)) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (databaseManager == null) {
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Database unavailable."));
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            try {
                String name = trimToEmpty(params.get("name"));
                if (name.isBlank()) {
                    throw new IllegalArgumentException("Server name is required.");
                }
                String nameError = validateServerName(name);
                if (nameError != null) {
                    throw new IllegalArgumentException(nameError);
                }
                String pathToDir = trimToEmpty(params.get("path_to_dir"));
                if (pathToDir.isBlank()) {
                    throw new IllegalArgumentException("Base directory path is required.");
                }
                pathToDir = normalizeHostPathForStorage(pathToDir);
                String startCommand = trimToEmpty(params.get("start_command"));
                if (startCommand.isBlank()) {
                    throw new IllegalArgumentException("Start command is required.");
                }
                String registrationError = checkServerRegistration(getSessionUser(exchange),
                        resolveHostPath(pathToDir), startCommand);
                if (registrationError != null) {
                    throw new IllegalArgumentException(registrationError);
                }

                int serverPort = 25565;
                String serverPortRaw = trimToEmpty(params.get("server_port"));
                if (!serverPortRaw.isBlank()) {
                    serverPort = Integer.parseInt(serverPortRaw);
                } else {
                    ScanServersPage.ScannedServer probed = new ScanServersHandler().probeMinecraftServer(resolveHostPath(pathToDir));
                    if (probed != null) serverPort = probed.port();
                }
                if (serverPort < 1 || serverPort > 65535) {
                    throw new IllegalArgumentException("Invalid server port.");
                }

                String ipAddress = trimToEmpty(params.get("ip_address"));
                if (ipAddress.isBlank()) {
                    ipAddress = "127.0.0.1";
                }
                boolean sslEnabled = isChecked(params, "ssl_enabled");
                String publicUrl = normalizePublicPanelUrl(params.get("public_url"), sslEnabled);
                if (sslEnabled && (ipAddress.isBlank() || publicUrl.isBlank())) {
                    throw new IllegalArgumentException("Server IP Address and Public SSL Panel URL are required when SSL is enabled.");
                }

                String runnerType = trimToEmpty(params.get("runner_type")).toUpperCase(Locale.ROOT);
                if (runnerType.isBlank()) {
                    runnerType = "SCREEN";
                }
                if (!"SCREEN".equals(runnerType) && !"DOCKER".equals(runnerType)) {
                    throw new IllegalArgumentException("Runner type must be SCREEN or DOCKER.");
                }
                String screenConfigError = AdminWebServer.this.validateScreenStartConfiguration(runnerType, pathToDir, startCommand);
                if (screenConfigError != null) {
                    throw new IllegalArgumentException(screenConfigError);
                }
                if (new ScanServersHandler().minecraftEvidence(resolveHostPath(pathToDir)).isEmpty()) {
                    throw new IllegalArgumentException("This folder does not contain a Minecraft server (no server.properties, server jar, loader libraries or world). To set up a new one, use Install server.");
                }

                Optional<BridgeConfigAutoDetection> detectedBridge = Optional.empty();
                try {
                    detectedBridge = detectBridgeConfig(resolveHostPath(pathToDir));
                } catch (Exception ignored) {
                }

                String bridgePortRaw = trimToEmpty(
                        params.getOrDefault("bridge_port", params.getOrDefault("bridge_api_port", "")));
                Integer bridgeApiPort = null;
                if (!bridgePortRaw.isBlank()) {
                    int parsedBridgePort = Integer.parseInt(bridgePortRaw);
                    if (parsedBridgePort < 1 || parsedBridgePort > 65535) {
                        throw new IllegalArgumentException("Invalid bridge port.");
                    }
                    bridgeApiPort = parsedBridgePort;
                } else {
                    Optional<Integer> inferredBridgePort = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgePort);
                    if (inferredBridgePort.isEmpty()) {
                        inferredBridgePort = detectedBridge.flatMap(BridgeConfigAutoDetection::panelPort);
                    }
                    bridgeApiPort = inferredBridgePort.orElse(8081);
                }

                String dashPortRaw = trimToEmpty(params.get("dash_port"));
                int dashPort;
                if (dashPortRaw.isBlank()) {
                    Optional<Integer> inferredDashPort = detectedBridge.flatMap(BridgeConfigAutoDetection::panelPort);
                    if (inferredDashPort.isEmpty()) {
                        inferredDashPort = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgePort);
                    }
                    dashPort = inferredDashPort.orElse(8080);
                } else {
                    dashPort = Integer.parseInt(dashPortRaw);
                }
                if (dashPort < 1 || dashPort > 65535) {
                    throw new IllegalArgumentException("Invalid Dash/FabricDash Port.");
                }

                String bridgeSecret = trimToEmpty(params.getOrDefault("bridge_secret", ""));
                if (bridgeSecret.isBlank()) {
                    bridgeSecret = detectedBridge.flatMap(BridgeConfigAutoDetection::bridgeSecret).orElse(null);
                }

                boolean usePluginInterface = "1".equals(params.get("use_plugin_interface"))
                        || "true".equalsIgnoreCase(trimToEmpty(params.get("use_plugin_interface")))
                        || "on".equalsIgnoreCase(trimToEmpty(params.get("use_plugin_interface")));

                long userId = getSessionUserId(exchange);
                boolean createBridge = "1".equals(params.get("use_plugin_interface")) || isChecked(params, "use_plugin_interface");
                String createConflict = portConflict(ipAddress, serverPort, createBridge ? bridgeApiPort : null, createBridge ? dashPort : null, -1L);
                if (createConflict != null) throw new IllegalArgumentException(createConflict);
                logParsedBridgeTarget(exchange, userId, ipAddress, bridgeApiPort);
                long newServerId = databaseManager.createServer(
                        name,
                        pathToDir,
                        runnerType,
                        startCommand,
                        serverPort,
                        bridgeApiPort,
                        bridgeSecret,
                        ipAddress,
                        dashPort,
                        null,
                        usePluginInterface,
                        sslEnabled,
                        publicUrl);
                if (newServerId <= 0) {
                    throw new IllegalStateException("Failed to create server.");
                }

                if (userId > 0) {
                    databaseManager.upsertServerPermission(userId, newServerId, true, true, true);
                }

                WebActionLogger.log("SERVER_CREATE", "serverId=" + newServerId + " created by userId=" + userId
                        + " from " + getClientIp(exchange));
                warmServerStatesForUser(userId);
                redirect(exchange, "/?message=" + encodeForQuery("Server created"));
            } catch (NumberFormatException ex) {
                redirect(exchange, "/createServer?error=" + encodeForQuery("Ports must be numbers."));
            } catch (Exception ex) {
                logger.warning("Failed to create server: " + ex.getMessage());
                redirect(exchange, "/createServer?error=" + encodeForQuery(ex.getMessage()));
            }
        }

        private String trimToEmpty(String value) {
            return value == null ? "" : value.trim();
        }
    }

    // ── Clone Server Handler ──────────────────────────────────────────
    /**
     * "Clone server": copies a managed server into a new folder and registers it as a new server with its own name,
     * game port, bridge port and bridge secret. Same right as adding a server (settings.write) plus access to the
     * source server; for everybody but the Main-Admin the target must lie inside the server root and the copied start
     * command must pass the same rules as a new registration. Progress goes through /api/install/progress.
     */
    private final class ServerCloneHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            boolean get = "GET".equalsIgnoreCase(method);
            if (!get && !"POST".equalsIgnoreCase(method)) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            boolean json = !get || "1".equals(getQueryParam(query, "preview"));
            if (!ensureAuthenticated(exchange, json)) return;
            if (!ensureWebPermission(exchange, "dash.web.settings.write", json)) return;
            if (databaseManager == null) {
                sendJsonResponse(exchange, 500, "{\"success\":false,\"error\":\"Database unavailable.\"}");
                return;
            }
            Map<String, String> params = get ? Map.of() : parseFormData(
                    new String(readRequestBodyStrict(exchange, 64L * 1024L), StandardCharsets.UTF_8));
            long serverId = parseServerId(get ? getQueryParam(query, "id") : params.get("id"));
            if (serverId <= 0) {
                if (json) sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Missing server id.\"}");
                else sendResponseWithStatus(exchange, 400, Nd.errorPage("Missing required server id."));
                return;
            }
            if (!ensureServerAccess(exchange, serverId, json)) return;
            Optional<DatabaseManager.ServerRecord> found = databaseManager.getServerById(serverId);
            if (found.isEmpty()) {
                if (json) sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Server not found.\"}");
                else sendResponseWithStatus(exchange, 404, Nd.errorPage("Server not found."));
                return;
            }
            DatabaseManager.ServerRecord source = found.get();
            Path sourceDir = resolveHostPath(source.pathToDir());
            boolean bridge = source.usePluginInterface() || detectBridgeConfig(sourceDir).isPresent();
            if (get && !json) {
                java.util.Set<Integer> used = usedPorts();
                int port = ServerClone.pickFreePort(source.port() + 1, used, AdminWebServer::canBindPort);
                used.add(port);
                int bport = ServerClone.pickFreePort(source.bridgeApiPort() != null ? source.bridgeApiPort() + 1 : 8081, used, AdminWebServer::canBindPort);
                String copyName = source.name().length() > 57 ? source.name().substring(0, 57) : source.name();
                Path parent = sourceDir.getParent() != null ? sourceDir.getParent() : serverRoot;
                String folder = (parent == null ? Path.of(sourceDir.getFileName() + "-copy") : parent.resolve(sourceDir.getFileName() + "-copy")).toString();
                sendResponse(exchange, CloneServerPage.render(new CloneServerPage.Source(source.id(), source.name(), source.pathToDir(),
                        trimToEmpty(source.runnerType()), trimToEmpty(source.startCommand()), isServerProcessAlive(source), bridge,
                        copyName + " (copy)", folder, port, bport, serverRoot == null ? "" : serverRoot.toString()),
                        getQueryParam(query, "message"), getQueryParam(query, "error")));
                return;
            }
            if (get) {
                boolean worlds = !"0".equals(getQueryParam(query, "include_worlds"));
                try {
                    long[] m = ServerClone.measure(sourceDir, worlds);
                    sendJsonResponse(exchange, 200, "{\"success\":true,\"bytes\":" + m[0] + ",\"files\":" + m[1]
                            + ",\"size\":\"" + escapeJson(ServerClone.human(m[0])) + "\",\"free\":\""
                            + escapeJson(ServerClone.human(Math.max(0, ServerClone.usableSpace(sourceDir)))) + "\"}");
                } catch (IOException ex) {
                    sendJsonResponse(exchange, 200, "{\"success\":false,\"error\":\"Could not read the server folder.\"}");
                }
                return;
            }
            try {
                startClone(exchange, source, sourceDir, bridge, params);
            } catch (IllegalArgumentException | IllegalStateException ex) {
                sendJsonResponse(exchange, ex instanceof IllegalStateException ? 409 : 400,
                        "{\"success\":false,\"error\":\"" + escapeJson(ex.getMessage()) + "\"}");
            }
        }

        private void startClone(HttpExchange exchange, DatabaseManager.ServerRecord source, Path sourceDir, boolean bridge,
                                Map<String, String> params) throws IOException {
            String actor = getSessionUser(exchange);
            long userId = getSessionUserId(exchange);
            boolean mainAdmin = auth != null && auth.isMainAdmin(actor);
            if (!Files.isDirectory(sourceDir)) {
                throw new IllegalArgumentException("The source server folder does not exist.");
            }
            String name = trimToEmpty(params.get("name"));
            String nameError = validateServerName(name);
            if (nameError != null) throw new IllegalArgumentException(nameError);
            String targetRaw = trimToEmpty(params.get("target"));
            if (targetRaw.isBlank()) throw new IllegalArgumentException("Choose a folder for the copy.");
            if (targetRaw.contains("..")) throw new IllegalArgumentException("The folder may not contain \"..\".");
            Path target = resolveHostPath(targetRaw);
            String targetError = ServerClone.targetProblem(sourceDir, target, serverRoot, !mainAdmin);
            if (targetError != null) throw new IllegalArgumentException(targetError);
            String startCommand = trimToEmpty(source.startCommand());
            String registrationError = checkServerRegistration(actor, target, startCommand);
            if (registrationError != null) throw new IllegalArgumentException(registrationError);
            if (isServerProcessAlive(source) && !isChecked(params, "copy_running")) {
                throw new IllegalStateException("\"" + source.name() + "\" is running. Stop it first, or tick \"Copy anyway (may be inconsistent)\".");
            }
            java.util.Set<Integer> used = usedPorts();
            int gamePort = parsePortOr(params.get("server_port"), () -> ServerClone.pickFreePort(source.port() + 1, used, AdminWebServer::canBindPort));
            used.add(gamePort);
            int bridgePort = parsePortOr(params.get("bridge_port"), () -> ServerClone.pickFreePort(
                    source.bridgeApiPort() != null ? source.bridgeApiPort() + 1 : 8081, used, AdminWebServer::canBindPort));
            String ip = source.ipAddress() == null || source.ipAddress().isBlank() ? "127.0.0.1" : source.ipAddress();
            String conflict = portConflict(ip, gamePort, bridgePort, bridgePort, -1L);
            if (conflict != null) throw new IllegalArgumentException(conflict);
            if (installProgressByUser.containsKey(userId) && !Boolean.TRUE.equals(installDoneByUser.get(userId))) {
                throw new IllegalStateException("An installation or copy is already running. Wait until it has finished.");
            }
            boolean includeWorlds = isChecked(params, "include_worlds");
            String secret = bridge ? ServerClone.newSecret() : null;
            List<String> log = new CopyOnWriteArrayList<>();
            installProgressByUser.put(userId, log);
            installDoneByUser.remove(userId);
            installErrorByUser.remove(userId);
            installRedirectByUser.remove(userId);
            String clientIp = getClientIp(exchange);
            Thread worker = new Thread(() -> {
                boolean created = false;
                try {
                    appendInstallLog(log, "Step 1: Checking size and free disk space...");
                    long[] size = ServerClone.measure(sourceDir, includeWorlds);
                    String diskError = ServerClone.diskProblem(size[0], ServerClone.usableSpace(target));
                    if (diskError != null) throw new IOException(diskError);
                    appendInstallLog(log, "Step 2: Copying " + size[1] + " files (" + ServerClone.human(size[0]) + ")"
                            + (includeWorlds ? "" : " without the worlds") + "...");
                    created = true;
                    ServerClone.CopyResult copied = ServerClone.copy(sourceDir, target, includeWorlds, line -> appendInstallLog(log, line));
                    appendInstallLog(log, "Copied " + copied.files() + " files (" + ServerClone.human(copied.bytes()) + ")"
                            + (copied.skippedLinks() > 0 ? "; skipped " + copied.skippedLinks() + " links that point outside the server folder" : "") + ".");
                    appendInstallLog(log, "Step 3: Writing the new ports" + (bridge ? " and bridge secret" : "") + "...");
                    Path props = target.resolve("server.properties");
                    Integer rcon = null;
                    if ("true".equalsIgnoreCase(ServerClone.readProperty(props, "enable-rcon"))) {
                        java.util.Set<Integer> taken = usedPorts();
                        taken.add(gamePort);
                        taken.add(bridgePort);
                        rcon = ServerClone.pickFreePort(25575, taken, AdminWebServer::canBindPort);
                    }
                    ServerClone.rewriteServerProperties(props, source.port(), gamePort, rcon);
                    ServerClone.rewriteLauncherPaths(target, sourceDir, target);
                    if (bridge) {
                        int rewritten = 0;
                        for (String rel : ServerClone.BRIDGE_CONFIGS) {
                            if (ServerClone.rewriteBridgeConfig(target.resolve(rel), bridgePort, secret)) rewritten++;
                        }
                        appendInstallLog(log, rewritten > 0 ? "The copy's panel uses port " + bridgePort + " and a new bridge secret."
                                : "No panel config was found in the copy; set the bridge secret in its panel config later.");
                    }
                    appendInstallLog(log, "Step 4: Adding it to NeoDash...");
                    long newId = databaseManager.createServer(name, target.toString(), trimToEmpty(source.runnerType()).isBlank() ? "SCREEN" : source.runnerType(),
                            startCommand, gamePort, bridgePort, secret, ip, bridgePort, null, source.usePluginInterface(), false, "");
                    if (newId <= 0) throw new IllegalStateException("Failed to register the copy in the database.");
                    if (userId > 0) databaseManager.upsertServerPermission(userId, newId, true, true, true);
                    WebActionLogger.log("SERVER_CLONE", "serverId=" + newId + " clonedFrom=" + source.id() + " worlds=" + includeWorlds
                            + " port=" + gamePort + " bridgePort=" + bridgePort + " userId=" + userId + " from " + clientIp);
                    warmServerStatesForUser(userId);
                    appendInstallLog(log, "Done. The copy is in " + target);
                    installRedirectByUser.put(userId, "/?message=" + encodeForQuery("Server '" + name + "' cloned from '" + source.name() + "'"));
                    installDoneByUser.put(userId, Boolean.TRUE);
                } catch (Throwable ex) {
                    String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    logger.warning("Server clone failed: " + msg);
                    appendInstallLog(log, "ERROR: " + msg);
                    if (created) {
                        ServerClone.deleteTree(target);
                        appendInstallLog(log, "Removed the partial copy.");
                    }
                    installErrorByUser.put(userId, msg);
                    installDoneByUser.put(userId, Boolean.TRUE);
                }
            }, "neodash-clone-" + userId);
            worker.setDaemon(true);
            worker.start();
            sendJsonResponse(exchange, 200, "{\"success\":true,\"status\":\"started\"}");
        }

        private java.util.Set<Integer> usedPorts() {
            java.util.Set<Integer> used = new java.util.HashSet<>();
            for (DatabaseManager.ServerRecord server : databaseManager.listServers()) {
                used.add(server.port());
                if (server.dashPort() != null) used.add(server.dashPort());
                if (server.bridgeApiPort() != null) used.add(server.bridgeApiPort());
            }
            return used;
        }

        private int parsePortOr(String raw, java.util.function.IntSupplier fallback) {
            String value = trimToEmpty(raw);
            int port;
            if (value.isEmpty()) {
                port = fallback.getAsInt();
            } else {
                try {
                    port = Integer.parseInt(value);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("Ports must be numbers.");
                }
            }
            if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port: " + value);
            return port;
        }

        private String trimToEmpty(String value) {
            return value == null ? "" : value.trim();
        }
    }

    /** True when nothing on this host listens on {@code port} (bind test on all interfaces). */
    private static boolean canBindPort(int port) {
        try (java.net.ServerSocket socket = new java.net.ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new java.net.InetSocketAddress("0.0.0.0", port));
            return true;
        } catch (IOException busy) {
            return false;
        }
    }

    // ── Scan Servers Handler ──────────────────────────────────────────
    private final class ScanServersHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!ensureAuthenticated(exchange, false)) return;
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) return;
            long userId = getSessionUserId(exchange);
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();

            if ("GET".equalsIgnoreCase(method)) {
                String msg = getQueryParam(exchange.getRequestURI().getQuery(), "message");
                String err = getQueryParam(exchange.getRequestURI().getQuery(), "error");
                sendResponse(exchange, ScanServersPage.renderForm(userId, msg, err));
                return;
            }

            if (!"POST".equalsIgnoreCase(method)) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));

            // ── Add scanned server ──
            if ("/scan-servers/add".equals(path)) {
                handleAddScannedServer(exchange, params, userId);
                return;
            }

            // ── Scan directory or whole system ──
            boolean scanSystem = "true".equalsIgnoreCase(params.get("scan_system"));
            String scanDir;
            List<Path> scanRoots = new ArrayList<>();
            boolean scanMainAdmin = auth != null && auth.isMainAdmin(getSessionUser(exchange));
            if (scanSystem) {
                // Scan targeted directories rather than all of /  — much faster and still covers all likely locations
                if (scanMainAdmin) {
                    String homeDir = System.getProperty("user.home");
                    if (homeDir != null) scanRoots.add(Path.of(homeDir));
                }
                if (serverRoot != null) scanRoots.add(serverRoot.toAbsolutePath().normalize());
                for (String common : scanMainAdmin ? List.of("/home", "/srv", "/opt", "/var/minecraft", "/root") : List.<String>of()) {
                    Path p = Path.of(common);
                    if (Files.isDirectory(p)) scanRoots.add(p);
                }
                scanDir = "System (configured server root, home, /home, /srv, /opt)";
            } else {
                String rawDir = (params.get("scan_dir") != null) ? params.get("scan_dir").trim() : "";
                if (rawDir.isBlank()) {
                    redirect(exchange, "/scan-servers?error=" + encodeForQuery("Directory path is required."));
                    return;
                }
                Path root;
                try {
                    root = resolveHostPath(rawDir);
                } catch (RuntimeException invalidPath) {
                    redirect(exchange, "/scan-servers?error=" + encodeForQuery("Invalid path."));
                    return;
                }
                if (!scanMainAdmin && !isInsideServerRoot(root)) {
                    redirect(exchange, "/scan-servers?error=" + encodeForQuery("Only the Main-Admin can scan folders outside the server root."));
                    return;
                }
                if (!Files.isDirectory(root)) {
                    redirect(exchange, "/scan-servers?error=" + encodeForQuery("Directory does not exist."));
                    return;
                }
                scanRoots.add(root);
                scanDir = root.toString();
            }

            List<ScanServersPage.ScannedServer> detected = new ArrayList<>();
            List<String> permissionErrors = new ArrayList<>();
            try {
                for (Path scanRoot : scanRoots) {
                    if (Files.isDirectory(scanRoot)) {
                        scanForMinecraftServers(scanRoot, detected, permissionErrors);
                    }
                }
                // Deduplicate: same absolute path can appear when multiple scan roots overlap (e.g. $HOME and /home/user)
                java.util.Set<String> seen = new java.util.LinkedHashSet<>();
                detected.removeIf(s -> !seen.add(s.directory()));
                // Deduplicate permission errors too
                java.util.Set<String> seenErrors = new java.util.LinkedHashSet<>(permissionErrors);
                permissionErrors = new ArrayList<>(seenErrors);
            } catch (Exception ex) {
                redirect(exchange, "/scan-servers?error=" + encodeForQuery("Failed to scan: " + ex.getMessage()));
                return;
            }

            sendResponse(exchange, ScanServersPage.renderResults(userId, scanDir, detected, null, null, permissionErrors));
        }

        private void handleAddScannedServer(HttpExchange exchange, Map<String, String> params, long userId) throws IOException {
            if (databaseManager == null) {
                sendResponseWithStatus(exchange, 500, "Database unavailable.");
                return;
            }
            try {
                String name = trim(params.get("name"));
                if (name.isBlank()) throw new IllegalArgumentException("Server name is required.");
                String nameError = validateServerName(name);
                if (nameError != null) throw new IllegalArgumentException(nameError);
                String pathToDir = trim(params.get("path_to_dir"));
                if (pathToDir.isBlank()) throw new IllegalArgumentException("Directory is required.");
                pathToDir = normalizeHostPathForStorage(pathToDir);
                if (minecraftEvidence(resolveHostPath(pathToDir)).isEmpty()) {
                    throw new IllegalArgumentException("This folder does not contain a Minecraft server (no server.properties, server jar, loader libraries or world). NeoDash only manages Minecraft servers.");
                }
                String startCommand = trim(params.get("start_command"));
                if (startCommand.isBlank()) startCommand = "./start.sh";
                String registrationError = checkServerRegistration(getSessionUser(exchange),
                        resolveHostPath(pathToDir), startCommand);
                if (registrationError != null) throw new IllegalArgumentException(registrationError);
                String ipAddress = trim(params.get("ip_address"));
                if (ipAddress.isBlank()) ipAddress = "127.0.0.1";
                boolean sslEnabled = isChecked(params, "ssl_enabled");
                String publicUrl = normalizePublicPanelUrl(params.get("public_url"), sslEnabled);
                if (sslEnabled && (ipAddress.isBlank() || publicUrl.isBlank())) {
                    throw new IllegalArgumentException("Server IP Address and Public SSL Panel URL are required when SSL is enabled.");
                }
                String runnerType = trim(params.get("runner_type")).toUpperCase(Locale.ROOT);
                if (runnerType.isBlank()) runnerType = "SCREEN";
                if (!"SCREEN".equals(runnerType) && !"DOCKER".equals(runnerType)) {
                    throw new IllegalArgumentException("Runner type must be SCREEN or DOCKER.");
                }
                String screenConfigError = AdminWebServer.this.validateScreenStartConfiguration(runnerType, pathToDir, startCommand);
                if (screenConfigError != null) {
                    throw new IllegalArgumentException(screenConfigError);
                }

                int serverPort = parsePort(params.get("server_port"), 25565);
                int dashPort = parsePort(params.get("dash_port"), 8080);
                int bridgePort = parsePort(params.get("bridge_port"), 8081);
                boolean scanBridge = "1".equals(params.get("use_plugin_interface")) || isChecked(params, "use_plugin_interface");
                String scanConflict = portConflict(ipAddress, serverPort, scanBridge ? bridgePort : null, scanBridge ? dashPort : null, -1L);
                if (scanConflict != null) throw new IllegalArgumentException(scanConflict);
                String bridgeSecret = trim(params.get("bridge_secret"));
                if (bridgeSecret.isBlank()) bridgeSecret = null;

                boolean usePluginInterface = "1".equals(params.get("use_plugin_interface"))
                        || "true".equalsIgnoreCase(trim(params.get("use_plugin_interface")))
                        || "on".equalsIgnoreCase(trim(params.get("use_plugin_interface")));

                long newId = databaseManager.createServer(
                        name, pathToDir, runnerType, startCommand,
                        serverPort, bridgePort, bridgeSecret, ipAddress, dashPort, null, usePluginInterface,
                        sslEnabled, publicUrl);
                if (newId <= 0) throw new IllegalStateException("Failed to create server.");
                if (userId > 0) databaseManager.upsertServerPermission(userId, newId, true, true, true);

                // Apply NeoDash-required server.properties settings immediately on add.
                try {
                    ensureServerPropertiesForNeoDash(resolveHostPath(pathToDir));
                } catch (Exception propEx) {
                    logger.fine("Could not update server.properties for scanned server: " + propEx.getMessage());
                }

                // Write hidden marker so the scanner knows this server has been registered
                try {
                    Path markerDir = resolveHostPath(pathToDir).resolve(".neodash");
                    Files.createDirectories(markerDir);
                    Files.writeString(markerDir.resolve("registered"),
                            "server_id=" + newId + "\nadded_by=" + userId + "\n",
                            StandardCharsets.UTF_8);
                } catch (Exception markerEx) {
                    logger.fine("Could not write .neodash marker for " + pathToDir + ": " + markerEx.getMessage());
                }
                WebActionLogger.log("SERVER_CREATE", "serverId=" + newId + " (scanned) by userId=" + userId
                        + " from " + getClientIp(exchange));
                warmServerStatesForUser(userId);
                redirect(exchange, "/?message=" + encodeForQuery("Server '" + name + "' added"));
            } catch (Exception ex) {
                logger.warning("Failed to add scanned server: " + ex.getMessage());
                String scanDir = trim(params.get("scan_dir"));
                redirect(exchange, "/scan-servers?error=" + encodeForQuery(ex.getMessage()));
            }
        }

        /** Paths to skip entirely during a recursive scan (virtual/system filesystems). */
        private static final java.util.Set<String> SKIP_PATHS = java.util.Set.of(
                "/proc", "/sys", "/dev", "/run", "/tmp", "/snap",
                "/boot", "/lost+found", "/sys/kernel"
        );

        /** Folder names that never contain a Minecraft server (dependency trees, container layers, databases). */
        private static final java.util.Set<String> SKIP_DIR_NAMES = java.util.Set.of(
                "node_modules", "site-packages", "__pycache__", "venv", ".venv", "overlay2", "containers",
                "mysql", "mariadb", "postgres", "postgresql", "redis", "vendor", "bower_components");

        /** Well-known hidden directories that are NOT Minecraft server locations — skip for speed. */
        private static final java.util.Set<String> WELL_KNOWN_SKIP_HIDDEN = java.util.Set.of(
                ".git", ".svn", ".hg", ".bzr",
                ".cache", ".config",
                ".mozilla", ".firefox", ".chromium", ".opera",
                ".dbus", ".gconf", ".gnome", ".kde", ".dconf", ".pki",
                ".nvm", ".npm", ".yarn", ".node", ".node_modules",
                ".cargo", ".rustup",
                ".go", ".gvm",
                ".gradle", ".m2", ".ivy2", ".sbt",
                ".docker", ".vagrant", ".multipass",
                ".thunderbird", ".evolution",
                ".ssh", ".gnupg",
                ".vscode", ".idea", ".eclipse", ".netbeans",
                ".android", ".dart", ".pub",
                ".thumbnails", ".gvfs", ".trash", ".recently-used",
                // Steam's Proton prefix trees expose /proc via symlinks → permission errors
                ".steam", ".steampath", ".steampid"
        );

        private void scanForMinecraftServers(Path root, List<ScanServersPage.ScannedServer> results, List<String> permissionErrors) {
            // Max depth: 10 levels below root to avoid runaway walks
            final int MAX_DEPTH = 10;
            try {
                Files.walkFileTree(root, java.util.EnumSet.of(java.nio.file.FileVisitOption.FOLLOW_LINKS), MAX_DEPTH,
                        new java.nio.file.SimpleFileVisitor<>() {
                            @Override
                            public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                                // Skip virtual/system paths
                                String abs = dir.toAbsolutePath().toString();
                                for (String skip : SKIP_PATHS) {
                                    if (abs.equals(skip) || abs.startsWith(skip + "/")) {
                                        return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                                    }
                                }
                                // Skip well-known non-server hidden directories; allow unknown hidden dirs
                                // (user may have servers in e.g. ~/.mc/ or ~/.servers/)
                                String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                                if (name.startsWith(".") && !dir.equals(root)
                                        && WELL_KNOWN_SKIP_HIDDEN.contains(name.toLowerCase(Locale.ROOT))) {
                                    return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                                }
                                String lowerName = name.toLowerCase(Locale.ROOT);
                                if (!dir.equals(root) && (SKIP_DIR_NAMES.contains(lowerName) || lowerName.startsWith("buildtools-")
                                        || abs.startsWith("/var/lib/docker") || abs.startsWith("/var/lib/containerd") || abs.startsWith("/var/lib/mysql")
                                        || abs.contains("/mailcow-dockerized/data"))) {
                                    return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                                }
                                // Probe this directory
                                ScanServersPage.ScannedServer s = probeMinecraftServer(dir);
                                if (s != null) {
                                    results.add(s);
                                    // Don't descend into a confirmed server directory
                                    return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                                }
                                return java.nio.file.FileVisitResult.CONTINUE;
                            }

                            @Override
                            public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
                                if (exc instanceof java.nio.file.AccessDeniedException) {
                                    permissionErrors.add(file.toAbsolutePath().toString());
                                } else if (exc != null) {
                                    logger.fine("Scan skipped " + file + ": " + exc.getMessage());
                                }
                                return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                            }

                            @Override
                            public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                                // Override to avoid SimpleFileVisitor rethrowing the exception — collect it instead.
                                if (exc instanceof java.nio.file.AccessDeniedException) {
                                    permissionErrors.add(dir.toAbsolutePath().toString());
                                } else if (exc != null) {
                                    logger.fine("Scan error leaving " + dir + ": " + exc.getMessage());
                                }
                                return java.nio.file.FileVisitResult.CONTINUE;
                            }
                        });
            } catch (IOException ex) {
                logger.warning("Error during filesystem scan: " + ex.getMessage());
            } catch (RuntimeException ex) {
                // DirectoryIteratorException (a RuntimeException wrapping IOException) can escape
                // stream operations inside visitor methods and bypass catch(IOException).
                Throwable cause = ex.getCause();
                if (cause instanceof java.nio.file.AccessDeniedException) {
                    permissionErrors.add(cause.getMessage());
                } else {
                    logger.warning("Unexpected error during filesystem scan: " + ex.getMessage());
                }
            }
        }

        private ScanServersPage.ScannedServer probeMinecraftServer(Path dir) {
            List<String> evidence = minecraftEvidence(dir);
            if (evidence.isEmpty()) return null;

            String folderName = dir.getFileName() != null ? dir.getFileName().toString() : dir.toString();
            String directory = dir.toAbsolutePath().toString();
            Path serverProps = dir.resolve("server.properties");
            int port = 25565;
            if (Files.isRegularFile(serverProps)) {
                try {
                    for (String line : Files.readAllLines(serverProps, StandardCharsets.UTF_8)) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith("server-port=")) {
                            try { port = Integer.parseInt(trimmed.substring("server-port=".length()).trim()); } catch (NumberFormatException ignored) {}
                        }
                    }
                } catch (IOException ignored) {}
            }
            String serverType = detectServerType(dir);
            String mcVersion = detectMinecraftVersion(dir);
            String startCommand = detectStartScript(dir);
            String ramMax = startCommand != null ? extractRamFromScript(dir, startCommand) : null;
            Optional<BridgeConfigAutoDetection> detectedBridgeConfig = detectBridgeConfig(dir);
            boolean dashInstalled = detectedBridgeConfig.isPresent();
            int dashPort = detectedBridgeConfig.flatMap(BridgeConfigAutoDetection::panelPort).orElse(0);
            int bridgePort = detectedBridgeConfig.flatMap(BridgeConfigAutoDetection::bridgePort)
                    .orElse(dashPort > 0 ? dashPort : 0);
            String bridgeSecret = detectedBridgeConfig.flatMap(BridgeConfigAutoDetection::bridgeSecret).orElse(null);
            boolean alreadyAdded = isServerRegisteredInNeoDash(dir);
            return new ScanServersPage.ScannedServer(
                    folderName, directory, serverType, mcVersion,
                    port, startCommand, ramMax,
                    dashInstalled, dashPort, bridgePort, bridgeSecret, alreadyAdded, evidence);
        }

        private boolean isServerRegisteredInNeoDash(Path dir) {
            if (databaseManager == null || dir == null) {
                return false;
            }
            Path scannedPath;
            try {
                scannedPath = dir.toAbsolutePath().normalize();
            } catch (Exception ex) {
                return false;
            }
            try {
                for (DatabaseManager.ServerRecord server : databaseManager.listServers()) {
                    if (server == null || server.pathToDir() == null || server.pathToDir().isBlank()) {
                        continue;
                    }
                    Path registeredPath = resolveHostPath(server.pathToDir());
                    if (registeredPath.equals(scannedPath)) {
                        return true;
                    }
                }
            } catch (Exception ex) {
                logger.fine("Could not check scanner registration state for " + scannedPath + ": " + ex.getMessage());
            }
            return false;
        }

        /** Class/resource markers that only exist inside Minecraft server (or proxy) jars, mapped to the server type. */
        private static final String[][] JAR_MARKERS = {
                {"net/neoforged/", "NeoForge"}, {"net/minecraftforge/", "Forge"}, {"com/mohistmc/", "Mohist"},
                {"org/purpurmc/", "Purpur"}, {"io/papermc/paperclip/", "Paper"}, {"io/papermc/paper/", "Paper"},
                {"org/spigotmc/", "Spigot"}, {"org/bukkit/craftbukkit/", "Bukkit"},
                {"net/fabricmc/installer/ServerLauncher.class", "Fabric"}, {"net/fabricmc/loader/", "Fabric"},
                {"org/quiltmc/loader/", "Quilt"}, {"com/velocitypowered/", "Velocity"}, {"net/md_5/bungee/", "BungeeCord"},
                {"net/minecraft/bundler/Main.class", "Vanilla"}, {"net/minecraft/server/MinecraftServer.class", "Vanilla"},
                {"META-INF/versions.list", "Vanilla"}};

        /**
         * Why a folder is a Minecraft server. Empty means it is not one. Only hard evidence counts: a real
         * server.properties, a jar that contains Minecraft server classes, loader libraries, a world, or a Dash bridge
         * config. Start scripts, eula.txt or a logs folder alone never qualify (databases and Docker apps have those too).
         */
        private List<String> minecraftEvidence(Path dir) {
            List<String> why = new ArrayList<>();
            Path props = dir.resolve("server.properties");
            if (Files.isRegularFile(props) && propertiesLookLikeMinecraft(props)) why.add("server.properties");
            String jar = minecraftJarIn(dir);
            if (jar != null) why.add(jar);
            Path libraries = dir.resolve("libraries");
            // Only the loader's own artifact counts: Paper also ships helper libraries under net/neoforged.
            for (String lib : List.of("net/neoforged/neoforge", "net/minecraftforge/forge", "net/fabricmc/fabric-loader", "org/quiltmc/quilt-loader")) {
                if (Files.isDirectory(libraries.resolve(lib))) why.add("libraries/" + lib);
            }
            if (Files.isRegularFile(dir.resolve("fabric-server-launcher.properties"))) why.add("fabric-server-launcher.properties");
            if (Files.isRegularFile(dir.resolve("world").resolve("level.dat"))) why.add("world/level.dat");
            if (Files.isRegularFile(dir.resolve(".neodash").resolve("registered"))) why.add("registered by NeoDash");
            if (!why.isEmpty() || hasBridgeFolder(dir)) {
                detectBridgeConfig(dir).ifPresent(cfg -> why.add("Dash bridge config"));
            }
            return why;
        }

        private boolean hasBridgeFolder(Path dir) {
            for (String name : List.of("Dash", "dash", "FabricDash", "fabricdash", "ForgeDash", "forgedash", "NeoBridge", "neobridge")) {
                if (Files.isDirectory(dir.resolve("plugins").resolve(name)) || Files.isDirectory(dir.resolve("config").resolve(name))) return true;
            }
            return false;
        }

        private boolean propertiesLookLikeMinecraft(Path props) {
            try {
                if (Files.size(props) > 256 * 1024) return false;
                int hits = 0;
                for (String line : Files.readAllLines(props, StandardCharsets.ISO_8859_1)) {
                    String key = line.trim();
                    int eq = key.indexOf('=');
                    if (eq <= 0 || key.startsWith("#")) continue;
                    key = key.substring(0, eq).trim();
                    if (List.of("server-port", "level-name", "motd", "gamemode", "difficulty", "online-mode", "max-players",
                            "view-distance", "spawn-protection", "enable-command-block", "level-seed").contains(key)) hits++;
                }
                return hits >= 3;
            } catch (IOException | RuntimeException ex) {
                return false;
            }
        }

        /** File name of a jar in {@code dir} that really contains a Minecraft server, or null. */
        private String minecraftJarIn(Path dir) {
            List<Path> jars;
            try (var files = Files.list(dir)) {
                jars = files.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")
                        && !f.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("buildtools")
                        && !f.getFileName().toString().toLowerCase(Locale.ROOT).contains("installer")).limit(40).toList();
            } catch (IOException | java.nio.file.DirectoryIteratorException e) {
                return null;
            }
            for (Path jar : jars) {
                if (jarServerType(jar) != null) return jar.getFileName().toString();
            }
            return null;
        }

        private String jarServerType(Path jar) {
            try {
                if (Files.size(jar) > 400L * 1024L * 1024L) return null;
            } catch (IOException ex) {
                return null;
            }
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
                for (String[] marker : JAR_MARKERS) {
                    if (marker[0].endsWith("/")) {
                        var entries = zip.entries();
                        int scanned = 0;
                        boolean found = false;
                        while (entries.hasMoreElements() && scanned++ < 200_000) {
                            if (entries.nextElement().getName().startsWith(marker[0])) {
                                found = true;
                                break;
                            }
                        }
                        if (found) return marker[1];
                    } else if (zip.getEntry(marker[0]) != null) {
                        return marker[1];
                    }
                }
            } catch (IOException | RuntimeException ex) {
                return null;
            }
            return null;
        }

        private String detectServerType(Path dir) {
            Path libraries = dir.resolve("libraries");
            if (Files.isDirectory(libraries.resolve("net/neoforged/neoforge"))) return "NeoForge";
            if (Files.isDirectory(libraries.resolve("net/minecraftforge/forge"))) return "Forge";
            if (Files.isRegularFile(dir.resolve("purpur.yml"))) return "Purpur";
            if (Files.isRegularFile(dir.resolve("config").resolve("paper-global.yml")) || Files.isRegularFile(dir.resolve("paper.yml"))) return "Paper";
            if (Files.isRegularFile(dir.resolve("quilt-server-launcher.properties")) || Files.isDirectory(libraries.resolve("org/quiltmc/quilt-loader"))) return "Quilt";
            if (Files.isRegularFile(dir.resolve("fabric-server-launcher.properties")) || Files.isDirectory(libraries.resolve("net/fabricmc/fabric-loader"))) return "Fabric";
            try (var files = Files.list(dir)) {
                for (Path jar : files.filter(f -> f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).limit(40).toList()) {
                    String type = jarServerType(jar);
                    if (type != null && !"Vanilla".equals(type)) return type;
                }
            } catch (IOException | java.nio.file.DirectoryIteratorException ignored) {}
            if (Files.isRegularFile(dir.resolve("spigot.yml"))) return "Spigot";
            if (Files.isRegularFile(dir.resolve("bukkit.yml"))) return "Bukkit";
            if (Files.isDirectory(dir.resolve("config").resolve("ForgeDash")) || Files.isDirectory(dir.resolve("config").resolve("forgedash"))) return "NeoForge";
            if (Files.isDirectory(dir.resolve("config").resolve("FabricDash")) || Files.isDirectory(dir.resolve("config").resolve("fabricdash"))) return "Fabric";
            return minecraftJarIn(dir) != null ? "Vanilla" : "Unknown";
        }

        private String detectMinecraftVersion(Path dir) {
            // Try version_history.json (Paper/Spigot create this)
            Path versionHistory = dir.resolve("version_history.json");
            if (Files.isRegularFile(versionHistory)) {
                try {
                    String json = Files.readString(versionHistory, StandardCharsets.UTF_8);
                    JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                    if (obj.has("currentVersion")) {
                        String cv = obj.get("currentVersion").getAsString();
                        if (cv != null && !cv.isBlank()) {
                            // Paper format: "git-Paper-147 (MC: 1.21.1)" — extract the clean version.
                            var mcMatcher = java.util.regex.Pattern.compile("\\(MC:\\s*(\\d+\\.\\d+(?:\\.\\d+)?)\\)").matcher(cv);
                            if (mcMatcher.find()) {
                                return mcMatcher.group(1);
                            }
                            // Vanilla/unknown format: may be a bare version string.
                            var bareMatcher = java.util.regex.Pattern.compile("^(\\d+\\.\\d+(?:\\.\\d+)?)").matcher(cv.trim());
                            if (bareMatcher.find()) {
                                return bareMatcher.group(1);
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
            // Try version.json (Vanilla server creates this inside the server working dir)
            Path versionJson = dir.resolve("version.json");
            if (Files.isRegularFile(versionJson)) {
                try {
                    String json = Files.readString(versionJson, StandardCharsets.UTF_8);
                    JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                    for (String key : new String[]{"id", "name"}) {
                        if (obj.has(key)) {
                            String v = obj.get(key).getAsString();
                            if (v != null && v.matches("\\d+\\.\\d+.*")) return v.trim();
                        }
                    }
                } catch (Exception ignored) {}
            }
            // Try to extract version from JAR filename
            try (var files = Files.list(dir)) {
                var jars = files
                        .filter(f -> f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .map(f -> f.getFileName().toString())
                        .toList();
                for (String jar : jars) {
                    var m = java.util.regex.Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+)?)").matcher(jar);
                    if (m.find()) return m.group(1);
                }
            } catch (IOException | java.nio.file.DirectoryIteratorException ignored) {}
            return null;
        }

        private String detectStartScript(Path dir) {
            String[] candidates = { "start.sh", "run.sh", "start.bat", "run.bat", "launch.sh", "start_server.sh" };
            for (String name : candidates) {
                if (Files.isRegularFile(dir.resolve(name))) {
                    return "./" + name;
                }
            }
            // Look for any .sh file
            try (var files = Files.list(dir)) {
                var sh = files
                        .filter(f -> f.getFileName().toString().endsWith(".sh") && Files.isRegularFile(f))
                        .map(f -> "./" + f.getFileName().toString())
                        .findFirst();
                if (sh.isPresent()) return sh.get();
            } catch (IOException | java.nio.file.DirectoryIteratorException ignored) {}
            return null;
        }

        private String extractRamFromScript(Path dir, String startCommand) {
            String scriptName = startCommand.startsWith("./") ? startCommand.substring(2) : startCommand;
            Path script = dir.resolve(scriptName);
            if (!Files.isRegularFile(script)) return null;
            try {
                String content = Files.readString(script, StandardCharsets.UTF_8);
                var m = java.util.regex.Pattern.compile("-Xmx(\\d+[gGmM])").matcher(content);
                if (m.find()) return m.group(1).toUpperCase(Locale.ROOT);
            } catch (IOException ignored) {}
            Path neoForgeArgs = dir.resolve("user_jvm_args.txt");
            if (Files.isRegularFile(neoForgeArgs)) {
                try {
                    String content = Files.readString(neoForgeArgs, StandardCharsets.UTF_8);
                    var m = java.util.regex.Pattern.compile("-Xmx(\\d+[gGmM])").matcher(content);
                    if (m.find()) return m.group(1).toUpperCase(Locale.ROOT);
                } catch (IOException ignored) {}
            }
            return null;
        }

        private int parsePort(String raw, int fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            try {
                int p = Integer.parseInt(raw.trim());
                return (p >= 1 && p <= 65535) ? p : fallback;
            } catch (NumberFormatException e) {
                return fallback;
            }
        }

        private String trim(String v) {
            return v == null ? "" : v.trim();
        }
    }

    /** Java major versions Mojang names for Minecraft releases newer than {@link JavaNeed} knows. */
    private final Map<String, Integer> mojangJavaMajors = new java.util.concurrent.ConcurrentHashMap<>();
    /** Live version lists per server type, cached for ten minutes. */
    private final Map<String, Object[]> installVersionCache = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Helpers behind the install and add-server forms: which versions exist right now, sensible free ports, how much
     * RAM to give, which Java will run the server, Modrinth modpack search and "what is in this folder?".
     */
    private final class InstallAssistApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if ("/api/install/assist/buildtools-trust".equals(path) && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (!ensureAuthenticated(exchange, true) || !ensureWebPermission(exchange, "dash.web.settings.write", true)) return;
                String confirm = trimToEmpty(getQueryParam(exchange.getRequestURI().getQuery(), "sha256"));
                try {
                    ServerInstallHandler installer = new ServerInstallHandler();
                    Path tmp = Files.createTempFile("buildtools-", ".jar");
                    try {
                        installer.downloadBinary(ServerInstallHandler.BUILD_TOOLS_URL, tmp, Map.of("User-Agent", "NeoDash"), null);
                        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                        String sha = java.util.HexFormat.of().formatHex(md.digest(Files.readAllBytes(tmp)));
                        if (confirm.equalsIgnoreCase(sha)) {
                            databaseManager.setGlobalSetting("buildtools_sha256", sha);
                            WebActionLogger.log("BUILDTOOLS_TRUSTED", "sha256=" + sha, getSessionUser(exchange), getClientIp(exchange));
                            sendJsonResponse(exchange, 200, "{\"success\":true,\"trusted\":true,\"sha256\":\"" + sha + "\"}");
                        } else {
                            sendJsonResponse(exchange, 200, "{\"success\":true,\"trusted\":false,\"sha256\":\"" + sha + "\"}");
                        }
                    } finally {
                        Files.deleteIfExists(tmp);
                    }
                } catch (Exception ex) {
                    sendJsonResponse(exchange, 500, "{\"success\":false,\"error\":\"" + escapeJson(rootMessage(ex)) + "\"}");
                }
                return;
            }
            if ("/api/install/assist/java-install".equals(path) && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (!ensureAuthenticated(exchange, true) || !ensureWebPermission(exchange, "dash.web.settings.write", true)) return;
                int major = (int) parseServerId(getQueryParam(exchange.getRequestURI().getQuery(), "major"));
                try {
                    String java = installTemurin(major);
                    WebActionLogger.log("JAVA_INSTALL", "major=" + major + " path=" + java, getSessionUser(exchange), getClientIp(exchange));
                    sendJsonResponse(exchange, 200, "{\"success\":true,\"java\":\"" + escapeJson(java) + "\"}");
                } catch (Exception ex) {
                    sendJsonResponse(exchange, 500, "{\"success\":false,\"error\":\"" + escapeJson(rootMessage(ex)) + "\"}");
                }
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureAuthenticated(exchange, true) || !ensureWebPermission(exchange, "dash.web.settings.write", true)) {
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI().getRawQuery());
            ServerInstallHandler installer = new ServerInstallHandler();
            JsonObject out = new JsonObject();
            try {
                switch (path) {
                    case "/api/install/assist/versions" -> {
                        String type = trimToEmpty(q.get("type")).toUpperCase(Locale.ROOT);
                        JsonArray versions = new JsonArray();
                        for (String[] v : installVersions(installer, type)) {
                            JsonObject row = new JsonObject();
                            row.addProperty("id", v[0]);
                            row.addProperty("note", v[1]);
                            versions.add(row);
                        }
                        out.add("versions", versions);
                    }
                    case "/api/install/assist/suggest" -> {
                        String version = trimToEmpty(q.get("version"));
                        java.util.Set<Integer> used = new java.util.HashSet<>();
                        if (databaseManager != null) {
                            for (DatabaseManager.ServerRecord server : databaseManager.listServers()) {
                                used.add(server.port());
                                if (server.dashPort() != null) used.add(server.dashPort());
                                if (server.bridgeApiPort() != null) used.add(server.bridgeApiPort());
                            }
                        }
                        int gamePort = freePort(25565, used);
                        used.add(gamePort);
                        int bridgePort = freePort(8081, used);
                        long hostMb = hostMemoryMb();
                        int ram = hostMb <= 0 ? 4096 : (int) Math.max(1024, Math.min(8192, (hostMb / 4) / 512 * 512));
                        out.addProperty("port", gamePort);
                        out.addProperty("bridgePort", bridgePort);
                        out.addProperty("ramMb", ram);
                        out.addProperty("hostRamMb", hostMb);
                        out.addProperty("serverRoot", serverRoot == null ? "" : serverRoot.toString());
                        try {
                            java.nio.file.FileStore store = Files.getFileStore(serverRoot == null ? Path.of(".") : serverRoot);
                            out.addProperty("freeDiskGb", store.getUsableSpace() / (1024L * 1024L * 1024L));
                        } catch (Exception ignored) {
                            out.addProperty("freeDiskGb", -1);
                        }
                        byte[] secret = new byte[18];
                        new java.security.SecureRandom().nextBytes(secret);
                        out.addProperty("secret", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
                        if (!version.isBlank()) {
                            String type = trimToEmpty(q.get("type")).toUpperCase(Locale.ROOT);
                            out.addProperty("bridgeSource", bridgeSource(type, version));
                            int major = installer.resolvePreferredJavaMajor(version);
                            String binary = installer.resolveJavaBinaryForVersion(version);
                            out.addProperty("javaMajor", major);
                            out.addProperty("javaBinary", binary);
                            out.addProperty("javaFound", HostCheck.findJava(major) != null);
                            out.addProperty("panelRuns", JavaNeed.panelSupports(version));
                        }
                    }
                    case "/api/install/assist/buildtools" -> {
                        String pinned = pinnedBuildToolsSha256();
                        out.addProperty("pinned", pinned != null && pinned.matches("(?i)[a-f0-9]{64}"));
                        out.addProperty("sha256", pinned == null ? "" : pinned);
                    }
                    case "/api/install/assist/modpacks" -> {
                        String query = trimToEmpty(q.get("q"));
                        String loader = trimToEmpty(q.get("loader")).toLowerCase(Locale.ROOT);
                        String version = trimToEmpty(q.get("version"));
                        StringBuilder facets = new StringBuilder("[[\"project_type:modpack\"]");
                        if (loader.matches("fabric|quilt")) facets.append(",[\"categories:").append(loader).append("\"]");
                        if (version.matches("[0-9.]+")) facets.append(",[\"versions:").append(version).append("\"]");
                        facets.append("]");
                        JsonObject result = installer.fetchJsonObject("https://api.modrinth.com/v2/search?limit=12&index=relevance&query="
                                + encodeForQuery(query) + "&facets=" + encodeForQuery(facets.toString()));
                        JsonArray hits = new JsonArray();
                        for (JsonElement hit : result.getAsJsonArray("hits")) {
                            JsonObject h = hit.getAsJsonObject();
                            JsonObject row = new JsonObject();
                            for (String key : List.of("slug", "title", "description", "icon_url", "downloads", "author")) {
                                if (h.has(key) && !h.get(key).isJsonNull()) row.add(key, h.get(key));
                            }
                            hits.add(row);
                        }
                        out.add("hits", hits);
                    }
                    case "/api/install/assist/inspect" -> {
                        String raw = trimToEmpty(q.get("path"));
                        Path dir = raw.isBlank() ? null : resolveHostPath(expandHome(raw));
                        boolean inspectMainAdmin = auth != null && auth.isMainAdmin(getSessionUser(exchange));
                        // Only the Main-Admin may look outside the server root (and only they see bridge secrets).
                        if (dir == null || !Files.isDirectory(dir) || (!inspectMainAdmin && !isInsideServerRoot(dir))) {
                            out.addProperty("exists", false);
                            break;
                        }
                        out.addProperty("exists", true);
                        out.addProperty("path", dir.toString());
                        ScanServersHandler scanner = new ScanServersHandler();
                        ScanServersPage.ScannedServer probe = scanner.probeMinecraftServer(dir);
                        out.addProperty("minecraft", probe != null);
                        if (probe != null) {
                            out.addProperty("name", probe.folderName());
                            out.addProperty("type", probe.serverType());
                            out.addProperty("version", probe.minecraftVersion() == null ? "" : probe.minecraftVersion());
                            out.addProperty("port", probe.port());
                            out.addProperty("startCommand", probe.startCommand() == null ? "" : probe.startCommand());
                            out.addProperty("ram", probe.ramMax() == null ? "" : probe.ramMax());
                            out.addProperty("bridge", probe.dashInstalled());
                            out.addProperty("panelPort", probe.dashPort());
                            out.addProperty("bridgePort", probe.bridgePort());
                            out.addProperty("bridgeSecret", !inspectMainAdmin || probe.bridgeSecret() == null ? "" : probe.bridgeSecret());
                            out.addProperty("alreadyAdded", probe.alreadyAdded());
                            JsonArray evidence = new JsonArray();
                            probe.evidence().forEach(evidence::add);
                            out.add("evidence", evidence);
                        }
                    }
                    default -> {
                        sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Not Found\"}");
                        return;
                    }
                }
                out.addProperty("success", true);
                sendJsonResponse(exchange, 200, gson.toJson(out));
            } catch (RuntimeException ex) {
                sendJsonResponse(exchange, 502, "{\"success\":false,\"error\":\"" + escapeJson(rootMessage(ex)) + "\"}");
            }
        }
    }

    /** Folder admins (or NeoDash updates) drop Dash/FabricDash/ForgeDash jars into; checked before any download. */
    private Path bridgeLibrary() {
        return NeoDash.getDataRoot().resolve("bridges");
    }

    /** Newest library jar for a package and Minecraft version (Dash plugins are version independent). */
    private Optional<Path> localBridgeJar(String pkg, String mcVersion) {
        Path dir = bridgeLibrary();
        if (!Files.isDirectory(dir)) return Optional.empty();
        String prefix = switch (pkg) {
            case "FabricDash" -> "fabricdash-mc" + trimToEmpty(mcVersion) + "-";
            case "ForgeDash" -> "forgedash-mc" + trimToEmpty(mcVersion) + "-";
            default -> "dash-";
        };
        try (var files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .filter(f -> {
                        String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
                        return n.startsWith(prefix) && n.endsWith(".jar") && !n.contains("sources") && ("Dash".equals(pkg) ? !n.contains("-mc") : true);
                    })
                    .max((a, b) -> ManualUpdate.compare(a.getFileName().toString().replaceAll("^.*-", ""), b.getFileName().toString().replaceAll("^.*-", "")));
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    private final Map<String, Object[]> bridgeAvailabilityCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** Where the web panel for this server type/version would come from: "library", "github", "modrinth" or "" (none). */
    private String bridgeSource(String type, String mcVersion) {
        String pkg = switch (trimToEmpty(type).toUpperCase(Locale.ROOT)) {
            case "FABRIC", "QUILT" -> "FabricDash";
            case "NEOFORGE" -> "ForgeDash";
            case "VANILLA" -> "";
            default -> "Dash";
        };
        if (pkg.isEmpty() || !JavaNeed.panelSupports(mcVersion)) return "";
        if (localBridgeJar(pkg, mcVersion).isPresent()) return "library";
        if ("Dash".equals(pkg)) return "github";
        String key = pkg + "|" + mcVersion;
        Object[] cached = bridgeAvailabilityCache.get(key);
        if (cached != null && System.currentTimeMillis() - (Long) cached[0] < 600_000L) return (String) cached[1];
        String source = "";
        try {
            ServerInstallHandler installer = new ServerInstallHandler();
            JsonObject release = installer.fetchJsonObject("https://api.github.com/repos/Framepersecond/" + pkg + "/releases/latest",
                    Map.of("User-Agent", "NeoDash-Installer", "Accept", "application/vnd.github+json"));
            String keyword = "mc" + mcVersion + "-";
            for (JsonElement asset : release.getAsJsonArray("assets")) {
                String name = asset.getAsJsonObject().get("name").getAsString().toLowerCase(Locale.ROOT);
                if (name.endsWith(".jar") && name.contains(keyword) && !name.contains("sources")) {
                    source = "github";
                    break;
                }
            }
        } catch (RuntimeException ignored) {
            source = "";
        }
        if (source.isEmpty() && "ForgeDash".equals(pkg)) {
            try {
                if (modrinthService.getCompatibleProjectJar(DASH_MODRINTH_PROJECT, "neoforge", mcVersion, "forgedash").isPresent()) source = "modrinth";
            } catch (RuntimeException ignored) {
                // stays empty
            }
        }
        bridgeAvailabilityCache.put(key, new Object[]{System.currentTimeMillis(), source});
        return source;
    }

    /** Readable error when another registered server on the same host already uses one of these ports, else null. */
    private String portConflict(String ip, int gamePort, Integer bridgePort, Integer panelPort, long ignoreServerId) {
        if (databaseManager == null) return null;
        String host = ip == null || ip.isBlank() ? "127.0.0.1" : ip.trim();
        for (DatabaseManager.ServerRecord other : databaseManager.listServers()) {
            if (other.id() == ignoreServerId) continue;
            String otherHost = other.ipAddress() == null || other.ipAddress().isBlank() ? "127.0.0.1" : other.ipAddress().trim();
            boolean sameHost = otherHost.equalsIgnoreCase(host) || isLoopbackHost(otherHost) && isLoopbackHost(host);
            if (!sameHost) continue;
            java.util.Set<Integer> theirs = new java.util.HashSet<>();
            theirs.add(other.port());
            if (other.bridgeApiPort() != null) theirs.add(other.bridgeApiPort());
            if (other.dashPort() != null) theirs.add(other.dashPort());
            if (theirs.contains(gamePort)) {
                return "Port " + gamePort + " is already used by \"" + other.name() + "\". Pick another game port so both servers can run.";
            }
            if (bridgePort != null && theirs.contains(bridgePort)) {
                return "Bridge port " + bridgePort + " is already used by \"" + other.name() + "\". Each server needs its own bridge port.";
            }
            if (panelPort != null && !panelPort.equals(bridgePort) && theirs.contains(panelPort)) {
                return "Panel port " + panelPort + " is already used by \"" + other.name() + "\".";
            }
        }
        if (bridgePort != null && bridgePort == gamePort) {
            return "The game port and the bridge port must be different.";
        }
        return null;
    }

    /** Downloads the newest Temurin JDK of a major version (SHA-256 verified) into ~/.jdks and returns its java binary. */
    private String installTemurin(int major) throws Exception {
        return installTemurin(major, false);
    }

    private synchronized String installTemurin(int major, boolean compiler) throws Exception {
        if (major != 8 && major != 17 && major != 21 && (major < 25 || major > 99)) throw new IllegalArgumentException("Only Java 8, 17, 21, 25 and newer can be installed here.");
        String existing = compiler ? HostCheck.findJdk(major) : HostCheck.findJava(major);
        if (existing != null && !existing.startsWith("java on")) return existing;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) throw new IllegalStateException("On Windows, install Temurin " + major + " from adoptium.net.");
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String apiArch = arch.contains("aarch64") || arch.contains("arm64") ? "aarch64" : "x64";
        // Alpine (the NeoDash Docker image) uses musl: the normal Linux build does not start there.
        String apiOs = os.contains("mac") ? "mac" : Files.exists(Path.of("/etc/alpine-release")) ? "alpine-linux" : "linux";
        ServerInstallHandler installer = new ServerInstallHandler();
        JsonObject asset = installer.fetchJsonElement("https://api.adoptium.net/v3/assets/latest/" + major + "/hotspot?architecture=" + apiArch
                + "&image_type=jdk&os=" + apiOs + "&vendor=eclipse").getAsJsonArray().get(0).getAsJsonObject();
        JsonObject pkg = asset.getAsJsonObject("binary").getAsJsonObject("package");
        Path jdks = Path.of(System.getProperty("user.home"), ".jdks");
        Files.createDirectories(jdks);
        Path archive = jdks.resolve("temurin-" + major + "-download.tar.gz");
        Path unpack = Files.createTempDirectory(jdks, ".unpack-");
        try {
            installer.downloadBinary(pkg.get("link").getAsString(), archive, Map.of("Accept", "application/octet-stream"), pkg.get("checksum").getAsString());
            Process tar = new ProcessBuilder("tar", "xzf", archive.toString(), "-C", unpack.toString()).redirectErrorStream(true).start();
            if (!tar.waitFor(5, java.util.concurrent.TimeUnit.MINUTES) || tar.exitValue() != 0) throw new IOException("Unpacking Java failed.");
            Path inner;
            try (var dirs = Files.list(unpack)) {
                inner = dirs.filter(Files::isDirectory).findFirst().orElseThrow(() -> new IOException("The Java archive was empty."));
            }
            String release = asset.has("release_name") ? asset.get("release_name").getAsString().replaceFirst("^jdk-?", "") : major + ".0";
            Path target = jdks.resolve("temurin-" + release);
            if (!Files.exists(target)) Files.move(inner, target);
            Path javaBin = apiOs.equals("mac") ? target.resolve("Contents/Home/bin/java") : target.resolve("bin").resolve("java");
            if (!Files.isRegularFile(javaBin)) throw new IOException("The Java archive did not contain bin/java.");
            return javaBin.toString();
        } finally {
            Files.deleteIfExists(archive);
            try (var walk = Files.walk(unpack)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (IOException ignored) {
            }
        }
    }

    /** BuildTools SHA-256 the admin trusted (setting), or the JVM property / environment variable for scripted setups. */
    private String pinnedBuildToolsSha256() {
        String stored = databaseManager == null ? "" : databaseManager.getGlobalSetting("buildtools_sha256", "");
        return firstNonBlank(stored, System.getProperty("neodash.buildToolsSha256"), System.getenv("NEODASH_BUILDTOOLS_SHA256"));
    }

    // ===================================================================================================
    // Fleet tools: panel updates, Minecraft upgrades, Java per server, reachability, watchdog + crash fixes
    // ===================================================================================================

    /** Background jobs (panel update, Minecraft upgrade, crash fix): log lines + state per server. */
    private final Map<Long, List<String>> fleetJobLog = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Long, String[]> fleetJobState = new java.util.concurrent.ConcurrentHashMap<>();

    /** Server type in upper case (PAPER, FABRIC, NEOFORGE, ...) from the install marker, the files, then the name. */
    private String serverKind(ServerContext ctx) {
        java.util.Properties marker = installMarker(ctx.rootPath());
        String stored = marker.getProperty("type", "").trim().toUpperCase(Locale.ROOT);
        if (!stored.isBlank()) return stored;
        String detected = new ScanServersHandler().detectServerType(ctx.rootPath());
        if (detected != null && !"Unknown".equalsIgnoreCase(detected)) return detected.toUpperCase(Locale.ROOT);
        return inferMaintenanceServerType(ctx.server(), ctx.rootPath());
    }

    /** Minecraft version from the install marker, server files, or the latest log. */
    private String serverMinecraftVersion(ServerContext ctx) {
        java.util.Properties marker = installMarker(ctx.rootPath());
        String stored = marker.getProperty("minecraft", "").trim();
        if (!stored.isBlank()) return stored;
        String detected = new ScanServersHandler().detectMinecraftVersion(ctx.rootPath());
        if (detected != null && !detected.isBlank()) return detected;
        Path neo = ctx.rootPath().resolve("libraries/net/neoforged/neoforge");
        if (Files.isDirectory(neo)) {
            try (var dirs = Files.list(neo)) {
                Optional<String> v = dirs.map(d -> d.getFileName().toString()).max((a, b) -> ManualUpdate.compare(a, b));
                if (v.isPresent()) {
                    String[] p = v.get().split("[.-]");
                    if (p.length >= 3) return p[0].matches("2[0-5]") ? "1." + p[0] + ("0".equals(p[1]) ? "" : "." + p[1])
                            : p[0] + "." + p[1] + ("0".equals(p[2]) ? "" : "." + p[2]);
                }
            } catch (IOException ignored) {
            }
        }
        return inferMaintenanceMinecraftVersion(ctx);
    }

    private java.util.Properties installMarker(Path root) {
        java.util.Properties p = new java.util.Properties();
        Path file = root.resolve(".neodash").resolve("install.properties");
        if (Files.isRegularFile(file)) {
            try (var in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(in);
            } catch (IOException ignored) {
            }
        }
        return p;
    }

    private void writeInstallMarker(Path root, String type, String minecraft) {
        try {
            Path dir = root.resolve(".neodash");
            Files.createDirectories(dir);
            java.util.Properties p = installMarker(root);
            p.setProperty("type", type.toUpperCase(Locale.ROOT));
            p.setProperty("minecraft", minecraft);
            p.setProperty("updated", String.valueOf(System.currentTimeMillis()));
            try (var out = Files.newBufferedWriter(dir.resolve("install.properties"), StandardCharsets.UTF_8)) {
                p.store(out, "NeoDash install marker");
            }
        } catch (IOException ex) {
            logger.fine("Could not write install marker: " + ex.getMessage());
        }
    }

    private String loaderFor(String kind) {
        return switch (kind) {
            case "FABRIC" -> "fabric";
            case "QUILT" -> "quilt";
            case "NEOFORGE" -> "neoforge";
            case "FORGE" -> "forge";
            case "PURPUR" -> "purpur";
            case "SPIGOT" -> "spigot";
            case "BUKKIT" -> "bukkit";
            case "PAPER" -> "paper";
            default -> "vanilla";
        };
    }

    private String bridgePackageFor(String kind) {
        return switch (kind) {
            case "FABRIC", "QUILT" -> "FabricDash";
            case "NEOFORGE" -> "ForgeDash";
            case "VANILLA", "FORGE" -> "";
            default -> "Dash";
        };
    }

    private boolean isServerProcessAlive(DatabaseManager.ServerRecord server) {
        return isLocalServerProcessRunning(server) || findServerPidByDirectory(server).isPresent();
    }

    /** "minecraft:stop" only exists on Bukkit-family servers; vanilla, Fabric, Quilt and NeoForge only know "stop". */
    private String localStopCommand(long serverId) {
        return resolveServerContext(serverId).map(c -> dash.process.ScreenRunner.stopCommandFor(c.rootPath())).orElse("stop");
    }

    /**
     * FabricDash reads config/fabricdash/config.yml. Older NeoDash builds wrote config/FabricDash/, which Linux treats as
     * another folder, so the mod listened on its default port with a random secret. Puts NeoDash's port and secret where
     * the mod reads them; other settings stay as they are.
     */
    private boolean syncFabricDashBridgeConfig(Path root, DatabaseManager.ServerRecord server) throws IOException {
        Integer port = server.bridgeApiPort();
        String secret = server.bridgeSecret();
        if (port == null || port <= 0 || secret == null || secret.isBlank()) return false;
        Path cfg = root.resolve("config").resolve("fabricdash").resolve("config.yml");
        List<String> lines = Files.isRegularFile(cfg) ? new ArrayList<>(Files.readAllLines(cfg, StandardCharsets.UTF_8)) : new ArrayList<>();
        String quoted = "\"" + secret.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        boolean portSet = false, inBridge = false, bridgeSeen = false, secretSet = false;
        List<String> out = new ArrayList<>();
        for (String line : lines) {
            boolean topLevel = !line.isBlank() && !Character.isWhitespace(line.charAt(0));
            if (topLevel) {
                if (inBridge && !secretSet) {
                    out.add("  secret: " + quoted);
                    secretSet = true;
                }
                inBridge = line.startsWith("bridge:");
                bridgeSeen |= inBridge;
            }
            if (topLevel && line.startsWith("port:")) {
                out.add("port: " + port);
                portSet = true;
            } else if (inBridge && line.trim().startsWith("secret:")) {
                out.add("  secret: " + quoted);
                secretSet = true;
            } else if (inBridge && line.trim().startsWith("enabled:")) {
                out.add("  enabled: true");
            } else {
                out.add(line);
            }
        }
        if (inBridge && !secretSet) out.add("  secret: " + quoted);
        if (!portSet) out.add(0, "port: " + port);
        if (!bridgeSeen) {
            out.add("bridge:");
            out.add("  enabled: true");
            out.add("  secret: " + quoted);
        }
        if (out.equals(lines)) return false;
        Files.createDirectories(cfg.getParent());
        Files.write(cfg, out, StandardCharsets.UTF_8);
        return true;
    }

    /** Stops the server (marked as intended for the watchdog) and waits until the process is gone. */
    private boolean stopServerAndWait(ServerContext ctx, String clientIp, List<String> log, int seconds) {
        if (!isServerProcessAlive(ctx.server())) return true;
        watchdogExpectStop(ctx.serverId(), seconds * 1000L + 60_000L);
        if (log != null) appendInstallLog(log, "Stopping the server...");
        runServerCommandAction(ctx.serverId(), "stop", "STOP", "stop for maintenance", clientIp);
        for (int i = 1; i <= seconds; i++) {
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (!isServerProcessAlive(ctx.server())) return true;
            if (i == 30 || i == 55) {
                // a stop typed while the server is still starting can get lost
                runServerCommandAction(ctx.serverId(), "stop", "STOP", "stop for maintenance (again)", clientIp);
            } else if (i == seconds - 15) {
                Optional<Long> pid = findServerPidByDirectory(ctx.server());
                if (pid.isPresent()) {
                    if (log != null) appendInstallLog(log, "The server ignores stop; asking the process to shut down...");
                    terminateProcess(pid.get(), ctx.serverId(), clientIp);
                }
            }
        }
        return !isServerProcessAlive(ctx.server());
    }

    private void startServerAsync(ServerContext ctx, String clientIp, String detail) {
        actionExecutor.submit(() -> {
            startLogPumpForServer(ctx.serverId());
            try {
                ensureJmxMonitoringEnabled(ctx.rootPath());
            } catch (Exception ignored) {
            }
            runRunnerAction(ctx.serverId(), ServerProcessRunner::start, "START", detail, clientIp);
        });
    }

    private void runFleetJob(long serverId, String title, String clientIp, FleetJob job) {
        String[] current = fleetJobState.get(serverId);
        if (current != null && "running".equals(current[0])) {
            throw new IllegalStateException("Another job is already running for this server.");
        }
        List<String> log = new CopyOnWriteArrayList<>();
        fleetJobLog.put(serverId, log);
        fleetJobState.put(serverId, new String[]{"running", title, ""});
        actionExecutor.submit(() -> {
            try {
                String result = job.run(log);
                appendInstallLog(log, result);
                fleetJobState.put(serverId, new String[]{"done", title, result});
            } catch (Exception ex) {
                String msg = rootMessage(ex);
                appendInstallLog(log, "ERROR: " + msg);
                fleetJobState.put(serverId, new String[]{"failed", title, msg});
                logger.warning("[FleetJob] " + title + " failed for server " + serverId + ": " + msg);
            }
        });
    }

    @FunctionalInterface
    private interface FleetJob {
        String run(List<String> log) throws Exception;
    }

    // ---------------------------------------------------------------- Java per server

    /** Path of the java binary for a choice: auto (by Minecraft version), 17/21/25 (installed if missing) or a path. */
    private String resolveJavaChoice(ServerContext ctx, String choice) throws Exception {
        String c = trimToEmpty(choice);
        if (c.isBlank() || "auto".equalsIgnoreCase(c)) {
            ServerInstallHandler installer = new ServerInstallHandler();
            int major = installer.resolvePreferredJavaMajor(serverMinecraftVersion(ctx));
            String found = HostCheck.findJava(major);
            return found == null ? installTemurin(major) : found;
        }
        if (c.matches("17|21|25")) {
            int major = Integer.parseInt(c);
            String found = HostCheck.findJava(major);
            return found == null ? installTemurin(major) : found;
        }
        Path path = Path.of(c);
        if (!Files.isRegularFile(path) || !Files.isExecutable(path)) {
            throw new IOException("No executable java binary at " + c + ".");
        }
        return path.toString();
    }

    /** Points the server's start script (or start command) at another java binary. Returns a short description. */
    private String applyServerJava(ServerContext ctx, String choice, List<String> log) throws Exception {
        String binary = resolveJavaChoice(ctx, choice);
        String startCommand = trimToEmpty(ctx.server().startCommand());
        String scriptName = startCommand.startsWith("./") ? startCommand.substring(2).split("\\s+")[0] : "";
        Path script = scriptName.isBlank() ? null : ctx.rootPath().resolve(scriptName).normalize();
        String quoted = binary.contains(" ") ? "\"" + binary + "\"" : binary;
        Pattern javaCall = Pattern.compile("^(\\s*(?:exec\\s+)?)(\"[^\"]*java\"|[^\\s\"]*java)(\\s+)");
        if (script != null && script.startsWith(ctx.rootPath()) && Files.isRegularFile(script)) {
            List<String> lines = new ArrayList<>(Files.readAllLines(script, StandardCharsets.UTF_8));
            Path backupDir = ctx.rootPath().resolve(".neodash");
            Files.createDirectories(backupDir);
            Files.copy(script, backupDir.resolve(scriptName + ".bak"), StandardCopyOption.REPLACE_EXISTING);
            int changed = 0;
            boolean runsRunSh = false;
            List<String> out = new ArrayList<>();
            for (String line : lines) {
                String t = line.trim();
                if (t.startsWith("export PATH=\"") && t.contains("/bin:$PATH")) continue;
                if (t.startsWith("export JAVA_HOME=\"")) continue;
                if (t.contains("./run.sh")) runsRunSh = true;
                Matcher m = javaCall.matcher(line);
                if (m.find()) {
                    line = m.group(1) + quoted + m.group(3) + line.substring(m.end());
                    changed++;
                }
                out.add(line);
            }
            if (runsRunSh && binary.contains("/")) {
                Path bin = Path.of(binary).getParent();
                int at = 0;
                for (int i = 0; i < out.size(); i++) {
                    if (out.get(i).trim().startsWith("cd ")) at = i + 1;
                }
                out.add(at, "export JAVA_HOME=\"" + bin.getParent() + "\"");
                out.add(at, "export PATH=\"" + bin + ":$PATH\"");
                changed++;
            }
            if (changed == 0) {
                throw new IOException(scriptName + " has no java call NeoDash can change. Edit the script by hand or start the server with java directly.");
            }
            Files.write(script, out, StandardCharsets.UTF_8);
        } else {
            Matcher m = javaCall.matcher(startCommand);
            if (!m.find()) {
                throw new IOException("The start command does not call java directly, so NeoDash cannot switch Java for it.");
            }
            String next = m.group(1) + quoted + m.group(3) + startCommand.substring(m.end());
            DatabaseManager.ServerRecord s = ctx.server();
            databaseManager.updateServer(s.id(), s.name(), s.pathToDir(), s.runnerType(), next, s.port(), s.dashPort(),
                    s.bridgeApiPort() == null ? 8081 : s.bridgeApiPort(), s.bridgeSecret(), s.ipAddress(), s.usePluginInterface());
        }
        databaseManager.setGlobalSetting("server_java_" + ctx.serverId(), trimToEmpty(choice).isBlank() ? "auto" : trimToEmpty(choice));
        String msg = "The server now starts with " + binary + ".";
        if (log != null) appendInstallLog(log, msg);
        return msg;
    }

    // ---------------------------------------------------------------- panel (bridge) updates

    /** Bridge jars of a server: plugins/*dash*.jar or mods/fabricdash*.jar / forgedash*.jar. */
    private List<Path> installedBridgeJars(Path root, String pkg) {
        String folder = "Dash".equals(pkg) ? "plugins" : "mods";
        String key = pkg.toLowerCase(Locale.ROOT);
        List<Path> out = new ArrayList<>();
        try (var files = Files.list(root.resolve(folder))) {
            files.filter(Files::isRegularFile).forEach(f -> {
                String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!n.endsWith(".jar")) return;
                boolean match = "dash".equals(key) ? (n.startsWith("dash") && !n.contains("fabricdash") && !n.contains("forgedash")) : n.startsWith(key);
                if (match) out.add(f);
            });
        } catch (IOException ignored) {
        }
        return out;
    }

    /** Replaces the server's web panel with the newest matching build; old jars go to .neodash/bridge-backup. */
    private String updateBridge(ServerContext ctx, String mcVersionOverride, List<String> log, String clientIp, boolean restart) throws Exception {
        String kind = serverKind(ctx);
        String pkg = bridgePackageFor(kind);
        if (pkg.isEmpty()) throw new IOException("Vanilla servers have no web panel.");
        String mc = mcVersionOverride == null || mcVersionOverride.isBlank() ? serverMinecraftVersion(ctx) : mcVersionOverride;
        if (!"Dash".equals(pkg) && mc.isBlank()) throw new IOException("The Minecraft version of this server is unknown.");
        Path root = ctx.rootPath();
        Path folder = root.resolve("Dash".equals(pkg) ? "plugins" : "mods");
        Files.createDirectories(folder);
        Path backup = root.resolve(".neodash").resolve("bridge-backup");
        List<Path> old = installedBridgeJars(root, pkg);
        Files.createDirectories(root.resolve(".neodash"));
        Path staging = Files.createTempDirectory(root.resolve(".neodash"), "bridge-");
        try {
            ServerInstallHandler installer = new ServerInstallHandler();
            Path target = staging.resolve(pkg + ".jar");
            appendInstallLog(log, "Fetching " + pkg + (mc.isBlank() ? "" : " for Minecraft " + mc) + "...");
            switch (pkg) {
                case "FabricDash" -> installer.installLatestFabricDashPlugin(staging, mc, log);
                case "ForgeDash" -> installer.installLatestForgeDashPlugin(staging, mc, log);
                default -> installer.installLatestDashPlugin(staging, log);
            }
            if (!Files.isRegularFile(target)) throw new IOException("No " + pkg + " build was found for Minecraft " + mc + ".");
            if (!old.isEmpty()) {
                if (Files.isDirectory(backup)) {
                    try (var walk = Files.list(backup)) {
                        walk.forEach(f -> f.toFile().delete());
                    }
                }
                Files.createDirectories(backup);
                for (Path jar : old) {
                    Files.move(jar, backup.resolve(jar.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Files.move(target, folder.resolve(pkg + ".jar"), StandardCopyOption.REPLACE_EXISTING);
            if ("FabricDash".equals(pkg)) installer.ensureFabricApi(folder, mc, log);
            if ("FabricDash".equals(pkg) && syncFabricDashBridgeConfig(root, ctx.server())) {
                appendInstallLog(log, "Bridge settings written to config/fabricdash/config.yml.");
            }
            if (log != null) {
                for (int i = 0; i < log.size(); i++) {
                    log.set(i, log.get(i).replaceFirst("^Step 8: ", "")); // installer numbering does not fit here
                }
            }
        } finally {
            try (var walk = Files.walk(staging)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (IOException ignored) {
            }
        }
        WebActionLogger.log("BRIDGE_UPDATE", "serverId=" + ctx.serverId() + " package=" + pkg + " mc=" + mc + " from " + clientIp);
        if (restart && isServerProcessAlive(ctx.server())) {
            appendInstallLog(log, "Restarting the server to load the new panel...");
            watchdogExpectStop(ctx.serverId(), 180_000L);
            runServerCommandAction(ctx.serverId(), "restart", "RESTART", "restart after panel update", clientIp);
        }
        return pkg + " is up to date" + (old.isEmpty() ? " (it was not installed before)." : ". The previous jar is kept for a rollback.");
    }

    private String rollbackBridge(ServerContext ctx, String clientIp, boolean restart) throws IOException {
        String pkg = bridgePackageFor(serverKind(ctx));
        Path backup = ctx.rootPath().resolve(".neodash").resolve("bridge-backup");
        List<Path> saved = new ArrayList<>();
        if (Files.isDirectory(backup)) {
            try (var files = Files.list(backup)) {
                files.filter(f -> f.getFileName().toString().endsWith(".jar")).forEach(saved::add);
            }
        }
        if (saved.isEmpty()) throw new IOException("There is no previous panel version to go back to.");
        Path folder = ctx.rootPath().resolve("Dash".equals(pkg) ? "plugins" : "mods");
        for (Path jar : installedBridgeJars(ctx.rootPath(), pkg)) Files.deleteIfExists(jar);
        for (Path jar : saved) Files.move(jar, folder.resolve(jar.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        WebActionLogger.log("BRIDGE_ROLLBACK", "serverId=" + ctx.serverId() + " from " + clientIp);
        if (restart && isServerProcessAlive(ctx.server())) {
            watchdogExpectStop(ctx.serverId(), 180_000L);
            runServerCommandAction(ctx.serverId(), "restart", "RESTART", "restart after panel rollback", clientIp);
        }
        return "The previous " + pkg + " version is back.";
    }

    // ---------------------------------------------------------------- reachability

    private JsonObject reachability(ServerContext ctx) {
        JsonObject out = new JsonObject();
        ScanServersPage.ScannedServer probe = new ScanServersHandler().probeMinecraftServer(ctx.rootPath());
        int port = probe != null ? probe.port() : ctx.server().port();
        out.addProperty("port", port);
        boolean local = isTcpPortReachable("127.0.0.1", port, 1500);
        out.addProperty("localListening", local);
        ServerInstallHandler installer = new ServerInstallHandler();
        try {
            String ip = installer.fetchText("https://api.ipify.org", Map.of()).trim();
            if (!ip.matches("[0-9a-fA-F:.]{3,45}")) throw new IllegalStateException("unexpected answer");
            out.addProperty("publicIp", ip);
            JsonObject status = installer.fetchJsonObject("https://api.mcsrvstat.us/3/" + encodeForQuery(ip + ":" + port), Map.of("User-Agent", "NeoDash"));
            boolean online = status.has("online") && status.get("online").getAsBoolean();
            out.addProperty("internet", online);
            if (online && status.has("players") && status.getAsJsonObject("players").has("online")) {
                out.addProperty("players", status.getAsJsonObject("players").get("online").getAsInt());
            }
        } catch (RuntimeException ex) {
            out.addProperty("internetError", rootMessage(ex));
        }
        return out;
    }

    // ---------------------------------------------------------------- Minecraft upgrades

    /** What an upgrade to {@code target} would do, without changing anything. */
    private JsonObject upgradePlan(ServerContext ctx, String target) {
        JsonObject out = new JsonObject();
        String kind = serverKind(ctx);
        String current = serverMinecraftVersion(ctx);
        out.addProperty("type", kind);
        out.addProperty("current", current);
        out.addProperty("target", target);
        ServerInstallHandler installer = new ServerInstallHandler();
        int java = installer.resolvePreferredJavaMajor(target);
        out.addProperty("javaMajor", java);
        out.addProperty("javaFound", HostCheck.findJava(java) != null);
        String pkg = bridgePackageFor(kind);
        out.addProperty("bridgePackage", pkg);
        out.addProperty("bridgeSource", pkg.isEmpty() ? "" : bridgeSource(kind, target));
        out.addProperty("downgrade", !current.isBlank() && ManualUpdate.compare(target, current) < 0);
        String loader = loaderFor(kind);
        boolean mods = List.of("FABRIC", "QUILT", "NEOFORGE", "FORGE").contains(kind);
        out.addProperty("addonsFolder", mods ? "mods" : "plugins");
        JsonArray addons = new JsonArray();
        Path folder = ctx.rootPath().resolve(mods ? "mods" : "plugins");
        if (Files.isDirectory(folder) && !"VANILLA".equals(kind)) {
            List<Path> jars = new ArrayList<>();
            try (var files = Files.list(folder)) {
                files.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).sorted().limit(80).forEach(jars::add);
            } catch (IOException ignored) {
            }
            String panel = pkg.toLowerCase(Locale.ROOT);
            for (Path jar : jars) {
                String n = jar.getFileName().toString();
                String lower = n.toLowerCase(Locale.ROOT);
                JsonObject row = new JsonObject();
                row.addProperty("file", n);
                if (!panel.isEmpty() && (lower.startsWith(panel) || ("dash".equals(panel) && lower.startsWith("dash")))) {
                    row.addProperty("action", "panel");
                    row.addProperty("detail", "Replaced by the " + pkg + " build for " + target + ".");
                    addons.add(row);
                    continue;
                }
                StoredModUpdate u = scanMaintenanceJarUpdate(jar, loader, target, System.currentTimeMillis());
                row.addProperty("name", u.projectTitle().isBlank() ? n : u.projectTitle());
                if (!u.latestVersionId().isBlank() && !u.downloadUrl().isBlank()) {
                    boolean same = u.latestVersionId().equals(u.currentVersionId());
                    row.addProperty("action", same ? "keep" : "update");
                    row.addProperty("detail", same ? "Already compatible with " + target + "." : "Update to " + u.latestVersion() + ".");
                    row.addProperty("url", u.downloadUrl());
                    row.addProperty("fileName", u.downloadFileName());
                    row.addProperty("sha512", u.sha512());
                    row.addProperty("sha1", u.sha1());
                } else if (!u.projectId().isBlank()) {
                    // Known on Modrinth, but nothing for the target version: mods would crash the server, plugins often still work.
                    row.addProperty("action", mods ? "disable" : "keep-risky");
                    row.addProperty("detail", mods ? "No version for " + target + " yet; it is disabled (moved to mods/.disabled) so the server can start."
                            : "No version for " + target + " on Modrinth; it stays installed but may not load.");
                } else {
                    row.addProperty("action", "unknown");
                    row.addProperty("detail", "Not on Modrinth, so NeoDash cannot check it. It stays installed.");
                }
                addons.add(row);
            }
        }
        out.add("addons", addons);
        return out;
    }

    /** Runs the upgrade: backup, stop, new server files, Java, panel, add-ons, start. */
    private String upgradeServer(ServerContext ctx, String target, boolean updateAddons, List<String> log, String clientIp) throws Exception {
        String kind = serverKind(ctx);
        if ("FORGE".equals(kind)) throw new IOException("Classic Forge servers cannot be upgraded automatically.");
        String from = serverMinecraftVersion(ctx);
        appendInstallLog(log, "Step 1: Checking add-ons for Minecraft " + target + "...");
        JsonObject plan = upgradePlan(ctx, target);
        boolean wasRunning = isServerProcessAlive(ctx.server());
        if (wasRunning && !stopServerAndWait(ctx, clientIp, log, 90)) {
            throw new IOException("The server did not stop within 90 seconds. Nothing was changed.");
        }
        appendInstallLog(log, "Step 2: Creating a full backup first...");
        Path backup = createMaintenanceBackup(ctx, "all", "upgrade-" + target);
        appendInstallLog(log, "Backup ready: " + backup.getFileName());
        databaseManager.setGlobalSetting("upgrade_backup_" + ctx.serverId(), backup.toString());
        databaseManager.setGlobalSetting("upgrade_java_" + ctx.serverId(), databaseManager.getGlobalSetting("server_java_" + ctx.serverId(), "auto"));
        try {
            upgradeFiles(ctx, kind, target, plan, updateAddons, log, clientIp);
        } catch (Exception ex) {
            appendInstallLog(log, "The upgrade failed (" + rootMessage(ex) + "). Restoring the backup...");
            try {
                rollbackToBackup(ctx, backup, log);
                appendInstallLog(log, "The server is back on " + (from.isBlank() ? "the old version" : from) + ".");
            } catch (Exception restoreError) {
                appendInstallLog(log, "Restoring failed: " + rootMessage(restoreError) + ". The backup is " + backup);
            }
            if (wasRunning) startServerAsync(ctx, clientIp, "start after failed upgrade");
            throw new IOException("The upgrade failed and was rolled back: " + rootMessage(ex));
        }
        WebActionLogger.log("SERVER_UPGRADE", "serverId=" + ctx.serverId() + " " + kind + " " + from + " -> " + target + " from " + clientIp);
        if (wasRunning) {
            appendInstallLog(log, "Step 7: Starting the server...");
            startServerAsync(ctx, clientIp, "start after upgrade");
        }
        return "Upgraded from " + (from.isBlank() ? "the old version" : from) + " to " + target + ". The backup " + backup.getFileName() + " can undo it.";
    }

    /** Steps 3-6 of an upgrade; a failure here is rolled back by the caller. */
    private void upgradeFiles(ServerContext ctx, String kind, String target, JsonObject plan, boolean updateAddons, List<String> log, String clientIp) throws Exception {
        ServerInstallHandler installer = new ServerInstallHandler();
        String java = resolveJavaChoice(ctx, String.valueOf(installer.resolvePreferredJavaMajor(target)));
        Path root = ctx.rootPath();
        appendInstallLog(log, "Step 3: Downloading " + kind.charAt(0) + kind.substring(1).toLowerCase(Locale.ROOT) + " " + target + "...");
        Path jvmArgs = root.resolve("user_jvm_args.txt");
        String savedJvmArgs = Files.isRegularFile(jvmArgs) ? Files.readString(jvmArgs, StandardCharsets.UTF_8) : null;
        Path newJar = root.resolve(".neodash").resolve("server-upgrade.jar");
        Files.deleteIfExists(newJar);
        installer.installBaseServerBinary(kind, target, root, newJar, log, java);
        if (Files.isRegularFile(newJar)) {
            Files.move(newJar, root.resolve("server.jar"), StandardCopyOption.REPLACE_EXISTING);
        }
        if (savedJvmArgs != null) Files.writeString(jvmArgs, savedJvmArgs, StandardCharsets.UTF_8);
        appendInstallLog(log, "Step 4: Pointing the server at Java " + installer.resolvePreferredJavaMajor(target) + "...");
        writeInstallMarker(root, kind, target);
        try {
            applyServerJava(ctx, "auto", log); // auto follows the new version (and later upgrades)
        } catch (IOException ex) {
            appendInstallLog(log, "Java was not switched automatically: " + ex.getMessage());
        }
        if (!bridgePackageFor(kind).isEmpty() && ctx.server().usePluginInterface()) {
            appendInstallLog(log, "Step 5: Updating the web panel...");
            try {
                updateBridge(ctx, target, log, clientIp, false);
            } catch (Exception ex) {
                appendInstallLog(log, "Panel update skipped: " + rootMessage(ex));
            }
        }
        if (updateAddons) {
            appendInstallLog(log, "Step 6: Updating " + plan.get("addonsFolder").getAsString() + "...");
            Path folder = root.resolve(plan.get("addonsFolder").getAsString());
            Path disabled = folder.resolve(".disabled");
            int updated = 0, off = 0;
            for (JsonElement el : plan.getAsJsonArray("addons")) {
                JsonObject a = el.getAsJsonObject();
                String action = a.get("action").getAsString();
                Path jar = folder.resolve(a.get("file").getAsString());
                if ("update".equals(action) && Files.isRegularFile(jar)) {
                    Path next = folder.resolve(safeMaintenanceFileName(a.get("fileName").getAsString(), "addon.jar"));
                    installer.downloadBinary(a.get("url").getAsString(), next, Map.of("Accept", "application/octet-stream"), null,
                            a.get("sha512").getAsString(), a.get("sha1").getAsString());
                    if (!next.equals(jar)) Files.deleteIfExists(jar);
                    updated++;
                } else if ("disable".equals(action) && Files.isRegularFile(jar)) {
                    Files.createDirectories(disabled);
                    Files.move(jar, disabled.resolve(jar.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                    off++;
                }
            }
            appendInstallLog(log, updated + " updated, " + off + " disabled.");
        }
    }

    /** Restores the backup taken right before the last upgrade. */
    private String restoreUpgradeBackup(ServerContext ctx, List<String> log, String clientIp) throws Exception {
        String stored = databaseManager.getGlobalSetting("upgrade_backup_" + ctx.serverId(), "");
        Path backup = stored.isBlank() ? null : Path.of(stored);
        if (backup == null || !Files.isRegularFile(backup)) throw new IOException("No upgrade backup was found for this server.");
        boolean wasRunning = isServerProcessAlive(ctx.server());
        if (wasRunning && !stopServerAndWait(ctx, clientIp, log, 90)) throw new IOException("The server did not stop.");
        int restored = rollbackToBackup(ctx, backup, log);
        WebActionLogger.log("SERVER_UPGRADE_UNDO", "serverId=" + ctx.serverId() + " restored=" + restored + " from " + clientIp);
        if (wasRunning) startServerAsync(ctx, clientIp, "start after undoing upgrade");
        return "Restored " + restored + " files from before the upgrade.";
    }

    /** Puts the backup of an upgrade back exactly: jars and converted worlds from after it go to .neodash/undo-removed. */
    private int rollbackToBackup(ServerContext ctx, Path backup, List<String> log) throws Exception {
        appendInstallLog(log, "Restoring " + backup.getFileName() + "...");
        java.util.Set<String> inBackup = new java.util.HashSet<>();
        try (ZipFile zip = new ZipFile(backup.toFile())) {
            zip.stream().forEach(e -> inBackup.add(e.getName()));
        }
        int putAside = 0;
        for (String folder : List.of("mods", "plugins")) {
            Path dir = ctx.rootPath().resolve(folder);
            if (!Files.isDirectory(dir)) continue;
            try (var files = Files.list(dir)) {
                for (Path jar : files.filter(f -> f.getFileName().toString().endsWith(".jar") && Files.isRegularFile(f)).toList()) {
                    if (inBackup.contains(folder + "/" + jar.getFileName())) continue;
                    Path aside = ctx.rootPath().resolve(".neodash").resolve("undo-removed").resolve(folder);
                    Files.createDirectories(aside);
                    Files.move(jar, aside.resolve(jar.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                    putAside++;
                }
            }
        }
        // Worlds were converted by the new version and cannot be loaded by the old one: the backup brings the old ones back.
        try (var dirs = Files.list(ctx.rootPath())) {
            for (Path dir : dirs.filter(d -> Files.isRegularFile(d.resolve("level.dat"))).toList()) {
                Path aside = ctx.rootPath().resolve(".neodash").resolve("undo-removed").resolve(dir.getFileName().toString() + "-" + System.currentTimeMillis());
                Files.createDirectories(aside.getParent());
                Files.move(dir, aside);
                putAside++;
            }
        }
        if (putAside > 0) appendInstallLog(log, putAside + " items from after the upgrade (new jars, converted worlds) were moved to .neodash/undo-removed.");
        int restored = restoreMaintenanceBackup(ctx.rootPath(), backup);
        for (String folder : List.of("mods", "plugins")) {
            Path disabled = ctx.rootPath().resolve(folder).resolve(".disabled");
            for (String name : inBackup) {
                if (name.startsWith(folder + "/") && name.indexOf('/', folder.length() + 1) < 0) {
                    Files.deleteIfExists(disabled.resolve(name.substring(folder.length() + 1)));
                }
            }
        }
        if (!inBackup.contains(".neodash/install.properties")) Files.deleteIfExists(ctx.rootPath().resolve(".neodash").resolve("install.properties"));
        databaseManager.setGlobalSetting("server_java_" + ctx.serverId(), databaseManager.getGlobalSetting("upgrade_java_" + ctx.serverId(), "auto"));
        return restored;
    }

    // ---------------------------------------------------------------- watchdog + crash doctor

    /** A repair NeoDash can make; it is only applied after a person confirmed it. */
    public record CrashFix(String kind, String title, String explanation, List<String> steps, Map<String, String> data) {
    }

    public record CrashReport(long at, boolean startup, String summary, String excerpt, CrashFix fix, String autoAction) {
    }

    private static final class WatchState {
        volatile boolean running;
        volatile long startedAt;
        volatile long expectStopUntil;
        final java.util.Deque<Long> crashes = new java.util.ArrayDeque<>();
        volatile CrashReport report;
    }

    private final Map<Long, WatchState> watchdog = new java.util.concurrent.ConcurrentHashMap<>();

    private WatchState watch(long serverId) {
        return watchdog.computeIfAbsent(serverId, id -> new WatchState());
    }

    void watchdogMarkStarted(long serverId) {
        WatchState ws = watch(serverId);
        ws.startedAt = System.currentTimeMillis();
        ws.expectStopUntil = 0; // a new start ends the window of an earlier, intended stop
        if (ws.report != null && "restarted".equals(ws.report.autoAction())) return; // keep the notice of an automatic restart
        ws.report = null;
        dash.web.CrashBoard.clear(serverId);
    }

    void watchdogExpectStop(long serverId, long forMillis) {
        watch(serverId).expectStopUntil = System.currentTimeMillis() + forMillis;
    }

    boolean watchdogEnabled(long serverId) {
        return databaseManager == null || !"off".equals(databaseManager.getGlobalSetting("watchdog_" + serverId, "on"));
    }

    public CrashReport crashReport(long serverId) {
        WatchState ws = watchdog.get(serverId);
        return ws == null ? null : ws.report;
    }

    private void watchdogTick() {
        if (databaseManager == null) return;
        long now = System.currentTimeMillis();
        for (DatabaseManager.ServerRecord server : databaseManager.listServers()) {
            try {
                if (!"SCREEN".equalsIgnoreCase(trimToEmpty(server.runnerType()))) continue;
                WatchState ws = watch(server.id());
                boolean alive = isServerProcessAlive(server);
                if (alive && ws.startedAt > 0 && now - ws.startedAt > 20_000L && now - ws.startedAt < 600_000L) {
                    Optional<ServerContext> starting = resolveServerContext(server.id());
                    if (starting.isPresent() && startupHung(starting.get().rootPath())) {
                        // e.g. Fabric keeps the JVM alive after "An exception occurred when launching the server!"
                        ServerContext ctx = starting.get();
                        watchdogExpectStop(server.id(), 30_000L);
                        try {
                            ctx.runner().kill();
                        } catch (Exception ignored) {
                        }
                        Thread.sleep(1500L);
                        findServerPidByDirectory(server).ifPresent(pid -> terminateProcess(pid, server.id(), "watchdog"));
                        ws.running = false;
                        ws.startedAt = 0;
                        ws.expectStopUntil = 0;
                        handleCrash(ctx, true, now, ws);
                        continue;
                    }
                }
                if (alive) {
                    ws.running = true;
                    continue;
                }
                boolean wasRunning = ws.running;
                boolean freshStart = ws.startedAt > 0 && now - ws.startedAt < 240_000L;
                ws.running = false;
                if (!wasRunning && !freshStart) continue;
                if (freshStart && now - ws.startedAt < 8_000L) continue; // give a fresh start a few seconds
                long startedAt = freshStart ? ws.startedAt : 0L;
                ws.startedAt = 0;
                if (now < ws.expectStopUntil) continue;
                Optional<ServerContext> ctxOpt = resolveServerContext(server.id());
                if (ctxOpt.isEmpty()) continue;
                ServerContext ctx = ctxOpt.get();
                if (looksLikeCleanShutdown(ctx.rootPath(), startedAt)) continue; // stopped from the game or the server panel
                handleCrash(ctx, !wasRunning, now, ws);
            } catch (Exception ex) {
                logger.fine("Watchdog check failed for server " + server.id() + ": " + ex.getMessage());
            }
        }
    }

    /** The start failed for good but the JVM did not exit (the screen log is emptied on every start). */
    private boolean startupHung(Path root) {
        Path screenLog = root.resolve("logs").resolve("neodash-screen.log");
        if (!Files.isRegularFile(screenLog)) return false;
        try {
            String text = Files.readString(screenLog, StandardCharsets.UTF_8);
            int fatal = -1;
            for (String marker : List.of("An exception occurred when launching the server!", "Uncaught exception in thread \"main\"",
                    "Failed to start the minecraft server", "Incompatible mods found!", "This crash report has been saved to", "FAILED TO BIND TO PORT")) {
                int at = text.lastIndexOf(marker);
                if (at > fatal) fatal = at;
            }
            if (fatal < 0) return false;
            // only once the log has been quiet for a while, and never if the server got to "Done" afterwards
            return text.indexOf("Done (", fatal) < 0 && System.currentTimeMillis() - screenLog.toFile().lastModified() > 15_000L;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    private boolean looksLikeCleanShutdown(Path root, long startedAt) {
        // A start that fails before Minecraft writes its log leaves the previous run's (clean) log behind.
        if (startedAt > 0 && root.resolve("logs").resolve("latest.log").toFile().lastModified() < startedAt - 2_000L) return false;
        List<String> tail = readNativeConsoleLines(root, 40);
        String text = String.join("\n", tail);
        boolean stopped = text.contains("Stopping server") || text.contains("Stopping the server") || text.contains("All dimensions are saved")
                || text.contains("ThreadedAnvilChunkStorage: All dimensions are saved") || text.contains("Closing Server");
        return stopped && !text.contains("Crashed!") && !text.contains("Exception in server tick loop") && !text.contains("This crash report has been saved");
    }

    private void handleCrash(ServerContext ctx, boolean startup, long now, WatchState ws) {
        CrashReport diagnosis = analyzeCrash(ctx, startup);
        ws.crashes.addLast(now);
        while (!ws.crashes.isEmpty() && now - ws.crashes.peekFirst() > 600_000L) ws.crashes.removeFirst();
        boolean loop = ws.crashes.size() > 3;
        String auto;
        if (diagnosis.fix() != null) {
            auto = "waiting";
        } else if (startup) {
            auto = "startup";
        } else if (!watchdogEnabled(ctx.serverId())) {
            auto = "off";
        } else if (loop) {
            auto = "loop";
        } else {
            auto = "restarted";
        }
        CrashReport report = new CrashReport(now, startup, diagnosis.summary(), diagnosis.excerpt(), diagnosis.fix(), auto);
        ws.report = report;
        dash.web.CrashBoard.set(ctx.serverId(), diagnosis.fix() != null ? "Fix found for server crash" : startup ? "Server failed to start" : "Server crashed", diagnosis.summary());
        String title = diagnosis.fix() != null ? "Fix found for server crash" : startup ? "Server failed to start" : "Server crashed";
        String detail = diagnosis.summary() + switch (auto) {
            case "restarted" -> " The watchdog restarted it.";
            case "loop" -> " It crashed " + ws.crashes.size() + " times in 10 minutes, so the watchdog stopped restarting it.";
            case "waiting" -> " A fix is ready; open the server to review and apply it.";
            case "startup" -> " It stays off until the cause is fixed.";
            default -> "";
        };
        addSmartAlert(new NotificationCenter(databaseManager), ctx.server(), "danger", title, detail, "crash:" + ctx.serverId() + ":" + now);
        appendConsoleLine(ctx.serverId(), "[NeoDash] Watchdog: " + title + ". " + detail);
        WebActionLogger.log("SERVER_CRASH", "serverId=" + ctx.serverId() + " startup=" + startup + " auto=" + auto + " fix=" + (diagnosis.fix() == null ? "-" : diagnosis.fix().kind()));
        if ("restarted".equals(auto)) {
            watchdogMarkStarted(ctx.serverId());
            ws.report = report;
            startServerAsync(ctx, "watchdog", "watchdog restart after crash");
        }
    }

    /** Reads the newest crash report and the log tail and turns them into a plain explanation plus, if possible, a fix. */
    private CrashReport analyzeCrash(ServerContext ctx, boolean startup) {
        Path root = ctx.rootPath();
        StringBuilder text = new StringBuilder();
        Path crashDir = root.resolve("crash-reports");
        if (Files.isDirectory(crashDir)) {
            try (var files = Files.list(crashDir)) {
                Optional<Path> newest = files.filter(f -> f.toString().endsWith(".txt"))
                        .filter(f -> f.toFile().lastModified() > System.currentTimeMillis() - 900_000L)
                        .max(Comparator.comparingLong(f -> f.toFile().lastModified()));
                if (newest.isPresent()) {
                    List<String> lines = Files.readAllLines(newest.get(), StandardCharsets.UTF_8);
                    text.append(String.join("\n", lines.subList(0, Math.min(lines.size(), 400)))).append('\n');
                }
            } catch (IOException ignored) {
            }
        }
        text.append(String.join("\n", readNativeConsoleLines(root, 300))).append('\n');
        Path screenLog = root.resolve("logs").resolve("neodash-screen.log");
        if (Files.isRegularFile(screenLog)) {
            try {
                List<String> lines = Files.readAllLines(screenLog, StandardCharsets.UTF_8);
                text.append(String.join("\n", lines.subList(Math.max(0, lines.size() - 120), lines.size())));
            } catch (IOException ignored) {
            }
        }
        String all = text.toString();
        String kind = serverKind(ctx);
        String loader = loaderFor(kind);
        String mc = serverMinecraftVersion(ctx);
        CrashFix fix = null;
        String summary;
        Matcher m;

        if ((m = Pattern.compile("\\./([\\w.-]+\\.sh): Permission denied").matcher(all)).find()) {
            String script = m.group(1);
            summary = "The start script " + script + " is not executable, so the server cannot start.";
            fix = new CrashFix("chmod", "Make " + script + " executable",
                    "Sets the execute permission on " + script + " (chmod +x). The script itself is not changed.",
                    List.of("chmod +x " + script, "Start the server"), Map.of("file", script));
        } else if (all.contains("You need to agree to the EULA")) {
            summary = "The Minecraft EULA has not been accepted, so the server stops right away.";
            fix = new CrashFix("eula", "Accept the Minecraft EULA",
                    "Sets eula=true in eula.txt. By applying this you accept the Minecraft EULA (aka.ms/MinecraftEULA) for this server.",
                    List.of("Write eula=true to eula.txt", "Start the server"), Map.of());
        } else if ((m = Pattern.compile("class file version (\\d+)").matcher(all)).find() && all.contains("UnsupportedClassVersionError")) {
            int major = Integer.parseInt(m.group(1)) - 44;
            summary = "The server needs Java " + major + " but was started with an older Java.";
            fix = javaFix(major);
        } else if ((m = Pattern.compile("compatibility level JAVA_(\\d+) could not be set").matcher(all)).find()) {
            int major = Integer.parseInt(m.group(1));
            summary = "A mod was built for Java " + major + " but the server runs an older Java.";
            fix = javaFix(major);
        } else if (all.contains("FAILED TO BIND TO PORT") || all.contains("Address already in use")) {
            java.util.Set<Integer> used = new java.util.HashSet<>();
            for (DatabaseManager.ServerRecord s : databaseManager.listServers()) used.add(s.port());
            int port = freePort(25565, used);
            summary = "The game port is already used by another program, so Minecraft cannot open it.";
            fix = new CrashFix("port", "Move the server to port " + port,
                    "Changes server-port in server.properties (and in NeoDash) to the free port " + port + ". Players then join on that port.",
                    List.of("Set server-port=" + port + " in server.properties", "Save the new port in NeoDash", "Start the server"),
                    Map.of("port", String.valueOf(port)));
        } else if (all.contains("java.lang.OutOfMemoryError")) {
            int current = currentHeapMb(root);
            long host = hostMemoryMb();
            int next = Math.max(2048, current > 0 ? current * 3 / 2 / 512 * 512 : 4096);
            if (host > 0) next = (int) Math.min(next, Math.max(2048, (host - 1024) / 512 * 512));
            summary = "The server ran out of memory" + (current > 0 ? " (" + current + " MB)" : "") + ".";
            if (current <= 0 || next > current) {
                fix = new CrashFix("memory", "Give the server " + next + " MB of memory",
                        "Raises the -Xmx limit in the start script" + (Files.isRegularFile(root.resolve("user_jvm_args.txt")) ? " (user_jvm_args.txt)" : "") + " from " + (current > 0 ? current + " MB" : "the default") + " to " + next + " MB.",
                        List.of("Set -Xmx" + next + "M", "Start the server"), Map.of("mb", String.valueOf(next)));
            }
        } else if ((m = Pattern.compile("(?:Duplicate mods|duplicate mods|Found duplicate mods|is already provided)[\\s\\S]{0,600}?([\\w.+-]+\\.jar)[\\s\\S]{0,300}?([\\w.+-]+\\.jar)").matcher(all)).find()) {
            String older = olderJar(m.group(1), m.group(2));
            summary = "The same mod is installed twice (" + m.group(1) + " and " + m.group(2) + ").";
            fix = new CrashFix("disable", "Remove the duplicate " + older,
                    "Moves " + older + " to mods/.disabled so only one copy is loaded. Nothing is deleted.",
                    List.of("Move mods/" + older + " to mods/.disabled", "Start the server"), Map.of("file", older, "folder", "mods"));
        } else if ((m = Pattern.compile("([\\w./+-]*?(mods|plugins)/([\\w.+-]+\\.jar))[^\\n]{0,200}?(?:zip END header not found|error in opening zip file|Zip file is empty|zip file is empty|invalid LOC header)").matcher(all)).find()
                || (m = Pattern.compile("(?:zip END header not found|error in opening zip file|Zip file is empty|invalid LOC header)[\\s\\S]{0,400}?([\\w./+-]*?(mods|plugins)/([\\w.+-]+\\.jar))").matcher(all)).find()) {
            summary = "The file " + m.group(3) + " is damaged (it is not a valid jar).";
            fix = new CrashFix("disable", "Take the damaged " + m.group(3) + " out",
                    "Moves the damaged file to " + m.group(2) + "/.disabled. Download it again later if you need it.",
                    List.of("Move " + m.group(2) + "/" + m.group(3) + " to " + m.group(2) + "/.disabled", "Start the server"),
                    Map.of("file", m.group(3), "folder", m.group(2)));
        } else if ((m = Pattern.compile("Mod '([^']+)' \\(([\\w.-]+)\\) [^\\n]*? requires (?:any version of|version [^\\n]*? of) (?:'[^'\\n]+' \\()?([\\w.-]+)\\)?, which is missing").matcher(all)).find()) {
            String dep = m.group(3);
            summary = m.group(1) + " needs " + dep + ", which is not installed.";
            fix = dependencyFix(dep, loader, mc, m.group(1));
        } else if ((m = Pattern.compile("Mod ([\\w.-]+) requires ([\\w.-]+) ([^\\n]*)").matcher(all)).find() && all.contains("Missing or unsupported mandatory dependencies")) {
            String mod = m.group(1), dep = m.group(2);
            if ("minecraft".equals(dep) || "neoforge".equals(dep)) {
                summary = "The mod " + mod + " does not support this Minecraft/NeoForge version (" + m.group(3).trim() + ").";
                fix = incompatibleModFix(ctx, mod, "mods", loader, mc);
            } else {
                summary = mod + " needs " + dep + ", which is not installed.";
                fix = dependencyFix(dep, loader, mc, mod);
            }
        } else if ((m = Pattern.compile("Mod '([^']+)' \\(([\\w.-]+)\\) [^\\n]*? requires [^\\n]*? of (?:'Minecraft' \\()?minecraft").matcher(all)).find()) {
            summary = "The mod " + m.group(1) + " is made for a different Minecraft version than " + mc + ".";
            fix = incompatibleModFix(ctx, m.group(2), "mods", loader, mc);
        } else if ((m = Pattern.compile("Mod '([^']+)' \\(([\\w.-]+)\\) [^\\n]*? requires [^\\n]*? of (?:'[^'\\n]+' \\()?(?:fabricloader|quilt_loader)").matcher(all)).find()) {
            summary = m.group(1).trim() + " needs a newer Fabric/Quilt loader than this server has.";
            fix = incompatibleModFix(ctx, m.group(2), "mods", loader, mc);
        } else if ((m = Pattern.compile("([\\w ]+) requires version \\[[^\\]]+\\) of fabricloader, but only wrong versions are present").matcher(all)).find()) {
            summary = m.group(1).trim() + " needs a newer Fabric/Quilt loader than this server has.";
            fix = incompatibleModFix(ctx, m.group(1).trim().toLowerCase(Locale.ROOT).replace(' ', '-'), "mods", loader, mc);
        } else {
            m = Pattern.compile("(?m)^(?:Description: (.+)|.*(Exception|Error): (.{0,160}))$").matcher(all);
            summary = m.find() ? ("The server " + (startup ? "failed to start" : "crashed") + ": " + (m.group(1) != null ? m.group(1) : m.group(2) + ": " + m.group(3)).trim())
                    : "The server " + (startup ? "stopped right after starting" : "stopped unexpectedly") + ". No known cause was found in the logs.";
        }
        String excerpt = Arrays.stream(all.split("\n")).filter(l -> l.contains("ERROR") || l.contains("Exception") || l.contains("Caused by") || l.contains("requires"))
                .limit(14).collect(java.util.stream.Collectors.joining("\n"));
        return new CrashReport(System.currentTimeMillis(), startup, summary, excerpt, fix, "");
    }

    private CrashFix javaFix(int major) {
        boolean have = HostCheck.findJava(major) != null;
        return new CrashFix("java", "Start the server with Java " + major,
                (have ? "" : "Downloads Temurin Java " + major + " (about 200 MB, checksum verified) and ")
                        + (have ? "Changes" : "changes") + " the start script so this server uses Java " + major + ". Other servers are not affected.",
                have ? List.of("Point the start script at Java " + major, "Start the server")
                        : List.of("Install Temurin Java " + major + " into ~/.jdks", "Point the start script at Java " + major, "Start the server"),
                Map.of("java", String.valueOf(major)));
    }

    private CrashFix dependencyFix(String dep, String loader, String mc, String neededBy) {
        String modLoader = "quilt".equals(loader) ? "fabric" : loader;
        try {
            Optional<ModrinthService.ProjectJarFile> jar = modrinthService.getCompatibleProjectJar(dep, modLoader, mc, "");
            if (jar.isEmpty()) {
                ServerInstallHandler installer = new ServerInstallHandler();
                JsonObject result = installer.fetchJsonObject("https://api.modrinth.com/v2/search?limit=1&query=" + encodeForQuery(dep)
                        + "&facets=" + encodeForQuery("[[\"project_type:mod\"],[\"categories:" + modLoader + "\"],[\"versions:" + mc + "\"]]"));
                if (result.getAsJsonArray("hits").size() > 0) {
                    String slug = result.getAsJsonArray("hits").get(0).getAsJsonObject().get("slug").getAsString();
                    jar = modrinthService.getCompatibleProjectJar(slug, modLoader, mc, "");
                    if (jar.isPresent()) dep = slug;
                }
            }
            if (jar.isPresent()) {
                ModrinthService.ProjectJarFile f = jar.get();
                return new CrashFix("add-mod", "Install " + dep + " " + f.versionLabel(),
                        "Downloads " + f.fileName() + " from Modrinth (hash verified) into mods/, because " + neededBy + " cannot run without it.",
                        List.of("Download " + f.fileName() + " from Modrinth", "Put it into mods/", "Start the server"),
                        Map.of("url", f.downloadUrl(), "file", f.fileName(), "sha512", f.sha512() == null ? "" : f.sha512(), "sha1", f.sha1() == null ? "" : f.sha1()));
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    /** Updates an incompatible mod/plugin to a compatible Modrinth version, or moves it out of the way. */
    private CrashFix incompatibleModFix(ServerContext ctx, String modId, String folder, String loader, String mc) {
        Path jar = findAddonJar(ctx.rootPath().resolve(folder), modId);
        if (jar == null) return null;
        String file = jar.getFileName().toString();
        StoredModUpdate u = scanMaintenanceJarUpdate(jar, loader, mc, System.currentTimeMillis());
        if (!u.downloadUrl().isBlank() && !u.latestVersionId().equals(u.currentVersionId())) {
            return new CrashFix("replace-mod", "Update " + (u.projectTitle().isBlank() ? file : u.projectTitle()) + " to " + u.latestVersion(),
                    "Replaces " + file + " with " + u.downloadFileName() + " from Modrinth, the version made for Minecraft " + mc + ". The old file goes to " + folder + "/.disabled.",
                    List.of("Download " + u.downloadFileName() + " from Modrinth", "Move " + file + " to " + folder + "/.disabled", "Start the server"),
                    Map.of("url", u.downloadUrl(), "file", file, "newFile", u.downloadFileName(), "sha512", u.sha512(), "sha1", u.sha1(), "folder", folder));
        }
        return new CrashFix("disable", "Disable " + file,
                "There is no version of " + file + " for Minecraft " + mc + ". It is moved to " + folder + "/.disabled so the server can start without it.",
                List.of("Move " + folder + "/" + file + " to " + folder + "/.disabled", "Start the server"), Map.of("file", file, "folder", folder));
    }

    /** Jar in {@code folder} whose fabric.mod.json / neoforge.mods.toml / plugin.yml declares {@code id} (or whose name contains it). */
    private Path findAddonJar(Path folder, String id) {
        if (!Files.isDirectory(folder)) return null;
        String want = id.toLowerCase(Locale.ROOT);
        try (var files = Files.list(folder)) {
            for (Path jar : files.filter(f -> f.getFileName().toString().endsWith(".jar")).toList()) {
                try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
                    for (String meta : List.of("fabric.mod.json", "quilt.mod.json", "META-INF/neoforge.mods.toml", "META-INF/mods.toml", "plugin.yml", "paper-plugin.yml")) {
                        var entry = zip.getEntry(meta);
                        if (entry == null) continue;
                        String text = new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                        if (text.contains("\"id\": \"" + want + "\"") || text.contains("\"id\":\"" + want + "\"") || text.contains("modid=\"" + want + "\"")
                                || text.contains("modid = \"" + want + "\"") || text.contains("name: " + want)) {
                            return jar;
                        }
                    }
                } catch (IOException ignored) {
                }
                if (jar.getFileName().toString().toLowerCase(Locale.ROOT).startsWith(want)) return jar;
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private String olderJar(String a, String b) {
        return ManualUpdate.compare(a.replaceAll("[^0-9.]", "."), b.replaceAll("[^0-9.]", ".")) <= 0 ? a : b;
    }

    private int currentHeapMb(Path root) {
        for (Path f : List.of(root.resolve("user_jvm_args.txt"), root.resolve("start.sh"))) {
            if (!Files.isRegularFile(f)) continue;
            try {
                Matcher m = Pattern.compile("-Xmx(\\d+)([gGmM])").matcher(Files.readString(f, StandardCharsets.UTF_8));
                if (m.find()) return Integer.parseInt(m.group(1)) * ("gG".contains(m.group(2)) ? 1024 : 1);
            } catch (IOException ignored) {
            }
        }
        return -1;
    }

    /** Applies the fix of the current crash report (after a person confirmed it) and starts the server. */
    private String applyCrashFix(ServerContext ctx, List<String> log, String clientIp) throws Exception {
        CrashReport report = crashReport(ctx.serverId());
        if (report == null || report.fix() == null) throw new IOException("There is no fix waiting for this server.");
        CrashFix fix = report.fix();
        Map<String, String> d = fix.data();
        Path root = ctx.rootPath();
        ServerInstallHandler installer = new ServerInstallHandler();
        switch (fix.kind()) {
            case "eula" -> Files.writeString(root.resolve("eula.txt"), "eula=true\n", StandardCharsets.UTF_8);
            case "chmod" -> {
                Path script = root.resolve(safeMaintenanceFileName(d.get("file"), "start.sh")).normalize();
                if (!script.startsWith(root) || !Files.isRegularFile(script)) throw new IOException("The start script is missing.");
                script.toFile().setExecutable(true, false);
            }
            case "java" -> applyServerJava(ctx, d.get("java"), log);
            case "port" -> {
                int port = Integer.parseInt(d.get("port"));
                Path props = root.resolve("server.properties");
                List<String> lines = Files.isRegularFile(props) ? new ArrayList<>(Files.readAllLines(props, StandardCharsets.UTF_8)) : new ArrayList<>();
                boolean set = false;
                for (int i = 0; i < lines.size(); i++) {
                    if (lines.get(i).trim().startsWith("server-port=")) {
                        lines.set(i, "server-port=" + port);
                        set = true;
                    }
                }
                if (!set) lines.add("server-port=" + port);
                Files.write(props, lines, StandardCharsets.UTF_8);
                DatabaseManager.ServerRecord s = ctx.server();
                databaseManager.updateServer(s.id(), s.name(), s.pathToDir(), s.runnerType(), s.startCommand(), port, s.dashPort(),
                        s.bridgeApiPort() == null ? 8081 : s.bridgeApiPort(), s.bridgeSecret(), s.ipAddress(), s.usePluginInterface());
            }
            case "memory" -> {
                int mb = Integer.parseInt(d.get("mb"));
                Path args = root.resolve("user_jvm_args.txt");
                Path script = root.resolve("start.sh");
                Path target = Files.isRegularFile(args) ? args : script;
                String text = Files.isRegularFile(target) ? Files.readString(target, StandardCharsets.UTF_8) : "";
                if (text.matches("(?s).*-Xmx\\d+[gGmM].*")) {
                    text = text.replaceAll("-Xmx\\d+[gGmM]", "-Xmx" + mb + "M");
                } else if (target.equals(args)) {
                    text = text + (text.endsWith("\n") || text.isEmpty() ? "" : "\n") + "-Xmx" + mb + "M\n";
                } else {
                    throw new IOException("Could not find a memory setting to change in " + target.getFileName() + ".");
                }
                Files.writeString(target, text, StandardCharsets.UTF_8);
            }
            case "add-mod" -> installer.downloadBinary(d.get("url"), root.resolve("mods").resolve(safeMaintenanceFileName(d.get("file"), "mod.jar")),
                    Map.of("Accept", "application/octet-stream"), null, d.get("sha512"), d.get("sha1"));
            case "replace-mod", "disable" -> {
                Path folder = root.resolve(d.get("folder"));
                Path jar = folder.resolve(safeMaintenanceFileName(d.get("file"), "addon.jar"));
                if ("replace-mod".equals(fix.kind())) {
                    installer.downloadBinary(d.get("url"), folder.resolve(safeMaintenanceFileName(d.get("newFile"), "addon.jar")),
                            Map.of("Accept", "application/octet-stream"), null, d.get("sha512"), d.get("sha1"));
                }
                if (Files.isRegularFile(jar) && !jar.getFileName().toString().equals(d.get("newFile"))) {
                    Files.createDirectories(folder.resolve(".disabled"));
                    Files.move(jar, folder.resolve(".disabled").resolve(jar.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            default -> throw new IOException("Unknown fix.");
        }
        appendInstallLog(log, "Applied: " + fix.title() + ".");
        WebActionLogger.log("CRASH_FIX_APPLIED", "serverId=" + ctx.serverId() + " fix=" + fix.kind() + " " + fix.title() + " from " + clientIp);
        watch(ctx.serverId()).report = null;
        watch(ctx.serverId()).crashes.clear();
        dash.web.CrashBoard.clear(ctx.serverId());
        watchdogMarkStarted(ctx.serverId());
        startServerAsync(ctx, clientIp, "start after crash fix");
        return fix.title() + " is done and the server is starting.";
    }

    // ---------------------------------------------------------------- HTTP: /fleet-ops/*

    private final class FleetOpsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!ensureAuthenticated(exchange, true)) return;
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQueryParams(exchange.getRequestURI().getRawQuery());
            boolean post = "POST".equalsIgnoreCase(exchange.getRequestMethod());
            // Only these two routes are read-only; everything else changes state and must be a POST
            // (GET is not covered by the cross-site check, so a link on a foreign page could trigger it).
            boolean viewPath = "/fleet-ops/info".equals(path) || "/fleet-ops/upgrade-plan".equals(path);
            boolean readOnlyPath = viewPath || "/fleet-ops/reachability".equals(path);
            boolean readMethod = "GET".equalsIgnoreCase(exchange.getRequestMethod())
                    || "HEAD".equalsIgnoreCase(exchange.getRequestMethod());
            if (!post && !(readOnlyPath && readMethod)) {
                exchange.getResponseHeaders().set("Allow", readOnlyPath ? "GET, HEAD" : "POST");
                sendJsonResponse(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (post) {
                q = new java.util.HashMap<>(q);
                q.putAll(parseFormData(new String(readRequestBodyStrict(exchange, 64L * 1024L), StandardCharsets.UTF_8)));
            }
            long serverId = parseServerId(q.get("id"));
            Optional<ServerContext> ctxOpt = serverId > 0 ? resolveServerContext(serverId) : Optional.empty();
            if (ctxOpt.isEmpty()) {
                sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }
            ServerContext ctx = ctxOpt.get();
            long userId = getSessionUserId(exchange);
            boolean canView = databaseManager != null && databaseManager.getServersForUser(userId).stream().anyMatch(s -> s.id() == serverId);
            boolean canManage = canView && userHasWebPermission(getSessionUser(exchange), "dash.web.settings.write")
                    && (databaseManager.hasPermissionForServer(userId, serverId) || databaseManager.hasPermissionForServer(userId, serverId, true, false, true));
            // Viewers may read info and the upgrade plan; reachability (shows the public IP) and every change need manage rights.
            if (!canView || (!viewPath && !canManage)) {
                sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"You are not allowed to change this server.\"}");
                return;
            }
            String ip = getClientIp(exchange);
            JsonObject out = new JsonObject();
            if (!readOnlyPath && !"/fleet-ops/watchdog".equals(path) && !"/fleet-ops/crash-dismiss".equals(path)
                    && path.startsWith("/fleet-ops/") && path.length() > "/fleet-ops/".length()) {
                String fleetAction = "fleet_" + path.substring("/fleet-ops/".length()).replace('-', '_');
                if (!enforceGuardrail(exchange, serverId, fleetAction, q, true, "/server?id=" + serverId)) {
                    return;
                }
            }
            try {
                switch (path) {
                    case "/fleet-ops/info" -> {
                        out.addProperty("type", serverKind(ctx));
                        out.addProperty("minecraft", serverMinecraftVersion(ctx));
                        out.addProperty("bridgePackage", bridgePackageFor(serverKind(ctx)));
                        out.addProperty("bridgeRollback", Files.isDirectory(ctx.rootPath().resolve(".neodash/bridge-backup")));
                        out.addProperty("java", databaseManager.getGlobalSetting("server_java_" + serverId, "auto"));
                        out.addProperty("watchdog", watchdogEnabled(serverId));
                        String backup = databaseManager.getGlobalSetting("upgrade_backup_" + serverId, "");
                        out.addProperty("upgradeBackup", !backup.isBlank() && Files.isRegularFile(Path.of(backup)) ? Path.of(backup).getFileName().toString() : "");
                        out.addProperty("canManage", canManage);
                        String viewer = getSessionUser(exchange);
                        out.addProperty("canDelete", auth != null && (auth.isMainAdmin(viewer) || databaseManager.getUserByUsername(viewer)
                                .map(u -> "ADMIN".equalsIgnoreCase(u.globalRole())).orElse(false)));
                        CrashReport r = crashReport(serverId);
                        if (r != null) out.add("crash", gson.toJsonTree(r));
                        String[] job = fleetJobState.get(serverId);
                        if (job != null) {
                            JsonObject j = new JsonObject();
                            j.addProperty("state", job[0]);
                            j.addProperty("title", job[1]);
                            j.addProperty("message", job[2]);
                            j.add("lines", gson.toJsonTree(fleetJobLog.getOrDefault(serverId, List.of())));
                            out.add("job", j);
                        }
                    }
                    case "/fleet-ops/upgrade-plan" -> {
                        String planVersion = trimToEmpty(q.get("version"));
                        if (!planVersion.isEmpty() && !planVersion.matches("[0-9][0-9.]*")) {
                            throw new IllegalArgumentException("Choose a Minecraft version.");
                        }
                        out = upgradePlan(ctx, planVersion);
                    }
                    case "/fleet-ops/reachability" -> out = reachability(ctx);
                    case "/fleet-ops/bridge-update" -> runFleetJob(serverId, "Update web panel", ip, log -> updateBridge(ctx, null, log, ip, true));
                    case "/fleet-ops/bridge-rollback" -> runFleetJob(serverId, "Restore previous web panel", ip, log -> rollbackBridge(ctx, ip, true));
                    case "/fleet-ops/upgrade" -> {
                        String version = trimToEmpty(q.get("version"));
                        if (!version.matches("[0-9][0-9.]*")) throw new IllegalArgumentException("Choose a Minecraft version.");
                        boolean addons = isChecked(q, "addons");
                        runFleetJob(serverId, "Upgrade to Minecraft " + version, ip, log -> upgradeServer(ctx, version, addons, log, ip));
                    }
                    case "/fleet-ops/upgrade-undo" -> runFleetJob(serverId, "Undo upgrade", ip, log -> restoreUpgradeBackup(ctx, log, ip));
                    case "/fleet-ops/java" -> {
                        String javaChoice = q.getOrDefault("java", "auto");
                        if (!javaChoice.isBlank() && !javaChoice.trim().matches("(?i)auto|17|21|25") && !auth.isMainAdmin(getSessionUser(exchange))) {
                            sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"Only the Main-Admin can use a custom Java path.\"}");
                            return;
                        }
                        runFleetJob(serverId, "Switch Java", ip, log -> applyServerJava(ctx, javaChoice, log));
                    }
                    case "/fleet-ops/watchdog" -> {
                        databaseManager.setGlobalSetting("watchdog_" + serverId, isChecked(q, "enabled") ? "on" : "off");
                        out.addProperty("watchdog", watchdogEnabled(serverId));
                    }
                    case "/fleet-ops/crash-fix" -> runFleetJob(serverId, "Fix crash", ip, log -> applyCrashFix(ctx, log, ip));
                    case "/fleet-ops/crash-dismiss" -> {
                        watch(serverId).report = null;
                        dash.web.CrashBoard.clear(serverId);
                        out.addProperty("dismissed", true);
                    }
                    default -> {
                        sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Not Found\"}");
                        return;
                    }
                }
                out.addProperty("success", true);
                sendJsonResponse(exchange, 200, gson.toJson(out));
            } catch (IllegalStateException | IllegalArgumentException ex) {
                sendJsonResponse(exchange, 409, "{\"success\":false,\"error\":\"" + escapeJson(rootMessage(ex)) + "\"}");
            } catch (Exception ex) {
                sendJsonResponse(exchange, 500, "{\"success\":false,\"error\":\"" + escapeJson(rootMessage(ex)) + "\"}");
            }
        }
    }

    /** Deletes a server's folder after zipping it into <data>/deleted-servers; refuses folders outside the server root. */
    private String deleteServerFiles(ServerContext ctx, String clientIp) throws Exception {
        Path root = ctx.rootPath().toAbsolutePath().normalize();
        Path allowed = serverRoot == null ? null : serverRoot.toAbsolutePath().normalize();
        if (allowed == null || !root.startsWith(allowed) || root.equals(allowed)) {
            throw new IOException("NeoDash only deletes server folders inside its server root (" + allowed + "). Delete " + root + " by hand.");
        }
        if (isServerProcessAlive(ctx.server()) && !stopServerAndWait(ctx, clientIp, null, 90)) {
            throw new IOException("The server did not stop, so its files were kept.");
        }
        Path backup = createMaintenanceBackup(ctx, "all", "before-delete");
        Path keep = NeoDash.getDataRoot().resolve("deleted-servers");
        Files.createDirectories(keep);
        Path kept = keep.resolve(backup.getFileName());
        Files.move(backup, kept, StandardCopyOption.REPLACE_EXISTING);
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                if (!p.toFile().delete()) logger.fine("Could not delete " + p);
            });
        }
        WebActionLogger.log("SERVER_FILES_DELETE", "serverId=" + ctx.serverId() + " dir=" + root + " backup=" + kept + " from " + clientIp);
        return kept.toString();
    }

    private void appendInstallLog(List<String> log, String line) {
        if (log != null && line != null && !line.isBlank()) log.add(line);
    }

    private int freePort(int start, java.util.Set<Integer> used) {
        for (int port = start; port < start + 200 && port < 65535; port++) {
            if (used.contains(port)) continue;
            try (java.net.ServerSocket socket = new java.net.ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new java.net.InetSocketAddress("0.0.0.0", port));
                return port;
            } catch (IOException busy) {
                // try the next one
            }
        }
        return start;
    }

    private long hostMemoryMb() {
        try {
            java.lang.management.OperatingSystemMXBean os = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
                return sun.getTotalMemorySize() / (1024L * 1024L);
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    /** [version, note] newest first; note is "" or "beta" (only prerelease loader builds exist). */
    private List<String[]> installVersions(ServerInstallHandler installer, String type) {
        Object[] cached = installVersionCache.get(type);
        if (cached != null && System.currentTimeMillis() - (Long) cached[0] < 600_000L) {
            @SuppressWarnings("unchecked") List<String[]> list = (List<String[]>) cached[1];
            return list;
        }
        List<String[]> out = new ArrayList<>();
        switch (type) {
            case "PAPER" -> {
                JsonObject versions = installer.fetchJsonObject("https://fill.papermc.io/v3/projects/paper").getAsJsonObject("versions");
                for (Map.Entry<String, JsonElement> family : versions.entrySet()) {
                    for (JsonElement v : family.getValue().getAsJsonArray()) {
                        String id = v.getAsString();
                        if (!id.contains("-")) out.add(new String[]{id, ""});
                    }
                }
                // Fresh Minecraft versions only have alpha or beta Paper builds for a while: say so, and do not preselect them.
                out.sort((a, b) -> ManualUpdate.compare(b[0], a[0]));
                for (String[] v : out.subList(0, Math.min(3, out.size()))) {
                    try {
                        JsonElement builds = installer.fetchJsonElement("https://fill.papermc.io/v3/projects/paper/versions/" + v[0] + "/builds");
                        boolean stable = false;
                        for (JsonElement b : builds.getAsJsonArray()) stable |= installer.isPaperStableBuild(b.getAsJsonObject());
                        if (!stable) v[1] = "beta";
                    } catch (RuntimeException ex) {
                        logger.fine("No build channel for Paper " + v[0] + ": " + ex.getMessage());
                    }
                }
            }
            case "PURPUR" -> {
                JsonArray versions = installer.fetchJsonObject("https://api.purpurmc.org/v2/purpur").getAsJsonArray("versions");
                for (int i = versions.size() - 1; i >= 0; i--) out.add(new String[]{versions.get(i).getAsString(), ""});
            }
            case "FABRIC", "QUILT" -> {
                String url = "FABRIC".equals(type) ? "https://meta.fabricmc.net/v2/versions/game" : "https://meta.quiltmc.org/v3/versions/game";
                for (JsonElement v : installer.fetchJsonElement(url).getAsJsonArray()) {
                    JsonObject o = v.getAsJsonObject();
                    if (o.has("stable") && o.get("stable").getAsBoolean()) out.add(new String[]{o.get("version").getAsString(), ""});
                }
            }
            case "NEOFORGE" -> {
                String meta = installer.fetchText("https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml", Map.of());
                Map<String, Boolean> stable = new java.util.LinkedHashMap<>();
                Matcher m = Pattern.compile("<version>\\s*([^<\\s]+)\\s*</version>").matcher(meta);
                while (m.find()) {
                    String nv = m.group(1);
                    String[] parts = nv.split("[.-]");
                    if (parts.length < 3) continue;
                    String mc;
                    if (parts[0].matches("2[0-5]")) {
                        mc = "1." + parts[0] + ("0".equals(parts[1]) ? "" : "." + parts[1]);
                    } else if (parts[0].matches("\\d{2}") && parts.length >= 4) {
                        mc = parts[0] + "." + parts[1] + ("0".equals(parts[2]) ? "" : "." + parts[2]);
                    } else {
                        continue;
                    }
                    boolean isStable = !nv.contains("beta") && !nv.contains("alpha");
                    stable.merge(mc, isStable, Boolean::logicalOr);
                }
                for (Map.Entry<String, Boolean> e : stable.entrySet()) out.add(new String[]{e.getKey(), e.getValue() ? "" : "beta"});
            }
            default -> {
                JsonObject manifest = installer.fetchJsonObject("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json");
                for (JsonElement v : manifest.getAsJsonArray("versions")) {
                    JsonObject o = v.getAsJsonObject();
                    if (!"release".equals(o.get("type").getAsString())) continue;
                    String id = o.get("id").getAsString();
                    if (("SPIGOT".equals(type) || "BUKKIT".equals(type)) && ManualUpdate.compare(id, "1.8") < 0) continue;
                    out.add(new String[]{id, ""});
                }
            }
        }
        out.sort((a, b) -> ManualUpdate.compare(b[0], a[0]));
        java.util.Set<String> seen = new java.util.HashSet<>();
        out.removeIf(v -> !seen.add(v[0]));
        if (out.size() > 60) out = new ArrayList<>(out.subList(0, 60));
        installVersionCache.put(type, new Object[]{System.currentTimeMillis(), out});
        return out;
    }

    private final class ServerInstallHandler implements HttpHandler {
        private static final String PACKWIZ_INSTALLER_URL = "https://github.com/packwiz/packwiz-installer-bootstrap/releases/latest/download/packwiz-installer-bootstrap.jar";
        static final String BUILD_TOOLS_URL = "https://hub.spigotmc.org/jenkins/job/BuildTools/lastSuccessfulBuild/artifact/target/BuildTools.jar";
        private static final String NEOFORGE_MAVEN_BASE = "https://maven.neoforged.net/releases/net/neoforged/neoforge";
        private static final String NEOFORGE_LEGACY_MAVEN_BASE = "https://maven.neoforged.net/releases/net/neoforged/forge";
        private static final String PAPER_USER_AGENT = "NeoDash/3.1.1";
        private static final String GITHUB_INSTALLER_USER_AGENT = "NeoDash-Installer";
        private static final Pattern MAJOR_MINOR_VERSION_PATTERN = Pattern.compile("^(\\d+)\\.(\\d+).*");
        private static final Pattern MAVEN_METADATA_VERSION_PATTERN =
                Pattern.compile("<version>\\s*([^<\\s]+)\\s*</version>");
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }

            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("/server/install".equals(path) && "GET".equalsIgnoreCase(method)) {
                redirect(exchange, "/installServer");
                return;
            }
            if ("GET".equalsIgnoreCase(method)) {
                String message = getQueryParam(exchange.getRequestURI().getQuery(), "message");
                String error = getQueryParam(exchange.getRequestURI().getQuery(), "error");
                String warning = getQueryParam(exchange.getRequestURI().getQuery(), "warning");
                sendResponse(exchange, InstallServerPage.render(getSessionUserId(exchange), message, error, warning, serverRoot));
                return;
            }
            if (!"POST".equalsIgnoreCase(method)) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (databaseManager == null) {
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Database unavailable."));
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));

            // ── Synchronous validation (return errors immediately before starting background work) ──
            long userId = getSessionUserId(exchange);

            String name = trimToEmpty(params.get("name"));
            String installDirRaw = expandHome(trimToEmpty(params.get("install_dir")));
            String serverType = trimToEmpty(params.get("server_type")).toUpperCase(Locale.ROOT);
            String version = trimToEmpty(params.get("version"));
            String customDownloadUrl = trimToEmpty(params.get("custom_download_url"));
            String bridgeSecret = trimToEmpty(params.get("bridge_secret"));
            String modpackId = trimToEmpty(params.get("modpack_id"));
            String modpackVersion = trimToEmpty(params.get("modpack_version"));

            int ramMb, serverPort, bridgePort;
            try {
                ramMb = parsePortLikeValue(trimToEmpty(params.get("ram_mb")), "RAM (MB)", 512, 262144);
                serverPort = parsePortLikeValue(trimToEmpty(params.get("port")), "Port", 1, 65535);
                String bridgePortRaw = trimToEmpty(params.get("bridge_port"));
                bridgePort = bridgePortRaw.isBlank()
                        ? 8081
                        : parsePortLikeValue(bridgePortRaw, "Bridge Port", 1, 65535);
            } catch (IllegalArgumentException valEx) {
                sendJsonError(exchange, 400, valEx.getMessage());
                return;
            }

            if (name.isBlank()) { sendJsonError(exchange, 400, "Server name is required."); return; }
            String installNameError = validateServerName(name);
            if (installNameError != null) { sendJsonError(exchange, 400, installNameError); return; }
            if (!customDownloadUrl.isBlank() && (auth == null || !auth.isMainAdmin(getSessionUser(exchange)))) {
                // An arbitrary jar from any URL runs as the NeoDash OS user: same trust level as a custom start command.
                sendJsonError(exchange, 403, "Only the Main-Admin can install from a custom download URL.");
                return;
            }
            if (!customDownloadUrl.isBlank() && !customDownloadUrl.matches("(?i)https://[^\\s]+")) {
                sendJsonError(exchange, 400, "Custom download URL must be a public https:// address.");
                return;
            }
            if (!isChecked(params, "accept_eula")) {
                sendJsonError(exchange, 400, "Please accept the Minecraft EULA (https://aka.ms/MinecraftEULA) to install a server.");
                return;
            }
            if (installDirRaw.isBlank()) { sendJsonError(exchange, 400, "Install dir is required."); return; }
            if (version.isBlank()) { sendJsonError(exchange, 400, "Version is required."); return; }
            if (!"PAPER".equals(serverType) && !"PURPUR".equals(serverType)
                    && !"SPIGOT".equals(serverType) && !"BUKKIT".equals(serverType)
                    && !"FABRIC".equals(serverType) && !"QUILT".equals(serverType)
                    && !"NEOFORGE".equals(serverType) && !"VANILLA".equals(serverType)) {
                sendJsonError(exchange, 400, "Type must be PAPER, PURPUR, SPIGOT, BUKKIT, FABRIC, QUILT, NEOFORGE, or VANILLA.");
                return;
            }

            // Required fields are validated first; a busy port is only reported once everything else is in order.
            String installPortConflict = portConflict("127.0.0.1", serverPort,
                    "1".equals(params.get("use_plugin_interface")) || isChecked(params, "use_plugin_interface") ? bridgePort : null, null, -1L);
            if (installPortConflict != null) {
                sendJsonError(exchange, 400, installPortConflict);
                return;
            }

            Path installDir;
            try {
                installDir = Path.of(installDirRaw).toAbsolutePath().normalize();
            } catch (Exception e) {
                sendJsonError(exchange, 400, "Install dir path is invalid.");
                return;
            }
            if (installDir.getNameCount() == 0) { sendJsonError(exchange, 400, "Install dir is invalid."); return; }
            if (Files.exists(installDir) && Files.isDirectory(installDir)) {
                sendJsonError(exchange, 400,
                        "Directory already exists: " + installDir + ". Please choose a different path.");
                return;
            }

            // Warn if path is outside the configured server root (important in Docker: only /app/servers/ is mounted)
            if (!installDir.startsWith(serverRoot)) {
                sendJsonError(exchange, 400,
                        "Install directory must be inside the configured server root: " + serverRoot
                        + "\n\nYou entered: " + installDir
                        + "\n\nExample valid path: " + serverRoot + "/my-server");
                return;
            }

            if (installProgressByUser.containsKey(userId) && !Boolean.TRUE.equals(installDoneByUser.get(userId))) {
                sendJsonError(exchange, 409, "An installation is already running. Wait until it has finished, then start the next one.");
                return;
            }

            // ── Set up progress tracking ──
            List<String> installLog = new CopyOnWriteArrayList<>();
            installProgressByUser.put(userId, installLog);
            installDoneByUser.remove(userId);
            installErrorByUser.remove(userId);
            installRedirectByUser.remove(userId);

            // Capture effectively-final variables for background thread
            final long fUserId = userId;
            final Path fInstallDir = installDir;
            final String fName = name;
            final String fServerType = serverType;
            final String fVersion = version;
            final String fCustomDownloadUrl = customDownloadUrl;
            final int fRamMb = ramMb;
            final int fServerPort = serverPort;
            final int fBridgePort = bridgePort;
            final String fBridgeSecret = bridgeSecret;
            final String fModpackId = modpackId;
            final String fModpackVersion = modpackVersion;
            final boolean fStartAfter = isChecked(params, "start_after");
            final String fClientIp = getClientIp(exchange);
            final boolean fUsePluginInterface = "1".equals(params.get("use_plugin_interface"))
                    || "true".equalsIgnoreCase(trimToEmpty(params.get("use_plugin_interface")))
                    || "on".equalsIgnoreCase(trimToEmpty(params.get("use_plugin_interface")));

            // ── Start background install thread ──
            Thread installThread = new Thread(() -> {
                try {
                    appendInstallLog(installLog, "Step 1: Validating installer parameters...");
                    appendInstallLog(installLog, "Step 2: Detecting Linux distribution...");
                    String distro = detectLinuxDistro();
                    logger.info("Server installer detected distro: " + distro);
                    appendInstallLog(installLog, "Detected OS: " + distro);

                    appendInstallLog(installLog, "Step 3: Creating installation directory: " + fInstallDir);
                    appendInstallLog(installLog, ">>> Directory on disk: " + fInstallDir.toAbsolutePath() + " <<<");
                    Files.createDirectories(fInstallDir);

                    String effectiveServerType = fServerType;
                    if (!fModpackId.isBlank() && (!"FABRIC".equals(effectiveServerType) && !"QUILT".equals(effectiveServerType))) {
                        throw new IllegalArgumentException("Modpacks are only supported on Fabric/Quilt.");
                    }

                    String resolvedJavaBinary = provideJava(fVersion, requiresBuildTools(effectiveServerType), installLog);

                    appendInstallLog(installLog, "Step 4: Downloading base server files for " + effectiveServerType + "...");
                    Path serverJar = fInstallDir.resolve("server.jar");
                    if (!fCustomDownloadUrl.isBlank()) {
                        appendInstallLog(installLog, "Fetching from custom download URL...");
                        if ("NEOFORGE".equals(effectiveServerType)) {
                            Path installer = fInstallDir.resolve("neoforge-installer.jar");
                            downloadWithCurlOrWget(fCustomDownloadUrl, installer);
                            runNeoForgeInstaller(installer, fInstallDir, installLog, resolvedJavaBinary);
                        } else {
                            downloadWithCurlOrWget(fCustomDownloadUrl, serverJar);
                        }
                    } else {
                        installBaseServerBinary(effectiveServerType, fVersion, fInstallDir, serverJar, installLog,
                                resolvedJavaBinary);
                    }
                    if (!"NEOFORGE".equals(effectiveServerType) && !new File(fInstallDir.toFile(), "server.jar").exists()) {
                        throw new IllegalStateException("Server jar download failed.");
                    }
                    appendInstallLog(installLog, "NEOFORGE".equals(effectiveServerType)
                            ? "NeoForge server files installed."
                            : "Base server JAR downloaded.");

                    String startJarTarget = "QUILT".equals(effectiveServerType) ? "quilt-server-launch.jar" : "server.jar";
                    if (!fModpackId.isBlank()) {
                        appendInstallLog(installLog, "Step 5: Resolving Modrinth modpack...");
                        try {
                            ModpackManager.ResolvedModpack modpackFile = modpackManager
                                    .resolveModpack(fModpackId, fVersion, fModpackVersion, installLog);

                            appendInstallLog(installLog, "Step 6: Downloading modpack archive...");
                            Path modpackArchive = modpackManager.downloadResolvedModpack(modpackFile, fInstallDir,
                                    installLog);

                            if (modpackFile.mrpack()) {
                                appendInstallLog(installLog, "Step 7: Processing .mrpack with Modrinth V2 logic...");
                                modpackManager.installFromMrpack(modpackArchive, fInstallDir, installLog);
                            } else {
                                appendInstallLog(installLog, "Step 7: Extracting modpack ZIP...");
                                extractZipContained(modpackArchive, fInstallDir);
                                downloadModpackDependencies(modpackArchive, fInstallDir, installLog);
                            }

                            startJarTarget = detectPreferredStartJar(fInstallDir);
                            appendInstallLog(installLog, "Modpack installation completed.");
                        } catch (Exception modrinthEx) {
                            logger.warning("Modrinth install failed for slug=" + fModpackId + ": " + modrinthEx.getMessage());
                            appendInstallLog(installLog,
                                    "Modrinth install failed; continuing with standard installation.");
                        }
                    }

                    boolean panelRuns = JavaNeed.panelSupports(fVersion);
                    boolean supportsBridgeIntegration = fUsePluginInterface && panelRuns && supportsBridgeIntegration(effectiveServerType);
                    boolean useFabricDashBridge = usesFabricDashBridge(effectiveServerType);
                    boolean useForgeDashBridge = usesForgeDashBridge(effectiveServerType);
                    if (supportsBridgeIntegration) {
                        try {
                            if (useForgeDashBridge) {
                                Path modsDir = fInstallDir.resolve("mods");
                                Files.createDirectories(modsDir);
                                installLatestForgeDashPlugin(modsDir, fVersion, installLog);
                            } else if (useFabricDashBridge) {
                                Path modsDir = fInstallDir.resolve("mods");
                                Files.createDirectories(modsDir);
                                installLatestFabricDashPlugin(modsDir, fVersion, installLog);
                                try {
                                    ensureFabricApi(modsDir, fVersion, installLog);
                                    if ("QUILT".equals(effectiveServerType)) requireQuiltRunsFabricApi(fInstallDir, modsDir);
                                } catch (Exception apiEx) {
                                    // Never leave FabricDash without its dependency: the server would refuse to start.
                                    Files.deleteIfExists(modsDir.resolve("FabricDash.jar"));
                                    appendInstallLog(installLog, "Step 8: FabricDash was removed again because Fabric API is unavailable: " + apiEx.getMessage());
                                    supportsBridgeIntegration = false;
                                }
                            } else {
                                Path pluginsDir = fInstallDir.resolve("plugins");
                                Files.createDirectories(pluginsDir);
                                installLatestDashPlugin(pluginsDir, installLog);
                            }
                        } catch (Exception dashJarEx) {
                            String packageName = bridgePackageLabel(effectiveServerType);
                            logger.warning("[Installer] Failed to auto-fetch " + packageName + ": " + dashJarEx.getMessage());
                            appendInstallLog(installLog,
                                    "Step 8: " + packageName + " auto-download failed (installer continues): " + dashJarEx.getMessage());
                        }
                    } else {
                        appendInstallLog(installLog, panelRuns
                                ? "Step 8: Installed without the web panel."
                                : "Step 8: The web panel needs Minecraft " + JavaNeed.PANEL_FROM + " or newer, so this server runs without it.");
                    }

                    appendInstallLog(installLog, "Step 10: Writing EULA and start script...");
                    Files.writeString(fInstallDir.resolve("eula.txt"), "eula=true\n", StandardCharsets.UTF_8);
                    Path startScriptPath = fInstallDir.resolve("start.sh");
                    String taggedServerDir = fInstallDir.toString()
                            .replace("\\", "\\\\")
                            .replace("\"", "\\\"");
                    String startScriptContent;
                    if ("NEOFORGE".equals(effectiveServerType)) {
                        writeNeoForgeJvmArgs(fInstallDir, fRamMb);
                        // run.sh calls plain `java`; pin the Java this Minecraft version needs so a different
                        // system Java (or none at all) cannot break the start.
                        String javaDir = resolvedJavaBinary.contains("/") ? Path.of(resolvedJavaBinary).getParent().toString() : "";
                        startScriptContent = "#!/usr/bin/env bash\n"
                                + "set -e\n"
                                + "cd \"$(dirname \"$0\")\"\n"
                                + "export NEODASH_SERVER_DIR=\"" + taggedServerDir + "\"\n"
                                + (javaDir.isBlank() ? "" : "export PATH=\"" + javaDir + ":$PATH\"\nexport JAVA_HOME=\"" + Path.of(javaDir).getParent() + "\"\n")
                                + "exec ./run.sh --nogui\n";
                    } else {
                        Path startJarPath = fInstallDir.resolve(startJarTarget);
                        startScriptContent = "#!/usr/bin/env bash\n" +
                                resolvedJavaBinary
                                + " -Dneodash.server.dir=\"" + taggedServerDir + "\""
                                + " -Xmx" + fRamMb + "M -jar " + startJarPath.getFileName().toString() + " nogui\n";
                    }

                    Files.writeString(startScriptPath, startScriptContent, StandardCharsets.UTF_8);
                    runCommand(List.of("chmod", "+x", startScriptPath.toString()), null, "Failed to set start.sh executable.");

                    if (!fModpackId.isBlank()) {
                        String effectiveModpackVersion = fModpackVersion.isBlank() ? "latest" : fModpackVersion;
                        Files.writeString(fInstallDir.resolve("MODPACK_INFO.txt"),
                                "modpackId=" + fModpackId
                                        + "\nmodpackVersion=" + effectiveModpackVersion
                                        + "\nmcVersion=" + fVersion
                                        + "\n",
                                StandardCharsets.UTF_8);
                    }

                    appendInstallLog(installLog, "Step 11: Pre-generating server config files...");
                    writeServerPropertiesDefaults(fInstallDir, fServerPort);
                    if (supportsBridgeIntegration) {
                        if (useForgeDashBridge) {
                            writeForgeDashPluginConfig(fInstallDir, fBridgePort, fBridgeSecret);
                        } else if (useFabricDashBridge) {
                            writeFabricDashPluginConfig(fInstallDir, fBridgePort, fBridgeSecret);
                        } else {
                            writeDashPluginConfig(fInstallDir, fBridgePort, fBridgeSecret);
                        }
                    }

                    appendInstallLog(installLog, "Step 12: Registering server in database...");
                    String bridgeSecretDb = fBridgeSecret.isBlank() ? null : fBridgeSecret;
                    long serverId = databaseManager.createServer(
                            fName,
                            fInstallDir.toString(),
                            "SCREEN",
                            "./start.sh",
                            fServerPort,
                            fBridgePort,
                            bridgeSecretDb,
                            "127.0.0.1",
                            fBridgePort,
                            effectiveServerType,
                            supportsBridgeIntegration);
                    if (serverId <= 0) {
                        throw new IllegalStateException("Failed to register server in database.");
                    }

                    if (fUserId > 0) {
                        databaseManager.upsertServerPermission(fUserId, serverId, true, true, true);
                    }
                    writeInstallMarker(fInstallDir, effectiveServerType, fVersion);
                    {
                    }

                    appendInstallLog(installLog, "Installation complete! Server directory: " + fInstallDir);
                    if (fStartAfter) {
                        appendInstallLog(installLog, "Starting the server for the first time...");
                        final long startId = serverId;
                        actionExecutor.submit(() -> {
                            startLogPumpForServer(startId);
                            try {
                                ensureJmxMonitoringEnabled(fInstallDir);
                            } catch (Exception jmxEx) {
                                appendConsoleLine(startId, "[NeoDash] JMX setup skipped: " + jmxEx.getMessage());
                            }
                            appendConsoleLine(startId, "[NeoDash] First start after installation.");
                            runRunnerAction(startId, ServerProcessRunner::start, "START", "start after install", fClientIp);
                        });
                    }

                    WebActionLogger.log("SERVER_INSTALL",
                            "serverId=" + serverId
                                    + " name=" + fName
                                    + " type=" + effectiveServerType
                                    + " version=" + fVersion
                                    + " modpack=" + fModpackId
                                    + " bridgePort=" + fBridgePort
                                    + " userId=" + fUserId);
                    warmServerStatesForUser(fUserId);

                    installRedirectByUser.put(fUserId, (fStartAfter ? "/server?id=" + serverId + "&processRunning=1&startupLog=1&message=" : "/?message=") + encodeForQuery(
                            "Server '" + fName + "' installed" + (fStartAfter ? " and starting" : " successfully in " + fInstallDir)));
                    installDoneByUser.put(fUserId, Boolean.TRUE);

                } catch (Throwable ex) {
                    logger.warning("Server installation failed: " + ex.getMessage());
                    String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    appendInstallLog(installLog, "ERROR: " + errMsg);
                    // Clean up the install directory if it was created but left incomplete
                    try {
                        if (Files.isDirectory(fInstallDir)) {
                            try (var walk = Files.walk(fInstallDir)) {
                                walk.sorted(java.util.Comparator.reverseOrder())
                                        .map(Path::toFile)
                                        .forEach(java.io.File::delete);
                            }
                            appendInstallLog(installLog, "Cleaned up partial install directory: " + fInstallDir);
                        }
                    } catch (Exception cleanupEx) {
                        logger.fine("Could not clean up install dir " + fInstallDir + ": " + cleanupEx.getMessage());
                    }
                    installErrorByUser.put(fUserId, errMsg);
                    installDoneByUser.put(fUserId, Boolean.TRUE);
                }
            }, "neodash-install-" + userId);
            installThread.setDaemon(true);
            installThread.start();

            // Respond immediately — JS polls /api/install/progress for completion status
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, 200, "{\"status\":\"started\"}");
        }

        private void sendJsonError(HttpExchange exchange, int status, String message) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            String safe = message == null ? "Request failed." : message;
            sendResponseWithStatus(exchange, status, "{\"error\":\"" + escapeJson(safe) + "\"}");
        }

        private boolean supportsBridgeIntegration(String serverType) {
            if (serverType == null) {
                return false;
            }
            return switch (serverType.toUpperCase(Locale.ROOT)) {
                case "PAPER", "PURPUR", "SPIGOT", "BUKKIT", "FABRIC", "QUILT", "NEOFORGE" -> true;
                default -> false;
            };
        }

        private boolean usesFabricDashBridge(String serverType) {
            if (serverType == null) {
                return false;
            }
            return switch (serverType.toUpperCase(Locale.ROOT)) {
                case "FABRIC", "QUILT" -> true;
                default -> false;
            };
        }

        private boolean usesForgeDashBridge(String serverType) {
            if (serverType == null) {
                return false;
            }
            return "NEOFORGE".equals(serverType.toUpperCase(Locale.ROOT));
        }

        private String bridgePackageLabel(String serverType) {
            if (usesForgeDashBridge(serverType)) {
                return "ForgeDash";
            }
            if (usesFabricDashBridge(serverType)) {
                return "FabricDash";
            }
            return "Dash";
        }

        private boolean requiresBuildTools(String type) {
            String normalized = trimToEmpty(type).toUpperCase(Locale.ROOT);
            return "SPIGOT".equals(normalized) || "BUKKIT".equals(normalized);
        }

        private String resolveJavaBinaryForVersion(String mcVersion) {
            int targetMajor = resolvePreferredJavaMajor(mcVersion);
            String found = HostCheck.findJava(targetMajor);
            if (found != null) {
                return found;
            }
            logger.warning("Installer Java resolver fallback: no Java " + targetMajor
                    + " binary found for Minecraft " + mcVersion + ". Falling back to system 'java'.");
            return "java";
        }

        /** Java for the start script or BuildTools; downloads the matching Temurin JDK when this machine has none. */
        private String provideJava(String mcVersion, boolean compiler, List<String> installLog) throws Exception {
            int major = resolvePreferredJavaMajor(mcVersion);
            String found = compiler ? HostCheck.findJdk(major) : HostCheck.findJava(major);
            if (found == null) {
                appendInstallLog(installLog, "Installing Java " + major + " (Temurin, checksum verified) for Minecraft " + mcVersion + "...");
                try {
                    found = installTemurin(major, compiler);
                } catch (Exception ex) {
                    throw new IOException("Minecraft " + mcVersion + " needs Java " + major + " and it could not be installed: " + rootMessage(ex), ex);
                }
            }
            return found;
        }

        private int resolvePreferredJavaMajor(String version) {
            String normalized = trimToEmpty(version);
            if (!JavaNeed.beyondTable(normalized)) {
                return JavaNeed.major(normalized);
            }
            // Newer than this NeoDash knows: Mojang publishes the Java version of every release.
            return mojangJavaMajors.computeIfAbsent(normalized, v -> {
                try {
                    for (JsonElement el : fetchJsonObject("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json").getAsJsonArray("versions")) {
                        JsonObject entry = el.getAsJsonObject();
                        if (v.equals(entry.get("id").getAsString())) {
                            return JavaNeed.maintained(fetchJsonObject(entry.get("url").getAsString())
                                    .getAsJsonObject("javaVersion").get("majorVersion").getAsInt());
                        }
                    }
                } catch (RuntimeException ex) {
                    logger.warning("Could not look up the Java version of Minecraft " + v + ": " + ex.getMessage());
                    return null; // not remembered, the next call asks again
                }
                return JavaNeed.major(v);
            }) instanceof Integer major ? major : JavaNeed.major(normalized);
        }

        private String buildScreenSessionName(String serverName) {
            String normalized = trimToEmpty(serverName)
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("[^a-z0-9_-]", "-")
                    .replaceAll("-+", "-")
                    .replaceAll("^-|-$", "");
            if (normalized.isBlank()) {
                normalized = "server";
            }
            if (normalized.length() > 24) {
                normalized = normalized.substring(0, 24);
            }
            return "mc-" + normalized;
        }

        private record DownloadSpec(String url, String sha256, String sha1) {
        }

        private record NeoForgeInstallSpec(String version, String installerName, String installerUrl) {
        }

        private void installLatestDashPlugin(Path pluginsDir, List<String> installLog) throws IOException {
            String repo = trimToEmpty(NeoDash.getDashGithubRepo());
            if (repo.isBlank() || "Framepersecond/Dash-Updates".equalsIgnoreCase(repo)) {
                repo = "Framepersecond/Dash";
            }
            String token = trimToEmpty(NeoDash.getDashGithubToken());
            Path target = pluginsDir.resolve("Dash.jar");
            if (useLocalBridgeJar("Dash", "", target, installLog)) return;
            installLatestReleaseJar(repo, token, target, "Dash", "plugins", null, installLog);
        }

        private void installLatestFabricDashPlugin(Path modsDir, String minecraftVersion,
                List<String> installLog) throws IOException {
            String repo = trimToEmpty(NeoDash.getFabricDashGithubRepo());
            if (repo.isBlank()) {
                repo = "Framepersecond/FabricDash";
            }
            String token = trimToEmpty(NeoDash.getFabricDashGithubToken());
            Path target = modsDir.resolve("FabricDash.jar");
            if (useLocalBridgeJar("FabricDash", minecraftVersion, target, installLog)) return;
            installLatestReleaseJar(repo, token, target, "FabricDash", "mods",
                    bridgeAssetKeyword(minecraftVersion), installLog);
        }

        private void installLatestForgeDashPlugin(Path modsDir, String minecraftVersion,
                List<String> installLog) throws IOException {
            String requestedVersion = trimToEmpty(minecraftVersion);
            if (requestedVersion.isBlank() || "latest".equalsIgnoreCase(requestedVersion)) {
                throw new IOException("An exact Minecraft version is required to install ForgeDash for NeoForge.");
            }
            Path target = modsDir.resolve("ForgeDash.jar");
            if (useLocalBridgeJar("ForgeDash", requestedVersion, target, installLog)) return;
            appendInstallLog(installLog, "Step 8: Resolving ForgeDash on Modrinth for NeoForge / Minecraft "
                    + requestedVersion + "...");
            ModrinthService.ProjectJarFile artifact;
            try {
                artifact = modrinthService.getCompatibleProjectJar(
                        DASH_MODRINTH_PROJECT, "neoforge", requestedVersion, "forgedash").orElse(null);
            } catch (IllegalStateException ex) {
                artifact = null;
            }
            if (artifact == null) {
                appendInstallLog(installLog, "Step 8: ForgeDash is not on Modrinth for " + requestedVersion + " yet; trying the GitHub release...");
                installLatestReleaseJar("Framepersecond/ForgeDash", "", target, "ForgeDash", "mods", bridgeAssetKeyword(requestedVersion), installLog);
                return;
            }
            downloadBinary(artifact.downloadUrl(), target,
                    Map.of("Accept", "application/octet-stream"), null, artifact.sha512(), artifact.sha1());
            appendInstallLog(installLog,
                    "Step 8: Installed verified ForgeDash " + artifact.versionLabel()
                            + " for NeoForge / Minecraft " + requestedVersion
                            + " from Modrinth (file=" + safeFileName(artifact.fileName())
                            + ", versionId=" + artifact.versionId() + ", savedAs=" + target.getFileName() + ").");
        }

        /**
         * Maps a Minecraft version onto the keyword our mod release assets are
         * named with (for example {@code fabricdash-mc26.3-4.5.1.jar}). The
         * modern {@code <year>.<release>} scheme gets one artifact per release,
         * so the keyword is derived rather than listed: a new Minecraft release
         * then needs no code change here.
         */
        /** FabricDash needs Fabric API; without it Fabric refuses to start ("Incompatible mods found"). */
        private void ensureFabricApi(Path modsDir, String mcVersion, List<String> installLog) throws IOException {
            try (var files = Files.list(modsDir)) {
                if (files.anyMatch(f -> {
                    String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
                    return n.endsWith(".jar") && (n.startsWith("fabric-api") || n.startsWith("qfapi") || n.startsWith("quilted-fabric-api"));
                })) {
                    appendInstallLog(installLog, "Step 8: Fabric API is already present.");
                    return;
                }
            }
            Optional<Path> local = Optional.empty();
            Path library = bridgeLibrary();
            if (Files.isDirectory(library)) {
                try (var files = Files.list(library)) {
                    local = files.filter(f -> f.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("fabric-api-")
                            && f.getFileName().toString().contains("+" + mcVersion + ".jar")).findFirst();
                }
            }
            if (local.isPresent()) {
                Files.copy(local.get(), modsDir.resolve(local.get().getFileName()), StandardCopyOption.REPLACE_EXISTING);
                appendInstallLog(installLog, "Step 8: Installed Fabric API from the NeoDash bridge library (" + local.get().getFileName() + ").");
                return;
            }
            ModrinthService.ProjectJarFile api = modrinthService.getCompatibleProjectJar("fabric-api", "fabric", mcVersion, "fabric-api")
                    .orElseThrow(() -> new IOException("Fabric API for Minecraft " + mcVersion + " is not on Modrinth yet; FabricDash cannot start without it."));
            Path target = modsDir.resolve(safeFileName(api.fileName()));
            downloadBinary(api.downloadUrl(), target, Map.of("Accept", "application/octet-stream"), null, api.sha512(), api.sha1());
            appendInstallLog(installLog, "Step 8: Installed Fabric API " + api.versionLabel() + " (required by FabricDash).");
        }

        /** Quilt imitates one Fabric loader version. A Fabric API that wants a newer one would stop the server from starting. */
        private void requireQuiltRunsFabricApi(Path installDir, Path modsDir) throws IOException {
            String offered = "";
            Path loaders = installDir.resolve("libraries/org/quiltmc/quilt-loader");
            if (Files.isDirectory(loaders)) {
                try (var files = Files.walk(loaders, 3)) {
                    for (Path jar : files.filter(p -> p.toString().endsWith(".jar")).toList()) offered = quiltFabricLoader(jar);
                }
            }
            if (offered.isBlank()) return;
            List<Path> apis;
            try (var files = Files.list(modsDir)) {
                apis = files.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).matches("fabric-api-.*\\.jar")).toList();
            }
            for (Path api : apis) {
                JsonObject mod = jsonInJar(api, "fabric.mod.json");
                JsonElement need = mod == null || !mod.has("depends") ? null : mod.getAsJsonObject("depends").get("fabricloader");
                Matcher m = Pattern.compile(">=\\s*([0-9][0-9.]*)").matcher(need == null ? "" : need.toString());
                if (m.find() && ManualUpdate.compare(m.group(1), offered) > 0) {
                    Files.deleteIfExists(api);
                    throw new IOException("Quilt does not support the Fabric API of this Minecraft version yet (it offers Fabric loader " + offered + ", needed is "
                            + m.group(1) + "). The server runs without the web panel. Choose Fabric if you want the panel now.");
                }
            }
        }

        private static String quiltFabricLoader(Path jar) throws IOException {
            JsonObject mod = jsonInJar(jar, "quilt.mod.json");
            JsonObject loader = mod == null ? null : mod.getAsJsonObject("quilt_loader");
            if (loader == null || !loader.has("provides")) return "";
            for (JsonElement e : loader.getAsJsonArray("provides")) {
                if (e.isJsonObject() && "fabricloader".equals(e.getAsJsonObject().get("id").getAsString())) return e.getAsJsonObject().get("version").getAsString();
            }
            return "";
        }

        private static JsonObject jsonInJar(Path jar, String entry) throws IOException {
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
                java.util.zip.ZipEntry e = zip.getEntry(entry);
                if (e == null) return null;
                try (InputStream in = zip.getInputStream(e)) {
                    return JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                }
            }
        }

        /** Copies a matching jar from the local bridge library; false when the library has none. */
        private boolean useLocalBridgeJar(String pkg, String mcVersion, Path target, List<String> installLog) throws IOException {
            Optional<Path> local = localBridgeJar(pkg, mcVersion);
            if (local.isEmpty()) return false;
            Files.createDirectories(target.getParent());
            Files.copy(local.get(), target, StandardCopyOption.REPLACE_EXISTING);
            appendInstallLog(installLog, "Step 8: Installed " + pkg + " from the NeoDash bridge library (" + local.get().getFileName() + ").");
            return true;
        }

        private String bridgeAssetKeyword(String minecraftVersion) {
            // Every mod artifact is built for exactly one Minecraft version (fabricdash-mc1.21.11-4.5.jar). Match the
            // whole version plus the separator so 1.21.11 never picks the 1.21 jar and 26.1 never picks 26.1.2.
            return "mc" + trimToEmpty(minecraftVersion).replaceAll("[^0-9.]", "") + "-";
        }

        private void installLatestReleaseJar(String repo, String token, Path target, String packageLabel,
                String destinationLabel, String assetKeyword, List<String> installLog) throws IOException {
            String endpoint = "https://api.github.com/repos/" + repo + "/releases/latest";
            Map<String, String> baseHeaders = Map.of(
                    "User-Agent", GITHUB_INSTALLER_USER_AGENT,
                    "Accept", "application/vnd.github+json");

            JsonObject release;
            boolean usedAuthenticatedRequest = false;
            boolean hasConfiguredToken = isConfiguredGithubToken(token);
            try {
                if (hasConfiguredToken) {
                    release = fetchJsonObject(endpoint, Map.of(
                            "Authorization", "Bearer " + token,
                            "User-Agent", GITHUB_INSTALLER_USER_AGENT,
                            "Accept", "application/vnd.github+json"));
                    usedAuthenticatedRequest = true;
                } else {
                    release = fetchJsonObject(endpoint, baseHeaders);
                }
            } catch (IllegalStateException ex) {
                if (hasConfiguredToken && isHttpStatus(ex, 401)) {
                    logger.warning(
                            "Configured GitHub token is invalid/revoked. Falling back to unauthenticated public API request.");
                    try {
                        release = fetchJsonObject(endpoint, baseHeaders);
                        usedAuthenticatedRequest = false;
                    } catch (IllegalStateException fallbackEx) {
                        if (isHttpStatus(fallbackEx, 403)) {
                            throw new IllegalStateException(
                                    "GitHub API rate limit exceeded. Please wait or update your config with a valid read-only GitHub token.");
                        }
                        throw fallbackEx;
                    }
                } else {
                    if (!hasConfiguredToken && isHttpStatus(ex, 403)) {
                        throw new IllegalStateException(
                                "GitHub API rate limit exceeded. Please wait or update your config with a valid read-only GitHub token.");
                    }
                    throw ex;
                }
            }

            if (!release.has("assets") || !release.get("assets").isJsonArray()) {
                throw new IllegalStateException("No downloadable assets found in latest release for " + repo + ".");
            }

            JsonObject jarAsset = null;
            for (JsonElement element : release.getAsJsonArray("assets")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject asset = element.getAsJsonObject();
                String url = asset.has("browser_download_url") && !asset.get("browser_download_url").isJsonNull()
                        ? asset.get("browser_download_url").getAsString()
                        : "";
                String name = asset.has("name") && !asset.get("name").isJsonNull()
                        ? asset.get("name").getAsString()
                        : "";
                String lowerName = name.toLowerCase(Locale.ROOT);
                if (lowerName.contains("sources") || lowerName.contains("javadoc")) {
                    continue;
                }
                if (assetKeyword != null && !assetKeyword.isBlank()
                        && !lowerName.contains(assetKeyword.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                if (url.toLowerCase(Locale.ROOT).endsWith(".jar") || lowerName.endsWith(".jar")) {
                    jarAsset = asset;
                    break;
                }
            }
            if (jarAsset == null) {
                String expected = assetKeyword == null || assetKeyword.isBlank()
                        ? ".jar"
                        : ".jar containing '" + assetKeyword + "'";
                throw new IllegalStateException("No compatible " + expected
                        + " asset found in latest release for " + repo + ".");
            }

            String downloadUrl = jarAsset.get("browser_download_url").getAsString();
            String expectedSha256 = githubAssetSha256(jarAsset);
            if (expectedSha256 == null) {
                throw new IOException("GitHub release asset for " + packageLabel + " has no valid SHA-256 digest.");
            }
            String assetName = jarAsset.has("name") && !jarAsset.get("name").isJsonNull()
                    ? safeFileName(jarAsset.get("name").getAsString())
                    : target.getFileName().toString();
            Files.createDirectories(target.getParent());
            Map<String, String> downloadHeaders = usedAuthenticatedRequest
                    ? Map.of(
                            "Authorization", "Bearer " + token,
                            "User-Agent", GITHUB_INSTALLER_USER_AGENT,
                            "Accept", "application/octet-stream")
                    : Map.of(
                            "User-Agent", GITHUB_INSTALLER_USER_AGENT,
                            "Accept", "application/octet-stream");
            try {
                downloadBinary(downloadUrl, target, downloadHeaders, expectedSha256);
            } catch (IOException ex) {
                if (usedAuthenticatedRequest && isHttpStatus(ex, 401)) {
                    logger.warning(
                            "Configured GitHub token is invalid/revoked. Falling back to unauthenticated public API request.");
                    Map<String, String> fallbackHeaders = Map.of(
                            "User-Agent", GITHUB_INSTALLER_USER_AGENT,
                            "Accept", "application/octet-stream");
                    try {
                        downloadBinary(downloadUrl, target, fallbackHeaders, expectedSha256);
                    } catch (IOException fallbackEx) {
                        if (isHttpStatus(fallbackEx, 403)) {
                            throw new IOException(
                                    "GitHub API rate limit exceeded. Please wait or update your config with a valid read-only GitHub token.");
                        }
                        throw fallbackEx;
                    }
                } else {
                    if (!usedAuthenticatedRequest && isHttpStatus(ex, 403)) {
                        throw new IOException(
                                "GitHub API rate limit exceeded. Please wait or update your config with a valid read-only GitHub token.");
                    }
                    throw ex;
                }
            }
            appendInstallLog(installLog,
                    "Step 8: Downloaded latest " + packageLabel + " from GitHub release into " + destinationLabel
                            + " directory (asset=" + assetName + ", savedAs=" + target.getFileName() + ").");
        }

        private boolean isConfiguredGithubToken(String candidate) {
            if (candidate == null) {
                return false;
            }
            String value = candidate.trim();
            return !value.isBlank() && !"YOUR_TOKEN_HERE".equals(value) && !"YOUR_PAT_HERE".equals(value);
        }

        private String githubAssetSha256(JsonObject asset) {
            if (asset == null || !asset.has("digest") || asset.get("digest").isJsonNull()) {
                return null;
            }
            String digest = trimToEmpty(asset.get("digest").getAsString()).toLowerCase(Locale.ROOT);
            return digest.matches("sha256:[a-f0-9]{64}") ? digest.substring("sha256:".length()) : null;
        }

        private boolean isHttpStatus(Exception ex, int status) {
            if (ex == null || ex.getMessage() == null) {
                return false;
            }
            String marker = "HTTP " + status + " ";
            return ex.getMessage().contains(marker)
                    || ex.getMessage().contains("HTTP " + status + " from ");
        }

        private void installBuildToolsServerJar(String type, String version, Path installDir, Path serverJar,
                List<String> installLog, String resolvedJdkBinary) throws IOException {
            appendInstallLog(installLog, "Preparing BuildTools workspace...");
            ensureGitInstalled();
            Path buildToolsDir = Files.createTempDirectory(installDir, "buildtools-");
            try {
                buildWithBuildTools(type, version, buildToolsDir, serverJar, installLog, resolvedJdkBinary);
            } finally {
                deleteTree(buildToolsDir); // sources and Maven output, more than 1 GB
            }
        }

        private void deleteTree(Path dir) {
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (IOException | java.io.UncheckedIOException ex) {
                logger.fine("Could not remove " + dir + ": " + ex.getMessage());
            }
        }

        private void buildWithBuildTools(String type, String version, Path buildToolsDir, Path serverJar,
                List<String> installLog, String resolvedJdkBinary) throws IOException {

            Path buildToolsJar = buildToolsDir.resolve("BuildTools.jar");
            String pinnedSha256 = pinnedBuildToolsSha256();
            if (pinnedSha256 == null || !pinnedSha256.trim().matches("(?i)[a-f0-9]{64}")) {
                throw new IOException("Spigot and Bukkit are compiled with BuildTools, which NeoDash only runs after you trusted a specific version. Use \"Trust BuildTools\" on the install page first.");
            }
            appendInstallLog(installLog, "Verifying BuildTools against the trusted SHA-256 " + pinnedSha256.substring(0, 12) + "…");
            try {
                downloadBinary(BUILD_TOOLS_URL, buildToolsJar, Map.of("User-Agent", PAPER_USER_AGENT), pinnedSha256);
            } catch (IOException ex) {
                if (!String.valueOf(ex.getMessage()).contains("SHA-256 verification")) throw ex;
                if (databaseManager != null) databaseManager.setGlobalSetting("buildtools_sha256", ""); // the install page asks again
                throw new IOException("SpigotMC published a new BuildTools since you trusted it. Click \"Check BuildTools\" on the install page, trust the new version and install again.", ex);
            }
            appendInstallLog(installLog, "Running BuildTools (this can take several minutes)...");
            runBuildToolsWithLiveLogs(resolvedJdkBinary, buildToolsDir, version, type, installLog);

            String artifactPrefix = "BUKKIT".equalsIgnoreCase(type) ? "craftbukkit-" : "spigot-";
            Path builtJar = findBuildToolsOutput(buildToolsDir, artifactPrefix, version);
            Files.move(builtJar, serverJar, StandardCopyOption.REPLACE_EXISTING);
        }

        private void runBuildToolsWithLiveLogs(String javaBinary, Path workingDir, String mcVersion, String serverType,
                List<String> installLog) throws IOException {
            List<String> command = new ArrayList<>(List.of(
                    javaBinary,
                    "-jar",
                    "BuildTools.jar",
                    "--rev",
                    mcVersion));
            if ("BUKKIT".equalsIgnoreCase(serverType)) {
                command.addAll(List.of("--compile", "craftbukkit"));
            }
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(workingDir.toFile());
            builder.inheritIO();
            try {
                Process process = builder.start();
                int exitCode = process.waitFor();
                if (exitCode != 0) {
                    Deque<String> tail = readBuildToolsLogTail(workingDir, 40);
                    throw classifyBuildToolsFailure(exitCode, mcVersion, javaBinary, tail);
                }
                appendInstallLog(installLog, "BuildTools finished successfully.");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("BuildTools failed: interrupted while running installer.", ex);
            }
        }

        private Deque<String> readBuildToolsLogTail(Path workingDir, int maxLines) {
            Deque<String> tail = new ArrayDeque<>();
            Path[] candidates = new Path[] {
                    workingDir.resolve("BuildTools.log.txt"),
                    workingDir.resolve("BuildTools.log")
            };
            for (Path candidate : candidates) {
                if (!Files.isRegularFile(candidate)) {
                    continue;
                }
                try (BufferedReader reader = Files.newBufferedReader(candidate, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String trimmed = line.trim();
                        if (trimmed.isBlank()) {
                            continue;
                        }
                        tail.addLast(trimmed);
                        if (tail.size() > maxLines) {
                            tail.removeFirst();
                        }
                    }
                } catch (IOException ignored) {
                }
            }
            return tail;
        }

        private IOException classifyBuildToolsFailure(int exitCode, String mcVersion, String javaBinary,
                Deque<String> tail) {
            String tailText = String.join("\n", tail);
            String lower = tailText.toLowerCase(Locale.ROOT);

            if (lower.contains("requires java versions between")
                    || lower.contains("no compiler is provided")
                    || lower.contains("unsupported class file major version")
                    || lower.contains("java version") && lower.contains("required")) {
                int requiredJava = resolvePreferredJavaMajor(mcVersion);
                String currentJava = detectJavaRuntimeLabel(javaBinary);
                return new IOException("BuildTools failed: Java version mismatch. Minecraft " + mcVersion
                        + " requires Java " + requiredJava + ", but found " + currentJava + ".");
            }

            if (lower.contains("git")
                    && (lower.contains("not found")
                            || lower.contains("fatal:")
                            || lower.contains("repository")
                            || lower.contains("unable to access"))) {
                return new IOException("BuildTools failed: Git not found or repository error.");
            }

            return new IOException("BuildTools failed with exit code " + exitCode + ". Check terminal for details.");
        }

        private String detectJavaRuntimeLabel(String javaBinary) {
            ProcessBuilder builder = new ProcessBuilder(javaBinary, "-version");
            builder.redirectErrorStream(true);
            try {
                Process process = builder.start();
                String firstLine = "";
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    firstLine = trimToEmpty(reader.readLine());
                }
                process.waitFor();
                if (!firstLine.isBlank()) {
                    return javaBinary + " (" + firstLine + ")";
                }
            } catch (Exception ignored) {
            }
            return javaBinary;
        }

        private void ensureGitInstalled() throws IOException {
            try {
                runCommand(List.of("git", "--version"), null, "git check failed");
            } catch (Exception ex) {
                throw new IOException("Spigot and Bukkit are built from source, which needs git. Install it (sudo apt install git) and try again.", ex);
            }
        }

        private Path findBuildToolsOutput(Path buildToolsDir, String artifactPrefix, String version) throws IOException {
            String expectedName = artifactPrefix + version + ".jar";
            Path exact = buildToolsDir.resolve(expectedName);
            if (Files.exists(exact)) {
                return exact;
            }
            try (java.util.stream.Stream<Path> stream = Files.list(buildToolsDir)) {
                Optional<Path> prefixed = stream
                        .filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).startsWith(artifactPrefix))
                        .max(Comparator.comparing(path -> path.getFileName().toString()));
                if (prefixed.isPresent()) {
                    return prefixed.get();
                }
            }
            try (java.util.stream.Stream<Path> stream = Files.list(buildToolsDir)) {
                return stream
                        .filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .filter(path -> {
                            String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
                            return lower.contains("spigot") || lower.contains("craftbukkit");
                        })
                        .max(Comparator.comparing(path -> path.getFileName().toString()))
                        .orElseThrow(() -> new IllegalStateException(
                                "BuildTools did not produce expected artifact " + expectedName + "."));
            }
        }

        private void downloadBinary(String url, Path target, Map<String, String> headers, String expectedSha256)
                throws IOException {
            downloadBinary(url, target, headers, expectedSha256, null, null);
        }

        private void downloadBinary(String url, Path target, Map<String, String> headers, String expectedSha256,
                String expectedSha512) throws IOException {
            downloadBinary(url, target, headers, expectedSha256, expectedSha512, null);
        }

        private void downloadBinary(String url, Path target, Map<String, String> headers, String expectedSha256,
                String expectedSha512, String expectedSha1) throws IOException {
            Path parent = target.toAbsolutePath().normalize().getParent();
            if (parent == null) {
                throw new IOException("Download target must have a parent directory.");
            }
            Files.createDirectories(parent);
            Path temporary = Files.createTempFile(parent, ".neodash-download-", ".tmp");
            URI current = validatePublicHttpsUri(url);
            String originalHost = current.getHost();
            try {
                for (int redirects = 0; redirects <= 5; redirects++) {
                    validatePublicDestination(current);
                    HttpURLConnection connection = (HttpURLConnection) current.toURL().openConnection();
                    connection.setInstanceFollowRedirects(false);
                    connection.setRequestMethod("GET");
                    connection.setConnectTimeout(12_000);
                    connection.setReadTimeout(300_000);
                    connection.setRequestProperty("User-Agent", PAPER_USER_AGENT);
                    for (Map.Entry<String, String> header : headers.entrySet()) {
                        if (!"authorization".equalsIgnoreCase(header.getKey())
                                || originalHost.equalsIgnoreCase(current.getHost())) {
                            connection.setRequestProperty(header.getKey(), header.getValue());
                        }
                    }
                    try {
                        int status = connection.getResponseCode();
                        if (status >= 300 && status < 400) {
                            String location = connection.getHeaderField("Location");
                            if (location == null || location.isBlank() || redirects == 5) {
                                throw new IOException("Download redirect was missing or exceeded the limit.");
                            }
                            current = validatePublicHttpsUri(current.resolve(location).toString());
                            continue;
                        }
                        if (status < 200 || status >= 300) {
                            String body = readErrorBody(connection);
                            throw new IOException("HTTP " + status + " from " + current
                                    + (body.isBlank() ? "" : " - " + body));
                        }
                        long maxBytes = 512L * 1024L * 1024L;
                        if (connection.getContentLengthLong() > maxBytes) {
                            throw new IOException("Download exceeds the 512 MiB limit.");
                        }
                        try (InputStream input = connection.getInputStream();
                                OutputStream output = Files.newOutputStream(temporary,
                                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                            byte[] buffer = new byte[32 * 1024];
                            long total = 0L;
                            int read;
                            while ((read = input.read(buffer)) != -1) {
                                total += read;
                                if (total > maxBytes) {
                                    throw new IOException("Download exceeds the 512 MiB limit.");
                                }
                                output.write(buffer, 0, read);
                            }
                        }
                    } finally {
                        connection.disconnect();
                    }
                    verifyExpectedDigest(temporary, "SHA-256", expectedSha256, 64);
                    verifyExpectedDigest(temporary, "SHA-512", expectedSha512, 128);
                    verifyExpectedDigest(temporary, "SHA-1", expectedSha1, 40);
                    if (target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                        try (ZipFile jar = new ZipFile(temporary.toFile())) {
                            if (!jar.entries().hasMoreElements()) {
                                throw new IOException("Downloaded JAR archive is empty.");
                            }
                        }
                    }
                    try {
                        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException ignored) {
                        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                    return;
                }
                throw new IOException("Download exceeded the redirect limit.");
            } finally {
                Files.deleteIfExists(temporary);
            }
        }

        private URI validatePublicHttpsUri(String rawUrl) throws IOException {
            try {
                URI uri = URI.create(trimToEmpty(rawUrl));
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                        || uri.getUserInfo() != null || uri.getFragment() != null
                        || (uri.getPort() != -1 && uri.getPort() != 443)) {
                    throw new IOException("Only public HTTPS download URLs on port 443 are allowed.");
                }
                return uri;
            } catch (IllegalArgumentException ex) {
                throw new IOException("Invalid download URL.", ex);
            }
        }

        private void validatePublicDestination(URI uri) throws IOException {
            InetAddress[] addresses = InetAddress.getAllByName(uri.getHost());
            if (addresses.length == 0) {
                throw new IOException("Download host did not resolve.");
            }
            for (InetAddress address : addresses) {
                if (!isPublicAddress(address)) {
                    throw new IOException("Download host resolves to a local or reserved network.");
                }
            }
        }

        private boolean isPublicAddress(InetAddress address) {
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress() || address.isMulticastAddress()) {
                return false;
            }
            byte[] bytes = address.getAddress();
            if (bytes.length == 4) {
                int first = bytes[0] & 0xff;
                int second = bytes[1] & 0xff;
                return first != 0 && first != 127 && first < 224
                        && !(first == 100 && second >= 64 && second <= 127)
                        && !(first == 198 && (second == 18 || second == 19));
            }
            return bytes.length != 16 || (bytes[0] & 0xfe) != 0xfc;
        }

        private void verifyExpectedDigest(Path file, String algorithm, String expected, int hexLength)
                throws IOException {
            String normalized = trimToEmpty(expected).toLowerCase(Locale.ROOT);
            if (normalized.isBlank()) {
                return;
            }
            if (!normalized.matches("[a-f0-9]{" + hexLength + "}")) {
                throw new IOException("Invalid expected " + algorithm + " digest.");
            }
            try {
                MessageDigest digest = MessageDigest.getInstance(algorithm);
                try (InputStream input = Files.newInputStream(file)) {
                    byte[] buffer = new byte[32 * 1024];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        digest.update(buffer, 0, read);
                    }
                }
                String actual = java.util.HexFormat.of().formatHex(digest.digest());
                if (!MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII),
                        normalized.getBytes(StandardCharsets.US_ASCII))) {
                    throw new IOException("Downloaded artifact failed " + algorithm + " verification.");
                }
            } catch (NoSuchAlgorithmException ex) {
                throw new IOException(algorithm + " is unavailable.", ex);
            }
        }

        private String extractSha256(JsonObject node) {
            if (node == null) {
                return null;
            }
            if (node.has("sha256") && !node.get("sha256").isJsonNull()) {
                return node.get("sha256").getAsString();
            }
            if (node.has("checksum") && !node.get("checksum").isJsonNull()) {
                return node.get("checksum").getAsString();
            }
            if (node.has("checksums") && node.get("checksums").isJsonObject()) {
                JsonObject checksums = node.getAsJsonObject("checksums");
                if (checksums.has("sha256") && !checksums.get("sha256").isJsonNull()) {
                    return checksums.get("sha256").getAsString();
                }
            }
            return null;
        }

        private String extractSha1(JsonObject node) {
            if (node == null) {
                return null;
            }
            if (node.has("sha1") && !node.get("sha1").isJsonNull()) {
                return node.get("sha1").getAsString();
            }
            if (node.has("hashes") && node.get("hashes").isJsonObject()) {
                JsonObject hashes = node.getAsJsonObject("hashes");
                if (hashes.has("sha1") && !hashes.get("sha1").isJsonNull()) {
                    return hashes.get("sha1").getAsString();
                }
            }
            if (node.has("checksums") && node.get("checksums").isJsonObject()) {
                JsonObject checksums = node.getAsJsonObject("checksums");
                if (checksums.has("sha1") && !checksums.get("sha1").isJsonNull()) {
                    return checksums.get("sha1").getAsString();
                }
            }
            return null;
        }

        private void writeDashPluginConfig(Path installDir, Integer bridgePort, String bridgeSecret)
                throws IOException {
            if (bridgePort == null) {
                throw new IllegalArgumentException("Bridge Port is required.");
            }
            bridgeSecret = bridgeSecret == null ? "" : bridgeSecret;
            String dashRepo = trimToEmpty(NeoDash.getDashGithubRepo());
            if (dashRepo.isBlank() || "Framepersecond/Dash-Updates".equalsIgnoreCase(dashRepo)) {
                dashRepo = "Framepersecond/Dash";
            }
            Path configPath = installDir.toAbsolutePath().normalize()
                    .resolve("plugins")
                    .resolve("Dash")
                    .resolve("config.yml")
                    .toAbsolutePath()
                    .normalize();
            try {
                Path parent = configPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                YamlConfiguration config = new YamlConfiguration();

                config.set("port", bridgePort);
                config.set("bridge.enabled", true);
                config.set("bridge.secret", bridgeSecret);
                config.set("updater.github-token", "");
                config.set("updater.github-repo", dashRepo);

                // Cleanup legacy duplicate/root keys so only bridge/updater blocks hold these values.
                config.set("bridge-secret", null);
                config.set("github-token", null);
                config.set("github-repo", null);

                Files.writeString(configPath, config.saveToString(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                e.printStackTrace();
                throw e;
            }
        }

        private void writeFabricDashPluginConfig(Path installDir, Integer bridgePort, String bridgeSecret)
                throws IOException {
            if (bridgePort == null) {
                throw new IllegalArgumentException("Bridge Port is required.");
            }
            bridgeSecret = bridgeSecret == null ? "" : bridgeSecret;
            String repo = trimToEmpty(NeoDash.getFabricDashGithubRepo());
            if (repo.isBlank()) {
                repo = "Framepersecond/FabricDash";
            }
            Path configPath = installDir.toAbsolutePath().normalize()
                    .resolve("config")
                    .resolve("fabricdash") // FabricDash reads config/<mod id>/ (case matters on Linux)
                    .resolve("config.yml")
                    .toAbsolutePath()
                    .normalize();
            try {
                Path parent = configPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                YamlConfiguration config = new YamlConfiguration();
                config.set("port", bridgePort);
                config.set("bridge.enabled", true);
                config.set("bridge.secret", bridgeSecret);
                config.set("bridge.master_url", "");
                config.set("updater.github-token", "");
                config.set("updater.github-repo", repo);
                Files.writeString(configPath, config.saveToString(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                e.printStackTrace();
                throw e;
            }
        }

        private void writeForgeDashPluginConfig(Path installDir, Integer bridgePort, String bridgeSecret)
                throws IOException {
            if (bridgePort == null) {
                throw new IllegalArgumentException("Bridge Port is required.");
            }
            bridgeSecret = bridgeSecret == null ? "" : bridgeSecret;
            String repo = trimToEmpty(NeoDash.getForgeDashGithubRepo());
            if (repo.isBlank()) {
                repo = "Framepersecond/ForgeDash";
            }
            Path configPath = installDir.toAbsolutePath().normalize()
                    .resolve("config")
                    .resolve("forgedash")
                    .resolve("config.yml")
                    .toAbsolutePath()
                    .normalize();
            try {
                Path parent = configPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                YamlConfiguration config = new YamlConfiguration();
                config.set("port", bridgePort);
                config.set("bridge.enabled", true);
                config.set("bridge.secret", bridgeSecret);
                config.set("bridge.master_url", "");
                config.set("updater.github-repo", repo);
                config.set("updater.asset-keyword", "forgedash");
                Files.writeString(configPath, config.saveToString(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                e.printStackTrace();
                throw e;
            }
        }

        private void writeNeoForgeJvmArgs(Path installDir, int ramMb) throws IOException {
            int minRamMb = Math.min(Math.max(512, ramMb), 2048);
            String content = "-Xms" + minRamMb + "M\n"
                    + "-Xmx" + ramMb + "M\n"
                    + "-Dneodash.server.dir=\"" + installDir.toAbsolutePath().normalize() + "\"\n";
            Files.writeString(installDir.resolve("user_jvm_args.txt"), content, StandardCharsets.UTF_8);
        }

        private void appendInstallLog(List<String> installLog, String line) {
            if (installLog == null || line == null || line.isBlank()) {
                return;
            }
            installLog.add(line);
        }

        private String detectLinuxDistro() {
            StringBuilder output = new StringBuilder();
            try {
                Process process = Runtime.getRuntime().exec(new String[] { "cat", "/etc/os-release" });
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        output.append(line).append('\n');
                    }
                }
                process.waitFor(2, TimeUnit.SECONDS);
            } catch (Exception ex) {
                logger.fine("Unable to read /etc/os-release: " + ex.getMessage());
            }

            String raw = output.toString();
            for (String line : raw.split("\\R")) {
                if (line.startsWith("PRETTY_NAME=")) {
                    return line.substring("PRETTY_NAME=".length()).replace("\"", "").trim();
                }
            }
            return raw.isBlank() ? "Unknown Linux" : raw.lines().findFirst().orElse("Unknown Linux");
        }

        private void installBaseServerBinary(String type, String version, Path installDir, Path serverJar,
                List<String> installLog, String resolvedJavaBinary) throws IOException {
            String normalizedType = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
            switch (normalizedType) {
                case "PAPER" -> {
                    appendInstallLog(installLog, "Fetching from official PAPER API...");
                    downloadOfficialServerJar(version, resolveOfficialPaperDownloadSpec(version), serverJar);
                }
                case "PURPUR" -> {
                    appendInstallLog(installLog, "Fetching from official PURPUR API...");
                    downloadOfficialServerJar(version, resolveOfficialPurpurDownloadSpec(version), serverJar);
                }
                case "FABRIC" -> {
                    appendInstallLog(installLog, "Fetching from official FABRIC API...");
                    Path fabricJar = installDir.resolve("fabric-server.jar");
                    downloadOfficialServerJar(version, resolveOfficialFabricServerSpec(version), fabricJar);
                    Files.move(fabricJar, serverJar, StandardCopyOption.REPLACE_EXISTING);
                }
                case "QUILT" -> {
                    appendInstallLog(installLog, "Fetching the official Quilt installer...");
                    installQuiltServer(version, installDir, installLog, resolvedJavaBinary);
                }
                case "NEOFORGE" -> {
                    appendInstallLog(installLog, "Fetching NeoForge installer metadata...");
                    installNeoForgeServer(version, installDir, installLog, resolvedJavaBinary);
                }
                case "VANILLA" -> {
                    appendInstallLog(installLog, "Fetching from official VANILLA API...");
                    downloadOfficialServerJar(version, resolveOfficialVanillaServerSpec(version), serverJar);
                }
                case "SPIGOT" -> {
                    appendInstallLog(installLog, "Building SPIGOT server with BuildTools...");
                    installBuildToolsServerJar("SPIGOT", version, installDir, serverJar, installLog,
                            resolvedJavaBinary);
                }
                case "BUKKIT" -> {
                    appendInstallLog(installLog, "Building BUKKIT server with BuildTools...");
                    installBuildToolsServerJar("BUKKIT", version, installDir, serverJar, installLog,
                            resolvedJavaBinary);
                }
                default -> throw new IOException("No official download source configured for " + normalizedType);
            }
        }

        private void installNeoForgeServer(String mcVersion, Path installDir, List<String> installLog,
                String resolvedJavaBinary) throws IOException {
            NeoForgeInstallSpec spec = resolveNeoForgeInstallSpec(mcVersion);
            Path installer = installDir.resolve(spec.installerName());
            appendInstallLog(installLog, "NeoForge " + spec.version() + " selected for Minecraft " + mcVersion
                    + (isPrereleaseLoaderVersion(spec.version())
                            ? " (no stable NeoForge build exists for this Minecraft version yet)."
                            : "."));
            Path checksumFile = Files.createTempFile(installDir, ".neoforge-installer-", ".sha256");
            String expectedSha256;
            try {
                downloadBinary(spec.installerUrl() + ".sha256", checksumFile,
                        Map.of("User-Agent", PAPER_USER_AGENT), null);
                if (Files.size(checksumFile) > 1024L) {
                    throw new IOException("NeoForge checksum response is unexpectedly large.");
                }
                String checksum = Files.readString(checksumFile, StandardCharsets.US_ASCII).trim();
                expectedSha256 = checksum.split("\\s+", 2)[0];
                if (!expectedSha256.matches("(?i)[a-f0-9]{64}")) {
                    throw new IOException("NeoForge installer has no valid SHA-256 checksum.");
                }
            } finally {
                Files.deleteIfExists(checksumFile);
            }
            downloadBinary(spec.installerUrl(), installer, Map.of("User-Agent", PAPER_USER_AGENT), expectedSha256);
            runNeoForgeInstaller(installer, installDir, installLog, resolvedJavaBinary);
        }

        private void runNeoForgeInstaller(Path installer, Path installDir, List<String> installLog,
                String resolvedJavaBinary) {
            appendInstallLog(installLog, "Running NeoForge server installer...");
            runCommandWithLiveLogs(List.of(resolvedJavaBinary, "-jar", installer.getFileName().toString(), "--installServer"),
                    installDir, "NeoForge installer failed", installLog);
            if (!Files.isRegularFile(installDir.resolve("run.sh"))) {
                throw new IllegalStateException("NeoForge installer did not create run.sh.");
            }
            try {
                Files.deleteIfExists(installer);
                Files.deleteIfExists(installDir.resolve(installer.getFileName() + ".log"));
            } catch (IOException ignored) {
                // leftovers only cost a few megabytes
            }
            runCommand(List.of("chmod", "+x", installDir.resolve("run.sh").toString()), null,
                    "Failed to set run.sh executable");
        }

        /**
         * Picks the NeoForge build for a Minecraft version. Stable builds win,
         * but a freshly released Minecraft version has only betas for a while
         * (26.3 had no stable NeoForge build at all on release), so rather than
         * failing the install we fall back to the newest prerelease and say so
         * in the install log.
         */
        private NeoForgeInstallSpec resolveNeoForgeInstallSpec(String mcVersion) {
            String prefix = resolveNeoForgeVersionPrefix(mcVersion);
            List<String> candidates = fetchMavenVersions(NEOFORGE_MAVEN_BASE,
                    Pattern.compile(Pattern.quote(prefix) + "\\d+(?:[-.][A-Za-z0-9]+)?"));
            List<String> stable = new ArrayList<>();
            List<String> prerelease = new ArrayList<>();
            for (String candidate : candidates) {
                if (isPrereleaseLoaderVersion(candidate)) {
                    prerelease.add(candidate);
                } else {
                    stable.add(candidate);
                }
            }
            Optional<String> latest = stable.stream().max(this::compareNeoForgeVersions);
            if (latest.isEmpty()) {
                latest = prerelease.stream().max(this::compareNeoForgeVersions);
            }
            if (latest.isPresent()) {
                String version = latest.get();
                String installerName = "neoforge-" + version + "-installer.jar";
                return new NeoForgeInstallSpec(version, installerName,
                        NEOFORGE_MAVEN_BASE + "/" + version + "/" + installerName);
            }

            Optional<NeoForgeInstallSpec> legacy = resolveLegacyNeoForgeInstallSpec(mcVersion);
            if (legacy.isPresent()) {
                return legacy.get();
            }
            throw new IllegalStateException(
                    "No NeoForge version found for Minecraft " + mcVersion + " (prefix " + prefix + ").");
        }

        /**
         * Lists the versions of a Maven artifact whose id matches {@code pattern}.
         *
         * <p>Reads {@code maven-metadata.xml} rather than scraping the repository's
         * HTML index: the index is not a complete listing — NeoForge's 26.3 builds,
         * for instance, are absent from it while being present in the metadata and
         * downloadable — so scraping silently loses whole Minecraft versions. The
         * index is still tried as a fallback in case the metadata is unreachable.
         */
        private List<String> fetchMavenVersions(String artifactBaseUrl, Pattern pattern) {
            List<String> versions = new ArrayList<>();
            try {
                String metadata = fetchText(artifactBaseUrl + "/maven-metadata.xml",
                        Map.of("User-Agent", PAPER_USER_AGENT));
                Matcher entries = MAVEN_METADATA_VERSION_PATTERN.matcher(metadata);
                while (entries.find()) {
                    String version = entries.group(1).trim();
                    if (pattern.matcher(version).matches()) {
                        versions.add(version);
                    }
                }
            } catch (RuntimeException ex) {
                logger.warning("Could not read " + artifactBaseUrl + "/maven-metadata.xml: " + ex.getMessage());
            }
            if (!versions.isEmpty()) {
                return versions;
            }
            try {
                String html = fetchText(artifactBaseUrl + "/", Map.of("User-Agent", PAPER_USER_AGENT));
                Matcher matcher = Pattern.compile(pattern.pattern() + "/").matcher(html);
                while (matcher.find()) {
                    String candidate = matcher.group();
                    versions.add(candidate.substring(0, candidate.length() - 1));
                }
            } catch (RuntimeException ex) {
                logger.warning("Could not read the " + artifactBaseUrl + " index: " + ex.getMessage());
            }
            return versions;
        }

        /** True for NeoForge/Forge builds that are not a finished release. */
        private boolean isPrereleaseLoaderVersion(String version) {
            String lower = trimToEmpty(version).toLowerCase(Locale.ROOT);
            return lower.contains("beta") || lower.contains("alpha") || lower.contains("-rc")
                    || lower.contains("snapshot") || lower.contains("-pre");
        }

        private Optional<NeoForgeInstallSpec> resolveLegacyNeoForgeInstallSpec(String mcVersion) {
            String normalizedMcVersion = trimToEmpty(mcVersion);
            if (normalizedMcVersion.isBlank()) {
                return Optional.empty();
            }
            List<String> candidates = fetchMavenVersions(NEOFORGE_LEGACY_MAVEN_BASE,
                    Pattern.compile(Pattern.quote(normalizedMcVersion + "-") + "\\d+\\.\\d+\\.\\d+(?:[-.][A-Za-z0-9]+)?"));
            List<String> stable = new ArrayList<>();
            List<String> prerelease = new ArrayList<>();
            for (String candidate : candidates) {
                if (isPrereleaseLoaderVersion(candidate)) {
                    prerelease.add(candidate);
                } else {
                    stable.add(candidate);
                }
            }
            return (stable.isEmpty() ? prerelease : stable).stream()
                    .max(this::compareNeoForgeVersions)
                    .map(version -> {
                        String installerName = "forge-" + version + "-installer.jar";
                        return new NeoForgeInstallSpec(version, installerName,
                                NEOFORGE_LEGACY_MAVEN_BASE + "/" + version + "/" + installerName);
                    });
        }

        private String resolveNeoForgeVersionPrefix(String mcVersion) {
            Matcher modern = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?.*")
                    .matcher(trimToEmpty(mcVersion));
            if (modern.matches()) {
                int major = parseIntOrZero(modern.group(1));
                if (major >= 26) {
                    // NeoForge 26.x builds carry the full Minecraft version: MC 26.1.2 -> 26.1.2.x, MC 26.3 -> 26.3.0.x.
                    return modern.group(1) + "." + modern.group(2) + "." + (modern.group(3) == null ? "0" : modern.group(3)) + ".";
                }
            }
            Matcher matcher = Pattern.compile("^1\\.(\\d+)(?:\\.(\\d+))?.*").matcher(trimToEmpty(mcVersion));
            if (!matcher.matches()) {
                throw new IllegalArgumentException("NeoForge requires a Minecraft version like 26.2 or 1.21.1.");
            }
            String minor = matcher.group(1);
            String patch = matcher.group(2) == null ? "0" : matcher.group(2);
            return minor + "." + patch + ".";
        }

        private int compareNeoForgeVersions(String left, String right) {
            String[] a = left.split("[.-]");
            String[] b = right.split("[.-]");
            int max = Math.max(a.length, b.length);
            for (int i = 0; i < max; i++) {
                int ai = i < a.length ? parseIntOrZero(a[i]) : 0;
                int bi = i < b.length ? parseIntOrZero(b[i]) : 0;
                int cmp = Integer.compare(ai, bi);
                if (cmp != 0) {
                    return cmp;
                }
            }
            return left.compareToIgnoreCase(right);
        }

        private int parseIntOrZero(String value) {
            try {
                return Integer.parseInt(value.replaceAll("[^0-9].*$", ""));
            } catch (Exception ignored) {
                return 0;
            }
        }

        private void runCommandWithLiveLogs(List<String> command, Path workingDir, String errorPrefix,
                List<String> installLog) {
            try {
                ProcessBuilder builder = new ProcessBuilder(command);
                if (workingDir != null) {
                    builder.directory(workingDir.toFile());
                }
                builder.redirectErrorStream(true);
                Process process = builder.start();
                Deque<String> tail = new ArrayDeque<>();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String trimmed = line.trim();
                        if (trimmed.isBlank()) {
                            continue;
                        }
                        tail.addLast(trimmed);
                        if (tail.size() > 20) {
                            tail.removeFirst();
                        }
                        appendInstallLog(installLog, trimmed);
                    }
                }
                int exit = process.waitFor();
                if (exit != 0) {
                    String detail = tail.isEmpty() ? "exit code " + exit : String.join("; ", tail);
                    throw new IllegalStateException(errorPrefix + ": " + detail);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(errorPrefix + ": interrupted", ex);
            } catch (IOException ex) {
                throw new IllegalStateException(errorPrefix + ": " + ex.getMessage(), ex);
            }
        }

        private void downloadOfficialServerJar(String version, DownloadSpec spec, Path target) throws IOException {
            try {
                downloadBinary(spec.url(), target, Map.of(), spec.sha256(), null, spec.sha1());
            } catch (Exception ex) {
                String detail = trimToEmpty(ex.getMessage());
                if (detail.isBlank()) {
                    detail = "Version " + version + " not found on official API.";
                }
                throw new IOException(detail, ex);
            }
        }

        private DownloadSpec resolveOfficialPaperDownloadSpec(String version) {
            String buildsEndpoint = "https://fill.papermc.io/v3/projects/paper/versions/"
                    + encodeForQuery(version) + "/builds";
            JsonElement buildsRoot = fetchJsonElement(buildsEndpoint, Map.of("User-Agent", PAPER_USER_AGENT));
            JsonArray builds = buildsRoot.isJsonArray()
                    ? buildsRoot.getAsJsonArray()
                    : buildsRoot.isJsonObject() && buildsRoot.getAsJsonObject().has("builds")
                            && buildsRoot.getAsJsonObject().get("builds").isJsonArray()
                                    ? buildsRoot.getAsJsonObject().getAsJsonArray("builds")
                                    : null;
            if (builds == null) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }

            // Prefer a stable build, but a Minecraft version that has only just
            // released carries experimental Paper builds for a while (26.3 was
            // ALPHA-only on release day). Falling back to the newest build of any
            // channel keeps the installer usable instead of refusing the version
            // outright; the caller logs which channel was taken.
            JsonObject latestStable = null;
            JsonObject latestAnyChannel = null;
            for (JsonElement buildElement : builds) {
                if (!buildElement.isJsonObject()) {
                    continue;
                }
                JsonObject buildObj = buildElement.getAsJsonObject();
                if (!buildObj.has("id") || buildObj.get("id").isJsonNull()) {
                    continue;
                }
                if (latestAnyChannel == null || comparePaperBuildNumber(buildObj, latestAnyChannel) > 0) {
                    latestAnyChannel = buildObj;
                }
                if (!isPaperStableBuild(buildObj)) {
                    continue;
                }
                if (latestStable == null || comparePaperBuildNumber(buildObj, latestStable) > 0) {
                    latestStable = buildObj;
                }
            }
            JsonObject selected = latestStable != null ? latestStable : latestAnyChannel;
            if (selected == null) {
                throw new IllegalStateException("Version " + version + " has no downloadable Paper build.");
            }
            if (latestStable == null) {
                logger.info("Paper " + version + " has no stable build yet; using the newest "
                        + paperBuildChannel(selected) + " build.");
            }

            int buildNumber = selected.get("id").getAsInt();
            JsonObject downloads = selected.has("downloads") && selected.get("downloads").isJsonObject()
                    ? selected.getAsJsonObject("downloads")
                    : null;
            JsonObject app = downloads != null && downloads.has("server:default")
                    && downloads.get("server:default").isJsonObject()
                    ? downloads.getAsJsonObject("server:default")
                    : null;
            if (app == null || !app.has("url") || app.get("url").isJsonNull()) {
                throw new IllegalStateException("Paper " + version + " build " + buildNumber
                        + " has no server download.");
            }
            String sha256 = app != null ? extractSha256(app) : null;
            String url = app.get("url").getAsString();
            return new DownloadSpec(url, sha256, app == null ? null : extractSha1(app));
        }

        private boolean isPaperStableBuild(JsonObject buildObj) {
            if (!buildObj.has("id") || buildObj.get("id").isJsonNull()) {
                return false;
            }
            return "stable".equalsIgnoreCase(paperBuildChannel(buildObj));
        }

        private String paperBuildChannel(JsonObject buildObj) {
            return buildObj != null && buildObj.has("channel") && !buildObj.get("channel").isJsonNull()
                    ? buildObj.get("channel").getAsString()
                    : "";
        }

        private int comparePaperBuildNumber(JsonObject left, JsonObject right) {
            int leftBuild = left.has("id") ? left.get("id").getAsInt() : -1;
            int rightBuild = right.has("id") ? right.get("id").getAsInt() : -1;
            return Integer.compare(leftBuild, rightBuild);
        }

        private DownloadSpec resolveOfficialPurpurDownloadSpec(String version) {
            String endpoint = "https://api.purpurmc.org/v2/purpur/" + encodeForQuery(version) + "/latest";
            JsonObject latest = fetchJsonObject(endpoint, Map.of("User-Agent", PAPER_USER_AGENT));
            String downloadUrl = "https://api.purpurmc.org/v2/purpur/" + encodeForQuery(version) + "/latest/download";
            return new DownloadSpec(downloadUrl, extractSha256(latest), extractSha1(latest));
        }

        private DownloadSpec resolveOfficialFabricServerSpec(String version) {
            JsonElement root = fetchJsonElement(
                    "https://meta.fabricmc.net/v2/versions/loader/" + encodeForQuery(version),
                    Map.of("User-Agent", PAPER_USER_AGENT));
            if (!root.isJsonArray()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }

            JsonArray entries = root.getAsJsonArray();
            if (entries.isEmpty() || !entries.get(0).isJsonObject()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }

            JsonObject first = entries.get(0).getAsJsonObject();
            for (JsonElement entry : entries) {
                JsonObject candidate = entry.getAsJsonObject();
                if (candidate.has("loader") && candidate.getAsJsonObject("loader").has("stable")
                        && candidate.getAsJsonObject("loader").get("stable").getAsBoolean()) {
                    first = candidate;
                    break;
                }
            }
            if (!first.has("loader") || !first.get("loader").isJsonObject()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }
            JsonObject loader = first.getAsJsonObject("loader");
            if (!loader.has("version") || loader.get("version").isJsonNull()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }
            String loaderVersion = loader.get("version").getAsString();

            JsonElement installersRoot = fetchJsonElement(
                    "https://meta.fabricmc.net/v2/versions/installer",
                    Map.of("User-Agent", PAPER_USER_AGENT));
            if (!installersRoot.isJsonArray() || installersRoot.getAsJsonArray().isEmpty()
                    || !installersRoot.getAsJsonArray().get(0).isJsonObject()) {
                throw new IllegalStateException("Unable to resolve Fabric installer version from official API.");
            }
            JsonObject installerObj = installersRoot.getAsJsonArray().get(0).getAsJsonObject();
            if (!installerObj.has("version") || installerObj.get("version").isJsonNull()) {
                throw new IllegalStateException("Unable to resolve Fabric installer version from official API.");
            }
            String installerVersion = installerObj.get("version").getAsString();
            String url = "https://meta.fabricmc.net/v2/versions/loader/"
                    + encodeForQuery(version)
                    + "/" + encodeForQuery(loaderVersion)
                    + "/" + encodeForQuery(installerVersion)
                    + "/server/jar";
            return new DownloadSpec(url, extractSha256(first), extractSha1(first));
        }

        /** Quilt has no prebuilt server jar: run the official quilt-installer, which fetches the vanilla server too. */
        private void installQuiltServer(String mcVersion, Path installDir, List<String> installLog, String javaBinary) throws IOException {
            JsonElement loaders = fetchJsonElement("https://meta.quiltmc.org/v3/versions/loader/" + encodeForQuery(mcVersion), Map.of("User-Agent", PAPER_USER_AGENT));
            if (!loaders.isJsonArray() || loaders.getAsJsonArray().isEmpty()) {
                throw new IllegalStateException("Quilt does not support Minecraft " + mcVersion + " yet.");
            }
            String best = null;
            String newestAny = null;
            for (JsonElement e : loaders.getAsJsonArray()) {
                String v = e.getAsJsonObject().getAsJsonObject("loader").get("version").getAsString();
                if (newestAny == null || ManualUpdate.compare(v, newestAny) > 0) newestAny = v;
                if (!v.contains("-") && (best == null || ManualUpdate.compare(v, best) > 0)) best = v;
            }
            String loaderVersion = best != null ? best : newestAny;
            JsonObject installer = fetchJsonElement("https://meta.quiltmc.org/v3/versions/installer", Map.of("User-Agent", PAPER_USER_AGENT))
                    .getAsJsonArray().get(0).getAsJsonObject();
            // meta.quiltmc.org lists stale hashes; the checksum published next to the jar in Maven is authoritative.
            String sha256 = fetchText(installer.get("url").getAsString() + ".sha256", Map.of("User-Agent", PAPER_USER_AGENT)).trim().split("\s+")[0];
            if (!sha256.matches("(?i)[a-f0-9]{64}")) {
                throw new IOException("The Quilt installer has no valid checksum.");
            }
            Path installerJar = installDir.resolve("quilt-installer.jar");
            downloadBinary(installer.get("url").getAsString(), installerJar, Map.of("User-Agent", PAPER_USER_AGENT), sha256);
            appendInstallLog(installLog, "Quilt loader " + loaderVersion + " selected for Minecraft " + mcVersion + (best == null ? " (only beta loaders exist yet)." : "."));
            runCommandWithLiveLogs(List.of(javaBinary, "-jar", installerJar.getFileName().toString(), "install", "server", mcVersion, loaderVersion,
                    "--download-server", "--install-dir=" + installDir.toAbsolutePath()), installDir, "Quilt installer failed", installLog);
            Files.deleteIfExists(installerJar);
            if (!Files.isRegularFile(installDir.resolve("quilt-server-launch.jar"))) {
                throw new IllegalStateException("The Quilt installer did not create quilt-server-launch.jar.");
            }
        }

        /** Returns true if the path exists, is larger than 10 KB, and starts with the PK ZIP magic bytes. */
        private boolean isValidJarFile(Path path) {
            try {
                if (!Files.exists(path) || Files.size(path) < 10_240L) {
                    return false;
                }
                byte[] header = new byte[4];
                try (InputStream is = Files.newInputStream(path)) {
                    int read = is.read(header);
                    if (read < 4) {
                        return false;
                    }
                }
                // ZIP/JAR magic: PK\x03\x04
                return header[0] == 0x50 && header[1] == 0x4B && header[2] == 0x03 && header[3] == 0x04;
            } catch (IOException ex) {
                return false;
            }
        }

        private DownloadSpec resolveOfficialVanillaServerSpec(String version) {
            JsonObject manifest = fetchJsonObject("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json");
            if (!manifest.has("versions") || !manifest.get("versions").isJsonArray()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }

            String versionDetailsUrl = null;
            for (JsonElement element : manifest.getAsJsonArray("versions")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject entry = element.getAsJsonObject();
                String id = entry.has("id") && !entry.get("id").isJsonNull()
                        ? entry.get("id").getAsString()
                        : "";
                if (!version.equals(id)) {
                    continue;
                }
                versionDetailsUrl = entry.has("url") && !entry.get("url").isJsonNull()
                        ? entry.get("url").getAsString()
                        : null;
                break;
            }
            if (versionDetailsUrl == null || versionDetailsUrl.isBlank()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }

            JsonObject details = fetchJsonObject(versionDetailsUrl);
            if (!details.has("downloads") || !details.get("downloads").isJsonObject()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }
            JsonObject downloads = details.getAsJsonObject("downloads");
            if (!downloads.has("server") || !downloads.get("server").isJsonObject()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }
            JsonObject serverNode = downloads.getAsJsonObject("server");
            if (!serverNode.has("url") || serverNode.get("url").isJsonNull()) {
                throw new IllegalStateException("Version " + version + " not found on official API.");
            }
            String sha256 = extractSha256(serverNode);
            return new DownloadSpec(serverNode.get("url").getAsString(), sha256, extractSha1(serverNode));
        }

        private JsonObject fetchJsonObject(String endpoint) {
            JsonElement root = fetchJsonElement(endpoint, Map.of());
            if (!root.isJsonObject()) {
                throw new IllegalStateException("Unexpected JSON object response from " + endpoint);
            }
            return root.getAsJsonObject();
        }

        private JsonObject fetchJsonObject(String endpoint, Map<String, String> requestHeaders) {
            JsonElement root = fetchJsonElement(endpoint, requestHeaders);
            if (!root.isJsonObject()) {
                throw new IllegalStateException("Unexpected JSON object response from " + endpoint);
            }
            return root.getAsJsonObject();
        }

        private JsonElement fetchJsonElement(String endpoint) {
            return fetchJsonElement(endpoint, Map.of());
        }

        private JsonElement fetchJsonElement(String endpoint, Map<String, String> requestHeaders) {
            try {
                return JsonParser.parseString(fetchPublicHttpsText(endpoint, requestHeaders, "application/json"));
            } catch (Exception ex) {
                throw new IllegalStateException("Failed API request: " + ex.getMessage(), ex);
            }
        }

        private String fetchText(String endpoint, Map<String, String> requestHeaders) {
            try {
                return fetchPublicHttpsText(endpoint, requestHeaders, "text/plain, text/html;q=0.9, */*;q=0.1");
            } catch (Exception ex) {
                throw new IllegalStateException("Failed request: " + ex.getMessage(), ex);
            }
        }

        private String fetchPublicHttpsText(String endpoint, Map<String, String> requestHeaders, String accept)
                throws IOException {
            URI current = validatePublicHttpsUri(endpoint);
            String originalHost = current.getHost();
            for (int redirects = 0; redirects <= 5; redirects++) {
                validatePublicDestination(current);
                HttpURLConnection connection = (HttpURLConnection) current.toURL().openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(8_000);
                connection.setReadTimeout(12_000);
                connection.setRequestProperty("Accept", accept);
                connection.setRequestProperty("User-Agent", PAPER_USER_AGENT);
                for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
                    if (!"authorization".equalsIgnoreCase(header.getKey())
                            || originalHost.equalsIgnoreCase(current.getHost())) {
                        connection.setRequestProperty(header.getKey(), header.getValue());
                    }
                }
                try {
                    int status = connection.getResponseCode();
                    if (status >= 300 && status < 400) {
                        String location = connection.getHeaderField("Location");
                        if (location == null || location.isBlank() || redirects == 5) {
                            throw new IOException("Metadata redirect was missing or exceeded the limit.");
                        }
                        current = validatePublicHttpsUri(current.resolve(location).toString());
                        continue;
                    }
                    if (status < 200 || status >= 300) {
                        String body = readErrorBody(connection);
                        throw new IOException("HTTP " + status + " from " + current
                                + (body.isBlank() ? "" : " - " + body));
                    }
                    long maxBytes = 16L * 1024L * 1024L;
                    if (connection.getContentLengthLong() > maxBytes) {
                        throw new IOException("Metadata response exceeds the 16 MiB limit.");
                    }
                    try (InputStream input = connection.getInputStream();
                            ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                        byte[] buffer = new byte[16 * 1024];
                        long total = 0L;
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            total += read;
                            if (total > maxBytes) {
                                throw new IOException("Metadata response exceeds the 16 MiB limit.");
                            }
                            output.write(buffer, 0, read);
                        }
                        return output.toString(StandardCharsets.UTF_8);
                    }
                } finally {
                    connection.disconnect();
                }
            }
            throw new IOException("Metadata request exceeded the redirect limit.");
        }

        private String readErrorBody(HttpURLConnection connection) {
            if (connection == null) {
                return "";
            }
            try (InputStream in = connection.getErrorStream()) {
                if (in == null) {
                    return "";
                }
                String body = new String(in.readNBytes(4096), StandardCharsets.UTF_8).trim();
                return body.length() > 300 ? body.substring(0, 300) + "..." : body;
            } catch (Exception ignored) {
                return "";
            }
        }

        private void downloadModpackDependencies(Path modpackArchive, Path installDir, List<String> installLog)
                throws IOException {
            if (modpackArchive == null || !Files.isRegularFile(modpackArchive)) {
                return;
            }
            Path modsDir = installDir.resolve("mods");
            Files.createDirectories(modsDir);

            try (ZipFile zip = new ZipFile(modpackArchive.toFile())) {
                int downloaded = downloadModrinthIndexMods(zip, modsDir, installLog)
                        + downloadCurseManifestMods(zip, modsDir, installLog);
                if (downloaded > 0) {
                    appendInstallLog(installLog, "Downloaded " + downloaded + " mod dependencies into mods/.");
                }
            } catch (IOException ex) {
                appendInstallLog(installLog, "Modpack dependency download skipped: " + ex.getMessage());
            }
        }

        private int downloadModrinthIndexMods(ZipFile zip, Path modsDir, List<String> installLog) throws IOException {
            ZipEntry indexEntry = zip.getEntry("modrinth.index.json");
            if (indexEntry == null) {
                indexEntry = zip.getEntry("index.json");
            }
            if (indexEntry == null) {
                return 0;
            }

            JsonElement root;
            try (InputStream in = zip.getInputStream(indexEntry)) {
                root = JsonParser.parseString(new String(readLimitedBytes(in, 16 * 1024 * 1024), StandardCharsets.UTF_8));
            }
            if (!root.isJsonObject()) {
                return 0;
            }
            JsonObject obj = root.getAsJsonObject();
            if (!obj.has("files") || !obj.get("files").isJsonArray()) {
                return 0;
            }

            int downloaded = 0;
            for (JsonElement fileEl : obj.getAsJsonArray("files")) {
                if (!fileEl.isJsonObject()) {
                    continue;
                }
                JsonObject fileObj = fileEl.getAsJsonObject();
                String downloadUrl = null;
                if (fileObj.has("downloads") && fileObj.get("downloads").isJsonArray()) {
                    for (JsonElement dl : fileObj.getAsJsonArray("downloads")) {
                        if (dl.isJsonNull()) {
                            continue;
                        }
                        String candidate = dl.getAsString();
                        if (candidate != null && !candidate.isBlank()) {
                            downloadUrl = candidate;
                            break;
                        }
                    }
                }
                if (downloadUrl == null || downloadUrl.isBlank()) {
                    continue;
                }
                String fileName = resolveDownloadFileName(fileObj, downloadUrl);
                if (!fileName.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                    continue;
                }
                Path target = modsDir.resolve(fileName);
                String sha512 = extractRequiredSha512(fileObj);
                if (sha512 == null) {
                    appendInstallLog(installLog, "Skipped unverified Modrinth dependency " + fileName + ".");
                    continue;
                }
                downloadBinary(downloadUrl, target, Map.of(), null, sha512);
                downloaded++;
            }
            return downloaded;
        }

        private int downloadCurseManifestMods(ZipFile zip, Path modsDir, List<String> installLog) throws IOException {
            ZipEntry manifestEntry = zip.getEntry("manifest.json");
            if (manifestEntry == null) {
                return 0;
            }

            JsonElement root;
            try (InputStream in = zip.getInputStream(manifestEntry)) {
                root = JsonParser.parseString(new String(readLimitedBytes(in, 16 * 1024 * 1024), StandardCharsets.UTF_8));
            }
            if (!root.isJsonObject()) {
                return 0;
            }
            JsonObject obj = root.getAsJsonObject();
            if (!obj.has("files") || !obj.get("files").isJsonArray()) {
                return 0;
            }

            int downloaded = 0;
            for (JsonElement fileEl : obj.getAsJsonArray("files")) {
                if (!fileEl.isJsonObject()) {
                    continue;
                }
                JsonObject fileObj = fileEl.getAsJsonObject();
                String url = null;
                if (fileObj.has("downloadUrl") && !fileObj.get("downloadUrl").isJsonNull()) {
                    url = fileObj.get("downloadUrl").getAsString();
                } else if (fileObj.has("url") && !fileObj.get("url").isJsonNull()) {
                    url = fileObj.get("url").getAsString();
                }
                if (url == null || url.isBlank()) {
                    continue;
                }
                String fileName = resolveDownloadFileName(fileObj, url);
                if (!fileName.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                    continue;
                }
                Path target = modsDir.resolve(fileName);
                String sha512 = extractRequiredSha512(fileObj);
                if (sha512 == null) {
                    appendInstallLog(installLog, "Skipped unverified manifest dependency " + fileName + ".");
                    continue;
                }
                downloadBinary(url, target, Map.of(), null, sha512);
                downloaded++;
            }
            return downloaded;
        }

        private String extractRequiredSha512(JsonObject fileObj) {
            if (fileObj == null) {
                return null;
            }
            String value = "";
            if (fileObj.has("hashes") && fileObj.get("hashes").isJsonObject()) {
                JsonObject hashes = fileObj.getAsJsonObject("hashes");
                if (hashes.has("sha512") && !hashes.get("sha512").isJsonNull()) {
                    value = hashes.get("sha512").getAsString();
                }
            }
            if (value.isBlank() && fileObj.has("sha512") && !fileObj.get("sha512").isJsonNull()) {
                value = fileObj.get("sha512").getAsString();
            }
            value = value.trim().toLowerCase(Locale.ROOT);
            return value.matches("[a-f0-9]{128}") ? value : null;
        }

        private String resolveDownloadFileName(JsonObject fileObj, String url) {
            String byPath = fileObj != null && fileObj.has("path") && !fileObj.get("path").isJsonNull()
                    ? fileObj.get("path").getAsString()
                    : "";
            if (!byPath.isBlank()) {
                String name = Path.of(byPath).getFileName().toString();
                if (!name.isBlank()) {
                    return safeFileName(name);
                }
            }
            String normalized = url == null ? "" : url;
            int q = normalized.indexOf('?');
            if (q >= 0) {
                normalized = normalized.substring(0, q);
            }
            int slash = normalized.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < normalized.length()) {
                return safeFileName(normalized.substring(slash + 1));
            }
            return "mod-" + UUID.randomUUID() + ".jar";
        }

        private void writeServerPropertiesDefaults(Path installDir, int serverPort) throws IOException {
            Path propertiesPath = installDir.toAbsolutePath().normalize()
                    .resolve("server.properties")
                    .toAbsolutePath()
                    .normalize();
            try {
                Path parent = propertiesPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                if (Files.exists(propertiesPath)) {
                    ensureServerPropertiesForNeoDash(installDir);
                    return;
                }
                String defaults = "server-port=" + serverPort + "\n"
                        + "enable-jmx-monitoring=true\n"
                        + "sync-chunk-writes=false\n";
                Files.writeString(propertiesPath, defaults, StandardCharsets.UTF_8);
            } catch (IOException e) {
                e.printStackTrace();
                throw e;
            }
        }


        /**
         * Fetches the operator-supplied jar in-process: HTTPS only, public hosts only (no file:// copies, no
         * loopback/metadata SSRF, no option injection through a leading '-'), size limited, must be a real jar.
         */
        private void downloadWithCurlOrWget(String url, Path target) {
            try {
                Files.createDirectories(target.toAbsolutePath().normalize().getParent());
                SafeHttpDownloads.downloadPublicHttpsJar(url, target);
            } catch (IOException ex) {
                throw new IllegalStateException("Custom download failed: " + ex.getMessage(), ex);
            }
        }

        private String detectPreferredStartJar(Path installDir) {
            try (java.util.stream.Stream<Path> stream = Files.list(installDir)) {
                List<String> jars = stream
                        .filter(Files::isRegularFile)
                        .map(path -> path.getFileName().toString())
                        .filter(name -> name.toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .filter(name -> !name.equalsIgnoreCase("packwiz-installer-bootstrap.jar"))
                        .toList();

                for (String jar : jars) {
                    String lower = jar.toLowerCase(Locale.ROOT);
                    if (lower.contains("fabric") || lower.contains("quilt")) {
                        return jar;
                    }
                }
                return jars.stream()
                        .filter(name -> name.equalsIgnoreCase("server.jar"))
                        .findFirst()
                        .orElse("server.jar");
            } catch (IOException ex) {
                return "server.jar";
            }
        }

        private String safeFileName(String rawName) {
            if (rawName == null || rawName.isBlank()) {
                return "modpack.zip";
            }
            String normalized = Path.of(rawName).getFileName().toString();
            return normalized.isBlank() ? "modpack.zip" : normalized;
        }

        private int parsePortLikeValue(String raw, String field, int min, int max) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException(field + " is required.");
            }
            try {
                int value = Integer.parseInt(raw.trim());
                if (value < min || value > max) {
                    throw new IllegalArgumentException(field + " must be between " + min + " and " + max + ".");
                }
                return value;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException(field + " must be a number.");
            }
        }

        private void runCommand(List<String> command, Path workingDir, String errorPrefix) {
            try {
                ProcessBuilder builder = new ProcessBuilder(command);
                if (workingDir != null) {
                    builder.directory(workingDir.toFile());
                }
                Process process = builder.start();
                String stderr;
                try (InputStream err = process.getErrorStream()) {
                    stderr = new String(readLimitedBytes(err, 1024 * 1024), StandardCharsets.UTF_8).trim();
                }
                int exit = process.waitFor();
                if (exit != 0) {
                    String detail = stderr.isBlank() ? "exit code " + exit : stderr;
                    throw new IllegalStateException(errorPrefix + ": " + detail);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(errorPrefix + ": interrupted", ex);
            } catch (IOException ex) {
                throw new IllegalStateException(errorPrefix + ": " + ex.getMessage(), ex);
            }
        }

        private String trimToEmpty(String value) {
            return value == null ? "" : value.trim();
        }
    }

    private final class ServerDeleteHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = parseServerId(params.get("id"));
            if (serverId <= 0) {
                serverId = parseServerId(params.get("server_id"));
            }
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing required server id."));
                return;
            }

            // The caller needs access to this particular server (not just the global settings right), and the
            // destructive request must carry the confirmation the dialog adds (or the exact server name).
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            Optional<DatabaseManager.ServerRecord> serverBeforeDelete = databaseManager == null
                    ? Optional.empty()
                    : databaseManager.getServerById(serverId);
            if (serverBeforeDelete.isPresent() && !"1".equals(trimToEmpty(params.get("confirm")))
                    && !serverBeforeDelete.get().name().equalsIgnoreCase(trimToEmpty(params.get("confirm_name")))) {
                redirect(exchange, "/?message=" + encodeForQuery("Error: deletion was not confirmed."));
                return;
            }
            if (!enforceGuardrail(exchange, serverId, "server_delete", params, false, "/")) {
                return;
            }
            String filesBackup = null;
            if (isChecked(params, "delete_files") && serverBeforeDelete.isPresent()) {
                String user = getSessionUser(exchange);
                boolean admin = auth != null && (auth.isMainAdmin(user) || databaseManager.getUserByUsername(user)
                        .map(u -> "ADMIN".equalsIgnoreCase(u.globalRole())).orElse(false));
                if (!admin || !serverBeforeDelete.get().name().equalsIgnoreCase(trimToEmpty(params.get("confirm_name")))) {
                    redirect(exchange, "/?message=" + encodeForQuery("Error: type the exact server name to delete its files (admins only)."));
                    return;
                }
                try {
                    filesBackup = deleteServerFiles(resolveServerContext(serverId).orElseThrow(), getClientIp(exchange));
                } catch (Exception ex) {
                    redirect(exchange, "/?message=" + encodeForQuery("Error: " + rootMessage(ex)));
                    return;
                }
            }
            try {
                boolean removed = databaseManager != null && databaseManager.deleteServer(serverId);
                if (removed) {
                    runners.remove(serverId);
                    consoleLinesByServer.remove(serverId);
                    serverBeforeDelete.ifPresent(this::removeScannerRegistrationMarker);
                    WebActionLogger.log("SERVER_DELETE",
                            "serverId=" + serverId + " by user=" + getSessionUser(exchange) + " ip="
                                    + getClientIp(exchange));
                }
            } catch (Exception ex) {
                logger.warning("Failed to delete server #" + serverId + ": " + ex.getMessage());
            }

            redirect(exchange, filesBackup == null ? "/" : "/?message=" + encodeForQuery("Server and files deleted. A last backup is kept at " + filesBackup));
        }

        private void removeScannerRegistrationMarker(DatabaseManager.ServerRecord server) {
            if (server == null || server.pathToDir() == null || server.pathToDir().isBlank()) {
                return;
            }
            try {
                Path serverDir = resolveHostPath(server.pathToDir());
                Files.deleteIfExists(serverDir.resolve(".neodash_registered"));
                Path markerDir = serverDir.resolve(".neodash");
                Files.deleteIfExists(markerDir.resolve("registered"));
                if (Files.isDirectory(markerDir)) {
                    try (var children = Files.list(markerDir)) {
                        if (children.findAny().isEmpty()) {
                            Files.deleteIfExists(markerDir);
                        }
                    }
                }
            } catch (Exception ex) {
                logger.fine("Could not remove scanner marker for server #" + server.id() + ": " + ex.getMessage());
            }
        }
    }

    private final class UsersCreateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.users.manage", false)) {
                return;
            }

            try {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));

                String username = trimToEmpty(params.get("username"));
                String password = trimToEmpty(params.get("password"));
                String role = resolveAssignableRole(trimToEmpty(params.get("role")));
                if (username.isBlank() || password.isBlank()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Username and password are required."));
                    return;
                }
                if (password.length() < 12) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Password must be at least 12 characters."));
                    return;
                }
                if (password.length() > 256) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Password must be at most 256 characters."));
                    return;
                }
                if (!WebAuth.isValidUsername(username)) {
                    redirect(exchange, "/users?message=" + encodeForQuery(
                            "Username must be 3-32 characters: letters, digits, '.', '_' or '-'."));
                    return;
                }
                if (!isKnownAssignableRole(role)) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Invalid role."));
                    return;
                }
                // Only roles strictly below the actor's own rank may be handed out.
                String rankError = auth.checkCanAssignRole(getSessionUser(exchange), null, role);
                if (rankError != null) {
                    redirect(exchange, "/users?message=" + encodeForQuery(rankError));
                    return;
                }
                if (auth.usernameTaken(username)) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Username already exists."));
                    return;
                }

                databaseManager.createUser(username, WebAuth.hashPassword(password), role);
                WebActionLogger.log("USER_CREATE", "username=" + username + " role=" + role + " by "
                        + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
                redirect(exchange, "/users?message=" + encodeForQuery("User created."));
            } catch (Exception ex) {
                logger.warning("Failed to create user: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to create user."));
            }
        }
    }

    private final class UsersUpdateRoleHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.users.manage", false)) {
                return;
            }

            try {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                String username = trimToEmpty(params.get("username"));
                String role = resolveAssignableRole(trimToEmpty(params.get("role")));
                if (username.isBlank() || role.isBlank()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Username and role are required."));
                    return;
                }
                if (!isKnownAssignableRole(role)) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Invalid role."));
                    return;
                }

                Optional<DatabaseManager.UserRecord> userOpt = databaseManager.getUserByUsername(username);
                if (userOpt.isEmpty()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("User not found."));
                    return;
                }

                long mainAdminId = databaseManager.getMainAdminId().orElse(-1L);
                if (userOpt.get().id() == mainAdminId && !"ADMIN".equals(role)) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Main-Admin role cannot be downgraded."));
                    return;
                }
                // Target user and new role must both be strictly below the actor (blocks self-promotion).
                String rankError = auth.checkCanAssignRole(getSessionUser(exchange), username, role);
                if (rankError != null) {
                    redirect(exchange, "/users?message=" + encodeForQuery(rankError));
                    return;
                }

                databaseManager.updateUserRole(username, role);
                WebActionLogger.log("USER_ROLE_UPDATE", "username=" + username + " role=" + role + " by "
                        + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
                redirect(exchange, "/users?message=" + encodeForQuery("Role updated."));
            } catch (Exception ex) {
                logger.warning("Failed to update user role: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to update role."));
            }
        }
    }

    private final class UsersDeleteHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.users.manage", false)) {
                return;
            }

            try {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                String username = trimToEmpty(params.get("username"));
                if (username.isBlank()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Username is required."));
                    return;
                }

                Optional<DatabaseManager.UserRecord> userOpt = databaseManager.getUserByUsername(username);
                if (userOpt.isEmpty()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("User not found."));
                    return;
                }

                long mainAdminId = databaseManager.getMainAdminId().orElse(-1L);
                if (userOpt.get().id() == mainAdminId) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Main-Admin cannot be deleted. Transfer role first."));
                    return;
                }

                long actorUserId = getSessionUserId(exchange);
                if (userOpt.get().id() == actorUserId) {
                    redirect(exchange, "/users?message=" + encodeForQuery("You cannot delete your own account."));
                    return;
                }
                String rankError = auth.checkCanManageUser(getSessionUser(exchange), username);
                if (rankError != null) {
                    redirect(exchange, "/users?message=" + encodeForQuery(rankError));
                    return;
                }

                databaseManager.deleteUserByUsername(username);
                java.util.Set<String> controllers = systemControlUsers();
                if (controllers.remove(username.trim().toLowerCase(Locale.ROOT))) {
                    databaseManager.setGlobalSetting("system_control_users", String.join(",", controllers));
                }
                invalidateSessionsFor(username);
                twoFactor.forgetUser(username);
                deviceTracker.forgetUser(username);
                if (apiKeyStore != null) {
                    apiKeyStore.revokeOwnedBy(username);
                }
                WebActionLogger.log("USER_DELETE", "username=" + username + " by " + getSessionUser(exchange)
                        + " ip=" + getClientIp(exchange));
                redirect(exchange, "/users?message=" + encodeForQuery("User deleted."));
            } catch (Exception ex) {
                logger.warning("Failed to delete user: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to delete user."));
            }
        }
    }

    private final class UsersAssignServerHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.users.manage", false)) {
                return;
            }

            try {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                String username = trimToEmpty(params.get("username"));
                long serverId = parseServerId(params.get("server_id"));

                if (username.isBlank() || serverId <= 0) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Username and server are required."));
                    return;
                }

                Optional<DatabaseManager.UserRecord> userOpt = databaseManager.getUserByUsername(username);
                if (userOpt.isEmpty()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("User not found."));
                    return;
                }
                if (databaseManager.getServerById(serverId).isEmpty()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Server not found."));
                    return;
                }
                // The actor must have access to the server themselves and outrank the target user.
                if (!ensureServerAccess(exchange, serverId, false)) {
                    return;
                }
                String rankError = auth.checkCanManageUser(getSessionUser(exchange), username);
                if (rankError != null) {
                    redirect(exchange, "/users?message=" + encodeForQuery(rankError));
                    return;
                }

                databaseManager.assignUserToServer(userOpt.get().id(), serverId);
                WebActionLogger.log("USER_ASSIGN_SERVER",
                        "username=" + username + " serverId=" + serverId + " by "
                                + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
                redirect(exchange, "/users?message=" + encodeForQuery("Server access assigned."));
            } catch (Exception ex) {
                logger.warning("Failed to assign user to server: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to assign server access."));
            }
        }
    }

    private final class UsersRevokeServerHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.users.manage", false)) {
                return;
            }

            try {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                String username = trimToEmpty(params.get("username"));
                long serverId = parseServerId(params.get("server_id"));
                if (username.isBlank() || serverId <= 0) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Username and server are required."));
                    return;
                }

                Optional<DatabaseManager.UserRecord> userOpt = databaseManager.getUserByUsername(username);
                if (userOpt.isEmpty()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("User not found."));
                    return;
                }

                if (!ensureServerAccess(exchange, serverId, false)) {
                    return;
                }
                String rankError = auth.checkCanManageUser(getSessionUser(exchange), username);
                if (rankError != null) {
                    redirect(exchange, "/users?message=" + encodeForQuery(rankError));
                    return;
                }

                databaseManager.revokeUserFromServer(userOpt.get().id(), serverId);
                WebActionLogger.log("USER_REVOKE_SERVER",
                        "username=" + username + " serverId=" + serverId + " by " + getSessionUser(exchange)
                                + " ip=" + getClientIp(exchange));
                redirect(exchange, "/users?message=" + encodeForQuery("Server access revoked."));
            } catch (Exception ex) {
                logger.warning("Failed to revoke user server access: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to revoke server access."));
            }
        }
    }

    private final class UsersTransferMainAdminHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.permissions.manage", false)) {
                return;
            }

            try {
                long actorId = getSessionUserId(exchange);
                long currentMainAdminId = databaseManager.getMainAdminId().orElse(-1L);
                if (actorId <= 0 || actorId != currentMainAdminId) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Only the current Main-Admin can transfer ownership."));
                    return;
                }

                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                String username = trimToEmpty(params.get("username"));
                if (username.isBlank()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Target username is required."));
                    return;
                }

                Optional<DatabaseManager.UserRecord> targetOpt = databaseManager.getUserByUsername(username);
                if (targetOpt.isEmpty()) {
                    redirect(exchange, "/users?message=" + encodeForQuery("User not found."));
                    return;
                }
                if (targetOpt.get().id() == actorId) {
                    redirect(exchange, "/users?message=" + encodeForQuery("You already are Main-Admin."));
                    return;
                }

                boolean transferred = databaseManager.transferMainAdmin(targetOpt.get().id());
                if (!transferred) {
                    redirect(exchange, "/users?message=" + encodeForQuery("Failed to transfer Main-Admin role."));
                    return;
                }

                WebActionLogger.log("USER_TRANSFER_MAIN_ADMIN",
                        "from=" + getSessionUser(exchange)
                                + " to=" + username
                                + " ip=" + getClientIp(exchange));
                redirect(exchange, "/users?message=" + encodeForQuery("Main-Admin role transferred to " + username + "."));
            } catch (Exception ex) {
                logger.warning("Failed to transfer main admin role: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to transfer Main-Admin role."));
            }
        }
    }

    private final class PermissionsCreateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                    return;
                }
                if (!ensureWebPermission(exchange, "dash.web.permissions.manage", false)) {
                    return;
                }

                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                String roleName = trimToEmpty(params.get("role_name"));
                String preset = trimToEmpty(params.get("preset")).toUpperCase(Locale.ROOT);
                int roleValue = "ADMIN".equals(preset) ? 900 : 200;

                if (roleName.isBlank()) {
                    redirect(exchange, "/permissions?message=" + encodeForQuery("Role name is required."));
                    return;
                }

                Optional<DatabaseManager.UserRecord> actor = databaseManager.getUserById(getSessionUserId(exchange));
                if (actor.isEmpty()) {
                    sendResponseWithStatus(exchange, 403,
                            Nd.errorPage("Admin access required."));
                    return;
                }

                Map<String, Integer> roleValues = databaseManager.getRoleValuesMap();
                int actorRoleValue = roleValues.getOrDefault(
                        trimToEmpty(actor.get().globalRole()).toUpperCase(Locale.ROOT),
                        "ADMIN".equalsIgnoreCase(actor.get().globalRole()) ? 1000 : 100);
                if (roleValue >= actorRoleValue) {
                    redirect(exchange, "/permissions?message=" + encodeForQuery(
                            "Hierarchy violation: You cannot modify users/roles equal to or higher than your own rank"));
                    return;
                }

                Set<String> defaults = new java.util.LinkedHashSet<>();
                defaults.add("dash.web.stats.read");
                defaults.add("dash.web.audit.read");
                if ("ADMIN".equals(preset)) {
                    defaults.add("*");
                    // Only someone who holds the wildcard may hand it to a new role.
                    String grantError = auth.checkCanGrantPermissions(getSessionUser(exchange), List.of("*"));
                    if (grantError != null) {
                        redirect(exchange, "/permissions?message=" + encodeForQuery(grantError));
                        return;
                    }
                }
                if (!roleName.matches("[A-Za-z0-9 _.-]{1,32}")
                        || databaseManager.getRoleValuesMap().containsKey(
                                roleName.trim().replace(' ', '_').replace('.', '_').toUpperCase(Locale.ROOT))) {
                    redirect(exchange, "/permissions?message=" + encodeForQuery("Invalid or duplicate role name."));
                    return;
                }

                boolean created = databaseManager.createRole(roleName, roleValue, defaults);
                if (!created) {
                    redirect(exchange, "/permissions?message=" + encodeForQuery("Invalid or duplicate role name."));
                    return;
                }

                WebActionLogger.log("ROLE_CREATE", "role=" + roleName + " preset=" + preset + " by "
                        + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
                redirect(exchange, "/permissions?role=" + encodeForQuery(roleName)
                        + "&message=" + encodeForQuery("Role created successfully."));
            } catch (Exception ex) {
                // Details stay in the log; never reflect SQL/driver text into the UI.
                logger.warning("Failed to create role: " + ex.getMessage());
                redirect(exchange, "/permissions?message=" + encodeForQuery("Failed to create role."));
            }
        }
    }

    private final class PermissionsUpdateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.permissions.manage", false)) {
                return;
            }

            try {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                String role = trimToEmpty(params.get("role"));
                if (role.isBlank()) {
                    redirect(exchange, "/permissions?message=" + encodeForQuery("Role is required."));
                    return;
                }
                String actorName = getSessionUser(exchange);
                if (!auth.roleExists(role)) {
                    redirect(exchange, "/permissions?message=" + encodeForQuery("Role not found."));
                    return;
                }
                // Non-main-admins may only edit roles strictly below their own rank (never their own role).
                String rankError = auth.checkCanManageRole(actorName, role);
                if (rankError != null) {
                    redirect(exchange, "/permissions?role=" + encodeForQuery(role)
                            + "&message=" + encodeForQuery(rankError));
                    return;
                }

                List<String> addPermissions = splitCsv(params.get("add_permissions"));
                List<String> removePermissions = splitCsv(params.get("remove_permissions"));
                // Only permissions the actor holds may be granted.
                String grantError = auth.checkCanGrantPermissions(actorName, addPermissions);
                if (grantError != null) {
                    redirect(exchange, "/permissions?role=" + encodeForQuery(role)
                            + "&message=" + encodeForQuery(grantError));
                    return;
                }

                String valueRaw = trimToEmpty(params.get("value"));
                int roleValue = -1;
                if (!valueRaw.isBlank()) {
                    try {
                        roleValue = Integer.parseInt(valueRaw);
                    } catch (NumberFormatException nfe) {
                        redirect(exchange, "/permissions?role=" + encodeForQuery(role)
                                + "&message=" + encodeForQuery("Value must be a number."));
                        return;
                    }
                    if (roleValue < 0 || roleValue > 1_000_000) {
                        redirect(exchange, "/permissions?role=" + encodeForQuery(role)
                                + "&message=" + encodeForQuery("Value must be between 0 and 1000000."));
                        return;
                    }
                    if (!auth.isMainAdmin(actorName) && roleValue >= auth.getActorRoleValue(actorName)) {
                        redirect(exchange, "/permissions?role=" + encodeForQuery(role)
                                + "&message=" + encodeForQuery(WebAuth.HIERARCHY_MESSAGE));
                        return;
                    }
                    databaseManager.updateRoleValue(role, roleValue);
                }

                databaseManager.updateRolePermissions(role, addPermissions, removePermissions);

                WebActionLogger.log("ROLE_UPDATE", "role=" + role + " by " + getSessionUser(exchange) + " ip="
                        + getClientIp(exchange));
                redirect(exchange, "/permissions?role=" + encodeForQuery(role)
                        + "&message=" + encodeForQuery("Role updated successfully."));
            } catch (Exception ex) {
                logger.warning("Failed to update role: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to update role."));
            }
        }
    }

    private final class PermissionsDeleteHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.permissions.manage", false)) {
                return;
            }

            try {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                String role = trimToEmpty(params.get("role"));
                if (role.isBlank()) {
                    redirect(exchange, "/permissions?message=" + encodeForQuery("Role is required."));
                    return;
                }
                String rankError = auth.checkCanManageRole(getSessionUser(exchange), role);
                if (rankError != null) {
                    redirect(exchange, "/permissions?role=" + encodeForQuery(role)
                            + "&message=" + encodeForQuery(rankError));
                    return;
                }

                boolean deleted = databaseManager.deleteRole(role);
                if (!deleted) {
                    redirect(exchange, "/permissions?role=" + encodeForQuery(role)
                            + "&message=" + encodeForQuery("Cannot delete this role."));
                    return;
                }

                WebActionLogger.log("ROLE_DELETE", "role=" + role + " by " + getSessionUser(exchange) + " ip="
                        + getClientIp(exchange));
                redirect(exchange, "/permissions?message=" + encodeForQuery("Role deleted successfully."));
            } catch (Exception ex) {
                logger.warning("Failed to delete role: " + ex.getMessage());
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to delete role."));
            }
        }
    }

    private final class ServerActionHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = parseServerId(params.get("server_id"));
            if (serverId <= 0) {
                serverId = parseServerId(params.get("id"));
            }
            String action = params.getOrDefault("action", "").trim().toLowerCase(Locale.ROOT);

            if (serverId <= 0 || action.isBlank()) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing server_id or action."));
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }

            if (!"start".equals(action) && !"restart".equals(action) && !"stop".equals(action)) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Unsupported action."));
                return;
            }
            if (!ensureServerCapability(exchange, serverId, true, false, false, false)) {
                return;
            }
            if (!enforceGuardrail(exchange, serverId, action, params, false, "/server?id=" + serverId)) {
                return;
            }

            Optional<DatabaseManager.ServerRecord> serverOpt = databaseManager.getServerById(serverId);
            if (serverOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            DatabaseManager.ServerRecord server = serverOpt.get();
            if (!"stop".equals(action) && (server.startCommand() == null || server.startCommand().isBlank())) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Start command is not configured."));
                return;
            }

            Path workingDir;
            try {
                workingDir = resolveHostPath(server.pathToDir());
            } catch (Exception ex) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Invalid server working directory."));
                return;
            }
            if (!Files.isDirectory(workingDir)) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Server working directory does not exist."));
                return;
            }

            if ("start".equals(action) && isLocalServerProcessRunning(server)) {
                redirect(exchange, "/server?id=" + serverId + "&processRunning=1");
                return;
            }

            long finalServerId = serverId;
            String clientIp = getClientIp(exchange);
            if ("start".equals(action)) {
                actionExecutor.submit(() -> {
                    startLogPumpForServer(finalServerId);
                    try {
                        ensureJmxMonitoringEnabled(workingDir);
                    } catch (Exception ex) {
                        appendConsoleLine(finalServerId, "[NeoDash] JMX setup skipped: " + ex.getMessage());
                    }
                    appendConsoleLine(finalServerId, "[NeoDash] Starting server with configured start command.");
                    runRunnerAction(finalServerId, ServerProcessRunner::start, "START", "start issued", clientIp);
                });
                redirect(exchange, "/server?id=" + serverId + "&processRunning=1&startupLog=1");
                return;
            }
            if ("restart".equals(action)) {
                actionExecutor.submit(() -> {
                    startLogPumpForServer(finalServerId);
                    appendConsoleLine(finalServerId,
                            "[NeoDash] Restart requested. The server will stop, then NeoDash will launch the configured start command.");
                    runServerCommandAction(finalServerId, "restart", "RESTART", "restart via configured start command", clientIp);
                });
                redirect(exchange, "/server?id=" + serverId + "&processRunning=1&startupLog=1&restart=1");
                return;
            }
            actionExecutor.submit(() -> runServerCommandAction(finalServerId, "stop", "STOP", "stop issued", clientIp));
            redirect(exchange, "/server?id=" + serverId);
        }
    }

    /** Wrong guesses at the peer secret endpoints are budgeted per client address (10 per 15 minutes). */
    private final LoginRateLimiter peerSecretLimiter = new LoginRateLimiter(
            10, Duration.ofMinutes(15), Duration.ofMinutes(15));

    /**
     * Counterpart of the Dash panel's guided secret rotation (H4). Dash is the caller, NeoDash the receiver:
     * {@code POST /api/bridge/peer-rotate} (form {@code server_id}, {@code new_secret}) stores a new bridge secret for
     * that server record, {@code POST /api/bridge/peer-check} (form {@code server_id}) answers whether NeoDash accepts
     * the caller's secret and whether NeoDash can still read the server with the secret it stores. Both are
     * authenticated with {@code Authorization: Bearer <current secret of that server record>}; nothing else is
     * accepted, the secret is never echoed and the audit line only carries fingerprints.
     */
    private final class PeerSecretHandler implements HttpHandler {
        private final boolean rotate;

        private PeerSecretHandler(boolean rotate) {
            this.rotate = rotate;
        }

        @Override
        public void handle(HttpExchange t) throws IOException {
            t.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            t.getResponseHeaders().set("Cache-Control", "no-store");
            String expectedPath = rotate ? "/api/bridge/peer-rotate" : "/api/bridge/peer-check";
            if (!expectedPath.equals(t.getRequestURI().getPath())) {
                sendResponseWithStatus(t, 404, "{\"success\":false,\"error\":\"Not found\"}");
                return;
            }
            if (!"POST".equalsIgnoreCase(t.getRequestMethod())) {
                sendResponseWithStatus(t, 405, "{\"success\":false,\"error\":\"Method not allowed\"}");
                return;
            }
            String ip = getClientIp(t);
            String limiterKey = "peer|" + ip;
            if (!peerSecretLimiter.isAllowed(limiterKey)) {
                sendResponseWithStatus(t, 429, "{\"success\":false,\"error\":\"Too many attempts\"}");
                return;
            }
            byte[] body = readRequestBodyOrReject(t, 4096L);
            if (body == null) {
                return;
            }
            Map<String, String> form = parseFormData(new String(body, StandardCharsets.UTF_8));
            long serverId = parseServerId(form.getOrDefault("server_id", ""));
            Optional<DatabaseManager.ServerRecord> record = serverId > 0
                    ? databaseManager.getServerById(serverId) : Optional.empty();
            String current = record.map(r -> trimToEmpty(r.bridgeSecret())).orElse("");
            if (record.isEmpty() || current.isBlank()
                    || !dash.bridge.BridgeSecurity.bearerMatchesSecret(t.getRequestHeaders().getFirst("Authorization"), current)) {
                peerSecretLimiter.recordFailure(limiterKey);
                WebActionLogger.log("BRIDGE_PEER_AUTH_FAILED", "path=" + expectedPath + " serverId=" + serverId + " ip=" + ip);
                sendResponseWithStatus(t, 403, "{\"success\":false,\"error\":\"Forbidden\"}");
                return;
            }
            peerSecretLimiter.recordSuccess(limiterKey);
            if (!rotate) {
                boolean reads;
                try {
                    var stats = bridgeApiClient.fetchStats(record.get()).orTimeout(8, java.util.concurrent.TimeUnit.SECONDS).join();
                    reads = stats != BridgeApiClient.StatsSnapshot.UNAUTHORIZED && stats.hasServerData();
                } catch (RuntimeException ex) {
                    reads = false;
                }
                sendResponse(t, "{\"success\":true,\"neodashToDash\":" + reads + "}");
                return;
            }
            String newSecret = trimToEmpty(form.get("new_secret"));
            if (!newSecret.matches("[A-Za-z0-9_-]{32,256}")) {
                sendResponseWithStatus(t, 400,
                        "{\"success\":false,\"error\":\"Secret must contain 32-256 URL-safe characters\"}");
                return;
            }
            try {
                if (!databaseManager.updateServerBridgeSecret(serverId, newSecret)) {
                    sendResponseWithStatus(t, 500, "{\"success\":false,\"error\":\"Secret save failed\"}");
                    return;
                }
            } catch (RuntimeException ex) {
                sendResponseWithStatus(t, 500, "{\"success\":false,\"error\":\"Secret save failed\"}");
                return;
            }
            WebActionLogger.log("BRIDGE_SECRET_ROTATE", "serverId=" + serverId + " old="
                    + dash.bridge.BridgeSecurity.sha256Hex(current).substring(0, 16) + " new="
                    + dash.bridge.BridgeSecurity.sha256Hex(newSecret).substring(0, 16) + " mode=pushed-by-dash ip=" + ip);
            sendResponse(t, "{\"success\":true}");
        }
    }

    private final class ServerRestartFromPluginHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod()) && !"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }
            long serverId = parseServerId(getQueryParam(exchange.getRequestURI().getRawQuery(), "id"));
            if (serverId <= 0) {
                serverId = parseServerId(getQueryParam(exchange.getRequestURI().getRawQuery(), "server_id"));
            }
            if (serverId <= 0 && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
                serverId = parseServerId(firstNonBlank(params.get("id"), params.get("server_id")));
            }
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400, Nd.errorPage("Missing server id."));
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false) || !ensureServerCapability(exchange, serverId, true, false, false, false)) {
                return;
            }
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                // Rendered in the panel's own shell (theme, language, M3 components) instead of a hand-made page.
                String confirmBody = "<p style='margin:0;font-size:14px;line-height:20px;color:var(--onv)'>This will stop and relaunch server #" + serverId
                        + " using its configured NeoDash start command.</p>"
                        + "<form method='post' action='/server/restart-from-plugin' style='display:flex;gap:8px;flex-wrap:wrap;margin:0'>"
                        + "<input type='hidden' name='id' value='" + serverId + "'>"
                        + M3.button("filled", "restart_alt", "Confirm restart", "type=\"submit\"")
                        + M3.linkButton("outline", "arrow_back", "Cancel", "/server?id=" + serverId, null) + "</form>";
                sendResponse(exchange, HtmlTemplate.page("Restart server", "/", M3.section("restart_alt", "Restart server?", null, confirmBody),
                        new HtmlTemplate.Header("server", "Restart server", "Confirm restart", "/server?id=" + serverId)));
                return;
            }
            if (!enforceGuardrail(exchange, serverId, "restart",
                    Map.of("action", "restart", "id", String.valueOf(serverId)), false, "/server?id=" + serverId)) {
                return;
            }
            Optional<DatabaseManager.ServerRecord> serverOpt = databaseManager.getServerById(serverId);
            if (serverOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404, Nd.errorPage("Server not found."));
                return;
            }
            DatabaseManager.ServerRecord record = serverOpt.get();
            if (record.startCommand() == null || record.startCommand().isBlank()) {
                sendResponseWithStatus(exchange, 400, Nd.errorPage("Start command is not configured."));
                return;
            }
            try {
                Path workingDir = resolveHostPath(record.pathToDir());
                if (!Files.isDirectory(workingDir)) {
                    sendResponseWithStatus(exchange, 400, Nd.errorPage("Server working directory does not exist."));
                    return;
                }
                ensureJmxMonitoringEnabled(workingDir);
            } catch (Exception ex) {
                appendConsoleLine(serverId, "[NeoDash] JMX setup skipped: " + ex.getMessage());
            }

            long finalServerId = serverId;
            String clientIp = getClientIp(exchange);
            actionExecutor.submit(() -> {
                startLogPumpForServer(finalServerId);
                appendConsoleLine(finalServerId,
                        "[NeoDash] Restart requested from plugin dashboard. Using the configured NeoDash start command.");
                runServerCommandAction(finalServerId, "restart", "RESTART", "restart via plugin dashboard", clientIp);
            });
            redirect(exchange, "/server?id=" + serverId + "&processRunning=1&startupLog=1&restart=1");
        }
    }

    private final class PluginDashboardOpenHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }

            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing server id."));
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }

            Optional<DatabaseManager.ServerRecord> serverOpt = databaseManager.getServerById(serverId);
            if (serverOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            DatabaseManager.ServerRecord serverRecord = serverOpt.get();
            long currentUserId = getSessionUserId(exchange);
            if (!serverRecord.usePluginInterface() || !canUsePluginInterface(currentUserId, serverId)) {
                redirect(exchange, "/server?id=" + serverId + "&native=1");
                return;
            }

            // While the server is still starting the plugin panel does not answer yet and the browser would land on a
            // blank connection error. Wait on a small self-refreshing page; after a few tries redirect anyway so a
            // false negative of this probe can never lock the user out.
            int waitAttempt = 0;
            try {
                waitAttempt = Integer.parseInt(String.valueOf(getQueryParam(exchange.getRequestURI().getRawQuery(), "wait")));
            } catch (NumberFormatException ignored) {
                waitAttempt = 0;
            }
            if (waitAttempt < 4 && !pluginInterfaceReachable(serverRecord)) {
                sendPluginStartingPage(exchange, serverRecord, serverId, waitAttempt + 1);
                return;
            }

            String ssoUrl = buildSsoRedirectUrl(exchange, serverRecord, getSessionUser(exchange));
            if (ssoUrl == null || ssoUrl.isBlank()) {
                redirect(exchange, "/server?id=" + serverId + "&native=1");
                return;
            }

            WebActionLogger.log("PLUGIN_DASHBOARD_OPEN",
                    "serverId=" + serverId + " user=" + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
            redirect(exchange, ssoUrl);
        }
    }

    private List<String> buildStartShellCommand(String startCommand) {
        String command = startCommand == null ? "" : startCommand.trim();
        if (command.isBlank()) {
            return List.of();
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (windows) {
            return List.of("cmd.exe", "/c", command);
        }
        return List.of("sh", "-lc", command);
    }

    private boolean isAdminSession(HttpExchange exchange) {
        long userId = getSessionUserId(exchange);
        if (userId <= 0 || databaseManager == null) {
            return false;
        }
        return databaseManager.getUserById(userId)
                .map(user -> "ADMIN".equalsIgnoreCase(user.globalRole()))
                .orElse(false);
    }

    private boolean hasOfflinePermission(HttpExchange exchange, long serverId, String capability) {
        long userId = getSessionUserId(exchange);
        if (userId <= 0 || databaseManager == null) {
            return false;
        }
        return switch (capability) {
            case "start" -> databaseManager.hasOfflineStartPermission(userId, serverId);
            case "files" -> databaseManager.hasOfflineFilesPermission(userId, serverId);
            case "properties" -> databaseManager.hasOfflinePropertiesPermission(userId, serverId);
            default -> false;
        };
    }

    private boolean canUsePluginInterface(long userId, long serverId) {
        if (userId <= 0 || serverId <= 0 || databaseManager == null) {
            return false;
        }
        return databaseManager.hasOfflineStartPermission(userId, serverId)
                || databaseManager.hasOfflineFilesPermission(userId, serverId)
                || databaseManager.hasOfflinePropertiesPermission(userId, serverId)
                || databaseManager.hasOfflineServerSettingsPermission(userId, serverId);
    }

    private boolean ensureOfflinePermission(HttpExchange exchange, long serverId, String capability) throws IOException {
        if (hasOfflinePermission(exchange, serverId, capability)) {
            return true;
        }
        sendResponseWithStatus(exchange, 403,
                Nd.errorPage("Forbidden. Missing offline permission: "
                        + escapeHtml(capability) + "."));
        return false;
    }

    private boolean ensureServerSettingsPermission(HttpExchange exchange, long serverId, boolean jsonResponse)
            throws IOException {
        long userId = getSessionUserId(exchange);
        if (userId <= 0 || databaseManager == null) {
            if (jsonResponse) {
                sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Forbidden\"}");
            } else {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden. Missing server settings permission."));
            }
            return false;
        }
        boolean isMainAdmin = databaseManager.getMainAdminId().map(id -> id == userId).orElse(false);
        if (isMainAdmin || databaseManager.hasOfflineServerSettingsPermission(userId, serverId)) {
            return true;
        }
        if (jsonResponse) {
            sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Forbidden\"}");
        } else {
            sendResponseWithStatus(exchange, 403,
                    Nd.errorPage("Forbidden. Missing server settings permission."));
        }
        return false;
    }

    private String serverDetailPath(long serverId, String dir) {
        String normalized = trimToEmpty(dir).replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.contains("..")) {
            normalized = "";
        }
        return normalized.isBlank()
                ? "/server?id=" + serverId
                : "/server?id=" + serverId + "&dir=" + encodeForQuery(normalized);
    }

    private String parentDirectoryOf(String relPath) {
        String normalized = trimToEmpty(relPath).replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.contains("..")) {
            return "";
        }
        int idx = normalized.lastIndexOf('/');
        return idx > 0 ? normalized.substring(0, idx) : "";
    }

    private final class ServerFileEditHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                handleGet(exchange);
                return;
            }
            if ("POST".equalsIgnoreCase(method)) {
                handlePost(exchange);
                return;
            }
            sendResponseWithStatus(exchange, 405, "Method Not Allowed");
        }

        private void handleGet(HttpExchange exchange) throws IOException {
            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                sendMissingRequiredId(exchange, "ServerFileEditHandler", null);
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            if (!ensureOfflinePermission(exchange, serverId, "files")) {
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            String relPath = getQueryParam(exchange.getRequestURI().getQuery(), "file");
            if (relPath == null || relPath.isBlank()) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing required file parameter."));
                return;
            }

            Path file = resolveSafePath(contextOpt.get().rootPath(), relPath);
            if (file == null) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden file path."));
                return;
            }
            if (Files.isDirectory(file)) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Cannot edit directories."));
                return;
            }

            String content = "";
            try {
                if (Files.exists(file)) {
                    content = Files.size(file) > 1024L * 1024L
                            ? "File is too large for the web editor (1 MiB limit)."
                            : Files.readString(file, StandardCharsets.UTF_8);
                }
            } catch (IOException ignored) {
            }

            String parentDir = parentDirectoryOf(relPath);
            String backHref = serverDetailPath(serverId, parentDir);
            String editor = "<form method=\"post\" action=\"/server/files/edit\" style=\"display:flex;flex-direction:column;gap:16px\">"
                    + "<input type=\"hidden\" name=\"id\" value=\"" + serverId + "\">"
                    + "<input type=\"hidden\" name=\"file\" value=\"" + escapeHtml(relPath) + "\">"
                    + "<input type=\"hidden\" name=\"dir\" value=\"" + escapeHtml(parentDir) + "\">"
                    + M3.field("Content", "<textarea name=\"content\" spellcheck=\"false\" rows=\"28\" style=\"font-family:'JetBrains Mono',ui-monospace,monospace;font-size:13px\">"
                            + escapeHtml(content) + "</textarea>", null)
                    + "<div style=\"display:flex;gap:8px;flex-wrap:wrap\">" + M3.button("filled", "save", "Save file", "type=\"submit\"")
                    + M3.linkButton("outline", "arrow_back", "Back to files", backHref, null) + "</div></form>";
            String html = HtmlTemplate.page("Edit file", "/", M3.section("edit_document", "Edit <code>" + escapeHtml(relPath) + "</code>", null, editor));
            sendResponse(exchange, html);
        }

        private void handlePost(HttpExchange exchange) throws IOException {
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                serverId = serverIdFromQuery(exchange);
            }
            if (serverId <= 0) {
                sendMissingRequiredId(exchange, "ServerFileEditHandler", params);
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            if (!ensureOfflinePermission(exchange, serverId, "files")) {
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            String relPath = params.get("file");
            String content = params.get("content");
            if (relPath == null || relPath.isBlank() || content == null) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing required parameters."));
                return;
            }
            String returnDir = params.getOrDefault("dir", parentDirectoryOf(relPath));
            if (!enforceGuardrail(exchange, serverId, "file_edit", params, false, serverDetailPath(serverId, returnDir))) {
                return;
            }

            Path file = resolveSafePath(contextOpt.get().rootPath(), relPath);
            if (file == null) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden file path."));
                return;
            }
            if (isProtectedLockFile(file)) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Protected lock file."));
                return;
            }
            if (Files.isDirectory(file)) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Cannot save directory content."));
                return;
            }

            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(file, content, StandardCharsets.UTF_8);
                WebActionLogger.log("FILE_RESCUE_EDIT",
                        "serverId=" + serverId + " path=" + relPath + " by " + getSessionUser(exchange)
                                + " from " + getClientIp(exchange));
                redirect(exchange, serverDetailPath(serverId, returnDir));
            } catch (IOException ex) {
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to save file."));
            }
        }
    }

    private final class ServerFileDeleteHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                serverId = serverIdFromQuery(exchange);
            }
            if (serverId <= 0) {
                sendMissingRequiredId(exchange, "ServerFileDeleteHandler", params);
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            if (!ensureOfflinePermission(exchange, serverId, "files")) {
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            String relPath = params.get("file");
            if (relPath == null || relPath.isBlank()) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing required file parameter."));
                return;
            }
            String returnDir = params.getOrDefault("dir", parentDirectoryOf(relPath));
            if (!enforceGuardrail(exchange, serverId, "file_delete", params, false, serverDetailPath(serverId, returnDir))) {
                return;
            }

            Path rootPath = contextOpt.get().rootPath();
            Path target = resolveSafePath(rootPath, relPath);
            if (target == null) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden file path."));
                return;
            }
            if (target.equals(rootPath)) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Cannot delete server root."));
                return;
            }
            if (isProtectedLockFile(target)) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Protected lock file."));
                return;
            }
            if (!Files.exists(target)) {
                redirect(exchange, serverDetailPath(serverId, returnDir));
                return;
            }
            if (Files.isDirectory(target) && !"1".equals(trimToEmpty(params.get("confirm")))) {
                sendResponseWithStatus(exchange, 400, Nd.errorPage("Deleting a folder needs confirmation."));
                return;
            }

            try {
                if (Files.isDirectory(target)) {
                    try (var walk = Files.walk(target)) {
                        walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                            try {
                                if (!path.equals(rootPath) && !isProtectedLockFile(path)) {
                                    Files.deleteIfExists(path);
                                }
                            } catch (IOException ignored) {
                            }
                        });
                    }
                } else {
                    Files.deleteIfExists(target);
                }
                WebActionLogger.log("FILE_RESCUE_DELETE",
                        "serverId=" + serverId + " path=" + relPath + " by " + getSessionUser(exchange)
                                + " from " + getClientIp(exchange));
                redirect(exchange, serverDetailPath(serverId, returnDir));
            } catch (IOException ex) {
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to delete path."));
            }
        }
    }

    private final class ServerFileRenameHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                serverId = serverIdFromQuery(exchange);
            }
            if (serverId <= 0) {
                sendMissingRequiredId(exchange, "ServerFileRenameHandler", params);
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            if (!ensureOfflinePermission(exchange, serverId, "files")) {
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            String relPath = params.get("file");
            String newName = params.get("new_name");
            if (relPath == null || relPath.isBlank() || newName == null || newName.isBlank()) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing required rename parameters."));
                return;
            }
            String sanitized = newName.trim();
            if (sanitized.contains("/") || sanitized.contains("\\") || sanitized.equals("..") || sanitized.equals(".")
                    || sanitized.indexOf(':') >= 0 || sanitized.indexOf('\0') >= 0) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Use a file name only."));
                return;
            }

            String returnDir = params.getOrDefault("dir", parentDirectoryOf(relPath));
            if (!enforceGuardrail(exchange, serverId, "file_rename", params, false, serverDetailPath(serverId, returnDir))) {
                return;
            }
            Path rootPath = contextOpt.get().rootPath();
            Path source = resolveSafePath(rootPath, relPath);
            if (source == null) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden file path."));
                return;
            }
            if (source.equals(rootPath)) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Cannot rename server root."));
                return;
            }
            if (!Files.exists(source)) {
                redirect(exchange, serverDetailPath(serverId, returnDir));
                return;
            }
            if (isProtectedLockFile(source)) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Protected lock file."));
                return;
            }

            Path parent = source.getParent();
            if (parent == null) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Invalid source path."));
                return;
            }
            Path target = parent.resolve(sanitized).normalize();
            if (!target.startsWith(rootPath) || target.equals(rootPath)) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden target path."));
                return;
            }
            if (isProtectedLockFile(target)) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Protected lock file."));
                return;
            }
            if (target.equals(source)) {
                redirect(exchange, serverDetailPath(serverId, returnDir));
                return;
            }
            if (Files.exists(target)) {
                sendResponseWithStatus(exchange, 409,
                        Nd.errorPage("A file or folder with that name already exists."));
                return;
            }

            try {
                Files.move(source, target);
                WebActionLogger.log("FILE_RESCUE_RENAME",
                        "serverId=" + serverId + " path=" + relPath + " to=" + sanitized
                                + " by " + getSessionUser(exchange)
                                + " from " + getClientIp(exchange));
                redirect(exchange, serverDetailPath(serverId, returnDir));
            } catch (IOException ex) {
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to rename path."));
            }
        }
    }

    private final class ServerFileDownloadHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }

            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing server id."));
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            if (!ensureOfflinePermission(exchange, serverId, "files")) {
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            String relPath = getQueryParam(exchange.getRequestURI().getQuery(), "path");
            if (relPath == null || relPath.isBlank()) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing path parameter."));
                return;
            }

            Path rootPath = contextOpt.get().rootPath();
            Path target = resolveSafePath(rootPath, relPath);
            if (target == null) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden file path."));
                return;
            }
            if (!Files.isRegularFile(target)) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Target is not a regular file."));
                return;
            }

            long fileSize = Files.size(target);
            String fileName = target.getFileName().toString();

            // Probe MIME type; fall back to octet-stream so browsers download rather than display.
            String mime;
            try {
                String probed = Files.probeContentType(target);
                mime = (probed != null) ? probed : "application/octet-stream";
            } catch (IOException e) {
                mime = "application/octet-stream";
            }

            exchange.getResponseHeaders().set("Content-Type", mime);
            exchange.getResponseHeaders().set("Content-Disposition",
                    "attachment; filename=\"" + fileName.replaceAll("[^\\x20-\\x7e]|[\"\\\\]", "_") + "\"; filename*=UTF-8''"
                            + URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20"));
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(fileSize));
            if (isHeadRequest(exchange)) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, fileSize);

            try (OutputStream out = exchange.getResponseBody();
                 InputStream in = Files.newInputStream(target)) {
                byte[] buf = new byte[8192];
                int read;
                while ((read = in.read(buf)) != -1) {
                    out.write(buf, 0, read);
                }
            } catch (IOException ex) {
                logger.fine("File download interrupted for " + relPath + ": " + ex.getMessage());
            }

            WebActionLogger.log("FILE_DOWNLOAD",
                    "serverId=" + serverId + " path=" + relPath
                    + " by " + getSessionUser(exchange)
                    + " from " + getClientIp(exchange));
        }
    }

    private final class ServerPropertiesSaveHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));

            long serverId = parseServerId(params.get("server_id"));
            if (serverId <= 0) {
                serverId = serverIdFromParams(params);
            }
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing required server_id."));
                return;
            }
            if (!ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            if (!ensureOfflinePermission(exchange, serverId, "properties")) {
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404,
                        Nd.errorPage("Server not found."));
                return;
            }

            Path propertiesFile = resolveSafePath(contextOpt.get().rootPath(), "server.properties");
            if (propertiesFile == null) {
                sendResponseWithStatus(exchange, 403,
                        Nd.errorPage("Forbidden properties path."));
                return;
            }

            Map<String, String> submitted = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : params.entrySet()) {
                String rawKey = entry.getKey();
                if (rawKey == null || !rawKey.startsWith("prop.")) {
                    continue;
                }
                String key = sanitizePropertyKey(rawKey.substring("prop.".length()));
                // Property keys are plain dotted names; anything else (spaces, '=', ':') is dropped, not written.
                if (key.isBlank() || !key.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) {
                    continue;
                }
                submitted.put(key, sanitizePropertyValue(entry.getValue()));
            }

            try {
                Path parent = propertiesFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }

                List<String> existingLines = Files.exists(propertiesFile)
                        ? Files.readAllLines(propertiesFile, StandardCharsets.UTF_8)
                        : List.of();

                Map<String, String> pending = new LinkedHashMap<>(submitted);
                List<String> merged = new ArrayList<>();

                for (String line : existingLines) {
                    String parsedKey = extractPropertyKey(line);
                    if (parsedKey == null) {
                        merged.add(line);
                        continue;
                    }
                    if (pending.containsKey(parsedKey)) {
                        merged.add(parsedKey + "=" + pending.remove(parsedKey));
                    } else {
                        merged.add(line);
                    }
                }

                for (Map.Entry<String, String> entry : pending.entrySet()) {
                    merged.add(entry.getKey() + "=" + entry.getValue());
                }

                String newContents = String.join("\n", merged);
                if (!merged.isEmpty()) {
                    newContents += "\n";
                }
                Files.writeString(propertiesFile, newContents, StandardCharsets.UTF_8);

                WebActionLogger.log("SERVER_PROPERTIES_SAVE",
                        "serverId=" + serverId + " keys=" + submitted.size() + " by " + getSessionUser(exchange)
                                + " from " + getClientIp(exchange));
                redirect(exchange, "/server?id=" + serverId);
            } catch (IOException ex) {
                sendResponseWithStatus(exchange, 500,
                        Nd.errorPage("Failed to save server.properties."));
            }
        }

        private String extractPropertyKey(String line) {
            if (line == null) {
                return null;
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
                return null;
            }

            int separator = -1;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c == '=' || c == ':') {
                    separator = i;
                    break;
                }
            }
            if (separator <= 0) {
                return null;
            }

            String key = line.substring(0, separator).trim();
            return sanitizePropertyKey(key);
        }

        private String sanitizePropertyKey(String key) {
            if (key == null) {
                return "";
            }
            String sanitized = key.trim();
            if (sanitized.isEmpty() || sanitized.contains("\n") || sanitized.contains("\r") || sanitized.contains("=")
                    || sanitized.contains(":")) {
                return "";
            }
            return sanitized;
        }

        private String sanitizePropertyValue(String value) {
            if (value == null) {
                return "";
            }
            return value.replace("\r", "").replace("\n", " ");
        }
    }

    /** Header chip of the M3 shell: online/total servers and averaged load for the signed-in user's fleet. */
    private void handleFleetSummary(HttpExchange exchange) throws IOException {
        if (!isAuthenticated(exchange)) {
            sendResponseWithStatus(exchange, 401, "{\"success\":false,\"error\":\"Unauthorized\"}");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        sendResponse(exchange, HtmlTemplate.fleetSummaryJson(getSessionUserId(exchange)));
    }

    private final class StatsApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400, "{\"success\":false,\"error\":\"Missing id\"}");
                return;
            }
            if (!ensureServerAccess(exchange, serverId, true)) {
                return;
            }

            long maxMem = Runtime.getRuntime().maxMemory() / 1024 / 1024;
            long totalMem = Runtime.getRuntime().totalMemory() / 1024 / 1024;
            long freeMem = Runtime.getRuntime().freeMemory() / 1024 / 1024;
            long usedMem = totalMem - freeMem;
            long uptimeSec = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
            long hours = uptimeSec / 3600;
            long mins = (uptimeSec % 3600) / 60;

            double cpuPercent = 0.0;
            try {
                java.lang.management.OperatingSystemMXBean osBean = java.lang.management.ManagementFactory
                        .getOperatingSystemMXBean();
                if (osBean instanceof com.sun.management.OperatingSystemMXBean) {
                    // Use whole-system CPU load, not per-process load.
                    double load = ((com.sun.management.OperatingSystemMXBean) osBean).getSystemCpuLoad();
                    cpuPercent = (load < 0.0) ? 0.0 : (load * 100.0);
                }
            } catch (Exception ignored) {
            }

            String json = String.format(Locale.ROOT,
                    "{\"tps\":%.2f,\"ram_used\":%d,\"ram_max\":%d,\"uptime\":\"%dh %dm\",\"cpuUsage\":%.2f}",
                    20.0,
                    usedMem,
                    maxMem,
                    hours,
                    mins,
                    cpuPercent);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, 200, json);
        }
    }

    private final class ServersApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureAuthenticated(exchange, true)) {
                return;
            }
            if (databaseManager == null) {
                sendJsonResponse(exchange, 500, "{\"success\":false,\"error\":\"Database unavailable\"}");
                return;
            }

            long userId = getSessionUserId(exchange);
            List<DatabaseManager.ServerRecord> servers = userId <= 0 ? List.of() : databaseManager.getServersForUser(userId);
            int onlineCount = 0;
            StringBuilder serverRows = new StringBuilder();

            boolean first = true;
            for (DatabaseManager.ServerRecord server : servers) {
                NativeStatusData nativeData = collectNativeStatusData(server.id(), server);
                ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshot(server.id(), server);
                boolean online = nativeData.online() || snapshot.online();
                if (online) {
                    onlineCount++;
                }

                if (!first) {
                    serverRows.append(',');
                }
                first = false;
                serverRows.append("{\"id\":").append(server.id())
                        .append(",\"name\":\"").append(escapeJson(server.name())).append("\"")
                        .append(",\"usePluginInterface\":").append(server.usePluginInterface())
                        .append(",\"online\":").append(online)
                        .append(",\"status\":\"").append(online ? "online" : "offline").append("\"")
                        .append(",\"tps\":").append(String.format(Locale.ROOT, "%.2f", nativeData.tps()))
                        .append(",\"cpu\":").append(String.format(Locale.ROOT, "%.2f", nativeData.cpu()))
                        .append(",\"ramUsed\":").append(nativeData.ramMb())
                        .append(",\"ramMax\":").append(Math.max(nativeData.maxRamObserved(), snapshot.ramMaxMb()))
                        .append('}');
            }
            String json = "{\"success\":true,\"onlineCount\":" + onlineCount
                    + ",\"total\":" + servers.size()
                    + ",\"servers\":[" + serverRows + "]}";
            sendJsonResponse(exchange, 200, json);
        }
    }

    private final class InstallProgressApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureAuthenticated(exchange, true)) {
                return;
            }

            long userId = getSessionUserId(exchange);
            List<String> lines = installProgressByUser.getOrDefault(userId, List.of());
            boolean done = Boolean.TRUE.equals(installDoneByUser.getOrDefault(userId, Boolean.FALSE));
            String error = installErrorByUser.getOrDefault(userId, null);
            String redirect = installRedirectByUser.getOrDefault(userId, null);

            StringBuilder json = new StringBuilder("{\"success\":true");
            json.append(",\"done\":").append(done);
            if (error != null) {
                json.append(",\"error\":\"").append(escapeJson(error)).append("\"");
            } else {
                json.append(",\"error\":null");
            }
            if (redirect != null) {
                json.append(",\"redirect\":\"").append(escapeJson(redirect)).append("\"");
            } else {
                json.append(",\"redirect\":null");
            }
            json.append(",\"lines\":[");
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                json.append('"').append(escapeJson(lines.get(i))).append('"');
            }
            json.append("]}");
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, 200, json.toString());
        }
    }

    private final class RestartApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                sendResponseWithStatus(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.updates.write", true)) {
                return;
            }
            if (!canControlSystem(getSessionUser(exchange))) {
                sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"Only the main admin and people they trust may restart NeoDash.\"}");
                return;
            }
            if (!GithubUpdater.UPDATE_READY) {
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                sendResponseWithStatus(exchange, 409,
                        "{\"success\":false,\"error\":\"Restart is only available after update download.\"}");
                return;
            }

            logger.info("[System] Restart requested via Web-UI.");
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, 200, "{\"success\":true}");
            scheduleRestartExit();
        }
    }

    private final class UpdatesDownloadHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.updates.write", false)) {
                return;
            }

            GithubUpdater updater = NeoDash.getGithubUpdater();
            if (updater == null) {
                redirect(exchange, "/updates?error=" + encodeForQuery("Updater is unavailable."));
                return;
            }

            GithubUpdater.DownloadResult result = updater.downloadLatestNeoDashUpdate(resolveCurrentNeoDashVersion());
            if (result.downloaded()) {
                redirect(exchange, "/updates?message=" + encodeForQuery(result.message()));
            } else {
                redirect(exchange, "/updates?error=" + encodeForQuery(result.message()));
            }
        }
    }

    private final class UpdatesApplyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.updates.write", false)) {
                return;
            }
            if (!canControlSystem(getSessionUser(exchange))) {
                redirect(exchange, "/updates?error=" + encodeForQuery("Only the main admin and people they trust may restart NeoDash."));
                return;
            }
            if (!GithubUpdater.UPDATE_READY) {
                redirect(exchange, "/updates?error=" + encodeForQuery("No downloaded update is ready to apply."));
                return;
            }

            logger.info("[System] Restart requested via Web-UI.");
            sendResponseWithStatus(exchange, 200,
                    HtmlTemplate.authPage("Restarting", dash.web.Nd.restartNotice()));
            scheduleRestartExit();
        }
    }

    /** Usernames (lower case) the main admin allowed to update, restart and stop NeoDash. */
    private java.util.Set<String> systemControlUsers() {
        java.util.Set<String> users = new java.util.LinkedHashSet<>();
        if (databaseManager == null) return users;
        for (String name : databaseManager.getGlobalSetting("system_control_users", "").split(",")) {
            String clean = name.trim().toLowerCase(Locale.ROOT);
            if (!clean.isEmpty()) users.add(clean);
        }
        return users;
    }

    /** Main admin, or a user the main admin granted system control. Role permissions and "*" never grant it. */
    private boolean canControlSystem(String username) {
        if (username == null || username.isBlank() || auth == null) return false;
        if (auth.isMainAdmin(username)) return true;
        return databaseManager != null
                && databaseManager.getUserByUsername(username).isPresent()
                && systemControlUsers().contains(username.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Extracts a downloaded ZIP with the same containment rules the .mrpack path uses: every entry must stay inside
     * the target folder (no absolute paths, no "..", no links), with limits on entry count and unpacked size.
     */
    private static void extractZipContained(Path zipFile, Path targetDir) throws IOException {
        Path root = targetDir.toAbsolutePath().normalize();
        long total = 0L;
        int count = 0;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(zipFile.toFile())) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                java.util.zip.ZipEntry entry = entries.nextElement();
                if (++count > 50_000) {
                    throw new IOException("Modpack ZIP has too many entries.");
                }
                Path destination = PathSecurity.resolveContained(root, entry.getName());
                if (destination == null) {
                    throw new IOException("Modpack ZIP contains an unsafe path.");
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                    continue;
                }
                Files.createDirectories(destination.getParent());
                try (InputStream in = zip.getInputStream(entry);
                        java.io.OutputStream out = Files.newOutputStream(destination)) {
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        total += read;
                        if (total > 4L * 1024L * 1024L * 1024L) {
                            throw new IOException("Modpack ZIP is larger than the 4 GiB extraction limit.");
                        }
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    /** A Dash bridge jar must ship a plugin.yml whose main class lives in the dash package. */
    private static boolean bridgePluginMainIsDash(java.util.zip.ZipFile zip) throws IOException {
        java.util.zip.ZipEntry entry = zip.getEntry("plugin.yml");
        if (entry == null || entry.getSize() > 256L * 1024L) {
            return false;
        }
        try (InputStream in = zip.getInputStream(entry)) {
            String yml = new String(in.readNBytes(256 * 1024), StandardCharsets.UTF_8);
            return Pattern.compile("(?m)^main:\\s*['\"]?dash\\.[A-Za-z0-9_.$]+['\"]?\\s*$").matcher(yml).find();
        }
    }

    private final class SystemControlHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI() == null ? "" : exchange.getRequestURI().getPath();
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"error\":\"Method Not Allowed\"}");
                return;
            }
            if (!ensureAuthenticated(exchange, true)) {
                return;
            }
            String actor = getSessionUser(exchange);
            String ip = exchange.getRemoteAddress() == null ? "" : exchange.getRemoteAddress().getAddress().getHostAddress();
            if (path.startsWith("/system/bridges/")) {
                if (!ensureWebPermission(exchange, "dash.web.updates.write", true)) return;
                // These jars are installed on managed servers as plugin/mod code, so the same people who may
                // upload NeoDash itself (Main-Admin and those they trust) are the only ones who may touch them.
                if (!canControlSystem(actor)) {
                    sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"Only the main admin and people they trust may change the bridge library.\"}");
                    return;
                }
                String name = trimToEmpty(getQueryParam(exchange.getRequestURI().getQuery(), "name")).replaceAll("[^A-Za-z0-9._+-]", "");
                String lower = name.toLowerCase(Locale.ROOT);
                if (!lower.matches("(dash|fabricdash|forgedash)-[a-z0-9.+_-]+\\.jar")) {
                    sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Name the file like dash-4.5.jar, fabricdash-mc26.3-4.5.jar or forgedash-mc26.3-4.5.jar.\"}");
                    return;
                }
                Path dir = bridgeLibrary();
                Files.createDirectories(dir);
                Path target = dir.resolve(name).normalize();
                if (!target.startsWith(dir)) {
                    sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Invalid file name.\"}");
                    return;
                }
                if ("/system/bridges/delete".equals(path)) {
                    Files.deleteIfExists(target);
                    WebActionLogger.log("BRIDGE_LIBRARY_DELETE", "file=" + name, actor, ip);
                    sendJsonResponse(exchange, 200, "{\"success\":true}");
                    return;
                }
                try (InputStream body = exchange.getRequestBody()) {
                    dash.security.ArchiveSecurity.copyFileAtomically(body, target, 128L * 1024L * 1024L);
                }
                try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(target.toFile())) {
                    boolean valid = lower.startsWith("dash-") ? bridgePluginMainIsDash(zip)
                            : lower.startsWith("fabricdash-") ? zip.getEntry("fabric.mod.json") != null
                            : zip.getEntry("META-INF/neoforge.mods.toml") != null;
                    if (!valid) throw new IOException("not the package its name says");
                } catch (IOException ex) {
                    Files.deleteIfExists(target);
                    sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"This jar is not a matching Dash, FabricDash or ForgeDash build.\"}");
                    return;
                }
                bridgeAvailabilityCache.clear();
                WebActionLogger.log("BRIDGE_LIBRARY_ADD", "file=" + name, actor, ip);
                sendJsonResponse(exchange, 200, "{\"success\":true}");
                return;
            }
            if ("/system/access".equals(path)) {
                Map<String, String> params = parseFormData(new String(readRequestBodyStrict(exchange, 16L * 1024L), StandardCharsets.UTF_8));
                if (!auth.isMainAdmin(actor)) {
                    sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"Only the main admin can hand out system control.\"}");
                    return;
                }
                String target = trimToEmpty(params.get("username"));
                Optional<DatabaseManager.UserRecord> user = databaseManager.getUserByUsername(target);
                if (user.isEmpty() || user.get().mainAdmin()) {
                    sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"Unknown user.\"}");
                    return;
                }
                boolean enable = isChecked(params, "enabled");
                java.util.Set<String> users = systemControlUsers();
                users.removeIf(name -> databaseManager.getUserByUsername(name).isEmpty());
                if (enable) users.add(user.get().username().toLowerCase(Locale.ROOT));
                else users.remove(user.get().username().toLowerCase(Locale.ROOT));
                databaseManager.setGlobalSetting("system_control_users", String.join(",", users));
                WebActionLogger.log(enable ? "SYSTEM_CONTROL_GRANT" : "SYSTEM_CONTROL_REVOKE", "user=" + user.get().username(), actor, ip);
                sendJsonResponse(exchange, 200, "{\"success\":true,\"enabled\":" + enable + "}");
                return;
            }
            if (!canControlSystem(actor)) {
                sendJsonResponse(exchange, 403, "{\"success\":false,\"error\":\"Only the main admin and people they trust may update, restart or stop NeoDash.\"}");
                return;
            }
            switch (path) {
                case "/system/update/upload" -> {
                    try (InputStream body = exchange.getRequestBody()) {
                        ManualUpdate.Staged staged = ManualUpdate.stage(body, actor);
                        String running = ManualUpdate.runningVersion();
                        int cmp = ManualUpdate.compare(staged.version(), running);
                        WebActionLogger.log("SYSTEM_UPDATE_UPLOAD", "version=" + staged.version() + " sha256=" + staged.sha256(), actor, ip);
                        sendJsonResponse(exchange, 200, "{\"success\":true,\"version\":\"" + escapeJson(staged.version()) + "\",\"running\":\"" + escapeJson(running)
                                + "\",\"compare\":" + cmp + ",\"size\":" + staged.size() + ",\"sha256\":\"" + staged.sha256() + "\"}");
                    } catch (IOException ex) {
                        int status = ex.getMessage() != null && ex.getMessage().contains("exceeds") ? 413 : 400;
                        sendJsonResponse(exchange, status, "{\"success\":false,\"error\":\"" + escapeJson(ex.getMessage()) + "\"}");
                    }
                }
                case "/system/update/discard" -> {
                    ManualUpdate.discard();
                    sendJsonResponse(exchange, 200, "{\"success\":true}");
                }
                case "/system/update/install" -> {
                    try {
                        String version = ManualUpdate.install();
                        WebActionLogger.log("SYSTEM_UPDATE_INSTALL", "version=" + version, actor, ip);
                        sendJsonResponse(exchange, 200, "{\"success\":true,\"version\":\"" + escapeJson(version) + "\"}");
                    } catch (IOException ex) {
                        sendJsonResponse(exchange, 400, "{\"success\":false,\"error\":\"" + escapeJson(ex.getMessage()) + "\"}");
                    }
                }
                case "/system/restart" -> {
                    WebActionLogger.log("SYSTEM_RESTART", "requested from the web panel", actor, ip);
                    logger.info("[System] Restart requested by " + actor + ".");
                    sendJsonResponse(exchange, 200, "{\"success\":true}");
                    scheduleRestartExit();
                }
                case "/system/stop" -> {
                    WebActionLogger.log("SYSTEM_STOP", "requested from the web panel", actor, ip);
                    logger.info("[System] Stop requested by " + actor + ".");
                    sendJsonResponse(exchange, 200, "{\"success\":true}");
                    scheduleExit(0);
                }
                default -> sendJsonResponse(exchange, 404, "{\"success\":false,\"error\":\"Not Found\"}");
            }
        }
    }

    private void scheduleExit(int code) {
        Thread exit = new Thread(() -> {
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            System.exit(code);
        }, "neodash-exit");
        exit.setDaemon(true);
        exit.start();
        Thread halt = new Thread(() -> {
            try {
                Thread.sleep(15000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            Runtime.getRuntime().halt(code);
        }, "neodash-exit-halt");
        halt.setDaemon(true);
        halt.start();
    }

    private void scheduleRestartExit() {
        // Exit with code 1 so systemd Restart=on-failure triggers a service restart.
        // Use dedicated threads instead of the shared scheduler so restart still works
        // even if scheduler threads are blocked or already shutting down.
        Thread restartThread = new Thread(() -> {
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            System.exit(1);
        }, "neodash-restart-exit");
        restartThread.setDaemon(true);
        restartThread.start();

        // Safety net: if shutdown hooks block for too long, force process termination
        // so systemd can start the updated process.
        Thread haltFallback = new Thread(() -> {
            try {
                Thread.sleep(15000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            Runtime.getRuntime().halt(1);
        }, "neodash-restart-halt");
        haltFallback.setDaemon(true);
        haltFallback.start();
    }

    private Optional<BridgeConfigAutoDetection> detectBridgeConfig(Path serverDir) {
        if (serverDir == null) {
            return Optional.empty();
        }
        Path normalized = serverDir.toAbsolutePath().normalize();
        for (Path candidate : bridgeConfigCandidates(normalized)) {
            if (!Files.isRegularFile(candidate)) {
                continue;
            }
            BridgeConfigAutoDetection parsed = parseBridgeConfig(candidate);
            if (parsed.panelPort().isPresent()
                    || parsed.bridgePort().isPresent()
                    || parsed.bridgeSecret().isPresent()) {
                return Optional.of(parsed);
            }
        }
        return Optional.empty();
    }

    private List<Path> bridgeConfigCandidates(Path serverDir) {
        return List.of(
                serverDir.resolve("plugins").resolve("Dash").resolve("config.yml"),
                serverDir.resolve("plugins").resolve("NeoBridge").resolve("config.yml"),
                serverDir.resolve("config").resolve("Dash").resolve("config.yml"),
                serverDir.resolve("config").resolve("fabricdash").resolve("config.yml"),
                serverDir.resolve("config").resolve("FabricDash").resolve("config.yml"),
                serverDir.resolve("config").resolve("forgedash").resolve("config.yml"),
                serverDir.resolve("config").resolve("ForgeDash").resolve("config.yml"));
    }

    private BridgeConfigAutoDetection parseBridgeConfig(Path configPath) {
        Integer panelPort = null;
        Integer bridgePort = null;
        String bridgeSecret = null;
        String currentSection = "";
        try {
            for (String line : Files.readAllLines(configPath, StandardCharsets.UTF_8)) {
                if (line == null) {
                    continue;
                }
                String trimmed = line.trim();
                if (trimmed.isBlank() || trimmed.startsWith("#")) {
                    continue;
                }
                boolean isIndented = line.startsWith(" ") || line.startsWith("\t");
                if (!isIndented) {
                    if (trimmed.endsWith(":") && !trimmed.contains(": ")) {
                        currentSection = trimmed.substring(0, trimmed.length() - 1).toLowerCase(Locale.ROOT);
                        continue;
                    }
                    currentSection = "";
                }

                int colon = trimmed.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String rawKey = trimmed.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String rawValue = sanitizeYamlScalar(trimmed.substring(colon + 1).trim());
                boolean inBridgeSection = "bridge".equals(currentSection);

                if ("port".equals(rawKey)) {
                    Integer parsedPort = parsePositivePortOrNull(rawValue);
                    if (parsedPort != null) {
                        if (inBridgeSection) {
                            bridgePort = parsedPort;
                        } else {
                            panelPort = parsedPort;
                        }
                    }
                    continue;
                }

                if ("bridge-port".equals(rawKey)
                        || "bridge_port".equals(rawKey)
                        || "bridge-api-port".equals(rawKey)
                        || "bridge_api_port".equals(rawKey)
                        || "api-port".equals(rawKey)
                        || "api_port".equals(rawKey)) {
                    Integer parsedPort = parsePositivePortOrNull(rawValue);
                    if (parsedPort != null) {
                        bridgePort = parsedPort;
                    }
                    continue;
                }

                boolean isSecretKey = "secret".equals(rawKey)
                        || "api-secret".equals(rawKey)
                        || "api_secret".equals(rawKey)
                        || "bridge-secret".equals(rawKey)
                        || "bridge_secret".equals(rawKey)
                        || "password".equals(rawKey);
                if (isSecretKey && (inBridgeSection || !isIndented) && !rawValue.isBlank()) {
                    bridgeSecret = rawValue;
                }
            }
        } catch (IOException ignored) {
        }

        return new BridgeConfigAutoDetection(
                Optional.ofNullable(panelPort),
                Optional.ofNullable(bridgePort),
                Optional.ofNullable(bridgeSecret),
                configPath.toAbsolutePath().normalize());
    }

    private Integer parsePositivePortOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed < 1 || parsed > 65535) {
                return null;
            }
            return parsed;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String sanitizeYamlScalar(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim();
        int commentIndex = value.indexOf('#');
        if (commentIndex >= 0) {
            value = value.substring(0, commentIndex).trim();
        }
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
            value = value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    /** Checks whether the given bridge secret matches known Dash/FabricDash/ForgeDash bridge config files. */
    private boolean checkSecretAgainstPluginConfig(String pathToDir, String secret) {
        if (pathToDir == null || pathToDir.isBlank() || secret == null || secret.isBlank()) return false;
        try {
            Path serverDir = resolveHostPath(pathToDir);
            Optional<BridgeConfigAutoDetection> detected = detectBridgeConfig(serverDir);
            if (detected.isEmpty() || detected.get().bridgeSecret().isEmpty()) {
                return false;
            }
            byte[] expected = detected.get().bridgeSecret().get().trim().getBytes(StandardCharsets.UTF_8);
            byte[] provided = secret.trim().getBytes(StandardCharsets.UTF_8);
            return MessageDigest.isEqual(expected, provided);
        } catch (Exception ignored) {
            return false;
        }
    }

    private final class UpdatesCheckHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.updates.read", false)) return;
            GithubUpdater updater = NeoDash.getGithubUpdater();
            if (updater == null) {
                redirect(exchange, "/updates?error=" + encodeForQuery("Updater is unavailable."));
                return;
            }
            String currentVersion = resolveCurrentNeoDashVersion();
            updater.checkForUpdates(currentVersion);
            updater.getLatestDashVersion();
            updater.getLatestFabricDashVersion();
            updater.getLatestForgeDashVersion();
            redirect(exchange, "/updates?message=" + encodeForQuery("Update check triggered. Results will appear shortly."));
        }
    }

    private void sendAuditExport(HttpExchange exchange, String search, String format) throws IOException {
        AuditDataManager audit = NeoDash.getAuditDataManager();
        List<AuditDataManager.AuditEntry> entries = audit == null
                ? List.of()
                : (search == null || search.isBlank()
                        ? audit.getRecentLogs(5000)
                        : audit.searchLogs(search, 5000));
        String normalizedFormat = "json".equalsIgnoreCase(format) ? "json" : "csv";
        if ("json".equals(normalizedFormat)) {
            StringBuilder json = new StringBuilder("[");
            for (int i = 0; i < entries.size(); i++) {
                AuditDataManager.AuditEntry entry = entries.get(i);
                if (i > 0) {
                    json.append(',');
                }
                json.append("{")
                        .append("\"id\":").append(entry.id()).append(',')
                        .append("\"timestamp\":").append(entry.timestamp()).append(',')
                        .append("\"time\":\"").append(escapeJson(entry.getFormattedTime())).append("\",")
                        .append("\"username\":\"").append(escapeJson(entry.username())).append("\",")
                        .append("\"action\":\"").append(escapeJson(entry.action())).append("\",")
                        .append("\"details\":\"").append(escapeJson(entry.details())).append("\",")
                        .append("\"ipAddress\":\"").append(escapeJson(entry.ipAddress())).append("\"")
                        .append("}");
            }
            json.append(']');
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"neodash-audit.json\"");
            sendResponseWithStatus(exchange, 200, json.toString());
            return;
        }

        StringBuilder csv = new StringBuilder("id,timestamp,time,username,action,details,ip_address\n");
        for (AuditDataManager.AuditEntry entry : entries) {
            csv.append(entry.id()).append(',')
                    .append(entry.timestamp()).append(',')
                    .append(csvCell(entry.getFormattedTime())).append(',')
                    .append(csvCell(entry.username())).append(',')
                    .append(csvCell(entry.action())).append(',')
                    .append(csvCell(entry.details())).append(',')
                    .append(csvCell(entry.ipAddress()))
                    .append('\n');
        }
        exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=utf-8");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"neodash-audit.csv\"");
        sendResponseWithStatus(exchange, 200, csv.toString());
    }

    private String csvCell(String value) {
        String safe = value == null ? "" : value;
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    private final class MaintenanceBackupHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                redirectMaintenance(exchange, serverId, null, "Missing server id.");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                return;
            }
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                redirectMaintenance(exchange, serverId, null, "Server not found.");
                return;
            }

            String target = trimToEmpty(params.getOrDefault("target", "local"));
            if (!"local".equalsIgnoreCase(target) && !"gdrive".equalsIgnoreCase(target)) {
                redirectMaintenance(exchange, serverId, null, "Unsupported backup target. Choose local or Google Drive.");
                return;
            }
            if ("gdrive".equalsIgnoreCase(target)
                    && !Boolean.parseBoolean(cloudSetting("cloud-backups.gdrive.connected", "false"))) {
                redirectMaintenance(exchange, serverId, null,
                        "Connect Google Drive in Notifications before selecting that backup target.");
                return;
            }
            try {
                Path backup = createMaintenanceBackup(contextOpt.get(),
                        trimToEmpty(params.getOrDefault("scope", "all")),
                        target);
                String suffix = "";
                if (!"local".equalsIgnoreCase(target)) {
                    if ("gdrive".equalsIgnoreCase(target)) {
                        try {
                            String driveId = uploadBackupToGoogleDrive(backup, contextOpt.get().server().name());
                            suffix = " Uploaded to Google Drive" + (driveId.isBlank() ? "." : " as Drive file " + driveId + ".");
                        } catch (Exception uploadEx) {
                            suffix = " Local restore point is safe, but Google Drive upload failed: "
                                    + uploadEx.getMessage() + ".";
                        }
                    }
                }
                redirectMaintenance(exchange, serverId,
                        "Verified backup created: " + backup.getFileName() + "." + suffix,
                        null);
            } catch (Exception ex) {
                redirectMaintenance(exchange, serverId, null, "Backup failed: " + ex.getMessage());
            }
        }
    }

    /**
     * Read-only "what would change" preview of a rollback: compares the backup ZIP with the server folder (added, changed,
     * newer files per top folder) under the same rights as the rollback itself. The NeoDash folders and lock files are never
     * compared; time and size are bounded (a huge world shows a partial result instead of hanging the request).
     */
    private final class MaintenanceRestorePreviewHandler implements HttpHandler {
        private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean();

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            String rawQuery = exchange.getRequestURI().getRawQuery();
            long serverId = parseServerId(getQueryParam(rawQuery, "server_id"));
            boolean json = "json".equals(getQueryParam(rawQuery, "format"));
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400, json ? "{\"ok\":false,\"error\":\"Missing server id.\"}" : Nd.errorPage("Missing server id."));
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, false, true, json)) {
                return;
            }
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            Path backup = contextOpt.isEmpty() ? null : locateMaintenanceBackup(contextOpt.get().rootPath(), getQueryParam(rawQuery, "backup"));
            dash.backupdiff.BackupDiff.Result result;
            if (backup == null) {
                result = new dash.backupdiff.BackupDiff.Result("", 0, 0L, 0, 0, 0, 0, 0L, 0L, 0L, 0, 0, List.of(), false, "", 0L,
                        contextOpt.isEmpty() ? "Server not found." : "The backup was not found.");
            } else {
                if (!running.compareAndSet(false, true)) {
                    exchange.getResponseHeaders().set("Retry-After", "5");
                    sendResponseWithStatus(exchange, 429, json ? "{\"ok\":false,\"error\":\"busy\"}"
                            : Nd.errorPage("A preview is already running. Try again in a moment."));
                    return;
                }
                try {
                    Path root = contextOpt.get().rootPath().toAbsolutePath().normalize();
                    Path neodashDir = root.resolve(".neodash");
                    Path dataRoot = NeoDash.getDataRoot() == null ? null : NeoDash.getDataRoot().toAbsolutePath().normalize();
                    result = dash.backupdiff.BackupDiff.compute(backup, root,
                            p -> p.startsWith(neodashDir) || (dataRoot != null && p.startsWith(dataRoot)) || isProtectedLockFile(p),
                            dash.backupdiff.BackupDiff.Budget.defaults(), System::currentTimeMillis);
                } finally {
                    running.set(false);
                }
            }
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            int status = result.ok() ? 200 : 404;
            if (json) {
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                sendResponseWithStatus(exchange, status, dash.backupdiff.BackupDiff.json(result));
                return;
            }
            String body = dash.backupdiff.BackupDiffUi.body(result, "/maintenance?id=" + serverId, "Back to maintenance");
            sendResponseWithStatus(exchange, status, HtmlTemplate.page("Restore preview", "/maintenance",
                    M3.section("difference", "What would change", null, body)));
        }
    }

    private final class MaintenanceRestoreHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                redirectMaintenance(exchange, serverId, null, "Missing server id.");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                return;
            }
            if (!enforceGuardrail(exchange, serverId, "maintenance_restore", params, false,
                    "/maintenance?id=" + serverId)) {
                return;
            }
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                redirectMaintenance(exchange, serverId, null, "Server not found.");
                return;
            }

            ServerContext context = contextOpt.get();
            if (isLocalServerProcessRunning(context.server())
                    || isTcpPortReachable(resolveProbeHost(context.server()), context.server().port(), 1000)
                    || ServerStateCache.getSnapshot(context.serverId(), context.server()).online()) {
                redirectMaintenance(exchange, serverId, null, "Stop the server before rollback.");
                return;
            }

            try {
                Path backup = locateMaintenanceBackup(context.rootPath(), params.get("backup"));
                if (backup == null) {
                    redirectMaintenance(exchange, serverId, null, "Backup not found.");
                    return;
                }
                Path safety = createMaintenanceBackup(context, "all", "local");
                int files = restoreMaintenanceBackup(context.rootPath(), backup);
                WebActionLogger.log("MAINTENANCE_ROLLBACK",
                        "serverId=" + serverId + " backup=" + backup.getFileName()
                                + " safety=" + safety.getFileName()
                                + " files=" + files
                                + " from " + getClientIp(exchange));
                redirectMaintenance(exchange, serverId,
                        "Rollback applied from " + backup.getFileName()
                                + ". Safety backup created first: " + safety.getFileName() + ".",
                        null);
            } catch (Exception ex) {
                redirectMaintenance(exchange, serverId, null, "Rollback failed: " + ex.getMessage());
            }
        }
    }

    private final class MaintenanceCrashActionHandler implements HttpHandler {
        private final boolean delete;

        private MaintenanceCrashActionHandler(boolean delete) {
            this.delete = delete;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0 || !ensureServerCapability(exchange, serverId, false, false, true, false)) {
                return;
            }
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                redirectMaintenance(exchange, serverId, null, "Server not found.");
                return;
            }
            String fileName = safeMaintenanceFileName(params.get("file"), "");
            if (fileName.isBlank() || !fileName.toLowerCase(Locale.ROOT).endsWith(".txt")) {
                redirectMaintenance(exchange, serverId, null, "Crash report not found.");
                return;
            }
            Path crashDir = contextOpt.get().rootPath().resolve("crash-reports").toAbsolutePath().normalize();
            Path report = crashDir.resolve(fileName).normalize();
            if (!report.startsWith(crashDir) || Files.isSymbolicLink(report)
                    || !Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) {
                redirectMaintenance(exchange, serverId, null, "Crash report not found.");
                return;
            }
            try {
                if (delete) {
                    Files.delete(report);
                } else {
                    Path reviewed = crashDir.resolve(fileName + ".reviewed").normalize();
                    if (Files.exists(reviewed, LinkOption.NOFOLLOW_LINKS)) {
                        reviewed = crashDir.resolve(fileName + "." + System.currentTimeMillis() + ".reviewed").normalize();
                    }
                    Files.move(report, reviewed);
                }
                WebActionLogger.log(delete ? "MAINTENANCE_CRASH_DELETE" : "MAINTENANCE_CRASH_REVIEW",
                        "serverId=" + serverId + " file=" + fileName + " by " + actorName(exchange)
                                + " from " + getClientIp(exchange));
                redirectMaintenance(exchange, serverId,
                        delete ? "Crash report deleted." : "Crash report marked reviewed.", null);
            } catch (IOException ex) {
                redirectMaintenance(exchange, serverId, null, "Crash report action failed safely.");
            }
        }
    }

    private final class MaintenanceInstallModrinthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                redirectMaintenance(exchange, serverId, null, "Missing server id.");
                return;
            }
            if (pluginMaintenanceMovedToLocalDashboard()) {
                redirectMaintenance(exchange, serverId, null,
                        "Plugin and mod installation moved to the local Dash/FabricDash/ForgeDash maintenance page.");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                return;
            }
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                redirectMaintenance(exchange, serverId, null, "Server not found.");
                return;
            }

            ServerContext context = contextOpt.get();
            String platform = trimToEmpty(params.getOrDefault("platform", "modrinth")).toLowerCase(Locale.ROOT);
            String project = trimToEmpty(params.get("project"));
            String mcVersion = trimToEmpty(params.get("minecraft_version"));
            String channel = trimToEmpty(params.getOrDefault("channel", "release")).toLowerCase(Locale.ROOT);
            if (project.isBlank()) {
                redirectMaintenance(exchange, serverId, null, "Project slug or URL is required.");
                return;
            }
            if (!Set.of("modrinth", "spigot", "trusted").contains(platform)) {
                redirectMaintenance(exchange, serverId, null, "Unsupported installation platform.");
                return;
            }
            if (!Set.of("release", "beta", "alpha").contains(channel)) {
                redirectMaintenance(exchange, serverId, null, "Unsupported release channel.");
                return;
            }
            if ("modrinth".equals(platform) && mcVersion.isBlank()) {
                redirectMaintenance(exchange, serverId, null,
                        "Minecraft version is required for a compatible Modrinth installation.");
                return;
            }
            if (("spigot".equals(platform) || "trusted".equals(platform))
                    && !trimToEmpty(params.get("sha256")).matches("(?i)[a-f0-9]{64}")) {
                redirectMaintenance(exchange, serverId, null,
                        "Direct JAR installs require a 64-character SHA-256 digest.");
                return;
            }

            try {
                PreparedJarInstall prepared;
                if ("spigot".equals(platform) || "trusted".equals(platform)) {
                    prepared = prepareDirectTrustedJar(
                            context,
                            project,
                            params.get("file_name"),
                            params.get("sha256"),
                            platform);
                } else {
                    prepared = prepareModrinthProject(context, project, mcVersion, channel);
                }

                Optional<Path> safetyBackup = createAutomaticSafetyBackupIfPossible(context, "plugins",
                        "pre-plugin-install", "plugin install", getClientIp(exchange));
                InstalledArtifact installed;
                try {
                    installed = commitPreparedJar(context, prepared);
                } finally {
                    Files.deleteIfExists(prepared.temporary());
                }
                WebActionLogger.log("MAINTENANCE_PLUGIN_INSTALL",
                        "serverId=" + serverId
                                + " source=" + installed.source()
                                + " file=" + installed.fileName()
                                + " restorePoint=" + installed.restorePoint()
                                + safetyBackup.map(path -> " safetyBackup=" + path.getFileName()).orElse("")
                                + " from " + getClientIp(exchange));
                redirectMaintenance(exchange, serverId,
                        "Installed " + installed.fileName() + " into " + installed.destination()
                                + ". Restore point: " + installed.restorePoint()
                                + safetyBackup.map(path -> ". Backup: " + path.getFileName()).orElse("")
                                + ". Restart the server to load it.",
                        null);
            } catch (Exception ex) {
                redirectMaintenance(exchange, serverId, null, "Install failed: " + ex.getMessage());
            }
        }

        private PreparedJarInstall prepareModrinthProject(ServerContext context, String rawProject,
                String mcVersion, String channel) throws IOException {
            String project = extractModrinthProject(rawProject);
            if (project.isBlank()) {
                throw new IllegalArgumentException("Invalid Modrinth project slug.");
            }
            String serverType = inferMaintenanceServerType(context.server(), context.rootPath());
            String loader = maintenanceLoader(serverType);
            ModrinthFile file = resolveModrinthFile(project, loader, mcVersion, channel)
                    .orElseThrow(() -> new IllegalStateException(
                            "No compatible Modrinth jar found for loader " + loader
                                    + (mcVersion.isBlank() ? "" : " and Minecraft " + mcVersion) + "."));
            return prepareDownloadedJar(context, file.url(), file.filename(), file.sha512(), file.sha1(),
                    "Modrinth:" + project + ":" + loader, maintenanceDestinationFolder(serverType));
        }

        private PreparedJarInstall prepareDirectTrustedJar(ServerContext context,
                String rawUrl,
                String rawFileName,
                String rawSha256,
                String sourceType) throws IOException {
            String sha256 = trimToEmpty(rawSha256);
            if (!sha256.matches("(?i)[a-f0-9]{64}")) {
                throw new IllegalArgumentException("A 64-character SHA-256 digest is required for direct JAR installs.");
            }
            URI uri;
            try {
                uri = URI.create(trimToEmpty(rawUrl));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("The direct JAR URL is invalid.", ex);
            }
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getFragment() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)) {
                throw new IllegalArgumentException("Direct JAR installs require a public HTTPS URL on port 443.");
            }
            String fallbackName = safeMaintenanceFileName(uri.getPath(), "plugin.jar");
            String fileName = safeMaintenanceFileName(rawFileName, fallbackName);
            if (!fileName.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                fileName += ".jar";
            }
            String serverType = inferMaintenanceServerType(context.server(), context.rootPath());
            String destinationFolder = maintenanceDestinationFolder(serverType);
            Path root = context.rootPath().toAbsolutePath().normalize();
            Path destinationDir = root.resolve(destinationFolder).normalize();
            Path target = destinationDir.resolve(fileName).normalize();
            if (!destinationDir.startsWith(root) || !target.startsWith(destinationDir)) {
                throw new IOException("Invalid direct JAR destination.");
            }
            if (Files.isSymbolicLink(destinationDir) || Files.isSymbolicLink(target)) {
                throw new IOException("Symbolic-link JAR destinations are not supported.");
            }
            Path tmpDir = root.resolve(".neodash").resolve("downloads").normalize();
            Files.createDirectories(tmpDir);
            Path tmp = Files.createTempFile(tmpDir, "direct-install-", ".jar");
            try {
                downloadMaintenanceBinary(uri.toString(), tmp);
                verifyMaintenanceHash(tmp, sha256, "SHA-256");
                return new PreparedJarInstall(tmp, target, fileName, destinationFolder,
                        sourceType + ":" + uri.getHost());
            } catch (Exception ex) {
                Files.deleteIfExists(tmp);
                if (ex instanceof IOException ioException) {
                    throw ioException;
                }
                throw ex;
            }
        }

        private PreparedJarInstall prepareDownloadedJar(ServerContext context,
                String downloadUrl,
                String rawFileName,
                String sha512,
                String sha1,
                String source,
                String destinationFolder) throws IOException {
            if (sha512 == null || !sha512.trim().matches("(?i)[a-f0-9]{128}")) {
                throw new IOException("A valid SHA-512 digest is required for JAR installation.");
            }
            String fileName = safeMaintenanceFileName(rawFileName, "plugin.jar");
            if (!fileName.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                fileName = fileName + ".jar";
            }
            Path destinationDir = context.rootPath().resolve(destinationFolder).toAbsolutePath().normalize();
            if (!destinationDir.startsWith(context.rootPath())) {
                throw new IOException("Invalid destination folder.");
            }
            Path target = destinationDir.resolve(fileName).normalize();
            if (!target.startsWith(destinationDir)) {
                throw new IOException("Invalid destination filename.");
            }
            if (Files.isSymbolicLink(destinationDir) || Files.isSymbolicLink(target)) {
                throw new IOException("Symbolic-link JAR destinations are not supported.");
            }

            Path tmpDir = context.rootPath().resolve(".neodash").resolve("downloads").toAbsolutePath().normalize();
            Files.createDirectories(tmpDir);
            Path tmp = Files.createTempFile(tmpDir, "install-", ".jar");
            try {
                downloadMaintenanceBinary(downloadUrl, tmp);
                verifyMaintenanceHash(tmp, sha512, "SHA-512");
                verifyMaintenanceHash(tmp, sha1, "SHA-1");
                return new PreparedJarInstall(tmp, target, fileName, destinationFolder, source);
            } catch (Exception ex) {
                Files.deleteIfExists(tmp);
                if (ex instanceof IOException ioException) {
                    throw ioException;
                }
                throw ex;
            }
        }

        private InstalledArtifact commitPreparedJar(ServerContext context, PreparedJarInstall prepared)
                throws IOException {
            if (context == null || prepared == null || prepared.temporary() == null || prepared.target() == null) {
                throw new IOException("Prepared JAR installation is incomplete.");
            }
            Path root = context.rootPath().toAbsolutePath().normalize();
            Path temporary = prepared.temporary().toAbsolutePath().normalize();
            Path target = prepared.target().toAbsolutePath().normalize();
            Path downloads = root.resolve(".neodash").resolve("downloads").toAbsolutePath().normalize();
            if (!temporary.startsWith(downloads) || Files.isSymbolicLink(temporary)
                    || !Files.isRegularFile(temporary, LinkOption.NOFOLLOW_LINKS)
                    || !target.startsWith(root) || Files.isSymbolicLink(target)) {
                throw new IOException("Prepared JAR installation failed its final path validation.");
            }
            Files.createDirectories(target.getParent());
            Path restorePoint = createJarRestorePoint(root, target, prepared.source());
            moveMaintenanceJar(temporary, target);
            return new InstalledArtifact(prepared.fileName(), prepared.destination(), prepared.source(),
                    restorePoint.getFileName().toString());
        }

        private Optional<ModrinthFile> resolveModrinthFile(String project,
                String loader,
                String mcVersion,
                String channel) {
            String endpoint = "https://api.modrinth.com/v2/project/"
                    + encodeForQuery(project)
                    + "/version";
            JsonArray versions = fetchMaintenanceJsonArray(endpoint);
            String normalizedChannel = channel == null || channel.isBlank() ? "release" : channel;
            for (JsonElement element : versions) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject version = element.getAsJsonObject();
                String versionType = getJsonString(version, "version_type");
                if (!normalizedChannel.equalsIgnoreCase(versionType)) {
                    continue;
                }
                if (!gameVersionMatches(version, mcVersion)) {
                    continue;
                }
                if (!loaderMatches(version, loader)) {
                    continue;
                }
                Optional<ModrinthFile> selected = selectModrinthJar(version);
                if (selected.isPresent()) {
                    return selected;
                }
            }
            return Optional.empty();
        }

        private Optional<ModrinthFile> selectModrinthJar(JsonObject version) {
            if (!version.has("files") || !version.get("files").isJsonArray()) {
                return Optional.empty();
            }
            JsonObject fallback = null;
            for (JsonElement element : version.getAsJsonArray("files")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject file = element.getAsJsonObject();
                String filename = getJsonString(file, "filename");
                String lower = filename.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".jar")
                        || lower.contains("sources")
                        || lower.contains("javadoc")
                        || lower.contains("-dev")) {
                    continue;
                }
                if (file.has("primary") && file.get("primary").isJsonPrimitive()
                        && file.get("primary").getAsBoolean()) {
                    return Optional.of(toModrinthFile(file));
                }
                if (fallback == null) {
                    fallback = file;
                }
            }
            return fallback == null ? Optional.empty() : Optional.of(toModrinthFile(fallback));
        }

        private ModrinthFile toModrinthFile(JsonObject file) {
            String sha512 = "";
            String sha1 = "";
            if (file.has("hashes") && file.get("hashes").isJsonObject()) {
                JsonObject hashes = file.getAsJsonObject("hashes");
                sha512 = getJsonString(hashes, "sha512");
                sha1 = getJsonString(hashes, "sha1");
            }
            return new ModrinthFile(
                    getJsonString(file, "url"),
                    getJsonString(file, "filename"),
                    sha512,
                    sha1);
        }

        private boolean gameVersionMatches(JsonObject version, String mcVersion) {
            String requested = trimToEmpty(mcVersion);
            if (requested.isBlank() || "latest".equalsIgnoreCase(requested)) {
                return true;
            }
            if (!version.has("game_versions") || !version.get("game_versions").isJsonArray()) {
                return false;
            }
            for (JsonElement element : version.getAsJsonArray("game_versions")) {
                if (requested.equalsIgnoreCase(element.getAsString())) {
                    return true;
                }
            }
            return false;
        }

        private boolean loaderMatches(JsonObject version, String loader) {
            if (!version.has("loaders") || !version.get("loaders").isJsonArray()) {
                return false;
            }
            Set<String> accepted = acceptedMaintenanceLoaders(loader);
            for (JsonElement element : version.getAsJsonArray("loaders")) {
                if (accepted.contains(element.getAsString().toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
            return false;
        }

        private String extractModrinthProject(String raw) {
            String value = trimToEmpty(raw);
            int query = value.indexOf('?');
            if (query >= 0) {
                value = value.substring(0, query);
            }
            while (value.endsWith("/")) {
                value = value.substring(0, value.length() - 1);
            }
            int slash = value.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < value.length()) {
                value = value.substring(slash + 1);
            }
            return value.replaceAll("[^A-Za-z0-9._-]", "");
        }
    }

    private final class MaintenanceCheckUpdatesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                redirectMaintenance(exchange, serverId, null, "Missing server id.");
                return;
            }
            if (pluginMaintenanceMovedToLocalDashboard()) {
                redirectMaintenance(exchange, serverId, null,
                        "Plugin and mod update scans moved to the local Dash/FabricDash/ForgeDash maintenance page.");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                return;
            }
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                redirectMaintenance(exchange, serverId, null, "Server not found.");
                return;
            }

            try {
                List<StoredModUpdate> report = scanMaintenanceModUpdates(contextOpt.get());
                saveMaintenanceUpdateReport(serverId, report);
                long updateCount = report.stream().filter(StoredModUpdate::updateAvailable).count();
                redirectMaintenance(exchange, serverId,
                        "Update scan complete: " + updateCount + " compatible update(s) found.",
                        null);
            } catch (Exception ex) {
                redirectMaintenance(exchange, serverId, null, "Update scan failed: " + ex.getMessage());
            }
        }
    }

    private final class MaintenanceApplyUpdateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                redirectMaintenance(exchange, serverId, null, "Missing server id.");
                return;
            }
            if (pluginMaintenanceMovedToLocalDashboard()) {
                redirectMaintenance(exchange, serverId, null,
                        "Plugin and mod updates moved to the local Dash/FabricDash/ForgeDash maintenance page.");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                return;
            }
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                redirectMaintenance(exchange, serverId, null, "Server not found.");
                return;
            }
            String fileName = safeMaintenanceFileName(params.get("file_name"), "");
            if (fileName.isBlank()) {
                redirectMaintenance(exchange, serverId, null, "Missing update target.");
                return;
            }

            Optional<StoredModUpdate> candidate = loadMaintenanceUpdateReport(serverId).stream()
                    .filter(item -> fileName.equals(item.fileName()))
                    .filter(StoredModUpdate::updateAvailable)
                    .filter(item -> item.checkedAt() > 0
                            && System.currentTimeMillis() - item.checkedAt() <= MAINTENANCE_UPDATE_REPORT_TTL_MS)
                    .findFirst();
            if (candidate.isEmpty()) {
                redirectMaintenance(exchange, serverId, null, "No stored compatible update for " + fileName + ".");
                return;
            }

            ServerContext context = contextOpt.get();
            try {
                StoredModUpdate update = candidate.get();
                String serverType = inferMaintenanceServerType(context.server(), context.rootPath());
                Path destinationDir = context.rootPath().resolve(maintenanceDestinationFolder(serverType))
                        .toAbsolutePath()
                        .normalize();
                Path target = destinationDir.resolve(fileName).normalize();
                if (!target.startsWith(destinationDir) || Files.isSymbolicLink(destinationDir)
                        || Files.isSymbolicLink(target)
                        || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    redirectMaintenance(exchange, serverId, null, "Installed jar not found: " + fileName + ".");
                    return;
                }
                String installedSha1 = hashMaintenanceFile(target, "SHA-1");
                Optional<JsonObject> installedVersion = fetchMaintenanceJsonObjectOrNull(
                        "https://api.modrinth.com/v2/version_file/" + encodeForQuery(installedSha1)
                                + "?algorithm=sha1");
                if (installedVersion.isEmpty()
                        || !update.currentVersionId().equals(getJsonString(installedVersion.get(), "id"))) {
                    redirectMaintenance(exchange, serverId, null,
                            "The installed jar changed after the scan. Run Check Updates again.");
                    return;
                }
                Optional<Path> safetyBackup = createAutomaticSafetyBackupIfPossible(context, "plugins",
                        "pre-plugin-update", "plugin update", getClientIp(exchange));
                InstalledArtifact installed = applyDownloadedJarToTarget(context, target,
                        update.downloadUrl(),
                        update.downloadFileName(),
                        update.sha512(),
                        update.sha1(),
                        "ModrinthUpdate:" + update.projectId() + ":" + update.latestVersionId());
                WebActionLogger.log("MAINTENANCE_PLUGIN_UPDATE",
                        "serverId=" + serverId
                                + " file=" + fileName
                                + " current=" + update.currentVersion()
                                + " latest=" + update.latestVersion()
                                + " restorePoint=" + installed.restorePoint()
                                + safetyBackup.map(path -> " safetyBackup=" + path.getFileName()).orElse("")
                                + " from " + getClientIp(exchange));
                List<StoredModUpdate> refreshed = loadMaintenanceUpdateReport(serverId).stream()
                        .filter(item -> !fileName.equals(item.fileName()))
                        .toList();
                saveMaintenanceUpdateReport(serverId, refreshed);
                redirectMaintenance(exchange, serverId,
                        "Updated " + fileName + " to " + update.latestVersion()
                                + ". Restore point: " + installed.restorePoint()
                                + safetyBackup.map(path -> ". Backup: " + path.getFileName()).orElse("")
                                + ". Restart the server to load the update.",
                        null);
            } catch (Exception ex) {
                redirectMaintenance(exchange, serverId, null, "Update failed: " + ex.getMessage());
            }
        }
    }

    private final class MaintenanceNotificationReadHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            NotificationCenter notificationCenter = new NotificationCenter(databaseManager);
            if ("1".equals(trimToEmpty(params.get("all")))) {
                notificationCenter.markAllReadForServers(visibleServerIdsFor(exchange));
            } else if ("1".equals(trimToEmpty(params.get("dismiss")))) {
                notificationCenter.dismiss(params.get("notification_id"), visibleServerIdsFor(exchange));
            } else {
                notificationCenter.markRead(params.get("notification_id"), visibleServerIdsFor(exchange));
            }
            redirectBack(exchange, "/maintenance");
        }
    }

    private final class MaintenanceNotificationClearHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }
            new NotificationCenter(databaseManager).clearReadForServers(visibleServerIdsFor(exchange));
            redirectBack(exchange, "/maintenance");
        }
    }

    private final class MaintenanceStaffNoteHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            Optional<DatabaseManager.ServerRecord> server = resolveMaintenanceStaffServer(exchange, serverId);
            if (server.isEmpty()) {
                return;
            }
            String body = trimToEmpty(params.get("body"));
            String category = trimToEmpty(params.get("category")).toLowerCase(Locale.ROOT);
            if (body.isBlank()) {
                redirectMaintenance(exchange, serverId, null, "Note text is required.");
                return;
            }
            if (body.length() > 600 || trimToEmpty(params.get("target_player")).length() > 48) {
                redirectMaintenance(exchange, serverId, null, "Note text or player name is too long.");
                return;
            }
            if (!Set.of("note", "warning", "watchlist", "praise").contains(category)) {
                redirectMaintenance(exchange, serverId, null, "Unsupported note category.");
                return;
            }
            StaffWorkflowManager.StaffNote note = staffWorkflowManager.addNote(
                    serverId,
                    actorName(exchange),
                    params.get("target_player"),
                    category,
                    body);
            WebActionLogger.log("STAFF_NOTE_ADD",
                    "serverId=" + serverId
                            + " target=" + trimToEmpty(note.targetPlayer())
                            + " category=" + trimToEmpty(note.category())
                            + " by " + actorName(exchange)
                            + " from " + getClientIp(exchange));
            redirectMaintenance(exchange, serverId, "Staff note added.", null);
        }
    }

    private final class MaintenanceStaffTicketHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            Optional<DatabaseManager.ServerRecord> server = resolveMaintenanceStaffServer(exchange, serverId);
            if (server.isEmpty()) {
                return;
            }
            String title = trimToEmpty(params.get("title"));
            String body = trimToEmpty(params.get("body"));
            String type = trimToEmpty(params.get("type")).toLowerCase(Locale.ROOT);
            String priority = trimToEmpty(params.get("priority")).toLowerCase(Locale.ROOT);
            if (title.isBlank() || body.isBlank()) {
                redirectMaintenance(exchange, serverId, null, "Queue title and details are required.");
                return;
            }
            if (title.length() > 120 || body.length() > 800
                    || trimToEmpty(params.get("target_player")).length() > 48
                    || trimToEmpty(params.get("assignee")).length() > 48) {
                redirectMaintenance(exchange, serverId, null, "Queue item fields exceed their allowed length.");
                return;
            }
            if (!Set.of("ticket", "player_report", "punishment_review", "ban_appeal").contains(type)) {
                redirectMaintenance(exchange, serverId, null, "Unsupported queue type.");
                return;
            }
            if (!Set.of("normal", "high", "urgent", "low").contains(priority)) {
                redirectMaintenance(exchange, serverId, null, "Unsupported queue priority.");
                return;
            }
            StaffWorkflowManager.StaffTicket ticket = staffWorkflowManager.createTicket(
                    serverId,
                    actorName(exchange),
                    type,
                    priority,
                    params.get("target_player"),
                    title,
                    body,
                    params.get("assignee"));
            WebActionLogger.log("STAFF_TICKET_CREATE",
                    "serverId=" + serverId
                            + " type=" + ticket.type()
                            + " priority=" + ticket.priority()
                            + " title=" + ticket.title()
                            + " by " + actorName(exchange)
                            + " from " + getClientIp(exchange));
            redirectMaintenance(exchange, serverId, "Queue item created.", null);
        }
    }

    private final class MaintenanceStaffTicketStatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            Optional<DatabaseManager.ServerRecord> server = resolveMaintenanceStaffServer(exchange, serverId);
            if (server.isEmpty()) {
                return;
            }
            String ticketId = trimToEmpty(params.get("ticket_id"));
            String status = trimToEmpty(params.get("status")).toLowerCase(Locale.ROOT);
            if (!Set.of("open", "in_review", "resolved", "denied").contains(status)) {
                redirectMaintenance(exchange, serverId, null, "Unsupported queue status.");
                return;
            }
            boolean updated = staffWorkflowManager.updateTicketStatus(serverId, ticketId, status);
            if (!updated) {
                redirectMaintenance(exchange, serverId, null, "Queue item was not found.");
                return;
            }
            WebActionLogger.log("STAFF_TICKET_STATUS",
                    "serverId=" + serverId
                            + " ticket=" + ticketId
                            + " status=" + status
                            + " by " + actorName(exchange)
                            + " from " + getClientIp(exchange));
            redirectMaintenance(exchange, serverId, "Queue status updated.", null);
        }
    }

    private final class MaintenanceStaffTaskHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            Optional<DatabaseManager.ServerRecord> server = resolveMaintenanceStaffServer(exchange, serverId);
            if (server.isEmpty()) {
                return;
            }
            String title = trimToEmpty(params.get("title"));
            if (title.isBlank()) {
                redirectMaintenance(exchange, serverId, null, "Task title is required.");
                return;
            }
            String dueAt = trimToEmpty(params.get("due_at"));
            if (title.length() > 120 || trimToEmpty(params.get("body")).length() > 800
                    || trimToEmpty(params.get("assignee")).length() > 48) {
                redirectMaintenance(exchange, serverId, null, "Task fields exceed their allowed length.");
                return;
            }
            if (!dueAt.isBlank()) {
                try {
                    java.time.LocalDate.parse(dueAt);
                } catch (java.time.format.DateTimeParseException ex) {
                    redirectMaintenance(exchange, serverId, null, "Task due date is invalid.");
                    return;
                }
            }
            StaffWorkflowManager.StaffTask task = staffWorkflowManager.createTask(
                    serverId,
                    actorName(exchange),
                    params.get("assignee"),
                    title,
                    params.get("body"),
                    dueAt);
            WebActionLogger.log("STAFF_TASK_CREATE",
                    "serverId=" + serverId
                            + " assignee=" + task.assignee()
                            + " title=" + task.title()
                            + " by " + actorName(exchange)
                            + " from " + getClientIp(exchange));
            redirectMaintenance(exchange, serverId, "Task assigned.", null);
        }
    }

    private final class MaintenanceStaffTaskStatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            Optional<DatabaseManager.ServerRecord> server = resolveMaintenanceStaffServer(exchange, serverId);
            if (server.isEmpty()) {
                return;
            }
            String taskId = trimToEmpty(params.get("task_id"));
            String status = trimToEmpty(params.get("status")).toLowerCase(Locale.ROOT);
            if (!Set.of("open", "doing", "done").contains(status)) {
                redirectMaintenance(exchange, serverId, null, "Unsupported task status.");
                return;
            }
            boolean updated = staffWorkflowManager.updateTaskStatus(serverId, taskId, status);
            if (!updated) {
                redirectMaintenance(exchange, serverId, null, "Task was not found.");
                return;
            }
            WebActionLogger.log("STAFF_TASK_STATUS",
                    "serverId=" + serverId
                            + " task=" + taskId
                            + " status=" + status
                            + " by " + actorName(exchange)
                            + " from " + getClientIp(exchange));
            redirectMaintenance(exchange, serverId, "Task status updated.", null);
        }
    }

    private final class MaintenanceStaffChatHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            Optional<DatabaseManager.ServerRecord> server = resolveMaintenanceStaffServer(exchange, serverId);
            if (server.isEmpty()) {
                return;
            }
            String message = trimToEmpty(params.get("message"));
            if (message.isBlank()) {
                redirectMaintenance(exchange, serverId, null, "Chat message is required.");
                return;
            }
            if (message.length() > 600) {
                redirectMaintenance(exchange, serverId, null, "Chat message is too long.");
                return;
            }
            staffWorkflowManager.addChat(serverId, actorName(exchange), message);
            WebActionLogger.log("STAFF_CHAT_SEND",
                    "serverId=" + serverId
                            + " by " + actorName(exchange)
                            + " from " + getClientIp(exchange));
            redirectMaintenance(exchange, serverId, "Staff chat message sent.", null);
        }
    }

    private Optional<DatabaseManager.ServerRecord> resolveMaintenanceStaffServer(HttpExchange exchange, long serverId)
            throws IOException {
        if (serverId <= 0) {
            redirectMaintenance(exchange, serverId, null, "Missing server id.");
            return Optional.empty();
        }
        if (!ensureWebPermission(exchange, "dash.web.staff.write", false)) {
            return Optional.empty();
        }
        if (!ensureServerAccess(exchange, serverId, false)) {
            return Optional.empty();
        }
        Optional<DatabaseManager.ServerRecord> server = databaseManager == null
                ? Optional.empty()
                : databaseManager.getServerById(serverId);
        if (server.isEmpty()) {
            redirectMaintenance(exchange, serverId, null, "Server not found.");
        }
        return server;
    }

    private String actorName(HttpExchange exchange) {
        String user = getSessionUser(exchange);
        return user == null || user.isBlank() ? "unknown" : user;
    }

    private Set<Long> visibleServerIdsFor(HttpExchange exchange) {
        if (databaseManager == null) {
            return Set.of();
        }
        long userId = getSessionUserId(exchange);
        if (userId <= 0) {
            return Set.of();
        }
        return databaseManager.getServersForUser(userId).stream()
                .map(DatabaseManager.ServerRecord::id)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    private void redirectBack(HttpExchange exchange, String fallback) throws IOException {
        String referer = exchange.getRequestHeaders().getFirst("Referer");
        redirect(exchange, referer == null || referer.isBlank() ? fallback : referer);
    }

    private void refreshSmartAlertNotifications(List<DatabaseManager.ServerRecord> servers) {
        if (!FeatureFlags.enabled("notifications") || databaseManager == null || servers == null || servers.isEmpty()) {
            return;
        }
        NotificationCenter notificationCenter = new NotificationCenter(databaseManager);
        for (DatabaseManager.ServerRecord server : servers) {
            if (server == null) {
                continue;
            }
            Path root;
            try {
                root = resolveHostPath(server.pathToDir());
            } catch (Exception ex) {
                addSmartAlert(notificationCenter, server, "danger", "Server path is invalid",
                        ex.getMessage(), "root:invalid");
                continue;
            }
            if (!Files.isDirectory(root)) {
                addSmartAlert(notificationCenter, server, "danger", "Server root missing",
                        "NeoDash cannot access the configured server folder.", "root:missing");
                continue;
            }

            ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshot(server.id(), server);
            if (snapshot.online() && snapshot.tps() > 0.0d && snapshot.tps() < 18.0d) {
                addSmartAlert(notificationCenter, server, "danger", "TPS below threshold",
                        "TPS is " + String.format(Locale.ROOT, "%.2f", snapshot.tps()) + ".", "metric:tps");
            }
            if (snapshot.ramMaxMb() > 0) {
                double memoryPercent = snapshot.ramUsedMb() * 100.0d / snapshot.ramMaxMb();
                if (memoryPercent >= 85.0d) {
                    addSmartAlert(notificationCenter, server, "warn", "Memory usage high",
                            "Memory is at " + Math.round(memoryPercent) + "%.", "metric:memory");
                }
            }

            checkDiskAlert(notificationCenter, server, root);
            checkCrashAlert(notificationCenter, server, root);
            checkBackupAlert(notificationCenter, server, root);
            checkConsolePatternAlerts(notificationCenter, server, root);
        }
    }

    private void checkDiskAlert(NotificationCenter notificationCenter,
            DatabaseManager.ServerRecord server,
            Path root) {
        try {
            var store = Files.getFileStore(root);
            long total = store.getTotalSpace();
            long free = store.getUsableSpace();
            double usedPercent = total <= 0 ? 0.0d : ((total - free) * 100.0d / total);
            if (usedPercent >= 90.0d || free < 5L * 1024L * 1024L * 1024L) {
                addSmartAlert(notificationCenter, server, "danger", "Disk almost full",
                        formatMaintenanceBytes(free) + " free on the server volume.", "disk:space");
            }
        } catch (IOException ignored) {
        }
    }

    private void checkCrashAlert(NotificationCenter notificationCenter,
            DatabaseManager.ServerRecord server,
            Path root) {
        Path crashDir = root.resolve("crash-reports");
        if (!Files.isDirectory(crashDir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(crashDir)) {
            Optional<Path> latest = stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".txt"))
                    .max(Comparator.comparingLong(this::lastModifiedMillis));
            if (latest.isPresent() && System.currentTimeMillis() - lastModifiedMillis(latest.get()) > FRESH_CRASH_WINDOW_MS) {
                return;
            }
            latest.ifPresent(path -> addSmartAlert(notificationCenter, server, "danger", "Crash report detected",
                    "Latest crash: " + path.getFileName(), "crash:" + path.getFileName()));
        } catch (IOException ignored) {
        }
    }

    private void checkBackupAlert(NotificationCenter notificationCenter,
            DatabaseManager.ServerRecord server,
            Path root) {
        if (countMaintenanceBackups(root) <= 0) {
            addSmartAlert(notificationCenter, server, "warn", "No verified backups",
                    "Create a restore point before maintenance.", "backup:none");
        }
    }

    private void checkConsolePatternAlerts(NotificationCenter notificationCenter,
            DatabaseManager.ServerRecord server,
            Path root) {
        List<String> lines = readNativeConsoleLines(root, 500);
        int errors = 0;
        int warnings = 0;
        int joins = 0;
        for (String line : lines) {
            String lower = line == null ? "" : line.toLowerCase(Locale.ROOT);
            boolean warningLine = lower.contains("[warn")
                    || lower.contains(" warn ")
                    || lower.contains("/warn")
                    || lower.contains(" warning");
            boolean errorLine = !warningLine
                    && (lower.contains("[error")
                    || lower.contains(" error ")
                    || lower.contains("/error")
                    || lower.contains(" severe ")
                    || lower.contains("[severe"));
            if (warningLine) {
                warnings++;
            }
            if (errorLine) {
                errors++;
            }
            if (lower.contains(" joined the game")) {
                joins++;
            }
        }
        if (errors > 0) {
            addSmartAlert(notificationCenter, server, "warn", "Console error pattern",
                    errors + " error-like lines in the latest log window.", "console:error");
        }
        if (warnings > 0) {
            addSmartAlert(notificationCenter, server, "warn", "Console warning pattern",
                    warnings + " warnings in the latest log window.", "console:warnings");
        }
        if (joins >= 25) {
            addSmartAlert(notificationCenter, server, "info", "Player spike detected",
                    joins + " joins in the latest log window.", "player:spike");
        }
    }

    private void addSmartAlert(NotificationCenter notificationCenter,
            DatabaseManager.ServerRecord server,
            String severity,
            String title,
            String details,
            String source) {
        if (notificationCenter == null || server == null) {
            return;
        }
        NotificationCenter.AddResult result = notificationCenter.addWithResult(
                server.id(),
                server.name(),
                severity,
                title,
                details,
                source);
        if (!result.created()) {
            return;
        }
        DiscordWebhookManager webhookManager = NeoDash.getDiscordWebhookManager();
        if (webhookManager != null) {
            webhookManager.dispatchEmbed(
                    DiscordWebhookManager.EVENT_SMART_ALERTS,
                    title,
                    server.name() + ": " + details,
                    alertColor(severity));
        }
    }

    private int alertColor(String severity) {
        String value = trimToEmpty(severity).toLowerCase(Locale.ROOT);
        return switch (value) {
            case "danger", "error", "critical" -> 0xF43F5E;
            case "warn", "warning" -> 0xF59E0B;
            case "success" -> 0x10B981;
            default -> 0x22D3EE;
        };
    }

    private int countMaintenanceBackups(Path root) {
        int count = 0;
        for (Path dir : List.of(root.resolve(".neodash").resolve("backups"), root.resolve("backups"))) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> stream = Files.list(dir)) {
                count += (int) stream.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
                        .count();
            } catch (IOException ignored) {
            }
        }
        return count;
    }

    private long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private String formatMaintenanceBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double kb = bytes / 1024.0d;
        if (kb < 1024.0d) return String.format(Locale.ROOT, "%.1f KB", kb);
        double mb = kb / 1024.0d;
        if (mb < 1024.0d) return String.format(Locale.ROOT, "%.1f MB", mb);
        return String.format(Locale.ROOT, "%.1f GB", mb / 1024.0d);
    }

    private List<StoredModUpdate> scanMaintenanceModUpdates(ServerContext context) throws IOException {
        if (context == null) {
            return List.of();
        }
        String serverType = inferMaintenanceServerType(context.server(), context.rootPath());
        String loader = maintenanceLoader(serverType);
        String gameVersion = inferMaintenanceMinecraftVersion(context);
        Path destinationDir = context.rootPath()
                .resolve(maintenanceDestinationFolder(serverType))
                .toAbsolutePath()
                .normalize();
        if (!destinationDir.startsWith(context.rootPath()) || !Files.isDirectory(destinationDir)) {
            throw new IOException("No " + maintenanceDestinationFolder(serverType) + " folder exists yet.");
        }

        List<Path> jars;
        try (Stream<Path> stream = Files.list(destinationDir)) {
            jars = stream.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                            && !Files.isSymbolicLink(path))
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .limit(80)
                    .toList();
        }
        List<StoredModUpdate> report = new ArrayList<>();
        long checkedAt = System.currentTimeMillis();
        for (Path jar : jars) {
            report.add(scanMaintenanceJarUpdate(jar, loader, gameVersion, checkedAt));
        }
        return report;
    }

    private StoredModUpdate scanMaintenanceJarUpdate(Path jar, String loader, String gameVersion, long checkedAt) {
        String fileName = jar.getFileName().toString();
        try {
            String hash = hashMaintenanceFile(jar, "SHA-1");
            Optional<JsonObject> currentOpt = fetchMaintenanceJsonObjectOrNull(
                    "https://api.modrinth.com/v2/version_file/" + encodeForQuery(hash) + "?algorithm=sha1");
            if (currentOpt.isEmpty()) {
                return unknownModUpdate(fileName, loader, gameVersion,
                        "Not recognized by Modrinth hash database.", checkedAt);
            }
            JsonObject current = currentOpt.get();
            String projectId = getJsonString(current, "project_id");
            String projectTitle = resolveModrinthProjectTitle(projectId);
            String currentVersionId = getJsonString(current, "id");
            String currentVersion = getJsonString(current, "version_number");
            if (trimToEmpty(gameVersion).isBlank()) {
                return new StoredModUpdate(fileName, projectId, projectTitle, currentVersionId,
                        displayVersion(currentVersion, currentVersionId),
                        "", "", "", "", "", "", "", "",
                        loader, gameVersion, false,
                        "Minecraft version was not detected from logs/start command, so compatibility cannot be checked.",
                        checkedAt);
            }

            Optional<JsonObject> latestOpt = fetchMaintenanceLatestVersionFromHash(hash, loader, gameVersion);
            if (latestOpt.isEmpty()) {
                return new StoredModUpdate(fileName, projectId, projectTitle, currentVersionId,
                        displayVersion(currentVersion, currentVersionId),
                        "", "", "", "", "", "", "", "",
                        loader, gameVersion, false,
                        "No compatible Modrinth update was returned for " + loader + " / " + gameVersion + ".",
                        checkedAt);
            }

            JsonObject latest = latestOpt.get();
            String latestVersionId = getJsonString(latest, "id");
            String latestVersion = displayVersion(getJsonString(latest, "version_number"), latestVersionId);
            String latestName = getJsonString(latest, "name");
            String changelog = trimChangelog(getJsonString(latest, "changelog"));
            Optional<ModrinthFile> file = selectMaintenanceModrinthJar(latest);
            boolean updateAvailable = !latestVersionId.isBlank() && !latestVersionId.equals(currentVersionId);
            String warning = compatibilityWarning(latest);
            if (file.isEmpty()) {
                warning = "Compatible version found, but no downloadable jar was exposed by Modrinth.";
            }
            return new StoredModUpdate(fileName, projectId, projectTitle, currentVersionId,
                    displayVersion(currentVersion, currentVersionId),
                    latestVersionId, latestVersion, latestName, changelog,
                    file.map(ModrinthFile::url).orElse(""),
                    file.map(ModrinthFile::filename).orElse(""),
                    file.map(ModrinthFile::sha512).orElse(""),
                    file.map(ModrinthFile::sha1).orElse(""),
                    loader, gameVersion,
                    updateAvailable && file.isPresent(),
                    warning,
                    checkedAt);
        } catch (Exception ex) {
            return unknownModUpdate(fileName, loader, gameVersion,
                    "Scan failed: " + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()),
                    checkedAt);
        }
    }

    private Optional<JsonObject> fetchMaintenanceLatestVersionFromHash(String sha1, String loader, String gameVersion) {
        JsonArray loaders = new JsonArray();
        for (String acceptedLoader : acceptedMaintenanceLoaders(loader)) {
            loaders.add(acceptedLoader);
        }
        JsonArray versions = new JsonArray();
        versions.add(gameVersion);
        JsonObject body = new JsonObject();
        body.add("loaders", loaders);
        body.add("game_versions", versions);
        return postMaintenanceJsonObjectOrNull(
                "https://api.modrinth.com/v2/version_file/" + encodeForQuery(sha1) + "/update?algorithm=sha1",
                body.toString());
    }

    private Optional<ModrinthFile> selectMaintenanceModrinthJar(JsonObject version) {
        if (version == null || !version.has("files") || !version.get("files").isJsonArray()) {
            return Optional.empty();
        }
        JsonObject fallback = null;
        for (JsonElement element : version.getAsJsonArray("files")) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject file = element.getAsJsonObject();
            String filename = getJsonString(file, "filename");
            String lower = filename.toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".jar")
                    || lower.contains("sources")
                    || lower.contains("javadoc")
                    || lower.contains("-dev")) {
                continue;
            }
            if (file.has("primary") && file.get("primary").isJsonPrimitive()
                    && file.get("primary").getAsBoolean()) {
                return Optional.of(toMaintenanceModrinthFile(file));
            }
            if (fallback == null) {
                fallback = file;
            }
        }
        return fallback == null ? Optional.empty() : Optional.of(toMaintenanceModrinthFile(fallback));
    }

    private ModrinthFile toMaintenanceModrinthFile(JsonObject file) {
        String sha512 = "";
        String sha1 = "";
        if (file != null && file.has("hashes") && file.get("hashes").isJsonObject()) {
            JsonObject hashes = file.getAsJsonObject("hashes");
            sha512 = getJsonString(hashes, "sha512");
            sha1 = getJsonString(hashes, "sha1");
        }
        return new ModrinthFile(
                getJsonString(file, "url"),
                getJsonString(file, "filename"),
                sha512,
                sha1);
    }

    private InstalledArtifact applyDownloadedJarToTarget(ServerContext context,
            Path target,
            String downloadUrl,
            String rawDownloadedName,
            String sha512,
            String sha1,
            String source) throws IOException {
        if (context == null || target == null) {
            throw new IOException("Missing update target.");
        }
        if (sha512 == null || !sha512.trim().matches("(?i)[a-f0-9]{128}")) {
            throw new IOException("A valid SHA-512 digest is required for JAR updates.");
        }
        Path root = context.rootPath().toAbsolutePath().normalize();
        Path normalizedTarget = target.toAbsolutePath().normalize();
        if (!normalizedTarget.startsWith(root) || Files.isSymbolicLink(normalizedTarget)
                || !Files.isRegularFile(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid installed jar target.");
        }
        Path tmpDir = root.resolve(".neodash").resolve("downloads").toAbsolutePath().normalize();
        Files.createDirectories(tmpDir);
        Path tmp = Files.createTempFile(tmpDir, "update-", ".jar");
        try {
            downloadMaintenanceBinary(downloadUrl, tmp);
            verifyMaintenanceHash(tmp, sha512, "SHA-512");
            verifyMaintenanceHash(tmp, sha1, "SHA-1");
            Path restorePoint = createJarRestorePoint(root, normalizedTarget, source);
            moveMaintenanceJar(tmp, normalizedTarget);
            return new InstalledArtifact(
                    normalizedTarget.getFileName().toString(),
                    root.relativize(normalizedTarget.getParent()).toString().replace('\\', '/'),
                    source + ":" + safeMaintenanceFileName(rawDownloadedName, normalizedTarget.getFileName().toString()),
                    restorePoint.getFileName().toString());
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    private void moveMaintenanceJar(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private String inferMaintenanceMinecraftVersion(ServerContext context) {
        if (context == null) {
            return "";
        }
        String marked = installMarker(context.rootPath()).getProperty("minecraft", "").trim();
        if (!marked.isBlank()) return marked;
        List<String> lines = readNativeConsoleLines(context.rootPath(), 1000);
        for (int i = lines.size() - 1; i >= 0; i--) {
            Matcher matcher = MC_VERSION_PATTERN.matcher(lines.get(i));
            if (matcher.find()) {
                return matcher.group(1).trim();
            }
        }
        String combined = trimToEmpty(context.server().startCommand()) + " "
                + trimToEmpty(context.server().pathToDir()) + " "
                + trimToEmpty(context.server().name());
        Matcher matcher = VERSION_FALLBACK_PATTERN.matcher(combined);
        return matcher.find() ? matcher.group(1) : "";
    }

    private String resolveModrinthProjectTitle(String projectId) {
        String id = trimToEmpty(projectId);
        if (id.isBlank()) {
            return "";
        }
        return fetchMaintenanceJsonObjectOrNull("https://api.modrinth.com/v2/project/" + encodeForQuery(id))
                .map(project -> {
                    String title = getJsonString(project, "title");
                    return title.isBlank() ? getJsonString(project, "slug") : title;
                })
                .orElse("");
    }

    private String compatibilityWarning(JsonObject version) {
        if (version == null || !version.has("dependencies") || !version.get("dependencies").isJsonArray()) {
            return "";
        }
        int required = 0;
        for (JsonElement element : version.getAsJsonArray("dependencies")) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject dependency = element.getAsJsonObject();
            if ("required".equalsIgnoreCase(getJsonString(dependency, "dependency_type"))) {
                required++;
            }
        }
        return required > 0 ? required + " required dependency/dependencies should be checked before restart." : "";
    }

    private String trimChangelog(String changelog) {
        String value = trimToEmpty(changelog);
        if (value.length() > 900) {
            return value.substring(0, 900) + "...";
        }
        return value;
    }

    private String displayVersion(String version, String fallbackId) {
        String value = trimToEmpty(version);
        if (!value.isBlank()) {
            return value;
        }
        String fallback = trimToEmpty(fallbackId);
        return fallback.length() > 8 ? fallback.substring(0, 8) : fallback;
    }

    private String hashMaintenanceFile(Path file, String algorithm) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (read > 0) {
                        digest.update(buffer, 0, read);
                    }
                }
            }
            return bytesToHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("Hash algorithm unavailable: " + algorithm, ex);
        }
    }

    private StoredModUpdate unknownModUpdate(String fileName, String loader, String gameVersion,
            String warning, long checkedAt) {
        return new StoredModUpdate(fileName, "", "", "", "", "", "", "", "", "", "", "", "",
                loader, gameVersion, false, warning, checkedAt);
    }

    private void saveMaintenanceUpdateReport(long serverId, List<StoredModUpdate> report) {
        if (databaseManager == null || serverId <= 0) {
            return;
        }
        databaseManager.setGlobalSetting(maintenanceUpdateReportKey(serverId),
                gson.toJson(report == null ? List.of() : report));
    }

    private List<StoredModUpdate> loadMaintenanceUpdateReport(long serverId) {
        if (databaseManager == null || serverId <= 0) {
            return List.of();
        }
        String json = databaseManager.getGlobalSetting(maintenanceUpdateReportKey(serverId), "[]");
        try {
            StoredModUpdate[] parsed = gson.fromJson(json, StoredModUpdate[].class);
            return parsed == null ? List.of() : new ArrayList<>(Arrays.asList(parsed));
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private List<MaintenancePage.UpdateCandidate> loadMaintenanceUpdateCandidates(long serverId) {
        List<MaintenancePage.UpdateCandidate> candidates = new ArrayList<>();
        for (StoredModUpdate item : loadMaintenanceUpdateReport(serverId)) {
            if (item.checkedAt() <= 0
                    || System.currentTimeMillis() - item.checkedAt() > MAINTENANCE_UPDATE_REPORT_TTL_MS) {
                continue;
            }
            candidates.add(new MaintenancePage.UpdateCandidate(
                    item.fileName(),
                    item.projectTitle(),
                    item.currentVersion(),
                    item.latestVersion(),
                    item.updateAvailable(),
                    item.warning(),
                    item.changelog()));
        }
        return candidates;
    }

    private String maintenanceUpdateReportKey(long serverId) {
        return "maintenance_update_report_" + serverId;
    }

    private Optional<Path> createAutomaticSafetyBackupIfPossible(ServerContext context,
            String scope,
            String target,
            String reason,
            String clientIp) {
        if (context == null) {
            return Optional.empty();
        }
        try {
            if (!maintenanceBackupHasPayload(context.rootPath(), scope)) {
                appendConsoleLine(context.serverId(),
                        "[NeoDash] No existing files require a safety backup before " + reason + ".");
                return Optional.empty();
            }
            appendConsoleLine(context.serverId(),
                    "[NeoDash] Creating automatic safety backup before " + reason + "...");
            Path backup = createMaintenanceBackup(context, scope, target);
            appendConsoleLine(context.serverId(),
                    "[NeoDash] Safety backup ready: " + backup.getFileName());
            return Optional.of(backup);
        } catch (Exception ex) {
            String detail = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            appendConsoleLine(context.serverId(),
                    "[NeoDash] Safety backup before " + reason + " failed: " + detail);
            WebActionLogger.log("MAINTENANCE_BACKUP_FAILED",
                    "serverId=" + context.serverId()
                            + " reason=" + reason
                            + " error=" + detail
                            + " from " + clientIp);
            addSmartAlert(new NotificationCenter(databaseManager), context.server(), "warn",
                    "Safety backup failed",
                    "Automatic backup before " + reason + " failed: " + detail,
                    "backup:" + reason + ":failed");
            return Optional.empty();
        }
    }

    private boolean maintenanceBackupHasPayload(Path rawRoot, String scope) throws IOException {
        Path root = rawRoot.toAbsolutePath().normalize();
        for (Path selected : maintenanceBackupSelection(root, scope)) {
            final boolean[] found = { false };
            Files.walkFileTree(selected, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(Path directory,
                        java.nio.file.attribute.BasicFileAttributes attributes) {
                    Path normalized = directory.toAbsolutePath().normalize();
                    if (!normalized.startsWith(root) || Files.isSymbolicLink(normalized)
                            || shouldSkipMaintenanceBackupPath(root, normalized)) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(Path file,
                        java.nio.file.attribute.BasicFileAttributes attributes) {
                    Path normalized = file.toAbsolutePath().normalize();
                    if (attributes.isRegularFile() && !Files.isSymbolicLink(normalized)
                            && normalized.startsWith(root)
                            && !shouldSkipMaintenanceBackupFile(root, normalized)) {
                        found[0] = true;
                        return java.nio.file.FileVisitResult.TERMINATE;
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
            if (found[0]) {
                return true;
            }
        }
        return false;
    }

    private void redirectMaintenance(HttpExchange exchange, long serverId, String message, String error)
            throws IOException {
        StringBuilder target = new StringBuilder("/maintenance");
        if (serverId > 0) {
            target.append("?id=").append(serverId);
        }
        String key = message == null || message.isBlank() ? "error" : "message";
        String value = message == null || message.isBlank() ? error : message;
        if (value != null && !value.isBlank()) {
            target.append(serverId > 0 ? "&" : "?")
                    .append(key)
                    .append("=")
                    .append(encodeForQuery(value));
        }
        redirect(exchange, target.toString());
    }

    private boolean pluginMaintenanceMovedToLocalDashboard() {
        return false;
    }

    private Path createMaintenanceBackup(ServerContext context, String scope, String target) throws IOException {
        Path root = context.rootPath().toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("Server directory does not exist.");
        }
        Path backupDir = root.resolve(".neodash").resolve("backups").toAbsolutePath().normalize();
        Files.createDirectories(backupDir);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss_SSS", Locale.ROOT));
        String safeScope = safeMaintenanceFileName(scope == null || scope.isBlank() ? "all" : scope, "all")
                .replace(".jar", "")
                .replace(".zip", "");
        String fileName = safeMaintenanceFileName(context.server().name(), "server")
                + "_" + stamp + "_" + safeScope + ".zip";
        Path backupFile = backupDir.resolve(fileName).normalize();
        if (!backupFile.startsWith(backupDir)) {
            throw new IOException("Invalid backup name.");
        }
        Path temporary = backupDir.resolve(fileName + ".tmp").normalize();

        List<Path> selected = maintenanceBackupSelection(root, scope);
        if (selected.isEmpty()) {
            throw new IOException("No files matched backup scope.");
        }
        Set<String> added = new HashSet<>();
        long[] archiveState = new long[] { 0L, 1L };
        try {
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(
                    temporary,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE))) {
                zip.putNextEntry(new ZipEntry("neodash-backup.txt"));
                String manifest = "serverId=" + context.serverId() + "\n"
                        + "serverName=" + context.server().name() + "\n"
                        + "scope=" + trimToEmpty(scope) + "\n"
                        + "target=" + trimToEmpty(target) + "\n"
                        + "created=" + LocalDateTime.now() + "\n";
                zip.write(manifest.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                added.add("neodash-backup.txt");

                for (Path path : selected) {
                    zipMaintenancePath(root, path, zip, added, archiveState);
                }
            }
            verifyMaintenanceBackupArchive(temporary);
            try {
                Files.move(temporary, backupFile, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, backupFile);
            }
        } catch (IOException ex) {
            Files.deleteIfExists(temporary);
            Files.deleteIfExists(backupFile);
            throw ex;
        }
        WebActionLogger.log("MAINTENANCE_BACKUP",
                "serverId=" + context.serverId()
                        + " file=" + backupFile.getFileName()
                        + " scope=" + trimToEmpty(scope)
                        + " target=" + trimToEmpty(target));
        return backupFile;
    }

    private List<Path> maintenanceBackupSelection(Path root, String scope) throws IOException {
        String normalized = trimToEmpty(scope);
        if (normalized.isBlank()) {
            normalized = "all";
        }
        List<Path> selected = new ArrayList<>();
        if (normalized.startsWith("world:")) {
            String worldName = normalized.substring("world:".length());
            if (worldName.isBlank() || worldName.contains("/") || worldName.contains("\\") || worldName.contains("..")) {
                return selected;
            }
            Path world = root.resolve(worldName).normalize();
            if (world.startsWith(root) && root.equals(world.getParent()) && !Files.isSymbolicLink(world)
                    && Files.isDirectory(world, LinkOption.NOFOLLOW_LINKS)
                    && (Files.exists(world.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)
                            || worldName.toLowerCase(Locale.ROOT).startsWith("world"))) {
                selected.add(world);
            }
            return selected;
        }
        if ("plugins".equalsIgnoreCase(normalized)) {
            addIfExists(selected, root.resolve("plugins"));
            addIfExists(selected, root.resolve("mods"));
            addIfExists(selected, root.resolve("config"));
            return selected;
        }
        if ("config".equalsIgnoreCase(normalized)) {
            addIfExists(selected, root.resolve("server.properties"));
            addIfExists(selected, root.resolve("eula.txt"));
            addIfExists(selected, root.resolve("ops.json"));
            addIfExists(selected, root.resolve("whitelist.json"));
            addIfExists(selected, root.resolve("banned-players.json"));
            addIfExists(selected, root.resolve("banned-ips.json"));
            addIfExists(selected, root.resolve("plugins").resolve("Dash").resolve("config.yml"));
            addIfExists(selected, root.resolve("config"));
            return selected;
        }
        if (!"all".equalsIgnoreCase(normalized)) {
            throw new IOException("Unsupported backup scope.");
        }
        selected.add(root);
        return selected;
    }

    private void addIfExists(List<Path> selected, Path path) {
        if (path != null && Files.exists(path)) {
            selected.add(path);
        }
    }

    private void zipMaintenancePath(Path root, Path path, ZipOutputStream zip, Set<String> added,
            long[] archiveState) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || !Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(normalized) || shouldSkipMaintenanceBackupPath(root, normalized)) {
            return;
        }
        if (Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> stream = Files.list(normalized)) {
                List<Path> paths = stream.sorted(Comparator.comparing(child -> child.getFileName().toString())).toList();
                for (Path child : paths) {
                    zipMaintenancePath(root, child, zip, added, archiveState);
                }
            }
            return;
        }
        if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS) || shouldSkipMaintenanceBackupFile(root, normalized)) {
            return;
        }
        String entryName = root.relativize(normalized).toString().replace('\\', '/');
        if (entryName.isBlank() || !added.add(entryName)) {
            return;
        }
        long fileSize = Files.size(normalized);
        if (fileSize > MAX_MAINTENANCE_BACKUP_ENTRY_BYTES) {
            throw new IOException("Backup file exceeds the 8 GiB per-file safety limit: " + entryName);
        }
        long nextTotal = Math.addExact(archiveState[0], fileSize);
        long nextCount = archiveState[1] + 1L;
        if (nextTotal > MAX_MAINTENANCE_BACKUP_TOTAL_BYTES) {
            throw new IOException("Backup payload exceeds the 64 GiB safety limit.");
        }
        if (nextCount > MAX_MAINTENANCE_BACKUP_ENTRIES) {
            throw new IOException("Backup contains too many files.");
        }
        archiveState[0] = nextTotal;
        archiveState[1] = nextCount;
        zip.putNextEntry(new ZipEntry(entryName));
        Files.copy(normalized, zip);
        zip.closeEntry();
    }

    private boolean shouldSkipMaintenanceBackupFile(Path root, Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (isProtectedLockFile(path)
                || name.endsWith(".log")
                || name.endsWith(".log.gz")
                || name.endsWith(".db-journal")) {
            return true;
        }
        // NeoDash's own databases/secrets never end up in a server backup (the zip may be downloaded or shared).
        if (dash.security.PanelFileGuard.isPanelData(NeoDash.getDataRoot(), root, path)) {
            return true;
        }
        Path rel = root.relativize(path);
        String relText = rel.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        if (relText.startsWith(".neodash/backups/") || relText.startsWith(".neodash/downloads/")) {
            return true;
        }
        return false;
    }

    private boolean shouldSkipMaintenanceBackupPath(Path root, Path path) {
        if (root.equals(path)) {
            return false;
        }
        String rel = root.relativize(path).toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return rel.equals(".neodash/backups") || rel.startsWith(".neodash/backups/")
                || rel.equals(".neodash/downloads") || rel.startsWith(".neodash/downloads/")
                || rel.equals(".neodash/restore-points") || rel.startsWith(".neodash/restore-points/");
    }

    private Path locateMaintenanceBackup(Path root, String rawName) {
        String name = safeMaintenanceFileName(rawName, "");
        if (name.isBlank() || !name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            return null;
        }
        for (Path dir : List.of(root.resolve(".neodash").resolve("backups"), root.resolve("backups"))) {
            Path normalizedDir = dir.toAbsolutePath().normalize();
            Path candidate = normalizedDir.resolve(name).normalize();
            if (candidate.startsWith(normalizedDir) && !Files.isSymbolicLink(candidate)
                    && Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }
        return null;
    }

    private int restoreMaintenanceBackup(Path root, Path backup) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        verifyMaintenanceBackupArchive(backup);
        int restored = 0;
        long restoredBytes = 0L;
        Set<String> seen = new HashSet<>();
        try (ZipFile zip = new ZipFile(backup.toFile())) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name == null || name.isBlank() || "neodash-backup.txt".equals(name)) {
                    continue;
                }
                if (!seen.add(name)) {
                    throw new IOException("Backup contains a duplicate entry: " + name);
                }
                if (seen.size() > MAX_MAINTENANCE_BACKUP_ENTRIES) {
                    throw new IOException("Backup contains too many files.");
                }
                Path destination = resolveSafePath(normalizedRoot, name);
                if (destination == null || isProtectedLockFile(destination)) {
                    continue;
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                    continue;
                }
                Path parent = destination.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                if (entry.getSize() > MAX_MAINTENANCE_BACKUP_ENTRY_BYTES) {
                    throw new IOException("Backup entry exceeds 8 GiB: " + name);
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    restoredBytes += ArchiveSecurity.copyFileAtomically(
                            in, destination, MAX_MAINTENANCE_BACKUP_ENTRY_BYTES);
                    if (name.endsWith(".sh")) {
                        destination.toFile().setExecutable(true, false);
                    }
                    if (restoredBytes > MAX_MAINTENANCE_BACKUP_TOTAL_BYTES) {
                        throw new IOException("Backup extraction exceeds the 64 GiB safety limit.");
                    }
                }
                restored++;
            }
        }
        return restored;
    }

    private void verifyMaintenanceBackupArchive(Path backup) throws IOException {
        if (backup == null || Files.isSymbolicLink(backup)
                || !Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Backup archive is missing.");
        }
        Set<String> seen = new HashSet<>();
        boolean manifestFound = false;
        int payloadFiles = 0;
        long totalBytes = 0L;
        byte[] buffer = new byte[64 * 1024];
        try (ZipFile zip = new ZipFile(backup.toFile())) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name == null || name.isBlank() || name.startsWith("/") || name.startsWith("\\")
                        || name.contains("\\") || Path.of(name).normalize().startsWith("..")) {
                    throw new IOException("Backup contains an unsafe entry name.");
                }
                if (!seen.add(name)) {
                    throw new IOException("Backup contains a duplicate entry: " + name);
                }
                if (seen.size() > MAX_MAINTENANCE_BACKUP_ENTRIES) {
                    throw new IOException("Backup contains too many entries.");
                }
                if (entry.isDirectory()) {
                    continue;
                }
                if (entry.getSize() > MAX_MAINTENANCE_BACKUP_ENTRY_BYTES) {
                    throw new IOException("Backup entry exceeds 8 GiB: " + name);
                }
                long entryBytes = 0L;
                try (InputStream in = zip.getInputStream(entry)) {
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        if (read == 0) {
                            continue;
                        }
                        entryBytes += read;
                        totalBytes += read;
                        if (entryBytes > MAX_MAINTENANCE_BACKUP_ENTRY_BYTES
                                || totalBytes > MAX_MAINTENANCE_BACKUP_TOTAL_BYTES) {
                            throw new IOException("Backup payload exceeds its safety limits.");
                        }
                    }
                }
                if ("neodash-backup.txt".equals(name)) {
                    manifestFound = true;
                } else {
                    payloadFiles++;
                }
            }
        } catch (IllegalArgumentException ex) {
            throw new IOException("Backup contains an invalid entry name.", ex);
        }
        if (!manifestFound || payloadFiles == 0) {
            throw new IOException("Backup verification failed: manifest or payload is missing.");
        }
    }

    private Path createJarRestorePoint(Path root, Path target, String sourceLabel) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalizedTarget = target.toAbsolutePath().normalize();
        if (!normalizedTarget.startsWith(normalizedRoot)) {
            throw new IOException("JAR restore target is outside the server directory.");
        }
        Path restoreRoot = normalizedRoot.resolve(".neodash").resolve("restore-points").normalize();
        Files.createDirectories(restoreRoot);
        Path restoreDir = restoreRoot
                .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss_SSS", Locale.ROOT))
                        + "_jar_install_" + UUID.randomUUID().toString().substring(0, 8))
                .toAbsolutePath()
                .normalize();
        if (!restoreDir.startsWith(restoreRoot)) {
            throw new IOException("Invalid JAR restore-point path.");
        }
        Files.createDirectory(restoreDir);
        String manifest = "source=" + trimToEmpty(sourceLabel) + "\n"
                + "target=" + normalizedTarget + "\n"
                + "created=" + LocalDateTime.now() + "\n";
        Files.writeString(restoreDir.resolve("manifest.txt"), manifest, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        if (Files.isSymbolicLink(normalizedTarget)) {
            throw new IOException("Symbolic-link JAR targets are not supported.");
        }
        if (Files.isRegularFile(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            Files.copy(normalizedTarget, restoreDir.resolve(normalizedTarget.getFileName()),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        return restoreDir;
    }

    private void downloadMaintenanceBinary(String url, Path target) throws IOException {
        SafeHttpDownloads.downloadPublicHttpsJar(url, target);
    }

    private JsonArray fetchMaintenanceJsonArray(String endpoint) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) validateModrinthApiEndpoint(endpoint).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(20_000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "NeoDash-Maintenance/2.4");
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("HTTP " + status + readMaintenanceErrorBody(connection));
            }
            try (InputStream in = connection.getInputStream()) {
                JsonElement root = JsonParser.parseString(new String(readLimitedBytes(in, 16 * 1024 * 1024), StandardCharsets.UTF_8));
                if (!root.isJsonArray()) {
                    throw new IllegalStateException("Unexpected Modrinth response.");
                }
                return root.getAsJsonArray();
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Modrinth request failed: " + ex.getMessage(), ex);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private Optional<JsonObject> fetchMaintenanceJsonObjectOrNull(String endpoint) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) validateModrinthApiEndpoint(endpoint).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(20_000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "NeoDash-Maintenance/2.4");
            int status = connection.getResponseCode();
            if (status == 404) {
                return Optional.empty();
            }
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("HTTP " + status + readMaintenanceErrorBody(connection));
            }
            try (InputStream in = connection.getInputStream()) {
                JsonElement root = JsonParser.parseString(new String(readLimitedBytes(in, 16 * 1024 * 1024), StandardCharsets.UTF_8));
                return root.isJsonObject() ? Optional.of(root.getAsJsonObject()) : Optional.empty();
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Modrinth request failed: " + ex.getMessage(), ex);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private Optional<JsonObject> postMaintenanceJsonObjectOrNull(String endpoint, String jsonBody) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) validateModrinthApiEndpoint(endpoint).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(20_000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("User-Agent", "NeoDash-Maintenance/2.4");
            connection.setDoOutput(true);
            try (OutputStream out = connection.getOutputStream()) {
                out.write((jsonBody == null ? "{}" : jsonBody).getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status == 404) {
                return Optional.empty();
            }
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("HTTP " + status + readMaintenanceErrorBody(connection));
            }
            try (InputStream in = connection.getInputStream()) {
                JsonElement root = JsonParser.parseString(new String(readLimitedBytes(in, 16 * 1024 * 1024), StandardCharsets.UTF_8));
                return root.isJsonObject() ? Optional.of(root.getAsJsonObject()) : Optional.empty();
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Modrinth update request failed: " + ex.getMessage(), ex);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private URI validateModrinthApiEndpoint(String endpoint) {
        URI uri = URI.create(trimToEmpty(endpoint));
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || !"api.modrinth.com".equalsIgnoreCase(uri.getHost())
                || uri.getUserInfo() != null || uri.getFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IllegalArgumentException("Invalid Modrinth API endpoint.");
        }
        return uri;
    }

    private String readMaintenanceErrorBody(HttpURLConnection connection) {
        try (InputStream in = connection == null ? null : connection.getErrorStream()) {
            if (in == null) {
                return "";
            }
            String body = new String(in.readNBytes(4096), StandardCharsets.UTF_8).trim();
            if (body.isBlank()) {
                return "";
            }
            return " - " + (body.length() > 220 ? body.substring(0, 220) + "..." : body);
        } catch (Exception ignored) {
            return "";
        }
    }

    private void verifyMaintenanceHash(Path file, String expected, String algorithm) {
        String hash = trimToEmpty(expected);
        if (hash.isBlank()) {
            return;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (read > 0) {
                        digest.update(buffer, 0, read);
                    }
                }
            }
            String actual = bytesToHex(digest.digest());
            if (!actual.equalsIgnoreCase(hash)) {
                throw new IllegalStateException(algorithm + " mismatch for downloaded jar.");
            }
        } catch (NoSuchAlgorithmException | IOException ex) {
            throw new IllegalStateException("Failed " + algorithm + " verification: " + ex.getMessage(), ex);
        }
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private String inferMaintenanceServerType(DatabaseManager.ServerRecord server, Path root) {
        if (root != null) {
            String marked = installMarker(root).getProperty("type", "").trim();
            if (!marked.isBlank()) return marked.toUpperCase(Locale.ROOT);
        }
        String combined = (server.name() == null ? "" : server.name()) + " "
                + (server.pathToDir() == null ? "" : server.pathToDir()) + " "
                + (server.startCommand() == null ? "" : server.startCommand());
        String lower = combined.toLowerCase(Locale.ROOT);
        if (lower.contains("neoforge")) return "NEOFORGE";
        if (lower.contains("forge")) return "FORGE";
        if (lower.contains("fabric")) return "FABRIC";
        if (lower.contains("quilt")) return "QUILT";
        if (lower.contains("paper")) return "PAPER";
        if (lower.contains("purpur")) return "PURPUR";
        if (lower.contains("spigot")) return "SPIGOT";
        if (lower.contains("bukkit")) return "BUKKIT";
        if (root != null && Files.isDirectory(root.resolve("mods"))) return "FABRIC";
        if (root != null && Files.isDirectory(root.resolve("plugins"))) return "PAPER";
        return "VANILLA";
    }

    private String maintenanceLoader(String serverType) {
        return switch (serverType == null ? "" : serverType.toUpperCase(Locale.ROOT)) {
            case "FABRIC" -> "fabric";
            case "QUILT" -> "quilt";
            case "NEOFORGE" -> "neoforge";
            case "FORGE" -> "forge";
            case "SPIGOT" -> "spigot";
            case "BUKKIT" -> "bukkit";
            case "PURPUR" -> "purpur";
            case "PAPER" -> "paper";
            default -> "vanilla";
        };
    }

    private String maintenanceDestinationFolder(String serverType) {
        return switch (serverType == null ? "" : serverType.toUpperCase(Locale.ROOT)) {
            case "FABRIC", "QUILT", "NEOFORGE", "FORGE" -> "mods";
            default -> "plugins";
        };
    }

    private Set<String> acceptedMaintenanceLoaders(String loader) {
        String normalized = trimToEmpty(loader).toLowerCase(Locale.ROOT);
        if (Set.of("paper", "purpur", "spigot", "bukkit").contains(normalized)) {
            return Set.of("paper", "purpur", "spigot", "bukkit", "folia");
        }
        if ("neoforge".equals(normalized)) {
            return Set.of("neoforge", "forge");
        }
        return Set.of(normalized);
    }

    private String safeMaintenanceFileName(String rawName, String fallback) {
        String base = trimToEmpty(rawName);
        if (base.isBlank()) {
            base = trimToEmpty(fallback);
        }
        if (base.isBlank()) {
            base = "file";
        }
        base = base.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < base.length()) {
            base = base.substring(slash + 1);
        }
        base = base.replaceAll("[^A-Za-z0-9._-]", "_")
                .replaceAll("_+", "_")
                .replaceAll("^_+|_+$", "");
        return base.isBlank() ? "file" : base;
    }

    private String getJsonString(JsonObject object, String key) {
        if (object == null || key == null || !object.has(key) || object.get(key).isJsonNull()) {
            return "";
        }
        try {
            return object.get(key).getAsString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private record ModrinthFile(String url, String filename, String sha512, String sha1) {
    }

    private record PreparedJarInstall(Path temporary, Path target, String fileName, String destination,
            String source) {
    }

    private record InstalledArtifact(String fileName, String destination, String source, String restorePoint) {
    }

    private record StoredModUpdate(
            String fileName,
            String projectId,
            String projectTitle,
            String currentVersionId,
            String currentVersion,
            String latestVersionId,
            String latestVersion,
            String latestName,
            String changelog,
            String downloadUrl,
            String downloadFileName,
            String sha512,
            String sha1,
            String loader,
            String gameVersion,
            boolean updateAvailable,
            String warning,
            long checkedAt) {
        StoredModUpdate {
            fileName = fileName == null ? "" : fileName;
            projectId = projectId == null ? "" : projectId;
            projectTitle = projectTitle == null ? "" : projectTitle;
            currentVersionId = currentVersionId == null ? "" : currentVersionId;
            currentVersion = currentVersion == null ? "" : currentVersion;
            latestVersionId = latestVersionId == null ? "" : latestVersionId;
            latestVersion = latestVersion == null ? "" : latestVersion;
            latestName = latestName == null ? "" : latestName;
            changelog = changelog == null ? "" : changelog;
            downloadUrl = downloadUrl == null ? "" : downloadUrl;
            downloadFileName = downloadFileName == null ? "" : downloadFileName;
            sha512 = sha512 == null ? "" : sha512;
            sha1 = sha1 == null ? "" : sha1;
            loader = loader == null ? "" : loader;
            gameVersion = gameVersion == null ? "" : gameVersion;
            warning = warning == null ? "" : warning;
        }
    }

    private final class SettingsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) return;
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                String query = exchange.getRequestURI().getQuery();
                String message = getQueryParam(query, "message");
                String error = getQueryParam(query, "error");
                String banner = error != null && !error.isBlank() ? "Error: " + error : message;
                renderSettings(exchange, banner);
                return;
            }
            if ("POST".equalsIgnoreCase(method)) {
                Map<String, String> params = parseFormData(
                        new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));

                if (params.containsKey("page_setup")) {
                    String profile = trimToEmpty(params.get("setup_profile"));
                    if (!Set.of("minimal", "normal", "full").contains(profile)) {
                        renderSettings(exchange, "Error: Choose one of the page selections first.");
                        return;
                    }
                    FeatureFlags.applySetupPreset(profile);
                    WebActionLogger.log("PAGE_SETUP", "profile=" + profile + " by " + getSessionUser(exchange));
                    renderSettings(exchange, "The pages were set up again.");
                    return;
                }

                if (params.containsKey("feature_settings")) {
                    Map<String, Boolean> values = new LinkedHashMap<>();
                    for (String id : FeatureFlags.IDS) values.put(id, isChecked(params, "feature_" + id));
                    FeatureFlags.save(values);
                    WebActionLogger.log("FEATURE_SETTINGS_SAVE", "by " + getSessionUser(exchange));
                    renderSettings(exchange, "Feature availability updated.");
                    return;
                }

                // Handle SSO settings if present (the global secret is a credential: Main-Admin only)
                if (params.containsKey("sso_secret") || params.containsKey("sso_enabled")) {
                    if (auth == null || !auth.isMainAdmin(getSessionUser(exchange))) {
                        renderSettings(exchange, "Error: only the Main-Admin can change SSO settings.");
                        return;
                    }
                    boolean ssoEn = "true".equalsIgnoreCase(trimToEmpty(params.get("sso_enabled")));
                    String secret = trimToEmpty(params.get("sso_secret"));
                    if (databaseManager != null) {
                        databaseManager.setGlobalSetting("sso_enabled", String.valueOf(ssoEn));
                        databaseManager.setGlobalSetting("sso_secret", secret);
                    }
                    WebActionLogger.log("SETTINGS_SAVE", "sso_enabled=" + ssoEn + " by " + getSessionUser(exchange));
                    renderSettings(exchange, "SSO settings saved.");
                    return;
                }

                // Handle web port
                if (params.containsKey("server_port")) {
                    String raw = trimToEmpty(params.get("server_port"));
                    int newPort;
                    try {
                        newPort = Integer.parseInt(raw);
                        if (newPort < 1 || newPort > 65535) throw new NumberFormatException("range");
                    } catch (NumberFormatException e) {
                        renderSettings(exchange, "Error: Port must be between 1 and 65535.");
                        return;
                    }
                    if (databaseManager != null) {
                        databaseManager.setGlobalSetting("server_port", String.valueOf(newPort));
                    }
                    WebActionLogger.log("SETTINGS_SAVE", "server_port=" + newPort + " by " + getSessionUser(exchange));
                    renderSettings(exchange, "Web port saved (" + newPort + "). Restart NeoDash for it to take effect.");
                    return;
                }

                // Handle update interval settings
                String rawInterval = trimToEmpty(params.get("update_interval_minutes"));
                int interval;
                try {
                    interval = Integer.parseInt(rawInterval);
                    if (interval < 20) interval = 20;
                    if (interval > 10080) interval = 10080;
                } catch (NumberFormatException e) {
                    renderSettings(exchange, "Error: Invalid interval value.");
                    return;
                }
                if (databaseManager != null) {
                    databaseManager.setGlobalSetting("update_interval_minutes", String.valueOf(interval));
                }
                WebActionLogger.log("SETTINGS_SAVE", "update_interval_minutes=" + interval + " by " + getSessionUser(exchange));
                renderSettings(exchange, "Update check interval saved to " + interval + " minutes. Takes effect on next restart.");
                return;
            }
            sendResponseWithStatus(exchange, 405, "Method Not Allowed");
        }

        private void renderSettings(HttpExchange exchange, String banner) throws IOException {
            int interval = 120;
            boolean ssoEnabled = true;
            String ssoSecret = "";
            int savedPort = NeoDash.getWebPort();
            String currentLang = dash.web.I18n.DEFAULT_LANGUAGE;
            if (databaseManager != null) {
                try {
                    interval = Integer.parseInt(databaseManager.getGlobalSetting("update_interval_minutes", "120"));
                } catch (NumberFormatException ignored) {}
                ssoEnabled = !"false".equalsIgnoreCase(databaseManager.getGlobalSetting("sso_enabled", "true"));
                ssoSecret = databaseManager.getGlobalSetting("sso_secret", "");
                try {
                    savedPort = Integer.parseInt(databaseManager.getGlobalSetting("server_port", String.valueOf(savedPort)));
                } catch (NumberFormatException ignored) {}
                currentLang = databaseManager.getUserLanguage(getSessionUserId(exchange));
            }
            boolean isMainAdminAccount = false;
            if (databaseManager != null) {
                long mainAdminId = databaseManager.getMainAdminId().orElse(-1L);
                isMainAdminAccount = mainAdminId > 0 && mainAdminId == getSessionUserId(exchange);
            }
            sendResponse(exchange, SettingsPage.render(
                    getSessionUser(exchange), isAdminSession(exchange), banner,
                    interval, ssoEnabled, ssoSecret,
                    savedPort, currentLang, isMainAdminAccount));
        }
    }

    private void recordFleetHistory() {
        try {
            if (databaseManager == null) return;
            long now = System.currentTimeMillis();
            List<Long> ids = new ArrayList<>();
            for (DatabaseManager.ServerRecord server : databaseManager.listServers()) {
                ids.add(server.id());
                ServerStateCache.ServerStateSnapshot snap = ServerStateCache.getSnapshot(server.id(), server);
                if (ServerStateCache.isWarm(server.id())) {
                    // status page history: offline during an expected stop (panel stop/restart) counts as maintenance
                    fleetUptime.record(server.id(), now, snap.online(), !snap.online() && now < watch(server.id()).expectStopUntil);
                }
                if (!snap.online() || !ServerStateCache.isWarm(server.id())) {
                    continue; // an offline (or not yet probed) server has no TPS: leave a gap instead of a fake drop to 0
                }
                int players = server.usePluginInterface() ? fetchPlayerCounts(server).online() : 0;
                fleetHistory.record(server.id(), new dash.data.FleetHistory.Sample(now,
                        snap.online() ? (float) finiteOrZero(snap.tps()) : 0f,
                        snap.online() ? (float) finiteOrZero(snap.cpuUsage()) : 0f,
                        snap.online() ? Math.max(0, snap.ramUsedMb()) : 0, players));
            }
            fleetHistory.forget(ids);
            fleetUptime.forget(ids);
        } catch (Exception ex) {
            logger.fine("Fleet history sample skipped: " + ex.getMessage());
        }
    }

    private static double finiteOrZero(double value) {
        return Double.isFinite(value) ? value : 0d;
    }

    private final class GraphsHistoryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!ensureAuthenticated(exchange, true) || !ensureWebPermission(exchange, "dash.web.stats.read", true)) {
                return;
            }
            String range = trimToEmpty(getQueryParam(exchange.getRequestURI().getQuery(), "range"));
            long span = switch (range) {
                case "6h" -> 6L * 3_600_000L;
                case "24h" -> 24L * 3_600_000L;
                case "7d" -> dash.data.FleetHistory.KEEP_MS;
                default -> 3_600_000L;
            };
            long since = System.currentTimeMillis() - span;
            List<DatabaseManager.ServerRecord> servers = databaseManager == null ? List.of() : databaseManager.getServersForUser(getSessionUserId(exchange));
            JsonObject root = new JsonObject();
            JsonObject metrics = new JsonObject();
            for (String metric : List.of("tps", "cpu", "ram", "players")) metrics.add(metric, new JsonArray());
            JsonArray latest = new JsonArray();
            for (DatabaseManager.ServerRecord server : servers) {
                List<dash.data.FleetHistory.Sample> points = fleetHistory.series(server.id(), since, 240);
                for (String metric : List.of("tps", "cpu", "ram", "players")) {
                    JsonObject series = new JsonObject();
                    series.addProperty("name", server.name());
                    series.addProperty("id", server.id());
                    JsonArray arr = new JsonArray();
                    for (dash.data.FleetHistory.Sample sample : points) {
                        JsonArray pt = new JsonArray();
                        pt.add(sample.at());
                        pt.add(switch (metric) {
                            case "tps" -> Math.round(sample.tps() * 100f) / 100f;
                            case "cpu" -> Math.round(sample.cpu() * 10f) / 10f;
                            case "ram" -> (float) sample.ramMb();
                            default -> (float) sample.players();
                        });
                        arr.add(pt);
                    }
                    series.add("points", arr);
                    metrics.getAsJsonArray(metric).add(series);
                }
                ServerStateCache.ServerStateSnapshot snap = ServerStateCache.getSnapshot(server.id(), server);
                dash.data.FleetHistory.Sample last = points.isEmpty() ? null : points.get(points.size() - 1);
                JsonObject row = new JsonObject();
                row.addProperty("id", server.id());
                row.addProperty("name", server.name());
                row.addProperty("online", snap.online());
                row.addProperty("tps", snap.online() ? finiteOrZero(snap.tps()) : 0d);
                row.addProperty("cpu", snap.online() ? finiteOrZero(snap.cpuUsage()) : 0d);
                row.addProperty("ram", snap.online() ? snap.ramUsedMb() : 0);
                row.addProperty("players", last == null ? 0 : last.players());
                latest.add(row);
            }
            root.addProperty("range", range.isBlank() ? "1h" : range);
            root.add("metrics", metrics);
            root.add("servers", latest);
            sendJsonResponse(exchange, 200, gson.toJson(root));
        }
    }

    private final class GraphsExportHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.stats.read", false)) {
                return;
            }
            long userId = getSessionUserId(exchange);
            List<DatabaseManager.ServerRecord> servers = databaseManager == null
                    ? List.of() : databaseManager.getServersForUser(userId);
            String json = GraphsPage.snapshotJson(servers);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"neodash-graphs.json\"");
            sendResponseWithStatus(exchange, 200, json);
        }
    }

    private final class NotificationsSaveHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }
            Map<String, String> params = parseFormData(new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            if (params.containsKey("test_discord")) {
                DiscordWebhookManager manager = NeoDash.getDiscordWebhookManager();
                int targets = manager == null ? 0 : manager.dispatchTest(
                        "NeoDash test notification from " + getSessionUser(exchange) + ". Delivery is working.");
                WebActionLogger.log("NOTIFICATION_TEST", "user=" + getSessionUser(exchange) + " targets=" + targets + " ip=" + getClientIp(exchange));
                String result = targets == 0 ? "No Discord destination is configured."
                        : "Test notification queued for " + targets + " Discord destination" + (targets == 1 ? "." : "s.");
                redirect(exchange, "/notifications?message=" + encodeForQuery(result));
                return;
            }
            if (!mainAdminForCloud(exchange)) {
                return;
            }
            String saveError = NotificationSettingsPage.save(databaseManager, params);
            if (!saveError.isBlank()) {
                redirect(exchange, "/notifications?message=" + encodeForQuery(saveError));
                return;
            }
            WebActionLogger.log("NOTIFICATIONS_SAVE", "user=" + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
            if (params.containsKey("connect_gdrive")) {
                exchange.getResponseHeaders().set("Location", "/cloud/gdrive/connect");
                HttpSecurity.applyResponseHeaders(exchange, configuredHttps());
                exchange.sendResponseHeaders(307, -1);
                exchange.close();
                return;
            }
            redirect(exchange, "/notifications?message=" + encodeForQuery("Notification and cloud backup settings saved."));
        }
    }

    /** Backups of every server go to this one account, so only the Main-Admin chooses it. */
    private boolean mainAdminForCloud(HttpExchange exchange) throws IOException {
        if (auth != null && auth.isMainAdmin(getSessionUser(exchange))) {
            return true;
        }
        redirect(exchange, "/notifications?message=" + encodeForQuery("Only the Main-Admin can change the cloud backup connection."));
        return false;
    }

    private final class GoogleDriveConnectHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }
            if (!mainAdminForCloud(exchange)) {
                return;
            }
            String clientId = cloudSetting("cloud-backups.gdrive.client_id", "");
            String clientSecret = cloudSetting("cloud-backups.gdrive.client_secret", "");
            if (clientId.isBlank() || clientSecret.isBlank()) {
                redirect(exchange, "/notifications?message=" + encodeForQuery("Save a Google OAuth Client ID and Client Secret first."));
                return;
            }
            long userId = getSessionUserId(exchange);
            String previousState = cloudSetting(googleDriveStateKey(userId), "");
            if (!previousState.isBlank()) {
                clearGoogleDriveOAuthState(userId, previousState);
            }
            String state = HttpSecurity.newSessionToken();
            String redirectUri = googleDriveRedirectUri(exchange);
            databaseManager.setGlobalSetting(googleDriveStateKey(userId), state);
            databaseManager.setGlobalSetting(googleDriveStateIssuedKey(userId), String.valueOf(System.currentTimeMillis()));
            databaseManager.setGlobalSetting(googleDriveStateLookupKey(state), String.valueOf(userId));
            databaseManager.setGlobalSetting(googleDriveRedirectKey(state), redirectUri);
            String authUrl = "https://accounts.google.com/o/oauth2/v2/auth"
                    + "?client_id=" + encodeForQuery(clientId)
                    + "&redirect_uri=" + encodeForQuery(redirectUri)
                    + "&response_type=code"
                    + "&scope=" + encodeForQuery("https://www.googleapis.com/auth/drive.file")
                    + "&access_type=offline"
                    + "&include_granted_scopes=true"
                    + "&prompt=consent"
                    + "&state=" + encodeForQuery(state);
            WebActionLogger.log("GDRIVE_CONNECT_START", "user=" + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
            redirect(exchange, authUrl);
        }
    }

    private final class GoogleDriveCallbackHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            String query = exchange.getRequestURI().getRawQuery();
            String state = trimToEmpty(getQueryParam(query, "state"));
            long oauthUserId = googleDriveUserIdForState(state);
            String expectedState = cloudSetting(googleDriveStateKey(oauthUserId), "");
            long issuedAt = parseLongSafe(cloudSetting(googleDriveStateIssuedKey(oauthUserId), "0"));
            long age = System.currentTimeMillis() - issuedAt;
            boolean stateMatches = !state.isBlank() && !expectedState.isBlank()
                    && MessageDigest.isEqual(
                            state.getBytes(StandardCharsets.UTF_8),
                            expectedState.getBytes(StandardCharsets.UTF_8));
            if (oauthUserId <= 0 || !stateMatches || issuedAt <= 0 || age < 0 || age > OAUTH_STATE_TTL_MS) {
                if (oauthUserId > 0 && stateMatches) {
                    clearGoogleDriveOAuthState(oauthUserId, state);
                }
                finishGoogleDriveOAuth(exchange, "Google Drive login expired. Try connecting again.", false);
                return;
            }
            String redirectUri = firstNonBlank(cloudSetting(googleDriveRedirectKey(state), ""), googleDriveRedirectUri(exchange));
            clearGoogleDriveOAuthState(oauthUserId, state);
            String error = trimToEmpty(getQueryParam(query, "error"));
            if (!error.isBlank()) {
                finishGoogleDriveOAuth(exchange, "Google Drive login was not authorized.", false);
                return;
            }
            String code = trimToEmpty(getQueryParam(query, "code"));
            if (code.isBlank()) {
                finishGoogleDriveOAuth(exchange, "Google Drive did not return an authorization code.", false);
                return;
            }
            String clientId = cloudSetting("cloud-backups.gdrive.client_id", "");
            String clientSecret = cloudSetting("cloud-backups.gdrive.client_secret", "");
            try {
                JsonObject tokens = postGoogleDriveToken(Map.of(
                        "code", code,
                        "client_id", clientId,
                        "client_secret", clientSecret,
                        "redirect_uri", redirectUri,
                        "grant_type", "authorization_code"));
                saveGoogleDriveTokens(tokens);
                databaseManager.setGlobalSetting("cloud-backups.enabled", "true");
                databaseManager.setGlobalSetting("cloud-backups.provider", "gdrive");
                databaseManager.setGlobalSetting("cloud-backups.gdrive.connected", "true");
                WebActionLogger.log("GDRIVE_CONNECT_COMPLETE", "userId=" + oauthUserId + " ip=" + getClientIp(exchange));
                finishGoogleDriveOAuth(exchange, "Google Drive connected.", true);
            } catch (Exception ex) {
                WebActionLogger.log("GDRIVE_CONNECT_FAILED",
                        "userId=" + oauthUserId + " ip=" + getClientIp(exchange)
                                + " errorType=" + ex.getClass().getSimpleName());
                finishGoogleDriveOAuth(exchange, "Google Drive token exchange failed. Start a new connection attempt.", false);
            }
        }
    }

    private final class GoogleDriveDisconnectHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }
            if (!mainAdminForCloud(exchange)) {
                return;
            }
            for (String key : List.of(
                    "cloud-backups.gdrive.connected",
                    "cloud-backups.gdrive.access_token",
                    "cloud-backups.gdrive.refresh_token",
                    "cloud-backups.gdrive.expires_at")) {
                databaseManager.setGlobalSetting(key, "");
            }
            databaseManager.setGlobalSetting("cloud-backups.enabled", "false");
            WebActionLogger.log("GDRIVE_DISCONNECT", "user=" + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
            redirect(exchange, "/notifications?message=" + encodeForQuery("Google Drive disconnected."));
        }
    }

    private String uploadBackupToGoogleDrive(Path backup, String serverName) throws IOException {
        if (databaseManager == null) {
            throw new IOException("Database unavailable.");
        }
        if (backup == null || !Files.isRegularFile(backup)) {
            throw new IOException("Backup file is missing.");
        }
        String accessToken = ensureGoogleDriveAccessToken();
        if (accessToken.isBlank()) {
            throw new IOException("Google Drive account is not connected.");
        }

        String remotePath = cloudSetting("cloud-backups.path", "neodash/{server}")
                .replace("{server}", serverName == null || serverName.isBlank() ? "server" : serverName.trim());
        String parentId = ensureGoogleDriveFolder(accessToken, remotePath);
        String name = backup.getFileName() == null ? "neodash-backup.zip" : backup.getFileName().toString();
        String metadata = "{\"name\":\"" + escapeJson(name) + "\",\"description\":\""
                + escapeJson("NeoDash backup path: " + remotePath) + "\""
                + (parentId.isBlank() ? "" : ",\"parents\":[\"" + escapeJson(parentId) + "\"]")
                + "}";
        String boundary = "neodash-drive-" + UUID.randomUUID();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name").openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(300_000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Authorization", "Bearer " + accessToken);
            connection.setRequestProperty("Content-Type", "multipart/related; boundary=" + boundary);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "NeoDash-GoogleDrive/2.4");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(("--" + boundary + "\r\n"
                        + "Content-Type: application/json; charset=UTF-8\r\n\r\n"
                        + metadata + "\r\n"
                        + "--" + boundary + "\r\n"
                        + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                Files.copy(backup, out);
                out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + readMaintenanceErrorBody(connection));
            }
            try (InputStream in = connection.getInputStream()) {
                JsonElement root = JsonParser.parseString(new String(readLimitedBytes(in, 16 * 1024 * 1024), StandardCharsets.UTF_8));
                if (root.isJsonObject()) {
                    return getJsonString(root.getAsJsonObject(), "id");
                }
            }
            return "";
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private String ensureGoogleDriveFolder(String accessToken, String rawPath) throws IOException {
        List<String> segments = new ArrayList<>();
        for (String segment : trimToEmpty(rawPath).replace('\\', '/').split("/+")) {
            String cleaned = segment.trim();
            if (cleaned.isBlank() || ".".equals(cleaned)) {
                continue;
            }
            if ("..".equals(cleaned) || cleaned.length() > 100 || segments.size() >= 12) {
                throw new IOException("Google Drive folder path is invalid or too deep.");
            }
            segments.add(cleaned);
        }
        String parentId = "";
        for (String segment : segments) {
            String existing = findGoogleDriveFolder(accessToken, parentId, segment);
            parentId = existing.isBlank()
                    ? createGoogleDriveFolder(accessToken, parentId, segment)
                    : existing;
        }
        return parentId;
    }

    private String findGoogleDriveFolder(String accessToken, String parentId, String name) throws IOException {
        String escapedName = name.replace("\\", "\\\\").replace("'", "\\'");
        String query = "mimeType = 'application/vnd.google-apps.folder' and name = '" + escapedName
                + "' and trashed = false and '" + (parentId.isBlank() ? "root" : parentId) + "' in parents";
        URL url = new URL("https://www.googleapis.com/drive/v3/files?spaces=drive&pageSize=10&fields=files(id,name)&q="
                + encodeForQuery(query));
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(30_000);
        connection.setRequestProperty("Authorization", "Bearer " + accessToken);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "NeoDash-GoogleDrive/2.4");
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("Google Drive folder lookup returned HTTP " + status + readMaintenanceErrorBody(connection));
            }
            try (InputStream in = connection.getInputStream()) {
                JsonElement root = JsonParser.parseString(new String(readLimitedBytes(in, 2 * 1024 * 1024), StandardCharsets.UTF_8));
                if (root.isJsonObject() && root.getAsJsonObject().has("files")) {
                    JsonArray files = root.getAsJsonObject().getAsJsonArray("files");
                    if (!files.isEmpty() && files.get(0).isJsonObject()) {
                        return getJsonString(files.get(0).getAsJsonObject(), "id");
                    }
                }
            }
            return "";
        } finally {
            connection.disconnect();
        }
    }

    private String createGoogleDriveFolder(String accessToken, String parentId, String name) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "https://www.googleapis.com/drive/v3/files?fields=id,name").openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(30_000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Authorization", "Bearer " + accessToken);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        connection.setRequestProperty("User-Agent", "NeoDash-GoogleDrive/2.4");
        String body = "{\"name\":\"" + escapeJson(name)
                + "\",\"mimeType\":\"application/vnd.google-apps.folder\""
                + (parentId.isBlank() ? "" : ",\"parents\":[\"" + escapeJson(parentId) + "\"]")
                + "}";
        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("Google Drive folder creation returned HTTP " + status + readMaintenanceErrorBody(connection));
            }
            try (InputStream in = connection.getInputStream()) {
                JsonElement root = JsonParser.parseString(new String(readLimitedBytes(in, 2 * 1024 * 1024), StandardCharsets.UTF_8));
                String id = root.isJsonObject() ? getJsonString(root.getAsJsonObject(), "id") : "";
                if (id.isBlank()) {
                    throw new IOException("Google Drive did not return a folder id.");
                }
                return id;
            }
        } finally {
            connection.disconnect();
        }
    }

    private String ensureGoogleDriveAccessToken() throws IOException {
        if (!Boolean.parseBoolean(cloudSetting("cloud-backups.gdrive.connected", "false"))) {
            return "";
        }
        String accessToken = cloudSetting("cloud-backups.gdrive.access_token", "");
        long expiresAt = parseLongSafe(cloudSetting("cloud-backups.gdrive.expires_at", "0"));
        long now = System.currentTimeMillis();
        if (!accessToken.isBlank() && expiresAt > now + 60_000L) {
            return accessToken;
        }
        String refreshToken = cloudSetting("cloud-backups.gdrive.refresh_token", "");
        String clientId = cloudSetting("cloud-backups.gdrive.client_id", "");
        String clientSecret = cloudSetting("cloud-backups.gdrive.client_secret", "");
        if (refreshToken.isBlank() || clientId.isBlank() || clientSecret.isBlank()) {
            return "";
        }
        JsonObject refreshed = postGoogleDriveToken(Map.of(
                "client_id", clientId,
                "client_secret", clientSecret,
                "refresh_token", refreshToken,
                "grant_type", "refresh_token"));
        saveGoogleDriveTokens(refreshed);
        return cloudSetting("cloud-backups.gdrive.access_token", "");
    }

    private JsonObject postGoogleDriveToken(Map<String, String> params) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("https://oauth2.googleapis.com/token").openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(12_000);
            connection.setReadTimeout(25_000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
            connection.setRequestProperty("User-Agent", "NeoDash-GoogleDrive/2.4");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(formEncode(params).getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + readMaintenanceErrorBody(connection));
            }
            try (InputStream in = connection.getInputStream()) {
                JsonElement root = JsonParser.parseString(new String(readLimitedBytes(in, 16 * 1024 * 1024), StandardCharsets.UTF_8));
                if (!root.isJsonObject()) {
                    throw new IOException("Unexpected Google token response.");
                }
                return root.getAsJsonObject();
            }
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private void saveGoogleDriveTokens(JsonObject tokens) {
        if (databaseManager == null || tokens == null) {
            return;
        }
        String accessToken = getJsonString(tokens, "access_token");
        String refreshToken = getJsonString(tokens, "refresh_token");
        if (!accessToken.isBlank()) {
            databaseManager.setGlobalSetting("cloud-backups.gdrive.access_token", accessToken);
        }
        if (!refreshToken.isBlank()) {
            databaseManager.setGlobalSetting("cloud-backups.gdrive.refresh_token", refreshToken);
        }
        long expiresIn = jsonLong(tokens, "expires_in", 3600L);
        databaseManager.setGlobalSetting("cloud-backups.gdrive.expires_at",
                String.valueOf(System.currentTimeMillis() + Math.max(60L, expiresIn) * 1000L));
    }

    private String formEncode(Map<String, String> params) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (out.length() > 0) {
                out.append('&');
            }
            out.append(encodeForQuery(entry.getKey()))
                    .append('=')
                    .append(encodeForQuery(entry.getValue()));
        }
        return out.toString();
    }

    private String googleDriveRedirectUri(HttpExchange exchange) {
        return googleDriveRedirectOrigin(exchange) + "/cloud/gdrive/callback";
    }

    private String googleDriveRedirectOrigin(HttpExchange exchange) {
        String configured = trimTrailingSlash(cloudSetting("cloud-backups.gdrive.redirect_origin", ""));
        if (isValidOrigin(configured) && isGoogleOauthAllowedOrigin(configured)) {
            return configured;
        }
        String origin = requestOrigin(exchange);
        if (isGoogleOauthAllowedOrigin(origin)) {
            return origin;
        }
        return "http://localhost:" + port;
    }

    private String googleDriveStateKey(long userId) {
        return "cloud-backups.gdrive.oauth_state." + Math.max(0L, userId);
    }

    private String googleDriveStateIssuedKey(long userId) {
        return "cloud-backups.gdrive.oauth_state_issued." + Math.max(0L, userId);
    }

    private String googleDriveStateLookupKey(String state) {
        return "cloud-backups.gdrive.oauth_lookup." + safeStateKey(state);
    }

    private String googleDriveRedirectKey(String state) {
        return "cloud-backups.gdrive.oauth_redirect." + safeStateKey(state);
    }

    private String safeStateKey(String state) {
        return trimToEmpty(state).replaceAll("[^a-zA-Z0-9._-]", "");
    }

    private long googleDriveUserIdForState(String state) {
        String safe = safeStateKey(state);
        if (safe.isBlank()) {
            return -1L;
        }
        return parseLongSafe(cloudSetting(googleDriveStateLookupKey(safe), "-1"));
    }

    private void clearGoogleDriveOAuthState(long userId, String state) {
        databaseManager.setGlobalSetting(googleDriveStateKey(userId), "");
        databaseManager.setGlobalSetting(googleDriveStateIssuedKey(userId), "");
        databaseManager.setGlobalSetting(googleDriveStateLookupKey(state), "");
        databaseManager.setGlobalSetting(googleDriveRedirectKey(state), "");
    }

    private void finishGoogleDriveOAuth(HttpExchange exchange, String message, boolean success) throws IOException {
        if (getSessionUserId(exchange) > 0) {
            redirect(exchange, "/notifications?message=" + encodeForQuery(message));
            return;
        }
        String accent = success ? "#22c55e" : "#f59e0b";
        String icon = success ? "check_circle" : "error";
        String content = "<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>Google Drive</title><link href='https://fonts.googleapis.com/css2?family=Material+Symbols+Outlined' rel='stylesheet'>"
                + "<style>body{margin:0;background:#050816;color:#f8fafc;font-family:Inter,system-ui,sans-serif;display:grid;min-height:100vh;place-items:center}"
                + ".box{width:min(560px,calc(100vw - 32px));border:1px solid rgba(148,163,184,.22);background:#111827;border-radius:24px;padding:28px;box-shadow:0 24px 80px rgba(0,0,0,.35)}"
                + ".icon{color:" + accent + ";font-size:42px}.msg{color:#cbd5e1;line-height:1.5}.btn{display:inline-flex;margin-top:18px;padding:12px 16px;border-radius:14px;background:#22d3ee;color:#020617;font-weight:800;text-decoration:none}</style></head>"
                + "<body><main class='box'><span class='material-symbols-outlined icon'>" + icon + "</span><h1>Google Drive</h1><p class='msg'>"
                + escapeHtml(message)
                + "</p><a class='btn' href='/notifications'>Back to NeoDash</a></main></body></html>";
        sendResponse(exchange, content);
    }

    private boolean isGoogleOauthAllowedOrigin(String origin) {
        try {
            URI uri = URI.create(trimTrailingSlash(origin));
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ("https".equals(scheme)) {
                return uri.getHost() != null && !uri.getHost().isBlank();
            }
            return "http".equals(scheme) && isLoopbackHost(uri.getHost());
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isValidOrigin(String origin) {
        try {
            URI uri = URI.create(trimTrailingSlash(origin));
            String path = uri.getRawPath();
            return uri.getScheme() != null && uri.getHost() != null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && (path == null || path.isBlank() || "/".equals(path));
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isLoopbackHost(String host) {
        String normalized = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        return "localhost".equals(normalized)
                || "127.0.0.1".equals(normalized)
                || normalized.startsWith("127.")
                || "::1".equals(normalized)
                || "[::1]".equals(normalized);
    }

    private String trimTrailingSlash(String value) {
        String out = trimToEmpty(value);
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private String cloudSetting(String key, String fallback) {
        return databaseManager == null ? fallback : databaseManager.getGlobalSetting(key, fallback);
    }

    private long jsonLong(JsonObject object, String key, long fallback) {
        if (object == null || key == null || !object.has(key)) {
            return fallback;
        }
        try {
            return object.get(key).getAsLong();
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private long parseLongSafe(String value) {
        try {
            return Long.parseLong(trimToEmpty(value));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private final class GroupsCreateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }
            Map<String, String> params = parseFormData(new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            String msg = ServerGroupsPage.create(databaseManager, params.get("name"), params.get("color"));
            WebActionLogger.log("GROUP_CREATE", "name=" + params.get("name") + " user=" + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
            redirect(exchange, "/groups?message=" + encodeForQuery(msg));
        }
    }

    private final class GroupsAssignHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }
            Map<String, String> params = parseFormData(new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = parseServerId(params.get("server_id"));
            if (serverId <= 0 || !ensureServerAccess(exchange, serverId, false)) {
                return;
            }
            String msg = ServerGroupsPage.assign(databaseManager, params.get("group_id"), serverId);
            WebActionLogger.log("GROUP_ASSIGN", "serverId=" + serverId + " user=" + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
            redirect(exchange, "/groups?message=" + encodeForQuery(msg));
        }
    }

    private final class GroupsDeleteHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                return;
            }
            Map<String, String> params = parseFormData(new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            String msg = ServerGroupsPage.delete(databaseManager, params.get("group_id"));
            WebActionLogger.log("GROUP_DELETE", "group=" + params.get("group_id") + " user=" + getSessionUser(exchange) + " ip=" + getClientIp(exchange));
            redirect(exchange, "/groups?message=" + encodeForQuery(msg));
        }
    }

    private final class UiLanguageHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureAuthenticated(exchange, true)) return;
            long uid = getSessionUserId(exchange);
            if (uid <= 0 || databaseManager == null) {
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                sendResponseWithStatus(exchange, 401, "{\"success\":false,\"error\":\"no_session\"}");
                return;
            }
            String body = new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            String code = dash.web.I18n.normalizePreference(params.get("language"));
            boolean ok = databaseManager.setUserLanguage(uid, code);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            if (ok) {
                WebActionLogger.log("UI_LANGUAGE_SET", "userId=" + uid + " lang=" + code);
                sendResponse(exchange, "{\"success\":true,\"language\":\"" + code + "\"}");
            } else {
                sendResponseWithStatus(exchange, 500, "{\"success\":false,\"error\":\"save_failed\"}");
            }
        }
    }

    private final class DestructHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureAuthenticated(exchange, false)) return;
            long uid = getSessionUserId(exchange);
            String sessionUser = getSessionUser(exchange);
            if (uid <= 0 || sessionUser == null || databaseManager == null) {
                redirect(exchange, "/settings?error=" + encodeForQuery("Session expired."));
                return;
            }
            long mainAdminId = databaseManager.getMainAdminId().orElse(-1L);
            if (mainAdminId <= 0 || mainAdminId != uid) {
                WebActionLogger.log("DESTRUCT_DENIED", "user=" + sessionUser + " reason=not_main_admin ip=" + getClientIp(exchange));
                redirect(exchange, "/settings?error=" + encodeForQuery("Only the main admin can trigger destruction."));
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            String password = params.getOrDefault("password", "");
            String confirm = params.getOrDefault("confirm", "");
            if (!"DESTROY".equals(confirm)) {
                redirect(exchange, "/settings?error=" + encodeForQuery("Type DESTROY to confirm."));
                return;
            }
            Optional<DatabaseManager.UserRecord> userRec = databaseManager.getUserByUsername(sessionUser);
            if (userRec.isEmpty() || !WebAuth.verifyPassword(password, userRec.get().passwordHash())) {
                WebActionLogger.log("DESTRUCT_DENIED", "user=" + sessionUser + " reason=bad_password ip=" + getClientIp(exchange));
                redirect(exchange, "/settings?error=" + encodeForQuery("Main-admin password did not match."));
                return;
            }

            WebActionLogger.log("DESTRUCT_TRIGGERED", "user=" + sessionUser + " ip=" + getClientIp(exchange));
            logger.warning("[Destruct] Main admin '" + sessionUser + "' initiated total destruction.");
            // Respond first so the browser doesn't hang.
            redirect(exchange, "/login?message=" + encodeForQuery("NeoDash wiped. Setup will run on next start."));

            // Perform the wipe asynchronously so the HTTP response can flush.
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(400);
                    try { databaseManager.close(); } catch (Exception ignored) {}
                    String[] targets = {
                            System.getProperty("neodash_v2.db", "neodash_v2.db"),
                            System.getProperty("neodash.audit.db", "audit.db"),
                            System.getProperty("neodash.tasks.db", "scheduled_tasks.db"),
                            System.getProperty("neodash.setupFlag", "setup.completed"),
                            "neodash_backup.db"
                    };
                    for (String path : targets) {
                        try {
                            java.nio.file.Path p = java.nio.file.Path.of(path);
                            java.nio.file.Files.deleteIfExists(p);
                            // Also clean up SQLite journal/WAL siblings.
                            java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(path + "-journal"));
                            java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(path + "-wal"));
                            java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(path + "-shm"));
                        } catch (Exception ex) {
                            logger.warning("[Destruct] Failed to delete " + path + ": " + ex.getMessage());
                        }
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    scheduleRestartExit();
                }
            }, "neodash-destruct");
            t.setDaemon(true);
            t.start();
        }
    }

    private final class BridgeSecretCheckHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "{\"matches\":false}");
                return;
            }
            if (!ensureAuthenticated(exchange, true)) return;
            // The secret travels in the POST body (never in a URL that ends up in logs or history).
            Map<String, String> secretParams = parseFormData(
                    new String(readRequestBodyStrict(exchange, 16L * 1024L), StandardCharsets.UTF_8));
            String serverIdRaw = secretParams.get("server_id");
            String secret = secretParams.get("secret");
            String limiterKey = "bridge-secret|" + getSessionUserId(exchange);
            if (!bridgeSecretCheckLimiter.isAllowed(limiterKey)) {
                sendResponseWithStatus(exchange, 429, "{\"matches\":false}");
                return;
            }
            if (serverIdRaw == null || secret == null || secret.isBlank()) {
                sendResponseWithStatus(exchange, 400, "{\"matches\":false}");
                return;
            }
            long serverId;
            try { serverId = Long.parseLong(serverIdRaw.trim()); } catch (NumberFormatException e) {
                sendResponseWithStatus(exchange, 400, "{\"matches\":false}");
                return;
            }
            if (!ensureServerAccess(exchange, serverId, true)) return;
            Optional<DatabaseManager.ServerRecord> serverOpt = databaseManager == null
                    ? Optional.empty() : databaseManager.getServerById(serverId);
            if (serverOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404, "{\"matches\":false}");
                return;
            }
            boolean matches = checkSecretAgainstPluginConfig(serverOpt.get().pathToDir(), secret);
            if (!matches) {
                bridgeSecretCheckLimiter.recordFailure(limiterKey);
            }
            sendResponseWithStatus(exchange, 200, "{\"matches\":" + matches + "}");
        }
    }

    private final class MetricsApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendMetricsJson(exchange, 405, Map.of("success", false, "error", "Method Not Allowed"));
                return;
            }

            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0) {
                sendMetricsJson(exchange, 400, Map.of("success", false, "error", "Missing id"));
                return;
            }
            if (!ensureServerAccess(exchange, serverId, true)) {
                return;
            }

            Optional<DatabaseManager.ServerRecord> serverOpt = databaseManager.getServerById(serverId);
            if (serverOpt.isEmpty()) {
                sendMetricsJson(exchange, 404, Map.of("success", false, "error", "Server not found"));
                return;
            }

            DatabaseManager.ServerRecord server = serverOpt.get();
            ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshot(serverId, server);
            double cpu = Math.max(0.0d, snapshot.cpuUsage());
            boolean processRunning = isLocalServerProcessRunning(server);
            boolean tcpReachable = isTcpPortReachable(resolveProbeHost(server), server.port(), 1000);
            boolean online = snapshot.online() || tcpReachable || processRunning;
            MetricsCache.pushSample(serverId, cpu, snapshot.ramUsedMb());

            PlayerCounts players = snapshot.online() ? fetchPlayerCounts(server) : new PlayerCounts(0, 0);
            Map<String, Object> payload = new HashMap<>();
            payload.put("tps", snapshot.tps());
            payload.put("cpu", cpu);
            payload.put("ramUsed", snapshot.ramUsedMb());
            payload.put("ramMax", snapshot.ramMaxMb());
            payload.put("uptime", snapshot.uptime());
            payload.put("dashVersion", snapshot.dashVersion());
            payload.put("playersOnline", players.online());
            payload.put("playersMax", players.max());
            payload.put("processRunning", processRunning);
            payload.put("bridgeConnected", snapshot.online());
            payload.put("socketOnline", tcpReachable);
            payload.put("online", online);
            payload.put("status", online ? "online" : "offline");

            sendMetricsJson(exchange, 200, payload);
        }

        private void sendMetricsJson(HttpExchange exchange, int status, Object payload) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, status, gson.toJson(payload));
        }
    }

    private PlayerCounts fetchPlayerCounts(DatabaseManager.ServerRecord server) {
        if (server == null) {
            return new PlayerCounts(0, 0);
        }
        try {
            BridgeApiClient.BridgeResponse response = bridgeApiClient.get(server, "players", Duration.ofMillis(500)).join();
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return new PlayerCounts(0, 0);
            }
            String body = response.body();
            if (body == null || body.isBlank()) {
                return new PlayerCounts(0, 0);
            }

            JsonElement root = JsonParser.parseString(body);
            if (root.isJsonArray()) {
                JsonArray array = root.getAsJsonArray();
                return new PlayerCounts(array.size(), 0);
            }
            if (!root.isJsonObject()) {
                return new PlayerCounts(0, 0);
            }

            JsonObject object = root.getAsJsonObject();
            int playersOnline = firstInt(object,
                    "playersOnline", "online", "count", "current", "onlinePlayers");
            int playersMax = firstInt(object,
                    "playersMax", "maxPlayers", "max", "limit", "capacity");

            if (playersOnline <= 0 && object.has("players") && object.get("players").isJsonArray()) {
                playersOnline = object.getAsJsonArray("players").size();
            }
            if (playersOnline < 0) {
                playersOnline = 0;
            }
            if (playersMax < 0) {
                playersMax = 0;
            }
            return new PlayerCounts(playersOnline, playersMax);
        } catch (Exception ignored) {
            return new PlayerCounts(0, 0);
        }
    }

    private int firstInt(JsonObject object, String... keys) {
        for (String key : keys) {
            if (!object.has(key) || object.get(key).isJsonNull()) {
                continue;
            }
            try {
                JsonElement value = object.get(key);
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                    return value.getAsInt();
                }
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    return Integer.parseInt(value.getAsString().trim());
                }
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    private boolean isLocalServerProcessRunning(DatabaseManager.ServerRecord server) {
        if (server == null) {
            return false;
        }
        String runnerType = trimToEmpty(server.runnerType()).toUpperCase(Locale.ROOT);
        if (!"SCREEN".equals(runnerType)) {
            return false;
        }
        return isScreenSessionRunning(buildScreenSessionName(server.id(), server.name()));
    }

    private boolean isScreenSessionRunning(String sessionName) {
        if (sessionName == null || sessionName.isBlank()) {
            return false;
        }
        try {
            Process process = new ProcessBuilder("screen", "-ls")
                    .redirectErrorStream(true)
                    .start();
            String output;
            try (InputStream in = process.getInputStream()) {
                output = new String(readLimitedBytes(in, 1024 * 1024), StandardCharsets.UTF_8);
            }
            process.waitFor(2, TimeUnit.SECONDS);
            // Screen lists sessions as "<pid>.<sessionName>" — match the dot-prefixed name
            Pattern p = Pattern.compile("\\d+\\." + Pattern.quote(sessionName) + "(?:\\s|\\()");
            return p.matcher(output).find();
        } catch (Exception ex) {
            return false;
        }
    }

    private double estimateCpuPercent(double tps, boolean online) {
        if (!online) {
            return 0.0d;
        }
        double clampedTps = Math.max(0.0d, Math.min(20.0d, tps));
        return Math.max(0.0d, Math.min(100.0d, ((20.0d - clampedTps) / 20.0d) * 100.0d));
    }

    private record PlayerCounts(int online, int max) {
    }

    private final class FileSaveHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "{\"success\":false}");
                return;
            }

            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                serverId = serverIdFromQuery(exchange);
            }
            if (serverId <= 0) {
                sendResponseWithStatus(exchange, 400, "{\"success\":false,\"error\":\"Missing id\"}");
                return;
            }
            if (!ensureServerCapability(exchange, serverId, false, false, true, true)) {
                return;
            }

            String relPath = params.get("path");
            String content = params.get("content");
            if (relPath == null || content == null) {
                sendResponseWithStatus(exchange, 400, "{\"success\":false,\"error\":\"Missing parameters\"}");
                return;
            }

            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                sendResponseWithStatus(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }
            Path file = resolveSafePath(contextOpt.get().rootPath(), relPath);
            if (file == null) {
                sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Access denied\"}");
                return;
            }
            if (isProtectedLockFile(file)) {
                sendResponseWithStatus(exchange, 403, "{\"success\":false,\"error\":\"Protected lock file\"}");
                return;
            }

            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                if (Files.exists(file)) {
                    Files.copy(file, Path.of(file + ".bak"), StandardCopyOption.REPLACE_EXISTING);
                }
                Files.writeString(file, content, StandardCharsets.UTF_8);
                WebActionLogger.logFileEdit(relPath, getClientIp(exchange));
                sendResponse(exchange, "{\"success\":true}");
            } catch (Exception e) {
                sendResponseWithStatus(exchange, 500,
                        "{\"success\":false,\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
            }
        }
    }

    // ──────────────────── SSO / Bridge user handlers ────────────────────

    private final class WaitingRoomHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            Map<String, String> query = parseQueryParams(exchange.getRequestURI().getRawQuery());
            String user = query.getOrDefault("user", "");
            sendResponse(exchange, WaitingRoomPage.render(user));
        }
    }

    private final class BridgeUserApproveHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "");
                return;
            }
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }
            String actor = getSessionUser(exchange);
            if (!auth.isMainAdmin(actor)) {
                redirect(exchange, "/users?message=Only+the+main+admin+can+approve+bridge+users");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            String username = trimToEmpty(params.get("username"));
            String role = trimToEmpty(params.get("role"));
            if (role.isBlank()) {
                role = "USER";
            }
            if (username.isBlank()) {
                redirect(exchange, "/users?message=Missing+username");
                return;
            }
            WebAuth.AuthResult result = auth.approveBridgeUserSafe(actor, username, role);
            String msg = result.success()
                    ? "Bridge+user+" + SsoAuthHandler.encode(username) + "+approved"
                    : "Approve+failed:+" + SsoAuthHandler.encode(result.message());
            redirect(exchange, "/users?message=" + msg);
        }
    }

    private final class BridgeUserDenyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "");
                return;
            }
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }
            String actor = getSessionUser(exchange);
            if (!auth.isMainAdmin(actor)) {
                redirect(exchange, "/users?message=Only+the+main+admin+can+deny+bridge+users");
                return;
            }
            Map<String, String> params = parseFormData(
                    new String(readRequestBodyStrict(exchange, 1024L * 1024L), StandardCharsets.UTF_8));
            String username = trimToEmpty(params.get("username"));
            if (username.isBlank()) {
                redirect(exchange, "/users?message=Missing+username");
                return;
            }
            WebAuth.AuthResult result = auth.denyBridgeUserSafe(actor, username);
            String msg = result.success()
                    ? "Bridge+user+" + SsoAuthHandler.encode(username) + "+denied+and+removed"
                    : "Deny+failed:+" + SsoAuthHandler.encode(result.message());
            redirect(exchange, "/users?message=" + msg);
        }
    }

    private final class OperationsEvidenceHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            if (!ensureAnyWebPermission(exchange, true, "dash.web.audit.read", "dash.web.stats.read")) {
                return;
            }
            long serverId = serverIdFromQuery(exchange);
            if (serverId <= 0 || !ensureServerAccess(exchange, serverId, true)) {
                return;
            }
            DatabaseManager.ServerRecord selected = databaseManager.getServerById(serverId).orElse(null);
            if (selected == null) {
                sendResponseWithStatus(exchange, 404, "{\"success\":false,\"error\":\"Server not found\"}");
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Content-Disposition",
                    "attachment; filename=\"neodash-security-evidence-" + serverId + ".json\"");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            sendResponse(exchange, operationsManagerFor(selected).securityEvidenceJson(getSessionUser(exchange)));
        }
    }

    private final class ActionHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "");
                return;
            }

            byte[] requestBody = readRequestBodyOrReject(exchange, 1024L * 1024L);
            if (requestBody == null) {
                return;
            }
            Map<String, String> params = parseFormData(new String(requestBody, StandardCharsets.UTF_8));
            String action = params.get("action");
            String clientIp = getClientIp(exchange);

            if ("login".equals(action)) {
                if (HttpSecurity.isForeignLoginPost(exchange, configuredPublicPanelOrigin())) {
                    WebActionLogger.log("CSRF_BLOCKED", "login ip=" + clientIp);
                    exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                    sendResponseWithStatus(exchange, 403,
                            "<html><body><h1>403 Forbidden</h1><p>Cross-site request blocked.</p></body></html>");
                    return;
                }
                String username = params.getOrDefault("username", "");
                String password = params.getOrDefault("password", "");
                String ipBucket = dash.security.ClientIp.bucket(clientIp);
                String loginKey = ipBucket + "|" + username.trim();
                String nameKey = "user|" + username.trim();
                if (!loginRateLimiter.isAllowed(loginKey) || !loginIpRateLimiter.isAllowed(ipBucket)
                        || !loginUserRateLimiter.isAllowed(nameKey)) {
                    exchange.getResponseHeaders().set("Retry-After",
                            Long.toString(Math.max(Math.max(loginRateLimiter.retryAfterSeconds(loginKey),
                                    loginIpRateLimiter.retryAfterSeconds(ipBucket)), loginUserRateLimiter.retryAfterSeconds(nameKey))));
                    sendResponseWithStatus(exchange, 429,
                            renderLoginPageWithError("Login temporarily unavailable. Try again later."));
                    return;
                }
                // Oversized passwords are rejected before any hashing work is done.
                Optional<WebAuth.AuthResult> authResult = auth == null || password.length() > 1024
                        ? Optional.empty()
                        : auth.authenticate(username, password);
                if (authResult.isPresent()) {
                    loginRateLimiter.recordSuccess(loginKey);
                    if (!twoFactor.usable()) {
                        // Fail closed: treating everybody as "no 2FA" would be a bypass. The console can reset the store.
                        WebActionLogger.log("LOGIN_BLOCKED_2FA_STORE", "user=" + username + " problem="
                                + twoFactor.loadProblem() + " from " + clientIp);
                        redirect(exchange, "/login?error=2fa_unavailable");
                        return;
                    }
                    String twoFactorTicket = twoFactor.beginLogin(username);
                    if (twoFactorTicket != null) {
                        // Password correct, second step pending: no session until the code or passkey is accepted.
                        sendTwoFactorPage(exchange, twoFactorTicket, null, 200);
                        return;
                    }
                    setSession(exchange, authResult.get().userId(), username);
                    warmServerStatesForUser(authResult.get().userId());
                    WebActionLogger.logLogin(username, clientIp);
                    redirect(exchange, landingAfterLogin(username));
                    return;
                }
                loginRateLimiter.recordFailure(loginKey);
                loginIpRateLimiter.recordFailure(ipBucket);
                loginUserRateLimiter.recordFailure(nameKey);
                WebActionLogger.log("LOGIN_FAILED", "User '" + username + "' failed from " + clientIp);
                sendResponse(exchange, renderLoginPageWithError("Invalid credentials"));
                return;
            }

            if ("login_2fa".equals(action)) {
                String ticket = params.get("ticket");
                dash.mfa.TwoFactorService.Outcome outcome = twoFactor.submitCode(ticket, params.get("code"), clientIp);
                switch (outcome.status()) {
                    case OK -> {
                        completeTwoFactorLogin(exchange, outcome.user(), outcome.usedRecoveryCode() ? "recovery_code" : "totp");
                        redirect(exchange, landingAfterLogin(outcome.user()));
                    }
                    case WRONG -> sendTwoFactorPage(exchange, ticket, "wrong", 200);
                    case LOCKED -> {
                        exchange.getResponseHeaders().set("Retry-After", "600");
                        sendTwoFactorPage(exchange, ticket, "locked", 429);
                    }
                    default -> redirect(exchange, "/login?error=2fa_expired");
                }
                return;
            }

            if ("logout".equals(action)) {
                cleanupKnownBridgeSessions(getSessionUserId(exchange));
                clearSession(exchange);
                WebActionLogger.logLogout(clientIp);
                redirect(exchange, "/login");
                return;
            }

            if (!ensureAuthenticated(exchange, false)) {
                return;
            }

            // Required 2FA not set up yet (grace over): only logout and the security page work.
            if (twoFactorEnforced(getSessionUser(exchange))) {
                redirect(exchange, "/security");
                return;
            }

            // Feature modules: a module action goes through the module gate; an unknown name continues below.
            if (featureHttp.handleAction(exchange, params, safeReturnTarget(params.get("return_to")))) {
                return;
            }

            if (action != null && action.startsWith("intel_")) {
                if (!ensureWebPermission(exchange, "dash.web.intelligence.write", false)) {
                    return;
                }
                if (action.startsWith("intel_jit_")
                        && !ensureWebPermission(exchange, "dash.web.users.manage", false)) {
                    return;
                }
                // Dual control only means something if a single operator cannot switch the rules off:
                // creating, changing or deleting guardrails is reserved for the Main-Admin.
                if (("intel_guardrail_save".equals(action) || "intel_guardrail_delete".equals(action))
                        && !auth.isMainAdmin(getSessionUser(exchange))) {
                    WebActionLogger.log("ACTION_GUARDRAIL", "action=" + action + " actor=" + getSessionUser(exchange)
                            + " result=main_admin_required");
                    redirect(exchange, intelligenceRedirect(serverIdFromParams(params), action,
                            "Only the Main-Admin can change guardrails."));
                    return;
                }
                long intelligenceServerId = serverIdFromParams(params);
                if (intelligenceServerId <= 0 || !ensureServerAccess(exchange, intelligenceServerId, false)) {
                    return;
                }
                DatabaseManager.ServerRecord selected = databaseManager.getServerById(intelligenceServerId)
                        .orElse(null);
                if (selected == null) {
                    sendResponseWithStatus(exchange, 404, "Server not found.");
                    return;
                }
                IntelligenceManager manager = intelligenceManagerFor(selected);
                if (shouldApplyGuardrails(action) && manager.hasMatchingGuardrail(action)) {
                    IntelligenceManager.GuardDecision decision = manager.authorizeAction(
                            action,
                            getSessionUser(exchange),
                            params.get("reason"),
                            intelligenceRuntimeMetrics(selected).players(),
                            params);
                    if (!decision.allowed()) {
                        WebActionLogger.log("ACTION_GUARDRAIL",
                                "server=" + intelligenceServerId + " action=" + action + " result=" + decision.message());
                        if (sendGuardrailChallengeIfNeeded(exchange, decision, params)) {
                            return;
                        }
                        redirect(exchange, intelligenceRedirect(intelligenceServerId, action, decision.message()));
                        return;
                    }
                }
                handleIntelligenceAction(exchange, selected, manager, params, clientIp);
                return;
            }

            if (action != null && action.startsWith("operations_")) {
                redirect(exchange, "/intelligence?message="
                        + encodeForQuery("Operations was removed in NeoDash 2.4."));
                return;
            }

            if (action != null && action.startsWith("operations_")) {
                if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                    return;
                }
                long operationsServerId = serverIdFromParams(params);
                if (operationsServerId <= 0 || !ensureServerAccess(exchange, operationsServerId, false)) {
                    return;
                }
                DatabaseManager.ServerRecord selected = databaseManager.getServerById(operationsServerId)
                        .orElse(null);
                if (selected == null) {
                    sendResponseWithStatus(exchange, 404, "Server not found.");
                    return;
                }
                IntelligenceManager guardrails = intelligenceManagerFor(selected);
                if (guardrails.hasMatchingGuardrail(action)) {
                    IntelligenceManager.GuardDecision decision = guardrails.authorizeAction(
                            action,
                            getSessionUser(exchange),
                            params.get("reason"),
                            intelligenceRuntimeMetrics(selected).players(),
                            params);
                    if (!decision.allowed()) {
                        if (sendGuardrailChallengeIfNeeded(exchange, decision, params)) {
                            return;
                        }
                        redirect(exchange, "/operations?id=" + operationsServerId + "&message="
                                + encodeForQuery(decision.message()));
                        return;
                    }
                }
                handleOperationsAction(exchange, operationsServerId, params, clientIp);
                return;
            }

            // Global actions (not server-scoped)
            if ("task_add".equals(action) || "task_toggle".equals(action) || "task_delete".equals(action)) {
                // Same right the page uses to show the controls (it used to be settings.write here).
                if (!ensureWebPermission(exchange, "dash.web.tasks.write", false)) {
                    return;
                }
                String taskError = handleScheduledTaskAction(action, params, clientIp,
                        auth != null && auth.isMainAdmin(getSessionUser(exchange)));
                redirect(exchange, taskError == null ? "/scheduled-tasks"
                        : "/scheduled-tasks?message=" + encodeForQuery(taskError));
                return;
            }
            if ("save_plugin_settings".equals(action)) {
                if (!ensureWebPermission(exchange, "dash.web.settings.write", false)) {
                    return;
                }
                handleSavePluginSettings(params, exchange, clientIp);
                redirect(exchange, "/plugin-settings?message=Settings+saved");
                return;
            }

            long serverId = serverIdFromParams(params);
            if (serverId <= 0) {
                String referer = exchange.getRequestHeaders().getFirst("Referer");
                if (referer != null && referer.contains("id=")) {
                    String after = referer.substring(referer.indexOf("id=") + 3);
                    String idRaw = after.contains("&") ? after.substring(0, after.indexOf('&')) : after;
                    serverId = parseServerId(idRaw);
                }
            }

            if (serverId <= 0 && !"logout".equals(action)) {
                sendResponseWithStatus(exchange, 400,
                        Nd.errorPage("Missing id parameter."));
                return;
            }

            if (serverId > 0 && !ensureServerAccess(exchange, serverId, false)) {
                return;
            }

            DatabaseManager.ServerRecord guardrailServer = databaseManager.getServerById(serverId).orElse(null);
            if (guardrailServer != null && shouldApplyGuardrails(action)) {
                IntelligenceManager guardrails = intelligenceManagerFor(guardrailServer);
                if (guardrails.hasMatchingGuardrail(action)) {
                    IntelligenceManager.GuardDecision decision = guardrails.authorizeAction(
                            action,
                            getSessionUser(exchange),
                            params.get("reason"),
                            intelligenceRuntimeMetrics(guardrailServer).players(),
                            params);
                    if (!decision.allowed()) {
                        if (sendGuardrailChallengeIfNeeded(exchange, decision, params)) {
                            return;
                        }
                        redirect(exchange, "/server?id=" + serverId + "&message=" + encodeForQuery(decision.message()));
                        return;
                    }
                }
            }

            switch (action == null ? "" : action) {
                case "command" -> {
                    if (!ensureServerCapability(exchange, serverId, false, true, false, false)) {
                        return;
                    }
                    String cmd = params.get("cmd");
                    if (cmd != null && !cmd.isBlank()) {
                        long finalServerId = serverId;
                        actionExecutor.submit(() -> runServerCommandAction(finalServerId, cmd, "COMMAND", cmd, clientIp));
                    }
                }
                case "start" -> {
                    if (!ensureServerCapability(exchange, serverId, true, false, false, false)) {
                        return;
                    }
                    long finalServerId = serverId;
                    actionExecutor.submit(
                            () -> runRunnerAction(finalServerId, ServerProcessRunner::start, "START", "start issued", clientIp));
                }
                case "stop" -> {
                    if (!ensureServerCapability(exchange, serverId, true, false, false, false)) {
                        return;
                    }
                    long finalServerId = serverId;
                    actionExecutor.submit(
                            () -> runServerCommandAction(finalServerId, "stop", "STOP", "stop issued", clientIp));
                }
                case "restart" -> {
                    if (!ensureServerCapability(exchange, serverId, true, false, false, false)) {
                        return;
                    }
                    long finalServerId = serverId;
                    actionExecutor.submit(
                            () -> runServerCommandAction(finalServerId, "restart", "RESTART", "restart issued", clientIp));
                }
                case "kill" -> {
                    if (!ensureServerCapability(exchange, serverId, true, false, false, false)) {
                        return;
                    }
                    long finalServerId = serverId;
                    actionExecutor.submit(
                            () -> {
                                pendingRestarts.remove(finalServerId);
                                runRunnerAction(finalServerId, ServerProcessRunner::kill, "KILL", "kill issued", clientIp);
                            });
                }
                case "file_delete" -> {
                    if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                        return;
                    }
                    String relPath = params.get("path");
                    if (relPath != null && !relPath.isBlank()) {
                        deleteFileOrDirectory(serverId, relPath, clientIp);
                    }
                }
                case "file_rename" -> {
                    if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                        return;
                    }
                    String relPath = params.get("path");
                    String newName = params.get("new_name");
                    if (relPath != null && newName != null) {
                        renamePath(serverId, relPath, newName, clientIp);
                    }
                }
                case "file_mkdir" -> {
                    if (!ensureServerCapability(exchange, serverId, false, false, true, false)) {
                        return;
                    }
                    String relPath = params.get("path");
                    if (relPath != null && !relPath.isBlank()) {
                        createDirectory(serverId, relPath, clientIp);
                    }
                }
                default -> appendConsoleLine(serverId, "[NeoDash] Unsupported action: " + action);
            }

            String referer = exchange.getRequestHeaders().getFirst("Referer");
            String redirectTarget = switch (action == null ? "" : action) {
                case "start" -> "/server?id=" + serverId + "&processRunning=1&startupLog=1";
                case "restart" -> "/server?id=" + serverId + "&processRunning=1&startupLog=1&restart=1";
                case "stop" -> "/server?id=" + serverId;
                default -> referer == null || referer.isBlank() ? "/" : referer;
            };
            redirect(exchange, redirectTarget);
        }
    }

    @FunctionalInterface
    private interface ServerIOAction {
        void run(ServerProcessRunner runner) throws Exception;
    }

    private OperationsManager operationsManagerFor(DatabaseManager.ServerRecord server) {
        if (server == null) {
            throw new IllegalArgumentException("Server is required.");
        }
        return operationsManagers.computeIfAbsent(server.id(), ignored -> {
            Path root = resolveHostPath(server.pathToDir());
            Path data = root.resolve(".neodash").resolve("operations").toAbsolutePath().normalize();
            String platform = inferMaintenanceServerType(server, root);
            return new OperationsManager(data, root, platform);
        });
    }

    private IntelligenceManager intelligenceManagerFor(DatabaseManager.ServerRecord server) {
        if (server == null) {
            throw new IllegalArgumentException("Server is required.");
        }
        return intelligenceManagers.computeIfAbsent(server.id(), ignored -> {
            Path root = resolveHostPath(server.pathToDir());
            Path data = intelligenceDataRoot.resolve("servers").resolve(Long.toString(server.id())).normalize();
            String platform = inferMaintenanceServerType(server, root);
            return new IntelligenceManager(data, root, platform);
        });
    }

    private List<IntelligencePage.ServerOption> intelligenceServerOptions(
            List<DatabaseManager.ServerRecord> servers) {
        if (servers == null || servers.isEmpty()) return List.of();
        List<IntelligencePage.ServerOption> rows = new ArrayList<>();
        for (DatabaseManager.ServerRecord item : servers) {
            boolean online = ServerStateCache.getSnapshot(item.id(), item).online()
                    || isLocalServerProcessRunning(item);
            rows.add(new IntelligencePage.ServerOption(item.id(), item.name(), online));
        }
        return List.copyOf(rows);
    }

    private IntelligencePage.RuntimeMetrics intelligenceRuntimeMetrics(DatabaseManager.ServerRecord selected) {
        if (selected == null) return IntelligencePage.RuntimeMetrics.offline();
        ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshotBlocking(
                selected.id(), selected, 350L);
        double tps = snapshot.tps();
        double mspt = 0.0d;
        try {
            BridgeApiClient.StatsSnapshot live = bridgeApiClient.fetchStats(selected).get(500L, TimeUnit.MILLISECONDS);
            if (live != null) {
                tps = live.tps();
                mspt = live.mspt();
            }
        } catch (Exception ignored) {
        }
        boolean online = snapshot.online() || isLocalServerProcessRunning(selected);
        PlayerCounts players = snapshot.online() ? fetchPlayerCounts(selected) : new PlayerCounts(0, 0);
        return new IntelligencePage.RuntimeMetrics(online, tps, mspt, snapshot.ramUsedMb(), players.online());
    }

    private List<IntelligenceManager.SearchHit> fleetIntelligenceSearch(
            List<DatabaseManager.ServerRecord> servers, String rawQuery) {
        String query = trimToEmpty(rawQuery);
        if (query.isBlank() || servers == null || servers.isEmpty()) return List.of();
        List<IntelligenceManager.SearchHit> rows = new ArrayList<>();
        for (DatabaseManager.ServerRecord item : servers.stream().limit(50).toList()) {
            try {
                for (IntelligenceManager.SearchHit hit : intelligenceManagerFor(item).universalSearch(query, 60)) {
                    rows.add(new IntelligenceManager.SearchHit(hit.type(), hit.title(), hit.reference(),
                            item.name(), hit.score()));
                }
            } catch (RuntimeException ex) {
                logger.fine("Fleet search skipped server " + item.id() + ": " + ex.getMessage());
            }
        }
        rows.sort(Comparator.comparingInt(IntelligenceManager.SearchHit::score).reversed()
                .thenComparing(IntelligenceManager.SearchHit::server)
                .thenComparing(IntelligenceManager.SearchHit::title));
        return List.copyOf(rows.stream().limit(120).toList());
    }

    private List<IntelligenceManager.PlayerIdentity> fleetPlayerIdentities(
            List<DatabaseManager.ServerRecord> servers, String rawQuery) {
        String query = trimToEmpty(rawQuery);
        if (query.isBlank() || servers == null || servers.isEmpty()) return List.of();
        Map<String, IdentityAccumulator> merged = new LinkedHashMap<>();
        for (DatabaseManager.ServerRecord item : servers.stream().limit(50).toList()) {
            try {
                for (IntelligenceManager.PlayerIdentity identity : intelligenceManagerFor(item)
                        .searchPlayerIdentities(query, 60)) {
                    if (identity.uuid().isBlank()) continue;
                    IdentityAccumulator value = merged.computeIfAbsent(identity.uuid().toLowerCase(Locale.ROOT),
                            ignored -> new IdentityAccumulator(identity.uuid(), identity.name()));
                    value.merge(identity, item.name());
                }
            } catch (RuntimeException ex) {
                logger.fine("Fleet identity search skipped server " + item.id() + ": " + ex.getMessage());
            }
        }
        return merged.values().stream()
                .map(IdentityAccumulator::snapshot)
                .sorted(Comparator.comparingLong(IntelligenceManager.PlayerIdentity::lastJoin).reversed())
                .limit(100)
                .toList();
    }

    private boolean shouldApplyGuardrails(String action) {
        return action != null && !action.isBlank()
                && !action.startsWith("intel_guardrail_")
                && !action.startsWith("intel_approval_");
    }

    /**
     * Applies a server's guardrails (player limit, backup age, maintenance window, reason, dual control) to a
     * mutating route that does not go through /action, so the same operation cannot bypass the rules via a direct
     * route. Returns true when the operation may proceed; otherwise a response has been sent. The reason prompt
     * only works through /action, so direct routes just report the block.
     */
    private boolean enforceGuardrail(HttpExchange exchange, long serverId, String action,
            Map<String, String> params, boolean json, String redirectBase) throws IOException {
        if (serverId <= 0 || databaseManager == null || !shouldApplyGuardrails(action)) {
            return true;
        }
        DatabaseManager.ServerRecord server = databaseManager.getServerById(serverId).orElse(null);
        if (server == null) {
            return true;
        }
        IntelligenceManager manager = intelligenceManagerFor(server);
        if (!manager.hasMatchingGuardrail(action)) {
            return true;
        }
        Map<String, String> payload = params == null ? Map.of() : params;
        IntelligenceManager.GuardDecision decision = manager.authorizeAction(action, getSessionUser(exchange),
                payload.get("reason"), intelligenceRuntimeMetrics(server).players(), payload);
        if (decision.allowed()) {
            return true;
        }
        WebActionLogger.log("ACTION_GUARDRAIL", "server=" + serverId + " action=" + action
                + " result=" + decision.message());
        String message = decision.message() == null ? "Blocked by guardrail." : decision.message();
        if (json) {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            sendResponseWithStatus(exchange, 409, "{\"success\":false,\"error\":\"" + escapeJson(message) + "\"}");
        } else {
            redirect(exchange, redirectBase + (redirectBase.contains("?") ? "&" : "?")
                    + "message=" + encodeForQuery(message));
        }
        return false;
    }

    private boolean sendGuardrailChallengeIfNeeded(HttpExchange exchange,
                                                    IntelligenceManager.GuardDecision decision,
                                                    Map<String, String> params) throws IOException {
        String reason = params.get("reason");
        if (reason != null && !reason.isBlank()) {
            return false;
        }
        String message = decision.message() == null ? "" : decision.message();
        if (!message.toLowerCase(Locale.ROOT).contains("reason is required")) {
            return false;
        }

        exchange.getResponseHeaders().set("X-Dash-Reason-Required", "1");
        String requestedWith = exchange.getRequestHeaders().getFirst("X-Requested-With");
        if (requestedWith != null && requestedWith.toLowerCase(Locale.ROOT).endsWith("-mutation")) {
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            sendResponseWithStatus(exchange, 428, message);
        } else {
            sendResponseWithStatus(exchange, 428, GuardrailChallengePage.render(message, params));
        }
        return true;
    }

    private void handleIntelligenceAction(HttpExchange exchange, DatabaseManager.ServerRecord selected,
            IntelligenceManager manager, Map<String, String> params, String clientIp) throws IOException {
        String action = params.getOrDefault("action", "");
        String actor = getSessionUser(exchange);
        String message;
        try {
            switch (action) {
                case "intel_shadow_start" -> message = manager.startShadowBootLab(actionExecutor, actor);
                case "intel_state_capture" -> message = manager.captureState(params.get("label"), actor);
                case "intel_state_restore" -> message = manager.restoreState(params.get("snapshot_id"), actor);
                case "intel_performance_sample" -> {
                    IntelligencePage.RuntimeMetrics live = intelligenceRuntimeMetrics(selected);
                    message = manager.recordPerformance(live.tps(), live.mspt(), live.memoryMb(), live.players(),
                            params.get("label"));
                }
                case "intel_safe_quarantine" -> message = manager.quarantineArtifact(params.get("artifact"), actor);
                case "intel_safe_restore" -> message = manager.restoreQuarantinedArtifact(params.get("quarantine_id"));
                case "intel_backup_restore" -> message = manager.restoreBackupEntry(
                        params.get("backup"), params.get("entry"), actor);
                case "intel_guardrail_save" -> message = manager.saveGuardrail(
                        params.get("action_pattern"),
                        parseIntOr(params.get("max_players"), -1),
                        isChecked(params, "require_backup"),
                        parseIntOr(params.get("quiet_start"), -1),
                        parseIntOr(params.get("quiet_end"), -1),
                        isChecked(params, "require_reason"),
                        isChecked(params, "dual_control"));
                case "intel_guardrail_delete" -> message = manager.deleteGuardrail(params.get("guardrail_id"));
                case "intel_support_create" -> message = manager.createSupportCase(
                        params.get("type"), params.get("player"), params.get("subject"), params.get("message"), actor);
                case "intel_support_update" -> message = manager.updateSupportCase(
                        params.get("case_id"), params.get("status"), params.get("owner"));
                case "intel_support_reply" -> message = manager.addSupportReply(
                        params.get("case_id"), actor, params.get("message"), isChecked(params, "public_reply"));
                case "intel_jit_grant" -> message = fleetIntelligenceManager.grantTemporaryAccess(
                        params.get("username"), params.get("permission"), parseIntOr(params.get("minutes"), 0), actor);
                case "intel_jit_revoke" -> message = fleetIntelligenceManager.revokeTemporaryAccess(
                        params.get("grant_id"), actor);
            case "intel_approval_decide" -> {
                String decision = params.getOrDefault("decision", "");
                message = Set.of("approve", "reject").contains(decision)
                        ? manager.decideApproval(params.get("approval_id"), actor, "approve".equals(decision))
                        : "Unsupported approval decision.";
            }
                case "intel_retention_save" -> message = manager.saveRetentionPolicy(
                        parseIntOr(params.get("log_days"), 0),
                        parseIntOr(params.get("backup_days"), 0),
                        parseIntOr(params.get("crash_days"), 0),
                        parseIntOr(params.get("keep_min_backups"), 0), actor);
                case "intel_retention_apply" -> message = manager.applyRetention(actor);
                case "intel_config_update" -> message = manager.updateConfigScalar(
                        params.get("path"), params.get("key"), params.get("value"), actor);
                case "intel_service_sample" -> {
                    IntelligencePage.RuntimeMetrics live = intelligenceRuntimeMetrics(selected);
                    message = manager.recordServiceSample(live.online(), live.tps(), live.mspt());
                }
                case "intel_war_create" -> message = manager.createWarRoom(
                        params.get("title"), params.get("severity"), params.get("summary"), actor);
                case "intel_war_update" -> message = manager.addWarRoomUpdate(
                        params.get("room_id"), actor, params.get("message"), params.get("kind"),
                        isChecked(params, "publish"));
                case "intel_war_close" -> message = manager.closeWarRoom(
                        params.get("room_id"), actor, params.get("resolution"));
                case "intel_status_update" -> message = manager.updateStatusComponent(
                        params.get("component"), params.get("status"), params.get("message"), actor);
                case "intel_status_notice" -> message = manager.postStatusNotice(
                        params.get("status"), params.get("title"), params.get("message"), isChecked(params, "apply_overall"), actor);
                case "intel_status_notice_delete" -> message = manager.deleteStatusNotice(params.get("notice_id"));
                case "intel_status_override" -> message = manager.setStatusOverride(
                        params.get("status"), params.get("message"), actor);
                case "intel_status_component_delete" -> message = manager.deleteStatusComponent(params.get("component"));
                case "intel_status_unpublish" -> message = manager.unpublishIncident(params.get("room_id"));
                default -> message = "Unsupported intelligence action.";
            }
        } catch (Exception ex) {
            logger.warning("Intelligence action failed safely: " + ex.getMessage());
            message = "Intelligence action failed safely: "
                    + (ex.getMessage() == null ? "internal error" : ex.getMessage());
        }
        WebActionLogger.log("INTELLIGENCE", "server=" + selected.id() + " action=" + action
                + " actor=" + actor + " ip=" + clientIp);
        redirect(exchange, intelligenceRedirect(selected.id(), action, message));
    }

    private String intelligenceRedirect(long serverId, String action, String message) {
        return "/intelligence?id=" + serverId + "&tab=" + intelligenceTabForAction(action) + "&message="
                + encodeForQuery(message == null ? "" : message);
    }

    private String intelligenceTabForAction(String action) {
        if (action == null) return "lab";
        if (action.startsWith("intel_state_") || action.startsWith("intel_performance_")) return "change";
        if (action.startsWith("intel_support_")) return "players";
        if (action.startsWith("intel_guardrail_") || action.startsWith("intel_jit_")
                || action.startsWith("intel_approval_") || action.startsWith("intel_retention_")
                || action.startsWith("intel_config_")) return "policy";
        if (action.startsWith("intel_service_")) return "reliability";
        if (action.startsWith("intel_war_") || action.startsWith("intel_status_")) return "response";
        return "lab";
    }

    private OperationsManager.PlayerEvidence fleetPlayerEvidence(long serverId, OperationsManager manager,
            String playerName) {
        String player = trimToEmpty(playerName);
        OperationsManager.PlayerEvidence base = manager.playerEvidence(player);
        if (player.isBlank()) return base;
        StaffWorkflowManager.ServerWorkflow workflow = staffWorkflowManager.forServer(serverId, 1000);
        int notes = 0;
        int tickets = 0;
        long latest = base.latestActivity();
        for (StaffWorkflowManager.StaffNote note : workflow.notes()) {
            if (player.equalsIgnoreCase(note.targetPlayer())) {
                notes++;
                latest = Math.max(latest, note.timestamp());
            }
        }
        for (StaffWorkflowManager.StaffTicket ticket : workflow.tickets()) {
            if (player.equalsIgnoreCase(ticket.targetPlayer())) {
                tickets++;
                latest = Math.max(latest, ticket.updatedAt());
            }
        }
        return new OperationsManager.PlayerEvidence(player, tickets, notes, base.incidents(), latest);
    }

    private void handleOperationsAction(HttpExchange exchange, long serverId, Map<String, String> params,
            String clientIp) throws IOException {
        DatabaseManager.ServerRecord selected = databaseManager.getServerById(serverId).orElse(null);
        if (selected == null) {
            sendResponseWithStatus(exchange, 404, "Server not found.");
            return;
        }
        OperationsManager manager = operationsManagerFor(selected);
        String action = params.getOrDefault("action", "");
        String actor = getSessionUser(exchange);
        String tab = "overview";
        String message;
        try {
            switch (action) {
                case "operations_plan_create" -> {
                    tab = "planner";
                    message = manager.createPlan(params.get("title"), params.get("change_type"),
                            params.get("scheduled_at"), params.get("details"), actor);
                }
                case "operations_plan_prepare" -> {
                    tab = "planner";
                    ServerContext context = resolveServerContext(serverId)
                            .orElseThrow(() -> new IOException("Server context is unavailable."));
                    Path backup = createMaintenanceBackup(context, "all", "local");
                    message = manager.preparePlan(params.get("plan_id"), backup.getFileName().toString());
                }
                case "operations_plan_status" -> {
                    tab = "planner";
                    message = manager.updatePlanStatus(params.get("plan_id"), params.get("status"));
                }
                case "operations_incident_create" -> {
                    tab = "incidents";
                    message = manager.createIncident(params.get("title"), params.get("severity"),
                            params.get("summary"), actor);
                }
                case "operations_incident_close" -> {
                    tab = "incidents";
                    message = manager.closeIncident(params.get("incident_id"), params.get("resolution"), actor);
                }
                case "operations_handover_create" -> message = manager.createHandover(params.get("summary"), actor);
                case "operations_handover_ack" -> message = manager.acknowledgeHandover(params.get("handover_id"), actor);
                case "operations_drift_baseline" -> {
                    tab = "recovery";
                    message = manager.saveDriftBaseline();
                }
                case "operations_restore_drill" -> {
                    tab = "recovery";
                    message = manager.runRestoreDrill(params.get("backup"));
                }
                case "operations_alert_ack" -> message = manager.acknowledgeAlert(params.get("signature"));
                case "operations_capacity_sample" -> {
                    tab = "recovery";
                    message = manager.recordCapacity(true);
                }
                case "operations_recipe_create" -> {
                    tab = "automation";
                    message = activateOperationsRecipe(serverId, manager, params);
                }
                case "operations_recipe_toggle" -> {
                    tab = "automation";
                    message = toggleOperationsRecipe(serverId, manager, params);
                }
                case "operations_secret_rotate" -> {
                    tab = "security";
                    if (!auth.isMainAdmin(actor)) {
                        message = "Only the main admin can rotate bridge secrets.";
                    } else {
                        message = rotateBridgeSecret(selected, manager, params.get("fingerprint"),
                                params.get("confirmation"));
                    }
                }
                default -> message = "Unsupported operations action.";
            }
        } catch (Exception ex) {
            logger.warning("Operations action failed for server #" + serverId + ": " + ex.getMessage());
            message = "Operation failed safely: " + (ex.getMessage() == null ? "internal error" : ex.getMessage());
        }
        WebActionLogger.log("FLEET_OPERATIONS",
                "serverId=" + serverId + " action=" + action + " actor=" + actor + " from " + clientIp);
        redirect(exchange, "/operations?id=" + serverId + "&tab=" + tab + "&message=" + encodeForQuery(message));
    }

    private String activateOperationsRecipe(long serverId, OperationsManager manager, Map<String, String> params) {
        if (scheduler == null) return "Scheduler service is unavailable.";
        String recipe = trimToEmpty(params.get("recipe")).toLowerCase(Locale.ROOT);
        if (!Set.of("daily_backup", "nightly_restart", "hourly_save", "maintenance_notice").contains(recipe)) {
            return "Unsupported automation recipe.";
        }
        int interval;
        try {
            interval = Integer.parseInt(params.getOrDefault("interval", "0"));
        } catch (NumberFormatException ex) {
            return "Interval must be a number between 1 and 10080 minutes.";
        }
        if (interval < 1 || interval > 10080) return "Interval must be between 1 and 10080 minutes.";
        String payload = trimToEmpty(params.get("payload"));
        if ("maintenance_notice".equals(recipe) && payload.isBlank()) {
            payload = "Scheduled maintenance begins soon.";
        }
        String result = manager.recordAutomation(recipe, interval, payload, -1, true);
        if (!result.toLowerCase(Locale.ROOT).contains("activated")) return result;
        OperationsManager.Automation automation = manager.snapshot().automations().stream()
                .filter(item -> item.recipe().equals(recipe))
                .findFirst()
                .orElse(null);
        if (automation == null) return "Automation was saved but could not be scheduled.";
        scheduleOperationsAutomation(serverId, automation);
        return result;
    }

    private String toggleOperationsRecipe(long serverId, OperationsManager manager, Map<String, String> params) {
        OperationsManager.Automation automation = manager.findAutomation(params.get("automation_id")).orElse(null);
        if (automation == null) return "Automation recipe not found.";
        boolean enabled = Boolean.parseBoolean(params.getOrDefault("enabled", "false"));
        String key = operationsScheduleKey(serverId, automation.id());
        ScheduledFuture<?> current = operationsSchedules.remove(key);
        if (current != null) current.cancel(false);
        String result = manager.setAutomationEnabled(automation.id(), enabled);
        if (enabled) {
            scheduleOperationsAutomation(serverId, new OperationsManager.Automation(
                    automation.id(), automation.recipe(), automation.intervalMinutes(), automation.payload(),
                    automation.taskId(), true, automation.createdAt()));
        }
        return result;
    }

    private void restoreOperationsAutomations() {
        if (scheduler == null || databaseManager == null) return;
        for (DatabaseManager.ServerRecord server : databaseManager.listServers()) {
            try {
                OperationsManager manager = operationsManagerFor(server);
                for (OperationsManager.Automation automation : manager.snapshot().automations()) {
                    if (automation.enabled()) scheduleOperationsAutomation(server.id(), automation);
                }
            } catch (Exception ex) {
                logger.warning("Could not restore operations automations for server #" + server.id() + ": " + ex.getMessage());
            }
        }
    }

    private void scheduleOperationsAutomation(long serverId, OperationsManager.Automation automation) {
        if (scheduler == null || automation == null || !automation.enabled()) return;
        String key = operationsScheduleKey(serverId, automation.id());
        ScheduledFuture<?> old = operationsSchedules.remove(key);
        if (old != null) old.cancel(false);
        long interval = Math.max(1L, automation.intervalMinutes());
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
                () -> executeOperationsRecipe(serverId, automation), interval, interval, TimeUnit.MINUTES);
        operationsSchedules.put(key, future);
    }

    private void executeOperationsRecipe(long serverId, OperationsManager.Automation automation) {
        try {
            switch (automation.recipe()) {
                case "daily_backup" -> {
                    ServerContext context = resolveServerContext(serverId)
                            .orElseThrow(() -> new IOException("Server context is unavailable."));
                    createMaintenanceBackup(context, "all", "local");
                }
                case "nightly_restart" -> runServerCommandAction(serverId, "restart", "AUTOMATION_RESTART",
                        "operations recipe " + automation.id(), "scheduler");
                case "hourly_save" -> runServerCommandAction(serverId, "save-all", "AUTOMATION_SAVE",
                        "operations recipe " + automation.id(), "scheduler");
                case "maintenance_notice" -> runServerCommandAction(serverId,
                        "say " + (automation.payload().isBlank() ? "Scheduled maintenance begins soon." : automation.payload()),
                        "AUTOMATION_NOTICE", "operations recipe " + automation.id(), "scheduler");
                default -> throw new IllegalArgumentException("Unsupported operations recipe.");
            }
            WebActionLogger.log("OPERATIONS_RECIPE_RUN",
                    "serverId=" + serverId + " recipe=" + automation.recipe() + " id=" + automation.id());
        } catch (Exception ex) {
            logger.warning("Operations recipe failed for server #" + serverId + ": " + ex.getMessage());
            WebActionLogger.log("OPERATIONS_RECIPE_FAILED",
                    "serverId=" + serverId + " recipe=" + automation.recipe() + " error=" + ex.getMessage());
        }
    }

    private String operationsScheduleKey(long serverId, String automationId) {
        return serverId + ":" + trimToEmpty(automationId);
    }

    private String rotateBridgeSecret(DatabaseManager.ServerRecord selected, OperationsManager manager,
            String suppliedFingerprint, String confirmation) throws IOException {
        if (selected == null || manager == null) return "Server context is unavailable.";
        if (!"ROTATE".equals(confirmation)) return "Type ROTATE exactly to confirm.";
        String currentSecret = trimToEmpty(selected.bridgeSecret());
        if (currentSecret.isBlank()) return "The selected server has no bridge secret to rotate.";
        String expectedFingerprint = manager.secretFingerprint(currentSecret);
        byte[] expected = expectedFingerprint.getBytes(StandardCharsets.UTF_8);
        byte[] supplied = trimToEmpty(suppliedFingerprint).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, supplied)) return "The supplied fingerprint does not match.";

        ServerContext context = resolveServerContext(selected.id())
                .orElseThrow(() -> new IOException("Server context is unavailable."));
        Optional<BridgeConfigAutoDetection> detected = detectBridgeConfig(context.rootPath());
        if (detected.isEmpty()) return "No supported Dash bridge config was found.";
        String configuredSecret = detected.get().bridgeSecret().orElse("");
        if (!MessageDigest.isEqual(currentSecret.getBytes(StandardCharsets.UTF_8),
                configuredSecret.getBytes(StandardCharsets.UTF_8))) {
            return "Rotation blocked because NeoDash and the local bridge config do not share the same current secret.";
        }

        String newSecret = HttpSecurity.newSessionToken() + HttpSecurity.newSessionToken();
        boolean online = ServerStateCache.getSnapshot(selected.id(), selected).online()
                || isLocalServerProcessRunning(selected)
                || findServerPidByDirectory(selected).isPresent();
        Path configPath = detected.get().sourcePath();
        byte[] originalConfig = Files.readAllBytes(configPath);
        boolean liveRotated = false;
        try {
            if (online) {
                if (!requestLiveBridgeSecretRotation(selected, currentSecret, newSecret)) {
                    return "The running bridge did not accept rotation. No secret was changed.";
                }
                liveRotated = true;
            } else {
                replaceBridgeSecretInConfig(configPath, newSecret);
            }
            if (!databaseManager.updateServerBridgeSecret(selected.id(), newSecret)) {
                throw new IOException("NeoDash database update did not modify the server record.");
            }
        } catch (Exception ex) {
            if (liveRotated) {
                try {
                    requestLiveBridgeSecretRotation(selected, newSecret, currentSecret);
                } catch (Exception rollbackEx) {
                    logger.severe("Live bridge secret rollback failed for server #" + selected.id() + ": "
                            + rollbackEx.getMessage());
                }
            } else {
                restoreConfigBytes(configPath, originalConfig);
            }
            throw ex instanceof IOException io ? io : new IOException(ex.getMessage(), ex);
        }
        WebActionLogger.log("BRIDGE_SECRET_ROTATE",
                "serverId=" + selected.id() + " old=" + expectedFingerprint
                        + " new=" + manager.secretFingerprint(newSecret) + " mode=" + (online ? "live" : "offline"));
        return "Bridge secret rotated successfully. New fingerprint: " + manager.secretFingerprint(newSecret) + ".";
    }

    // ====================================================================== secret rotation page (H4)

    /** Writes {@code target} as the bridge secret of a server on both sides: the server (live or config) and the NeoDash record. */
    private dash.rotation.FleetRotationBackend.Applied applyBridgeSecret(long serverId, String target) {
        DatabaseManager.ServerRecord selected = databaseManager.getServerById(serverId).orElse(null);
        if (selected == null) {
            return dash.rotation.FleetRotationBackend.Applied.failed("This server does not exist any more.");
        }
        String currentSecret = trimToEmpty(selected.bridgeSecret());
        if (currentSecret.isBlank()) {
            return dash.rotation.FleetRotationBackend.Applied.failed("The server has no bridge secret to rotate.");
        }
        try {
            ServerContext context = resolveServerContext(serverId).orElse(null);
            Optional<BridgeConfigAutoDetection> detected = context == null ? Optional.empty() : detectBridgeConfig(context.rootPath());
            if (detected.isEmpty()) {
                // A remote server (or a bridge in another folder): only the running bridge can be told, through its rotate endpoint.
                if (selected.bridgeApiPort() == null || selected.bridgeApiPort() < 1 || !bridgeAccepts(selected)) {
                    return dash.rotation.FleetRotationBackend.Applied.failed(
                            "No local Dash bridge config was found and the bridge does not answer. Start the server or rotate from its Dash panel.");
                }
                try {
                    if (!requestLiveBridgeSecretRotation(selected, currentSecret, target)) {
                        return dash.rotation.FleetRotationBackend.Applied.failed(
                                "The running bridge did not accept the rotation. No secret was changed.");
                    }
                    if (!databaseManager.updateServerBridgeSecret(selected.id(), target)) {
                        throw new IOException("NeoDash database update did not modify the server record.");
                    }
                } catch (Exception ex) {
                    try {
                        requestLiveBridgeSecretRotation(selected, target, currentSecret);
                    } catch (Exception rollbackEx) {
                        logger.severe("Live bridge secret rollback failed for server #" + selected.id() + ": " + rollbackEx.getMessage());
                    }
                    return dash.rotation.FleetRotationBackend.Applied.failed("The secret could not be written: " + ex.getMessage());
                }
                WebActionLogger.log("BRIDGE_SECRET_ROTATE", "serverId=" + selected.id() + " old="
                        + dash.rotation.SecretTools.fingerprint(currentSecret) + " new=" + dash.rotation.SecretTools.fingerprint(target)
                        + " mode=live-remote");
                return new dash.rotation.FleetRotationBackend.Applied(true, "live", "");
            }
            String configuredSecret = detected.get().bridgeSecret().orElse("");
            if (!MessageDigest.isEqual(currentSecret.getBytes(StandardCharsets.UTF_8),
                    configuredSecret.getBytes(StandardCharsets.UTF_8))) {
                return dash.rotation.FleetRotationBackend.Applied.failed(
                        "NeoDash and the server's bridge config do not share the same current secret.");
            }
            boolean online = ServerStateCache.getSnapshot(selected.id(), selected).online()
                    || isLocalServerProcessRunning(selected)
                    || findServerPidByDirectory(selected).isPresent();
            Path configPath = detected.get().sourcePath();
            byte[] originalConfig = Files.readAllBytes(configPath);
            boolean liveRotated = false;
            try {
                if (online) {
                    if (!requestLiveBridgeSecretRotation(selected, currentSecret, target)) {
                        return dash.rotation.FleetRotationBackend.Applied.failed(
                                "The running bridge did not accept the rotation. No secret was changed.");
                    }
                    liveRotated = true;
                } else {
                    replaceBridgeSecretInConfig(configPath, target);
                }
                if (!databaseManager.updateServerBridgeSecret(selected.id(), target)) {
                    throw new IOException("NeoDash database update did not modify the server record.");
                }
            } catch (Exception ex) {
                if (liveRotated) {
                    try {
                        requestLiveBridgeSecretRotation(selected, target, currentSecret);
                    } catch (Exception rollbackEx) {
                        logger.severe("Live bridge secret rollback failed for server #" + selected.id() + ": " + rollbackEx.getMessage());
                    }
                } else {
                    restoreConfigBytes(configPath, originalConfig);
                }
                return dash.rotation.FleetRotationBackend.Applied.failed("The secret could not be written: " + ex.getMessage());
            }
            WebActionLogger.log("BRIDGE_SECRET_ROTATE", "serverId=" + selected.id() + " old="
                    + dash.rotation.SecretTools.fingerprint(currentSecret) + " new=" + dash.rotation.SecretTools.fingerprint(target)
                    + " mode=" + (online ? "live" : "offline"));
            return new dash.rotation.FleetRotationBackend.Applied(true, online ? "live" : "offline", "");
        } catch (IOException | RuntimeException ex) {
            return dash.rotation.FleetRotationBackend.Applied.failed("The secret could not be written: " + ex.getMessage());
        }
    }

    /** True when the bridge of the server answers 2xx with the secret NeoDash stores. */
    private boolean bridgeAccepts(DatabaseManager.ServerRecord record) {
        try {
            BridgeApiClient.BridgeResponse response = bridgeApiClient.get(record, "stats", Duration.ofSeconds(6))
                    .orTimeout(8, java.util.concurrent.TimeUnit.SECONDS).join();
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private final class FleetRotationBackendImpl implements dash.rotation.FleetRotationBackend {
        @Override
        public List<ServerRow> servers() {
            List<ServerRow> rows = new ArrayList<>();
            for (DatabaseManager.ServerRecord record : databaseManager.listServers()) {
                rows.add(row(record));
            }
            return rows;
        }

        @Override
        public ServerRow server(long serverId) {
            return databaseManager.getServerById(serverId).map(this::row).orElse(null);
        }

        private ServerRow row(DatabaseManager.ServerRecord record) {
            String secret = trimToEmpty(record.bridgeSecret());
            boolean has = !secret.isBlank();
            boolean local = false;
            try {
                local = has && resolveServerContext(record.id())
                        .flatMap(context -> detectBridgeConfig(context.rootPath())).isPresent();
            } catch (RuntimeException ignored) {
                local = false;
            }
            boolean remoteCapable = has && !local && record.bridgeApiPort() != null && record.bridgeApiPort() > 0;
            String note = !has ? "No bridge secret is stored for this server."
                    : local ? "" : remoteCapable ? "No local Dash config: rotated through the running bridge (it must answer)."
                    : "No bridge port is set for this server.";
            return new ServerRow(record.id(), record.name(), has, dash.rotation.SecretTools.fingerprint(secret),
                    local || remoteCapable, note);
        }

        @Override
        public String currentSecret(long serverId) {
            return databaseManager.getServerById(serverId).map(r -> trimToEmpty(r.bridgeSecret())).orElse("");
        }

        @Override
        public Applied apply(long serverId, String newSecret) {
            return applyBridgeSecret(serverId, newSecret);
        }

        @Override
        public Probe probe(long serverId) {
            DatabaseManager.ServerRecord record = databaseManager.getServerById(serverId).orElse(null);
            if (record == null) {
                return Probe.UNREACHABLE;
            }
            try {
                BridgeApiClient.BridgeResponse response = bridgeApiClient.get(record, "stats", Duration.ofSeconds(6))
                        .orTimeout(8, java.util.concurrent.TimeUnit.SECONDS).join();
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    return Probe.OK;
                }
                if (response.statusCode() == 401 || response.statusCode() == 403) {
                    return Probe.REJECTED;
                }
            } catch (RuntimeException ex) {
                // no answer: decide below whether the server is simply stopped
            }
            boolean running = ServerStateCache.getSnapshot(record.id(), record).online()
                    || isLocalServerProcessRunning(record) || findServerPidByDirectory(record).isPresent();
            if (running) {
                return Probe.UNREACHABLE;
            }
            try {
                Optional<BridgeConfigAutoDetection> detected = resolveServerContext(serverId)
                        .flatMap(context -> detectBridgeConfig(context.rootPath()));
                if (detected.isPresent()) {
                    String configured = detected.get().bridgeSecret().orElse("");
                    return MessageDigest.isEqual(trimToEmpty(record.bridgeSecret()).getBytes(StandardCharsets.UTF_8),
                            configured.getBytes(StandardCharsets.UTF_8)) ? Probe.OFFLINE_AGREE : Probe.OFFLINE_DIFFER;
                }
            } catch (RuntimeException ignored) {
                // fall through
            }
            return Probe.UNREACHABLE;
        }
    }

    /** The Discord webhooks of the panel as the rotation page edits them. */
    private final class NeoWebhookStore implements dash.rotation.WebhookStore {
        @Override
        public List<Hook> list() {
            DiscordWebhookManager manager = NeoDash.getDiscordWebhookManager();
            List<Hook> out = new ArrayList<>();
            if (manager != null) {
                for (DiscordWebhookManager.WebhookEntry entry : manager.getWebhooks()) {
                    out.add(new Hook(entry.url(), List.copyOf(entry.events())));
                }
            }
            return out;
        }

        @Override
        public boolean replaceUrl(int index, String newUrl) {
            DiscordWebhookManager manager = NeoDash.getDiscordWebhookManager();
            if (manager == null) {
                return false;
            }
            List<DiscordWebhookManager.WebhookEntry> current = new ArrayList<>(manager.getWebhooks());
            if (index < 0 || index >= current.size()) {
                return false;
            }
            current.set(index, new DiscordWebhookManager.WebhookEntry(newUrl, current.get(index).events()));
            manager.saveWebhooks(current);
            List<DiscordWebhookManager.WebhookEntry> saved = manager.getWebhooks();
            return saved.size() == current.size() && saved.get(index).url().equals(newUrl);
        }
    }

    private boolean requestLiveBridgeSecretRotation(DatabaseManager.ServerRecord serverRecord, String currentSecret,
            String newSecret) throws IOException {
        if (serverRecord.bridgeApiPort() == null || serverRecord.bridgeApiPort() < 1) return false;
        String host = trimToEmpty(serverRecord.ipAddress());
        if (host.isBlank() || "0.0.0.0".equals(host) || "::".equals(host)) host = "127.0.0.1";
        try {
            URI uri = new URI(serverRecord.sslEnabled() ? "https" : "http", null, host,
                    serverRecord.bridgeApiPort(), "/api/bridge/rotate-secret", null, null);
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(7000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Authorization", "Bearer " + currentSecret);
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
            byte[] body = ("new_secret=" + URLEncoder.encode(newSecret, StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            connection.disconnect();
            return status >= 200 && status < 300;
        } catch (java.net.URISyntaxException ex) {
            throw new IOException("Invalid bridge rotation endpoint.", ex);
        }
    }

    private void replaceBridgeSecretInConfig(Path configPath, String newSecret) throws IOException {
        if (configPath == null || !Files.isRegularFile(configPath) || Files.isSymbolicLink(configPath)) {
            throw new IOException("Bridge config is unavailable or unsafe.");
        }
        List<String> lines = new ArrayList<>(Files.readAllLines(configPath, StandardCharsets.UTF_8));
        int bridgeStart = -1;
        int bridgeEnd = lines.size();
        int secretLine = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.trim();
            boolean indented = line.startsWith(" ") || line.startsWith("\t");
            if (!indented && "bridge:".equalsIgnoreCase(trimmed)) {
                bridgeStart = i;
                continue;
            }
            if (bridgeStart >= 0 && i > bridgeStart && !indented && !trimmed.isBlank() && !trimmed.startsWith("#")) {
                bridgeEnd = i;
                break;
            }
            if (bridgeStart >= 0 && i > bridgeStart && isBridgeSecretKey(trimmed)) {
                secretLine = i;
            }
        }
        String quoted = "\"" + newSecret.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        if (secretLine >= 0) {
            String current = lines.get(secretLine);
            int colon = current.indexOf(':');
            lines.set(secretLine, current.substring(0, colon + 1) + " " + quoted);
        } else if (bridgeStart >= 0) {
            lines.add(bridgeEnd, "  secret: " + quoted);
        } else {
            int rootSecret = -1;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (!(line.startsWith(" ") || line.startsWith("\t")) && isBridgeSecretKey(line.trim())) {
                    rootSecret = i;
                    break;
                }
            }
            if (rootSecret >= 0) {
                String current = lines.get(rootSecret);
                lines.set(rootSecret, current.substring(0, current.indexOf(':') + 1) + " " + quoted);
            } else {
                if (!lines.isEmpty() && !lines.get(lines.size() - 1).isBlank()) lines.add("");
                lines.add("bridge:");
                lines.add("  secret: " + quoted);
            }
        }
        writeConfigAtomically(configPath, String.join(System.lineSeparator(), lines)
                + System.lineSeparator());
    }

    private boolean isBridgeSecretKey(String trimmedLine) {
        int colon = trimmedLine == null ? -1 : trimmedLine.indexOf(':');
        if (colon <= 0) return false;
        String key = trimmedLine.substring(0, colon).trim().toLowerCase(Locale.ROOT);
        return Set.of("secret", "api-secret", "api_secret", "bridge-secret", "bridge_secret", "password")
                .contains(key);
    }

    private void writeConfigAtomically(Path configPath, String content) throws IOException {
        Path parent = configPath.toAbsolutePath().normalize().getParent();
        if (parent == null) throw new IOException("Bridge config has no parent directory.");
        Path temporary = Files.createTempFile(parent, configPath.getFileName().toString(), ".rotate.tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, configPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, configPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void restoreConfigBytes(Path configPath, byte[] content) throws IOException {
        Path parent = configPath.toAbsolutePath().normalize().getParent();
        if (parent == null) throw new IOException("Bridge config has no parent directory.");
        Path temporary = Files.createTempFile(parent, configPath.getFileName().toString(), ".rollback.tmp");
        try {
            Files.write(temporary, content, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, configPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, configPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Returns null on success, otherwise a message for the user. */
    private String handleScheduledTaskAction(String action, Map<String, String> params, String clientIp,
            boolean mainAdmin) {
        ScheduledTaskManager mgr = NeoDash.getScheduledTaskManager();
        if (mgr == null) return "Scheduled tasks are unavailable.";

        switch (action) {
            case "task_add" -> {
                String taskType = params.getOrDefault("task_type", "command").trim().toLowerCase(Locale.ROOT);
                String payload = params.getOrDefault("payload", "").trim();
                int interval;
                try {
                    interval = Integer.parseInt(params.getOrDefault("interval", "60").trim());
                } catch (NumberFormatException e) {
                    return "Interval must be a number of minutes (1-10080).";
                }
                if (!"command".equals(taskType) && !"broadcast".equals(taskType)) {
                    return "Unknown task type.";
                }
                if ("command".equals(taskType) && !mainAdmin) {
                    return "Only the Main-Admin can create console command tasks.";
                }
                if (interval < 1 || interval > 10080) {
                    return "Interval must be between 1 and 10080 minutes.";
                }
                if (payload.isEmpty()) {
                    return "Payload is required.";
                }
                if (payload.length() > 500 || payload.matches("(?s).*[\\r\\n\\u0000].*")) {
                    return "Payload must be a single line of at most 500 characters.";
                }
                if (mgr.addTask(taskType, interval, payload, true) < 0) {
                    return "The task could not be created.";
                }
                WebActionLogger.log("TASK_ADD", taskType + ": " + payload + " every " + interval + "m from " + clientIp);
            }
            case "task_toggle" -> {
                try {
                    int taskId = Integer.parseInt(params.getOrDefault("task_id", "0"));
                    boolean enabled = Boolean.parseBoolean(params.getOrDefault("enabled", "true"));
                    mgr.setEnabled(taskId, enabled);
                    WebActionLogger.log("TASK_TOGGLE", "#" + taskId + " → " + (enabled ? "enabled" : "paused") + " from " + clientIp);
                } catch (NumberFormatException ignored) {}
            }
            case "task_delete" -> {
                try {
                    int taskId = Integer.parseInt(params.getOrDefault("task_id", "0"));
                    mgr.deleteTask(taskId);
                    WebActionLogger.log("TASK_DELETE", "#" + taskId + " from " + clientIp);
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    private void handleSavePluginSettings(Map<String, String> params, HttpExchange exchange, String clientIp) {
        // Web port
        String portStr = params.get("web_port");
        if (portStr != null) {
            try {
                int port = Integer.parseInt(portStr.trim());
                if (port >= 1 && port <= 65535) {
                    databaseManager.setGlobalSetting("web_port", String.valueOf(port));
                }
            } catch (NumberFormatException ignored) {}
        }

        // Panel URL
        String panelUrl = params.get("panel_url");
        if (panelUrl != null) {
            String normalizedPanelUrl = normalizePublicPanelUrl(panelUrl, params.containsKey("ssl_enabled"));
            databaseManager.setGlobalSetting("panel_url", normalizedPanelUrl);
            System.setProperty("neodash.panel-url", normalizedPanelUrl);
        }

        // Reverse-proxy sub-path
        String basePath = params.get("base_path");
        if (basePath != null) {
            String normalizedBasePath = BasePath.normalize(basePath);
            databaseManager.setGlobalSetting("base_path", normalizedBasePath);
            System.setProperty("neodash.base-path", normalizedBasePath);
            BasePath.remember(normalizedBasePath);
        }

        boolean sslEnabled = params.containsKey("ssl_enabled");
        databaseManager.setGlobalSetting("ssl_enabled", String.valueOf(sslEnabled));
        System.setProperty("neodash.ssl-enabled", String.valueOf(sslEnabled));

        // Max backups
        String maxBackups = params.get("max_backups");
        if (maxBackups != null) {
            try {
                int val = Integer.parseInt(maxBackups.trim());
                if (val >= 1 && val <= 100) {
                    databaseManager.setGlobalSetting("max_backups", String.valueOf(val));
                    System.setProperty("neodash.backups.max-backups", String.valueOf(val));
                }
            } catch (NumberFormatException ignored) {}
        }

        // Discord webhooks
        DiscordWebhookManager whMgr = NeoDash.getDiscordWebhookManager();
        if (whMgr != null) {
            String countStr = params.get("wh_count");
            int count = 0;
            if (countStr != null) {
                try { count = Integer.parseInt(countStr.trim()); } catch (NumberFormatException ignored) {}
            }

            List<DiscordWebhookManager.WebhookEntry> entries = new java.util.ArrayList<>();
            for (int i = 0; i < Math.max(count, 20); i++) {
                String url = params.get("wh_url_" + i);
                if (url == null || url.isBlank()) continue;

                List<String> events = new java.util.ArrayList<>();
                for (String evt : DiscordWebhookManager.ALL_EVENTS) {
                    if (params.containsKey("wh_evt_" + i + "_" + evt)) {
                        events.add(evt);
                    }
                }
                entries.add(new DiscordWebhookManager.WebhookEntry(url.trim(), events));
            }
            whMgr.saveWebhooks(entries);
        }

        WebActionLogger.log("PLUGIN_SETTINGS_SAVE", "from " + clientIp);
    }

    private void runRunnerAction(long serverId, ServerIOAction action, String logAction, String detail, String clientIp) {
        if (logAction != null && logAction.startsWith("START")) {
            watchdogMarkStarted(serverId);
        } else if (logAction != null && (logAction.startsWith("STOP") || logAction.startsWith("RESTART") || logAction.startsWith("KILL"))) {
            watchdogExpectStop(serverId, 120_000L);
        }
        try {
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty() || contextOpt.get().runner() == null) {
                appendConsoleLine(serverId, "[NeoDash] No process runner configured for server #" + serverId);
                return;
            }
            if (!Files.isDirectory(contextOpt.get().rootPath())) {
                appendConsoleLine(serverId, "[NeoDash] Server working directory does not exist: "
                        + contextOpt.get().rootPath());
                WebActionLogger.log(logAction + "_FAILED",
                        "serverId=" + serverId + " " + detail + " from " + clientIp
                                + " error=missing working directory " + contextOpt.get().rootPath());
                return;
            }
            action.run(contextOpt.get().runner());
            if ("START".equals(logAction)) {
                try {
                    TimeUnit.MILLISECONDS.sleep(600);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if ("START".equals(logAction) && !isScreenSessionRunning(buildScreenSessionName(
                    contextOpt.get().server().id(), contextOpt.get().server().name()))) {
                appendConsoleLine(serverId, "[NeoDash] Start command exited immediately. Check the start script and logs.");
                WebActionLogger.log(logAction + "_FAILED",
                        "serverId=" + serverId + " " + detail + " from " + clientIp
                                + " error=screen session exited immediately");
                return;
            }
            WebActionLogger.log(logAction, "serverId=" + serverId + " " + detail + " from " + clientIp);
        } catch (Exception e) {
            appendConsoleLine(serverId, "[NeoDash] Runner action failed: " + e.getMessage());
            WebActionLogger.log(logAction + "_FAILED",
                    "serverId=" + serverId + " " + detail + " from " + clientIp + " error=" + e.getMessage());
        }
    }

    private void runServerCommandAction(long serverId, String command, String logAction, String detail, String clientIp) {
        String trimmedCommand = command == null ? "" : command.trim();
        if ("stop".equalsIgnoreCase(trimmedCommand) || "restart".equalsIgnoreCase(trimmedCommand) || "minecraft:stop".equalsIgnoreCase(trimmedCommand)) {
            watchdogExpectStop(serverId, 180_000L);
            pendingRestarts.remove(serverId); // a restart registers itself again below
        }
        if (trimmedCommand.isBlank()) {
            appendConsoleLine(serverId, "[NeoDash] Empty command ignored.");
            return;
        }

        Optional<DatabaseManager.ServerRecord> serverOpt = databaseManager == null
                ? Optional.empty()
                : databaseManager.getServerById(serverId);
        if (serverOpt.isPresent()) {
            DatabaseManager.ServerRecord server = serverOpt.get();
            boolean stopCommand = "stop".equalsIgnoreCase(trimmedCommand);
            boolean restartCommand = "restart".equalsIgnoreCase(trimmedCommand);
            if (restartCommand) {
                resolveServerContext(serverId).ifPresent(context ->
                        createAutomaticSafetyBackupIfPossible(context, "all", "pre-restart",
                                "restart", clientIp));
            }
            if ((stopCommand || restartCommand) && isLocalServerProcessRunning(server)) {
                if (restartCommand) {
                    runRunnerAction(serverId, runner -> runner.sendCommand(localStopCommand(serverId)),
                            "STOP", "restart stop phase via local screen", clientIp);
                    appendConsoleLine(serverId,
                            "[NeoDash] Restart requested: sent via local screen: " + localStopCommand(serverId));
                    scheduleLocalRestartStart(serverId, clientIp);
                } else {
                    runRunnerAction(serverId, runner -> runner.sendCommand(localStopCommand(serverId)),
                            logAction, detail, clientIp);
                    appendConsoleLine(serverId, "[NeoDash] Sent via local screen: " + localStopCommand(serverId));
                    if (detail == null || !detail.contains("maintenance")) scheduleStopFollowUp(serverId, clientIp, System.currentTimeMillis());
                }
                return;
            }

            if (stopCommand || restartCommand) {
                Optional<Long> pid = findServerPidByDirectory(server);
                if (pid.isPresent()) {
                    appendConsoleLine(serverId, "[NeoDash] No local screen session found; sending SIGTERM to PID "
                            + pid.get() + ".");
                    terminateProcess(pid.get(), serverId, clientIp);
                    if (restartCommand) {
                        scheduleLocalRestartStart(serverId, clientIp);
                    }
                    return;
                }
            }

            boolean canUseBridge = server.usePluginInterface()
                    && server.bridgeApiPort() != null
                    && server.bridgeApiPort() > 0
                    && server.bridgeSecret() != null
                    && !server.bridgeSecret().isBlank();
            if (canUseBridge) {
                try {
                    String bridgeCommand = restartCommand ? localStopCommand(serverId) : trimmedCommand;
                    boolean sent = bridgeApiClient.sendConsoleCommand(server, bridgeCommand).join();
                    if (sent) {
                        appendConsoleLine(serverId, "[NeoDash] Sent via bridge: " + bridgeCommand);
                        WebActionLogger.log(logAction,
                                "serverId=" + serverId + " " + detail + " via bridge from " + clientIp);
                        if (restartCommand) {
                            scheduleLocalRestartStart(serverId, clientIp);
                        } else if (stopCommand) {
                            scheduleStopVerificationFallback(serverId, server, clientIp);
                        }
                        return;
                    }
                    appendConsoleLine(serverId, "[NeoDash] Bridge command failed; falling back to process runner.");
                } catch (Exception ex) {
                    appendConsoleLine(serverId, "[NeoDash] Bridge command failed: " + ex.getMessage()
                            + " Falling back to process runner.");
                }
            }
            if (stopCommand && "SCREEN".equalsIgnoreCase(trimToEmpty(server.runnerType()))) {
                // No screen session, no process, no reachable bridge: the server is already down (often after a crash).
                appendConsoleLine(serverId, "[NeoDash] The server is not running, so there is nothing to stop.");
                WebActionLogger.log(logAction, "serverId=" + serverId + " already stopped (no process) from " + clientIp);
                return;
            }
        }

        if ("restart".equalsIgnoreCase(trimmedCommand)) {
            appendConsoleLine(serverId, "[NeoDash] No active process detected; issuing local start for restart request.");
            runRunnerAction(serverId, ServerProcessRunner::start, "START", "restart start phase", clientIp);
            return;
        }

        String fallbackCommand = "stop".equalsIgnoreCase(trimmedCommand) ? localStopCommand(serverId) : trimmedCommand;
        runRunnerAction(serverId, runner -> runner.sendCommand(fallbackCommand), logAction, detail, clientIp);
    }

    /** A stop typed while the server is still starting can get lost: repeat it once, then ask the process to end (it saves on SIGTERM). */
    private void scheduleStopFollowUp(long serverId, String clientIp, long requestedAt) {
        if (scheduler == null) return;
        for (long delay : new long[]{40L, 120L}) {
            scheduler.schedule(() -> {
                try {
                    if (watch(serverId).startedAt > requestedAt) return; // started again in the meantime
                    Optional<DatabaseManager.ServerRecord> current = databaseManager.getServerById(serverId);
                    if (current.isEmpty() || !isServerProcessAlive(current.get())) return;
                    if (delay < 100L) {
                        appendConsoleLine(serverId, "[NeoDash] The server is still running; sending stop again.");
                        watchdogExpectStop(serverId, 120_000L);
                        runRunnerAction(serverId, runner -> runner.sendCommand(localStopCommand(serverId)), "STOP", "stop repeated", clientIp);
                    } else {
                        findServerPidByDirectory(current.get()).ifPresent(pid -> {
                            appendConsoleLine(serverId, "[NeoDash] The server ignores stop; asking the process to shut down (it saves the world first).");
                            watchdogExpectStop(serverId, 120_000L);
                            terminateProcess(pid, serverId, clientIp);
                        });
                    }
                } catch (Exception ex) {
                    logger.fine("Stop follow-up failed for server " + serverId + ": " + ex.getMessage());
                }
            }, delay, TimeUnit.SECONDS);
        }
    }

    private void scheduleStopVerificationFallback(long serverId, DatabaseManager.ServerRecord server, String clientIp) {
        if (scheduler == null || server == null) {
            return;
        }
        scheduler.schedule(() -> {
            try {
                if (databaseManager == null) {
                    return;
                }
                Optional<DatabaseManager.ServerRecord> fresh = databaseManager.getServerById(serverId);
                if (fresh.isEmpty()) {
                    return;
                }
                DatabaseManager.ServerRecord current = fresh.get();
                if (isLocalServerProcessRunning(current)) {
                    appendConsoleLine(serverId, "[NeoDash] Bridge stop did not finish; sending stop to local screen.");
                    runRunnerAction(serverId, runner -> runner.sendCommand(localStopCommand(serverId)), "STOP",
                            "stop fallback via local screen", clientIp);
                    return;
                }

                Optional<Long> pid = findServerPidByDirectory(current);
                if (pid.isPresent()) {
                    appendConsoleLine(serverId, "[NeoDash] Bridge stop did not finish and no screen session exists; sending SIGTERM to PID " + pid.get() + ".");
                    terminateProcess(pid.get(), serverId, clientIp);
                }
            } catch (Exception ex) {
                appendConsoleLine(serverId, "[NeoDash] Stop verification failed: " + ex.getMessage());
            }
        }, 5, TimeUnit.SECONDS);
    }

    private Optional<Long> findServerPidByDirectory(DatabaseManager.ServerRecord server) {
        if (server == null || server.pathToDir() == null || server.pathToDir().isBlank()) {
            return Optional.empty();
        }
        try {
            Path resolved = resolveHostPath(server.pathToDir());
            return NativeMetricsCollector.findPidByDirectory(resolved.toString());
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    /** The one pending restart of each server: a newer request replaces it, a stop or kill cancels it. */
    private final Map<Long, Object> pendingRestarts = new java.util.concurrent.ConcurrentHashMap<>();

    private void scheduleLocalRestartStart(long serverId, String clientIp) {
        // An intended stop for the whole wait, so the watchdog does not step in; the start itself ends this window.
        watchdogExpectStop(serverId, (LOCAL_RESTART_MAX_POLLS + 60) * 1000L);
        Object token = new Object();
        pendingRestarts.put(serverId, token);
        pollLocalRestartStart(serverId, clientIp, System.currentTimeMillis(), 0, token);
    }

    /**
     * Starts the server once the old process is gone. Saving big worlds takes a while: after a minute stop is sent again, after
     * two and a half the process is asked to end (it saves on SIGTERM).
     */
    private void pollLocalRestartStart(long serverId, String clientIp, long requestedAt, int polls, Object token) {
        if (scheduler == null) {
            runRunnerAction(serverId, ServerProcessRunner::start, "START", "restart start phase", clientIp);
            return;
        }
        scheduler.schedule(() -> {
            try {
                if (databaseManager == null || pendingRestarts.get(serverId) != token) {
                    return; // stopped by hand, or a newer restart took over
                }
                if (watch(serverId).startedAt > requestedAt) {
                    pendingRestarts.remove(serverId, token);
                    return; // started by someone else in the meantime
                }
                Optional<DatabaseManager.ServerRecord> currentOpt = databaseManager.getServerById(serverId);
                if (currentOpt.isEmpty()) {
                    return;
                }
                DatabaseManager.ServerRecord current = currentOpt.get();
                if (!isServerProcessAlive(current)) {
                    if (pendingRestarts.remove(serverId, token)) {
                        runRunnerAction(serverId, ServerProcessRunner::start, "START", "restart start phase", clientIp);
                    }
                    return;
                }
                if (polls >= LOCAL_RESTART_MAX_POLLS) {
                    appendConsoleLine(serverId, "[NeoDash] Restart start phase timed out while waiting for process shutdown.");
                    return;
                }
                if (polls == 60 && isLocalServerProcessRunning(current)) {
                    appendConsoleLine(serverId, "[NeoDash] The server is still running; sending stop again.");
                    resolveServerContext(serverId).ifPresent(ctx -> {
                        try {
                            ctx.runner().sendCommand(localStopCommand(serverId));
                        } catch (IOException ex) {
                            appendConsoleLine(serverId, "[NeoDash] Stop could not be sent: " + ex.getMessage());
                        }
                    });
                } else if (polls == 150) {
                    findServerPidByDirectory(current).ifPresent(pid -> {
                        appendConsoleLine(serverId, "[NeoDash] The server ignores stop; asking the process to shut down (it saves the world first).");
                        terminateProcess(pid, serverId, clientIp);
                    });
                }
                pollLocalRestartStart(serverId, clientIp, requestedAt, polls + 1, token);
            } catch (Exception ex) {
                appendConsoleLine(serverId, "[NeoDash] Restart start phase failed: " + ex.getMessage());
            }
        }, 1, TimeUnit.SECONDS);
    }

    /** Dash and the mods ask for a restart with a file in the server folder and then stop the server; NeoDash starts it again. */
    private void restartRequestTick() {
        if (databaseManager == null) return;
        for (DatabaseManager.ServerRecord server : databaseManager.listServers()) {
            try {
                if (!"SCREEN".equalsIgnoreCase(trimToEmpty(server.runnerType())) || trimToEmpty(server.pathToDir()).isEmpty()) continue;
                Path request = resolveHostPath(server.pathToDir()).resolve(ScreenRunner.RESTART_FILE);
                if (!Files.isRegularFile(request, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                boolean fresh = System.currentTimeMillis() - Files.getLastModifiedTime(request).toMillis() < 600_000L;
                Files.delete(request); // first: a file that cannot be removed must not start the server again and again
                if (!fresh) continue;
                appendConsoleLine(server.id(), "[NeoDash] The server asked for a restart; it is started again as soon as it has stopped.");
                WebActionLogger.log("RESTART", "serverId=" + server.id() + " requested by the server panel");
                scheduleLocalRestartStart(server.id(), "server panel");
            } catch (Exception ex) {
                logger.warning("Restart request of server " + server.id() + " failed: " + ex.getMessage());
            }
        }
    }

    private void terminateProcess(long pid, long serverId, String clientIp) {
        if (pid <= 0) {
            return;
        }
        try {
            Process process = new ProcessBuilder("kill", "-TERM", String.valueOf(pid))
                    .redirectErrorStream(true)
                    .start();
            int exit = process.waitFor();
            if (exit == 0) {
                WebActionLogger.log("STOP_FALLBACK",
                        "serverId=" + serverId + " pid=" + pid + " signal=TERM from " + clientIp);
                return;
            }
            appendConsoleLine(serverId, "[NeoDash] SIGTERM failed for PID " + pid + " (exit " + exit + ").");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            appendConsoleLine(serverId, "[NeoDash] SIGTERM interrupted for PID " + pid + ".");
        } catch (IOException ex) {
            appendConsoleLine(serverId, "[NeoDash] SIGTERM failed for PID " + pid + ": " + ex.getMessage());
        }
    }

    private void startLogPumpForServer(long serverId) {
        consoleLinesByServer.computeIfAbsent(serverId, id -> new ArrayDeque<>());
        // Idempotent enough for now: multiple consumers simply keep one live follower per server in practice.
        if (Boolean.TRUE.equals(logPumpStarted.putIfAbsent(serverId, true))) {
            return;
        }
        actionExecutor.submit(() -> {
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty() || contextOpt.get().runner() == null) {
                appendConsoleLine(serverId, "[NeoDash] Runner unavailable for server #" + serverId);
                return;
            }
            try (InputStream in = contextOpt.get().runner().getLogStream()) {
                StringBuilder lineBuffer = new StringBuilder();
                int b;
                while ((b = in.read()) != -1) {
                    char c = (char) b;
                    if (c == '\n') {
                        appendConsoleLine(serverId, lineBuffer.toString());
                        lineBuffer.setLength(0);
                    } else if (c != '\r') {
                        lineBuffer.append(c);
                    }
                }
            } catch (Exception e) {
                appendConsoleLine(serverId, "[NeoDash] Log stream ended: " + e.getMessage());
            }
        });
    }

    private final Map<Long, Boolean> logPumpStarted = new ConcurrentHashMap<>();

    private void appendConsoleLine(long serverId, String line) {
        String safe = line == null ? "" : line;
        Deque<String> queue = consoleLinesByServer.computeIfAbsent(serverId, id -> new ArrayDeque<>());
        synchronized (queue) {
            queue.addLast(safe);
            while (queue.size() > MAX_CONSOLE_LINES) {
                queue.removeFirst();
            }
        }
    }

    private String getConsoleOutput(long serverId) {
        Deque<String> queue = consoleLinesByServer.computeIfAbsent(serverId, id -> new ArrayDeque<>());
        synchronized (queue) {
            return String.join("\n", queue);
        }
    }

    private void deleteFileOrDirectory(long serverId, String relPath, String clientIp) {
        try {
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                return;
            }
            Path rootPath = contextOpt.get().rootPath();
            Path target = resolveSafePath(rootPath, relPath);
            if (target == null || target.equals(rootPath) || isProtectedLockFile(target) || !Files.exists(target)) {
                return;
            }
            if (Files.isDirectory(target)) {
                try (var walk = Files.walk(target)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                        try {
                            if (!isProtectedLockFile(path)) {
                                Files.deleteIfExists(path);
                            }
                        } catch (IOException ignored) {
                        }
                    });
                }
            } else {
                Files.deleteIfExists(target);
            }
            WebActionLogger.log("FILE_DELETE", "serverId=" + serverId + " path=" + relPath + " from " + clientIp);
        } catch (Exception ignored) {
        }
    }

    private void renamePath(long serverId, String relPath, String newName, String clientIp) {
        try {
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                return;
            }
            String sanitized = newName.trim();
            if (sanitized.isBlank() || sanitized.contains("/") || sanitized.contains("\\") || sanitized.contains("..")) {
                return;
            }
            Path source = resolveSafePath(contextOpt.get().rootPath(), relPath);
            if (source == null || source.equals(contextOpt.get().rootPath()) || !Files.exists(source)
                    || isProtectedLockFile(source)) {
                return;
            }
            Path parent = source.getParent();
            if (parent == null) {
                return;
            }
            Path target = parent.resolve(sanitized).normalize();
            if (!target.startsWith(contextOpt.get().rootPath()) || isProtectedLockFile(target)) {
                return;
            }
            Files.move(source, target);
            WebActionLogger.log("FILE_RENAME",
                    "serverId=" + serverId + " path=" + relPath + " to=" + sanitized + " from " + clientIp);
        } catch (Exception ignored) {
        }
    }

    private void createDirectory(long serverId, String relPath, String clientIp) {
        try {
            Optional<ServerContext> contextOpt = resolveServerContext(serverId);
            if (contextOpt.isEmpty()) {
                return;
            }
            Path rootPath = contextOpt.get().rootPath();
            Path target = resolveSafePath(rootPath, relPath);
            if (target == null || target.equals(rootPath) || isProtectedLockFile(target) || Files.exists(target)) {
                return;
            }
            Files.createDirectories(target);
            WebActionLogger.log("FILE_MKDIR", "serverId=" + serverId + " path=" + relPath + " from " + clientIp);
        } catch (Exception ignored) {
        }
    }

    private Path resolveSafePath(Path rootPath, String relativePath) {
        Path resolved = PathSecurity.resolveContained(rootPath, relativePath);
        // NeoDash's own databases/secrets stay out of the file manager even when a server folder contains them.
        if (resolved != null && dash.security.PanelFileGuard.isPanelData(NeoDash.getDataRoot(), rootPath, resolved)) {
            return null;
        }
        return resolved;
    }

    private boolean isProtectedLockFile(Path path) {
        if (path == null || path.getFileName() == null) {
            return false;
        }
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (Files.isDirectory(path) && dash.security.PanelFileGuard.containsPanelData(NeoDash.getDataRoot(), path)) {
            return true; // moving or deleting this folder would take NeoDash's own data with it
        }
        return "session.lock".equals(name)
                || ScreenRunner.RESTART_FILE.equals(name) // writing it restarts the server, which needs its own right
                || name.endsWith(".lock")
                || name.endsWith(".lck")
                || name.endsWith(".pid");
    }

    private void ensureJmxMonitoringEnabled(Path serverDir) {
        ensureServerPropertiesForNeoDash(serverDir);
    }

    /**
     * Ensures {@code server.properties} contains the settings required for all native
     * NeoDash dashboard functions (JMX metrics, etc.). Safe to call on every server start
     * and on server add — only writes lines that are missing or have the wrong value.
     */
    private void ensureServerPropertiesForNeoDash(Path serverDir) {
        if (serverDir == null) {
            return;
        }
        Path propertiesPath = serverDir.toAbsolutePath().normalize().resolve("server.properties");
        try {
            Path parent = propertiesPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }

            List<String> lines = Files.exists(propertiesPath)
                    ? new ArrayList<>(Files.readAllLines(propertiesPath, StandardCharsets.UTF_8))
                    : new ArrayList<>();

            // Keys that must be set to specific values for NeoDash native features.
            // enable-jmx-monitoring → required for TPS/MSPT metrics via JMX attach API.
            // sync-chunk-writes=false → reduces I/O hitches that distort MSPT readings (optional tuning).
            java.util.Map<String, String> required = new java.util.LinkedHashMap<>();
            required.put("enable-jmx-monitoring", "true");
            required.put("sync-chunk-writes", "false");

            // Track which keys still need to be added.
            java.util.Set<String> missing = new java.util.LinkedHashSet<>(required.keySet());

            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line == null) continue;
                String trimmed = line.trim();
                for (java.util.Map.Entry<String, String> entry : required.entrySet()) {
                    String keyPrefix = entry.getKey() + "=";
                    if (trimmed.startsWith(keyPrefix)) {
                        // JMX must be on for metrics; sync-chunk-writes is only a default, an admin's choice wins.
                        if (!"sync-chunk-writes".equals(entry.getKey())) {
                            lines.set(i, entry.getKey() + "=" + entry.getValue());
                        }
                        missing.remove(entry.getKey());
                        break;
                    }
                }
            }

            for (String key : missing) {
                lines.add(key + "=" + required.get(key));
            }

            Files.write(propertiesPath, lines, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
        } catch (IOException ex) {
            logger.fine("Failed to configure server.properties for NeoDash: " + ex.getMessage());
        }
    }

    private void rewriteStartScriptForBoot(Path serverDir) throws IOException {
        if (serverDir == null) {
            throw new IOException("Server directory is missing.");
        }
        Path root = serverDir.toAbsolutePath().normalize();
        Path startScript = root.resolve("start.sh").normalize();
        if (!startScript.startsWith(root)) {
            throw new IOException("Invalid start.sh path.");
        }

        // If start.sh already exists, inject the NeoDash JVM tag into existing content
        // rather than replacing it with a generic template that may have the wrong JAR name.
        if (Files.isRegularFile(startScript)) {
            injectNeoDashTagIntoScript(startScript, root);
        } else {
            // No start script yet — detect actual server JAR and create a default one.
            String serverJar = detectServerJarName(root);
            String taggedDir = root.toString()
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"");
            String content = "#!/usr/bin/env bash\n"
                    + "java -Dneodash.server.dir=\"" + taggedDir + "\" -jar " + serverJar + " nogui\n";
            Files.writeString(startScript, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
        }

        File scriptFile = startScript.toFile();
        if (!scriptFile.setExecutable(true, false) && !scriptFile.canExecute()) {
            throw new IOException("Failed to mark start.sh as executable.");
        }
    }

    /** Returns the filename of the server JAR in {@code dir}, defaulting to {@code server.jar}. */
    private String detectServerJarName(Path dir) {
        try (var files = Files.list(dir)) {
            return files
                    .filter(f -> {
                        String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
                        return n.endsWith(".jar") && (
                                n.contains("paper") || n.contains("purpur") || n.contains("spigot")
                                        || n.contains("bukkit") || n.contains("fabric") || n.contains("quilt")
                                        || n.contains("server") || n.contains("forge") || n.contains("vanilla"));
                    })
                    .map(f -> f.getFileName().toString())
                    .findFirst()
                    .orElse("server.jar");
        } catch (IOException ex) {
            return "server.jar";
        }
    }

    /**
     * Injects a {@code -Dneodash.server.dir=} JVM property into an existing start script
     * by prepending a JAVA_TOOL_OPTIONS export if the tag is not already present.
     */
    private void injectNeoDashTagIntoScript(Path script, Path serverDir) {
        try {
            String content = Files.readString(script, StandardCharsets.UTF_8);
            String tagKey = "-Dneodash.server.dir=";
            if (content.contains(tagKey)) {
                return; // Already tagged — nothing to do.
            }
            String taggedDir = serverDir.toString()
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"");
            // Prepend an export so every java invocation in the script picks it up.
            String injection = "# NeoDash: identify this server process for native metrics\n"
                    + "export JAVA_TOOL_OPTIONS=\"${JAVA_TOOL_OPTIONS} -Dneodash.server.dir=\\\"" + taggedDir + "\\\"\"\n";
            String updated = injection + content;
            Files.writeString(script, updated, StandardCharsets.UTF_8,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException ex) {
            logger.fine("Could not inject NeoDash tag into start script: " + ex.getMessage());
        }
    }

    private String renderPluginsPage(long serverId) {
        Optional<ServerContext> contextOpt = resolveServerContext(serverId);
        if (contextOpt.isEmpty()) {
            return HtmlTemplate.page("Plugins", "/plugins", M3.empty("dns", "Server not found", null));
        }
        ServerContext context = contextOpt.get();
        Path rootPath = context.rootPath().toAbsolutePath().normalize();
        String serverType = inferMaintenanceServerType(context.server(), rootPath);
        String artifactFolder = maintenanceDestinationFolder(serverType);
        Path artifactDir = rootPath.resolve(artifactFolder).toAbsolutePath().normalize();
        String artifactLabel = "mods".equals(artifactFolder) ? "Mods" : "Plugins";
        List<PluginArtifactEntry> entries = scanPluginArtifacts(rootPath, artifactDir);
        long activeArtifacts = entries.stream().filter(entry -> !entry.directory()).filter(entry -> entry.name().toLowerCase(Locale.ROOT).endsWith(".jar")).count();
        long disabledArtifacts = entries.stream().filter(entry -> !entry.directory()).filter(entry -> entry.name().toLowerCase(Locale.ROOT).contains(".disabled")).count();
        long dataFolders = entries.stream().filter(PluginArtifactEntry::directory).count();

        String content = HtmlTemplate.statsHeader(ServerStateCache.getSnapshot(serverId, context.server()), serverId)
                + "<div data-screen-label=\"Plugins\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + "<div style=\"display:flex;align-items:center;gap:8px;flex-wrap:wrap\">"
                + M3.chip(activeArtifacts + " active", "ok") + M3.chip(disabledArtifacts + " disabled", disabledArtifacts > 0 ? "warn" : "neutral") + M3.chip(dataFolders + " data folders", "neutral")
                + "<span style=\"flex:1\"></span>"
                + "<label class=\"m3-grow-m\" style=\"display:flex;align-items:center;gap:8px;height:48px;padding:0 16px;border-radius:24px;border:1px solid var(--olv);flex:1 1 200px;max-width:300px;min-width:0;color:var(--onv);box-sizing:border-box\"><span class=\"material-symbols-rounded\" style=\"font-size:20px\">search</span>"
                + "<input id=\"plugin-filter\" placeholder=\"Search " + escapeHtml(artifactLabel.toLowerCase(Locale.ROOT)) + "…\" autocomplete=\"off\" style=\"border:0;background:none;outline:none;color:var(--on);font-size:15px;flex:1;min-width:0;padding:0;box-shadow:none\"></label>"
                + M3.linkButton("outline", "folder_open", "Open folder", "/files?id=" + serverId + "&path=" + encodeForQuery(artifactFolder), null)
                + "<label class=\"m3b\" style=\"height:48px;padding:0 20px;border-radius:16px;background:var(--p);color:var(--op);font-size:15px;font-weight:600;display:flex;align-items:center;gap:8px;cursor:pointer;white-space:nowrap\" style-hover=\"border-radius:24px\"><span class=\"material-symbols-rounded\">upload</span>Upload jar"
                + "<input id='plugin-upload-input' type='file' multiple accept='.jar,.disabled' hidden></label></div>"
                + "<div id='plugin-upload-status' style='font-size:13px;color:var(--onv)'></div>"
                + "<div id='plugin-artifacts'>" + renderPluginArtifacts(serverId, entries, Files.isDirectory(artifactDir), artifactFolder) + "</div>"
                + M3.section("folder_special", "Related folders", null, renderPluginShortcuts(serverId, rootPath, artifactFolder))
                + "</div>"
                + pluginPageScript(serverId, artifactFolder);
        return HtmlTemplate.page(artifactLabel, "/plugins", content,
                new HtmlTemplate.Header("plugins", context.server().name(), artifactLabel + " in /" + artifactFolder, "/"));
    }

    private List<PluginArtifactEntry> scanPluginArtifacts(Path rootPath, Path artifactDir) {
        if (!Files.isDirectory(artifactDir) || !artifactDir.startsWith(rootPath)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(artifactDir)) {
            return stream
                    .filter(path -> Files.isDirectory(path) || Files.isRegularFile(path))
                    .sorted(Comparator
                            .comparing((Path path) -> Files.isDirectory(path) ? 1 : 0)
                            .thenComparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .limit(160)
                    .map(path -> toPluginArtifactEntry(rootPath, path))
                    .toList();
        } catch (IOException ignored) {
            return List.of();
        }
    }

    private PluginArtifactEntry toPluginArtifactEntry(Path rootPath, Path path) {
        boolean directory = Files.isDirectory(path);
        long size = 0L;
        if (!directory) {
            try {
                size = Files.size(path);
            } catch (IOException ignored) {
                size = 0L;
            }
        }
        String name = path.getFileName() == null ? "" : path.getFileName().toString();
        String relativePath = rootPath.relativize(path).toString().replace('\\', '/');
        return new PluginArtifactEntry(name, relativePath, size, lastModifiedMillis(path), directory,
                pluginArtifactKind(path, directory));
    }

    private String pluginArtifactKind(Path path, boolean directory) {
        if (directory) {
            return "Data folder";
        }
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".jar")) {
            return "Active jar";
        }
        if (name.endsWith(".jar.disabled") || name.endsWith(".disabled")) {
            return "Disabled jar";
        }
        if (isEditablePluginConfig(name)) {
            return "Config";
        }
        return "File";
    }

    private boolean isEditablePluginConfig(String lowerName) {
        return lowerName.endsWith(".yml")
                || lowerName.endsWith(".yaml")
                || lowerName.endsWith(".json")
                || lowerName.endsWith(".toml")
                || lowerName.endsWith(".conf")
                || lowerName.endsWith(".properties")
                || lowerName.endsWith(".txt");
    }

    private String renderPluginArtifacts(long serverId, List<PluginArtifactEntry> entries, boolean folderExists,
            String artifactFolder) {
        if (!folderExists) {
            return "<section style='background:var(--scl);border-radius:32px;padding:8px'>" + M3.empty("folder_off", "No /" + escapeHtml(artifactFolder) + " folder yet", "Upload a jar here or create the folder in the file manager.") + "</section>";
        }
        if (entries.isEmpty()) {
            return "<section style='background:var(--scl);border-radius:32px;padding:8px'>" + M3.empty("extension_off", "This folder is empty", "Upload plugin or mod jars to get started.") + "</section>";
        }
        StringBuilder cards = new StringBuilder("<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(320px,100%),1fr));gap:12px'>");
        for (PluginArtifactEntry entry : entries) {
            String lower = entry.name().toLowerCase(Locale.ROOT);
            boolean editable = !entry.directory() && isEditablePluginConfig(lower);
            boolean disabled = lower.contains(".disabled");
            boolean jar = lower.endsWith(".jar");
            String primaryHref = entry.directory()
                    ? "/files?id=" + serverId + "&path=" + encodeForQuery(entry.relativePath())
                    : editable ? "/files/edit?id=" + serverId + "&path=" + encodeForQuery(entry.relativePath())
                    : "/server/files/download?id=" + serverId + "&path=" + encodeForQuery(entry.relativePath());
            String tone = jar ? "var(--pc);color:var(--opc)" : disabled ? "var(--warnc);color:var(--onwarnc)" : entry.directory() ? "var(--sc2);color:var(--osc2)" : "var(--sch);color:var(--onv)";
            cards.append("<article data-plugin-row data-name='").append(escapeHtml(lower)).append("' data-open-href='").append(escapeHtml(primaryHref))
                    .append("' style='background:var(--scl);border-radius:28px;padding:16px;display:flex;align-items:center;gap:14px;cursor:pointer;transition:border-radius .35s cubic-bezier(.34,1.56,.64,1),background .2s' style-hover='border-radius:36px;background:var(--scn)'>")
                    .append("<span style='width:48px;height:48px;border-radius:16px;background:").append(tone).append(";display:grid;place-items:center;flex:none'><span class='material-symbols-rounded' style='font-variation-settings:\"FILL\" 1'>")
                    .append(entry.directory() ? "folder" : jar ? "extension" : disabled ? "extension_off" : "draft").append("</span></span>")
                    .append("<div style='flex:1;min-width:0'><div style='font-weight:650;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>").append(escapeHtml(entry.name()))
                    .append("</div><div style='font-size:12px;color:var(--onv)'>").append(escapeHtml(entry.kind())).append(" · ").append(entry.directory() ? "folder" : formatMaintenanceBytes(entry.sizeBytes())).append("</div></div>")
                    .append(primaryPluginAction(serverId, entry, editable)).append(deletePluginAction(serverId, entry)).append("</article>");
        }
        return cards.append("</div>").toString();
    }

    private static final String ND_ICON_BTN = "width:40px;height:40px;border-radius:20px;border:0;background:var(--bg);color:var(--on);display:grid;place-items:center;cursor:pointer;flex:none";

    private String primaryPluginAction(long serverId, PluginArtifactEntry entry, boolean editable) {
        String href = entry.directory() ? "/files?id=" + serverId + "&path=" + encodeForQuery(entry.relativePath())
                : editable ? "/files/edit?id=" + serverId + "&path=" + encodeForQuery(entry.relativePath())
                : "/server/files/download?id=" + serverId + "&path=" + encodeForQuery(entry.relativePath());
        String icon = entry.directory() ? "folder_open" : editable ? "edit" : "download";
        String label = entry.directory() ? "Open" : editable ? "Edit" : "Download";
        return "<a href='" + escapeHtml(href) + "'" + (entry.directory() || editable ? "" : " download data-m3-full") + " class='m3b' title='" + label + "' aria-label='" + label + "' style='" + ND_ICON_BTN
                + "' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px'>" + icon + "</span></a>";
    }

    private String deletePluginAction(long serverId, PluginArtifactEntry entry) {
        return "<form method='post' action='/action' style='margin:0;display:contents' " + M3.confirm("delete", "Delete " + entry.name() + "?", "It is removed from the server folder permanently.", "Delete", true) + ">"
                + "<input type='hidden' name='id' value='" + serverId + "'><input type='hidden' name='action' value='file_delete'>"
                + "<input type='hidden' name='path' value='" + escapeHtml(entry.relativePath()) + "'>"
                + "<button type='submit' title='Delete' aria-label='Delete' style='" + ND_ICON_BTN + "' style-hover='background:var(--ec);color:var(--oec)'><span class='material-symbols-rounded' style='font-size:20px'>delete</span></button></form>";
    }

    private String renderPluginShortcuts(long serverId, Path rootPath, String artifactFolder) {
        Map<String, Path> shortcuts = new LinkedHashMap<>();
        shortcuts.put(artifactFolder, rootPath.resolve(artifactFolder));
        shortcuts.put("config", rootPath.resolve("config"));
        shortcuts.put("plugins/Dash", rootPath.resolve("plugins").resolve("Dash"));
        shortcuts.put("plugins/NeoBridge", rootPath.resolve("plugins").resolve("NeoBridge"));
        shortcuts.put("server root", rootPath);
        StringBuilder html = new StringBuilder("<div style='display:flex;gap:8px;flex-wrap:wrap'>");
        int count = 0;
        Set<Path> seen = new HashSet<>();
        for (Map.Entry<String, Path> shortcut : shortcuts.entrySet()) {
            Path path = shortcut.getValue().toAbsolutePath().normalize();
            if (!path.startsWith(rootPath) || !Files.exists(path) || !seen.add(path)) {
                continue;
            }
            String relative = path.equals(rootPath) ? "" : rootPath.relativize(path).toString().replace('\\', '/');
            html.append("<a href='/files?id=").append(serverId).append("&path=").append(encodeForQuery(relative))
                    .append("' class='m3b' style='height:40px;padding:0 16px;border-radius:20px;background:var(--bg);color:var(--on);font-size:13px;font-weight:600;display:flex;align-items:center;gap:8px' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:18px;color:var(--p)'>folder_open</span>")
                    .append(escapeHtml(shortcut.getKey())).append("</a>");
            count++;
        }
        html.append("</div>");
        return count == 0 ? "<div style='font-size:13px;color:var(--onv)'>No related folders exist yet.</div>" : html.toString();
    }

    private String pluginPageScript(long serverId, String uploadTarget) {
        return "<script>(function(){"
                + "const sid='" + serverId + "',uploadTarget=\"" + escapeJson(uploadTarget) + "\";"
                + "const input=document.getElementById('plugin-upload-input'),status=document.getElementById('plugin-upload-status'),filter=document.getElementById('plugin-filter');"
                + "async function upload(files){if(!files||!files.length)return;status.textContent='Uploading '+files.length+' file(s)…';"
                + "for(let i=0;i<files.length;i++){const file=files[i];const name=String(file.name||'').replace(/^[\\\\\\/]+/,'');if(!name)continue;"
                + "const resp=await fetch('/api/files/upload?serverId='+encodeURIComponent(sid)+'&path='+encodeURIComponent(uploadTarget+'/'+name),{method:'POST',body:file,credentials:'same-origin'});"
                + "if(!resp.ok){status.textContent='';m3.toast('Upload failed for '+name);return;}status.textContent='Uploaded '+(i+1)+'/'+files.length;}"
                + "status.textContent='';m3.toast('Upload complete');m3.reload();}"
                + "if(input)input.addEventListener('change',function(){upload(input.files);});"
                + "if(filter)filter.addEventListener('input',function(){const t=filter.value.trim().toLowerCase();document.querySelectorAll('[data-plugin-row]').forEach(function(r){r.style.display=!t||r.getAttribute('data-name').indexOf(t)>=0?'':'none';});});"
                + "const ctl=new AbortController();m3.onLeave(function(){ctl.abort();});"
                + "document.addEventListener('click',function(e){const t=e.target&&e.target.closest?e.target:null;const row=t?t.closest('[data-plugin-row][data-open-href]'):null;if(!row||t.closest('a,button,input,label,form'))return;"
                + "const href=row.getAttribute('data-open-href');if(!href)return;if(href.indexOf('/server/files/download')===0){window.location.href=href;return;}m3.go(href);},{signal:ctl.signal});"
                + "})();</script>";
    }

    private String renderFilesPage(long serverId, String relativeDir) {
        Optional<ServerContext> contextOpt = resolveServerContext(serverId);
        if (contextOpt.isEmpty()) {
            return HtmlTemplate.page("Files", "/files", M3.empty("dns", "Server not found", null));
        }
        ServerContext context = contextOpt.get();
        Path rootPath = context.rootPath();
        Path directory = resolveSafePath(rootPath, relativeDir);
        if (directory == null || !Files.isDirectory(directory)) {
            directory = rootPath;
        }
        List<Path> entries = new ArrayList<>();
        try (var stream = Files.list(directory)) {
            stream.sorted(Comparator.<Path, Boolean>comparing(path -> !Files.isDirectory(path))
                            .thenComparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .forEach(entries::add);
        } catch (IOException ignored) {
        }
        String rel = rootPath.relativize(directory).toString().replace('\\', '/');
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            rows.append(renderManagedFileRow(serverId, rootPath, entries.get(i), i));
        }
        if (rows.isEmpty()) {
            rows.append("<div style='grid-column:1/-1;background:var(--scl);border-radius:28px;padding:8px'>").append(M3.empty("folder_open", "This folder is empty", "Upload files or create a new one.")).append("</div>");
        }
        StringBuilder crumbs = new StringBuilder("<div class='m3-grow-m' style='display:flex;align-items:center;gap:4px;flex-wrap:wrap;flex:1;min-width:0'>");
        crumbs.append(fileCrumb("home", "server", "/files?id=" + serverId, rel.isBlank()));
        if (!rel.isBlank()) {
            StringBuilder acc = new StringBuilder();
            String[] parts = rel.split("/");
            for (int i = 0; i < parts.length; i++) {
                if (acc.length() > 0) acc.append('/');
                acc.append(parts[i]);
                crumbs.append("<span class='material-symbols-rounded' style='color:var(--ol);font-size:18px'>chevron_right</span>")
                        .append(fileCrumb("folder", parts[i], "/files?id=" + serverId + "&path=" + encodeForQuery(acc.toString()), i == parts.length - 1));
            }
        }
        crumbs.append("</div>");
        String tonal = "height:48px;padding:0 18px;border:0;border-radius:24px;background:var(--sc2);color:var(--osc2);font-size:14px;font-weight:600;display:flex;align-items:center;gap:8px;cursor:pointer";
        String content = HtmlTemplate.statsHeader(ServerStateCache.getSnapshot(serverId, context.server()), serverId)
                + "<div data-screen-label=\"Files\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + "<div style='display:flex;align-items:center;gap:8px;flex-wrap:wrap'>" + crumbs
                + "<button id='file-refresh' type='button' title='Refresh' aria-label='Refresh' style='width:48px;height:48px;border-radius:24px;border:0;background:var(--sch);color:var(--on);display:grid;place-items:center;cursor:pointer'><span class='material-symbols-rounded'>refresh</span></button>"
                + "<button id='file-new-folder' type='button' class='m3-half-m' style='" + tonal + "'><span class='material-symbols-rounded' style='font-size:20px'>create_new_folder</span>Folder</button>"
                + "<button id='file-new-file' type='button' class='m3-half-m' style='" + tonal + "'><span class='material-symbols-rounded' style='font-size:20px'>note_add</span>File</button>"
                + "<label class='m3b m3-half-m' style='height:48px;padding:0 18px;border-radius:24px;background:var(--sc2);color:var(--osc2);font-size:14px;font-weight:600;display:flex;align-items:center;gap:8px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:20px'>drive_folder_upload</span>Upload folder<input id='upload-folder-input' type='file' webkitdirectory directory multiple hidden></label>"
                + "<label class='m3b m3-half-m' style='height:48px;padding:0 20px;border-radius:16px;background:var(--p);color:var(--op);font-size:14px;font-weight:600;display:flex;align-items:center;gap:8px;cursor:pointer' style-hover='border-radius:24px'><span class='material-symbols-rounded' style='font-size:20px'>upload</span>Upload files<input id='upload-file-input' type='file' multiple hidden></label>"
                + "</div>"
                + "<div style='display:flex;align-items:center;gap:8px;flex-wrap:wrap'><span id='file-count' style='height:28px;padding:0 12px;border-radius:14px;background:var(--sch);color:var(--onv);font-size:12px;font-weight:600;display:flex;align-items:center'>" + entries.size() + " items</span>"
                + "<span style='font:12px \"JetBrains Mono\",monospace;color:var(--onv);overflow-wrap:anywhere'>" + escapeHtml(rootPath.toString()) + (rel.isBlank() ? "" : "/" + escapeHtml(rel)) + "</span>"
                + "<span id='upload-status' role='status' aria-live='polite' style='font-size:13px;color:var(--onv)'></span></div>"
                + "<div id='file-rows' style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(260px,100%),1fr));gap:8px'>" + rows + "</div>"
                + "</div>"
                + "<form id='file-mkdir-form' method='post' action='/action' hidden><input type='hidden' name='id' value='" + serverId + "'><input type='hidden' name='action' value='file_mkdir'><input type='hidden' name='path' value=''></form>"
                + renderFilesPageScript(serverId, rel);
        return HtmlTemplate.page("Files", "/files", content,
                new HtmlTemplate.Header("files", context.server().name(), "File manager", "/"));
    }

    private String fileCrumb(String icon, String label, String href, boolean current) {
        return "<a href='" + href + "' class='m3b' style='height:40px;padding:0 14px;border-radius:20px;background:" + (current ? "var(--sc2)" : "transparent") + ";color:"
                + (current ? "var(--osc2)" : "var(--onv)") + ";font-size:14px;font-weight:600;display:flex;align-items:center;gap:6px'><span class='material-symbols-rounded' style='font-size:18px'>"
                + icon + "</span>" + escapeHtml(label) + "</a>";
    }

    private String renderManagedFileRow(long serverId, Path rootPath, Path entry, int itemId) {
        String name = entry.getFileName().toString();
        String entryRel = rootPath.relativize(entry).toString().replace('\\', '/');
        boolean directory = Files.isDirectory(entry);
        boolean editable = !directory && isEditableManagedFile(name);
        String lower = name.toLowerCase(Locale.ROOT);
        String openHref = directory ? "/files?id=" + serverId + "&path=" + encodeForQuery(entryRel)
                : editable ? "/files/edit?id=" + serverId + "&path=" + encodeForQuery(entryRel)
                : "/server/files/download?id=" + serverId + "&path=" + encodeForQuery(entryRel);
        String icon = directory ? "folder" : lower.endsWith(".jar") ? "deployed_code" : lower.endsWith(".zip") || lower.endsWith(".gz") ? "folder_zip"
                : lower.endsWith(".log") ? "receipt_long" : "description";
        String tone = directory ? "var(--sc2);color:var(--osc2)" : lower.endsWith(".jar") ? "var(--tc);color:var(--otc)" : "var(--sch);color:var(--onv)";
        String primaryLabel = directory ? "Open" : editable ? "Edit" : "Download";
        String renameFormId = "file-rename-" + itemId;
        String btn = "width:36px;height:36px;border-radius:18px;border:0;background:transparent;color:var(--onv);display:grid;place-items:center;cursor:pointer;flex:none";
        return "<div tabindex='0' role='link' aria-label='" + primaryLabel + " " + escapeHtml(name) + "' data-file-row data-open-href='" + escapeHtml(openHref)
                + "' data-file-download='" + (!directory && !editable) + "' style='display:flex;align-items:center;gap:12px;padding:8px 6px 8px 8px;border-radius:20px;background:var(--scl);cursor:pointer;transition:background .2s' style-hover='background:var(--sch)'>"
                + "<span style='width:44px;height:44px;border-radius:14px;background:" + tone + ";display:grid;place-items:center;flex:none'><span class='material-symbols-rounded' style='font-variation-settings:\"FILL\" 1'>" + icon + "</span></span>"
                + "<span style='flex:1;min-width:0'><span style='display:block;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>" + escapeHtml(name) + "</span>"
                + "<span style='display:block;font-size:12px;color:var(--onv)'>" + (directory ? "Folder" : safeFileSize(entry)) + "</span></span>"
                + "<form id='" + renameFormId + "' method='post' action='/action' style='margin:0;display:contents'><input type='hidden' name='id' value='" + serverId + "'><input type='hidden' name='action' value='file_rename'>"
                + "<input type='hidden' name='path' value='" + escapeHtml(entryRel) + "'><input type='hidden' name='new_name' value=''>"
                + "<button type='button' data-file-rename data-form-id='" + renameFormId + "' data-current-name='" + escapeHtml(name) + "' title='Rename' aria-label='Rename " + escapeHtml(name)
                + "' style='" + btn + "' style-hover='background:var(--schh);color:var(--on)'><span class='material-symbols-rounded' style='font-size:20px'>drive_file_rename_outline</span></button></form>"
                + "<form method='post' action='/action' style='margin:0;display:contents' " + M3.confirm("delete", (directory ? "Delete the folder " : "Delete ") + name + "?", directory ? "The folder and everything inside it is removed permanently." : "The file is removed permanently.", "Delete", true) + ">"
                + "<input type='hidden' name='id' value='" + serverId + "'><input type='hidden' name='action' value='file_delete'><input type='hidden' name='path' value='" + escapeHtml(entryRel) + "'>"
                + "<button type='submit' title='Delete' aria-label='Delete " + escapeHtml(name) + "' style='" + btn + "' style-hover='background:var(--ec);color:var(--oec)'><span class='material-symbols-rounded' style='font-size:20px'>delete</span></button></form>"
                + "</div>";
    }

    private String renderFilesPageScript(long serverId, String currentDir) {
        return "<script>(function(){"
                + "const controller=new AbortController();m3.onLeave(function(){controller.abort();});const eventOptions={signal:controller.signal};"
                + "const sid='" + serverId + "',currentDir=\"" + escapeJson(currentDir) + "\";const fileInput=document.getElementById('upload-file-input'),folderInput=document.getElementById('upload-folder-input'),status=document.getElementById('upload-status');"
                + "function setStatus(t){if(status)status.textContent=t||'';}"
                + "function clean(v){return String(v||'').replace(/^\\/+|\\/+$/g,'');}function join(b,n){b=clean(b);n=clean(n);return b&&n?b+'/'+n:(b||n);}function validName(n){return Boolean(n)&&n.indexOf('/')<0&&n.indexOf('\\\\')<0&&n.indexOf('..')<0;}"
                + "async function sendFiles(files,useRelative){if(!files||!files.length)return;let uploaded=0,failed=0;setStatus('Uploading '+files.length+' file(s)…');"
                + "for(let i=0;i<files.length;i++){const file=files[i],relative=useRelative&&file.webkitRelativePath?file.webkitRelativePath:file.name,target=join(currentDir,relative);if(!target){failed++;continue;}"
                + "try{const resp=await fetch('/api/files/upload?serverId='+encodeURIComponent(sid)+'&path='+encodeURIComponent(target),{method:'POST',body:file,credentials:'same-origin'});if(resp.ok){uploaded++;setStatus('Uploaded '+uploaded+'/'+files.length);}else{failed++;}}catch(_){failed++;}}"
                + "if(fileInput)fileInput.value='';if(folderInput)folderInput.value='';setStatus('');m3.toast(uploaded?('Uploaded '+uploaded+(failed?' · '+failed+' failed':'')):'Upload failed. No files were changed.');if(uploaded)m3.reload();}"
                + "window.ndFilesUpload=sendFiles;if(fileInput)fileInput.addEventListener('change',function(){sendFiles(fileInput.files,false);},eventOptions);if(folderInput)folderInput.addEventListener('change',function(){sendFiles(folderInput.files,true);},eventOptions);"
                + "function openRow(row){const href=row&&row.dataset.openHref;if(!href)return;if(row.dataset.fileDownload==='true'){location.href=href;return;}m3.go(href);}"
                + "document.addEventListener('click',async function(e){const target=e.target&&e.target.closest?e.target:null;if(!target)return;const rename=target.closest('[data-file-rename]');"
                + "if(rename){e.preventDefault();const value=await m3.ask({icon:'drive_file_rename_outline',title:'Rename',input:'line',inputLabel:'New name',value:rename.dataset.currentName||'',cta:'Rename'});if(typeof value!=='string')return;const next=value.trim();if(!validName(next)){m3.toast('Use a name without slashes or ..');return;}"
                + "const form=document.getElementById(rename.dataset.formId);if(form){form.querySelector('input[name=new_name]').value=next;form.requestSubmit();}return;}"
                + "const row=target.closest('[data-file-row][data-open-href]');if(!row||target.closest('a,button,input,label,form'))return;e.preventDefault();openRow(row);},eventOptions);"
                + "document.addEventListener('keydown',function(e){const row=e.target&&e.target.closest?e.target.closest('[data-file-row][data-open-href]'):null;if(!row||(e.key!=='Enter'&&e.key!==' '))return;e.preventDefault();openRow(row);},eventOptions);"
                + "const newFile=document.getElementById('file-new-file');if(newFile)newFile.addEventListener('click',async function(){const value=await m3.ask({icon:'note_add',title:'New file',input:'line',inputLabel:'File name',placeholder:'notes.txt',cta:'Create'});if(typeof value!=='string')return;const name=value.trim();if(!validName(name)){m3.toast('Use a name without slashes or ..');return;}m3.go('/files/edit?id='+encodeURIComponent(sid)+'&path='+encodeURIComponent(join(currentDir,name)));},eventOptions);"
                + "const newFolder=document.getElementById('file-new-folder');if(newFolder)newFolder.addEventListener('click',async function(){const value=await m3.ask({icon:'create_new_folder',title:'New folder',input:'line',inputLabel:'Folder name',cta:'Create'});if(typeof value!=='string')return;const name=value.trim();if(!validName(name)){m3.toast('Use a name without slashes or ..');return;}const form=document.getElementById('file-mkdir-form');form.querySelector('input[name=path]').value=join(currentDir,name);form.requestSubmit();},eventOptions);"
                + "const refresh=document.getElementById('file-refresh');if(refresh)refresh.addEventListener('click',function(){m3.reload();},eventOptions);"
                + "})();</script>";
    }

    private boolean isEditableManagedFile(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return isEditablePluginConfig(lower)
                || lower.endsWith(".cfg") || lower.endsWith(".ini") || lower.endsWith(".xml")
                || lower.endsWith(".md") || lower.endsWith(".log") || lower.endsWith(".sh")
                || lower.endsWith(".bat") || lower.endsWith(".cmd") || lower.endsWith(".ps1")
                || lower.endsWith(".html") || lower.endsWith(".css") || lower.endsWith(".js")
                || lower.endsWith(".ts") || lower.endsWith(".java") || lower.endsWith(".py");
    }

    private String safeFileSize(Path entry) {
        try {
            return formatMaintenanceBytes(Files.size(entry));
        } catch (IOException ignored) {
            return "-";
        }
    }

    private String renderFileEditor(long serverId, String relPath) {
        Optional<ServerContext> contextOpt = resolveServerContext(serverId);
        if (contextOpt.isEmpty()) {
            return HtmlTemplate.page("Edit File", "/files", M3.empty("dns", "Server not found", null));
        }
        ServerContext context = contextOpt.get();
        Path file = resolveSafePath(context.rootPath(), relPath);
        String parent = parentDirectoryOf(relPath);
        String backHref = "/files?id=" + serverId + (parent.isBlank() ? "" : "&path=" + encodeForQuery(parent));
        if (file == null || Files.isDirectory(file)) {
            return HtmlTemplate.page("Edit File", "/files", "<section style='background:var(--scl);border-radius:32px;padding:8px'>" + M3.empty("error", "Invalid file path", "Return to the file manager and pick a file.") + "</section>",
                    new HtmlTemplate.Header("files", "Invalid file", context.server().name(), backHref));
        }
        boolean exists = Files.exists(file);
        boolean supported = !exists || isEditableManagedFile(file.getFileName().toString());
        boolean tooLarge = false;
        boolean readFailed = false;
        String fileContent = "";
        if (exists && supported) {
            try {
                tooLarge = Files.size(file) > 1024L * 1024L;
                if (!tooLarge) {
                    fileContent = Files.readString(file, StandardCharsets.UTF_8);
                }
            } catch (IOException ignored) {
                readFailed = true;
            }
        }
        boolean canSave = supported && !tooLarge && !readFailed;
        String warning = !supported ? "This file type is treated as binary and cannot be edited safely in the browser."
                : tooLarge ? "This file is larger than the 1 MiB browser-editor limit. It was not loaded and cannot be overwritten here."
                : readFailed ? "The file could not be read. No changes can be saved from this page." : "";
        String content = "<div data-screen-label=\"Editor\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + (warning.isBlank() ? "" : M3.banner("warning", warning, "warn"))
                + "<section style='background:var(--scl0);border-radius:32px;overflow:hidden;display:flex;flex-direction:column'>"
                + "<div style='display:flex;align-items:center;gap:10px;padding:14px 20px;flex-wrap:wrap'><span class='material-symbols-rounded' style='color:var(--p)'>edit_document</span>"
                + "<span style='flex:1;min-width:0;font:13px \"JetBrains Mono\",monospace;color:var(--onv);overflow-wrap:anywhere'>/" + escapeHtml(relPath) + "</span>"
                + (!supported && exists ? M3.linkButton("tonal", "download", "Download", "/server/files/download?id=" + serverId + "&path=" + encodeForQuery(relPath), "download data-m3-full") : "")
                + "</div>"
                + "<form id='managed-file-editor' method='post' action='/save' style='margin:0;display:flex;flex-direction:column'>"
                + "<input type='hidden' name='id' value='" + serverId + "'><input type='hidden' name='path' value='" + escapeHtml(relPath) + "'>"
                + "<textarea id='managed-file-content' name='content' spellcheck='false' aria-label='File content' style='min-height:calc(100dvh - 340px);height:60vh;width:100%;box-sizing:border-box;resize:vertical;border:0;border-top:1px solid var(--olv);background:transparent;color:var(--on);padding:16px 20px;font:13.5px/22px \"JetBrains Mono\",monospace;outline:none;tab-size:4'"
                + (canSave ? "" : " disabled") + ">" + escapeHtml(fileContent) + "</textarea>"
                + "<div class='m3-savebar' style='display:flex;align-items:center;gap:12px;flex-wrap:wrap;padding:12px 16px;border-top:1px solid var(--olv)'><span id='file-editor-status' role='status' aria-live='polite' style='flex:1;font-size:13px;color:var(--onv)'></span>"
                + M3.linkButton("text", null, "Cancel", backHref, null)
                + "<button id='file-editor-save' type='submit' style='height:48px;padding:0 22px;border:0;border-radius:16px;background:var(--p);color:var(--op);font-size:15px;font-weight:600;display:flex;align-items:center;gap:8px;cursor:pointer'" + (canSave ? "" : " disabled")
                + "><span class='material-symbols-rounded' style='font-size:20px'>save</span><span>Save</span></button></div></form></section></div>"
                + renderFileEditorScript(exists);
        return HtmlTemplate.page(exists ? "Edit File" : "Create File", "/files", content,
                new HtmlTemplate.Header("editor", file.getFileName().toString(), context.server().name() + (exists ? " · edit file" : " · new file"), backHref));
    }

    private String renderFileEditorScript(boolean fileExisted) {
        return "<script>(function(){let existed=" + fileExisted + ";const form=document.getElementById('managed-file-editor'),button=document.getElementById('file-editor-save'),status=document.getElementById('file-editor-status'),area=document.getElementById('managed-file-content');if(!form||!button||button.disabled)return;"
                + "let dirty=false;area.addEventListener('input',function(){dirty=true;status.textContent='Unsaved changes';});"
                + "area.addEventListener('keydown',function(e){if(e.key==='Tab'){e.preventDefault();const s=area.selectionStart,en=area.selectionEnd;area.value=area.value.slice(0,s)+'    '+area.value.slice(en);area.selectionStart=area.selectionEnd=s+4;}if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='s'){e.preventDefault();form.requestSubmit();}});"
                + "form.addEventListener('submit',async function(e){e.preventDefault();m3.busy(button,true);status.textContent='Saving changes…';"
                + "try{const response=await fetch('/save',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams(new FormData(form)),credentials:'same-origin'});const data=await response.json().catch(function(){return{success:false,error:'Invalid server response'};});"
                + "if(!response.ok||!data.success)throw new Error(data.error||'Save failed');status.textContent=existed?'Saved · the previous version was kept as a backup':'File created';existed=true;dirty=false;m3.toast('File saved');}"
                + "catch(error){status.textContent=error&&error.message?error.message:'Save failed';m3.toast(status.textContent);}finally{m3.busy(button,false);}});"
                + "})();</script>";
    }

    private String renderLoginPage() {
        return LoginPage.render();
    }

    private String renderLoginPageWithError(String error) {
        return LoginPage.render(error);
    }

    private void warmServerStatesForUser(long userId) {
        if (databaseManager == null || userId <= 0) {
            return;
        }
        try {
            for (DatabaseManager.ServerRecord server : databaseManager.getServersForUser(userId)) {
                ServerStateCache.getSnapshot(server.id(), server);
            }
        } catch (Exception ex) {
            logger.fine("Server state warmup skipped: " + ex.getMessage());
        }
    }

    private String getQueryParam(String query, String key) {
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            if (pair.length == 2 && key.equals(pair[0])) {
                return URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private Map<String, List<String>> rolesWithPermissionsAsLists() {
        if (auth == null) {
            return Map.of();
        }
        Map<String, List<String>> converted = new HashMap<>();
        for (Map.Entry<String, Set<String>> entry : auth.getRolesWithPermissions().entrySet()) {
            converted.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
        return converted;
    }

    /**
     * Decodes one form field. A malformed percent-escape makes
     * {@link URLDecoder} throw, so an undecodable field is kept raw rather than
     * aborting the whole request with an unhandled exception.
     */
    private static String decodeFormValue(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return raw;
        }
    }

    private Map<String, String> parseFormData(String formData) {
        Map<String, String> map = new HashMap<>();
        if (formData != null && !formData.isBlank()) {
            for (String pair : formData.split("&")) {
                String[] keyVal = pair.split("=", 2);
                if (keyVal.length == 2) {
                    map.put(decodeFormValue(keyVal[0]), decodeFormValue(keyVal[1]));
                } else if (keyVal.length == 1) {
                    map.put(decodeFormValue(keyVal[0]), "");
                }
            }
        }
        String requestUri = REQUEST_URI_CONTEXT.get();
        if (requestUri != null) {
            logger.info("[HTTP-Params] Extracted keys for " + requestUri + ": " + map.keySet());
        }
        return map;
    }

    private String extractMultipartBoundary(String contentType) {
        if (contentType == null) {
            return "";
        }
        for (String part : contentType.split(";")) {
            String token = part.trim();
            if (token.startsWith("boundary=")) {
                String boundary = token.substring("boundary=".length()).trim();
                if (boundary.startsWith("\"") && boundary.endsWith("\"") && boundary.length() > 1) {
                    boundary = boundary.substring(1, boundary.length() - 1);
                }
                return boundary;
            }
        }
        return "";
    }

    private List<MultipartPart> parseMultipartFormData(byte[] payload, String boundary) {
        if (payload == null || payload.length == 0 || boundary == null || boundary.isBlank()) {
            return List.of();
        }
        String delimiter = "--" + boundary;
        String raw = new String(payload, StandardCharsets.ISO_8859_1);
        String[] chunks = raw.split(java.util.regex.Pattern.quote(delimiter));
        List<MultipartPart> parts = new ArrayList<>();
        for (String chunk : chunks) {
            if (chunk == null) {
                continue;
            }
            String piece = chunk;
            if (piece.startsWith("\r\n")) {
                piece = piece.substring(2);
            }
            if (piece.endsWith("\r\n")) {
                piece = piece.substring(0, piece.length() - 2);
            }
            if (piece.equals("--") || piece.isBlank()) {
                continue;
            }

            int headerEnd = piece.indexOf("\r\n\r\n");
            if (headerEnd < 0) {
                continue;
            }
            String headers = piece.substring(0, headerEnd);
            String body = piece.substring(headerEnd + 4);

            String name = "";
            String filename = null;
            for (String line : headers.split("\r\n")) {
                String lower = line.toLowerCase(Locale.ROOT);
                if (!lower.startsWith("content-disposition:")) {
                    continue;
                }
                for (String attr : line.split(";")) {
                    String token = attr.trim();
                    if (token.startsWith("name=")) {
                        name = stripQuotes(token.substring(5));
                    } else if (token.startsWith("filename=")) {
                        filename = stripQuotes(token.substring(9));
                    }
                }
            }

            byte[] data = body.getBytes(StandardCharsets.ISO_8859_1);
            parts.add(new MultipartPart(name, filename, data));
        }
        return parts;
    }

    private String stripQuotes(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length() >= 2) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private String firstPartValue(List<MultipartPart> parts, String name) {
        for (MultipartPart part : parts) {
            if (name.equals(part.name()) && (part.fileName() == null || part.fileName().isBlank())) {
                return new String(part.data(), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private List<String> allPartValues(List<MultipartPart> parts, String name) {
        List<String> values = new ArrayList<>();
        for (MultipartPart part : parts) {
            if (name.equals(part.name()) && (part.fileName() == null || part.fileName().isBlank())) {
                values.add(new String(part.data(), StandardCharsets.UTF_8));
            }
        }
        return values;
    }

    private String normalizeUploadRelativePath(String relativePath, String fallbackFileName) {
        String rel = trimToEmpty(relativePath).replace('\\', '/');
        if (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        if (rel.isBlank()) {
            rel = trimToEmpty(fallbackFileName);
        }
        rel = rel.replace("..", "");
        return rel;
    }

    private List<String> readNativeConsoleLines(Path serverRoot, int maxLines) {
        if (serverRoot == null) {
            return List.of();
        }
        Path latestLog = serverRoot.resolve("logs").resolve("latest.log");
        Path screenLog = serverRoot.resolve("logs").resolve("neodash-screen.log");
        Path fallbackLog = serverRoot.resolve("server.log");
        Path logFile = Files.isRegularFile(latestLog) ? latestLog : (Files.isRegularFile(screenLog) ? screenLog : fallbackLog);
        if (!Files.isRegularFile(logFile)) {
            return List.of();
        }
        Deque<String> tail = new ArrayDeque<>();
        try (BufferedReader reader = Files.newBufferedReader(logFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                tail.addLast(line);
                if (tail.size() > maxLines) {
                    tail.removeFirst();
                }
            }
        } catch (IOException ignored) {
        }
        return new ArrayList<>(tail);
    }

    private boolean isTcpPortReachable(String host, int port, int timeoutMillis) {
        if (port <= 0 || port > 65535) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), timeoutMillis);
            return true;
        } catch (SocketTimeoutException | java.net.ConnectException ex) {
            return false;
        } catch (IOException ex) {
            return false;
        }
    }

    private NativeStatusData collectNativeStatusData(long serverId, DatabaseManager.ServerRecord server) {
        if (server == null) {
            return new NativeStatusData(false, -1L, 0.0d, 0.0d, 0L, 0L, "Unknown", List.of(), 0);
        }

        boolean online = isTcpPortReachable(resolveProbeHost(server), server.port(), 1000);
        long pid = -1L;
        double tps = 0.0d;
        double cpu = 0.0d;
        long ramMb = 0L;
        long maxRamObserved = 0L;

        if (online) {
            Optional<Long> pidOpt = NativeMetricsCollector.findPidByDirectory(server.pathToDir());
            if (pidOpt.isPresent()) {
                pid = pidOpt.get();
                NativeMetricsCollector.JvmMetrics jvmMetrics = NativeMetricsCollector.getJvmMetrics(pid);
                tps = Math.max(0.0d, jvmMetrics.tps());
                cpu = Math.max(0.0d, jvmMetrics.cpuUsage());
                ramMb = Math.max(0L, jvmMetrics.usedRamMb());
            }
        }

        Path rootPath;
        try {
            rootPath = resolveHostPath(server.pathToDir());
        } catch (Exception ex) {
            rootPath = null;
        }
        NativeLogState logState = updateNativeLogState(serverId, rootPath);
        if (ramMb > logState.maxRamObserved()) {
            logState.setMaxRamObserved(ramMb);
        }
        maxRamObserved = logState.maxRamObserved();

        if (logState.version() == null || "Unknown".equalsIgnoreCase(logState.version())) {
            String guessed = inferVersionFromProcess(pid, server.startCommand());
            if (!guessed.isBlank()) {
                logState.setVersion(guessed);
            }
        }
        int playerCount = logState.onlinePlayers().size();
        int chunks = 256 + (playerCount * 441);

        return new NativeStatusData(
                online,
                pid,
                tps,
                cpu,
                ramMb,
                maxRamObserved,
                logState.version(),
                new ArrayList<>(logState.onlinePlayers()),
                chunks);
    }

    private NativeLogState updateNativeLogState(long serverId, Path serverRoot) {
        NativeLogState state = nativeLogStates.computeIfAbsent(serverId,
                key -> new NativeLogState("Unknown", 0L, "", 0L, new java.util.LinkedHashSet<>()));
        if (serverRoot == null) {
            return state;
        }

        Path latestLog = serverRoot.resolve("logs").resolve("latest.log");
        Path fallbackLog = serverRoot.resolve("server.log");
        Path logFile = Files.isRegularFile(latestLog) ? latestLog : fallbackLog;
        if (!Files.isRegularFile(logFile)) {
            return state;
        }

        String logPath = logFile.toAbsolutePath().normalize().toString();
        if (!logPath.equals(state.logFilePath())) {
            state = new NativeLogState(state.version(), 0L, logPath, state.maxRamObserved(),
                    new java.util.LinkedHashSet<>(state.onlinePlayers()));
        }

        try (RandomAccessFile raf = new RandomAccessFile(logFile.toFile(), "r")) {
            long fileLength = raf.length();
            long offset = state.offset();
            if (offset > fileLength) {
                // Log rotated/truncated.
                offset = 0L;
                state.onlinePlayers().clear();
            }

            raf.seek(offset);
            String line;
            while ((line = raf.readLine()) != null) {
                String decoded = new String(line.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);

                Matcher versionMatcher = MC_VERSION_PATTERN.matcher(decoded);
                if (versionMatcher.find()) {
                    String version = versionMatcher.group(1).trim();
                    if (!version.isBlank()) {
                        state.setVersion(version);
                    }
                }

                Matcher joinMatcher = PLAYER_JOIN_PATTERN.matcher(decoded);
                if (joinMatcher.find()) {
                    state.onlinePlayers().add(joinMatcher.group(1));
                }

                Matcher leaveMatcher = PLAYER_LEAVE_PATTERN.matcher(decoded);
                if (leaveMatcher.find()) {
                    state.onlinePlayers().remove(leaveMatcher.group(1));
                }
            }

            state.setOffset(raf.getFilePointer());
            state.setLogFilePath(logPath);
        } catch (IOException ex) {
            logger.fine("Native log parser skipped for server #" + serverId + ": " + ex.getMessage());
        }

        nativeLogStates.put(serverId, state);
        return state;
    }

    private String toJsonArray(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(escapeJson(values.get(i))).append('"');
        }
        sb.append(']');
        return sb.toString();
    }

    private String inferVersionFromProcess(long pid, String fallbackText) {
        try {
            Optional<ProcessHandle> handle = ProcessHandle.of(pid);
            if (handle.isPresent()) {
                String cmd = handle.get().info().commandLine().orElse("");
                Matcher matcher = VERSION_FALLBACK_PATTERN.matcher(cmd);
                if (matcher.find()) {
                    return matcher.group(1);
                }
            }
        } catch (Exception ignored) {
        }

        String fallback = trimToEmpty(fallbackText);
        Matcher matcher = VERSION_FALLBACK_PATTERN.matcher(fallback);
        return matcher.find() ? matcher.group(1) : "";
    }

    private void sendJsonResponse(HttpExchange exchange, int status, String json) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        sendResponseWithStatus(exchange, status, json == null ? "{}" : json);
    }

    private record MultipartPart(String name, String fileName, byte[] data) {
    }

    private record NativeStatusData(boolean online, long pid, double tps, double cpu, long ramMb, long maxRamObserved,
            String version,
            List<String> players, int chunks) {
        int playerCount() {
            return players == null ? 0 : players.size();
        }
    }

    private static final class NativeLogState {
        private String version;
        private long offset;
        private String logFilePath;
        private long maxRamObserved;
        private final java.util.Set<String> onlinePlayers;

        private NativeLogState(String version, long offset, String logFilePath, long maxRamObserved,
                java.util.Set<String> onlinePlayers) {
            this.version = version == null || version.isBlank() ? "Unknown" : version;
            this.offset = Math.max(0L, offset);
            this.logFilePath = logFilePath == null ? "" : logFilePath;
            this.maxRamObserved = Math.max(0L, maxRamObserved);
            this.onlinePlayers = onlinePlayers == null ? new java.util.LinkedHashSet<>() : onlinePlayers;
        }

        private String version() {
            return version;
        }

        private void setVersion(String version) {
            this.version = version == null || version.isBlank() ? this.version : version;
        }

        private long offset() {
            return offset;
        }

        private void setOffset(long offset) {
            this.offset = Math.max(0L, offset);
        }

        private String logFilePath() {
            return logFilePath;
        }

        private void setLogFilePath(String logFilePath) {
            this.logFilePath = logFilePath == null ? "" : logFilePath;
        }

        private long maxRamObserved() {
            return maxRamObserved;
        }

        private void setMaxRamObserved(long maxRamObserved) {
            this.maxRamObserved = Math.max(this.maxRamObserved, Math.max(0L, maxRamObserved));
        }

        private java.util.Set<String> onlinePlayers() {
            return onlinePlayers;
        }
    }

    private List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String part : raw.split(",")) {
            String item = part == null ? "" : part.trim();
            if (!item.isBlank()) {
                values.add(item);
            }
        }
        return values;
    }

    private String encodeForQuery(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    /** Expands a leading {@code ~} to the current user's home directory. */
    private static String expandHome(String path) {
        if (path == null || path.isEmpty()) return path;
        if (path.equals("~") || path.startsWith("~/") || path.startsWith("~\\")) {
            return System.getProperty("user.home") + path.substring(1);
        }
        return path;
    }

    private String resolveCurrentNeoDashVersion() {
        String fromProperty = System.getProperty("neodash.version", "").trim();
        if (!fromProperty.isBlank()) {
            return fromProperty;
        }
        Package pkg = NeoDash.class.getPackage();
        if (pkg != null) {
            String implVersion = pkg.getImplementationVersion();
            if (implVersion != null && !implVersion.isBlank()) {
                return implVersion.trim();
            }
        }
        return "0.0.0";
    }

    /** Role NeoDash vouches for on a server panel: admins stay admins, everyone else becomes a moderator there. */
    private String ssoRoleFor(String username) {
        if (auth != null && auth.isMainAdmin(username)) return "ADMIN";
        String role = databaseManager == null ? "" : databaseManager.getUserByUsername(username)
                .map(DatabaseManager.UserRecord::globalRole).orElse("");
        role = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        return "ADMIN".equals(role) || "MAIN_ADMIN".equals(role) ? "ADMIN" : "MODERATOR";
    }

    /** True when the server's plugin panel accepts connections (a plain TCP probe, so it works for HTTP and HTTPS). */
    private boolean pluginInterfaceReachable(DatabaseManager.ServerRecord server) {
        Integer port = server == null ? null : server.dashPort();
        if (port == null || port < 1 || port > 65535) {
            return true; // nothing to probe: keep the previous behaviour
        }
        String configured = server.ipAddress() == null || server.ipAddress().isBlank() ? "127.0.0.1" : normalizeConfiguredHost(server.ipAddress());
        java.util.LinkedHashSet<String> hosts = new java.util.LinkedHashSet<>();
        hosts.add(configured);
        hosts.add("127.0.0.1");
        for (String host : hosts) {
            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress(host, port), 400);
                return true;
            } catch (java.io.IOException | RuntimeException e) {
                // try the next candidate
            }
        }
        return false;
    }

    private void sendPluginStartingPage(HttpExchange exchange, DatabaseManager.ServerRecord server, long serverId, int attempt) throws IOException {
        final String Q = String.valueOf((char) 34);
        String again = "/server/plugin-dashboard?id=" + serverId + "&wait=" + attempt;
        String page = "<!doctype html><html lang=" + Q + "en" + Q + "><head><meta charset=" + Q + "utf-8" + Q + ">"
                + "<meta name=" + Q + "viewport" + Q + " content=" + Q + "width=device-width,initial-scale=1" + Q + ">"
                + "<meta http-equiv=" + Q + "refresh" + Q + " content=" + Q + "2;url=" + again + Q + ">"
                + "<title>Server is starting</title></head>"
                + "<body style=" + Q + "margin:0;min-height:100vh;display:grid;place-items:center;background:#0f1416;color:#dfe3e7;font-family:system-ui,sans-serif" + Q + ">"
                + "<main style=" + Q + "max-width:440px;padding:32px;border-radius:28px;background:#1b2023;text-align:center" + Q + ">"
                + "<h1 style=" + Q + "font-size:22px;margin:0 0 12px" + Q + ">" + escapeHtml(server.name()) + " is starting</h1>"
                + "<p style=" + Q + "margin:0 0 20px;color:#bfc8cc;line-height:1.5" + Q + ">The server interface is not ready yet. "
                + "This page retries automatically (attempt " + attempt + " of 4).</p>"
                + "<a href=" + Q + "/server?id=" + serverId + "&native=1" + Q + " style=" + Q + "color:#4fd8eb" + Q + ">Open the NeoDash server page instead</a>"
                + "</main></body></html>";
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Retry-After", "2");
        sendResponseWithStatus(exchange, 503, page);
    }

    private String buildSsoRedirectUrl(HttpExchange exchange, DatabaseManager.ServerRecord server, String username) {
        if (server == null || username == null || username.isBlank()) {
            return null;
        }

        String ipAddress = server.ipAddress() == null ? "" : server.ipAddress().trim();
        ipAddress = resolveSsoHost(exchange, ipAddress);
        String bridgeSecret = server.bridgeSecret() == null ? "" : server.bridgeSecret().trim();
        Integer dashPort = server.dashPort();
        if (ipAddress.isBlank() || bridgeSecret.isBlank() || dashPort == null || dashPort < 1 || dashPort > 65535) {
            return null;
        }

        long timestamp = java.time.Instant.now().getEpochSecond();

        String normalizedUsername = username.toLowerCase(Locale.ROOT);
        String ssoUser = "nd_" + normalizedUsername;
        String hmacInput = ssoUser + ":" + timestamp;
        String secretForHmac = bridgeSecret.trim();
        String signature = hmacSha256(hmacInput, secretForHmac);
        if (signature == null || signature.isBlank()) {
            return null;
        }

        String encodedUser = encodeForQuery(ssoUser);
        String encodedSignature = encodeForQuery(signature);
        String origin = requestOrigin(exchange);
        String masterUrl = origin + "/server?id=" + server.id() + "&native=1";
        String restartUrl = origin + "/server/restart-from-plugin?id=" + server.id();

        String targetUrl = buildPluginDashboardSsoUrl(server, ipAddress, dashPort);
        if (targetUrl.isBlank()) {
            return null;
        }
        String grantRole = ssoRoleFor(username);
        String grant = hmacSha256(ssoUser + ":" + timestamp + ":" + grantRole, secretForHmac);
        // Dash only saves the two addresses for the whole panel when they are signed too.
        String ret = hmacSha256(ssoUser + ":" + timestamp + ":ret:" + masterUrl + "\n" + restartUrl, secretForHmac);
        String finalUrl = targetUrl
                + "?user=" + encodedUser
                + "&timestamp=" + timestamp
                + "&signature=" + encodedSignature
                + (grant == null || grant.isBlank() ? "" : "&role=" + encodeForQuery(grantRole) + "&grant=" + encodeForQuery(grant))
                + "&master_url=" + encodeForQuery(masterUrl)
                + "&restart_url=" + encodeForQuery(restartUrl)
                + (ret == null || ret.isBlank() ? "" : "&ret=" + encodeForQuery(ret));
        return finalUrl;
    }

    private String buildPluginDashboardSsoUrl(DatabaseManager.ServerRecord server, String ipAddress, int dashPort) {
        if (server != null && server.sslEnabled()) {
            String publicUrl = normalizePublicPanelUrl(server.publicUrl(), true);
            if (!publicUrl.isBlank()) {
                return pluginDashboardSsoEndpoint(publicUrl);
            }
        }
        String host = trimToEmpty(ipAddress);
        if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        return pluginDashboardSsoEndpoint("http://" + host + ":" + dashPort);
    }

    static String pluginDashboardSsoEndpoint(String baseUrl) {
        String value = baseUrl == null ? "" : baseUrl.trim();
        if (value.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!("http".equals(scheme) || "https".equals(scheme))
                    || uri.getHost() == null || uri.getHost().isBlank()
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return "";
            }
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            while (path.endsWith("/") && !path.isEmpty()) {
                path = path.substring(0, path.length() - 1);
            }
            if (path.toLowerCase(Locale.ROOT).endsWith("/sso")) {
                path = path.substring(0, path.length() - 4) + "/sso";
            } else {
                path += "/sso";
            }
            return scheme + "://" + uri.getRawAuthority() + path;
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    private String requestOrigin(HttpExchange exchange) {
        String configuredOrigin = configuredPublicPanelOrigin();
        if (!configuredOrigin.isBlank()) {
            return configuredOrigin;
        }
        String forwarded = exchange == null ? null : exchange.getRequestHeaders().getFirst("Forwarded");
        String proto = forwardedValue(forwarded, "proto");
        String host = forwardedValue(forwarded, "host");
        if (proto.isBlank() && exchange != null) {
            proto = firstForwardedHeaderValue(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"));
        }
        if (host.isBlank() && exchange != null) {
            host = firstForwardedHeaderValue(exchange.getRequestHeaders().getFirst("X-Forwarded-Host"));
        }
        if (host.isBlank() && exchange != null) {
            host = exchange.getRequestHeaders().getFirst("Host");
        }
        if (host == null || host.isBlank()) {
            host = "localhost:" + port;
        }
        proto = "https".equalsIgnoreCase(proto) ? "https" : "http";
        return proto + "://" + host.trim();
    }

    // ---------------------------------------------------------------- AI access: API tokens and the fleet MCP server

    /** Builds the token store, the MCP state and the MCP service (called once from the constructor). */
    /** Fleet cross-check (A3): the poller over the bridge, its memory file and the visibility rule for panel users. */
    private void initFleetWatch(Path stateRoot) {
        this.fleetPool = java.util.concurrent.Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "NeoDash-FleetWatch");
            thread.setDaemon(true);
            return thread;
        });
        dash.fleet.FleetWatchStore store = new dash.fleet.FleetWatchStore(
                stateRoot.resolve("features").resolve("fleet-warnings").resolve("state.json"), System::currentTimeMillis);
        dash.fleet.NeoFleetSource source = new dash.fleet.NeoFleetSource(databaseManager, bridgeApiClient, this::resolveHostPath);
        this.fleetWatch = new dash.fleet.FleetWatchService(source, store,
                () -> dash.fleet.FleetWatchModule.settingsFrom(key -> databaseManager.getGlobalSetting(key, null)),
                this::announceFleetWarning, System::currentTimeMillis, fleetPool);
    }

    /** The servers a panel user may see (administrators: all; others: the servers assigned to them). */
    private java.util.function.LongPredicate fleetVisible(String user) {
        if (user == null || user.isBlank() || databaseManager == null) {
            return id -> false;
        }
        if (auth != null && auth.isMainAdmin(user)) {
            return id -> true;
        }
        DatabaseManager.UserRecord record = databaseManager.getUserByUsername(user).orElse(null);
        if (record == null) {
            return id -> false;
        }
        return id -> databaseManager.hasPermissionForServer(record.id(), id);
    }

    /** One new fleet warning: a panel notification per exposed server and the webhook event {@code fleet_warning}. */
    private void announceFleetWarning(dash.fleet.FleetWatchModels.Warning w) {
        String title = "Fleet warning: " + w.artifact() + " problem on " + w.sourceServerName();
        StringBuilder detail = new StringBuilder(w.title());
        NotificationCenter center = new NotificationCenter(databaseManager);
        String severity = "critical".equals(w.severity()) ? "danger" : "warning";
        for (dash.fleet.FleetWatchModels.Exposure x : w.exposures()) {
            detail.append("\n").append(x.serverName()).append(": ").append(x.rating().label());
            try {
                center.add(x.serverId(), x.serverName(), severity, title,
                        w.title() + " - " + x.rating().label() + ": " + x.reason(), "fleet:" + w.key() + ":" + x.serverId());
            } catch (RuntimeException ex) {
                logger.warning("Fleet warning notification failed: " + ex.getMessage());
            }
        }
        try {
            DiscordWebhookManager hooks = NeoDash.getDiscordWebhookManager();
            if (hooks != null) {
                hooks.dispatchEmbed(DiscordWebhookManager.EVENT_FLEET_WARNING, title,
                        detail + "\n" + w.recommendation(), "critical".equals(w.severity()) ? 0xF43F5E : 0xF59E0B);
            }
        } catch (RuntimeException ex) {
            logger.warning("Fleet warning webhook failed: " + ex.getMessage());
        }
        WebActionLogger.log("FLEET_WARNING", "problem=" + w.problemId() + " artifact=" + w.artifact() + " source=" + w.sourceServerId()
                + " level=" + w.level().name() + " exposed=" + w.exposures().size(), "system", "");
    }

    private void initAiAccess(Path stateRoot) {
        try {
            List<String> removed = dash.mcp.LegacyAiCleanup.removeProviderSecrets(stateRoot);
            if (!removed.isEmpty()) {
                WebActionLogger.log("AI_REMOVED", dash.mcp.LegacyAiCleanup.auditDetail(removed), "system", "");
            }
        } catch (RuntimeException ex) {
            logger.warning("Legacy AI cleanup failed: " + ex.getMessage());
        }
        this.apiKeyStore = dash.api.ApiKeyStore.forFile(stateRoot.resolve("api-tokens.txt"));
        this.mcpState = dash.mcp.McpState.forDir(stateRoot.resolve("mcp"));
        this.mcpService = new dash.mcp.McpService(new FleetMcpBackend(), mcpState, resolveCurrentNeoDashVersion());
    }

    /** The panel side of the fleet tools: rights of the token owner are applied on every call. */
    private final class FleetMcpBackend implements dash.mcp.FleetBackend {

        @Override
        public boolean userExists(String owner) {
            return databaseManager != null && owner != null && databaseManager.getUserByUsername(owner).isPresent();
        }

        @Override
        public boolean isMainAdmin(String owner) {
            return auth != null && auth.isMainAdmin(owner);
        }

        @Override
        public String access(String owner, long serverId, Need need) {
            String denied = "Server not found or not accessible.";
            if (databaseManager == null || owner == null || serverId <= 0) {
                return denied;
            }
            DatabaseManager.UserRecord user = databaseManager.getUserByUsername(owner).orElse(null);
            if (user == null || databaseManager.getServerById(serverId).isEmpty()
                    || !databaseManager.hasPermissionForServer(user.id(), serverId)) {
                return denied;
            }
            boolean allowed = switch (need) {
                case VIEW -> true;
                case CONSOLE -> databaseManager.hasPermissionForServer(user.id(), serverId, false, true, false);
                case CONTROL -> databaseManager.hasPermissionForServer(user.id(), serverId, true, false, false);
            };
            return allowed ? null : "You may not do this on this server (missing "
                    + (need == Need.CONSOLE ? "console" : "start/stop") + " permission of the token owner).";
        }

        @Override
        public void auditEvent(String action, String detail, String actor, String ip) {
            WebActionLogger.log(action, detail, actor == null || actor.isBlank() ? "mcp" : actor, ip == null ? "" : ip);
        }

        private List<DatabaseManager.ServerRecord> accessible(String owner) {
            return databaseManager == null || owner == null ? List.of() : databaseManager.getUserByUsername(owner)
                    .map(user -> databaseManager.getServersForUser(user.id())).orElse(List.of());
        }

        private Map<String, Object> row(DatabaseManager.ServerRecord server) {
            ServerStateCache.ServerStateSnapshot state = ServerStateCache.getSnapshot(server.id(), server);
            boolean online = state.online() || isLocalServerProcessRunning(server);
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", server.id());
            map.put("name", server.name());
            map.put("online", online);
            map.put("status", online ? (state.status() == null ? "online" : state.status()) : "offline");
            map.put("tps", Math.round(state.tps() * 100.0d) / 100.0d);
            map.put("cpuPercent", Math.round(Math.max(0, state.cpuUsage()) * 10.0d) / 10.0d);
            map.put("ramUsedMb", (long) state.ramUsedMb());
            map.put("ramMaxMb", (long) state.ramMaxMb());
            map.put("uptime", state.uptime() == null ? "" : state.uptime());
            return map;
        }

        @Override
        public List<Map<String, Object>> listServers(String owner) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (DatabaseManager.ServerRecord server : accessible(owner)) {
                rows.add(row(server));
            }
            return rows;
        }

        @Override
        public Map<String, Object> serverStatus(long serverId) {
            DatabaseManager.ServerRecord server = databaseManager.getServerById(serverId).orElseThrow();
            Map<String, Object> map = row(server);
            IntelligencePage.RuntimeMetrics live = intelligenceRuntimeMetrics(server);
            map.put("mspt", Math.round(live.mspt() * 100.0d) / 100.0d);
            map.put("playersOnline", (long) live.players());
            ServerStateCache.ServerStateSnapshot state = ServerStateCache.getSnapshot(server.id(), server);
            map.put("pluginVersion", state.dashVersion() == null ? "" : state.dashVersion());
            map.put("pluginBridge", server.usePluginInterface());
            return map;
        }

        @Override
        public Map<String, Object> fleetSummary(String owner) {
            int online = 0;
            double tps = 0;
            double cpu = 0;
            long ramUsed = 0;
            long ramMax = 0;
            List<DatabaseManager.ServerRecord> servers = accessible(owner);
            for (DatabaseManager.ServerRecord server : servers) {
                ServerStateCache.ServerStateSnapshot state = ServerStateCache.getSnapshot(server.id(), server);
                if (!state.online()) {
                    continue;
                }
                online++;
                tps += state.tps();
                cpu += Math.max(0, state.cpuUsage());
                ramUsed += Math.max(0, state.ramUsedMb());
                ramMax += Math.max(0, state.ramMaxMb());
            }
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("servers", (long) servers.size());
            map.put("online", (long) online);
            map.put("offline", (long) (servers.size() - online));
            map.put("averageTps", Math.round((online == 0 ? 0 : tps / online) * 100.0d) / 100.0d);
            map.put("averageCpuPercent", Math.round((online == 0 ? 0 : cpu / online) * 10.0d) / 10.0d);
            map.put("ramUsedMb", ramUsed);
            map.put("ramMaxMb", ramMax);
            return map;
        }

        @Override
        public Map<String, Object> performanceHistory(long serverId, int minutes, int points) {
            long since = System.currentTimeMillis() - Math.max(1, minutes) * 60_000L;
            List<Object> samples = new ArrayList<>();
            for (dash.data.FleetHistory.Sample sample : fleetHistory.series(serverId, since, Math.max(1, Math.min(240, points)))) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("time", sample.at());
                entry.put("tps", Math.round(sample.tps() * 100.0f) / 100.0d);
                entry.put("cpuPercent", Math.round(sample.cpu() * 10.0f) / 10.0d);
                entry.put("ramMb", (long) sample.ramMb());
                entry.put("players", (long) sample.players());
                samples.add(entry);
            }
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("server", serverId);
            map.put("minutes", (long) minutes);
            map.put("count", (long) samples.size());
            map.put("samples", samples);
            return map;
        }

        @Override
        public List<String> consoleLines(long serverId, int lines) {
            DatabaseManager.ServerRecord server = databaseManager.getServerById(serverId).orElse(null);
            if (server == null) {
                return null;
            }
            List<String> out = null;
            if (server.usePluginInterface()) {
                try {
                    String body = bridgeApiClient.fetchConsoleLogs(server).get(4, TimeUnit.SECONDS);
                    out = parseConsoleBody(body);
                } catch (Exception ignored) {
                    out = null;
                }
            }
            if (out == null) {
                String local = getConsoleOutput(serverId);
                out = local == null || local.isBlank() ? null : new ArrayList<>(List.of(local.split("\\R")));
            }
            if (out == null) {
                return null;
            }
            int from = Math.max(0, out.size() - Math.max(1, lines));
            List<String> cut = new ArrayList<>();
            for (String line : out.subList(from, out.size())) {
                cut.add(line.length() > 600 ? line.substring(0, 600) : line);
            }
            return cut;
        }

        private List<String> parseConsoleBody(String body) {
            String trimmed = body == null ? "" : body.trim();
            List<String> out = new ArrayList<>();
            if (trimmed.startsWith("[")) {
                try {
                    for (JsonElement element : JsonParser.parseString(trimmed).getAsJsonArray()) {
                        out.add(element.isJsonPrimitive() ? element.getAsString() : element.toString());
                    }
                    return out;
                } catch (RuntimeException ignored) {
                    // fall through: plain text
                }
            }
            for (String line : trimmed.split("\\R")) {
                if (!line.isEmpty()) {
                    out.add(line);
                }
            }
            return out;
        }

        @Override
        public Outcome players(long serverId) {
            DatabaseManager.ServerRecord server = databaseManager.getServerById(serverId).orElse(null);
            if (server == null || !server.usePluginInterface()) {
                return Outcome.fail("This server has no plugin bridge, so the player list is not available.");
            }
            try {
                BridgeApiClient.BridgeResponse response = bridgeApiClient.get(server, "players", Duration.ofSeconds(4)).get(6, TimeUnit.SECONDS);
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    return Outcome.fail("The plugin bridge answered HTTP " + response.statusCode() + ".");
                }
                List<Object> players = new ArrayList<>();
                JsonElement root = JsonParser.parseString(response.body() == null ? "[]" : response.body());
                if (root.isJsonArray()) {
                    for (JsonElement element : root.getAsJsonArray()) {
                        if (!element.isJsonObject()) {
                            continue;
                        }
                        JsonObject object = element.getAsJsonObject();
                        boolean online = !object.has("online") || object.get("online").getAsBoolean();
                        if (!online) {
                            continue;
                        }
                        Map<String, Object> player = new LinkedHashMap<>();
                        player.put("name", object.has("name") ? object.get("name").getAsString() : "");
                        player.put("uuid", object.has("uuid") ? object.get("uuid").getAsString() : "");
                        player.put("world", object.has("world") ? object.get("world").getAsString() : "");
                        player.put("ping", object.has("ping") ? object.get("ping").getAsString() : "");
                        players.add(player);
                    }
                }
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("server", serverId);
                data.put("online", (long) players.size());
                data.put("players", players);
                return Outcome.ok("players", data);
            } catch (Exception ex) {
                return Outcome.fail("The plugin bridge did not answer.");
            }
        }

        @Override
        public Outcome fleetWarnings(String owner) {
            dash.fleet.FleetWatchService service = fleetWatch;
            if (service == null) {
                return Outcome.fail("Fleet warnings are not available.");
            }
            return Outcome.ok("fleet warnings", dash.fleet.FleetWatchModule.toJson(
                    service.view(fleetVisible(owner)), System.currentTimeMillis()));
        }

        @Override
        public Outcome diagnosis(long serverId) {
            DatabaseManager.ServerRecord server = databaseManager.getServerById(serverId).orElse(null);
            if (server == null) {
                return Outcome.fail("Server not found or not accessible.");
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("server", serverId);
            try {
                IntelligenceManager manager = intelligenceManagerFor(server);
                IntelligenceManager.RootCauseReport report = manager.rootCauseReport();
                data.put("severity", report.severity());
                data.put("summary", report.summary());
                data.put("evidence", new ArrayList<Object>(report.evidence()));
                data.put("recommendations", new ArrayList<Object>(report.recommendations()));
                IntelligenceManager.ServiceLevel level = manager.serviceLevel();
                data.put("serviceLevel", Map.of("status", level.status(), "availabilityPercent", level.availabilityPercent(),
                        "averageTps", level.averageTps(), "samples", (long) level.samples()));
            } catch (RuntimeException ex) {
                data.put("intelligence", "unavailable: " + dash.ai.AiRedactor.redact(rootMessage(ex), 160));
            }
            Map<String, Object> autopilot = new LinkedHashMap<>();
            if (server.usePluginInterface()) {
                try {
                    BridgeApiClient.BridgeResponse response = bridgeApiClient.get(server, "autopilot", Duration.ofSeconds(4)).get(6, TimeUnit.SECONDS);
                    if (response.statusCode() >= 200 && response.statusCode() < 300) {
                        autopilot.put("available", Boolean.TRUE);
                        autopilot.put("status", dash.ai.AiRedactor.redact(response.body(), 8_000));
                    } else {
                        autopilot.put("available", Boolean.FALSE);
                        autopilot.put("reason", "The plugin did not offer Autopilot over the bridge (HTTP " + response.statusCode() + ").");
                    }
                } catch (Exception ex) {
                    autopilot.put("available", Boolean.FALSE);
                    autopilot.put("reason", "The plugin bridge did not answer.");
                }
            } else {
                autopilot.put("available", Boolean.FALSE);
                autopilot.put("reason", "This server has no plugin bridge.");
            }
            data.put("autopilot", autopilot);
            return Outcome.ok("diagnosis", data);
        }

        @Override
        public String guardrail(String owner, long serverId, String action, String reason, Map<String, String> payload) {
            DatabaseManager.ServerRecord server = databaseManager.getServerById(serverId).orElse(null);
            if (server == null || !shouldApplyGuardrails(action)) {
                return server == null ? "Server not found or not accessible." : null;
            }
            IntelligenceManager manager = intelligenceManagerFor(server);
            if (!manager.hasMatchingGuardrail(action)) {
                return null;
            }
            IntelligenceManager.GuardDecision decision = manager.authorizeAction(action, owner, reason,
                    intelligenceRuntimeMetrics(server).players(), payload == null ? Map.of() : payload);
            if (decision.allowed()) {
                return null;
            }
            WebActionLogger.log("ACTION_GUARDRAIL", "server=" + serverId + " action=" + action + " result=" + decision.message()
                    + " via=mcp", owner, "");
            return decision.message() == null ? "Blocked by guardrail." : decision.message();
        }

        @Override
        public Outcome sendCommand(String owner, long serverId, String command, String ip) {
            actionExecutor.submit(() -> runServerCommandAction(serverId, command, "MCP_COMMAND", "mcp command by " + owner, ip));
            return Outcome.ok("Command queued.");
        }

        @Override
        public Outcome serverAction(String owner, long serverId, String action, String ip) {
            DatabaseManager.ServerRecord server = databaseManager.getServerById(serverId).orElse(null);
            if (server == null) {
                return Outcome.fail("Server not found or not accessible.");
            }
            if (!"stop".equals(action) && (server.startCommand() == null || server.startCommand().isBlank())) {
                return Outcome.fail("The start command of this server is not configured.");
            }
            Path workingDir;
            try {
                workingDir = resolveHostPath(server.pathToDir());
            } catch (Exception ex) {
                return Outcome.fail("The working directory of this server is invalid.");
            }
            if (!Files.isDirectory(workingDir)) {
                return Outcome.fail("The working directory of this server does not exist.");
            }
            if ("start".equals(action) && isLocalServerProcessRunning(server)) {
                return Outcome.fail("The server is already running.");
            }
            String detail = action + " by " + owner + " via mcp";
            if ("start".equals(action)) {
                actionExecutor.submit(() -> {
                    startLogPumpForServer(serverId);
                    try {
                        ensureJmxMonitoringEnabled(workingDir);
                    } catch (Exception ex) {
                        appendConsoleLine(serverId, "[NeoDash] JMX setup skipped: " + ex.getMessage());
                    }
                    appendConsoleLine(serverId, "[NeoDash] Starting server with configured start command (requested through MCP).");
                    runRunnerAction(serverId, ServerProcessRunner::start, "START", detail, ip);
                });
                return Outcome.ok("Start requested.");
            }
            if ("restart".equals(action)) {
                actionExecutor.submit(() -> {
                    startLogPumpForServer(serverId);
                    appendConsoleLine(serverId, "[NeoDash] Restart requested through MCP.");
                    runServerCommandAction(serverId, "restart", "RESTART", detail, ip);
                });
                return Outcome.ok("Restart requested.");
            }
            actionExecutor.submit(() -> runServerCommandAction(serverId, "stop", "STOP", detail, ip));
            return Outcome.ok("Stop requested.");
        }
    }

    /** Form body with repeated keys (the checkbox list of the token form). */
    private Map<String, List<String>> parseMultiForm(String body) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = java.net.URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
        }
        return out;
    }

    private String firstOf(Map<String, List<String>> form, String key) {
        List<String> values = form.get(key);
        return values == null || values.isEmpty() ? "" : values.get(0).trim();
    }

    private dash.api.ApiTokenPolicy.Rights tokenRights() {
        return new dash.api.ApiTokenPolicy.Rights() {
            @Override
            public boolean isMainAdmin(String user) {
                return auth != null && auth.isMainAdmin(user);
            }

            @Override
            public boolean has(String user, String permission) {
                return userHasWebPermission(user, permission);
            }
        };
    }

    /** {@code /mcp} is a separate context (bearer token, no session); this handler serves the pages and form posts. */
    private final class AccessHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!ensureAuthenticated(exchange, false)) {
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String user = getSessionUser(exchange);
            boolean main = auth != null && auth.isMainAdmin(user);
            boolean post = "POST".equalsIgnoreCase(exchange.getRequestMethod());
            if (!post && !"GET".equalsIgnoreCase(exchange.getRequestMethod()) && !"HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                return;
            }
            String query = exchange.getRequestURI().getRawQuery();
            String message = getQueryParam(query, "message");
            String error = getQueryParam(query, "error");
            if ("/api-access".equals(path) || "/api-access/".equals(path)) {
                if (post) {
                    sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                    return;
                }
                if (!dash.api.ApiTokenPolicy.maySeeSection(user, tokenRights())) {
                    ensureWebPermission(exchange, dash.api.ApiTokenPolicy.PERMISSION_READ, false);
                    return;
                }
                java.util.List<dash.api.ApiKey> tokens = main ? apiKeyStore.list() : apiKeyStore.listFor(user);
                sendResponse(exchange, ApiAccessPage.render(user, main, true, tokens,
                        scope -> dash.api.ApiTokenPolicy.mayPick(user, scope, tokenRights()), message, error));
                return;
            }
            if ("/ai-access".equals(path) || "/ai-access/".equals(path)) {
                if (post) {
                    sendResponseWithStatus(exchange, 405, "Method Not Allowed");
                    return;
                }
                if (!ensureWebPermission(exchange, "dash.web.mcp.read", false)) {
                    return;
                }
                String endpoint = requestOrigin(exchange) + basePathFor(exchange) + dash.mcp.McpHttpHandler.PATH;
                sendResponse(exchange, AiAccessPage.render(mcpState, main,
                        dash.api.ApiTokenPolicy.mayCreateDangerous(user, tokenRights()), endpoint, mcpService.catalog(), message, error));
                return;
            }
            if (!post) {
                sendResponseWithStatus(exchange, 404, Nd.errorPage("Not found."));
                return;
            }
            Map<String, List<String>> form = parseMultiForm(
                    new String(readRequestBodyStrict(exchange, 64L * 1024L), StandardCharsets.UTF_8));
            String ip = getClientIp(exchange);
            switch (path) {
                case "/api-access/create" -> createToken(exchange, user, form, ip);
                case "/api-access/rotate" -> rotateToken(exchange, user, firstOf(form, "id"), ip);
                case "/api-access/revoke" -> revokeToken(exchange, user, main, firstOf(form, "id"), ip);
                case "/ai-access/switch" -> {
                    if (!requireMain(exchange, main)) {
                        return;
                    }
                    boolean enable = "1".equals(firstOf(form, "enabled"));
                    mcpState.setEnabled(enable);
                    WebActionLogger.log(enable ? "MCP_SWITCH_ON" : "MCP_SWITCH_OFF", "AI access switched " + (enable ? "on" : "off") + " by " + user, user, ip);
                    redirect(exchange, "/ai-access?message=" + encodeForQuery(enable ? "AI access is on." : "AI access is off."));
                }
                case "/ai-access/tool" -> {
                    if (!requireMain(exchange, main)) {
                        return;
                    }
                    String tool = firstOf(form, "tool");
                    boolean known = mcpService.catalog().stream().anyMatch(t -> t.name().equals(tool));
                    if (!known) {
                        redirect(exchange, "/ai-access?error=" + encodeForQuery("Unknown tool."));
                        return;
                    }
                    boolean enable = "1".equals(firstOf(form, "enabled"));
                    mcpState.setToolEnabled(tool, enable);
                    WebActionLogger.log("MCP_TOOL_SWITCH", "tool " + tool + " " + (enable ? "on" : "off") + " by " + user, user, ip);
                    redirect(exchange, "/ai-access?message=" + encodeForQuery("Tool " + tool + " is " + (enable ? "on." : "off.")));
                }
                case "/ai-access/origins" -> {
                    if (!requireMain(exchange, main)) {
                        return;
                    }
                    java.util.List<String> origins = new ArrayList<>();
                    for (String line : firstOf(form, "origins").split("[\\r\\n,\\s]+")) {
                        if (line.isBlank()) {
                            continue;
                        }
                        String normalized = dash.mcp.McpHttpHandler.normalizeOrigin(line);
                        if (normalized == null || origins.size() >= 20) {
                            redirect(exchange, "/ai-access?error=" + encodeForQuery("Each origin must look like https://host or http://host:port (at most 20)."));
                            return;
                        }
                        origins.add(normalized);
                    }
                    mcpState.setAllowedOrigins(origins);
                    WebActionLogger.log("MCP_ORIGINS", origins.size() + " allowed origins saved by " + user, user, ip);
                    redirect(exchange, "/ai-access?message=" + encodeForQuery("Allowed origins saved."));
                }
                default -> sendResponseWithStatus(exchange, 404, Nd.errorPage("Not found."));
            }
        }

        private boolean requireMain(HttpExchange exchange, boolean main) throws IOException {
            if (main) {
                return true;
            }
            sendResponseWithStatus(exchange, 403, Nd.errorPage("Only the main admin can change AI access."));
            return false;
        }

        private void createToken(HttpExchange exchange, String user, Map<String, List<String>> form, String ip) throws IOException {
            String preset = firstOf(form, "preset");
            List<String> scopes = preset.isEmpty() ? form.getOrDefault("scope", List.of())
                    : new ArrayList<>(ApiAccessPage.presetScopes(preset));
            String back = preset.isEmpty() ? "/api-access" : "/ai-access";
            dash.api.ApiTokenPolicy.Decision decision = dash.api.ApiTokenPolicy.validate(user, firstOf(form, "name"), scopes,
                    firstOf(form, "ttl"), firstOf(form, "sources"), firstOf(form, "rate"), tokenRights(), apiKeyStore);
            if (!decision.ok()) {
                WebActionLogger.log("API_TOKEN_REFUSED", "token creation refused for " + user + ": " + decision.problem(), user, ip);
                redirect(exchange, back + "?error=" + encodeForQuery(decision.problem()));
                return;
            }
            try {
                dash.api.ApiKeyStore.IssuedKey issued = apiKeyStore.issueToken(decision.request());
                WebActionLogger.log("API_TOKEN_CREATED", "API token " + dash.api.ApiKeyStore.auditLabel(issued.key()) + " created by " + user
                        + " scopes=" + dash.api.ApiScope.join(issued.key().scopes()), user, ip);
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                sendResponse(exchange, ApiAccessPage.secret(issued.key(), issued.token(), false));
            } catch (IllegalStateException | IOException ex) {
                redirect(exchange, back + "?error=" + encodeForQuery(ex instanceof IllegalStateException ? ex.getMessage() : "The token could not be stored."));
            }
        }

        private void rotateToken(HttpExchange exchange, String user, String id, String ip) throws IOException {
            Optional<dash.api.ApiKey> existing = apiKeyStore.find(id);
            if (existing.isEmpty() || !existing.get().owner().equalsIgnoreCase(user)) {
                redirect(exchange, "/api-access?error=" + encodeForQuery("Only the owner can rotate a token."));
                return;
            }
            Optional<dash.api.ApiKeyStore.IssuedKey> rotated = apiKeyStore.rotate(id);
            if (rotated.isEmpty()) {
                redirect(exchange, "/api-access?error=" + encodeForQuery("This token cannot be rotated."));
                return;
            }
            WebActionLogger.log("API_TOKEN_ROTATED", "API token " + dash.api.ApiKeyStore.auditLabel(rotated.get().key()) + " rotated by " + user, user, ip);
            sendResponse(exchange, ApiAccessPage.secret(rotated.get().key(), rotated.get().token(), true));
        }

        private void revokeToken(HttpExchange exchange, String user, boolean main, String id, String ip) throws IOException {
            Optional<dash.api.ApiKey> existing = apiKeyStore.find(id);
            if (existing.isEmpty() || (!main && !existing.get().owner().equalsIgnoreCase(user))) {
                redirect(exchange, "/api-access?error=" + encodeForQuery("Token not found."));
                return;
            }
            apiKeyStore.revoke(id);
            WebActionLogger.log("API_TOKEN_REVOKED", "API token " + dash.api.ApiKeyStore.auditLabel(existing.get()) + " revoked by " + user, user, ip);
            redirect(exchange, "/api-access?message=" + encodeForQuery("Token revoked."));
        }
    }

    private String configuredPublicPanelOrigin() {
        boolean sslEnabled = configuredHttps();
        String panelUrl = databaseManager == null
                ? System.getProperty("neodash.panel-url", System.getProperty("panel-url", ""))
                : databaseManager.getGlobalSetting("panel_url",
                        System.getProperty("neodash.panel-url", System.getProperty("panel-url", "")));
        String normalized = normalizePublicPanelUrl(panelUrl, sslEnabled);
        return sslEnabled && !normalized.isBlank() ? normalized : "";
    }

    /** Sub-path the panel is mounted under by a reverse proxy, e.g. {@code /admin}. */
    private String configuredBasePath() {
        String fallback = System.getProperty("neodash.base-path", System.getProperty("base-path", ""));
        String value = databaseManager == null ? fallback : databaseManager.getGlobalSetting("base_path", fallback);
        BasePath.remember(value);
        return value;
    }

    /** Resolves the sub-path prefix for one request; empty when served at the root. */
    private String basePathFor(HttpExchange exchange) {
        return BasePath.forRequest(exchange, configuredBasePath());
    }

    private boolean configuredHttps() {
        String sslRaw = databaseManager == null
                ? System.getProperty("neodash.ssl-enabled", System.getProperty("ssl-enabled", "false"))
                : databaseManager.getGlobalSetting("ssl_enabled",
                        System.getProperty("neodash.ssl-enabled", System.getProperty("ssl-enabled", "false")));
        return "true".equalsIgnoreCase(trimToEmpty(sslRaw));
    }

    private boolean ensureSameOriginMutation(HttpExchange exchange) throws IOException {
        if (HttpSecurity.isSameOriginMutation(exchange, configuredPublicPanelOrigin())) {
            return true;
        }
        String path = exchange.getRequestURI() == null ? "" : exchange.getRequestURI().getPath();
        WebActionLogger.log("CSRF_BLOCKED", "user=" + getSessionUser(exchange) + " ip=" + getClientIp(exchange)
                + " path=" + path);
        boolean json = path.startsWith("/api/");
        exchange.getResponseHeaders().set("Content-Type", json ? "application/json" : "text/html; charset=utf-8");
        sendResponseWithStatus(exchange, 403,
                json ? "{\"success\":false,\"error\":\"Cross-site request blocked\"}"
                        : "<html><body><h1>403 Forbidden</h1><p>Cross-site request blocked.</p></body></html>");
        return false;
    }

    private byte[] readRequestBodyOrReject(HttpExchange exchange, long maxBytes) throws IOException {
        try {
            return HttpSecurity.readRequestBody(exchange, maxBytes);
        } catch (HttpSecurity.RequestBodyTooLargeException ex) {
            sendResponseWithStatus(exchange, 413, "Request body too large.");
            return null;
        }
    }

    private byte[] readRequestBodyStrict(HttpExchange exchange, long maxBytes) throws IOException {
        try {
            return HttpSecurity.readRequestBody(exchange, maxBytes);
        } catch (HttpSecurity.RequestBodyTooLargeException ex) {
            sendResponseWithStatus(exchange, 413, "Request body too large.");
            throw new IOException("Request rejected after exceeding the body limit.");
        }
    }

    private byte[] readLimitedBytes(InputStream input, int maxBytes) throws IOException {
        if (input == null || maxBytes < 1) {
            throw new IllegalArgumentException("input and a positive limit are required");
        }
        byte[] bytes = input.readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw new IOException("Response exceeds the configured size limit.");
        }
        return bytes;
    }

    private String forwardedValue(String forwarded, String key) {
        if (forwarded == null || forwarded.isBlank() || key == null || key.isBlank()) {
            return "";
        }
        String first = forwarded.split(",", 2)[0];
        for (String part : first.split(";")) {
            int idx = part.indexOf('=');
            if (idx <= 0) {
                continue;
            }
            String name = part.substring(0, idx).trim();
            if (!key.equalsIgnoreCase(name)) {
                continue;
            }
            String value = part.substring(idx + 1).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            return value;
        }
        return "";
    }

    private String firstForwardedHeaderValue(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return value.split(",", 2)[0].trim();
    }

    private String hmacSha256(String payload, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec key = new SecretKeySpec(
                    (secret == null ? "" : secret).getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256");
            mac.init(key);
            byte[] digest = mac.doFinal((payload == null ? "" : payload).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            logger.warning("Failed to generate HMAC-SHA256 SSO signature: " + ex.getMessage());
            return null;
        }
    }

    private String resolveSsoHost(HttpExchange exchange, String configuredHost) {
        String host = normalizeConfiguredHost(configuredHost);
        String normalized = host.toLowerCase(Locale.ROOT);
        boolean local = normalized.isBlank()
                || "localhost".equals(normalized)
                || "127.0.0.1".equals(normalized)
                || "0.0.0.0".equals(normalized)
                || "::1".equals(normalized)
                || "[::1]".equals(normalized);
        if (!local) {
            return host;
        }

        String hostHeader = exchange == null ? null : exchange.getRequestHeaders().getFirst("Host");
        if (hostHeader == null || hostHeader.isBlank()) {
            return host;
        }

        String raw = hostHeader.trim();
        if (raw.startsWith("[")) {
            int endBracket = raw.indexOf(']');
            if (endBracket > 0) {
                return raw.substring(0, endBracket + 1);
            }
            return host;
        }

        int colon = raw.lastIndexOf(':');
        if (colon > 0 && raw.indexOf(':') == colon) {
            return raw.substring(0, colon).trim();
        }
        return raw;
    }

    private String normalizeConfiguredHost(String configuredHost) {
        String host = configuredHost == null ? "" : configuredHost.trim();
        if (host.regionMatches(true, 0, "http://", 0, 7)) {
            host = host.substring(7);
        } else if (host.regionMatches(true, 0, "https://", 0, 8)) {
            host = host.substring(8);
        }
        int slash = host.indexOf('/');
        if (slash >= 0) {
            host = host.substring(0, slash);
        }
        if (host.startsWith("[")) {
            int endBracket = host.indexOf(']');
            if (endBracket > 0) {
                return host.substring(0, endBracket + 1);
            }
            return host;
        }
        int firstColon = host.indexOf(':');
        int lastColon = host.lastIndexOf(':');
        if (firstColon > 0 && firstColon == lastColon) {
            String maybePort = host.substring(lastColon + 1);
            if (maybePort.chars().allMatch(Character::isDigit)) {
                host = host.substring(0, lastColon);
            }
        }
        return host.trim();
    }

    private void cleanupKnownBridgeSessions(long userId) {
        if (databaseManager == null || userId <= 0) {
            return;
        }
        try {
            List<DatabaseManager.ServerRecord> servers = databaseManager.getServersForUser(userId);
            for (DatabaseManager.ServerRecord server : servers) {
                if (server == null || server.bridgeSecret() == null || server.bridgeSecret().isBlank()) {
                    continue;
                }
                revokeBridgeSessionBestEffort(server, "sso/logout");
                revokeBridgeSessionBestEffort(server, "session/revoke");
                revokeBridgeSessionBestEffort(server, "auth/logout");
            }
        } catch (Exception ex) {
            logger.fine("Bridge session cleanup skipped: " + ex.getMessage());
        }
    }

    private void revokeBridgeSessionBestEffort(DatabaseManager.ServerRecord server, String endpoint) {
        try {
            bridgeApiClient.sendAuthenticatedRequest(
                    server,
                    endpoint,
                    "POST",
                    "{}",
                    "application/json",
                    Duration.ofSeconds(1)).join();
        } catch (Exception ignored) {
            // Best-effort cleanup only.
        }
    }

    private String resolveProbeHost(DatabaseManager.ServerRecord server) {
        if (server == null || server.ipAddress() == null || server.ipAddress().isBlank()) {
            return "127.0.0.1";
        }
        String host = server.ipAddress().trim();
        if (host.regionMatches(true, 0, "http://", 0, 7)) {
            host = host.substring(7);
        } else if (host.regionMatches(true, 0, "https://", 0, 8)) {
            host = host.substring(8);
        }
        int slash = host.indexOf('/');
        if (slash >= 0) {
            host = host.substring(0, slash);
        }
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end > 0) {
                return host.substring(1, end);
            }
        }
        int firstColon = host.indexOf(':');
        int lastColon = host.lastIndexOf(':');
        if (firstColon > 0 && firstColon == lastColon) {
            host = host.substring(0, lastColon);
        }
        return host.isBlank() ? "127.0.0.1" : host;
    }

    private String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String rootMessage(Throwable throwable) {
        if (throwable == null) {
            return "unknown";
        }
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    private void logParsedBridgeTarget(HttpExchange exchange, long userId, String bridgeHost, Integer bridgePort) {
        String host = (bridgeHost == null || bridgeHost.isBlank()) ? "127.0.0.1" : bridgeHost.trim();
        int port = bridgePort == null ? 0 : bridgePort;
        WebActionLogger.log(
                "SERVER_CREATE_BRIDGE_PARSED",
                "userId=" + userId + " host=" + host + " bridgePort=" + port + " ip=" + getClientIp(exchange));
    }

    private String escapeHtml(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private void redirect(HttpExchange exchange, String location) throws IOException {
        HttpSecurity.applyResponseHeaders(exchange, configuredHttps());
        exchange.getResponseHeaders().set("Location", BasePath.rewriteLocation(location, basePathFor(exchange)));
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    private void sendResponse(HttpExchange exchange, String response) throws IOException {
        HttpSecurity.applyResponseHeaders(exchange, configuredHttps());
        if (!exchange.getResponseHeaders().containsKey("Content-Type")) {
            exchange.getResponseHeaders().set("Content-Type", inferredResponseContentType(response));
        }
        String basePath = basePathFor(exchange);
        if (!basePath.isEmpty() && BasePath.isHtml(exchange.getResponseHeaders().getFirst("Content-Type"))) {
            response = BasePath.rewriteHtml(response, basePath);
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Cache-Control", "no-store, no-cache, must-revalidate");
        if (isHeadRequest(exchange)) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private void serveBundledMotionScript(HttpExchange exchange) throws IOException {
        serveBundledAsset(exchange, BundledMotion.script(), "text/javascript; charset=utf-8", "Motion engine unavailable");
    }

    private void serveBundledMotionStyle(HttpExchange exchange) throws IOException {
        serveBundledAsset(exchange, BundledMotion.style(), "text/css; charset=utf-8", "Motion stylesheet unavailable");
    }

    /** Shared GET/HEAD responder for immutable, version-named assets baked into the jar. */
    private void serveBundledAsset(HttpExchange exchange, byte[] body, String contentType, String missingMessage)
            throws IOException {
        boolean head = "HEAD".equalsIgnoreCase(exchange.getRequestMethod());
        if (!head && !"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET, HEAD");
            sendResponseWithStatus(exchange, 405, "Method not allowed");
            return;
        }
        if (body.length == 0) {
            sendResponseWithStatus(exchange, 500, missingMessage);
            return;
        }
        HttpSecurity.applyResponseHeaders(exchange, configuredHttps());
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
        if (head) {
            exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private void sendResponseWithStatus(HttpExchange exchange, int status, String response) throws IOException {
        HttpSecurity.applyResponseHeaders(exchange, configuredHttps());
        if (!exchange.getResponseHeaders().containsKey("Content-Type")) {
            exchange.getResponseHeaders().set("Content-Type", inferredResponseContentType(response));
        }
        String basePath = basePathFor(exchange);
        if (!basePath.isEmpty() && BasePath.isHtml(exchange.getResponseHeaders().getFirst("Content-Type"))) {
            response = BasePath.rewriteHtml(response, basePath);
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Cache-Control", "no-store, no-cache, must-revalidate");
        if (isHeadRequest(exchange)) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    static String inferredResponseContentType(String response) {
        String value = response == null ? "" : response.stripLeading();
        if (value.startsWith("<")) {
            return "text/html; charset=utf-8";
        }
        if (value.startsWith("{") || value.startsWith("[")) {
            return "application/json; charset=utf-8";
        }
        return "text/plain; charset=utf-8";
    }

    private boolean isHeadRequest(HttpExchange exchange) {
        return exchange != null && "HEAD".equalsIgnoreCase(exchange.getRequestMethod());
    }

    private static boolean isClientDisconnect(Throwable t) {
        while (t != null) {
            String msg = t.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("stream closed")
                        || lower.contains("broken pipe")
                        || lower.contains("connection reset")
                        || lower.contains("response headers already sent")) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }
}
