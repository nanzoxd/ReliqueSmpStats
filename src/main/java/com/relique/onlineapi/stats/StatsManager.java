package com.relique.onlineapi.stats;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Tracks per-player Elo, kills, deaths, playtime and blocks mined, and
 * persists them to stats.yml so they survive restarts.
 */
public class StatsManager {

    /**
     * Static Elo tiers, lowest first. These cover everyone up through
     * "Combat Master". "Combat Grandmaster" is NOT on this list — it's not
     * a fixed Elo threshold, it's reserved for only the top players (see
     * grandmasterSlots), so it can't be reached just by grinding Elo up.
     */
    private static final Object[][] TIERS = {
            {700.0,  "Rookie"},
            {950.0,  "Combat Novice"},
            {1200.0, "Combat Cadet"},
            {1450.0, "Combat Specialist"},
            {1700.0, "Combat Ace"},
            {1950.0, "Combat Master"},
    };
    private static final double MASTER_THRESHOLD = 1950.0;
    private static final String GRANDMASTER = "Combat Grandmaster";

    /** Elo tier by number alone, ignoring the Grandmaster leaderboard slots. */
    public static String tierForElo(double elo) {
        String tier = (String) TIERS[0][1];
        for (Object[] t : TIERS) {
            double threshold = (double) t[0];
            if (elo >= threshold) {
                tier = (String) t[1];
            } else {
                break;
            }
        }
        return tier;
    }

    /** Order of the rank ladder, lowest first. Used to tell a promotion from a demotion. */
    private static final String[] LADDER = {
            "Rookie", "Combat Novice", "Combat Cadet", "Combat Specialist",
            "Combat Ace", "Combat Master", "Combat Grandmaster"};

    /** Position of a rank name on the ladder (0 = Rookie), or -1 if unknown. */
    public static int rankIndex(String rank) {
        for (int i = 0; i < LADDER.length; i++) {
            if (LADDER[i].equals(rank)) return i;
        }
        return -1;
    }

    /** What the leaderboard can be sorted by. */
    public enum Category {
        ELO("Elo"), PLAYTIME("Playtime"), KILLS("Kills"), BLOCKS("Blocks Mined");

        public final String label;
        Category(String label) { this.label = label; }
    }

    /** Called (on whatever thread changed the Elo) when an online player climbs to a higher rank. */
    @FunctionalInterface
    public interface PromotionListener {
        void onPromotion(UUID uuid, String name, String fromRank, String toRank);
    }

    private volatile PromotionListener promotionListener;

    public void setPromotionListener(PromotionListener l) { this.promotionListener = l; }

    private void firePromotion(PlayerStats s, String from, String to) {
        PromotionListener l = promotionListener;
        if (l == null || from == null || to == null) return;
        if (rankIndex(to) > rankIndex(from) && rankIndex(from) >= 0) {
            try {
                l.onPromotion(s.uuid, s.name, from, to);
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Promotion listener failed", t);
            }
        }
    }

    /** One PvP fight from a player's point of view. Newest first, capped at MAX_FIGHTS. */
    public static class Fight {
        public long time;        // epoch millis
        public String opponent;
        public boolean win;
        public int eloChange;    // 0 when the same-pair cooldown blocked the Elo change
        public int opponentElo = -1; // opponent's Elo right after the fight, -1 if unknown (older saves)
    }

    private static final int MAX_FIGHTS = 10;

    /** One entry in the server-wide "recent events" feed (kills and deaths). */
    public static class Event {
        public long time;
        public String type;        // "pvp" (killed by a player) or "env" (any other death)
        public String victim;
        public UUID victimUuid;
        public String killer;      // null for env deaths
        public UUID killerUuid;    // null for env deaths
        public String cause;       // e.g. "smashed", "fell from a high place"
        public int killerElo;      // Elo the killer gained (0 if none)
        public int victimElo;      // Elo the victim lost (negative, 0 if none)
    }

    private static final int MAX_EVENTS = 100;
    private final List<Event> events = new ArrayList<>();

