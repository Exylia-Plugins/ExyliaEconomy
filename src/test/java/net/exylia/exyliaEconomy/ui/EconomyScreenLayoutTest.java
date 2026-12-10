package net.exylia.exyliaEconomy.ui;

import net.exylia.lib.screen.Node;
import net.exylia.lib.screen.Screen;
import net.exylia.lib.screen.ScreenMarkup;
import net.exylia.lib.screen.ScreenSession;
import net.exylia.lib.screen.internal.Layout;
import net.exylia.lib.ui.UiEntry;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every view of the economy screen drawn with sample values (long words, as translations have them): everything
 * clickable sits inside the safe area of the 480x270 canvas, no clickable box overlaps another, no button is cut, and
 * the screen stays inside the display budget.
 */
class EconomyScreenLayoutTest {

    private static final Path FOLDER = Path.of("src/main/resources/screens");

    private static Map<String, Object> base(String view) {
        Map<String, Object> v = new HashMap<>();
        put(v, "view", view, "owner_name", "A_Very_Long_Name_16", "owner_id", "00000000-0000-0000-0000-000000000001",
                "wallet_owner", "A_Very_Long_Name_16", "wallet_owner_id", "00000000-0000-0000-0000-000000000001", "wallet_currencies", "7",
                "currency_id", "gems", "currency", "Enchanted Gems", "currency_icon", "emerald", "currency_ranked", "true",
                "top_size", "250", "top_total", "$123,456,789.50", "top_me_place", "#1,234", "top_me_amount", "$98,765,432.10",
                "history_owner", "A_Very_Long_Name_16", "history_size", "1,204", "history_balance", "$98,765,432.10",
                "history_in", "$123,456,789.50", "history_out", "$12,345,678.90");
        return v;
    }

    private static void put(Map<String, Object> map, String... pairs) {
        for (int i = 0; i + 1 < pairs.length; i += 2) map.put(pairs[i], pairs[i + 1]);
    }

