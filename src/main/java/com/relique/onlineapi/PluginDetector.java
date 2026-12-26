package com.relique.onlineapi;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds the plugins this one works with, by looking at what is actually installed and enabled.
 * Nothing here needs configuring: the ranked plugin is picked up whether it is Lusik21556's
 * RankedSMP or RankedSMPX, and SkinsRestorer, PlaceholderAPI, TAB, Teams and NgaRecipes are noticed
 * when present. Read-only: it never touches another plugin's files or settings.
 */
public final class PluginDetector {

    /** Main class of Lusik21556's RankedSMP (numbered ranks kept in data/ranks.yml). */
    private static final String LUSIK_MAIN = "me.Lusik21556.RankedSMP";

    /** Main class of notmyalt's RankedSMP (ranks 1-40 kept in ranks.yml). */
    private static final String NOTMYALT_MAIN = "me.notmyalt.rankedsmp.RankedSMP";

    private static final String[] RANKED_CANDIDATES = {"RankedSMPX", "RankedSMP"};
    private static final String[] OTHERS = {"SkinsRestorer", "PlaceholderAPI", "TAB", "Teams", "NgaRecipes"};

    private PluginDetector() {}

    /** True when this is Lusik21556's RankedSMP (the one with data/ranks.yml and no database). */
    public static boolean isLusikRankedSMP(Plugin p) {
        return p != null && LUSIK_MAIN.equals(p.getDescription().getMain());
    }

    /** True when this is notmyalt's RankedSMP. */
    public static boolean isNotmyaltRankedSMP(Plugin p) {
        return p != null && NOTMYALT_MAIN.equals(p.getDescription().getMain());
    }

    /**
     * The ranked plugin to read: the configured name if that plugin is installed, otherwise the
     * first installed of RankedSMPX / RankedSMP. Null when none is installed.
     */
    public static String rankedPluginName(String configured) {
        if (configured != null && !configured.isBlank() && Bukkit.getPluginManager().getPlugin(configured) != null) {
            return configured;
        }
        for (String name : RANKED_CANDIDATES) {
            if (Bukkit.getPluginManager().getPlugin(name) != null) return name;
        }
        return null;
    }

    /** RankedSMP's rank count (config.yml: ranks.count), or -1 when it cannot be read. */
    public static int lusikRankCount(Plugin rankedSmp) {
        try {
            File cfg = new File(rankedSmp.getDataFolder(), "config.yml");
            if (!cfg.isFile()) return -1;
            return YamlConfiguration.loadConfiguration(cfg).getInt("ranks.count", -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** One line per detected plugin, for the console and /reliqueapi detect. */
    public static List<String> describe(String configuredRankedName) {
        List<String> out = new ArrayList<>();
        String ranked = rankedPluginName(configuredRankedName);
        if (ranked == null) {
            out.add("Ranked plugin: none found (SMP ranks are not shown)");
        } else {
            Plugin rp = Bukkit.getPluginManager().getPlugin(ranked);
            String extra = "";
            if (isLusikRankedSMP(rp)) {
                int n = lusikRankCount(rp);
                extra = n > 0 ? ", " + n + " ranks, reads data/ranks.yml" : ", reads data/ranks.yml";
            }
            if (isNotmyaltRankedSMP(rp)) extra = ", reads ranks.yml";
            out.add("Ranked plugin: " + ranked + " " + rp.getDescription().getVersion()
                    + (rp.isEnabled() ? "" : " (disabled)") + extra);
        }
        for (String name : OTHERS) {
            Plugin p = Bukkit.getPluginManager().getPlugin(name);
            if (p != null) out.add(name + " " + p.getDescription().getVersion() + (p.isEnabled() ? "" : " (disabled)"));
        }
        return out;
    }
}