    public static class PlayerStats {
        public UUID uuid;
        public String name;
        public double elo;
        public int kills;
        public int deaths;
        public int blocksMined;
        public int pvpMatches;          // Elo-eligible kills/deaths this player has been part of
        public long playtimeSeconds;
        public long playtimeHoursPaid;  // whole hours of playtime already converted to Elo
        public long sessionStart;       // epoch millis this session began, 0 if offline
        public long firstJoined;        // epoch millis the server first saw this player, 0 if unknown
        public String skinUrl;          // skin texture URL as the server sees it (works with skin plugins), may be null
        public double peakElo;          // highest Elo ever reached
        public int pvpDeaths;           // deaths caused by another player (the L in W/L)
        public int winStreak;           // current PvP win streak
        public int bestWinStreak;       // highest PvP win streak ever
        public long lastSeen;           // epoch millis of last quit, 0 if unknown
        public boolean premium;         // had the premium permission last time we saw them online
        public String tierPlatform;     // e.g. MCTiers, null if not set
        public String tierBest;         // e.g. HT3
        public String tierMode;         // e.g. Sword
        public String tierRank;         // e.g. #12, may be null
        public final List<Fight> fights = new ArrayList<>();

        public double kd() {
            return deaths == 0 ? kills : (double) kills / deaths;
        }

        /** Saved playtime plus the session that is still open, in seconds. */
        public long livePlaytime(long now) {
            return playtimeSeconds + (sessionStart == 0 ? 0 : Math.max(0, now - sessionStart) / 1000L);
        }
    }

    public static class KillResult {
        public boolean applied;
        public double killerEloBefore, killerEloAfter;
        public double victimEloBefore, victimEloAfter;
        public String killerRankBefore, killerRankAfter, victimRankAfter;
        public boolean naked;      // victim had no armor at all, so no Elo moved
        public int kGain() { return (int) Math.round(killerEloAfter - killerEloBefore); }
        public int vChange() { return (int) Math.round(victimEloAfter - victimEloBefore); }
    }

    private final JavaPlugin plugin;
    private final File file;
    private final Map<UUID, PlayerStats> stats = new HashMap<>();

    // Anti-farm: last time (millis) this killer/victim pair produced an Elo change, keyed by
    // the two UUIDs in a fixed order so it doesn't matter who killed whom.
    private final Map<String, Long> recentPairCredit = new HashMap<>();

    /** Multiplies every Elo GAIN (kills and playtime). 1.0 = normal. Set by EventCore's Elo Buff event. Never touches losses. */
    private volatile double eloGainMultiplier = 1.0;

    public double getEloGainMultiplier() { return eloGainMultiplier; }
    public void setEloGainMultiplier(double m) { this.eloGainMultiplier = Math.max(0.0, m); }

    // Volatile + non-final so /reliqueapi reload can change them without a restart.
    private volatile double startingElo;
    private volatile double floorElo;
    private volatile double eloMin;   // Elo moved by a kill against a much weaker opponent (base)
    private volatile double eloMax;   // Elo moved by a kill against a much stronger opponent (high)
    private volatile long pairCooldownMillis;
    private volatile int grandmasterSlots;
    private volatile double playtimeEloPerHour;

