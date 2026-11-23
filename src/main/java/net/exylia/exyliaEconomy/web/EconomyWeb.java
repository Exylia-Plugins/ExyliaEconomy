package net.exylia.exyliaEconomy.web;

import net.exylia.exyliaEconomy.Permissions;
import net.exylia.exyliaEconomy.database.CurrencyRow;
import net.exylia.exyliaEconomy.manager.CurrencyStore;
import net.exylia.exyliaEconomy.manager.StoredEconomy;
import net.exylia.lib.config.Comment;
import net.exylia.lib.web.EntryStore;
import net.exylia.lib.web.WebEditor;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * The currencies in ExyliaLib's web editor, under the rules {@code /economyadmin}'s forms apply.
 *
 * <p>What only the game can set stays there: an item currency's item (handed over in its window), and
 * the scope, which moves only after counting that no balance would be left behind. Balances, the ledger
 * and the economy-wide switches stay out.
 */
public final class EconomyWeb {

    private static final Pattern ID = Pattern.compile("[a-z0-9_]{1,32}");
    private static final Pattern ALIAS = Pattern.compile("[a-z0-9_]{1,32}");

    private EconomyWeb() {
    }

    public static void register(Plugin plugin) {
        WebEditor.of(plugin).entries("currencies", CurrencyEdit.class, new Store(), "economy/currency")
                .title("Currencies (an item currency's item and the scope are set in game)")
                .permission(Permissions.ADMIN)
                .details(() -> Map.of("read-only", readOnly(),
                        "note", "Item currencies are made in game from their item, and the scope is changed there"
                                + " once no balance would be left behind: /economyadmin."));
    }

    /** One currency as the browser edits it. */
    public record CurrencyEdit(
            @Comment("STORED (kept here), ITEM (an item in the inventory) or DISPLAY (another plugin's, restyled). Fixed once created.")
            CurrencyRow.Kind kind,
            @Comment("Where it is listed; lower comes first.")
            int sortOrder,
            String name,
            String plural,
            String symbol,
            @Comment("A material name, or an icon as menus write it.")
            String icon,
            @Comment("0 to 8; -1 on a DISPLAY currency keeps the provider's.")
            int decimals,
            String format,
            String compactFormat,
            @Comment("Commands that act on it, without the slash: letters, digits and _.")
            List<String> aliases,
            @Comment("The balance a new player starts with.")
            BigDecimal start,
            @Comment("The highest balance; 0 or less is no cap.")
            BigDecimal max,
            @Comment("The permission needed to hold it; empty is everybody.")
            String permission,
            @Comment("Groups and server ids it exists on; empty is every server.")
            List<String> availableOn,
            boolean transferable,
            BigDecimal minimumTransfer,
            @Comment("0 to 100.")
            double transferTaxPercent,
            boolean exchangeable,
            @Comment("What one unit is worth in other currencies: shards=0.01;gems=2")
            String rates,
            boolean leaderboard,
            @Comment("Whether its aliases are registered as commands.")
            boolean commands,
            @Comment("A /pay above this asks first; 0 never asks.")
            BigDecimal payConfirmAbove,
            @Comment("Whether /withdraw can print it as a banknote.")
            boolean banknotes,
            @Comment("Percent paid every interval, 0 to 100; 0 pays nothing.")
            double interestRate,
            @Comment("How often interest is paid, at least one minute.")
            Duration interestInterval,
            @Comment("The most one payout gives; 0 is no cap.")
            BigDecimal interestMax,
            @Comment("Whether players not online are paid too.")
            boolean interestOffline) {

        public CurrencyEdit() {
            this(CurrencyRow.blank("new", CurrencyRow.Kind.STORED, 0));
        }

        CurrencyEdit(CurrencyRow r) {
            this(r.kind(), r.sortOrder(), text(r.name()), text(r.plural()), text(r.symbol()), text(r.icon()),
                    r.decimals(), text(r.format()), text(r.compactFormat()), list(r.aliases()),
                    zero(r.start()), r.max() == null ? BigDecimal.valueOf(-1) : r.max(), text(r.permission()),
                    r.servers(), r.transferable(), zero(r.minimumTransfer()), r.transferTaxPercent(),
                    r.exchangeable(), text(r.rates()).replace(";", "; "), r.leaderboard(), r.commands(),
                    zero(r.payConfirmAbove()), r.banknotes(), r.interestRate(), r.interestEvery(),
                    zero(r.interestMax()), r.interestOffline());
        }

        CurrencyRow apply(CurrencyRow row) {
            return row.edit(draft -> {
                draft.sortOrder = sortOrder;
                draft.name = name.trim();
                draft.plural = plural.trim();
                draft.symbol = symbol.trim();
                draft.icon = icon.trim();
                draft.decimals = decimals;
                draft.format = format;
                draft.compactFormat = compactFormat;
                draft.aliases = aliases.stream().map(alias -> alias.trim().toLowerCase(java.util.Locale.ROOT)
                        .replace("/", "")).distinct().toList();
                draft.start = start.max(BigDecimal.ZERO);
                draft.max = max.signum() <= 0 ? BigDecimal.valueOf(-1) : max;
                draft.permission = permission.trim();
                draft.availableOn = availableOn.stream().map(String::trim).filter(name -> !name.isEmpty()).distinct().toList();
                draft.transferable = transferable;
                draft.minimumTransfer = minimumTransfer.max(BigDecimal.ZERO);
                draft.transferTaxPercent = transferTaxPercent;
                draft.exchangeable = exchangeable;
                draft.rates = CurrencyRow.encodeRates(CurrencyRow.decodeRates(rates));
                draft.leaderboard = leaderboard;
                draft.commands = commands;
                draft.payConfirmAbove = payConfirmAbove.max(BigDecimal.ZERO);
                draft.banknotes = banknotes;
                draft.interestRate = interestRate;
                draft.interestInterval = interestInterval.toSeconds();
                draft.interestMax = interestMax.max(BigDecimal.ZERO);
                draft.interestOffline = interestOffline;
            });
        }
    }

