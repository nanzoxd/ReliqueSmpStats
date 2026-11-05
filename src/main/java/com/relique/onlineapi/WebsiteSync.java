package com.relique.onlineapi;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.scheduler.BukkitTask;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pushes the plugin's data OUT to the website's storage (an Upstash Redis REST database), so the
 * website never has to reach into this server. No open port, no firewall, no proxy needed:
 * only an outbound HTTPS connection. Configure under "website-sync:" in config.yml.
 *
 * Data is read from a private loopback copy of the API (127.0.0.1, random port), so the website
 * gets byte-for-byte the same JSON the public API would give, even if the public port is closed.
 */
public class WebsiteSync {

    private static final class Feed {
        final String key;        // key on the website side (also what the website asks for)
        final String path;       // local request
        final int periodSec;     // how often to re-read it
        long lastRead = 0;
        Feed(String key, String path, int periodSec) { this.key = key; this.path = path; this.periodSec = periodSec; }
    }

    private static final String PREFIX = "relique:";

    private final OnlineApiPlugin plugin;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
    private final Map<String, Integer> lastHash = new HashMap<>();
    private final Map<String, Long> lastSent = new HashMap<>();
    private final List<Feed> feeds = new ArrayList<>();
    private BukkitTask task;
    private String restUrl = "", token = "", localApiKey = "";
    private int localPort;
    private Boolean lastOk = null;

    public WebsiteSync(OnlineApiPlugin plugin) { this.plugin = plugin; }

    /** (Re)starts from config. localPort = the private loopback API port. */
    public void start(int localPort, String localApiKey) {
        stop();
        FileConfiguration c = plugin.getConfig();
        if (!c.getBoolean("website-sync.enabled", true)) return;
        String url = c.getString("website-sync.url", "").trim();
        String tok = c.getString("website-sync.token", "").trim();
        if (url.isEmpty() || tok.isEmpty()) {
            plugin.getLogger().info("Website sync is off: put website-sync.url and website-sync.token in config.yml to link the website.");
            return;
        }
        if (!url.matches("(?i)^https?://.*")) url = "https://" + url;
        this.restUrl = url.replaceAll("/+$", "");
        this.token = tok;
        this.localPort = localPort;
        this.localApiKey = localApiKey == null ? "" : localApiKey;
        int every = Math.max(10, c.getInt("website-sync.interval-seconds", 30));

        feeds.clear();
        lastHash.clear();
        lastSent.clear();
        lastOk = null;
        feeds.add(new Feed("api/online", "/api/online", every));
        feeds.add(new Feed("api/stats?sort=elo", "/api/stats?sort=elo", every));
        feeds.add(new Feed("api/events?limit=50", "/api/events?limit=50", every));
        feeds.add(new Feed("api/teams", "/api/teams", every));
        feeds.add(new Feed("api/ranked", "/api/ranked", every));
        feeds.add(new Feed("api/recipes", "/api/recipes", Math.max(every, 60)));
        feeds.add(new Feed("api/health?hours=1&points=240", "/api/health?hours=1&points=240", Math.max(every, 60)));
        feeds.add(new Feed("api/health?hours=6&points=240", "/api/health?hours=6&points=240", 300));
        feeds.add(new Feed("api/health?hours=24&points=240", "/api/health?hours=24&points=240", 300));
        feeds.add(new Feed("api/health?hours=48&points=240", "/api/health?hours=48&points=240", 300));

        long ticks = every * 20L;
        task = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::tick, 100L, ticks);
        plugin.getLogger().info("Website sync on: sending live data to " + restUrl.replaceAll("^https?://", "") + " every " + every + "s");
    }

    public void stop() {
        if (task != null) { task.cancel(); task = null; }
    }

    private void tick() {
        try {
            long now = System.currentTimeMillis();
            List<String> cmds = new ArrayList<>();

            for (Feed f : feeds) {
                if (now - f.lastRead < f.periodSec * 1000L - 1500L) continue;
                f.lastRead = now;
                String body = readLocal(f.path);
                if (body == null) continue;
                add(cmds, f.key, body, now);
            }
            add(cmds, "status", statusJson(), now);
            cmds.add(cmd("SET", PREFIX + "heartbeat", Long.toString(now), "EX", "1800"));

            boolean ok = push(cmds);
            if (lastOk == null || lastOk != ok) {
                if (ok) plugin.getLogger().info("Website sync: connected, data is reaching the website.");
                lastOk = ok;
            }
        } catch (Throwable t) {
            fail("Website sync error: " + t);
        }
    }

    /** Only write a key when its content changed (or every 10 minutes), to save database requests. */
    private void add(List<String> cmds, String key, String body, long now) {
        int h = body.hashCode();
        Integer old = lastHash.get(key);
        Long sent = lastSent.get(key);
        if (old != null && old == h && sent != null && now - sent < 600_000L) return;
        lastHash.put(key, h);
        lastSent.put(key, now);
        cmds.add(cmd("SET", PREFIX + key, body, "EX", "1800"));
    }

    @SuppressWarnings("deprecation")
    private String statusJson() {
        String motd = "";
        try { motd = Bukkit.getMotd(); } catch (Throwable ignored) { }
        motd = motd == null ? "" : motd.replaceAll("§.", "").trim();
        return "{\"online\":true,\"players\":{\"online\":" + Bukkit.getOnlinePlayers().size()
                + ",\"max\":" + Bukkit.getMaxPlayers() + "},\"motd\":" + q(motd) + ",\"icon\":\"\"}";
    }

    private String readLocal(String path) {
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + localPort + path))
                    .timeout(Duration.ofSeconds(10)).GET();
            if (!localApiKey.isEmpty()) rb.header("X-Api-Key", localApiKey);
            HttpResponse<String> r = http.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return r.statusCode() == 200 ? r.body() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Sends commands to Upstash in chunks that stay under its request size limit. */
    private boolean push(List<String> cmds) {
        List<String> batch = new ArrayList<>();
        int size = 0;
        boolean all = true;
        for (String c : cmds) {
            if (!batch.isEmpty() && size + c.length() > 700_000) {
                all &= send(batch);
                batch = new ArrayList<>();
                size = 0;
            }
            batch.add(c);
            size += c.length();
        }
        if (!batch.isEmpty()) all &= send(batch);
        return all;
    }

    private boolean send(List<String> batch) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(restUrl + "/pipeline"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("[" + String.join(",", batch) + "]", StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() / 100 == 2) return true;
            // forget hashes so everything is re-sent next time
            lastHash.clear();
            fail("Website sync: the database answered HTTP " + r.statusCode()
                    + (r.statusCode() == 401 ? " (wrong token)" : "") + " - check website-sync.url / token.");
            return false;
        } catch (Exception e) {
            lastHash.clear();
            fail("Website sync: cannot reach the database (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
            return false;
        }
    }

    private void fail(String msg) {
        if (Boolean.FALSE.equals(lastOk)) return; // already reported
        lastOk = false;
        plugin.getLogger().warning(msg);
    }

    private static String cmd(String... parts) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < parts.length; i++) { if (i > 0) sb.append(','); sb.append(q(parts[i])); }
        return sb.append(']').toString();
    }

    private static String q(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch)); else sb.append(ch);
            }
        }
        return sb.append('"').toString();
    }
}