    public StatsManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "stats.yml");
        reloadSettings();
        load();
    }

    /** Re-reads the elo.* section of config.yml. Stored stats are left untouched. */
    public final void reloadSettings() {
        // New players start at the base of the ladder.
        this.startingElo = plugin.getConfig().getDouble("elo.starting", 950);
        this.floorElo = plugin.getConfig().getDouble("elo.floor", 700);
        double cfgMin = plugin.getConfig().getDouble("elo.min-change", 10);
        double cfgMax = plugin.getConfig().getDouble("elo.max-change", 40);
        this.eloMin = Math.max(1, Math.min(cfgMin, cfgMax));
        this.eloMax = Math.max(cfgMin, cfgMax);
        this.pairCooldownMillis = plugin.getConfig().getLong("elo.same-pair-cooldown-seconds", 60) * 1000L;
        this.grandmasterSlots = plugin.getConfig().getInt("elo.grandmaster-slots", 2);
        this.playtimeEloPerHour = plugin.getConfig().getDouble("elo.playtime-reward-per-hour", 5);
    }

    public synchronized PlayerStats get(UUID uuid, String name) {
        PlayerStats s = stats.get(uuid);
        if (s == null) {
            s = new PlayerStats();
            s.uuid = uuid;
            s.name = name;
            s.elo = startingElo;
            s.peakElo = startingElo;
            s.firstJoined = System.currentTimeMillis();
            stats.put(uuid, s);
        } else if (name != null) {
            s.name = name; // keep the display name fresh across name changes
        }
        return s;
    }

    /** Looks a player up without creating a new entry. Returns null if we've never seen them. */
    public synchronized PlayerStats find(UUID uuid) {
        return stats.get(uuid);
    }

    /** Remembers the skin texture URL the server applied to this player (e.g. via SkinsRestorer). */
    public synchronized void setSkin(UUID uuid, String name, String url) {
        get(uuid, name).skinUrl = url;
    }

    public synchronized void onJoin(UUID uuid, String name) {
        get(uuid, name).sessionStart = System.currentTimeMillis();
    }

    public synchronized void onQuit(UUID uuid) {
        PlayerStats s = stats.get(uuid);
        if (s == null || s.sessionStart == 0) return;
        s.playtimeSeconds += (System.currentTimeMillis() - s.sessionStart) / 1000L;
        s.sessionStart = 0;
        s.lastSeen = System.currentTimeMillis();
        payPlaytimeElo(s, null); // player is leaving, no point messaging them
    }

    /** Rolls currently-open sessions into playtimeSeconds without ending them. Call this on autosave. */
    public synchronized void flushSessions() {
        long now = System.currentTimeMillis();
        for (PlayerStats s : stats.values()) {
            if (s.sessionStart != 0) {
                s.playtimeSeconds += (now - s.sessionStart) / 1000L;
                s.sessionStart = now;
                payPlaytimeElo(s, Bukkit.getPlayer(s.uuid));
            }
        }
    }

    /**
     * Converts newly-completed whole hours of playtime into Elo. A player who has
     * banked, say, 3 new whole hours since the last payout gets 3x the per-hour
     * reward in one go. Safe to call often — it only ever pays for hours not yet paid.
     */
    private void payPlaytimeElo(PlayerStats s, Player online) {
        if (playtimeEloPerHour <= 0) return;
        long wholeHoursNow = s.playtimeSeconds / 3600;
        if (wholeHoursNow <= s.playtimeHoursPaid) return;
        long newHours = wholeHoursNow - s.playtimeHoursPaid;
        double gain = newHours * playtimeEloPerHour * eloGainMultiplier;
        String rankBefore = online != null ? rankOf(s) : null;
        s.elo += gain;
        if (s.elo > s.peakElo) s.peakElo = s.elo;
        s.playtimeHoursPaid = wholeHoursNow;
        if (online != null) {
            String rankNow = rankOf(s);
            online.sendMessage("§b+" + Math.round(gain) + " Elo §7for " + newHours
                    + (newHours == 1 ? " hour" : " hours") + " played §7(now §f"
                    + Math.round(s.elo) + " Elo §7— §e" + rankNow + "§7)");
            firePromotion(s, rankBefore, rankNow);
        }
    }

    /** Drops expired anti-farm entries so the map cannot grow forever on a busy server. */
    private void pruneCredits(long now) {
        if (recentPairCredit.size() < 128) return;
        long ttl = Math.max(pairCooldownMillis, 1000L);
        recentPairCredit.values().removeIf(t -> now - t >= ttl);
    }

    private void addFight(PlayerStats s, String opponent, boolean win, int eloChange, int opponentElo) {
        Fight f = new Fight();
        f.time = System.currentTimeMillis();
        f.opponent = opponent;
        f.win = win;
        f.eloChange = eloChange;
        f.opponentElo = opponentElo;
        s.fights.add(0, f);
        while (s.fights.size() > MAX_FIGHTS) s.fights.remove(s.fights.size() - 1);
    }

    private void addEvent(String type, String victim, UUID victimUuid, String killer, UUID killerUuid,
                          String cause, int killerElo, int victimElo) {
        Event ev = new Event();
        ev.time = System.currentTimeMillis();
        ev.type = type;
        ev.victim = victim;
        ev.victimUuid = victimUuid;
        ev.killer = killer;
        ev.killerUuid = killerUuid;
        ev.cause = cause == null ? "" : cause.replace(';', ',');
        ev.killerElo = killerElo;
        ev.victimElo = victimElo;
        events.add(0, ev);
        while (events.size() > MAX_EVENTS) events.remove(events.size() - 1);
    }

    /** Newest-first copy of the recent events feed. */
    public synchronized List<Event> recentEvents(int limit) {
        int n = Math.min(Math.max(limit, 0), events.size());
        return new ArrayList<>(events.subList(0, n));
    }

    public synchronized void recordEnvironmentalDeath(UUID victim, String victimName, String cause) {
        // Counts toward deaths/K-D, but never touches Elo — Elo is PvP-only (plus playtime rewards).
        PlayerStats v = get(victim, victimName);
        v.deaths++;
        addEvent("env", v.name, victim, null, null, cause, 0, 0);
    }

    public synchronized void recordEnvironmentalDeath(UUID victim, String victimName) {
        recordEnvironmentalDeath(victim, victimName, "died");
    }

    public synchronized void recordBlockMined(UUID uuid, String name) {
        get(uuid, name).blocksMined++;
    }

    /** Records a PvP kill and applies a competitive Elo update between the two players. */
    public synchronized KillResult recordKill(UUID killerUuid, String killerName, UUID victimUuid, String victimName) {
        return recordKill(killerUuid, killerName, victimUuid, victimName, "killed");
    }

    public synchronized KillResult recordKill(UUID killerUuid, String killerName, UUID victimUuid, String victimName,
                                              String cause) {
        return recordKill(killerUuid, killerName, victimUuid, victimName, cause, true);
    }

    /** victimHadArmor = false means the victim had no armor piece (worn or carried): kill counts, Elo doesn't move. */
    public synchronized KillResult recordKill(UUID killerUuid, String killerName, UUID victimUuid, String victimName,
                                              String cause, boolean victimHadArmor) {
        PlayerStats killer = get(killerUuid, killerName);
        PlayerStats victim = get(victimUuid, victimName);

        killer.kills++;
        victim.deaths++;
        victim.pvpDeaths++;

        KillResult result = new KillResult();
        result.killerEloBefore = killer.elo;
        result.victimEloBefore = victim.elo;
        result.killerRankBefore = rankOf(killer);

        String pairKey = killerUuid.compareTo(victimUuid) < 0
                ? killerUuid + ":" + victimUuid
                : victimUuid + ":" + killerUuid;
        long now = System.currentTimeMillis();
        Long last = recentPairCredit.get(pairKey);
        boolean eloEligible = victimHadArmor && ((last == null) || (now - last >= pairCooldownMillis));
        result.naked = !victimHadArmor;

        if (eloEligible) {
            recentPairCredit.put(pairKey, now);
            pruneCredits(now);

            double expectedKiller = 1.0 / (1.0 + Math.pow(10, (victim.elo - killer.elo) / 400.0));
            double expectedVictim = 1.0 - expectedKiller;

            // Every kill moves between eloMin (10) and eloMax (40) Elo, scaled by how
            // unlikely the result was: beating a much stronger player pays ~40, beating a
            // much weaker one still pays at least 10. Losing to a weaker player costs ~40,
            // losing to a stronger one costs ~10. Never zero, at any rank.
            double span = eloMax - eloMin;
            double gain = eloMin + span * (1.0 - expectedKiller);
            double loss = eloMin + span * expectedVictim;
            killer.elo += gain * eloGainMultiplier;
            victim.elo -= loss;
            // Elo can never drop below the base floor — 700 is rock bottom, not a punishment pit.
            if (victim.elo < floorElo) victim.elo = floorElo;

            killer.pvpMatches++;
            victim.pvpMatches++;
        }

        result.applied = eloEligible;
        result.killerEloAfter = killer.elo;
        result.victimEloAfter = victim.elo;
        result.killerRankAfter = rankOf(killer);
        result.victimRankAfter = rankOf(victim);
        if (eloEligible) firePromotion(killer, result.killerRankBefore, result.killerRankAfter);
        if (killer.elo > killer.peakElo) killer.peakElo = killer.elo;
        killer.winStreak++;
        if (killer.winStreak > killer.bestWinStreak) killer.bestWinStreak = killer.winStreak;
        victim.winStreak = 0;
        addFight(killer, victim.name, true, result.kGain(), (int) Math.round(victim.elo));
        addFight(victim, killer.name, false, result.vChange(), (int) Math.round(killer.elo));
        addEvent("pvp", victim.name, victimUuid, killer.name, killerUuid, cause, result.kGain(), result.vChange());
        return result;
    }

    /**
     * The players currently holding "Combat Grandmaster" — the top
     * `grandmaster-slots` (default 2) players who are also above the
     * Combat Master Elo threshold. Everyone else, no matter how high their
     * Elo, is capped at "Combat Master" until one of these seats opens up.
     */
    public synchronized List<PlayerStats> currentGrandmasters() {
        List<PlayerStats> eligible = new ArrayList<>();
        for (PlayerStats s : stats.values()) {
            if (s.pvpMatches > 0 && s.elo >= MASTER_THRESHOLD) eligible.add(s);
        }
        eligible.sort(Comparator.comparingDouble((PlayerStats s) -> s.elo).reversed());
        if (eligible.size() > grandmasterSlots) {
            return eligible.subList(0, grandmasterSlots);
        }
        return eligible;
    }

    /** Full rank for one player, accounting for the Grandmaster leaderboard slots. */
    public synchronized String rankOf(PlayerStats s) {
        String base = tierForElo(s.elo);
        if (base.equals("Combat Master") && currentGrandmasters().contains(s)) {
            return GRANDMASTER;
        }
        return base;
    }

    /**
     * Wipes every player's stats and the events feed, then saves. Online players keep being tracked.
     * A full backup is written first so /stats revert can bring everything back.
     */
    public synchronized boolean resetAll() {
        if (backup("all") == null) return false; // no backup, no reset

        Map<UUID, String> skins = new HashMap<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerStats old = stats.get(p.getUniqueId());
            if (old != null && old.skinUrl != null) skins.put(p.getUniqueId(), old.skinUrl);
        }
        stats.clear();
        events.clear();
        recentPairCredit.clear();
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerStats s = get(p.getUniqueId(), p.getName());
            s.sessionStart = System.currentTimeMillis();
            s.skinUrl = skins.get(p.getUniqueId());
        }
        save();
        return true;
    }

    /**
     * Resets one player back to a fresh start. Returns false if no player has that name,
     * or if the backup could not be written (nothing is reset in that case).
     * A backup is written first so /stats revert can restore that player.
     */
    public synchronized boolean resetPlayer(String name) {
        PlayerStats target = findByName(name);
        if (target == null) return false;
        if (backup("player-" + sanitize(target.name)) == null) return false;
        target.elo = startingElo;
        target.kills = 0;
        target.deaths = 0;
        target.blocksMined = 0;
        target.pvpMatches = 0;
        target.peakElo = startingElo;
        target.pvpDeaths = 0;
        target.winStreak = 0;
        target.bestWinStreak = 0;
        target.playtimeSeconds = 0;
        target.playtimeHoursPaid = 0;
        target.fights.clear();
        if (target.sessionStart != 0) target.sessionStart = System.currentTimeMillis();
        final String n = target.name;
        events.removeIf(ev -> n.equalsIgnoreCase(ev.victim) || (ev.killer != null && n.equalsIgnoreCase(ev.killer)));
        save();
        return true;
    }

    public synchronized boolean hasPlayer(String name) {
        return findByName(name) != null;
    }

    public synchronized PlayerStats findByName(String name) {
        for (PlayerStats s : stats.values()) {
            if (s.name != null && s.name.equalsIgnoreCase(name)) return s;
        }
        return null;
    }

    // ------------------------------------------------------------------ backups

    /** One saved snapshot of stats.yml, taken automatically right before a reset (or a revert). */
    public static class BackupInfo {
        public File file;
        public long time;      // epoch millis
        public String scope;   // "all", "pre-revert", or "player-<name>"

        /** Human-readable description for chat. */
        public String describe() {
            String when = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date(time));
            String what;
            if (scope.startsWith("player-")) what = "reset of " + scope.substring(7);
            else if (scope.equals("pre-revert")) what = "state before a revert";
            else what = "reset of ALL players";
            return when + " - " + what;
        }

        boolean isPlayerScope() { return scope.startsWith("player-"); }
        String playerName() { return scope.substring(7); }
    }

    private File backupDir() {
        return new File(plugin.getDataFolder(), "backups");
    }

    private static String sanitize(String name) {
        return name == null ? "unknown" : name.replaceAll("[^A-Za-z0-9_]", "_");
    }

    /**
     * Saves the current stats and copies stats.yml into plugins/ReliqueOnlineAPI/backups/
     * as "<millis>__<tag>.yml". Returns the copy, or null if it could not be written.
     * Backups are never deleted by the plugin.
     */
    public synchronized File backup(String tag) {
        flushSessions();   // include playtime from currently open sessions
        save();
        try {
            File dir = backupDir();
            if (!dir.exists() && !dir.mkdirs()) {
                plugin.getLogger().severe("Could not create backups folder " + dir);
                return null;
            }
            long now = System.currentTimeMillis();
            File dest = new File(dir, now + "__" + tag + ".yml");
            // Never overwrite an existing backup, even if two are taken in the same millisecond.
            while (dest.exists()) { now++; dest = new File(dir, now + "__" + tag + ".yml"); }
            if (file.exists()) {
                Files.copy(file.toPath(), dest.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
            } else {
                dest.createNewFile();
            }
            plugin.getLogger().info("Stats backup written: backups/" + dest.getName());
            return dest;
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not write stats backup", e);
            return null;
        }
    }

    /** All backups, newest first. */
    public synchronized List<BackupInfo> listBackups() {
        List<BackupInfo> out = new ArrayList<>();
        File[] files = backupDir().listFiles((d, n) -> n.endsWith(".yml") && n.contains("__"));
        if (files == null) return out;
        for (File f : files) {
            String n = f.getName();
            String base = n.substring(0, n.length() - 4);
            int i = base.indexOf("__");
            try {
                BackupInfo b = new BackupInfo();
                b.file = f;
                b.time = Long.parseLong(base.substring(0, i));
                b.scope = base.substring(i + 2);
                out.add(b);
            } catch (NumberFormatException ignored) { /* not one of ours */ }
        }
        out.sort((x, y) -> Long.compare(y.time, x.time));
        return out;
    }

    /**
     * Restores a backup. A "reset ALL" backup (or a pre-revert one) brings back everyone;
     * a single-player backup brings back only that player, so other players' progress made
     * since is left alone. The current state is backed up first, so a revert can itself be undone.
     */
    public synchronized boolean restore(BackupInfo b) {
        Snapshot snap = parseFile(b.file);
        if (snap == null) return false;

        if (b.isPlayerScope()) {
            PlayerStats old = null;
            for (PlayerStats s : snap.players.values()) {
                if (s.name != null && s.name.equalsIgnoreCase(b.playerName())) { old = s; break; }
            }
            if (old == null) return false;
            if (backup("pre-revert") == null) return false;
            PlayerStats cur = stats.get(old.uuid);
            if (cur != null) {
                old.sessionStart = cur.sessionStart != 0 ? System.currentTimeMillis() : 0;
                if (old.skinUrl == null) old.skinUrl = cur.skinUrl;
            }
            stats.put(old.uuid, old);
            final String n = old.name;
            events.removeIf(ev -> n.equalsIgnoreCase(ev.victim) || (ev.killer != null && n.equalsIgnoreCase(ev.killer)));
            for (Event ev : snap.events) {
                if (n.equalsIgnoreCase(ev.victim) || (ev.killer != null && n.equalsIgnoreCase(ev.killer))) events.add(ev);
            }
            events.sort((x, y) -> Long.compare(y.time, x.time));
            while (events.size() > MAX_EVENTS) events.remove(events.size() - 1);
        } else {
            if (backup("pre-revert") == null) return false;
            Map<UUID, String> skins = new HashMap<>();
            for (PlayerStats s : stats.values()) if (s.skinUrl != null) skins.put(s.uuid, s.skinUrl);
            stats.clear();
            stats.putAll(snap.players);
            events.clear();
            events.addAll(snap.events);
            recentPairCredit.clear();
            for (PlayerStats s : stats.values()) {
                if (s.skinUrl == null) s.skinUrl = skins.get(s.uuid);
            }
            for (Player p : Bukkit.getOnlinePlayers()) {
                get(p.getUniqueId(), p.getName()).sessionStart = System.currentTimeMillis();
            }
        }
        save();
        return true;
    }

    // ------------------------------------------------------------------ leaderboard helpers

    private final Map<Category, List<PlayerStats>> lbCache = new EnumMap<>(Category.class);
    private final Map<Category, Long> lbCacheAt = new EnumMap<>(Category.class);

    /** Every known player, highest Elo first (ties: more kills, then name). Cached for ~1s. */
    public synchronized List<PlayerStats> leaderboard() {
        return leaderboard(Category.ELO);
    }

    /** Every known player sorted by the given category, best first. Cached for ~1s per category. */
    public synchronized List<PlayerStats> leaderboard(Category cat) {
        long now = System.currentTimeMillis();
        List<PlayerStats> cached = lbCache.get(cat);
        Long at = lbCacheAt.get(cat);
        if (cached != null && at != null && now - at <= 1000L) return cached;

        List<PlayerStats> list = new ArrayList<>(stats.values());
        Comparator<PlayerStats> byName = Comparator.comparing(s -> s.name == null ? "" : s.name.toLowerCase());
        Comparator<PlayerStats> byElo = Comparator.comparingDouble((PlayerStats s) -> s.elo).reversed();
        Comparator<PlayerStats> cmp;
        switch (cat) {
            case PLAYTIME:
                cmp = Comparator.comparingLong((PlayerStats s) -> s.livePlaytime(now)).reversed()
                        .thenComparing(byElo).thenComparing(byName);
                break;
            case KILLS:
                cmp = Comparator.comparingInt((PlayerStats s) -> s.kills).reversed()
                        .thenComparing(byElo).thenComparing(byName);
                break;
            case BLOCKS:
                cmp = Comparator.comparingInt((PlayerStats s) -> s.blocksMined).reversed()
                        .thenComparing(byElo).thenComparing(byName);
                break;
            case ELO:
            default:
                cmp = byElo.thenComparing(Comparator.comparingInt((PlayerStats s) -> s.kills).reversed())
                        .thenComparing(byName);
                break;
        }
        list.sort(cmp);
        lbCache.put(cat, list);
        lbCacheAt.put(cat, now);
        return list;
    }

    /** 1-based leaderboard position, or -1 if the player is unknown. */
    public synchronized int positionOf(UUID uuid) {
        return positionOf(uuid, Category.ELO);
    }

    public synchronized int positionOf(UUID uuid, Category cat) {
        List<PlayerStats> list = leaderboard(cat);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).uuid.equals(uuid)) return i + 1;
        }
        return -1;
    }

    public synchronized void setPremium(UUID uuid, String name, boolean premium) {
        get(uuid, name).premium = premium;
    }

    /** Sets the best PvP tier shown on a player's profile (platform e.g. MCTiers). */
    public synchronized void setTier(UUID uuid, String platform, String best, String mode, String rank) {
        PlayerStats s = stats.get(uuid);
        if (s == null) return;
        s.tierPlatform = platform;
        s.tierBest = best;
        s.tierMode = mode;
        s.tierRank = rank;
    }

    public synchronized void clearTier(UUID uuid) {
        setTier(uuid, null, null, null, null);
    }

    public synchronized Collection<PlayerStats> all() {
        return stats.values();
    }

    /** Parsed contents of a stats file. */
    private static class Snapshot {
        final Map<UUID, PlayerStats> players = new LinkedHashMap<>();
        final List<Event> events = new ArrayList<>();
    }

    private Snapshot parseFile(File f) {
        if (f == null || !f.exists()) return null;
        Snapshot snap = new Snapshot();
        FileConfiguration yml = YamlConfiguration.loadConfiguration(f);
        for (String line : yml.getStringList("events")) {
            String[] p = line.split(";", -1); // time;type;victim;victimUuid;killer;killerUuid;cause;kElo;vElo
            if (p.length != 9) continue;
            try {
                Event ev = new Event();
                ev.time = Long.parseLong(p[0]);
                ev.type = p[1];
                ev.victim = p[2];
                ev.victimUuid = p[3].isEmpty() ? null : UUID.fromString(p[3]);
                ev.killer = p[4].isEmpty() ? null : p[4];
                ev.killerUuid = p[5].isEmpty() ? null : UUID.fromString(p[5]);
                ev.cause = p[6];
                ev.killerElo = Integer.parseInt(p[7]);
                ev.victimElo = Integer.parseInt(p[8]);
                snap.events.add(ev);
            } catch (IllegalArgumentException ignored) { /* skip bad line */ }
        }
        if (!yml.isConfigurationSection("players")) return snap;
        for (String key : yml.getConfigurationSection("players").getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(key);
                PlayerStats s = new PlayerStats();
                s.uuid = uuid;
                s.name = yml.getString("players." + key + ".name", "Unknown");
                s.elo = yml.getDouble("players." + key + ".elo", startingElo);
                s.kills = yml.getInt("players." + key + ".kills", 0);
                s.deaths = yml.getInt("players." + key + ".deaths", 0);
                s.blocksMined = yml.getInt("players." + key + ".blocks-mined", 0);
                s.pvpMatches = yml.getInt("players." + key + ".pvp-matches", 0);
                s.playtimeSeconds = yml.getLong("players." + key + ".playtime-seconds", 0);
                s.playtimeHoursPaid = yml.getLong("players." + key + ".playtime-hours-paid", 0);
                s.sessionStart = 0;
                s.firstJoined = yml.getLong("players." + key + ".first-joined", 0);
                s.peakElo = Math.max(s.elo, yml.getDouble("players." + key + ".peak-elo", 0));
                // Older saves never separated PvP deaths from other deaths; use total deaths once.
                s.pvpDeaths = yml.getInt("players." + key + ".pvp-deaths", s.deaths);
                s.winStreak = yml.getInt("players." + key + ".win-streak", 0);
                s.bestWinStreak = Math.max(s.winStreak, yml.getInt("players." + key + ".best-win-streak", 0));
                s.lastSeen = yml.getLong("players." + key + ".last-seen", 0);
                s.premium = yml.getBoolean("players." + key + ".premium", false);
                s.tierPlatform = yml.getString("players." + key + ".tier.platform", null);
                s.tierBest = yml.getString("players." + key + ".tier.best", null);
                s.tierMode = yml.getString("players." + key + ".tier.mode", null);
                s.tierRank = yml.getString("players." + key + ".tier.rank", null);
                s.skinUrl = yml.getString("players." + key + ".skin", null);
                for (String line : yml.getStringList("players." + key + ".fights")) {
                    String[] parts = line.split(";", 5); // time;win;change;opponent[;opponentElo]
                    if (parts.length < 4) continue;
                    try {
                        Fight fi = new Fight();
                        fi.time = Long.parseLong(parts[0]);
                        fi.win = "1".equals(parts[1]);
                        fi.eloChange = Integer.parseInt(parts[2]);
                        fi.opponent = parts[3];
                        fi.opponentElo = parts.length >= 5 ? Integer.parseInt(parts[4]) : -1;
                        s.fights.add(fi);
                    } catch (NumberFormatException ignored) { /* skip bad line */ }
                }
                snap.players.put(uuid, s);
            } catch (IllegalArgumentException ignored) {
                plugin.getLogger().log(Level.WARNING, "Skipping malformed stats entry: " + key);
            }
        }
        return snap;
    }

    public synchronized void load() {
        Snapshot snap = parseFile(file);
        if (snap == null) return;
        events.addAll(snap.events);
        stats.putAll(snap.players);
        // Backfill: players saved before "first-joined" existed get today's date,
        // i.e. they'll show up in the Joined feed the first time this update runs.
        long now = System.currentTimeMillis();
        for (PlayerStats s : stats.values()) {
            if (s.firstJoined == 0) s.firstJoined = now;
        }
    }

    /** Builds the stats.yml text. Cheap CPU work only, no disk access. */
    private String snapshotYaml() {
        YamlConfiguration yml = new YamlConfiguration();
        for (PlayerStats s : stats.values()) {
            String base = "players." + s.uuid + ".";
            yml.set(base + "name", s.name);
            yml.set(base + "elo", s.elo);
            yml.set(base + "kills", s.kills);
            yml.set(base + "deaths", s.deaths);
            yml.set(base + "blocks-mined", s.blocksMined);
            yml.set(base + "pvp-matches", s.pvpMatches);
            yml.set(base + "playtime-seconds", s.playtimeSeconds);
            yml.set(base + "playtime-hours-paid", s.playtimeHoursPaid);
            yml.set(base + "first-joined", s.firstJoined);
            yml.set(base + "peak-elo", s.peakElo);
            yml.set(base + "pvp-deaths", s.pvpDeaths);
            yml.set(base + "win-streak", s.winStreak);
            yml.set(base + "best-win-streak", s.bestWinStreak);
            yml.set(base + "last-seen", s.lastSeen);
            yml.set(base + "premium", s.premium);
            if (s.tierPlatform != null) yml.set(base + "tier.platform", s.tierPlatform);
            if (s.tierBest != null) yml.set(base + "tier.best", s.tierBest);
            if (s.tierMode != null) yml.set(base + "tier.mode", s.tierMode);
            if (s.tierRank != null) yml.set(base + "tier.rank", s.tierRank);
            if (s.skinUrl != null) yml.set(base + "skin", s.skinUrl);
            List<String> fl = new ArrayList<>();
            for (Fight f : s.fights) fl.add(f.time + ";" + (f.win ? "1" : "0") + ";" + f.eloChange + ";" + f.opponent + ";" + f.opponentElo);
            yml.set(base + "fights", fl);
        }
        List<String> evLines = new ArrayList<>();
        for (Event ev : events) {
            evLines.add(ev.time + ";" + ev.type + ";" + ev.victim + ";" + (ev.victimUuid == null ? "" : ev.victimUuid)
                    + ";" + (ev.killer == null ? "" : ev.killer) + ";" + (ev.killerUuid == null ? "" : ev.killerUuid)
                    + ";" + ev.cause + ";" + ev.killerElo + ";" + ev.victimElo);
        }
        yml.set("events", evLines);
        return yml.saveToString();
    }

    private final Object fileLock = new Object();

    /** Writes via a temp file and an atomic move, so a crash mid-write can never leave a half-written stats.yml. */
    private void writeFile(String text) {
        synchronized (fileLock) {
            try {
                if (!plugin.getDataFolder().exists()) plugin.getDataFolder().mkdirs();
                File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
                Files.writeString(tmp.toPath(), text, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                try {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                plugin.getLogger().log(Level.SEVERE, "Could not save stats.yml", e);
            }
        }
    }

    /** Saves now, on the calling thread. Used for shutdown, backups and resets, where the file must be on disk on return. */
    public synchronized void save() {
        writeFile(snapshotYaml());
    }

    /** Autosave: the snapshot is built here, the disk write happens off the main thread, so no tick stalls on I/O. */
    public void saveAsync() {
        final String text;
        synchronized (this) {
            text = snapshotYaml();
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> writeFile(text));
    }
}
