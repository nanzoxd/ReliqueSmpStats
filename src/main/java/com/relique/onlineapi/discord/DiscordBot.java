package com.relique.onlineapi.discord;

import com.google.gson.*;
import com.relique.onlineapi.OnlineApiPlugin;
import com.relique.onlineapi.PluginDetector;
import com.relique.onlineapi.dialog.RankedLookup;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** One Discord bot (one token): slash commands answered with Components V2 cards. No extra libraries. */
public class DiscordBot {

    private static final String API = "https://discord.com/api/v10";
    private static final String GATEWAY = "wss://gateway.discord.gg/?v=10&encoding=json";

    private final OnlineApiPlugin plugin;
    private final String token, localBase, apiKey, label;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final Map<String, String> appEmojis = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean loadingEmojis = new java.util.concurrent.atomic.AtomicBoolean();

    /** name:sourceId of the Relique icons; /loademojis copies them into this bot's emoji section. */
    private static final String ICONS = """
            1000108525:1586356891175489660 1000108538:1586356807939399752 1000108536:1586356804391145563
            1000108546:1586356801031381082 1000108545:1586356798070194306 1000108549:1586356794043670600
            1000108548:1586356791154049125 1000108547:1586356788519903344 1000108552:1586356785474834442
            1000108551:1586356782706458634 1000108550:1586356779426648115 1000108553:1586356776700346460
            1000108556:1586356773475065927 1000108555:1586356770056704081 1000108554:1586356766835482675
            1000108560:1586356763685556355 1000108559:1586356761064112239 1000108558:1586356758417252473
            1000108557:1586356755690946590 1000108565:1586356752465530880 1000108564:1586356749328195645
            1000108563:1586356745016574094 1000108562:1586356741925249105 1000108561:1586356739098546319
            1000108567:1586356736091103242 1000108566:1586356733297557576 1000108568:1586356730311344128
            1000108569:1586356727375339720 1000108502:1586356402803179571 1000108503:1586356399531888640
            1000108504:1586356396792741988 1000108505:1586356394054000692 1000108506:1586356390253953095
            1000108507:1586356386995114197 1000108508:1586356384046383115 1000108509:1586356381152444446
            1000108511:1586356377343762493 1000108512:1586356374147825896 1000108510:1586356371090051242
            1000108513:1586356368095313981 1000108514:1586356365256032298 1000108515:1586356362542063727
            1000108516:1586356359627284490 1000108517:1586356356590469130 1000108518:1586356353880825996
            1000108519:1586356351209308251 1000108520:1586356347329445889 1000108521:1586356344095510559
            1000108522:1586356341318881372 1000108583:1586375777333813318 1000108584:1586375773248295044
            """;

    // gateway state, touched only on the "loop" thread
    private WebSocket socket;
    private ScheduledFuture<?> heartbeat;
    private CompletableFuture<?> sending = CompletableFuture.completedFuture(null);
    private Long sequence;
    private boolean acked = true, registered;
    private int generation;
    private volatile boolean stopped;

    public DiscordBot(OnlineApiPlugin plugin, String token, String label, String localBase, String apiKey) {
        this.plugin = plugin;
        this.token = token;
        this.label = label;
        this.localBase = localBase;
        this.apiKey = apiKey;
    }

    public void start() { loop.execute(this::connect); }

    public void stop() {
        stopped = true;
        loop.shutdownNow();
        workers.shutdownNow();
        if (socket != null) socket.abort();
        http.shutdownNow();
    }

    // ---------------------------------------------------------------- gateway

