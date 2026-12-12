package com.relique.onlineapi.dialog;

import com.relique.onlineapi.OnlineApiPlugin;
import com.relique.onlineapi.stats.StatsManager;
import com.relique.onlineapi.stats.StatsManager.Category;
import com.relique.onlineapi.stats.StatsManager.PlayerStats;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.action.DialogActionCallback;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static com.relique.onlineapi.dialog.Ui.*;

/** Paged, searchable leaderboard (Elo, playtime, kills, blocks mined) built with Paper's Dialog API. */
public final class LeaderboardDialog {

    /** Where the viewer is in the list; carried into the profile so "Back" restores it. */
    public record State(int page, String query, Category cat, boolean cats) {
        public State {
            query = query == null ? "" : query.trim();
            page = Math.max(0, page);
            cat = cat == null ? Category.ELO : cat;
        }
        public State(int page, String query) { this(page, query, Category.ELO, true); }
        public State(int page, String query, Category cat) { this(page, query, cat, true); }
        /** /lb : all four category buttons are shown. */
        public static State first() { return new State(0, "", Category.ELO, true); }
        /** /lb elo, /lb kills ... : that category only, no category buttons. */
        public static State only(Category cat) { return new State(0, "", cat, false); }
    }

    static Category categoryOf(String arg) {
        if (arg == null) return null;
        return switch (arg.toLowerCase(Locale.ROOT)) {
            case "elo", "rating" -> Category.ELO;
            case "playtime", "time" -> Category.PLAYTIME;
            case "kills", "kill" -> Category.KILLS;
            case "blocks", "mined", "blocksmined" -> Category.BLOCKS;
            default -> null;
        };
    }

    static TextColor catColor(Category c) {
        return switch (c) {
            case ELO -> CAT_ELO;
            case PLAYTIME -> CAT_PLAYTIME;
            case KILLS -> CAT_KILLS;
            case BLOCKS -> CAT_BLOCKS;
        };
    }

    static Component catIcon(Category c) {
        return itemIcon(switch (c) {
            case ELO -> "nether_star";
            case PLAYTIME -> "clock_00";
            case KILLS -> "netherite_sword";
            case BLOCKS -> "netherite_pickaxe";
        });
    }

    private static final ClickCallback.Options CLICK = ClickCallback.Options.builder()
            .uses(ClickCallback.UNLIMITED_USES)
            .lifetime(ClickCallback.DEFAULT_LIFETIME)
            .build();

    private final OnlineApiPlugin plugin;
    private final StatsManager stats;
    private final ProfileDialog profile;
    private final int perPage;
    private final int buttonWidth;

    public LeaderboardDialog(OnlineApiPlugin plugin, StatsManager stats, ProfileDialog profile) {
        this.plugin = plugin;
        this.stats = stats;
        this.profile = profile;
        // Two columns, so rows are always even. Default 12 players (6 rows) per page.
        int pp = Math.max(2, plugin.getConfig().getInt("dialogs.players-per-page", 12));
        this.perPage = pp % 2 == 0 ? pp : pp + 1;
        this.buttonWidth = Math.max(120, Math.min(300, plugin.getConfig().getInt("dialogs.button-width", 180)));
    }

    private record Row(int position, UUID uuid, String name, String value, String skin, PlayerStats stats) {}

    public void open(Player viewer, State st) {
        final Category cat = st.cat();
        List<PlayerStats> all = stats.leaderboard(cat);
        String q = st.query().toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();

        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            PlayerStats s = all.get(i);
            String n = s.name == null ? "Unknown" : s.name;
            if (q.isEmpty() || n.toLowerCase(Locale.ROOT).contains(q)) {
                rows.add(new Row(i + 1, s.uuid, n, valueOf(cat, s, now), s.skinUrl, s));
            }
        }

        int pages = Math.max(1, (rows.size() + perPage - 1) / perPage);
        int page = Math.min(st.page(), pages - 1);
        int from = page * perPage;
        int to = Math.min(rows.size(), from + perPage);
        final String query = st.query();

