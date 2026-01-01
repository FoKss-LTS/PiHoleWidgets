/*
 *
 *  Copyright (C) 2022 - 2025.  Reda ELFARISSI aka FoKss-LTS
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package controllers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import domain.configuration.DnsBlockerConfig;
import domain.configuration.WidgetConfig;
import eu.hansolo.tilesfx.Tile;
import eu.hansolo.tilesfx.TileBuilder;
import eu.hansolo.tilesfx.addons.Indicator;
import eu.hansolo.tilesfx.tools.FlowGridPane;
import helpers.HelperService;
import helpers.ThemeManager;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.Initializable;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Background;
import javafx.scene.layout.BackgroundFill;
import javafx.scene.layout.CornerRadii;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.Screen;
import javafx.util.Duration;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import services.DnsBlockerHandler;
import services.DnsBlockerHandlerFactory;

import java.net.URL;
import java.time.Instant;
import java.time.ZoneId;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.ResourceBundle;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Controller for the Pi-hole Widget dashboard.
 * Manages the display and periodic refresh of Pi-hole statistics across
 * multiple tiles.
 */
public class WidgetController implements Initializable {
    private final AppActions appActions;

    // ==================== Constants ====================

    private static final String WIDGET_VERSION = loadVersion();
    private static final int DOMAIN_TRUNCATE_LENGTH = 20;
    private static final String TRUNCATION_SUFFIX = "..";
    private static final String RANK_ICON_PATH_PATTERN = "/media/images/%d.png";
    private static final int TOOLTIP_DELAY_MS = 200;
    private static final DateTimeFormatter STATS_TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");

    // Scheduler defaults in seconds (aligned with legacy behaviour)
    private static final long DEFAULT_STATUS_REFRESH_INTERVAL = WidgetConfig.DEFAULT_LISTS_UPDATE_SEC;
    private static final long DEFAULT_FLUID_REFRESH_INTERVAL = WidgetConfig.DEFAULT_FLUID_UPDATE_SEC;
    private static final long DEFAULT_ACTIVE_REFRESH_INTERVAL = WidgetConfig.DEFAULT_ACTIVE_UPDATE_SEC;
    private static final long DEFAULT_TOPX_REFRESH_INTERVAL = WidgetConfig.DEFAULT_TOPX_UPDATE_SEC;

    // Default tile dimensions
    private static final double DEFAULT_TILE_WIDTH = 200;
    private static final double DEFAULT_TILE_HEIGHT = 200;

    // ==================== Logging ====================

    private static String loadVersion() {
        try (var stream = WidgetController.class.getResourceAsStream("/version.properties")) {
            if (stream == null)
                return "Unknown";
            Properties props = new Properties();
            props.load(stream);
            return props.getProperty("version", "Unknown");
        } catch (Exception e) {
            return "Unknown";
        }
    }

    private static final Logger LOGGER = Logger.getLogger(WidgetController.class.getName());
    private static final boolean VERBOSE = Boolean.parseBoolean(System.getProperty("dnsbloquer.verbose", "false"));
    private static final ObjectMapper JSON = new ObjectMapper();

    private static void log(String message) {
        if (VERBOSE) {
            LOGGER.log(Level.FINE, () -> "[Widget] " + message);
        }
    }

    private static void logInfo(String message) {
        LOGGER.log(Level.INFO, () -> "[Widget] " + message);
    }

    // ==================== Instance Fields ====================

    // Tile dimensions and layout
    private double tileWidth = DEFAULT_TILE_WIDTH;
    private double tileHeight = DEFAULT_TILE_HEIGHT;
    private int cols = 2;
    private int rows = 2;
    private int topX = WidgetConfig.DEFAULT_TOPX_COUNT;

    // UI Components
    private Tile statusTile;
    private Tile ledTile;
    private Tile fluidTile;
    private Tile topXTile;
    private VBox dataTable;
    private BorderPane topXGraphicRoot;
    private FlowGridPane gridPane;

    // DNS blocker handlers (supports both Pi-hole and AdGuard Home)
    private volatile DnsBlockerHandler dnsBlockerHandler;
    private volatile DnsBlockerHandler dnsBlocker2;

    // Configuration
    private volatile DnsBlockerConfig configDNS1;
    private volatile DnsBlockerConfig configDNS2;
    private volatile WidgetConfig widgetConfig;
    private long statusRefreshIntervalSec = DEFAULT_STATUS_REFRESH_INTERVAL;
    private long fluidRefreshIntervalSec = DEFAULT_FLUID_REFRESH_INTERVAL;
    private long activeRefreshIntervalSec = DEFAULT_ACTIVE_REFRESH_INTERVAL;
    private long topXRefreshIntervalSec = DEFAULT_TOPX_REFRESH_INTERVAL;

    // Centralized scheduler for all periodic tasks
    private ScheduledExecutorService scheduler;
    private ExecutorService ioExecutor;

    private ScheduledFuture<?> statusFuture;
    private ScheduledFuture<?> fluidFuture;
    private ScheduledFuture<?> activeFuture;
    private ScheduledFuture<?> topXFuture;

    // Single-flight guards to avoid overlapping refresh work under slow networks
    private final AtomicBoolean statusInFlight = new AtomicBoolean(false);
    private final AtomicBoolean fluidInFlight = new AtomicBoolean(false);
    private final AtomicBoolean activeInFlight = new AtomicBoolean(false);
    private final AtomicBoolean topXInFlight = new AtomicBoolean(false);

    private enum BlockingState {
        ENABLED, DISABLED, MIXED, UNKNOWN
    }

    private volatile BlockingState blockingState = BlockingState.UNKNOWN;
    private volatile boolean fallbackToggleFlag = false;

    // ==================== FXML Injected Fields ====================

    @FXML
    private Pane rootPane;

    @FXML
    private Label dakLabel;

    // ==================== Constructor ====================

    public WidgetController(DnsBlockerConfig configDNS1, WidgetConfig widgetConfig) {
        this(configDNS1, null, widgetConfig, null);
    }

    public WidgetController(DnsBlockerConfig configDNS1, DnsBlockerConfig configDNS2, WidgetConfig widgetConfig,
            AppActions appActions) {
        log("=== WidgetController constructor called ===");
        log("ConfigDNS1: " + formatConfig(configDNS1));
        log("ConfigDNS2: " + formatConfig(configDNS2));
        log("WidgetConfig: " + formatWidgetConfig(widgetConfig));

        this.configDNS1 = configDNS1;
        this.configDNS2 = configDNS2;
        this.widgetConfig = widgetConfig;
        this.appActions = appActions;
    }

    // ==================== Initialization ====================

    @Override
    public void initialize(URL location, ResourceBundle resources) {
        log("=== initialize() called ===");
        log("Location: " + location);
        log("ConfigDNS1 present: " + (configDNS1 != null));

        if (configDNS1 == null) {
            log("ERROR: DNS1 configuration is null!");
            logInfo("configurations are empty");
            return;
        }

        log("At least one config is present, proceeding with initialization...");

        configureTileDimensions();
        configureLayout();
        applyTopXFromConfig();

        log("Calling initTiles()...");
        initTiles();

        log("Wiring DNS blocking toggle (LED circle click)...");
        setupDnsBlockingToggle();

        setupCopyrightLabel();
        setupGridPane();

        log("Initializing context menu...");
        initializeContextMenu();

        // Create handler + do an initial refresh only AFTER tiles are built to avoid
        // NPE races.
        log("Calling refreshPihole()...");
        refreshPihole();

        log("Starting schedulers...");
        applyIntervalsFromConfig();
        initializeSchedulers();
        log("All schedulers started");
        log("=== Widget initialization complete ===");
    }

