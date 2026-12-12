package com.relique.onlineapi.dialog;

import com.relique.onlineapi.OnlineApiPlugin;
import com.relique.onlineapi.stats.StatsManager;
import com.relique.onlineapi.stats.StatsManager.PlayerStats;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import net.kyori.adventure.title.TitlePart;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The personal "Promotion" title. It is shown to the promoted player only (nothing is broadcast),
 * as a silver "Promotion" title with a glint that sweeps across it, over a subtitle made of the
 * player's own head, their name and "You Reached <Rank>!" in that rank's gradient.
 *
 * Title text is plain: no bold, no all-caps, no small-caps glyphs.
 * Everything runs on the main thread; the animation sends one small title packet per tick to one
 * player for about three seconds, and cancels itself if the player leaves.
 */
public final class PromotionTitle {

    private static final String TITLE_TEXT = "↑ Promotion ↑";

    /** Glint: how wide the bright band is (in characters), and how long one sweep and the rest after it last. */
    private static final double GLINT_WIDTH = 2.6;
    private static final int GLINT_SWEEP_TICKS = 22;
    private static final int GLINT_PAUSE_TICKS = 8;
    private static final double GLINT_STRENGTH = 0.85;

    private static final List<String> DEFAULT_TITLE_GRADIENT = List.of("#CFCFCF", "#E7E7E7", "#CFCFCF");

    /** Rank display name -> gradient. Rookie and Novice are the ones specified; the rest follow the rank bar icons. */
    private static final Map<String, List<String>> DEFAULT_RANKS = new LinkedHashMap<>();
    static {
        DEFAULT_RANKS.put("Rookie", List.of("#969696", "#B8B8B8", "#969696"));
        DEFAULT_RANKS.put("Novice", List.of("#FF621A", "#FF915B", "#FF915B"));
        DEFAULT_RANKS.put("Cadet", List.of("#65AC2C", "#9BD85A", "#65AC2C"));
        DEFAULT_RANKS.put("Specialist", List.of("#29A195", "#65E4D1", "#29A195"));
        DEFAULT_RANKS.put("Ace", List.of("#78A7BB", "#A8D0E6", "#78A7BB"));
        DEFAULT_RANKS.put("Master", List.of("#8B7AA0", "#B7A6CC", "#8B7AA0"));
        DEFAULT_RANKS.put("Grandmaster", List.of("#A33B3F", "#D5656A", "#A33B3F"));
    }

    private final OnlineApiPlugin plugin;
    private final StatsManager stats;
    private final Map<UUID, Anim> running = new HashMap<>(); // main thread only

    private volatile boolean enabled = true;
    private volatile Component[] frames = new Component[0];
    private volatile Map<String, TextColor[]> rankGradients = Map.of();
    /** One sound: a namespaced key such as "entity.player.levelup", plus volume and pitch. A blank key means silent. */
    private record Cue(String key, float volume, float pitch) {
        boolean silent() { return key == null || key.isBlank(); }
    }

    private volatile Cue startCue = new Cue("", 1f, 1f);
    private volatile Cue glintCue = new Cue("", 1f, 1f);
    private int fadeInTicks = 8;
    private int animTicks = 60;
    private int holdTicks = 20;
    private int fadeOutTicks = 20;

    public PromotionTitle(OnlineApiPlugin plugin, StatsManager stats) {
        this.plugin = plugin;
        this.stats = stats;
        reload();
    }

    /** Re-reads the promotion: section of config.yml and rebuilds the glint frames. */
    public void reload() {
        var cfg = plugin.getConfig();
        enabled = cfg.getBoolean("promotion.enabled", true);
        fadeInTicks = clamp(cfg.getInt("promotion.fade-in-ticks", 8), 0, 40);
        animTicks = clamp(cfg.getInt("promotion.animation-ticks", 60), 10, 200);
        holdTicks = clamp(cfg.getInt("promotion.hold-ticks", 20), 0, 200);
        fadeOutTicks = clamp(cfg.getInt("promotion.fade-out-ticks", 20), 0, 100);

        boolean sounds = cfg.getBoolean("promotion.sounds.enabled", true);
        startCue = sounds ? readCue("start", "entity.player.levelup", 0.8, 1.2) : new Cue("", 1f, 1f);
        glintCue = sounds ? readCue("glint", "block.amethyst_block.chime", 0.5, 1.6) : new Cue("", 1f, 1f);

        TextColor[] titleStops = parseStops(cfg.getStringList("promotion.title-gradient"), DEFAULT_TITLE_GRADIENT);
        frames = buildFrames(titleStops);

        Map<String, TextColor[]> ranks = new HashMap<>();
        for (Map.Entry<String, List<String>> e : DEFAULT_RANKS.entrySet()) {
            ranks.put(e.getKey(), parseStops(cfg.getStringList("promotion.ranks." + e.getKey()), e.getValue()));
        }
        rankGradients = ranks;
    }