        // ---- header: ONE text block (title is the dialog title above it); the divider is the last
        // line of the same block so there is no empty gap before it.
        int fullWidth = buttonWidth * 2 + 10;
        List<Component> head = new ArrayList<>();
        head.add(t("Leaderboard", LB_TITLE));
        if (rows.isEmpty()) head.add(t("No players found", RED));
        else head.add(t("#" + rows.get(from).position() + " - #" + rows.get(to - 1).position(), LB_SUB));
        head.add(t("Players ranked by " + cat.label, WHITE));
        head.add(t("See where you stand on the server", WHITE));
        head.add(t("Page " + (page + 1) + " / " + pages, GRAY));
        if (!query.isEmpty()) {
            head.add(Component.textOfChildren(
                    t("Search: ", GRAY), t(query, LB_TITLE), t("  (" + rows.size() + " found)", GRAY)));
        }
        head.add(divider(fullWidth, LB_RULE));
        List<DialogBody> body = new ArrayList<>();
        body.add(DialogBody.plainMessage(Component.join(net.kyori.adventure.text.JoinConfiguration.newlines(), head), fullWidth));

        // ---- search box
        List<DialogInput> inputs = List.of(
                DialogInput.text("query", t("Find a player", LB_SUB))
                        .width(buttonWidth * 2 + 10)
                        .initial(query)
                        .maxLength(16)
                        .build());

        // ---- buttons: the four categories first (2 x 2), then the players
        List<ActionButton> buttons = new ArrayList<>();
        // (hidden when opened with /lb <category>)
        if (st.cats()) {
            for (Category c : Category.values()) {
                boolean on = c == cat;
                TextColor col = catColor(c);
                Component label = on
                        ? Component.textOfChildren(catIcon(c), t(" " + c.label, col), t(" ●", col))
                        : Component.textOfChildren(catIcon(c), t(" " + c.label, dim(col)));
                buttons.add(ActionButton.create(label,
                        on ? null : t("Rank players by " + c.label, col), buttonWidth,
                        on ? null : click((view, p) -> open(p, new State(0, query, c, true)))));
            }
        }
        for (int i = from; i < to; i++) {
            Row r = rows.get(i);
            Component label = Component.textOfChildren(
                    t("#" + r.position() + " ", rankColor(r.position())),
                    inlineHead(r.uuid(), r.name(), r.skin()),
                    t(" " + r.name(), WHITE),
                    t("  " + r.value(), catColor(cat)),
                    cat == Category.ELO ? rankIconAfter(stats.rankOf(r.stats())) : Component.empty());
            State back = new State(page, query, cat, st.cats());
            buttons.add(ActionButton.create(label, tooltip(r, now), buttonWidth,
                    click((view, p) -> profile.open(p, r.uuid(), back))));
        }
        // Fill the page with empty slots so the dialog is always full height. A short dialog is
        // centred by the client, which leaves a big gap under the icon; a full one sits tight.
        for (int i = to; i < from + perPage; i++) {
            buttons.add(ActionButton.create(Component.textOfChildren(
                    t("#" + (i + 1) + " ", DARK_GRAY), t("-", DARK_GRAY)), null, buttonWidth, null));
        }

