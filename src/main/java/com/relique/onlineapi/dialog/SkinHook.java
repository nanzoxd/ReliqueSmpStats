package com.relique.onlineapi.dialog;

import org.bukkit.Bukkit;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads a player's skin from SkinsRestorer's public API (v15+), by reflection so SkinsRestorer
 * stays an optional dependency: with the plugin missing, or its API changed, every call just
 * returns null and callers fall back to the skin the server already shows.
 */
final class SkinHook {

    private static volatile boolean resolved;
    private static volatile boolean available;
    private static Method get;               // SkinsRestorerProvider.get()
    private static Method playerStorage;     // SkinsRestorer#getPlayerStorage()
    private static Method skinOfPlayer;      // PlayerStorage#getSkinOfPlayer(UUID)
    private static Method propValue;         // SkinProperty#getValue()
    private static Method propSignature;     // SkinProperty#getSignature()

    private SkinHook() {}

    private static synchronized void resolve() {
        if (resolved) return;
        try {
            Class<?> provider = Class.forName("net.skinsrestorer.api.SkinsRestorerProvider");
            Class<?> api = Class.forName("net.skinsrestorer.api.SkinsRestorer");
            Class<?> storage = Class.forName("net.skinsrestorer.api.storage.PlayerStorage");
            Class<?> prop = Class.forName("net.skinsrestorer.api.property.SkinProperty");
            get = provider.getMethod("get");
            playerStorage = api.getMethod("getPlayerStorage");
            skinOfPlayer = storage.getMethod("getSkinOfPlayer", UUID.class);
            propValue = prop.getMethod("getValue");
            propSignature = prop.getMethod("getSignature");
            available = true;
        } catch (Throwable t) {
            available = false;
        }
        resolved = true;
    }

    /** True when SkinsRestorer is installed, enabled and exposes the API we need. */
    static boolean present() {
        if (!Bukkit.getPluginManager().isPluginEnabled("SkinsRestorer")) return false;
        resolve();
        return available;
    }

    /**
     * {value, signature} of the "textures" property SkinsRestorer has stored for this player,
     * or null when there is none (no custom skin set, plugin missing, or any error).
     */
    @SuppressWarnings("unchecked")
    static String[] textures(UUID uuid) {
        if (uuid == null || !present()) return null;
        try {
            Object api = get.invoke(null);
            Object storage = playerStorage.invoke(api);
            Optional<Object> skin = (Optional<Object>) skinOfPlayer.invoke(storage, uuid);
            if (skin == null || skin.isEmpty()) return null;
            String value = (String) propValue.invoke(skin.get());
            String signature = (String) propSignature.invoke(skin.get());
            return value == null || value.isEmpty() ? null : new String[]{value, signature};
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * {value, signature} of a skin saved in SkinsRestorer under this name (made with
     * {@code /sr createcustom <name> <url>}), or null when it does not exist. SkinsRestorer
     * uploads custom skins through MineSkin, so the result is SIGNED and always renders.
     * Found by method shape, since the storage API differs a little between SkinsRestorer versions.
     */
    @SuppressWarnings("unchecked")
    static String[] customSkin(String skinName) {
        if (skinName == null || !present()) return null;
        try {
            Object api = get.invoke(null);
            Object skinStorage = api.getClass().getMethod("getSkinStorage").invoke(api);
            Object prop = null;
            for (Method m : skinStorage.getClass().getMethods()) {
                if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == String.class
                        && m.getName().equals("getCustomSkinData")) {
                    Object r = m.invoke(skinStorage, skinName);
                    if (r instanceof Optional<?> o && o.isPresent()) { prop = o.get(); break; }
                }
            }
            if (prop == null) return null;
            String value = (String) propValue.invoke(prop);
            String signature = (String) propSignature.invoke(prop);
            return value == null || value.isEmpty() ? null : new String[]{value, signature};
        } catch (Throwable t) {
            return null;
        }
    }
}
