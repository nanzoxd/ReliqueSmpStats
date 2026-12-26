package com.relique.onlineapi;

import com.relique.onlineapi.stats.StatsManager;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collection;

public class OnlineApiPlugin extends JavaPlugin {

    private HttpServer server;
    private StatsManager statsManager;
    private BukkitTask autosaveTask;
    private HealthManager health;
    private RecipesService recipes;
    private HttpServer localServer;      // private 127.0.0.1 copy of the API, used by WebsiteSync
    private WebsiteSync sync;
    private HttpServer discordServer;    // private 127.0.0.1 API for the Discord bots
    private final java.util.List<com.relique.onlineapi.discord.DiscordBot> bots = new java.util.ArrayList<>();
    private com.relique.onlineapi.dialog.RankedLookup rankedLookup; // null when ranked.enabled is false
    private com.relique.onlineapi.dialog.PromotionTitle promotion;

    /** RankedSMPX rank cache, or null when ranked.enabled is false. */
    public com.relique.onlineapi.dialog.RankedLookup getRankedLookup() { return rankedLookup; }

    public com.relique.onlineapi.dialog.PromotionTitle getPromotion() { return promotion; }

    /** Used by other plugins (EventCore) to read/set the Elo gain multiplier. */
    public StatsManager getStatsManager() { return statsManager; }

    @Override
    public void onEnable() {
        saveDefaultConfig();

        statsManager = new StatsManager(this);
        if (getCommand("stats") != null) {
            ResetCommand cmd = new ResetCommand(statsManager);
            getCommand("stats").setExecutor(cmd);
            getCommand("stats").setTabCompleter(cmd);
        }
        getServer().getPluginManager().registerEvents(new StatsListener(statsManager, this), this);
        promotion = new com.relique.onlineapi.dialog.PromotionTitle(this, statsManager);
        statsManager.setPromotionListener((uuid, name, fromRank, toRank) -> promotion.show(uuid, name, toRank));
        health = new HealthManager(this);
        getServer().getPluginManager().registerEvents(health, this);
        health.start();
        recipes = new RecipesService(this);

        startRanked();

        ReloadCommand reload = new ReloadCommand(this);
        if (getCommand("reliqueapi") != null) {
            getCommand("reliqueapi").setExecutor(reload);
            getCommand("reliqueapi").setTabCompleter(reload);
        }
        com.relique.onlineapi.dialog.Dialogs.init(this, statsManager);
        logDetected();

        // Anyone already online when /reload happened should get a session start too.
        String premiumPerm = getConfig().getString("dialogs.premium-permission", "");
        for (Player p : Bukkit.getOnlinePlayers()) {
            statsManager.onJoin(p.getUniqueId(), p.getName());
            if (!premiumPerm.isBlank()) statsManager.setPremium(p.getUniqueId(), p.getName(), p.hasPermission(premiumPerm));
        }

        startHttpServer();
        recipes.start();
        sync = new WebsiteSync(this);
        startSync();
        startDiscord();
        scheduleAutosave();
    }

    /**
     * Re-reads config.yml and applies it live: Elo settings, dialog settings/placeholders, the
     * API port + key, and the autosave interval. Stats on disk and in memory are not touched.
     * Called by /reliqueapi reload (works from the console too).
     */
    public void reloadAll() {
        reloadConfig();
        statsManager.reloadSettings();
        promotion.reload();
        health.reload();
        startRanked();

        com.relique.onlineapi.dialog.Dialogs.shutdown();
        com.relique.onlineapi.dialog.Dialogs.init(this, statsManager);
        logDetected();

        stopHttpServer();
        startHttpServer();
        recipes.start();
        startSync();
        startDiscord();
        scheduleAutosave();
    }

    /** One console line per plugin this one found and works with. */
    private void logDetected() {
        for (String line : PluginDetector.describe(getConfig().getString("ranked.plugin-name", "RankedSMPX"))) {
            getLogger().info("Detected: " + line);
        }
    }

    /** (Re)starts or stops the ranked-plugin rank cache according to ranked.enabled. */
    private void startRanked() {
        if (rankedLookup != null) {
            rankedLookup.stop();
            rankedLookup = null;
        }
        if (getConfig().getBoolean("ranked.enabled", true)) {
            rankedLookup = new com.relique.onlineapi.dialog.RankedLookup(this);
            rankedLookup.start();
        }
    }

