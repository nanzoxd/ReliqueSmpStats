package com.relique.onlineapi.dialog;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.profile.PlayerProfile;

import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/** Colours, number/date formatting and player-head helpers shared by the dialogs. */
final class Ui {

    // Gold theme. Constant names are historical: GOLD = main gold for Elo/rankings/values,
    // PURPLE = light gold for headings/actions, BLUE = pale gold for dividers/separators.
    // The other palette colours are used to tell things apart (wins, losses, peak, info).
    static final TextColor GOLD = TextColor.color(0xD8B04A);
    static final TextColor PURPLE = TextColor.color(0xE8C670);
    static final TextColor BLUE = TextColor.color(0xF1D58F);
    static final TextColor GREEN = TextColor.color(0x9DE24F);
    static final TextColor RED = TextColor.color(0xFF6666);
    static final TextColor ORANGE = TextColor.color(0xFFBD55);
    static final TextColor YELLOW = TextColor.color(0xFFFF66);
    static final TextColor SKY = TextColor.color(0x87CEFA);
    /** Close buttons. */
    static final TextColor CLOSE_RED = TextColor.color(0xFF6666);
    static final TextColor WHITE = NamedTextColor.WHITE;
    static final TextColor GRAY = NamedTextColor.GRAY;
    static final TextColor DARK_GRAY = NamedTextColor.DARK_GRAY;

    // Leaderboard-only colours (sampled from the reference dialog). The profile keeps the colours above.
    static final TextColor LB_TITLE = TextColor.color(0xFCBF5B);
    static final TextColor LB_SUB = TextColor.color(0xFCE2B2);
    static final TextColor LB_RULE = TextColor.color(0xC8C8C8);
    static final TextColor RANK_1 = TextColor.color(0xFCD249);
    static final TextColor RANK_2 = TextColor.color(0xD9DEE5);
    static final TextColor RANK_3 = TextColor.color(0xCD7F32);

    // One colour per leaderboard category (also used for its button, icon label and row values).
    static final TextColor CAT_ELO = TextColor.color(0xFFD84A);
    static final TextColor CAT_PLAYTIME = TextColor.color(0x55D7FF);
    static final TextColor CAT_KILLS = TextColor.color(0xFF5555);
    static final TextColor CAT_BLOCKS = TextColor.color(0x55FF8A);

    static final String NA = "N/A";

    /** Mixes a colour toward dark gray (used for the buttons that are not selected). */
    static TextColor dim(TextColor c) {
        double k = 0.55;
        int r = (int) Math.round(c.red() * k + 0x55 * (1 - k));
        int g = (int) Math.round(c.green() * k + 0x55 * (1 - k));
        int b = (int) Math.round(c.blue() * k + 0x55 * (1 - k));
        return TextColor.color(r, g, b);
    }

    private Ui() {}

    static Component t(String text, TextColor color) {
        return Component.text(text, color).decoration(TextDecoration.ITALIC, false);
    }

    /** "Label: value" with a gray label and a coloured value. */
    static Component kv(String label, String value, TextColor valueColor) {
        return Component.textOfChildren(t(label + ": ", GRAY), t(value, valueColor));
    }

    /** Thin horizontal rule like the reference: struck-through spaces, ~70% of the given pixel width. */
    static Component divider(int widthPx) {
        return divider(widthPx, BLUE);
    }

    static Component divider(int widthPx, TextColor color) {
        int spaces = Math.max(10, widthPx * 7 / 40);
        return Component.text(" ".repeat(spaces), color).decoration(TextDecoration.STRIKETHROUGH, true)
                .decoration(TextDecoration.ITALIC, false);
    }

    /** Several lines in ONE dialog text block (separate blocks get a big gap between them). */
    static Component lines(Component... parts) {
        return Component.join(JoinConfiguration.newlines(), parts);
    }

    // ------------------------------------------------------------ formatting

    static String num(long n) {
        return NumberFormat.getIntegerInstance(Locale.US).format(n);
    }

    /** 115740 seconds -> "32h 09m". */
    static String playtime(long seconds) {
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        return h + "h " + String.format("%02d", m) + "m";
    }