    private void configureTileDimensions() {
        if (widgetConfig == null) {
            log("Widget config is null, using defaults");
            return;
        }

        log("Widget config size: " + widgetConfig.getSize());

        switch (widgetConfig.getSize()) {
            case "Small" -> {
                log("Setting tile size: Small (150x150)");
                tileWidth = 150;
                tileHeight = 150;
            }
            case "Medium" -> {
                log("Setting tile size: Medium (200x200)");
                tileWidth = DEFAULT_TILE_WIDTH;
                tileHeight = DEFAULT_TILE_HEIGHT;
            }
            case "Large" -> {
                log("Setting tile size: Large (350x350)");
                tileWidth = 350;
                tileHeight = 350;
            }
            case "XXL" -> {
                log("Setting tile size: XXL (500x500)");
                tileWidth = 500;
                tileHeight = 500;
            }
            case "Full Screen" -> {
                double screenWidth = Screen.getPrimary().getBounds().getMaxX();
                tileWidth = screenWidth / 4;
                tileHeight = screenWidth / 4;
                log("Setting tile size: Full Screen (" + tileWidth + "x" + tileHeight + ")");
            }
            default -> {
                log("Setting tile size: Default (200x200)");
                tileWidth = DEFAULT_TILE_WIDTH;
                tileHeight = DEFAULT_TILE_HEIGHT;
            }
        }
    }

    private void configureLayout() {
        if (widgetConfig == null) {
            log("Widget config is null, using default layout");
            return;
        }

        log("Widget config layout: " + widgetConfig.getLayout());

        switch (widgetConfig.getLayout()) {
            case "Horizontal" -> {
                cols = 4;
                rows = 1;
                log("Setting layout: Horizontal (4x1)");
            }
            case "Square" -> {
                cols = 2;
                rows = 2;
                log("Setting layout: Square (2x2)");
            }
            default -> {
                cols = 2;
                rows = 2;
                log("Setting layout: Default (2x2)");
            }
        }
    }

    private void setupCopyrightLabel() {
        String copyright = "Copyright (C) " + Year.now().getValue() + ".  Reda ELFARISSI aka FoKss-LTS";
        dakLabel.setText(copyright);
        dakLabel.setLayoutX(tileWidth + 1);
        dakLabel.setLayoutY((tileHeight * 2) - 15);
        dakLabel.addEventHandler(MouseEvent.MOUSE_PRESSED, event -> {
            if (event.isPrimaryButtonDown()) {
                openConfigurationWindow();
            }
        });
    }

    private void setupGridPane() {
        log("Creating FlowGridPane with " + cols + " cols x " + rows + " rows");
        log("Adding tiles: ledTile, fluidTile, statusTile, topXTile");

        gridPane = new FlowGridPane(cols, rows, ledTile, fluidTile, statusTile, topXTile);
        gridPane.setHgap(5);
        gridPane.setVgap(5);
        gridPane.setAlignment(Pos.CENTER);
        gridPane.setCenterShape(true);
        gridPane.setPadding(new Insets(5));

        // Apply theme-aware background color
        String theme = widgetConfig != null ? widgetConfig.getTheme() : ThemeManager.DEFAULT_THEME;
        Color bgColor = ThemeManager.getBackgroundColor(theme);
        gridPane.setBackground(new Background(new BackgroundFill(bgColor, CornerRadii.EMPTY, Insets.EMPTY)));

        log("FlowGridPane created with theme: " + theme);
    }

    // ==================== Scheduler Management ====================

    private void applyIntervalsFromConfig() {
        if (widgetConfig == null) {
            statusRefreshIntervalSec = DEFAULT_STATUS_REFRESH_INTERVAL;
            fluidRefreshIntervalSec = DEFAULT_FLUID_REFRESH_INTERVAL;
            activeRefreshIntervalSec = DEFAULT_ACTIVE_REFRESH_INTERVAL;
            topXRefreshIntervalSec = DEFAULT_TOPX_REFRESH_INTERVAL;
            return;
        }

        statusRefreshIntervalSec = positiveOrDefault(widgetConfig.updateStatusSec(), DEFAULT_STATUS_REFRESH_INTERVAL);
        fluidRefreshIntervalSec = positiveOrDefault(widgetConfig.updateFluidSec(), DEFAULT_FLUID_REFRESH_INTERVAL);
        activeRefreshIntervalSec = positiveOrDefault(widgetConfig.updateActiveSec(), DEFAULT_ACTIVE_REFRESH_INTERVAL);
        topXRefreshIntervalSec = positiveOrDefault(widgetConfig.updateTopXSec(), DEFAULT_TOPX_REFRESH_INTERVAL);

        log("Scheduler intervals applied from config - status: " + statusRefreshIntervalSec + "s, active: "
                + activeRefreshIntervalSec
                + "s, fluid: " + fluidRefreshIntervalSec + "s, topX: " + topXRefreshIntervalSec + "s");
    }

    private void applyTopXFromConfig() {
        if (widgetConfig == null) {
            topX = WidgetConfig.DEFAULT_TOPX_COUNT;
            return;
        }
        topX = widgetConfig.topX() > 0 ? widgetConfig.topX() : WidgetConfig.DEFAULT_TOPX_COUNT;
    }

    private long positiveOrDefault(int candidate, long defaultValue) {
        return candidate > 0 ? candidate : defaultValue;
    }