    private Cue readCue(String name, String defKey, double defVolume, double defPitch) {
        var cfg = plugin.getConfig();
        String base = "promotion.sounds." + name + ".";
        String key = cfg.getString(base + "sound", defKey);
        float volume = (float) Math.max(0.0, Math.min(4.0, cfg.getDouble(base + "volume", defVolume)));
        float pitch = (float) Math.max(0.5, Math.min(2.0, cfg.getDouble(base + "pitch", defPitch)));
        return new Cue(key == null ? "" : key.trim().toLowerCase(java.util.Locale.ROOT), volume, pitch);
    }

    /** Plays a cue to this one player only (never a world sound). */
    private static void play(Player p, Cue cue) {
        if (cue.silent()) return;
        try {
            p.playSound(p.getLocation(), cue.key(), cue.volume(), cue.pitch());
        } catch (Throwable ignored) { /* bad sound key: stay silent rather than break the title */ }
    }

    /** Cancels every running animation. Called on disable. */
    public void stop() {
        for (Anim a : running.values()) a.cancel();
        running.clear();
    }

    /** "Combat Novice" -> "Novice". */
    static String displayName(String rank) {
        return rank != null && rank.startsWith("Combat ") ? rank.substring("Combat ".length()) : rank;
    }

    /** Safe to call from any thread. Does nothing when the player is offline or the title is turned off. */
    public void show(UUID uuid, String name, String toRank) {
        if (!enabled) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null && p.isOnline()) start(p, displayName(toRank));
        });
    }

    /** Test helper for /reliqueapi title: shows the title to this player for any rank name, even if disabled. Main thread. */
    public boolean preview(Player p, String rank) {
        String r = displayName(rank);
        for (String known : rankGradients.keySet()) {
            if (known.equalsIgnoreCase(r)) { start(p, known); return true; }
        }
        return false;
    }

    /** Plays every rank's title one after another (Rookie first), each after the previous one has finished. */
    public int previewAll(Player p) {
        int gap = fadeInTicks + animTicks + holdTicks + fadeOutTicks + 10;
        int i = 0;
        for (String rank : rankGradients.keySet().stream()
                .sorted(java.util.Comparator.comparingInt(r -> {
                    int idx = com.relique.onlineapi.stats.StatsManager.rankIndex("Combat " + r);
                    return r.equals("Rookie") ? 0 : idx;
                })).toList()) {
            final String r = rank;
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) start(p, r); }, (long) i * gap);
            i++;
        }
        return i * gap / 20;
    }

    public java.util.Set<String> rankNames() { return rankGradients.keySet(); }

    // ------------------------------------------------------------------ animation

    private void start(Player p, String rank) {
        Anim old = running.remove(p.getUniqueId());
        if (old != null) old.cancel();

        TextColor[] stops = rankGradients.get(rank);
        if (stops == null) stops = parseStops(List.of(), DEFAULT_TITLE_GRADIENT);

        PlayerStats ps = stats.find(p.getUniqueId());
        Component head = Ui.inlineHead(p.getUniqueId(), p.getName(), ps == null ? null : ps.skinUrl, true);
        Component subtitle = plain()
                .append(Ui.rankIconSp(rank))
                .append(head)
                .append(head == Component.empty() ? Component.empty() : Component.text(" "))
                .append(Component.text(p.getName(), NamedTextColor.WHITE))
                .append(Component.text("  "))
                .append(gradientText("You Reached " + rank + "!", stops, null).build())
                .build();

        Component[] f = frames;
        Component first = f.length == 0 ? Component.text(TITLE_TEXT) : f[f.length - 1]; // last frame = resting (no glint)

        p.sendTitlePart(TitlePart.TIMES, Title.Times.times(ticks(fadeInTicks), ticks(10), Duration.ZERO));
        p.sendTitlePart(TitlePart.SUBTITLE, subtitle);
        p.sendTitlePart(TitlePart.TITLE, first);
        play(p, startCue);

        Anim anim = new Anim(p);
        anim.task = Bukkit.getScheduler().runTaskTimer(plugin, anim, fadeInTicks + 1L, 1L);
        running.put(p.getUniqueId(), anim);
    }

    private final class Anim implements Runnable {
        private final Player player;
        private BukkitTask task;
        private int tick;

        Anim(Player player) { this.player = player; }

        void cancel() {
            if (task != null) task.cancel();
        }

        @Override
        public void run() {
            if (!player.isOnline()) {
                cancel();
                running.remove(player.getUniqueId(), this);
                return;
            }
            Component[] f = frames;
            if (f.length == 0) { finish(null); return; }
            if (tick == 0) {
                // fade-in is over: from here every frame is full brightness, so no fade restarts
                player.sendTitlePart(TitlePart.TIMES, Title.Times.times(Duration.ZERO, ticks(10), Duration.ZERO));
            }
            if (tick >= animTicks) { finish(f[f.length - 1]); return; }
            int loop = Math.max(1, f.length - 1); // last frame is the resting one
            if (tick % loop == 0) play(player, glintCue); // one shimmer sound at the start of each glint sweep
            player.sendTitlePart(TitlePart.TITLE, f[tick % loop]);
            tick++;
        }

        private void finish(Component resting) {
            cancel();
            running.remove(player.getUniqueId(), this);
            player.sendTitlePart(TitlePart.TIMES, Title.Times.times(Duration.ZERO, ticks(holdTicks), ticks(fadeOutTicks)));
            if (resting != null) player.sendTitlePart(TitlePart.TITLE, resting);
        }
    }

    // ------------------------------------------------------------------ text building

    /** One frame per tick of a glint sweep (then a short rest). The LAST frame has no glint and is the resting title. */
    private static Component[] buildFrames(TextColor[] stops) {
        int len = TITLE_TEXT.length();
        int period = GLINT_SWEEP_TICKS + GLINT_PAUSE_TICKS;
        Component[] out = new Component[period + 1];
        for (int t = 0; t < period; t++) {
            double[] glint = null;
            if (t < GLINT_SWEEP_TICKS) {
                double progress = t / (double) (GLINT_SWEEP_TICKS - 1);
                double center = -GLINT_WIDTH + progress * (len - 1 + 2 * GLINT_WIDTH);
                glint = new double[len];
                for (int i = 0; i < len; i++) {
                    double d = Math.abs(i - center) / GLINT_WIDTH;
                    glint[i] = d >= 1.0 ? 0.0 : 0.5 * (1.0 + Math.cos(Math.PI * d)); // smooth falloff
                }
            }
            out[t] = gradientText(TITLE_TEXT, stops, glint).build();
        }
        out[period] = gradientText(TITLE_TEXT, stops, null).build();
        // frames[0..period-1] loop during the animation; frames[period] (== frames[length-1]) is the resting title
        return out;
    }

    private static TextComponent.Builder plain() {
        // Explicitly not bold and not italic, whatever the client's title defaults are.
        return Component.text().decoration(TextDecoration.BOLD, false).decoration(TextDecoration.ITALIC, false);
    }

    /** Text coloured along a gradient, optionally lightened per character by a glint (0..1 each). */
    private static TextComponent.Builder gradientText(String text, TextColor[] stops, double[] glint) {
        TextComponent.Builder b = plain();
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c == ' ') { b.append(Component.text(" ")); continue; }
            double pos = n <= 1 ? 0.0 : i / (double) (n - 1);
            TextColor color = sample(stops, pos);
            if (glint != null && glint[i] > 0.0) {
                color = mix(color, TextColor.color(0xFFFFFF), glint[i] * GLINT_STRENGTH);
            }
            b.append(Component.text(String.valueOf(c), color));
        }
        return b;
    }

    private static TextColor sample(TextColor[] stops, double pos) {
        if (stops.length == 1) return stops[0];
        double scaled = Math.max(0.0, Math.min(1.0, pos)) * (stops.length - 1);
        int i = Math.min((int) scaled, stops.length - 2);
        return mix(stops[i], stops[i + 1], scaled - i);
    }

    private static TextColor mix(TextColor a, TextColor b, double t) {
        int r = (int) Math.round(a.red() + (b.red() - a.red()) * t);
        int g = (int) Math.round(a.green() + (b.green() - a.green()) * t);
        int bl = (int) Math.round(a.blue() + (b.blue() - a.blue()) * t);
        return TextColor.color(r, g, bl);
    }

    private static TextColor[] parseStops(List<String> hex, List<String> fallback) {
        TextColor[] out = convert(hex);
        return out.length >= 2 ? out : convert(fallback);
    }

    private static TextColor[] convert(List<String> hex) {
        java.util.ArrayList<TextColor> list = new java.util.ArrayList<>();
        if (hex != null) {
            for (String h : hex) {
                TextColor c = h == null ? null : TextColor.fromHexString(h.trim());
                if (c != null) list.add(c);
            }
        }
        return list.toArray(new TextColor[0]);
    }

    private static Duration ticks(int t) {
        return Duration.ofMillis(t * 50L);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