    private void connect() {
        if (stopped) return;
        int gen = ++generation;
        http.newWebSocketBuilder().buildAsync(URI.create(GATEWAY), new WebSocket.Listener() {
            private final StringBuilder buffer = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                buffer.append(data);
                if (last) {
                    String message = buffer.toString();
                    buffer.setLength(0);
                    onLoop(() -> { if (gen == generation) receive(ws, message); });
                }
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                onLoop(() -> {
                    if (gen != generation) return;
                    if (code == 4004) {
                        warn("Discord rejected the token. Check discord.tokens in config.yml.");
                        if (heartbeat != null) heartbeat.cancel(false);
                    } else reconnect();
                });
                return null;
            }

            @Override
            public void onError(WebSocket ws, Throwable error) {
                onLoop(() -> { if (gen == generation) reconnect(); });
            }
        }).whenComplete((ws, error) -> onLoop(() -> {
            if (error != null) { if (gen == generation) reconnect(); }
            else if (gen == generation) socket = ws;
        }));
    }

    private void onLoop(Runnable r) {
        if (!stopped) loop.execute(r);
    }

    private void reconnect() {
        generation++; // ignore anything still arriving from the old socket
        if (heartbeat != null) heartbeat.cancel(false);
        if (socket != null) socket.abort();
        socket = null;
        sequence = null;
        acked = true;
        sending = CompletableFuture.completedFuture(null);
        if (!stopped) loop.schedule(this::connect, 10, TimeUnit.SECONDS);
    }

    private void receive(WebSocket ws, String message) {
        socket = ws;
        JsonObject p = JsonParser.parseString(message).getAsJsonObject();
        if (p.has("s") && !p.get("s").isJsonNull()) sequence = p.get("s").getAsLong();
        switch (p.get("op").getAsInt()) {
            case 10 -> {
                long every = p.getAsJsonObject("d").get("heartbeat_interval").getAsLong();
                heartbeat = loop.scheduleAtFixedRate(this::beat, every / 2, every, TimeUnit.MILLISECONDS);
                JsonObject d = obj("token", token);
                d.addProperty("intents", 0);
                JsonObject props = obj("os", "linux");
                props.addProperty("browser", "relique");
                props.addProperty("device", "relique");
                d.add("properties", props);
                send(2, d);
            }
            case 11 -> acked = true;
            case 1 -> send(1, sequence == null ? JsonNull.INSTANCE : new JsonPrimitive(sequence));
            case 7, 9 -> reconnect();
            case 0 -> {
                String type = p.get("t").getAsString();
                JsonObject d = p.getAsJsonObject("d");
                if (type.equals("READY")) {
                    String appId = d.getAsJsonObject("application").get("id").getAsString();
                    plugin.getLogger().info("Discord " + label + " online as " + d.getAsJsonObject("user").get("username").getAsString());
                    if (!registered) {
                        registered = true;
                        workers.execute(() -> register(appId));
                    }
                } else if (type.equals("INTERACTION_CREATE") && (d.get("type").getAsInt() == 2 || d.get("type").getAsInt() == 3)) {
                    workers.execute(() -> handle(d));
                }
            }
            default -> { }
        }
    }

    private void beat() {
        if (!acked) { reconnect(); return; }
        acked = false;
        send(1, sequence == null ? JsonNull.INSTANCE : new JsonPrimitive(sequence));
    }

    private void send(int op, JsonElement d) {
        WebSocket ws = socket;
        if (ws == null) return;
        JsonObject p = new JsonObject();
        p.addProperty("op", op);
        p.add("d", d);
        String text = p.toString();
        sending = sending.handle((a, b) -> null).thenCompose(x -> ws.sendText(text, true));
    }

    // ---------------------------------------------------------------- REST

    private HttpResponse<String> discord(String method, String path, String body) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(API + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bot " + token)
                .header("Content-Type", "application/json")
                .header("User-Agent", "DiscordBot (https://relique, 1.0)")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> res = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() == 429) {
            double wait = JsonParser.parseString(res.body()).getAsJsonObject().get("retry_after").getAsDouble();
            Thread.sleep((long) (wait * 1000) + 250);
            return discord(method, path, body);
        }
        if (res.statusCode() >= 300) warn(method + " " + path.replaceAll("/(interactions|webhooks)/.*", "/$1") + " -> " + res.statusCode() + " " + res.body());
        return res;
    }

    private void loadAppEmojiNames(String appId) throws Exception {
        HttpResponse<String> res = discord("GET", "/applications/" + appId + "/emojis", null);
        if (res.statusCode() != 200) return;
        for (JsonElement e : JsonParser.parseString(res.body()).getAsJsonObject().getAsJsonArray("items")) {
            JsonObject o = e.getAsJsonObject();
            String name = o.get("name").getAsString();
            boolean animated = o.has("animated") && o.get("animated").getAsBoolean();
            appEmojis.put(name, (animated ? "<a:" : "<:") + name + ":" + o.get("id").getAsString() + ">");
        }
    }

    private void register(String appId) {
        try {
            loadAppEmojiNames(appId);
            String guild = plugin.getConfig().getString("discord.guild-id", "").trim();
            String path = "/applications/" + appId + (guild.isEmpty() ? "" : "/guilds/" + guild) + "/commands";
            String commands = """
                [{"name":"team","description":"Team info and rankings","options":[
                   {"type":1,"name":"info","description":"Show one team","options":[{"type":3,"name":"name","description":"Team name, tag or member","required":true}]},
                   {"type":1,"name":"top","description":"Best teams","options":[{"type":4,"name":"page","description":"Page number","min_value":1}]}]},
                 {"name":"stats","description":"Show a player's stats","options":[{"type":3,"name":"player","description":"Minecraft name","required":true}]},
                 {"name":"server","description":"Minecraft server","options":[
                   {"type":1,"name":"health","description":"TPS, MSPT, RAM and uptime"},
                   {"type":1,"name":"online","description":"Who is online"}]},
                 {"name":"lb","description":"Player leaderboard","options":[{"type":3,"name":"sort","description":"Sort by","choices":[
                   {"name":"Elo","value":"elo"},{"name":"Kills","value":"kills"},{"name":"Playtime","value":"playtime"}]},
                   {"type":4,"name":"page","description":"Page number","min_value":1}]},
                 {"name":"teamlist","description":"All team names","options":[{"type":4,"name":"page","description":"Page number","min_value":1}]},
                 {"name":"loademojis","description":"Upload the icons to this bot","default_member_permissions":"8"}]
                """;
            // remove commands registered by earlier builds
            HttpResponse<String> old = discord("GET", path, null);
            if (old.statusCode() == 200) {
                for (JsonElement e : JsonParser.parseString(old.body()).getAsJsonArray()) {
                    JsonObject c = e.getAsJsonObject();
                    if ((str(c, "name").equals("help") && str(c, "description").equals("List all commands"))
                            || (str(c, "name").equals("leaderboard") && str(c, "description").equals("Top players")))
                        discord("DELETE", path + "/" + str(c, "id"), null);
                }
            }
            // offer "Ranked" as a sort only when a ranked plugin is installed
            if (rankedPlugin() != null) commands = commands.replace("{\"name\":\"Playtime\",\"value\":\"playtime\"}",
                    "{\"name\":\"Playtime\",\"value\":\"playtime\"},{\"name\":\"Ranked\",\"value\":\"ranked\"}");
            for (JsonElement c : JsonParser.parseString(commands).getAsJsonArray()) discord("POST", path, c.toString());
        } catch (Exception e) {
            warn("Could not register commands: " + e);
        }
    }

    private JsonObject local(String path) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(localBase + path)).timeout(Duration.ofSeconds(2));
        if (!apiKey.isEmpty()) req.header("X-Api-Key", apiKey);
        return JsonParser.parseString(http.send(req.build(), HttpResponse.BodyHandlers.ofString()).body()).getAsJsonObject();
    }

    // ---------------------------------------------------------------- commands

    private void handle(JsonObject i) {
        JsonObject data = i.getAsJsonObject("data");
        if (data.has("name") && data.get("name").getAsString().equals("loademojis")) {
            loadEmojis(i);
            return;
        }
        boolean button = i.get("type").getAsInt() == 3;
        int type = 4;
        JsonObject reply;
        try {
            if (button) {
                String id = data.get("custom_id").getAsString();
                String[] parts = id.split(":"); // lb:<sort>[:<page>[:prev|next]]  or  tl:<page>:prev|next
                if (parts[0].equals("lb")) reply = leaderboard(parts[1], parts.length > 2 ? Integer.parseInt(parts[2]) : 0);
                else if (parts[0].equals("tt")) reply = teamTop(Integer.parseInt(parts[1]));
                else if (parts[0].equals("tl")) reply = teamList(Integer.parseInt(parts[1]));
                else return;
                // edit the same message; an error goes only to the person who clicked
                type = (reply.get("flags").getAsInt() & 64) != 0 ? 4 : 7;
            } else reply = answer(data);
        } catch (Exception e) {
            warn("Command failed: " + e);
            reply = fail("Something went wrong. Check the server console.");
        }
        try {
            JsonObject body = new JsonObject();
            body.addProperty("type", type);
            body.add("data", reply);
            discord("POST", "/interactions/" + i.get("id").getAsString() + "/" + i.get("token").getAsString() + "/callback", body.toString());
        } catch (Exception e) {
            warn("Could not reply: " + e);
        }
    }

    private JsonObject answer(JsonObject data) throws Exception {
        String command = data.get("name").getAsString();
        String sub = "";
        Map<String, String> args = new HashMap<>();
        JsonArray options = data.has("options") ? data.getAsJsonArray("options") : new JsonArray();
        if (!options.isEmpty() && options.get(0).getAsJsonObject().get("type").getAsInt() == 1) {
            JsonObject s = options.get(0).getAsJsonObject();
            sub = s.get("name").getAsString();
            options = s.has("options") ? s.getAsJsonArray("options") : new JsonArray();
        }
        for (JsonElement o : options) args.put(o.getAsJsonObject().get("name").getAsString(), o.getAsJsonObject().get("value").getAsString());

        int page = Integer.parseInt(args.getOrDefault("page", "1")) - 1;
        return switch (command) {
            case "stats" -> stats(args.get("player"));
            case "team" -> sub.equals("top") ? teamTop(page) : teamInfo(args.get("name"));
            case "server" -> sub.equals("online") ? online() : health();
            case "lb" -> leaderboard(args.getOrDefault("sort", "elo"), page);
            case "teamlist" -> teamList(page);
            default -> fail("Unknown command.");
        };
    }

    private JsonObject stats(String name) throws Exception {
        for (JsonElement e : local("/api/stats").getAsJsonArray("players")) {
            JsonObject p = e.getAsJsonObject();
            if (!str(p, "name").equalsIgnoreCase(name)) continue;
            return card("stats", md(str(p, "name")), head(str(p, "name"), str(p, "skin")), List.of(
                    "**Rank** " + code(str(p, "rank")) + "  ·  **Elo** " + code(str(p, "elo")),
                    SEP,
                    "### " + emoji("kills") + " Combat\n" + diff("+ Kills    " + str(p, "kills"), "- Deaths   " + str(p, "deaths"), "! K/D      " + str(p, "kd")),
                    SEP,
                    "### " + emoji("playtime") + " Activity\n**Blocks mined** " + code(str(p, "blocks_mined"))
                            + "\n**Playtime** " + code(time(p.get("playtime_seconds").getAsLong()))));
        }
        return fail("No stats for " + md(name) + " yet.");
    }

    private JsonObject teamInfo(String query) throws Exception {
        JsonObject json = local("/api/teams");
        if (!json.has("teams") || (json.has("available") && !json.get("available").getAsBoolean())) return fail("Team data is not available.");
        for (JsonElement e : json.getAsJsonArray("teams")) {
            JsonObject t = e.getAsJsonObject();
            List<String> members = new ArrayList<>();
            boolean isMember = false;
            for (JsonElement m : t.getAsJsonArray("members")) {
                if (!m.isJsonObject() || !m.getAsJsonObject().has("name")) continue;
                String n = str(m.getAsJsonObject(), "name");
                members.add(presence(m.getAsJsonObject()) + " " + md(n));
                isMember |= n.equalsIgnoreCase(query);
            }
            if (!isMember && !str(t, "name").equalsIgnoreCase(query) && !str(t, "tag").equalsIgnoreCase(query)) continue;
            String owner = owner(t);
            return card("team", md(str(t, "name")), head(owner, "-"), List.of(
                    "**Owner** " + emoji("owner") + " " + code(owner) + "\n**Position** " + code("#" + str(t, "position")),
                    SEP,
                    "### " + emoji("trophy") + " Ranking\n**Score** " + code(str(t, "score")) + "  ·  **Level** " + code(str(t, "level"))
                            + "\n**Playtime** " + code(time(t.get("playtime_seconds").getAsLong())),
                    SEP,
                    "### " + emoji("kills") + " Combat\n" + diff("+ Kills    " + str(t, "kills"), "- Deaths   " + str(t, "deaths"), "! K/D      " + str(t, "kd")),
                    SEP,
                    "### " + emoji("player") + " Members " + code(size(t)) + "\n" + (members.isEmpty() ? str(t, "member_count")
                            : members.stream().limit(30).collect(java.util.stream.Collectors.joining("  "))
                                    + (members.size() > 30 ? "  +" + (members.size() - 30) + " more" : ""))));
        }
        return fail("No team found for " + md(query) + ".");
    }

    /** Green plus for a member who is online, red minus for one who is offline. */
    private String presence(JsonObject member) {
        return emoji(member.has("online") && member.get("online").getAsBoolean() ? "joined" : "left");
    }

    /** "members / limit", or only the member count when Teams reports no limit. */
    private static String size(JsonObject team) {
        String limit = str(team, "limit");
        return str(team, "member_count") + (limit.equals("-") || limit.equals("0") ? "" : "/" + limit);
    }

    private static String owner(JsonObject team) {
        for (JsonElement m : team.getAsJsonArray("members")) {
            if (!m.isJsonObject()) continue;
            String rank = str(m.getAsJsonObject(), "rank").toLowerCase(Locale.ROOT);
            if (rank.contains("owner") || rank.contains("leader")) return str(m.getAsJsonObject(), "name");
        }
        return "-";
    }

    /** Head picture: the stored skin if there is one (covers cracked players), else by name. */
    private static String head(String name, String skin) {
        int i = skin.indexOf("/texture/");
        String id = i >= 0 ? skin.substring(i + 9) : name;
        return id.equals("-") ? "" : "https://mc-heads.net/avatar/" + URLEncoder.encode(id, StandardCharsets.UTF_8) + "/128";
    }

    private JsonObject teamTop(int page) throws Exception {
        JsonObject json = local("/api/teams");
        if (!json.has("teams") || (json.has("available") && !json.get("available").getAsBoolean())) return fail("Team data is not available.");
        List<String> blocks = new ArrayList<>();
        String first = "";
        JsonArray teams = json.getAsJsonArray("teams");
        int pages = pageCount(teams.size(), TOP_PAGE_SIZE);
        page = Math.max(0, Math.min(page, pages - 1));
        for (int n = page * TOP_PAGE_SIZE; n < Math.min(teams.size(), (page + 1) * TOP_PAGE_SIZE); n++) {
            JsonObject t = teams.get(n).getAsJsonObject();
            List<String> members = new ArrayList<>();
            for (JsonElement m : t.getAsJsonArray("members")) {
                if (m.isJsonObject() && m.getAsJsonObject().has("name")) members.add(presence(m.getAsJsonObject()) + " " + md(str(m.getAsJsonObject(), "name")));
            }
            String list = members.isEmpty() ? str(t, "member_count")
                    : String.join("  ", members.subList(0, Math.min(5, members.size())))
                    + (members.size() > 5 ? "  +" + (members.size() - 5) + " more" : "");
            if (blocks.isEmpty()) first = head(owner(t), "-");
            else blocks.add(SEP);
            int rank = t.get("position").getAsInt();
            String mark = emoji(rank == 1 ? "first" : rank == 2 ? "second" : rank == 3 ? "third" : "team");
            blocks.add("### " + mark + " | #" + rank + " " + md(str(t, "name"))
                    + "\n**Owner** " + emoji("owner") + " " + code(owner(t)) + "  ·  **Score** " + code(str(t, "score")) + "  ·  **Level** " + code(str(t, "level"))
                    + "\n**Kills** " + str(t, "kills") + "  ·  **Deaths** " + str(t, "deaths") + "  ·  **K/D** " + str(t, "kd")
                    + "\n**Playtime** " + time(t.get("playtime_seconds").getAsLong())
                    + "\n**Members** " + code(size(t)) + "\n" + list);
        }
        JsonObject data = card("trophy", "Top teams", first, blocks.isEmpty() ? List.of("No teams yet.") : blocks);
        addRow(data, pageButtons("tt", page, pages));
        return data;
    }

    private static final int LB_PAGE_SIZE = 20, TEAM_PAGE_SIZE = 15, TOP_PAGE_SIZE = 5;

    private JsonObject teamList(int page) throws Exception {
        JsonObject json = local("/api/teams");
        if (!json.has("teams") || (json.has("available") && !json.get("available").getAsBoolean())) return fail("Team data is not available.");
        JsonArray teams = json.getAsJsonArray("teams");
        int pages = pageCount(teams.size(), TEAM_PAGE_SIZE);
        page = Math.max(0, Math.min(page, pages - 1));
        List<String> rows = new ArrayList<>();
        for (int n = page * TEAM_PAGE_SIZE; n < Math.min(teams.size(), (page + 1) * TEAM_PAGE_SIZE); n++) {
            JsonObject t = teams.get(n).getAsJsonObject();
            rows.add(code("#" + (n + 1)) + "  **" + md(str(t, "name")) + "**  ·  " + str(t, "member_count") + " members");
        }
        JsonObject data = card("team", "Teams · " + teams.size(), rows.isEmpty() ? List.of("No teams yet.") : rows);
        addRow(data, pageButtons("tl", page, pages));
        return data;
    }

    /** The installed ranked plugin, or null when there is none or ranked.enabled is false. */
    private Plugin rankedPlugin() {
        if (plugin.getRankedLookup() == null) return null;
        String name = PluginDetector.rankedPluginName(plugin.getConfig().getString("ranked.plugin-name", "RankedSMPX"));
        return name == null ? null : Bukkit.getPluginManager().getPlugin(name);
    }

    private JsonObject leaderboard(String sort, int page) throws Exception {
        Plugin rankedPlugin = rankedPlugin();
        boolean hasRanked = rankedPlugin != null && rankedPlugin.isEnabled();
        if (sort.equals("ranked") && !hasRanked) sort = "elo"; // old button or choice, plugin since removed
        boolean ranked = sort.equals("ranked");
        List<RankedLookup.Entry> holders = ranked ? plugin.getRankedLookup().all() : List.of();
        JsonArray players = ranked ? new JsonArray()
                : local("/api/stats?sort=" + URLEncoder.encode(sort, StandardCharsets.UTF_8)).getAsJsonArray("players");
        int total = ranked ? holders.size() : players.size();
        int pages = pageCount(total, LB_PAGE_SIZE);
        page = Math.max(0, Math.min(page, pages - 1));
        String[] medals = {"first", "second", "third"};
        List<String> podium = new ArrayList<>();
        List<String> table = new ArrayList<>();
        for (int place = page * LB_PAGE_SIZE; place < Math.min(total, (page + 1) * LB_PAGE_SIZE); place++) {
            if (ranked) {
                RankedLookup.Entry r = holders.get(place);
                if (r.rank() <= 3) podium.add(emoji(medals[r.rank() - 1]) + "  **" + md(r.name()) + "**");
                else table.add(String.format("%-6s%s", "#" + r.rank(), r.name()));
                continue;
            }
            JsonObject p = players.get(place).getAsJsonObject();
            String value = sort.equals("playtime") ? time(p.get("playtime_seconds").getAsLong()) : str(p, sort);
            if (place < 3) podium.add(emoji(medals[place]) + "  **" + md(str(p, "name")) + "**  " + code(value));
            else table.add(String.format("%-6s%-17s%s", "#" + (place + 1), str(p, "name"), value));
        }
        List<String> rows = new ArrayList<>();
        if (!podium.isEmpty()) rows.add(String.join("\n", podium));
        if (!table.isEmpty()) {
            if (!rows.isEmpty()) rows.add(SEP);
            rows.add("```\n" + String.join("\n", table) + "\n```");
        }
        JsonObject data = card("trophy", "Leaderboard · " + (ranked ? "Ranked" : sort.equals("elo") ? "Elo" : sort.equals("kills") ? "Kills" : "Playtime"),
                rows.isEmpty() ? List.of(ranked ? "No ranked players yet." : "No players yet.") : rows);

        JsonArray buttons = new JsonArray();
        List<String[]> tabs = new ArrayList<>(List.of(new String[]{"elo", "Elo"}, new String[]{"kills", "Kills"}, new String[]{"playtime", "Playtime"}));
        if (hasRanked) tabs.add(new String[]{"ranked", "Ranked"});
        for (String[] b : tabs) {
            JsonObject btn = button(b[0].equals(sort) ? 1 : 2, b[1], "lb:" + b[0]);
            btn.add("emoji", buttonEmoji(emoji(b[0].equals("ranked") ? "trophy" : b[0])));
            buttons.add(btn);
        }
        addRow(data, buttons);
        addRow(data, pageButtons("lb:" + sort, page, pages));
        return data;
    }

    private static int pageCount(int items, int size) { return Math.max(1, (items + size - 1) / size); }

    /** Previous, "Page x/y", Next. The suffix keeps every custom_id in a message unique, as Discord requires. */
    private JsonArray pageButtons(String prefix, int page, int pages) {
        JsonObject previous = button(2, "Previous", prefix + ":" + (page - 1) + ":prev");
        previous.add("emoji", buttonEmoji(emoji("previous")));
        previous.addProperty("disabled", page <= 0);
        JsonObject current = button(2, "Page " + (page + 1) + "/" + pages, "page");
        current.addProperty("disabled", true);
        JsonObject next = button(2, "Next", prefix + ":" + (page + 1) + ":next");
        next.add("emoji", buttonEmoji(emoji("next")));
        next.addProperty("disabled", page >= pages - 1);
        JsonArray buttons = new JsonArray();
        buttons.add(previous);
        buttons.add(current);
        buttons.add(next);
        return buttons;
    }

    private static JsonObject button(int style, String label, String id) {
        JsonObject btn = new JsonObject();
        btn.addProperty("type", 2);
        btn.addProperty("style", style);
        btn.addProperty("label", label);
        btn.addProperty("custom_id", id);
        return btn;
    }

    /** Puts a row of buttons at the bottom of a card. */
    private static void addRow(JsonObject data, JsonArray buttons) {
        JsonObject actions = new JsonObject();
        actions.addProperty("type", 1);
        actions.add("components", buttons);
        data.getAsJsonArray("components").get(0).getAsJsonObject().getAsJsonArray("components").add(actions);
    }

    private static JsonObject buttonEmoji(String value) {
        if (!value.startsWith("<")) return obj("name", value);
        String[] parts = value.substring(1, value.length() - 1).split(":");
        JsonObject o = obj("name", parts[1]);
        o.addProperty("id", parts[2]);
        o.addProperty("animated", parts[0].equals("a"));
        return o;
    }

    /** Copies every icon this bot does not have yet into its application emoji section. */
    private void loadEmojis(JsonObject i) {
        try {
            String appId = i.get("application_id").getAsString();
            String token = i.get("token").getAsString();
            discord("POST", "/interactions/" + i.get("id").getAsString() + "/" + token + "/callback",
                    "{\"type\":5,\"data\":{\"flags\":64}}");
            String result;
            if (!loadingEmojis.compareAndSet(false, true)) result = "Already loading, please wait.";
            else try {
                loadAppEmojiNames(appId);
                int added = 0, had = 0, failed = 0;
                for (String pair : ICONS.trim().split("\\s+")) {
                    String[] icon = pair.split(":");
                    if (appEmojis.containsKey(icon[0])) { had++; continue; }
                    HttpResponse<byte[]> image = http.send(HttpRequest.newBuilder(URI.create("https://cdn.discordapp.com/emojis/" + icon[1] + ".png"))
                            .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofByteArray());
                    if (image.statusCode() != 200) { failed++; continue; }
                    JsonObject upload = obj("name", icon[0]);
                    upload.addProperty("image", "data:image/png;base64," + Base64.getEncoder().encodeToString(image.body()));
                    if (discord("POST", "/applications/" + appId + "/emojis", upload.toString()).statusCode() < 300) added++;
                    else failed++;
                }
                loadAppEmojiNames(appId);
                result = "Added: " + added + "\nAlready there: " + had + "\nFailed: " + failed;
            } finally {
                loadingEmojis.set(false);
            }
            JsonObject done = card("done", "Emojis", List.of(result));
            discord("PATCH", "/webhooks/" + appId + "/" + token + "/messages/@original", done.toString());
        } catch (Exception e) {
            warn("Loading emojis failed: " + e);
        }
    }

    private JsonObject health() throws Exception {
        JsonObject json = local("/api/health?hours=1");
        if (!json.has("current") || json.get("current").isJsonNull()) return fail("No health data yet.");
        JsonObject c = json.getAsJsonObject("current");
        return card("health", "Server health", List.of(
                "### " + emoji("health") + " Performance\n**TPS** " + code(str(c, "tps")) + "\n**MSPT** " + code(str(c, "mspt") + " ms")
                        + "\n**CPU** " + code(str(c, "cpu_process") + "%") + "\n**RAM** " + code(str(c, "ram_used_mb") + " / " + str(c, "ram_max_mb") + " MB"),
                SEP,
                "### " + emoji("world") + " World\n**Players** " + code(str(c, "online") + " / " + str(c, "max_players"))
                        + "\n**Chunks** " + code(str(c, "chunks")) + "\n**Entities** " + code(str(c, "entities")),
                SEP,
                "**Uptime** " + code(time(json.getAsJsonObject("server").get("uptime_seconds").getAsLong()))));
    }

    private JsonObject online() throws Exception {
        JsonObject json = local("/api/online");
        List<String> names = new ArrayList<>();
        for (JsonElement p : json.getAsJsonArray("players")) names.add(emoji("joined") + " " + md(str(p.getAsJsonObject(), "name")));
        return card("online", "Online · " + str(json, "online") + " / " + str(json, "max"),
                List.of(names.isEmpty() ? "Nobody is online." : String.join("\n", names.subList(0, Math.min(60, names.size())))
                        + (names.size() > 60 ? "\n+" + (names.size() - 60) + " more" : "")));
    }

    // ---------------------------------------------------------------- layout

    /** config value: unicode, "<:name:id>", or "app:name" (this bot's own application emoji). */
    private String emoji(String key) {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("discord.emojis");
        String value = s == null ? "" : s.getString(key, "");
        if (value.isEmpty()) value = "app:1000108" + switch (key) {
            case "stats" -> "503";
            case "team" -> "546";
            case "health" -> "557";
            case "online", "player" -> "516";
            case "owner" -> "552";
            case "trophy" -> "553";
            case "error" -> "522";
            case "done" -> "521";
            case "elo" -> "520";
            case "kills" -> "565";
            case "playtime" -> "509";
            case "first" -> "554";
            case "second" -> "555";
            case "joined" -> "511";
            case "left" -> "512";
            case "world" -> "551";
            case "next" -> "583";
            case "previous" -> "584";
            default -> "556";
        };
        if (!value.startsWith("app:")) return value;
        String found = appEmojis.get(value.substring(4));
        if (found != null) return found;
        return switch (key) {
            case "stats" -> "🌸";
            case "team" -> "🛡️";
            case "health" -> "🩺";
            case "online" -> "🌐";
            case "player" -> "👤";
            case "owner" -> "👑";
            case "trophy" -> "🏆";
            case "error" -> "❌";
            case "done" -> "✅";
            case "elo" -> "🏅";
            case "kills" -> "⚔️";
            case "playtime" -> "🕒";
            case "first" -> "🥇";
            case "second" -> "🥈";
            case "joined" -> "🟢";
            case "left" -> "🔴";
            case "world" -> "🌍";
            case "next" -> "▶️";
            case "previous" -> "◀️";
            default -> "🥉";
        };
    }

    private JsonObject card(String icon, String title, List<String> rows) {
        return card(icon, title, "", rows);
    }

    private JsonObject card(String icon, String title, String thumbnail, List<String> rows) {
        JsonArray parts = new JsonArray();
        JsonObject heading = text("## " + emoji(icon) + " | " + title);
        if (thumbnail.isEmpty()) parts.add(heading);
        else {
            JsonObject media = obj("url", thumbnail);
            JsonObject accessory = new JsonObject();
            accessory.addProperty("type", 11);
            accessory.add("media", media);
            JsonArray texts = new JsonArray();
            texts.add(heading);
            JsonObject section = new JsonObject();
            section.addProperty("type", 9);
            section.add("components", texts);
            section.add("accessory", accessory);
            parts.add(section);
        }
        JsonObject separator = new JsonObject();
        separator.addProperty("type", 14);
        parts.add(separator);
        // rows are stacked into one block until a SEP, which draws a divider
        List<String> block = new ArrayList<>();
        for (String r : rows) {
            if (!r.equals(SEP)) { block.add(r); continue; }
            parts.add(text(String.join("\n", block)));
            parts.add(separator.deepCopy());
            block.clear();
        }
        if (!block.isEmpty()) parts.add(text(String.join("\n", block)));
        String foot = plugin.getConfig().getString("discord.footer", "Relique");
        if (!foot.isBlank()) parts.add(text("-# " + foot));

        JsonObject box = new JsonObject();
        box.addProperty("type", 17);
        box.add("components", parts);

        JsonArray components = new JsonArray();
        components.add(box);
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray());
        JsonObject data = new JsonObject();
        data.addProperty("flags", 32768); // Components V2
        data.add("components", components);
        data.add("allowed_mentions", mentions);
        return data;
    }

    private JsonObject fail(String message) {
        JsonObject data = card("error", "Not possible", List.of("" + message));
        data.addProperty("flags", 32768 | 64); // only the sender sees it
        return data;
    }

    private static JsonObject text(String content) {
        JsonObject o = new JsonObject();
        o.addProperty("type", 10);
        o.addProperty("content", content.length() > 3900 ? content.substring(0, 3900) : content);
        return o;
    }

    private static final String SEP = "---";

    private static String code(String value) { return "`" + value.replace("`", "") + "`"; }

    private static String diff(String... lines) { return "```diff\n" + String.join("\n", lines) + "\n```"; }

    private static String md(String s) { return s.replaceAll("([\\\\*_`~|>\\[\\]])", "\\\\$1"); }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "-";
    }

    private static String time(long seconds) {
        long d = seconds / 86400, h = seconds % 86400 / 3600, m = seconds % 3600 / 60;
        return (d > 0 ? d + "d " : "") + h + "h " + m + "m";
    }

    private static JsonObject obj(String key, String value) {
        JsonObject o = new JsonObject();
        o.addProperty(key, value);
        return o;
    }

    private void warn(String message) { plugin.getLogger().warning("Discord " + label + ": " + message); }
}