    private static volatile DateTimeFormatter dateOnly;
    private static volatile DateTimeFormatter dateTime;

    static void configureZone(String zoneName) {
        ZoneId zone;
        try {
            zone = (zoneName == null || zoneName.isBlank()) ? ZoneId.systemDefault() : ZoneId.of(zoneName.trim());
        } catch (Exception e) {
            zone = ZoneId.systemDefault();
        }
        dateOnly = DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(zone);
        dateTime = DateTimeFormatter.ofPattern("dd/MM/yyyy '·' HH:mm").withZone(zone);
    }

    static String date(long millis) {
        if (millis <= 0) return NA;
        if (dateOnly == null) configureZone(null);
        return dateOnly.format(Instant.ofEpochMilli(millis));
    }

    static String dateTime(long millis) {
        if (millis <= 0) return NA;
        if (dateTime == null) configureZone(null);
        return dateTime.format(Instant.ofEpochMilli(millis));
    }

    // ------------------------------------------------------------ heads

    /** A player-head item for the dialog's item body. Uses the stored skin URL when we have one. */
    static ItemStack headItem(UUID uuid, String name, String skinUrl) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD);
        try {
            SkullMeta meta = (SkullMeta) item.getItemMeta();
            PlayerProfile profile = uuid != null
                    ? Bukkit.createPlayerProfile(uuid, name)
                    : Bukkit.createPlayerProfile(name);
            if (skinUrl != null) {
                try {
                    profile.getTextures().setSkin(new URL(skinUrl));
                } catch (MalformedURLException ignored) { /* name/uuid lookup instead */ }
            }
            meta.setOwnerProfile(profile);
            item.setItemMeta(meta);
        } catch (Throwable ignored) { /* plain head */ }
        return item;
    }

    // Inline (in-text) player heads need Adventure's ObjectContents (Paper 1.21.9+), looked up by
    // reflection so the plugin still loads on older versions (rows then have no head icon).
    // The skin is sent as a "textures" profile property, so cracked players with SkinsRestorer
    // (whose UUID/name Mojang doesn't know) still show their real skin.
    private static final Method PLAYER_HEAD;
    private static final Method B_NAME;
    private static final Method B_ID;
    private static final Method B_PROP;
    private static final Method B_BUILD;
    private static final Method PROP_NEW;
    private static final Method COMPONENT_OBJECT;
    static final boolean INLINE_HEADS;

    static {
        Method ph = null, bn = null, bi = null, bp = null, bb = null, pn = null, co = null;
        boolean ok = false;
        try {
            Class<?> oc = Class.forName("net.kyori.adventure.text.object.ObjectContents");
            Class<?> phc = Class.forName("net.kyori.adventure.text.object.PlayerHeadObjectContents");
            Class<?> builder = Class.forName("net.kyori.adventure.text.object.PlayerHeadObjectContents$Builder");
            ph = oc.getMethod("playerHead");
            bn = builder.getMethod("name", String.class);
            bi = builder.getMethod("id", UUID.class);
            bb = builder.getMethod("build");
            co = Component.class.getMethod("object", oc);
            ok = phc != null;
            try {
                // Adventure names these differently across versions, so find them by shape, not name.
                Class<?> prop = Class.forName("net.kyori.adventure.text.object.PlayerHeadObjectContents$ProfileProperty");
                for (Method m : prop.getMethods()) {
                    if (java.lang.reflect.Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 3
                            && m.getReturnType() == prop && m.getParameterTypes()[0] == String.class
                            && m.getParameterTypes()[1] == String.class && m.getParameterTypes()[2] == String.class) {
                        pn = m; break;
                    }
                }
                if (pn == null) {
                    for (Method m : phc.getMethods()) { // some versions keep the factory on PlayerHeadObjectContents
                        if (java.lang.reflect.Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 3
                                && m.getReturnType() == prop && m.getParameterTypes()[0] == String.class) { pn = m; break; }
                    }
                }
                for (Method m : builder.getMethods()) {
                    if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == prop) { bp = m; break; }
                }
                if (pn == null || bp == null) {
                    Bukkit.getLogger().warning("[ReliqueStats] Skin property API not found (factory=" + pn + ", builder=" + bp + ")");
                    pn = null; bp = null;
                }
            } catch (Throwable t) {
                Bukkit.getLogger().warning("[ReliqueStats] Skin property for heads unavailable on this server: " + t);
            }
        } catch (Throwable ignored) { /* not available */ }
        PLAYER_HEAD = ph; B_NAME = bn; B_ID = bi; B_PROP = bp; B_BUILD = bb; PROP_NEW = pn; COMPONENT_OBJECT = co;
        INLINE_HEADS = ok;
    }

    /** Head icon with no stored skin (falls back to the live online skin, else name/uuid). */
    static Component inlineHead(UUID uuid, String name) {
        return inlineHead(uuid, name, null);
    }

    /** The little head icon used inside buttons, or an empty component if unsupported. */
    static Component inlineHead(UUID uuid, String name, String skinUrl) {
        return inlineHead(uuid, name, skinUrl, false);
    }

    /**
     * Same, but with {@code askSkinsRestorer} the skin SkinsRestorer has stored for the player is
     * used first. Only for one-off heads (the promotion title): lists of heads skip it so opening a
     * leaderboard never makes 12 API lookups.
     */
    static Component inlineHead(UUID uuid, String name, String skinUrl, boolean askSkinsRestorer) {
        if (!INLINE_HEADS) return Component.empty();
        try {
            String value = null, signature = null;
            // 0) the skin SkinsRestorer itself has stored for this player (signed)
            if (askSkinsRestorer) {
                String[] sr = SkinHook.textures(uuid);
                if (sr != null) { value = sr[0]; signature = sr[1]; }
            }
            // 1) live skin of an online player (what SkinsRestorer applied, signed)
            Player online = value != null ? null
                    : (uuid != null ? Bukkit.getPlayer(uuid) : (name != null ? Bukkit.getPlayerExact(name) : null));
            if (online != null) {
                for (ProfileProperty pp : online.getPlayerProfile().getProperties()) {
                    if ("textures".equals(pp.getName())) { value = pp.getValue(); signature = pp.getSignature(); break; }
                }
            }
            // 2) stored skin URL (offline players)
            if (value == null && skinUrl != null && !skinUrl.isBlank()) {
                String json = "{\"textures\":{\"SKIN\":{\"url\":\"" + skinUrl + "\"}}}";
                value = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
            }

            Object builder = PLAYER_HEAD.invoke(null);
            B_NAME.invoke(builder, name);
            if (value != null && B_PROP != null) {
                // we know the skin: send it directly (name + id + textures)
                if (uuid != null) B_ID.invoke(builder, uuid);
                B_PROP.invoke(builder, PROP_NEW.invoke(null, "textures", value, signature));
            }
            // else: name ONLY, so the client looks the skin up itself. Sending name AND uuid with no
            // textures makes the client treat it as a finished profile and draw a default Steve/Alex.
            Object contents = B_BUILD.invoke(builder);
            return (Component) COMPONENT_OBJECT.invoke(null, contents);
        } catch (Throwable t) {
            if (!warned) {
                warned = true;
                Bukkit.getLogger().warning("[ReliqueStats] Could not build head for " + name + ": " + t);
            }
            return Component.empty();
        }
    }

    /** Head built straight from a textures value (+ optional signature). Empty component if unsupported. */
    static Component headFromTextures(UUID id, String name, String value, String signature) {
        if (!INLINE_HEADS || B_PROP == null || value == null) return Component.empty();
        try {
            Object builder = PLAYER_HEAD.invoke(null);
            B_NAME.invoke(builder, name);
            B_ID.invoke(builder, id);
            B_PROP.invoke(builder, PROP_NEW.invoke(null, "textures", value, signature));
            return (Component) COMPONENT_OBJECT.invoke(null, B_BUILD.invoke(builder));
        } catch (Throwable t) {
            return Component.empty();
        }
    }

    private static volatile boolean warned;

    // ------------------------------------------------------------ rank icons
    // Custom icons without a resource pack: each rank is a tiny skin (uploaded to MineSkin) whose face
    // is the icon, shown as an inline player head. The texture URLs come from config.yml (rank-icons:).
    private static volatile java.util.Map<String, String> rankIcons = java.util.Map.of();

    static void configureRankIcons(org.bukkit.configuration.file.FileConfiguration cfg) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        if (cfg.getBoolean("rank-icons.enabled", true)) {
            for (String r : new String[]{"Rookie", "Novice", "Cadet", "Specialist", "Ace", "Master", "Grandmaster"}) {
                String url = cfg.getString("rank-icons." + r, "");
                if (url != null && !url.isBlank()) m.put(r, url.trim());
            }
        }
        rankIcons = m;
        headStyle = "heads".equalsIgnoreCase(cfg.getString("rank-icons.style", "heads"));
        srIcons = cfg.getBoolean("rank-icons.skinsrestorer", true);
        srPrefix = cfg.getString("rank-icons.skinsrestorer-prefix", "rank_");
        srCache.clear();
        warnedIcons.clear();
    }

    /** Fallback glyph colours per rank, used when a rank has no usable texture (blank or malformed URL). */
    private static final java.util.Map<String, Integer> RANK_FALLBACK = java.util.Map.of(
            "Rookie", 0x969696, "Novice", 0xFF621A, "Cadet", 0x65AC2C, "Specialist", 0x29A195,
            "Ace", 0x78A7BB, "Master", 0x8B7AA0, "Grandmaster", 0xA33B3F);

    private static final java.util.regex.Pattern TEXTURE_URL =
            java.util.regex.Pattern.compile("https?://textures\\.minecraft\\.net/texture/[0-9a-fA-F]{64}");
    /** Default look: vanilla item sprites, no setup. Set rank-icons.style: heads to use skins instead. */
    private static final java.util.Map<String, String> RANK_ITEM = java.util.Map.of(
            "Rookie", "wooden_sword", "Novice", "stone_sword", "Cadet", "iron_sword",
            "Specialist", "golden_sword", "Ace", "diamond_sword", "Master", "netherite_sword",
            "Grandmaster", "nether_star");
    private static volatile boolean headStyle = true;
    private static final String[] NO_SKIN = new String[0];
    private static final java.util.Map<String, String[]> srCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile boolean srIcons = true;
    private static volatile String srPrefix = "rank_";
    private static final java.util.Set<String> warnedIcons = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Icon for a rank name ("Combat Novice" or "Novice"). Falls back to a coloured diamond if the texture is unusable. */
    static Component rankIcon(String rank) {
        if (rank == null) return Component.empty();
        String key = rank.startsWith("Combat ") ? rank.substring("Combat ".length()) : rank;
        if (!RANK_FALLBACK.containsKey(key)) return Component.empty();
        if (!headStyle) {
            Component sprite = itemIcon(RANK_ITEM.getOrDefault(key, "iron_sword"));
            if (sprite != Component.empty()) return sprite;
            return Component.text("\u25C6", TextColor.color(RANK_FALLBACK.get(key)));
        }
        UUID srId = UUID.nameUUIDFromBytes(("relique-rank-sr-" + key).getBytes(StandardCharsets.UTF_8));
        if (srIcons) {
            // 1) a skin saved in SkinsRestorer (signed by MineSkin): /sr createcustom rank_novice <url>
            String[] sr = srCache.computeIfAbsent(key, k -> {
                String[] t = SkinHook.customSkin(srPrefix + k.toLowerCase(java.util.Locale.ROOT));
                return t == null ? NO_SKIN : t;
            });
            if (sr != NO_SKIN) {
                Component head = headFromTextures(srId, "Rank_" + key, sr[0], sr[1]);
                if (head != Component.empty()) return head;
            }
        }
        String url = rankIcons.get(key);
        if (url != null && TEXTURE_URL.matcher(url).matches() && INLINE_HEADS && B_PROP != null) {
            UUID id = UUID.nameUUIDFromBytes(("relique-rank-" + key).getBytes(StandardCharsets.UTF_8));
            Component head = inlineHead(id, "Rank_" + key, url);
            if (head != Component.empty()) return head;
        } else if (url != null && !url.isBlank() && warnedIcons.add(key)) {
            Bukkit.getLogger().warning("[ReliqueStats] rank-icons." + key + " is not a valid texture URL "
                    + "(needs https://textures.minecraft.net/texture/<64 hex characters>). Using a fallback icon.");
        }
        Component sprite = itemIcon(RANK_ITEM.getOrDefault(key, "iron_sword"));
        if (sprite != Component.empty()) return sprite;
        if (!rankIcons.isEmpty() || url != null || srIcons) return Component.text("\u25C6", TextColor.color(RANK_FALLBACK.get(key)));
        return Component.empty();
    }

    /** A space followed by the rank icon (for putting it after a number), or nothing when there is no icon. */
    static Component rankIconAfter(String rank) {
        Component c = rankIcon(rank);
        return c == Component.empty() ? Component.empty() : Component.textOfChildren(Component.text(" "), c);
    }

    /** The rank icon followed by a space, or nothing at all when there is no icon. */
    static Component rankIconSp(String rank) {
        Component c = rankIcon(rank);
        return c == Component.empty() ? Component.empty() : Component.textOfChildren(c, Component.text(" "));
    }

    // ------------------------------------------------------------ item icons
    // Inline vanilla item sprites ("minecraft:items" atlas) via Adventure's ObjectContents.sprite,
    // looked up by reflection like the heads, so older servers just show no icon.
    private static final Method SPRITE;
    private static final Method KEY_OF;
    private static final Method OBJ;

    static {
        Method sp = null, ko = null, ob = null;
        try {
            Class<?> oc = Class.forName("net.kyori.adventure.text.object.ObjectContents");
            Class<?> key = Class.forName("net.kyori.adventure.key.Key");
            ko = key.getMethod("key", String.class);
            sp = oc.getMethod("sprite", key, key);
            ob = Component.class.getMethod("object", oc);
        } catch (Throwable ignored) { /* not available */ }
        SPRITE = sp; KEY_OF = ko; OBJ = ob;
    }

    /** A vanilla item icon, e.g. {@code itemIcon("nether_star")}. Empty component when unsupported. */
    static Component itemIcon(String item) {
        if (SPRITE == null) return Component.empty();
        try {
            Object atlas = KEY_OF.invoke(null, "minecraft:items");
            Object sprite = KEY_OF.invoke(null, "minecraft:item/" + item);
            return (Component) OBJ.invoke(null, SPRITE.invoke(null, atlas, sprite));
        } catch (Throwable t) {
            return Component.empty();
        }
    }

    /**
     * Creates the missing "rank_<name>" skins in SkinsRestorer by running its own command from the
     * console (/sr createcustom rank_novice <url>), one every 6 seconds to stay inside MineSkin's
     * rate limit. Uses the URLs in rank-icons:. Already-existing skins are left alone.
     */
    static void autoCreateSrSkins(org.bukkit.plugin.Plugin plugin) {
        if (!headStyle || !srIcons || !SkinHook.present()) return;
        java.util.ArrayDeque<String[]> todo = new java.util.ArrayDeque<>();
        for (String r : new String[]{"Rookie", "Novice", "Cadet", "Specialist", "Ace", "Master", "Grandmaster"}) {
            String name = srPrefix + r.toLowerCase(java.util.Locale.ROOT);
            String url = rankIcons.get(r);
            if (url == null || !TEXTURE_URL.matcher(url).matches()) continue;
            if (SkinHook.customSkin(name) != null) continue;
            todo.add(new String[]{name, url});
        }
        if (todo.isEmpty()) return;
        plugin.getLogger().info("Creating " + todo.size() + " rank icon skin(s) in SkinsRestorer (one every 6s)...");
        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            String[] n = todo.poll();
            if (n == null) { srCache.clear(); task.cancel(); return; }
            try {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sr createcustom " + n[0] + " " + n[1]);
            } catch (Throwable t) {
                plugin.getLogger().warning("Could not run /sr createcustom for " + n[0] + ": " + t);
            }
            Bukkit.getScheduler().runTaskLater(plugin, srCache::clear, 100L);
        }, 100L, 120L);
    }
}