    /** Starts one bot per token in discord.tokens. */
    private void startDiscord() {
        if (!getConfig().getBoolean("discord.enabled", false)) return;
        java.util.List<String> tokens = getConfig().getStringList("discord.tokens").stream()
                .map(String::trim).filter(t -> !t.isEmpty()).distinct().toList();
        if (tokens.isEmpty()) {
            getLogger().warning("discord.enabled is true but discord.tokens is empty.");
            return;
        }
        String apiKey = getConfig().getString("api-key", "");
        try {
            discordServer = HttpServer.create(new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
            registerContexts(discordServer, apiKey);
            discordServer.start();
        } catch (IOException e) {
            getLogger().severe("Discord bots could not start their private API: " + e.getMessage());
            return;
        }
        String host = discordServer.getAddress().getAddress().getHostAddress();
        if (host.contains(":")) host = "[" + host + "]";
        String base = "http://" + host + ":" + discordServer.getAddress().getPort();
        for (String token : tokens) {
            var bot = new com.relique.onlineapi.discord.DiscordBot(this, token, "bot " + (bots.size() + 1), base, apiKey);
            bots.add(bot);
            bot.start();
        }
    }

    private void stopDiscord() {
        bots.forEach(com.relique.onlineapi.discord.DiscordBot::stop);
        bots.clear();
        if (discordServer != null) {
            discordServer.stop(0);
            discordServer = null;
        }
    }

    private void stopHttpServer() {
        stopDiscord();
        if (sync != null) sync.stop();
        if (localServer != null) {
            localServer.stop(0);
            localServer = null;
        }
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    /** Starts the private loopback API and the website sync (config: website-sync). */
    private void startSync() {
        if (sync == null) return;
        if (!getConfig().getBoolean("website-sync.enabled", true)
                || getConfig().getString("website-sync.url", "").isBlank()) { sync.start(0, ""); return; }
        String apiKey = getConfig().getString("api-key", "");
        try {
            localServer = HttpServer.create(new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
            registerContexts(localServer, apiKey);
            localServer.setExecutor(null);
            localServer.start();
            sync.start(localServer.getAddress().getPort(), apiKey);
        } catch (IOException e) {
            getLogger().severe("Website sync could not start its private API: " + e.getMessage());
        }
    }

    private boolean registerContexts(HttpServer s, String apiKey) {
        s.createContext("/api/online", new OnlineHandler(apiKey));
        s.createContext("/api/stats", new StatsHttpHandler(statsManager, apiKey, rankedLookup));
        s.createContext("/api/events", new EventsHttpHandler(statsManager, apiKey));
        s.createContext("/api/teams", new TeamsHttpHandler(statsManager, apiKey));
        s.createContext("/api/health", new HealthHttpHandler(health, apiKey));
        s.createContext("/api/recipes", new RecipesHttpHandler(recipes, apiKey));
        boolean ranked = getConfig().getBoolean("ranked.enabled", true);
        if (ranked) s.createContext("/api/ranked", new RankedHttpHandler(this, apiKey));
        return ranked;
    }

    private void startHttpServer() {
        int port = getConfig().getInt("port", 25551);
        String apiKey = getConfig().getString("api-key", "");

        try {
            server = HttpServer.create(new InetSocketAddress(port), 0);
            boolean ranked = registerContexts(server, apiKey);
            server.setExecutor(null); // small endpoints, default executor is plenty
            server.start();
            getLogger().info("API listening on port " + port
                    + " (endpoints: /api/online, /api/stats, /api/events, /api/teams, /api/health, /api/recipes"
                    + (ranked ? ", /api/ranked" : "") + ")");
        } catch (IOException e) {
            getLogger().severe("Could not start API HTTP server on port " + port + ": " + e.getMessage());
        }
    }

    private void scheduleAutosave() {
        if (autosaveTask != null) autosaveTask.cancel();
        long autosaveTicks = Math.max(1L, getConfig().getLong("autosave-interval-minutes", 5)) * 60L * 20L;
        autosaveTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            statsManager.flushSessions();
            statsManager.saveAsync();
        }, autosaveTicks, autosaveTicks);
    }

    @Override
    public void onDisable() {
        if (rankedLookup != null) rankedLookup.stop();
        if (promotion != null) promotion.stop();
        com.relique.onlineapi.dialog.Dialogs.shutdown();
        stopHttpServer();
        if (recipes != null) recipes.stop();
        if (health != null) health.stop();
        if (statsManager != null) {
            statsManager.flushSessions();
            statsManager.save();
        }
    }

    private class OnlineHandler implements HttpHandler {
        private final String apiKey;

        OnlineHandler(String apiKey) {
            this.apiKey = apiKey;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");

            if (apiKey != null && !apiKey.isEmpty()) {
                String provided = exchange.getRequestHeaders().getFirst("X-Api-Key");
                if (provided == null || !provided.equals(apiKey)) {
                    writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
                    return;
                }
            }

            Collection<? extends Player> online = Bukkit.getOnlinePlayers();

            StringBuilder json = new StringBuilder();
            json.append("{\"online\":").append(online.size())
                    .append(",\"max\":").append(Bukkit.getMaxPlayers())
                    .append(",\"players\":[");
            boolean first = true;
            for (Player p : online) {
                if (!first) json.append(",");
                first = false;
                json.append("{\"name\":\"").append(escape(p.getName()))
                        .append("\",\"uuid\":\"").append(p.getUniqueId())
                        .append("\"}");
            }
            json.append("]}");

            writeJson(exchange, 200, json.toString());
        }

        private void writeJson(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private String escape(String s) {
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }
}