        boolean hasPrev = page > 0;
        boolean hasNext = page < pages - 1;
        buttons.add(ActionButton.create(
                hasPrev ? t("← Previous Page", WHITE) : t("← Previous Page", DARK_GRAY), null, buttonWidth,
                hasPrev ? click((view, p) -> open(p, new State(page - 1, query, cat, st.cats()))) : null));
        buttons.add(ActionButton.create(
                hasNext ? t("Next Page →", WHITE) : t("Next Page →", DARK_GRAY), null, buttonWidth,
                hasNext ? click((view, p) -> open(p, new State(page + 1, query, cat, st.cats()))) : null));
        int myPos = stats.positionOf(viewer.getUniqueId(), cat);
        PlayerStats mine = stats.find(viewer.getUniqueId());
        Component myLabel = Component.textOfChildren(
                inlineHead(viewer.getUniqueId(), viewer.getName(), mine == null ? null : mine.skinUrl),
                t(" My Position", LB_TITLE),
                myPos > 0 ? t(" #" + myPos, LB_TITLE) : Component.empty());
        buttons.add(ActionButton.create(myLabel, t("Open your own profile", GRAY), buttonWidth,
                click((view, p) -> myPosition(p, cat, st.cats()))));
        buttons.add(ActionButton.create(t("⚔ Find Player", LB_TITLE), t("Search for the name typed above", GRAY), buttonWidth,
                click((view, p) -> find(p, view.getText("query"), cat, st.cats()))));

        ActionButton close = ActionButton.create(t("✖ Close", CLOSE_RED), null, buttonWidth, null);

        Dialog dialog = Dialog.create(b -> b.empty()
                .base(DialogBase.builder(Component.empty())
                        .canCloseWithEscape(true)
                        .body(body)
                        .inputs(inputs)
                        .build())
                .type(DialogType.multiAction(buttons, close, 2)));
        viewer.showDialog(dialog);
    }

    /** The number shown on a row for the chosen category. */
    private static String valueOf(Category cat, PlayerStats s, long now) {
        return switch (cat) {
            case ELO -> num(Math.round(s.elo));
            case PLAYTIME -> playtime(s.livePlaytime(now));
            case KILLS -> num(s.kills);
            case BLOCKS -> num(s.blocksMined);
        };
    }

    /** Hover text: all four stats for the player, whatever category is showing. */
    private static Component tooltip(Row r, long now) {
        PlayerStats s = r.stats();
        return lines(
                t("View " + r.name() + "'s stats", GRAY),
                kv("Elo", num(Math.round(s.elo)), LB_TITLE),
                kv("Playtime", playtime(s.livePlaytime(now)), LB_TITLE),
                kv("Kills", num(s.kills), LB_TITLE),
                kv("Blocks Mined", num(s.blocksMined), LB_TITLE));
    }

    private static net.kyori.adventure.text.format.TextColor rankColor(int position) {
        return switch (position) {
            case 1 -> RANK_1;
            case 2 -> RANK_2;
            case 3 -> RANK_3;
            default -> LB_TITLE;
        };
    }

    // ------------------------------------------------------------ actions

    private void myPosition(Player p, Category cat, boolean cats) {
        int pos = stats.positionOf(p.getUniqueId(), cat);
        if (pos < 1) {
            p.sendMessage(Component.text("You are not on the leaderboard yet.", RED));
            open(p, new State(0, "", cat, cats));
            return;
        }
        // your own profile; Back returns to the leaderboard page you are on
        profile.open(p, p.getUniqueId(), new State((pos - 1) / perPage, "", cat, cats));
    }

    private void find(Player p, String typed, Category cat, boolean cats) {
        String q = typed == null ? "" : typed.trim();
        if (q.isEmpty()) {
            open(p, new State(0, "", cat, cats));
            return;
        }
        // an exact username goes straight to that player's profile
        for (PlayerStats s : stats.leaderboard(cat)) {
            if (s.name != null && s.name.equalsIgnoreCase(q)) {
                profile.open(p, s.uuid, new State(0, q, cat, cats));
                return;
            }
        }
        open(p, new State(0, q, cat, cats));
    }

    /** Wraps a click handler so it runs on the main thread and only for real players. */
    private DialogAction click(Handler handler) {
        DialogActionCallback cb = (DialogResponseView view, Audience audience) -> {
            if (!(audience instanceof Player p)) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (p.isOnline()) handler.run(view, p);
            });
        };
        return DialogAction.customClick(cb, CLICK);
    }

    @FunctionalInterface
    private interface Handler {
        void run(DialogResponseView view, Player player);
    }
}