    private void initializeSchedulers() {
        log("Initializing scheduler triggers + IO executor (virtual threads)...");

        // Scheduler only triggers; actual IO/parsing runs on ioExecutor to avoid
        // blocking the scheduler threads and to prevent "double scheduling".
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual()
                .name("dnsblocker-scheduler-", 0)
                .factory());
        ioExecutor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual()
                .name("dnsblocker-io-", 0)
                .factory());

        statusFuture = scheduler.scheduleAtFixedRate(() -> triggerInflate(statusInFlight, this::inflateStatusDataOnce),
                0, statusRefreshIntervalSec, TimeUnit.SECONDS);
        activeFuture = scheduler.scheduleAtFixedRate(() -> triggerInflate(activeInFlight, this::inflateActiveDataOnce),
                0, activeRefreshIntervalSec, TimeUnit.SECONDS);
        fluidFuture = scheduler.scheduleAtFixedRate(() -> triggerInflate(fluidInFlight, this::inflateFluidDataOnce),
                0, fluidRefreshIntervalSec, TimeUnit.SECONDS);
        topXFuture = scheduler.scheduleAtFixedRate(() -> triggerInflate(topXInFlight, this::inflateTopXDataOnce),
                0, topXRefreshIntervalSec, TimeUnit.SECONDS);

        log("Schedulers initialized - Status: " + statusRefreshIntervalSec + "s, " +
                "Active: " + activeRefreshIntervalSec + "s, " +
                "Fluid: " + fluidRefreshIntervalSec + "s, " +
                "TopX: " + topXRefreshIntervalSec + "s");
    }

    private void runAsync(Runnable task) {
        if (task == null)
            return;
        if (ioExecutor != null && !ioExecutor.isShutdown()) {
            ioExecutor.execute(task);
        } else {
            Thread.ofVirtual().name("pihole-widget-once-", 0).start(task);
        }
    }

    private void triggerInflate(AtomicBoolean inFlight, Runnable job) {
        if (job == null || inFlight == null)
            return;
        if (!inFlight.compareAndSet(false, true)) {
            // Previous run still executing; skip to prevent overlap/backlog.
            return;
        }
        runAsync(() -> {
            try {
                job.run();
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Periodic refresh task failed", e);
            } finally {
                inFlight.set(false);
            }
        });
    }

    /**
     * Shuts down the scheduler gracefully. Should be called when the widget is
     * closed.
     */
    public void shutdown() {
        log("Shutting down schedulers...");
        resetInFlightFlags();
        cancelScheduledFutures();
        shutdownExecutor(scheduler);
        shutdownExecutor(ioExecutor);

        log("Schedulers shut down");
        scheduler = null;
        ioExecutor = null;
    }

    private void restartSchedulers() {
        shutdown();
        initializeSchedulers();
        inflateAllData();
    }

    private void resetInFlightFlags() {
        statusInFlight.set(false);
        activeInFlight.set(false);
        fluidInFlight.set(false);
        topXInFlight.set(false);
    }

    private void cancelScheduledFutures() {
        cancelFuture(statusFuture);
        cancelFuture(activeFuture);
        cancelFuture(fluidFuture);
        cancelFuture(topXFuture);
        statusFuture = null;
        activeFuture = null;
        fluidFuture = null;
        topXFuture = null;
    }

    private void cancelFuture(ScheduledFuture<?> f) {
        if (f != null) {
            f.cancel(false);
        }
    }

    private void shutdownExecutor(java.util.concurrent.ExecutorService executor) {
        if (executor == null || executor.isShutdown())
            return;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ==================== Pi-hole Data Management ====================

    public void refreshPihole() {
        log("=== refreshPihole() called ===");

        if (configDNS1 != null) {
            log("Creating DNS blocker handler for: " + configDNS1.platform() + " at " +
                    configDNS1.getIPAddress() + ":" + configDNS1.getPort());
            dnsBlockerHandler = DnsBlockerHandlerFactory.createHandler(configDNS1);
            logInfo("DNS Blocker (" + configDNS1.platform() + ") version: " + dnsBlockerHandler.getVersion());
            log("DNS blocker handler created");
        } else {
            log("ConfigDNS1 is null, skipping DNS handler creation");
        }

        if (configDNS2 != null && configDNS2.hasValidAddress()) {
            log("Creating DNS blocker handler for DNS2: " + configDNS2.platform() + " at " +
                    configDNS2.getIPAddress() + ":" + configDNS2.getPort());
            dnsBlocker2 = DnsBlockerHandlerFactory.createHandler(configDNS2);
            logInfo("DNS Blocker 2 (" + configDNS2.platform() + ") version: " + dnsBlocker2.getVersion());
            log("DNS blocker handler DNS2 created");
        } else {
            log("ConfigDNS2 is null or invalid, skipping DNS2 handler creation");
            dnsBlocker2 = null;
        }

        log("Calling inflateAllData()...");
        inflateAllData();
    }

    private void inflateAllData() {
        log("=== inflateAllData() called ===");
        log("Inflating active data...");
        inflateActiveData();
        log("Inflating fluid data...");
        inflateFluidData();
        log("Inflating status data...");
        inflateStatusData();
        log("Inflating topX data...");
        inflateTopXData();
        log("inflateAllData() complete");
    }

    // ==================== Data Inflation Methods ====================

    private static String formatStatsFetchedAt(Instant fetchedAt) {
        if (fetchedAt == null)
            return "Stats: unknown";
        String time = STATS_TIME_FORMATTER.format(
                fetchedAt.atZone(ZoneId.systemDefault())
                        .toLocalTime()
                        .truncatedTo(ChronoUnit.SECONDS));
        return time;
    }

    public void inflateStatusData() {
        log("=== inflateStatusData() called ===");
        triggerInflate(statusInFlight, this::inflateStatusDataOnce);
    }

    public void inflateFluidData() {
        log("=== inflateFluidData() called ===");
        triggerInflate(fluidInFlight, this::inflateFluidDataOnce);
    }

    public void inflateActiveData() {
        log("=== inflateActiveData() called ===");
        triggerInflate(activeInFlight, this::inflateActiveDataOnce);
    }

    public void inflateTopXData() {
        log("=== inflateTopXData() called ===");
        triggerInflate(topXInFlight, this::inflateTopXDataOnce);
    }

    private void inflateStatusDataOnce() {
        final DnsBlockerHandler handler = this.dnsBlockerHandler;
        final DnsBlockerHandler handler2 = this.dnsBlocker2;
        final Tile tile = this.statusTile;
        if (tile == null) {
            return;
        }

        String statsJson = (handler != null) ? handler.getStats() : "";
        SummaryStats s1 = parseSummaryStats(statsJson);

        String statsJson2 = (handler2 != null) ? handler2.getStats() : "";
        SummaryStats s2 = parseSummaryStats(statsJson2);

        CombinedStats combined = combineStats(s1, s2);

        String lastBlocked = (handler != null) ? handler.getLastBlocked() : "";
        String finalLastBlocked = lastBlocked == null ? "" : lastBlocked;

        Platform.runLater(() -> {
            if (statusTile == null) {
                return;
            }
            statusTile.setLeftValue(combined.totalQueries());
            statusTile.setMiddleValue(combined.blockedQueries());
            statusTile.setRightValue(combined.acceptedQueries());
            statusTile.setDescription(HelperService.getHumanReadableNumber(combined.domainsBlocked()));
            statusTile.setText(finalLastBlocked);
        });
    }

    private void inflateFluidDataOnce() {
        final DnsBlockerHandler handler = this.dnsBlockerHandler;
        final DnsBlockerHandler handler2 = this.dnsBlocker2;
        if (fluidTile == null) {
            return;
        }

        String statsJson = (handler != null) ? handler.getStats() : "";
        String statsJson2 = (handler2 != null) ? handler2.getStats() : "";

        // If both are empty, return early
        if ((statsJson == null || statsJson.isBlank()) && (statsJson2 == null || statsJson2.isBlank())) {
            return;
        }
        final Instant fetchedAt = Instant.now();

        SummaryStats s1 = parseSummaryStats(statsJson);
        SummaryStats s2 = parseSummaryStats(statsJson2);
        CombinedStats combined = combineStats(s1, s2);

        double adsPercentage = combined.percentBlocked();
        String statsFetchedText = formatStatsFetchedAt(fetchedAt);

        Platform.runLater(() -> {
            if (fluidTile == null) {
                return;
            }
            fluidTile.setValue(adsPercentage);
            fluidTile.setTitle("Widget Version: " + WIDGET_VERSION);
            fluidTile.setText("Stats fetched at " + statsFetchedText);
        });
    }

    private void inflateActiveDataOnce() {
        final DnsBlockerHandler handler = this.dnsBlockerHandler;
        final DnsBlockerHandler handler2 = this.dnsBlocker2;

        // Build description showing active DNS blockers
        StringBuilder ipsText = new StringBuilder();
        if (handler != null && configDNS1 != null && configDNS1.hasValidAddress()) {
            ipsText.append(configDNS1.getIPAddress());
        }
        if (handler2 != null && configDNS2 != null && configDNS2.hasValidAddress()) {
            if (ipsText.length() > 0) {
                ipsText.append(", ");
            }
            ipsText.append(configDNS2.getIPAddress());
        }
        final String finalIpsText = ipsText.toString();

        if (ledTile == null) {
            return;
        }

        String statsJson = (handler != null) ? handler.getStats() : "";
        SummaryStats s1 = parseSummaryStats(statsJson);

        String statsJson2 = (handler2 != null) ? handler2.getStats() : "";
        SummaryStats s2 = parseSummaryStats(statsJson2);

        Boolean enabled1 = (handler != null && statsJson != null && !statsJson.isBlank())
                ? fetchDnsBlockingEnabled(handler)
                : null;
        Boolean enabled2 = (handler2 != null && statsJson2 != null && !statsJson2.isBlank())
                ? fetchDnsBlockingEnabled(handler2)
                : null;

        BlockingState state = computeBlockingState(enabled1, enabled2, s1, s2);
        this.blockingState = state;

        String apiVersion = (handler != null) ? handler.getVersion() : "";
        String apiVersion2 = (handler2 != null) ? handler2.getVersion() : "";
        String gravityUpdate = (handler != null) ? handler.getGravityLastUpdate() : "";

        String finalApiVersion = apiVersion == null ? "" : apiVersion;
        String finalApiVersion2 = apiVersion2 == null ? "" : apiVersion2;
        String finalGravityUpdate = gravityUpdate == null ? "" : gravityUpdate;

        // Determine platform label for the title
        final DnsBlockerConfig cfg1 = this.configDNS1;
        final DnsBlockerConfig cfg2 = this.configDNS2;
        boolean hasHandler1 = handler != null && cfg1 != null && cfg1.hasValidAddress();
        boolean hasHandler2 = handler2 != null && cfg2 != null && cfg2.hasValidAddress();

        String platformLabel;
        String versionDisplay;
        if (hasHandler1 && hasHandler2) {
            // Both DNS blockers configured
            if (cfg1.getPlatform() == cfg2.getPlatform()) {
                // Same platform - show platform name
                platformLabel = cfg1.getPlatform().getDisplayName();
                // Check if versions are different
                boolean v1Empty = finalApiVersion.isBlank();
                boolean v2Empty = finalApiVersion2.isBlank();
                if (v1Empty && v2Empty) {
                    versionDisplay = "";
                } else if (v1Empty) {
                    versionDisplay = finalApiVersion2;
                } else if (v2Empty) {
                    versionDisplay = finalApiVersion;
                } else if (finalApiVersion.equals(finalApiVersion2)) {
                    // Same version - show just one
                    versionDisplay = finalApiVersion;
                } else {
                    // Different versions - show both
                    versionDisplay = finalApiVersion + " / " + finalApiVersion2;
                }
            } else {
                // Different platforms - show "Mixed"
                platformLabel = "Mixed";
                versionDisplay = "";
            }
        } else if (hasHandler1) {
            // Only DNS1 configured
            platformLabel = cfg1.getPlatform().getDisplayName();
            versionDisplay = finalApiVersion;
        } else if (hasHandler2) {
            // Only DNS2 configured
            platformLabel = cfg2.getPlatform().getDisplayName();
            versionDisplay = finalApiVersion2;
        } else {
            // No DNS configured
            platformLabel = "DNS Blocker";
            versionDisplay = "";
        }

        final String finalPlatformLabel = platformLabel;
        final String finalVersionDisplay = versionDisplay;

        boolean hasAnyStats = (statsJson != null && !statsJson.isBlank())
                || (statsJson2 != null && !statsJson2.isBlank());

        Platform.runLater(() -> {
            if (ledTile == null) {
                return;
            }

            var apiTitle = finalVersionDisplay.isBlank()
                    ? finalPlatformLabel + " Version: N/A"
                    : finalPlatformLabel + " Version: " + finalVersionDisplay;
            var gravityLabel = finalGravityUpdate.isBlank()
                    ? "Gravity Last Update: N/A"
                    : finalGravityUpdate;

            ledTile.setTitle(apiTitle);
            ledTile.setDescription(!hasAnyStats ? "No active DNS blocker" : finalIpsText);

            if (!hasAnyStats) {
                ledTile.setActiveColor(Color.RED);
                ledTile.setActive(false);
                ledTile.setText(gravityLabel);
                ledTile.setTooltipText("No active DNS blocker");
                return;
            }

            switch (state) {
                case ENABLED -> {
                    ledTile.setActiveColor(Color.LIGHTGREEN);
                    ledTile.setActive(true);
                    ledTile.setText(gravityLabel);
                    ledTile.setTooltipText("DNS blocking is ENABLED (click LED circle to disable)");
                }
                case DISABLED -> {
                    ledTile.setActiveColor(Color.RED);
                    ledTile.setActive(false);
                    ledTile.setText(gravityLabel);
                    ledTile.setTooltipText("DNS blocking is DISABLED (click LED circle to enable)");
                }
                case MIXED -> {
                    ledTile.setActiveColor(Color.ORANGE);
                    ledTile.setActive(true);
                    ledTile.setText(gravityLabel);
                    ledTile.setTooltipText("DNS blocking is MIXED (one enabled, one disabled) - click to sync");
                }
                case UNKNOWN -> {
                    ledTile.setActiveColor(Color.LIGHTGREEN);
                    ledTile.setActive(true);
                    ledTile.setText(gravityLabel);
                    ledTile.setTooltipText("Click LED circle to toggle DNS blocking");
                }
            }
        });
    }

    private void inflateTopXDataOnce() {
        final DnsBlockerHandler handler = this.dnsBlockerHandler;
        if (handler == null) {
            return;
        }
        if (dataTable == null || topXTile == null) {
            return;
        }

        final int count = Math.max(1, topX);
        String topBlockedJson = handler.getTopXBlocked(count);
        List<TopDomain> domains = parseTopBlockedDomains(topBlockedJson).stream()
                .sorted(Comparator.comparingLong(TopDomain::count).reversed())
                .limit(count)
                .toList();

        Platform.runLater(() -> {
            if (dataTable == null || topXTile == null) {
                return;
            }

            HBox header = createTopXHeader();

            List<Node> rows = new ArrayList<>();
            // rows.add(header);

            int rank = 1;
            for (TopDomain d : domains) {
                String full = d.domain();
                String truncated = truncateDomain(full);
                String countText = HelperService.getHumanReadableNumber(d.count());
                rows.add(createTopBlockedItem(rank, full, truncated, countText));
                rank++;
            }

            dataTable.getChildren().setAll(rows);
            topXTile.setTitle("Top " + topX + " Blocked");
        });
    }

    // ==================== UI Component Creation ====================

    private HBox createTopXHeader() {
        String theme = widgetConfig != null ? widgetConfig.getTheme() : ThemeManager.DEFAULT_THEME;
        Color textColor = ThemeManager.getTextColor(theme);

        Label nameLabel = new Label("Domain");
        nameLabel.setTextFill(textColor);
        nameLabel.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(nameLabel, Priority.NEVER);

        Label blocksLabel = new Label("Nbr Blocks");
        blocksLabel.setTextFill(textColor);
        blocksLabel.setAlignment(Pos.CENTER_RIGHT);
        blocksLabel.setMinWidth(50);
        HBox.setHgrow(blocksLabel, Priority.NEVER);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox header = new HBox(5, nameLabel, spacer, blocksLabel);
        header.setAlignment(Pos.CENTER_LEFT);
        header.setFillHeight(true);

        return header;
    }

    private HBox createSpacerRow() {
        Region spacer = new Region();
        spacer.setPrefSize(5, 5);
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox spacerRow = new HBox(5, spacer);
        spacerRow.setAlignment(Pos.CENTER_LEFT);
        spacerRow.setFillHeight(true);

        return spacerRow;
    }

    private HBox createTopBlockedItem(int rank, String fullDomain, String truncatedDomain, String blockCount) {
        log("createTopBlockedItem() - Creating item #" + rank + ": " + truncatedDomain + " (" + blockCount
                + " blocks)");

        String theme = widgetConfig != null ? widgetConfig.getTheme() : ThemeManager.DEFAULT_THEME;
        Color textColor = ThemeManager.getTextColor(theme);

        // Try to load rank icon from classpath resources
        ImageView iconView = loadRankIcon(rank);

        Label domainLabel = new Label(truncatedDomain);
        domainLabel.setTextFill(textColor);
        domainLabel.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(domainLabel, Priority.NEVER);

        Region spacer = new Region();
        spacer.setPrefSize(5, 5);
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Label valueLabel = new Label(blockCount);
        valueLabel.setTextFill(textColor);
        valueLabel.setAlignment(Pos.CENTER_RIGHT);
        valueLabel.setMinWidth(50);
        HBox.setHgrow(valueLabel, Priority.NEVER);

        // Add tooltip with full domain name
        Tooltip tooltip = new Tooltip(fullDomain);
        tooltip.setShowDelay(Duration.millis(TOOLTIP_DELAY_MS));
        Tooltip.install(domainLabel, tooltip);

        HBox row;
        if (iconView != null) {
            row = new HBox(5, iconView, domainLabel, spacer, valueLabel);
        } else {
            row = new HBox(5, domainLabel, spacer, valueLabel);
        }
        row.setAlignment(Pos.CENTER_LEFT);
        row.setFillHeight(true);

        log("createTopBlockedItem() - Item #" + rank + " created");
        return row;
    }

    /**
     * Loads a rank icon from classpath resources.
     * 
     * @param rank the rank number (1-5)
     * @return ImageView with the icon, or null if not found
     */
    private ImageView loadRankIcon(int rank) {
        String resourcePath = RANK_ICON_PATH_PATTERN.formatted(rank);
        URL url = getClass().getResource(resourcePath);

        if (url != null) {
            try {
                Image image = new Image(url.toExternalForm());
                ImageView imageView = new ImageView(image);
                imageView.setFitHeight(10);
                imageView.setFitWidth(10);
                log("loadRankIcon() - Image loaded successfully from " + resourcePath);
                return imageView;
            } catch (Exception e) {
                log("loadRankIcon() - WARNING: Failed to load image: " + e.getMessage());
            }
        } else {
            log("loadRankIcon() - WARNING: Icon resource not found: " + resourcePath);
        }

        return null;
    }

    // ==================== Tile Initialization ====================

    private void initTiles() {
        log("=== initTiles() called ===");

        log("Creating Fluid tile...");
        initFluidTile();
        log("Fluid tile created");

        log("Creating LED tile...");
        initLEDTile();
        log("LED tile created");

        log("Creating Status tile...");
        initStatusTile();
        log("Status tile created");

        log("Creating Custom tile (TopX)...");
        initCustomTile();
        log("Custom tile created");

        log("=== initTiles() complete ===");
    }

    private void initFluidTile() {
        log("initFluidTile() - Building FLUID tile with size " + tileWidth + "x" + tileHeight);

        String theme = widgetConfig != null ? widgetConfig.getTheme() : ThemeManager.DEFAULT_THEME;

        fluidTile = TileBuilder.create()
                .skinType(Tile.SkinType.FLUID)
                .prefSize(tileWidth, tileHeight)
                .title("Widget Version")
                .text("Widget Version: " + WIDGET_VERSION)
                .unit("\u0025")
                .decimals(0)
                .barColor(Tile.RED)
                .animated(true)
                .backgroundColor(ThemeManager.getTileBackgroundColor(theme))
                .foregroundColor(ThemeManager.getForegroundColor(theme))
                .titleColor(ThemeManager.getTitleColor(theme))
                .textColor(ThemeManager.getTextColor(theme))
                .valueColor(ThemeManager.getValueColor(theme))
                .unitColor(ThemeManager.getTextColor(theme))
                .build();

        fluidTile.setValue(0);
        log("initFluidTile() - Fluid tile built, initial value set to 0");
    }

    private void initLEDTile() {
        log("initLEDTile() - Building LED tile with size " + tileWidth + "x" + tileHeight);

        String theme = widgetConfig != null ? widgetConfig.getTheme() : ThemeManager.DEFAULT_THEME;

        ledTile = TileBuilder.create()
                .skinType(Tile.SkinType.LED)
                .prefSize(tileWidth, tileHeight)
                .title("API Version")
                .description("Description")
                .text("Whatever text")
                .backgroundColor(ThemeManager.getTileBackgroundColor(theme))
                .foregroundColor(ThemeManager.getForegroundColor(theme))
                .titleColor(ThemeManager.getTitleColor(theme))
                .textColor(ThemeManager.getTextColor(theme))
                .descriptionColor(ThemeManager.getTextColor(theme))
                .build();

        ledTile.setActive(true);
        log("initLEDTile() - LED tile built, active set to true");
    }

    private void setupDnsBlockingToggle() {
        if (ledTile == null)
            return;

        ledTile.addEventHandler(MouseEvent.MOUSE_CLICKED, event -> {
            if (event.getButton() != MouseButton.PRIMARY)
                return;
            if (!wasLedCircleClicked(event))
                return;

            // Animate click feedback before toggling
            animateLedClickFeedback();
            toggleDnsBlocking();
            event.consume();
        });

        // Hint for users
        if (ledTile.getTooltipText() == null || ledTile.getTooltipText().isBlank()) {
            ledTile.setTooltipText("Click LED circle to toggle DNS blocking");
        }
    }

    /**
     * Animates the LED to simulate a physical button click with gradual color
     * changes.
     * The animation briefly flashes white/yellow, then transitions to the target
     * color.
     */
    private void animateLedClickFeedback() {
        if (ledTile == null)
            return;

        // Store the current color to restore later (inflateActiveData will set the
        // final color)
        Color originalColor = ledTile.getActiveColor();
        boolean wasActive = ledTile.isActive();

        // Ensure the LED is visible during animation
        ledTile.setActive(true);

        // Create a "press" animation: flash to white/bright, then to yellow, then back
        Timeline clickAnimation = new Timeline(
                // Phase 1: Flash to bright white (button press effect)
                new KeyFrame(Duration.ZERO,
                        new KeyValue(ledTile.activeColorProperty(), Color.WHITE)),
                // Phase 2: Transition to yellow (mid-press glow)
                new KeyFrame(Duration.millis(100),
                        new KeyValue(ledTile.activeColorProperty(), Color.YELLOW)),
                // Phase 3: Transition to orange (processing indicator)
                new KeyFrame(Duration.millis(200),
                        new KeyValue(ledTile.activeColorProperty(), Color.ORANGE)),
                // Phase 4: Briefly dim to show "release"
                new KeyFrame(Duration.millis(300),
                        new KeyValue(ledTile.activeColorProperty(), Color.DARKGRAY)),
                // Phase 5: Restore to original color (actual state will be set by
                // inflateActiveData)
                new KeyFrame(Duration.millis(400),
                        new KeyValue(ledTile.activeColorProperty(), originalColor)));

        // After animation completes, restore active state if it was different
        clickAnimation.setOnFinished(e -> {
            // The actual color and state will be set by inflateActiveData() called in
            // toggleDnsBlocking
            // This just ensures we don't leave the LED in a weird state if something fails
            if (!wasActive && ledTile.isActive()) {
                // Let inflateActiveData handle this; don't override prematurely
            }
        });

        clickAnimation.play();
    }

    /**
     * Best-effort detection: only toggle when the click originated on the LED
     * “circle”.
     * Falls back to allowing clicks on the tile if we can't identify the underlying
     * node.
     */
    private boolean wasLedCircleClicked(MouseEvent event) {
        if (event == null || event.getPickResult() == null)
            return true;
        Node n = event.getPickResult().getIntersectedNode();
        if (n == null)
            return true;
        while (n != null) {
            List<String> classes = n.getStyleClass();
            if (classes != null) {
                // TilesFX LED skin typically uses style classes like "led"
                if (classes.contains("led") || classes.contains("led-frame") || classes.contains("indicator")) {
                    return true;
                }
            }
            n = n.getParent();
        }
        // If we couldn't confirm (CSS classes vary between TilesFX versions),
        // allow toggling when the user clicks the LED tile.
        return true;
    }

    private void toggleDnsBlocking() {
        log("toggleDnsBlocking() called");
        runAsync(() -> {
            // Determine target state based on last-known state; if uncertain, re-check via
            // summary JSON.
            Boolean currentEnabled = switch (blockingState) {
                case ENABLED -> true;
                case DISABLED -> false;
                case MIXED, UNKNOWN -> null;
            };

            if (currentEnabled == null) {
                // Best-effort refresh from status endpoint (preferred) then summary fallback
                if (dnsBlockerHandler != null)
                    currentEnabled = fetchDnsBlockingEnabled(dnsBlockerHandler);
            }

            // Toggle: if still unknown, alternate locally so clicks still toggle
            boolean targetEnable;
            if (currentEnabled != null) {
                targetEnable = !currentEnabled;
            } else {
                fallbackToggleFlag = !fallbackToggleFlag;
                targetEnable = fallbackToggleFlag;
            }

            log("Toggling DNS blocking -> " + (targetEnable ? "ENABLED" : "DISABLED"));

            // Apply to all configured instances (best effort)
            if (dnsBlockerHandler != null)
                dnsBlockerHandler.setDnsBlocking(targetEnable, null);
            if (dnsBlocker2 != null)
                dnsBlocker2.setDnsBlocking(targetEnable, null);

            // Refresh LED/status immediately after change
            inflateActiveData();
            inflateStatusData();
        });
    }

    // ==================== JSON Parsing ====================

    private record SummaryStats(boolean active, long totalQueries, long blockedQueries, double percentBlocked,
            long domainsBlocked, Boolean dnsBlockingEnabled) {
        static SummaryStats inactive() {
            return new SummaryStats(false, 0L, 0L, 0.0, 0L, null);
        }
    }

    private record CombinedStats(long totalQueries, long blockedQueries, long acceptedQueries, double percentBlocked,
            long domainsBlocked) {
    }

    private record TopDomain(String domain, long count) {
    }

    private SummaryStats parseSummaryStats(String json) {
        if (json == null || json.isBlank())
            return SummaryStats.inactive();
        try {
            JsonNode root = JSON.readTree(json);

            long total = firstLong(root,
                    // Generic schema (dnsblocker.stats.v1) and other nested formats
                    path("num_dns_queries"),
                    path("queries", "total"),
                    path("queries", "total_queries"),
                    path("dns_queries_today"));

            long blocked = firstLong(root,
                    // Generic schema (dnsblocker.stats.v1) and other nested formats
                    path("num_blocked_filtering"),
                    path("queries", "blocked"),
                    path("queries", "blocked_queries"),
                    path("ads_blocked_today"));

            double percent = firstDouble(root,
                    path("queries", "percent_blocked"),
                    path("ads_percentage_today"));
            if ((percent <= 0.0) && total > 0L && blocked >= 0L) {
                percent = (blocked / (double) total) * 100.0;
            }

            long domainsBlocked = firstLong(root,
                    // Generic schema (dnsblocker.stats.v1)
                    path("blocklist", "size"),
                    path("domains", "blocked"),
                    path("domains_being_blocked"),
                    path("gravity", "domains_being_blocked"));

            Boolean dnsEnabled = parseDnsBlockingEnabled(root);

            return new SummaryStats(true, total, blocked, percent, domainsBlocked, dnsEnabled);
        } catch (Exception e) {
            log("WARNING: Failed to parse summary stats JSON: " + e.getMessage());
            return SummaryStats.inactive();
        }
    }

    private CombinedStats combineStats(SummaryStats s1, SummaryStats s2) {
        long total = 0L;
        long blocked = 0L;
        long domainsBlocked = 0L;

        if (s1 != null && s1.active()) {
            total += s1.totalQueries();
            blocked += s1.blockedQueries();
            domainsBlocked = Math.max(domainsBlocked, s1.domainsBlocked());
        }
        if (s2 != null && s2.active()) {
            total += s2.totalQueries();
            blocked += s2.blockedQueries();
            domainsBlocked = Math.max(domainsBlocked, s2.domainsBlocked());
        }

        long accepted = Math.max(0L, total - blocked);
        double percent = (total > 0L) ? (blocked / (double) total) * 100.0 : 0.0;

        return new CombinedStats(total, blocked, accepted, percent, domainsBlocked);
    }

    /*
     * DNS2 support intentionally disabled.
     * User request:
     * "no need for 2 DNS management, comment all code related to 2 DNSs"
     *
     * private BlockingState computeBlockingState(PiholeStats stats, Boolean b1,
     * Boolean b2, SummaryStats s1, SummaryStats s2) {
     * if (stats == null || stats.bothInactive()) return BlockingState.UNKNOWN;
     * // If status endpoint failed, fall back to any info we might have found in
     * summary
     * if (b1 == null && stats.isActive1() && s1 != null) b1 =
     * s1.dnsBlockingEnabled();
     * if (b2 == null && stats.isActive2() && s2 != null) b2 =
     * s2.dnsBlockingEnabled();
     *
     * if (b1 == null && b2 == null) return BlockingState.UNKNOWN;
     * if (b1 != null && b2 == null) return b1 ? BlockingState.ENABLED :
     * BlockingState.DISABLED;
     * if (b1 == null) return b2 ? BlockingState.ENABLED : BlockingState.DISABLED;
     * if (b1.equals(b2)) return b1 ? BlockingState.ENABLED :
     * BlockingState.DISABLED;
     * return BlockingState.MIXED;
     * }
     */

    private BlockingState computeBlockingStateSingle(Boolean enabled, SummaryStats summary) {
        // If status endpoint failed, fall back to any info we might have found in
        // summary JSON.
        if (enabled == null && summary != null)
            enabled = summary.dnsBlockingEnabled();
        if (enabled == null)
            return BlockingState.UNKNOWN;
        return enabled ? BlockingState.ENABLED : BlockingState.DISABLED;
    }

    private BlockingState computeBlockingState(Boolean b1, Boolean b2, SummaryStats s1, SummaryStats s2) {
        // Fall back to summary stats if status endpoint didn't return blocking state
        if (b1 == null && s1 != null && s1.active())
            b1 = s1.dnsBlockingEnabled();
        if (b2 == null && s2 != null && s2.active())
            b2 = s2.dnsBlockingEnabled();

        // Check if we have any active handlers
        boolean has1 = s1 != null && s1.active();
        boolean has2 = s2 != null && s2.active();

        if (!has1 && !has2)
            return BlockingState.UNKNOWN;
        if (has1 && !has2)
            return computeBlockingStateSingle(b1, s1);
        if (!has1 && has2)
            return computeBlockingStateSingle(b2, s2);

        // Both active
        if (b1 == null && b2 == null)
            return BlockingState.UNKNOWN;
        if (b1 == null)
            return b2 ? BlockingState.ENABLED : BlockingState.DISABLED;
        if (b2 == null)
            return b1 ? BlockingState.ENABLED : BlockingState.DISABLED;
        if (b1.equals(b2))
            return b1 ? BlockingState.ENABLED : BlockingState.DISABLED;
        return BlockingState.MIXED;
    }

    private Boolean fetchDnsBlockingEnabled(DnsBlockerHandler handler) {
        if (handler == null)
            return null;

        // Preferred: dedicated endpoint
        String statusJson = handler.getDnsBlockingStatus();
        Boolean enabled = parseDnsBlockingEnabledSafe(statusJson);
        if (enabled != null)
            return enabled;

        // Fallback: summary (some versions include status info there)
        String summaryJson = handler.getStats();
        return parseDnsBlockingEnabledSafe(summaryJson);
    }

    private Boolean parseDnsBlockingEnabledSafe(String json) {
        if (json == null || json.isBlank())
            return null;
        try {
            JsonNode root = JSON.readTree(json);
            return parseDnsBlockingEnabled(root);
        } catch (Exception ignored) {
            return null;
        }
    }

    private Boolean parseDnsBlockingEnabled(JsonNode root) {
        if (root == null)
            return null;

        // Generic + common patterns:
        // - blocking.enabled: true/false (generic schema)
        // - status: "enabled" / "disabled"
        // - blocking: "enabled" / "disabled"
        // - blocking: true/false
        JsonNode statusNode = firstNode(root,
                path("blocking", "enabled"),
                path("status"),
                path("blocking"),
                path("dns", "blocking"),
                path("dns", "status"));

        if (statusNode == null || statusNode.isMissingNode() || statusNode.isNull())
            return null;

        if (statusNode.isBoolean()) {
            return statusNode.asBoolean();
        }

        String txt = statusNode.asText("");
        if (txt.equalsIgnoreCase("enabled"))
            return true;
        if (txt.equalsIgnoreCase("disabled"))
            return false;
        if (txt.equalsIgnoreCase("true"))
            return true;
        if (txt.equalsIgnoreCase("false"))
            return false;

        return null;
    }

    private List<TopDomain> parseTopBlockedDomains(String json) {
        if (json == null || json.isBlank())
            return List.of();
        try {
            JsonNode root = JSON.readTree(json);
            List<TopDomain> result = new ArrayList<>();

            // Try Pi-hole v6 format: {"domains": [{"domain": "...", "count": 123}]}
            JsonNode domains = root.path("domains");
            if (domains.isArray() && domains.size() > 0) {
                for (JsonNode item : domains) {
                    String domain = item.path("domain").asText("");
                    long count = item.path("count").asLong(0L);
                    if (domain != null && !domain.isBlank()) {
                        result.add(new TopDomain(domain, Math.max(0L, count)));
                    }
                }
                return result;
            }

            // Try AdGuard Home format: {"top_ads": {"domain1.com": 123, "domain2.com":
            // 456}}
            JsonNode topAds = root.path("top_ads");
            if (topAds.isObject() && topAds.size() > 0) {
                var fields = topAds.fields();
                while (fields.hasNext()) {
                    var entry = fields.next();
                    String domain = entry.getKey();
                    long count = entry.getValue().asLong(0L);
                    if (domain != null && !domain.isBlank()) {
                        result.add(new TopDomain(domain, Math.max(0L, count)));
                    }
                }
                return result;
            }

            return List.of();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to parse top domains JSON", e);
            return List.of();
        }
    }

    private static String[] path(String... parts) {
        return parts;
    }

    private static JsonNode nodeAt(JsonNode root, String[] path) {
        JsonNode n = root;
        for (String p : path) {
            if (n == null)
                return null;
            n = n.path(p);
        }
        return n;
    }

    private static JsonNode firstNode(JsonNode root, String[]... paths) {
        if (root == null || paths == null)
            return null;
        for (String[] p : paths) {
            JsonNode n = nodeAt(root, p);
            if (n != null && !n.isMissingNode() && !n.isNull())
                return n;
        }
        return null;
    }

    private static long firstLong(JsonNode root, String[]... paths) {
        JsonNode n = firstNode(root, paths);
        if (n == null)
            return 0L;
        if (n.isNumber())
            return n.asLong(0L);
        String txt = n.asText("");
        try {
            return Long.parseLong(txt);
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static double firstDouble(JsonNode root, String[]... paths) {
        JsonNode n = firstNode(root, paths);
        if (n == null)
            return 0.0;
        if (n.isNumber())
            return n.asDouble(0.0);
        String txt = n.asText("");
        try {
            return Double.parseDouble(txt);
        } catch (Exception ignored) {
            return 0.0;
        }
    }

    private void initStatusTile() {
        log("initStatusTile() - Building STATUS tile with size " + tileWidth + "x" + tileHeight);

        String theme = widgetConfig != null ? widgetConfig.getTheme() : ThemeManager.DEFAULT_THEME;

        Indicator leftGraphics = new Indicator(Tile.BLUE);
        leftGraphics.setOn(true);

        Indicator middleGraphics = new Indicator(Tile.RED);
        middleGraphics.setOn(true);

        Indicator rightGraphics = new Indicator(Tile.GREEN);
        rightGraphics.setOn(true);

        log("initStatusTile() - Indicators created (Blue, Red, Green)");

        statusTile = TileBuilder.create()
                .skinType(Tile.SkinType.STATUS)
                .prefSize(tileWidth, tileHeight)
                .title("Lists ")
                .leftText("Processed")
                .middleText("Blocked")
                .rightText("Accepted")
                .leftGraphics(leftGraphics)
                .middleGraphics(middleGraphics)
                .rightGraphics(rightGraphics)
                .text("Gravity Status")
                .backgroundColor(ThemeManager.getTileBackgroundColor(theme))
                .foregroundColor(ThemeManager.getForegroundColor(theme))
                .titleColor(ThemeManager.getTitleColor(theme))
                .textColor(ThemeManager.getTextColor(theme))
                .valueColor(ThemeManager.getValueColor(theme))
                .build();

        statusTile.setLeftValue(0);
        statusTile.setMiddleValue(0);
        statusTile.setRightValue(0);

        log("initStatusTile() - Status tile built, initial values set to 0");
    }

    private void initCustomTile() {
        log("initCustomTile() - Building CUSTOM tile for Top " + topX + " Blocked");

        String theme = widgetConfig != null ? widgetConfig.getTheme() : ThemeManager.DEFAULT_THEME;

        dataTable = new VBox();
        dataTable.setFillWidth(true);
        // Pin header + items to the top of the tile.
        dataTable.setAlignment(Pos.TOP_LEFT);
        dataTable.setSpacing(0);
        dataTable.setPadding(new Insets(5, 0, 5, 0));
        dataTable.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        log("initCustomTile() - DataTable VBox created");

        String copyright = "Copyright (C) " + Year.now().getValue() + ".  Reda ELFARISSI aka FoKss-LTS";

        // Wrap the VBox in a root container that can expand, so the Tile skin doesn't
        // vertically center the content.
        topXGraphicRoot = new BorderPane();
        topXGraphicRoot.setTop(dataTable);
        BorderPane.setAlignment(dataTable, Pos.TOP_LEFT);
        topXGraphicRoot.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        topXTile = TileBuilder.create()
                .skinType(Tile.SkinType.CUSTOM)
                .prefSize(tileWidth, tileHeight)
                .title("Top " + topX + " Blocked")
                .text(copyright)
                .graphic(topXGraphicRoot)
                .backgroundColor(ThemeManager.getTileBackgroundColor(theme))
                .foregroundColor(ThemeManager.getForegroundColor(theme))
                .titleColor(ThemeManager.getTitleColor(theme))
                .textColor(ThemeManager.getTextColor(theme))
                .build();

        log("initCustomTile() - TopX tile built with title 'Top " + topX + " Blocked'");
    }

    // ==================== Context Menu ====================

    private void initializeContextMenu() {
        log("=== initializeContextMenu() called ===");

        MenuItem hideToTrayItem = new MenuItem("Hide to Tray");
        hideToTrayItem.setOnAction(_ -> {
            log("Context menu: 'Hide to Tray' clicked");
            if (appActions != null) {
                appActions.hideToTray();
            }
        });

        MenuItem refreshItem = new MenuItem("Refresh All Now");
        refreshItem.setOnAction(_ -> {
            log("Context menu: 'Refresh All Now' clicked");
            inflateAllData();
        });

        MenuItem configItem = new MenuItem("Settings");
        configItem.setOnAction(_ -> {
            log("Context menu: 'Settings' clicked");
            if (appActions != null) {
                appActions.openConfigurationWindow();
            }
        });

        MenuItem exitItem = new MenuItem("Exit");
        exitItem.setOnAction(_ -> {
            log("Context menu: 'Exit' clicked - shutting down");
            if (appActions != null) {
                appActions.requestExit();
            } else {
                // fallback for tests / legacy usage
                shutdown();
            }
        });

        log("Menu items created: Hide to Tray, Refresh All Now, Settings, Exit");

        final ContextMenu contextMenu = new ContextMenu(hideToTrayItem, refreshItem, configItem, exitItem);

        // Attach context menu handler
        log("Attaching context menu to gridPane...");
        attachContextMenuHandler(gridPane, contextMenu);

        log("Attaching context menu to " + gridPane.getChildren().size() + " child nodes...");
        for (Node child : gridPane.getChildren()) {
            attachContextMenuHandler(child, contextMenu);
        }

        log("=== initializeContextMenu() complete ===");
    }

    private void attachContextMenuHandler(Node node, ContextMenu contextMenu) {
        node.addEventHandler(MouseEvent.MOUSE_PRESSED, event -> {
            if (event.isSecondaryButtonDown()) {
                log("Right-click detected, showing context menu");
                contextMenu.show(gridPane, event.getScreenX(), event.getScreenY());
            } else if (contextMenu.isShowing()) {
                contextMenu.hide();
            }
        });
    }

    // ==================== Utility Methods ====================

    private String truncateDomain(String domain) {
        if (domain == null) {
            return "";
        }
        return domain.length() <= DOMAIN_TRUNCATE_LENGTH
                ? domain
                : domain.substring(0, DOMAIN_TRUNCATE_LENGTH) + TRUNCATION_SUFFIX;
    }

    private String formatConfig(DnsBlockerConfig config) {
        return config != null
                ? config.getIPAddress() + ":" + config.getPort() + " (" + config.platform() + ")"
                : "null";
    }

    private String formatWidgetConfig(WidgetConfig config) {
        return config != null
                ? "size=" + config.getSize() + ", layout=" + config.getLayout()
                : "null";
    }

    // ==================== Public API ====================

    @FXML
    public void openConfigurationWindow() {
        log("openConfigurationWindow() called");
        if (appActions != null) {
            appActions.openConfigurationWindow();
        }
    }

    public Pane getGridPane() {
        log("getGridPane() called - returning gridPane: " + (gridPane != null ? "exists" : "null"));
        return gridPane;
    }

    public DnsBlockerConfig getConfigDNS1() {
        log("getConfigDNS1() - returning: " + formatConfig(configDNS1));
        return configDNS1;
    }

    public void setConfigDNS1(DnsBlockerConfig configDNS1) {
        log("setConfigDNS1() - setting to: " + formatConfig(configDNS1));
        this.configDNS1 = configDNS1;
    }

    public DnsBlockerConfig getConfigDNS2() {
        log("getConfigDNS2() - returning: " + formatConfig(configDNS2));
        return configDNS2;
    }

    public void setConfigDNS2(DnsBlockerConfig configDNS2) {
        log("setConfigDNS2() - setting to: " + formatConfig(configDNS2));
        this.configDNS2 = configDNS2;
    }

    public WidgetConfig getWidgetConfig() {
        log("getWidgetConfig() - returning: " + formatWidgetConfig(widgetConfig));
        return widgetConfig;
    }

    public void setWidgetConfig(WidgetConfig widgetConfig) {
        log("setWidgetConfig() - setting to: " + formatWidgetConfig(widgetConfig));
        this.widgetConfig = widgetConfig;
        applyTopXFromConfig();
        applyIntervalsFromConfig();
        if (topXTile != null) {
            topXTile.setTitle("Top " + topX + " Blocked");
        }
        if (scheduler != null) {
            restartSchedulers();
        }
    }

    /**
     * Applies new DNS and widget configuration values and refreshes the UI.
     */
    public void applyConfiguration(DnsBlockerConfig newConfigDNS1, DnsBlockerConfig newConfigDNS2,
            WidgetConfig newWidgetConfig) {
        setConfigDNS1(newConfigDNS1);
        setConfigDNS2(newConfigDNS2);
        setWidgetConfig(newWidgetConfig);
        refreshPihole();
        String theme = newWidgetConfig != null ? newWidgetConfig.getTheme() : ThemeManager.DEFAULT_THEME;
        applyTheme(theme);
    }

    /**
     * Triggers a full data refresh across all tiles.
     * Invoked when the widget becomes visible again (e.g., restored from tray).
     */
    public void refreshAllTiles() {
        log("refreshAllTiles() called");
        inflateAllData();
    }

    /**
     * Applies the specified theme to the widget.
     * Updates background colors and other theme-specific styling.
     *
     * @param theme the theme name (Dark or Light)
     */
    public void applyTheme(String theme) {
        log("applyTheme() - applying theme: " + theme);

        if (gridPane != null) {
            Color bgColor = ThemeManager.getBackgroundColor(theme);
            gridPane.setBackground(new Background(new BackgroundFill(bgColor, CornerRadii.EMPTY, Insets.EMPTY)));
            log("Grid pane background updated for theme: " + theme);
        }

        // Update copyright label color
        if (dakLabel != null) {
            Color textColor = ThemeManager.getMutedTextColor(theme);
            dakLabel.setTextFill(textColor);
        }

        // Update tile colors
        Color tileBg = ThemeManager.getTileBackgroundColor(theme);
        Color tileFg = ThemeManager.getForegroundColor(theme);
        Color titleColor = ThemeManager.getTitleColor(theme);
        Color textColor = ThemeManager.getTextColor(theme);
        Color valueColor = ThemeManager.getValueColor(theme);

        if (fluidTile != null) {
            fluidTile.setBackgroundColor(tileBg);
            fluidTile.setForegroundColor(tileFg);
            fluidTile.setTitleColor(titleColor);
            fluidTile.setTextColor(textColor);
            fluidTile.setValueColor(valueColor);
            fluidTile.setUnitColor(textColor);
        }

        if (ledTile != null) {
            ledTile.setBackgroundColor(tileBg);
            ledTile.setForegroundColor(tileFg);
            ledTile.setTitleColor(titleColor);
            ledTile.setTextColor(textColor);
            ledTile.setDescriptionColor(textColor);
        }

        if (statusTile != null) {
            statusTile.setBackgroundColor(tileBg);
            statusTile.setForegroundColor(tileFg);
            statusTile.setTitleColor(titleColor);
            statusTile.setTextColor(textColor);
            statusTile.setValueColor(valueColor);
        }

        if (topXTile != null) {
            topXTile.setBackgroundColor(tileBg);
            topXTile.setForegroundColor(tileFg);
            topXTile.setTitleColor(titleColor);
            topXTile.setTextColor(textColor);
        }

        // Update dataTable text colors for TopX tile
        if (dataTable != null) {
            updateDataTableTheme(theme);
        }

        log("Tile colors updated for theme: " + theme);
    }

    /**
     * Updates the TopX data table labels with theme-appropriate colors.
     */
    private void updateDataTableTheme(String theme) {
        Color textColor = ThemeManager.getTextColor(theme);
        for (Node node : dataTable.getChildren()) {
            if (node instanceof HBox row) {
                for (Node child : row.getChildren()) {
                    if (child instanceof Label label) {
                        label.setTextFill(textColor);
                    }
                }
            }
        }
    }
}