    static final class Store implements EntryStore<CurrencyEdit> {

        @Override
        public @NotNull Map<String, CurrencyEdit> entries() {
            Map<String, CurrencyEdit> entries = new LinkedHashMap<>();
            CurrencyStore store = StoredEconomy.store();
            if (store != null) store.all().forEach(row -> entries.put(row.id(), new CurrencyEdit(row)));
            return entries;
        }

        @Override
        public @NotNull List<String> check(@NotNull String id, @NotNull CurrencyEdit value, boolean created) {
            List<String> problems = new ArrayList<>();
            CurrencyStore store = StoredEconomy.store();
            if (store == null) return List.of("the economy is still starting; try again in a moment");
            CurrencyRow current = store.get(id).orElse(null);
            if (!created && current != null && value.equals(new CurrencyEdit(current))) return List.of();
            if (created) {
                if (!ID.matcher(id).matches()) problems.add("the id may only hold lowercase letters, digits and _, up to 32");
                if (value.kind() == CurrencyRow.Kind.ITEM) {
                    problems.add("an item currency is made in game from its item: /economyadmin");
                }
            } else if (current != null && value.kind() != current.kind()) {
                problems.add("kind: a currency keeps the kind it was created with");
            }
            int lowest = value.kind() == CurrencyRow.Kind.DISPLAY ? -1 : 0;
            if (value.decimals() < lowest || value.decimals() > 8) problems.add("decimals: from " + lowest + " to 8");
            for (String alias : value.aliases()) {
                String clean = alias.trim().toLowerCase(java.util.Locale.ROOT).replace("/", "");
                if (!ALIAS.matcher(clean).matches()) problems.add("aliases: '" + alias + "' may only hold letters, digits and _, up to 32");
            }
            percent("transfer-tax-percent", value.transferTaxPercent(), problems);
            percent("interest-rate", value.interestRate(), problems);
            if (value.interestInterval() == null || value.interestInterval().toSeconds() < 60) {
                problems.add("interest-interval: at least one minute");
            }
            for (BigDecimal amount : new BigDecimal[]{value.start(), value.max(), value.minimumTransfer(),
                    value.payConfirmAbove(), value.interestMax()}) {
                if (amount == null) problems.add("every amount needs a number");
            }
            try {
                CurrencyRow.decodeRates(value.rates()).keySet().forEach(other -> {
                    if (other.equals(id)) problems.add("rates: a currency has no rate to itself");
                });
            } catch (IllegalArgumentException unreadable) {
                problems.add("rates: " + unreadable.getMessage());
            }
            return problems;
        }

        @Override
        public @NotNull CompletableFuture<Void> save(@NotNull String id, @NotNull CurrencyEdit value, boolean created) {
            CurrencyStore store = Objects.requireNonNull(StoredEconomy.store(), "economy not running");
            CurrencyRow base = store.get(id).orElseGet(() -> CurrencyRow.blank(id, value.kind(),
                    store.all().stream().mapToInt(CurrencyRow::sortOrder).max().orElse(-1) + 1));
            CompletableFuture<Void> written = store.save(value.apply(base));
            StoredEconomy.changed(written);
            return written;
        }

        @Override
        public @NotNull CompletableFuture<Void> delete(@NotNull String id) {
            CurrencyStore store = Objects.requireNonNull(StoredEconomy.store(), "economy not running");
            CompletableFuture<Void> written = store.delete(id).thenApply(ignored -> null);
            // The same as /economyadmin: Vault never points at a currency that is gone.
            if (id.equals(store.settings().vaultProvide())) {
                written = CompletableFuture.allOf(written, store.save(store.settings().withVaultProvide("")));
            }
            StoredEconomy.changed(written);
            return written;
        }
    }

    /** What only the game sets, per currency: the scope, and an item currency's item. */
    private static Map<String, Map<String, String>> readOnly() {
        Map<String, Map<String, String>> facts = new LinkedHashMap<>();
        CurrencyStore store = StoredEconomy.store();
        if (store == null) return facts;
        for (CurrencyRow row : store.all()) {
            Map<String, String> fact = new LinkedHashMap<>();
            if (row.kind() == CurrencyRow.Kind.STORED) fact.put("scope", row.scopeKind().name());
            if (row.kind() == CurrencyRow.Kind.ITEM) fact.put("item", text(row.item()));
            if (!fact.isEmpty()) facts.put(row.id(), fact);
        }
        return facts;
    }

    private static void percent(String field, double value, List<String> problems) {
        if (value < 0 || value > 100) problems.add(field + ": from 0 to 100");
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static List<String> list(List<String> value) {
        return value == null ? List.of() : List.copyOf(value);
    }

    private static BigDecimal zero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
