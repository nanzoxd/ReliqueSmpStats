package com.relique.onlineapi;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.List;
import java.util.Locale;

/**
 * /reliqueapi reload   (aliases: /rapi, /relique)
 *
 * Re-reads config.yml and applies it live, so config changes (Elo settings, dialog settings,
 * API port / key, autosave interval) need no restart. Works from the console.
 */
public class ReloadCommand implements CommandExecutor, TabCompleter {

    private final OnlineApiPlugin plugin;

    public ReloadCommand(OnlineApiPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("reliqueapi.reload")) {
            sender.sendMessage("§cYou don't have permission to do that.");
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("detect")) {
            sender.sendMessage("§eDetected plugins:");
            for (String line : PluginDetector.describe(plugin.getConfig().getString("ranked.plugin-name", "RankedSMPX"))) {
                sender.sendMessage("§7 - §f" + line);
            }
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("title")) {
            if (args.length < 2) {
                sender.sendMessage("§eUsage: §f/" + label + " title <rank> [player] §7- test the promotion title (Rookie, Novice, Cadet, Specialist, Ace, Master, Grandmaster)");
                return true;
            }
            org.bukkit.entity.Player target = null;
            if (args.length >= 3) target = org.bukkit.Bukkit.getPlayerExact(args[2]);
            else if (sender instanceof org.bukkit.entity.Player pl) target = pl;
            if (target == null) { sender.sendMessage("§cPlayer not found (or run it as a player)."); return true; }
            if (args[1].equalsIgnoreCase("all")) {
                int secs = plugin.getPromotion().previewAll(target);
                sender.sendMessage("§aPlaying all promotion titles to §f" + target.getName() + "§a (about " + secs + "s).");
                return true;
            }
            if (!plugin.getPromotion().preview(target, args[1])) {
                sender.sendMessage("§cUnknown rank. Use: " + String.join(", ", plugin.getPromotion().rankNames()));
                return true;
            }
            sender.sendMessage("§aShowing the §f" + args[1] + " §apromotion title to §f" + target.getName() + "§a.");
            return true;
        }
        if (args.length == 0 || !args[0].equalsIgnoreCase("reload")) {
            sender.sendMessage("§eUsage: §f/" + label + " title <rank> [player] §7- test the promotion title");
            sender.sendMessage("§eUsage: §f/" + label + " reload §7- reload config.yml without a restart");
            sender.sendMessage("§eUsage: §f/" + label + " detect §7- list the plugins found and how they are used");
            return true;
        }
        try {
            plugin.reloadAll();
            sender.sendMessage("§aReliqueOnlineAPI config reloaded. §7Stats were not touched.");
        } catch (Throwable t) {
            sender.sendMessage("§cReload failed: " + t + " §7(see console)");
            plugin.getLogger().warning("Reload failed: " + t);
            t.printStackTrace();
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1 && sender.hasPermission("reliqueapi.reload")) {
            String typed = args[0].toLowerCase(Locale.ROOT);
            List<String> out = new java.util.ArrayList<>();
            for (String sub : new String[]{"reload", "detect", "title"}) if (sub.startsWith(typed)) out.add(sub);
            return out;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("title") && sender.hasPermission("reliqueapi.reload")) {
            String typed = args[1].toLowerCase(Locale.ROOT);
            List<String> out = new java.util.ArrayList<>();
            for (String r : java.util.stream.Stream.concat(java.util.stream.Stream.of("all"), plugin.getPromotion().rankNames().stream()).toList()) if (r.toLowerCase(Locale.ROOT).startsWith(typed)) out.add(r);
            return out;
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("title")) return null; // player names
        return List.of();
    }
}