    private static List<UiEntry> currencies(int count) {
        List<UiEntry> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(UiEntry.of("c" + i).with("side_id", i == 0 ? "gems" : "c" + i).with("side_name", "Enchanted Gems " + i).build());
        }
        return rows;
    }

    private static List<UiEntry> wallet(int count) {
        List<UiEntry> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(UiEntry.of("c" + i).with("currency_id", "c" + i).with("wallet_owner_id", "00000000-0000-0000-0000-000000000001")
                    .with("currency", "Enchanted Gems " + i).with("currency_icon", "emerald").with("currency_balance", "$98,765,432.10")
                    .with("currency_kind", "Server currency").with("currency_ranked", String.valueOf(i % 2 == 0)).build());
        }
        return rows;
    }

    private static List<UiEntry> top(int count) {
        List<UiEntry> rows = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            rows.add(UiEntry.of("p" + i).with("top_position", String.valueOf(i)).with("top_player", "A_Very_Long_Name_" + i)
                    .with("top_amount", "$98,765,432.10").with("top_percent", String.valueOf(100 - i)).with("top_me", String.valueOf(i == 3)).build());
        }
        return rows;
    }

    private static List<UiEntry> history(int count) {
        List<UiEntry> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            boolean in = i % 2 == 0;
            rows.add(UiEntry.of("e" + i).with("entry_icon", in ? "LIME_DYE" : "RED_DYE").with("entry_when", "3 hours ago")
                    .with("entry_delta", (in ? "{success}+" : "{error}-") + "$12,345,678.90").with("entry_reason", "Sold 64 Enchanted Golden Apples at the market")
                    .with("entry_balance", "$98,765,432.10").with("entry_server", "Survival-Europe").build());
        }
        return rows;
    }

    private static void check(String name, Map<String, Object> values, List<UiEntry> rows, int currencies, String... expect) throws Exception {
        ScreenMarkup markup = ScreenMarkup.load(FOLDER.resolve("economy.html"), FOLDER.resolve("economy.css"));
        markup.rows("main", s -> rows);
        markup.rows("currencies", s -> currencies(currencies));
        for (String action : List.of("exyliaeconomy:economy_history", "exyliaeconomy:economy_top", "exyliaeconomy:economy_wallet")) {
            markup.action(action, (event, args) -> { });
        }
        assertEquals(List.of(), markup.problems(), name);
        Session session = new Session(markup.screen());
        session.state.putAll(values);
        List<String> problems = new ArrayList<>();
        List<Layout.Placed> placed = Layout.lay(markup.screen().render().apply(session), 480, 270);
        assertFalse(placed.isEmpty(), name);
        for (String word : expect) {
            assertTrue(placed.stream().anyMatch(b -> b.node().text() != null && b.node().text().toString().contains(word)),
                    name + " shows no \"" + word + "\"");
        }
        // The flat budget of the library: 400 displays; one text or one background is one.
        long displays = placed.stream().filter(b -> b.node().text() != null || b.node().background() != null || b.node().outline() != null).count();
        assertTrue(displays <= 400, name + " draws " + displays + " boxes");
        List<Layout.Placed> clickable = new ArrayList<>();
        for (Layout.Placed box : placed) {
            Node node = box.node();
            if (node.text() != null && node.wrap() <= 0 && (node.background() != null || node.outline() != null)) {
                double wanted = Math.max(node.height(), Layout.LINE * node.scale() + node.padTop() + node.padBottom());
                if (box.h() + 0.01 < wanted) problems.add(name + " cut " + box.key() + " " + box.h() + "/" + wanted);
            }
            if (box.x() >= 36 && box.y() >= 28 && node.text() != null && (box.y() + box.h() > 268 || box.x() + box.w() > 476)) {
                problems.add(name + " text past the canvas " + box.key() + " " + box.x() + "," + box.y() + " " + box.w() + "x" + box.h());
            }
            if (!node.pointable() || box.x() < 36) continue;
            clickable.add(box);
            if (box.x() < 4 || box.y() < 4 || box.x() + box.w() > 476 || box.y() + box.h() > 266) {
                problems.add(name + " outside " + box.key() + " " + box.x() + "," + box.y() + " " + box.w() + "x" + box.h());
            }
        }
        for (int i = 0; i < clickable.size(); i++) {
            for (int j = i + 1; j < clickable.size(); j++) {
                Layout.Placed a = clickable.get(i), b = clickable.get(j);
                boolean apart = a.x() + a.w() <= b.x() + 0.01 || b.x() + b.w() <= a.x() + 0.01
                        || a.y() + a.h() <= b.y() + 0.01 || b.y() + b.h() <= a.y() + 0.01;
                boolean nested = (a.x() <= b.x() && a.y() <= b.y() && a.x() + a.w() >= b.x() + b.w() && a.y() + a.h() >= b.y() + b.h())
                        || (b.x() <= a.x() && b.y() <= a.y() && b.x() + b.w() >= a.x() + a.w() && b.y() + b.h() >= a.y() + a.h());
                if (!apart && !nested) problems.add(name + " overlap " + a.key() + " / " + b.key());
            }
        }
        assertEquals(List.of(), problems.stream().distinct().toList());
    }

    private static Map<String, Object> with(Map<String, Object> v, Consumer<Map<String, Object>> change) {
        change.accept(v);
        return v;
    }

    @Test
    void wallet() throws Exception {
        check("wallet", base("wallet"), wallet(20), 7, "Leaderboard");
        check("wallet picked unranked", with(base("wallet"), v -> put(v, "pick_wallet", "c1")), wallet(20), 7, "Not ranked");
        check("wallet picked", with(base("wallet"), v -> put(v, "pick_wallet", "c2")), wallet(20), 7);
        check("wallet one", base("wallet"), wallet(1), 1);
        check("wallet none", base("wallet"), List.of(), 0);
    }

    @Test
    void history() throws Exception {
        check("history", base("history"), history(30), 7, "Sold 64");
        check("history unranked", with(base("history"), v -> put(v, "currency_ranked", "false")), history(3), 7, "Not ranked");
        check("history few currencies", base("history"), history(1), 1);
        check("history none", with(base("history"), v -> put(v, "history_size", "0")), List.of(), 7);
    }

    @Test
    void top() throws Exception {
        check("top", base("top"), top(30), 7, "A_Very_Long_Name_1");
        check("top not ranked", with(base("top"), v -> put(v, "top_me_place", "—", "top_me_amount", "—")), top(5), 7);
        check("top none", with(base("top"), v -> put(v, "top_size", "0")), List.of(), 7);
    }

    static final class Session implements ScreenSession {
        final Map<String, Object> state = new HashMap<>();
        final Screen screen;

        Session(Screen screen) {
            this.screen = screen;
            state.putAll(screen.state());
        }

        @Override public Player viewer() { throw new UnsupportedOperationException(); }
        @Override public Screen screen() { return screen; }
        @Override @SuppressWarnings("unchecked") public <T> T state(String key, T fallback) {
            Object value = state.get(key);
            return value == null ? fallback : (T) value;
        }
        @Override public void set(String key, Object value) { if (value == null) state.remove(key); else state.put(key, value); }
        @Override public void redraw() { }
        @Override public boolean open() { return true; }
        @Override public void close() { }
    }
}
