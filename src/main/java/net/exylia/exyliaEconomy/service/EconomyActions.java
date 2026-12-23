package net.exylia.exyliaEconomy.service;

import net.exylia.exyliaEconomy.api.event.EconomyExchangeEvent;
import net.exylia.exyliaEconomy.api.event.EconomyPayEvent;
import net.exylia.exyliaEconomy.database.CurrencyRow;
import net.exylia.exyliaEconomy.config.EconomyMessages;
import net.exylia.exyliaEconomy.ExyliaEconomy;
import net.exylia.lib.text.Values;
import net.exylia.exyliaEconomy.manager.Claims;
import net.exylia.exyliaEconomy.manager.CurrencyStore;
import net.exylia.exyliaEconomy.manager.PlayerFlags;
import net.exylia.exyliaEconomy.manager.StoredEconomy;
import net.exylia.exyliaEconomy.manager.VaultBridge;
import net.exylia.exyliaEconomy.menu.HistoryMenu;
import net.exylia.exyliaEconomy.menu.TopMenu;
import net.exylia.exyliaEconomy.menu.WalletMenu;
import net.exylia.exyliaEconomy.model.CurrencyRules;
import net.exylia.exyliaEconomy.model.LedgerEntry;
import net.exylia.exyliaEconomy.Permissions;
import net.exylia.lib.economy.CurrencyInfo;
import net.exylia.lib.economy.CurrencyKind;
import net.exylia.lib.economy.Economy;
import net.exylia.lib.economy.EconomyResponse;
import net.exylia.lib.economy.Transaction;
import net.exylia.lib.economy.TransferResult;
import net.exylia.lib.format.Formats;
import net.exylia.lib.log.Logs;
import net.exylia.lib.player.ExyliaPlayer;
import net.exylia.lib.player.ExyliaPlayers;
import net.exylia.lib.util.Cooldowns;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What the economy commands do, whichever spelling reached them.
 *
 * <p>{@code /economy pay} and {@code /coins pay} both end here, so the rules
 * — who may use a currency, the least that may be sent, the tax — are applied
 * once. {@link StoredEconomy} keeps the balances and the rules; this is the part that
 * talks to players.
 */
public final class EconomyActions {

    private static final Duration PAY_COOLDOWN = Duration.ofSeconds(1);
    /** The imports running now, {@code from>into}. */
    private static final Set<String> IMPORTING = ConcurrentHashMap.newKeySet();

    private static EconomyMessages text() {
        return EconomyMessages.get();
    }

    /** The currency an argument names, or the default when it names none. */
    public static Optional<String> currency(@Nullable String id) {
        boolean typed = id != null && !id.isBlank();
        String clean = typed ? Economy.canonical(id.trim().toLowerCase(Locale.ROOT)) : Economy.defaultId();
        if (typed && !Economy.currencies().contains(clean)) return Optional.empty();
        // 'vault' is a stored currency of ours while one serves Vault: name that one,
        // so its kind, banknotes, confirm threshold and leaderboard all apply.
        if (!clean.equals("vault")) return Optional.of(clean);
        return Optional.of(StoredEconomy.rules(clean).map(CurrencyRules::id).orElse(clean));
    }

    // ----------------------------------------------------------- questions

    public void balance(CommandSender sender, @Nullable String currencyId, @Nullable String targetName) {
        String currency = resolved(sender, currencyId);
        if (currency == null) return;
        CurrencyInfo info = Economy.info(currency);
        if (targetName == null || targetName.isBlank()) {
            if (!(sender instanceof Player self)) {
                ExyliaEconomy.getInstance().getMessages().send(sender, text().playerRequired(), Values.of().put("command", "economy balance"));
                return;
            }
            ExyliaEconomy.getInstance().getMessages().send(sender, text().balance(), Values.of().put("currency", info.namePlural())
                    .put("amount", info.format(Economy.of(currency).balance(self.getUniqueId()))));
            return;
        }
        if (!sender.hasPermission(Permissions.OTHERS)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, EconomyMessages.get().permissionDenied());
            return;
        }
        ExyliaPlayers.then(sender, targetName, found -> later(Economy.of(currency).balanceLater(found.id()),
                amount -> ExyliaEconomy.getInstance().getMessages().send(sender, text().balanceOther(),
                        Values.of().put("player", found.name()).put("currency", info.namePlural())
                                .put("amount", info.format(amount)))));
    }

    /**
     * Somebody's every balance.
     *
     * <p>A player gets the screen, because six currencies are six lines of
     * scrollback and nothing to click; the console gets the lines, because
     * there is nothing to open there.
     */
    public void wallet(CommandSender sender, @Nullable String targetName) {
        Consumer<ExyliaPlayer> show = found -> {
            if (sender instanceof Player viewer) {
                WalletMenu.open(viewer, found);
                return;
            }
            List<String> ids = new ArrayList<>();
            List<CompletableFuture<BigDecimal>> reads = new ArrayList<>();
            for (String currency : Economy.ordered()) {
                if (!Economy.canUse(sender, currency)) continue;
                ids.add(currency);
                reads.add(WalletMenu.read(currency, found));
            }
            // Every balance first, then the whole wallet at once: a wallet
            // drawn line by line as reads land is a wallet in no order.
            CompletableFuture.allOf(reads.toArray(new CompletableFuture[0])).thenRun(() ->
                    ExyliaEconomy.getInstance().getTasks().run(() -> {
                        ExyliaEconomy.getInstance().getMessages().send(sender, text().walletHeader(), Values.of().put("player", found.name()));
                        for (int line = 0; line < ids.size(); line++) {
                            BigDecimal amount = reads.get(line).join();
                            if (amount == null) continue;
                            CurrencyInfo info = Economy.info(ids.get(line));
                            ExyliaEconomy.getInstance().getMessages().send(sender, text().walletLine(), Values.of()
                                    .put("currency", info.namePlural())
                                    .put("amount", info.format(amount)));
                        }
                    }));
        };
        if (targetName == null || targetName.isBlank()) {
            if (sender instanceof Player self) show.accept(ExyliaPlayers.of(self));
            else ExyliaEconomy.getInstance().getMessages().send(sender, text().playerRequired(), Values.of().put("command", "economy wallet"));
            return;
        }
        if (!sender.hasPermission(Permissions.OTHERS)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, EconomyMessages.get().permissionDenied());
            return;
        }
        ExyliaPlayers.then(sender, targetName, show);
    }

    public void currencies(CommandSender sender) {
        ExyliaEconomy.getInstance().getMessages().send(sender, text().currenciesHeader());
        for (String currency : Economy.ordered()) {
            CurrencyInfo info = Economy.info(currency);
            ExyliaEconomy.getInstance().getMessages().send(sender, text().currenciesLine(), Values.of().put("id", currency)
                    .put("currency", info.namePlural())
                    .put("kind", kindLabel(currency)));
        }
    }

    public void top(CommandSender sender, @Nullable String currencyId, int page) {
        String currency = resolved(sender, currencyId);
        if (currency == null || !allowed(sender, Permissions.TOP, currency)) return;
        CurrencyInfo info = Economy.info(currency);
        // Only a stored currency with its leaderboard on is ranked: anything
        // else would read as an empty board, as if nobody had any.
        if (!StoredEconomy.rules(currency).map(CurrencyRules::leaderboard).orElse(false)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().topDisabled(), Values.of().put("currency", info.namePlural()));
            return;
        }
        if (sender instanceof Player viewer) {
            TopMenu.open(viewer, currency);
            return;
        }
        int size = 10;
        int from = Math.max(0, page - 1) * size;
        StoredEconomy.topLater(currency, from + size).thenAccept(entries ->
                ExyliaEconomy.getInstance().getTasks().run(() -> {
                    ExyliaEconomy.getInstance().getMessages().send(sender, text().topHeader(), Values.of().put("currency", info.namePlural()).put("page", page));
                    ExyliaEconomy.getInstance().getMessages().send(sender, text().topTotal(), Values.of().put("total", info.format(StoredEconomy.total(currency))));
                    if (entries.size() <= from) {
                        ExyliaEconomy.getInstance().getMessages().send(sender, text().topEmpty());
                        return;
                    }
                    for (StoredEconomy.TopEntry entry : entries.subList(from, entries.size())) {
                        ExyliaEconomy.getInstance().getMessages().send(sender, text().topLine(), Values.of().put("position", entry.position())
                                .put("player", entry.name()).put("amount", info.format(entry.amount())));
                    }
                }));
    }

    public void history(CommandSender sender, @Nullable String currencyId, @Nullable String targetName) {
        String currency = resolved(sender, currencyId);
        if (currency == null || !allowed(sender, Permissions.HISTORY, currency)) return;
        CurrencyInfo info = Economy.info(currency);
        Consumer<ExyliaPlayer> show = found -> {
            if (sender instanceof Player viewer) {
                HistoryMenu.open(viewer, currency, found);
                return;
            }
            StoredEconomy.history(currency, found.id(), 15)
                .thenAccept(lines -> ExyliaEconomy.getInstance().getTasks().run(() -> {
                    ExyliaEconomy.getInstance().getMessages().send(sender, text().historyHeader(),
                            Values.of().put("currency", info.namePlural()).put("player", found.name()));
                    if (lines.isEmpty()) {
                        ExyliaEconomy.getInstance().getMessages().send(sender, text().historyEmpty());
                        return;
                    }
                    for (LedgerEntry line : lines) {
                        String delta = (line.isDeposit() ? "{success}+" : "{error}-") + info.format(line.delta().abs());
                        ExyliaEconomy.getInstance().getMessages().send(sender, text().historyLine(), Values.of()
                                .put("date", Formats.relative(line.at())).put("delta", delta)
                                .put("reason", reasonLabel(line.reason())).put("balance", info.format(line.balanceAfter())));
                    }
                }));
        };
        if (targetName == null || targetName.isBlank()) {
            if (sender instanceof Player self) show.accept(ExyliaPlayers.of(self));
            else ExyliaEconomy.getInstance().getMessages().send(sender, text().playerRequired(), Values.of().put("command", "economy history"));
            return;
        }
        if (!sender.hasPermission(Permissions.OTHERS)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, EconomyMessages.get().permissionDenied());
            return;
        }
        ExyliaPlayers.then(sender, targetName, show);
    }

    // ------------------------------------------------------------- players

    public void pay(Player sender, @Nullable String currencyId, String targetName, String typedAmount) {
        pay(sender, currencyId, targetName, typedAmount, false);
    }

    /**
     * @param confirmed whether the command ended in {@code confirm}: what a payment above the
     *                  confirmation amount needs, matching the question it was asked
     */
    public void pay(Player sender, @Nullable String currencyId, String targetName, String typedAmount,
                    boolean confirmed) {
        String currency = resolved(sender, currencyId);
        if (currency == null || !allowed(sender, Permissions.PAY, currency)) return;
        CurrencyInfo info = Economy.info(currency);
        BigDecimal amount = amount(typedAmount);
        if (amount == null) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().invalidAmount());
            return;
        }
        CurrencyRules rules = StoredEconomy.rules(currency).orElse(null);
        if (rules != null && !rules.transferable()) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().payDisabled(), Values.of().put("currency", info.namePlural()));
            return;
        }
        if (rules != null && amount.compareTo(rules.minimumTransfer()) < 0) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().payMinimum(), Values.of().put("amount", info.format(rules.minimumTransfer())));
            return;
        }
        if (StoredEconomy.loading(sender.getUniqueId(), currency)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().stillLoading());
            return;
        }
        ExyliaPlayers.then(sender, targetName, found -> {
            if (found.id().equals(sender.getUniqueId())) {
                ExyliaEconomy.getInstance().getMessages().send(sender, text().paySelf());
                return;
            }
            // Read where it is kept, not remembered: a toggle on another server applies here at once.
            PlayerFlags flags = StoredEconomy.flags();
            CompletableFuture<Boolean> off = flags == null || sender.hasPermission(Permissions.PAYTOGGLE_BYPASS)
                    ? CompletableFuture.completedFuture(false) : flags.has(found.id(), PlayerFlags.PAY_OFF);
            off.whenComplete((refuses, failure) -> ExyliaEconomy.getInstance().getTasks().runAtEntity(sender, () -> {
                if (failure != null) {
                    ExyliaEconomy.getInstance().getMessages().send(sender, text().payToggleFailed());
                } else if (refuses) {
                    ExyliaEconomy.getInstance().getMessages().send(sender, text().payDisabledTarget(), Values.of().put("player", found.name()));
                } else {
                    transfer(sender, currency, info, rules, found, amount, confirmed);
                }
            }));
        });
    }

    private void transfer(Player sender, String currency, CurrencyInfo info, @Nullable CurrencyRules rules,
                          ExyliaPlayer found, BigDecimal amount, boolean confirmed) {
        BigDecimal tax = rules == null ? BigDecimal.ZERO
                : rules.tax(amount, Permissions.transferTaxPercent(sender, currency, rules.transferTaxPercent()));
        Economy.CurrencyView view = Economy.of(currency);
        BigDecimal above = StoredEconomy.row(currency).map(CurrencyRow::confirmAbove).orElse(null);
        if (above != null && amount.compareTo(above) > 0) {
            String who = sender.getUniqueId().toString();
            String what = "pay|" + found.id() + "|" + currency + "|" + Confirmations.amount(amount);
            // A confirm dropped by the cooldown below must not use the question up first.
            if (confirmed && Cooldowns.isActive(sender, "exyliaeconomy:pay:" + found.id())) return;
            if (confirmed && !Confirmations.confirm(who, what, System.currentTimeMillis())) {
                ExyliaEconomy.getInstance().getMessages().send(sender, text().confirmExpired());
                return;
            }
            if (!confirmed) {
                // Never ask about a payment that would be refused anyway.
                if (!view.has(sender.getUniqueId(), amount.add(tax))) {
                    notEnough(sender, info, amount.add(tax).subtract(view.balance(sender.getUniqueId())));
                    return;
                }
                Confirmations.ask(who, what, System.currentTimeMillis());
                ExyliaEconomy.getInstance().getMessages().send(sender, text().payConfirm(), Values.of().put("player", found.name())
                        .put("amount", info.format(amount))
                        .put("command", "/pay " + found.name() + " " + amount.toPlainString() + " " + currency + " confirm"));
                return;
            }
        }
        // One payment a second to the same player, dropped silently past
        // that: the minimum amount sent in a loop is a chat flood for the
        // receiver, and a "slow down" line per attempt would be one for
        // the sender.
        if (!Cooldowns.tryStart(sender, "exyliaeconomy:pay:" + found.id(), PAY_COOLDOWN)) {
            return;
        }
        if (!view.has(sender.getUniqueId(), amount.add(tax))) {
            notEnough(sender, info, amount.add(tax).subtract(view.balance(sender.getUniqueId())));
            return;
        }
        EconomyPayEvent event = new EconomyPayEvent(sender, found.id(), found.name(), currency, amount, tax);
        if (!event.callEvent()) {
            ExyliaEconomy.getInstance().getMessages().send(sender, event.cancelMessage() == null ? text().payCancelled() : event.cancelMessage());
            return;
        }
        if (tax.signum() > 0 && !view.withdraw(sender.getUniqueId(), tax,
                Transaction.of("pay:tax").by(sender.getUniqueId())).isSuccess()) {
            notEnough(sender, info, tax);
            return;
        }
        TransferResult result = view.transfer(sender.getUniqueId(), found.id(), amount,
                Transaction.of("pay").by(sender.getUniqueId()));
        if (!result.isSuccess()) {
            if (tax.signum() > 0) view.deposit(sender.getUniqueId(), tax, Transaction.of("pay:tax-refund"));
            switch (result.type()) {
                case INSUFFICIENT_FUNDS -> notEnough(sender, info,
                        amount.add(tax).subtract(view.balance(sender.getUniqueId())).max(BigDecimal.ZERO));
                case INVALID_AMOUNT -> ExyliaEconomy.getInstance().getMessages().send(sender, text().invalidAmount());
                case NOT_AVAILABLE -> ExyliaEconomy.getInstance().getMessages().send(sender, text().notAvailable(), Values.of().put("currency", info.namePlural()));
                // The receiver's ceiling, or anything else the currency
                // refused: its own words, never a "you need more".
                default -> ExyliaEconomy.getInstance().getMessages().send(sender, text().refused(), Values.of().put("reason",
                        result.message() == null ? text().payRefused() : result.message()));
            }
            return;
        }
        log("pay", sender, found, Logs.money(currency, amount));
        net.exylia.lib.objectives.Objectives.fire(sender, "exylia:economy:pay", String.valueOf(currency).toLowerCase(java.util.Locale.ROOT), 1);
        ExyliaEconomy.getInstance().getMessages().send(sender, tax.signum() > 0 ? text().paidTaxed() : text().paid(), Values.of()
                .put("player", found.name()).put("amount", info.format(amount)).put("tax", info.format(tax)));
        Player receiver = found.here();
        if (receiver != null) {
            ExyliaEconomy.getInstance().getMessages().send(receiver, text().received(), Values.of().put("player", sender.getName())
                    .put("amount", info.format(amount)));
        } else if (!found.isConnected()) {
            // Somebody playing on another server is paid there now; the notice is for whoever was away.
            ExyliaEconomy.getInstance().getPayNotices().record(found.id(), sender, currency, amount);
        }
    }

    /** Whether the sender holds a feature's node, telling them when they do not. */
    public static boolean allowed(CommandSender sender, String node) {
        if (sender.hasPermission(node)) return true;
        ExyliaEconomy.getInstance().getMessages().send(sender, EconomyMessages.get().permissionDenied());
        return false;
    }

    /** Whether the sender may use a feature in this currency ({@link Permissions#allowedIn}), telling them when not. */
    public static boolean allowed(CommandSender sender, String node, String currency) {
        if (Permissions.allowedIn(sender, node, currency)) return true;
        ExyliaEconomy.getInstance().getMessages().send(sender, EconomyMessages.get().permissionDenied());
        return false;
    }

    static void notEnough(CommandSender sender, CurrencyInfo info, BigDecimal missing) {
        ExyliaEconomy.getInstance().getMessages().send(sender, text().notEnough(), Values.of().put("currency", info.namePlural())
                .put("amount", info.format(missing)));
    }

    /** Turns the sender's incoming payments off, or back on, on every server. */
    public void payToggle(Player sender) {
        PlayerFlags flags = StoredEconomy.flags();
        if (flags == null) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().economyOff());
            return;
        }
        UUID id = sender.getUniqueId();
        flags.has(id, PlayerFlags.PAY_OFF)
                .thenCompose(off -> flags.set(id, PlayerFlags.PAY_OFF, !off).thenApply(ignored -> !off))
                .whenComplete((nowOff, failure) -> ExyliaEconomy.getInstance().getTasks().runAtEntity(sender, () -> {
                    if (failure != null) ExyliaEconomy.getInstance().getMessages().send(sender, text().payToggleFailed());
                    else ExyliaEconomy.getInstance().getMessages().send(sender, nowOff ? text().payToggleOff() : text().payToggleOn());
                }));
    }

    public void exchange(Player sender, @Nullable String fromId, String toId, String typedAmount) {
        String from = resolved(sender, fromId);
        if (from == null || !allowed(sender, Permissions.EXCHANGE, from)) return;
        BigDecimal amount = amount(typedAmount);
        if (amount == null) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().invalidAmount());
            return;
        }
        // Whoever may not use the target may not be paid in it either. An id
        // that is no currency is left to the exchange, which says so.
        String to = currency(toId).orElse(null);
        if (to != null && !Economy.canUse(sender, to)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().noPermission(), Values.of().put("currency", Economy.info(to).namePlural()));
            return;
        }
        if (to != null && !allowed(sender, Permissions.EXCHANGE, to)) return;
        if (StoredEconomy.loading(sender.getUniqueId(), from)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().stillLoading());
            return;
        }
        EconomyExchangeEvent event = new EconomyExchangeEvent(sender, from, toId, amount);
        if (!event.callEvent()) {
            ExyliaEconomy.getInstance().getMessages().send(sender, event.cancelMessage() == null ? text().exchangeCancelled() : event.cancelMessage());
            return;
        }
        StoredEconomy.Exchange exchange = StoredEconomy.exchange(sender.getUniqueId(), from, toId, amount);
        EconomyResponse response = exchange.response();
        if (!response.isSuccess()) {
            if (response.type() == EconomyResponse.Type.INSUFFICIENT_FUNDS) {
                ExyliaEconomy.getInstance().getMessages().send(sender, text().notEnough(), Values.of().put("currency", Economy.info(from).namePlural())
                        .put("amount", Economy.info(from).format(response.shortfall())));
                return;
            }
            ExyliaEconomy.getInstance().getMessages().send(sender, text().exchangeFailed(), Values.of().put("reason", String.valueOf(response.message())));
            return;
        }
        ExyliaEconomy.getInstance().getMessages().send(sender, text().exchanged(), Values.of().put("from", Economy.info(from).format(exchange.taken()))
                .put("to", Economy.format(toId, response.amount())));
    }

    // --------------------------------------------------------------- admin

    public void give(CommandSender sender, @Nullable String currencyId, String targetName, String typedAmount) {
        give(sender, currencyId, targetName, typedAmount, null);
    }

    /**
     * {@code give}, applied exactly once per order on the whole network when {@code orderId} is set:
     * a store that runs the command again (a timeout, a restart, a crash) is told it was already applied.
     */
    public void give(CommandSender sender, @Nullable String currencyId, String targetName, String typedAmount,
                     @Nullable String orderId) {
        String key = orderKey(sender, orderId);
        if (orderId != null && key == null) return;
        String reason = key != null ? ORDER_REASON + key : commandReason(sender, "admin:give");
        adminOp(sender, "give", currencyId, targetName, typedAmount, (currency, found, amount) -> once(sender, key, "give", currency,
                found, amount, true, Transaction.of(reason).by(initiator(sender)), response -> {
            CurrencyInfo info = Economy.info(currency);
            if (!response.isSuccess()) {
                refused(sender, response, info);
                return;
            }
            log("give", sender, found, "+" + Logs.money(currency, amount));
            if (queues(found, currency)) {
                queued(sender, found, "{success}+" + info.format(amount));
                return;
            }
            ExyliaEconomy.getInstance().getMessages().send(sender, text().given(), Values.of().put("player", found.name())
                    .put("amount", info.format(amount)).put("balance", info.format(response.balance())));
            Player target = found.here();
            if (target != null) ExyliaEconomy.getInstance().getMessages().send(target, text().givenNotify(), Values.of().put("amount", info.format(amount)));
        }));
    }

    public void take(CommandSender sender, @Nullable String currencyId, String targetName, String typedAmount) {
        take(sender, currencyId, targetName, typedAmount, null);
    }

    /** {@code take}, applied exactly once per order when {@code orderId} is set: a refund or chargeback. */
    public void take(CommandSender sender, @Nullable String currencyId, String targetName, String typedAmount,
                     @Nullable String orderId) {
        String key = orderKey(sender, orderId);
        if (orderId != null && key == null) return;
        String reason = key != null ? ORDER_REASON + key : commandReason(sender, "admin:take");
        adminOp(sender, "take", currencyId, targetName, typedAmount, (currency, found, amount) -> once(sender, key, "take", currency,
                found, amount, false, Transaction.of(reason).by(initiator(sender)), response -> {
            CurrencyInfo info = Economy.info(currency);
            if (!response.isSuccess()) {
                if (response.type() == EconomyResponse.Type.INSUFFICIENT_FUNDS) {
                    ExyliaEconomy.getInstance().getMessages().send(sender, text().notEnough(), Values.of().put("currency", info.namePlural())
                            .put("amount", info.format(response.shortfall())));
                } else if (StoredEconomy.loading(found.id(), currency)) {
                    ExyliaEconomy.getInstance().getMessages().send(sender, text().stillLoading());
                } else {
                    refused(sender, response, info);
                }
                return;
            }
            log("take", sender, found, "-" + Logs.money(currency, amount));
            if (queues(found, currency)) {
                queued(sender, found, "{error}-" + info.format(amount));
                return;
            }
            ExyliaEconomy.getInstance().getMessages().send(sender, text().taken(), Values.of().put("player", found.name())
                    .put("amount", info.format(amount)).put("balance", info.format(response.balance())));
            Player target = found.here();
            if (target != null) ExyliaEconomy.getInstance().getMessages().send(target, text().takenNotify(), Values.of().put("amount", info.format(amount)));
        }));
    }

    /** The ledger reason of a change made for a store order: {@code store:<order>}. */
    static final String ORDER_REASON = "store:";

    /** What an order id may be: short enough to fit the ledger reason, nothing a command would split. */
    private static final java.util.regex.Pattern ORDER_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_.:-]{1,48}");

    /** An order id as it is claimed and filed, lower-cased like the reason it lands in; {@code null} when unusable. */
    static @Nullable String orderKey(@Nullable String typed) {
        return typed != null && ORDER_ID.matcher(typed).matches() ? typed.toLowerCase(Locale.ROOT) : null;
    }

    /** {@link #orderKey(String)}, telling the sender when a typed id is refused. */
    private static @Nullable String orderKey(CommandSender sender, @Nullable String typed) {
        if (typed == null) return null;
        String key = orderKey(typed);
        if (key == null) ExyliaEconomy.getInstance().getMessages().send(sender, text().orderInvalid(), Values.of().put("id", typed));
        return key;
    }

    /**
     * The claim an order holds: one per action and currency, so a package that gives coins and
     * gems under the same order id pays both, and a refund under it is not mistaken for the sale.
     */
    static String orderClaim(String action, String currency, String key) {
        return "order|" + action + "|" + currency + "|" + key;
    }

    /**
     * Makes a give or take, and answers with what the currency said.
     *
     * <p>Without an order it is the plain change. For an order on a currency this plugin stores,
     * the order's claim commits with the money (the balance and its ledger line, or the queued row
     * for a player held elsewhere), so a retried command after any crash pays once or says it was
     * already applied. Another plugin's currency cannot share that commit: its order is claimed
     * first and the claim given back when the change is refused, so a crash in between leaves it
     * claimed and unpaid, never paid twice.
     */
    private static void once(CommandSender sender, @Nullable String key, String action, String currency,
                             ExyliaPlayer found, BigDecimal amount, boolean deposit, Transaction transaction,
                             Consumer<EconomyResponse> then) {
        Supplier<EconomyResponse> plain = () -> deposit
                ? Economy.of(currency).deposit(found.id(), amount, transaction)
                : Economy.of(currency).withdraw(found.id(), amount, transaction);
        if (key == null) {
            if (deposit) then.accept(plain.get());
            else onOwner(sender, currency, found, plain, then);
            return;
        }
        var tasks = ExyliaEconomy.getInstance().getTasks();
        String claim = orderClaim(action, currency, key);
        Consumer<Runnable> back = answer -> {
            if (sender instanceof Player player) tasks.runAtEntity(player, answer);
            else tasks.run(answer);
        };
        if (StoredEconomy.stores(currency)) {
            StoredEconomy.once(currency, found.id(), amount, deposit, transaction, claim)
                    .whenComplete((response, failure) -> back.accept(() -> {
                        if (failure != null) {
                            ExyliaEconomy.getInstance().getDebug().error("Economy: order " + key
                                    + " could not be applied, or whether it was is unknown; running it again is safe.", failure);
                            ExyliaEconomy.getInstance().getMessages().send(sender, text().ledgerFailed());
                        } else if (response.isAlreadyApplied()) {
                            ExyliaEconomy.getInstance().getMessages().send(sender, text().orderApplied(), Values.of().put("id", key));
                        } else {
                            then.accept(response);
                        }
                    }));
            return;
        }
        Claims claims = new Claims(ExyliaEconomy.getInstance().getPlugin());
        claims.claim(claim, 0).whenComplete((won, failure) -> back.accept(() -> {
            if (failure != null) {
                ExyliaEconomy.getInstance().getDebug().error("Economy: order " + key + " could not be claimed.", failure);
                ExyliaEconomy.getInstance().getMessages().send(sender, text().ledgerFailed());
            } else if (!won) {
                ExyliaEconomy.getInstance().getMessages().send(sender, text().orderApplied(), Values.of().put("id", key));
            } else {
                Consumer<EconomyResponse> released = response -> {
                    if (!response.isSuccess()) claims.release(claim);
                    then.accept(response);
                };
                if (deposit) released.accept(plain.get());
                else onOwner(sender, currency, found, plain, released);
            }
        }));
    }

    /**
     * Gives an amount to every player on this server, asking first.
     *
     * <p>One deposit per player through the currency, as {@code give} does, so each lands in
     * their ledger and fires its own change. A player who may not use the currency, or whose
     * deposit is refused (their ceiling), is skipped and counted.
     */
    public void giveAll(CommandSender sender, @Nullable String currencyId, String typedAmount, boolean confirmed) {
        String currency = changeable(sender, "give", currencyId);
        if (currency == null) return;
        BigDecimal amount = amount(typedAmount);
        if (amount == null) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().invalidAmount());
            return;
        }
        CurrencyInfo info = Economy.info(currency);
        List<Player> online = List.copyOf(Bukkit.getOnlinePlayers());
        if (online.isEmpty()) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().giveAllNobody());
            return;
        }
        UUID initiator = initiator(sender);
        String who = confirmKey(sender);
        String what = "giveall|" + currency + "|" + Confirmations.amount(amount);
        if (!confirmed) {
            Confirmations.ask(who, what, System.currentTimeMillis());
            ExyliaEconomy.getInstance().getMessages().send(sender, text().giveAllConfirm(), Values.of().put("amount", info.format(amount))
                    .put("count", online.size())
                    .put("command", "/economyadmin giveall " + currency + " " + amount.toPlainString() + " confirm"));
            return;
        }
        if (!Confirmations.confirm(who, what, System.currentTimeMillis())) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().confirmExpired());
            return;
        }
        Transaction transaction = Transaction.of("admin:giveall").by(initiator);
        int given = 0;
        for (Player player : online) {
            if (!player.isOnline() || !Economy.canUse(player, currency)
                    || !Economy.of(currency).deposit(player.getUniqueId(), amount, transaction).isSuccess()) {
                continue;
            }
            given++;
            ExyliaEconomy.getInstance().getMessages().send(player, text().givenNotify(), Values.of().put("amount", info.format(amount)));
        }
        if (given > 0) log("giveall", sender, null, "+" + Logs.money(currency, amount) + " to " + given + " online players");
        ExyliaEconomy.getInstance().getMessages().send(sender, text().giveAllDone(), Values.of().put("amount", info.format(amount))
                .put("count", given).put("skipped", online.size() - given));
    }

    public void set(CommandSender sender, @Nullable String currencyId, String targetName, String typedAmount) {
        String currency = changeable(sender, "set", currencyId);
        if (currency == null) return;
        BigDecimal amount = "0".equals(typedAmount) ? BigDecimal.ZERO : amount(typedAmount);
        if (amount == null) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().invalidAmount());
            return;
        }
        ExyliaPlayers.then(sender, targetName, found -> {
            CurrencyInfo info = Economy.info(currency);
            onOwner(sender, currency, found, () -> Economy.of(currency)
                    .set(found.id(), amount, Transaction.of("admin:set").by(initiator(sender))), response -> {
                if (!response.isSuccess()) {
                    refused(sender, response, info);
                    return;
                }
                log("set", sender, found, "= " + Logs.money(currency, amount));
                if (queues(found, currency)) {
                    queued(sender, found, "{highlight}= " + info.format(amount));
                    return;
                }
                ExyliaEconomy.getInstance().getMessages().send(sender, text().set(), Values.of().put("player", found.name())
                        .put("currency", info.namePlural()).put("amount", info.format(response.balance())));
            });
        });
    }

    /** Puts a balance back to the currency's start, asking first like {@code giveall}. */
    public void reset(CommandSender sender, @Nullable String currencyId, String targetName, boolean confirmed) {
        String currency = changeable(sender, "reset", currencyId);
        if (currency == null) return;
        ExyliaPlayers.then(sender, targetName, found -> {
            BigDecimal start = StoredEconomy.rules(currency).map(CurrencyRules::start).orElse(BigDecimal.ZERO);
            CurrencyInfo info = Economy.info(currency);
            String who = confirmKey(sender);
            String what = "reset|" + found.id() + "|" + currency;
            if (!confirmed) {
                Confirmations.ask(who, what, System.currentTimeMillis());
                ExyliaEconomy.getInstance().getMessages().send(sender, text().resetConfirm(), Values.of()
                        .put("player", found.name()).put("currency", info.namePlural()).put("amount", info.format(start))
                        .put("command", "/economyadmin reset " + found.name() + " " + currency + " confirm"));
                return;
            }
            if (!Confirmations.confirm(who, what, System.currentTimeMillis())) {
                ExyliaEconomy.getInstance().getMessages().send(sender, text().confirmExpired());
                return;
            }
            onOwner(sender, currency, found, () -> Economy.of(currency)
                    .set(found.id(), start, Transaction.of("admin:reset").by(initiator(sender))), response -> {
                if (!response.isSuccess()) {
                    refused(sender, response, info);
                    return;
                }
                log("reset", sender, found, "= " + Logs.money(currency, start));
                if (queues(found, currency)) {
                    queued(sender, found, "{highlight}= " + info.format(start));
                    return;
                }
                ExyliaEconomy.getInstance().getMessages().send(sender, text().reset(), Values.of().put("player", found.name())
                        .put("currency", info.namePlural()));
            });
        });
    }

    /**
     * Copies every known player's balance from one currency into another.
     *
     * <p>Walks the server's own player list, because neither Vault nor
     * PlayerPoints can list balances: what has played here is what can be
     * imported. Each pair is remembered once a run finishes, and a second run
     * is refused unless the admin says {@code again}; even then nobody already
     * paid is paid twice.
     */
    public void importFrom(CommandSender sender, String fromId, String intoId, boolean again) {
        String from = currency(fromId).orElse(null);
        String into = currency(intoId).orElse(null);
        if (from == null || into == null || Economy.kind(into) != CurrencyKind.STORED) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().noCurrency(), Values.of().put("currency", from == null ? fromId : intoId));
            return;
        }
        CurrencyStore store = StoredEconomy.store();
        if (store == null) {
            ExyliaEconomy.getInstance().getMessages().send(sender, EconomyMessages.get().economyOff());
            return;
        }
        Values names = Values.of().put("from", Economy.info(from).namePlural())
                .put("currency", Economy.info(into).namePlural());
        // Both are canonical, so vault names the currency serving it: copying
        // a currency into itself would double every balance.
        if (from.equals(into)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().importSame(), names);
            return;
        }
        if (!again && store.settings().imported(from, into)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().importAlready(), names);
            return;
        }
        // A second run typed while this one reads is refused; one after it
        // skips whoever this one paid.
        String pair = from + ">" + into;
        if (!IMPORTING.add(pair)) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().importRunning(), names);
            return;
        }
        ExyliaEconomy.getInstance().getMessages().send(sender, text().importStarted(), names);
        List<UUID> players = Arrays.stream(Bukkit.getOfflinePlayers()).map(OfflinePlayer::getUniqueId).toList();
        StoredEconomy.importBalances(from, into, players, initiator(sender)).whenComplete((count, failure) ->
                ExyliaEconomy.getInstance().getTasks().run(() -> {
                    IMPORTING.remove(pair);
                    if (failure != null) {
                        ExyliaEconomy.getInstance().getDebug().error("Economy: the import from " + from + " into "
                                + into + " stopped.", failure);
                        ExyliaEconomy.getInstance().getMessages().send(sender, text().importFailed(), names);
                        return;
                    }
                    store.save(store.settings().withImport(from, into));
                    ExyliaEconomy.getInstance().getMessages().send(sender, text().importDone(), Values.of().put("count", count)
                            .put("currency", Economy.info(into).namePlural()));
                }));
    }

    // -------------------------------------------------------------- inside

    /**
     * Makes a change to somebody else's balance where the currency allows it.
     *
     * <p>An item or experience balance is the target's inventory, which only their own thread may
     * take from or count: run from the admin's thread the change is refused (or reads a stale
     * count), so it hops there first and answers back on the sender's. Every other currency, and a
     * target not on this server (whom the currency refuses itself), changes where it was asked.
     */
    private static void onOwner(CommandSender sender, String currency, ExyliaPlayer found,
                                Supplier<EconomyResponse> change, Consumer<EconomyResponse> then) {
        CurrencyKind kind = Economy.kind(currency);
        Player target = found.here();
        var tasks = ExyliaEconomy.getInstance().getTasks();
        if ((kind != CurrencyKind.ITEM && kind != CurrencyKind.EXPERIENCE) || target == null || tasks.isOwnedBy(target)) {
            then.accept(change.get());
            return;
        }
        tasks.runAtEntity(target, () -> {
            EconomyResponse response = change.get();
            if (sender instanceof Player player) tasks.runAtEntity(player, () -> then.accept(response));
            else tasks.run(() -> then.accept(response));
        }, () -> {
            EconomyResponse gone = EconomyResponse.notAvailable();
            if (sender instanceof Player player) tasks.runAtEntity(player, () -> then.accept(gone));
            else tasks.run(() -> then.accept(gone));
        });
    }

    private interface AdminOp {
        void run(String currency, ExyliaPlayer found, BigDecimal amount);
    }

    private void adminOp(CommandSender sender, String action, @Nullable String currencyId, String targetName,
                         String typedAmount, AdminOp op) {
        String currency = changeable(sender, action, currencyId);
        if (currency == null) return;
        BigDecimal amount = amount(typedAmount);
        if (amount == null) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().invalidAmount());
            return;
        }
        ExyliaPlayers.then(sender, targetName, found -> op.run(currency, found, amount));
    }

    /**
     * A typed amount, or {@code null} when it is not a positive one.
     *
     * <p>ExyliaLib's reading refuses exponents and anything past 30 whole
     * digits or 10 decimals; what a balance may actually hold is the
     * currency's to refuse, with its ceiling.
     */
    static @Nullable BigDecimal amount(@Nullable String typed) {
        return Economy.parseAmount(typed);
    }

    /** Why a change was refused, in the currency's own words when it gave any. */
    static void refused(CommandSender sender, EconomyResponse response, CurrencyInfo info) {
        if (response.type() == EconomyResponse.Type.FAILURE && response.message() != null) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().refused(), Values.of().put("reason", response.message()));
        } else if (response.type() == EconomyResponse.Type.INVALID_AMOUNT) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().invalidAmount());
        } else {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().notAvailable(), Values.of().put("currency", info.namePlural()));
        }
    }

    /** The currency asked for, when the sender may give, take or set it ({@link Permissions#canChange}). */
    private static @Nullable String changeable(CommandSender sender, String action, @Nullable String currencyId) {
        String currency = resolved(sender, currencyId);
        if (currency == null || Permissions.canChange(sender, action, currency)) return currency;
        ExyliaEconomy.getInstance().getMessages().send(sender, text().permissionDenied());
        return null;
    }

    /** The currency asked for, told to the sender when it cannot be used. */
    static @Nullable String resolved(CommandSender sender, @Nullable String currencyId) {
        Optional<String> currency = currency(currencyId);
        if (currency.isEmpty()) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().noCurrency(), Values.of().put("currency", currencyId == null ? "" : currencyId));
            return null;
        }
        if (!Economy.canUse(sender, currency.get())) {
            ExyliaEconomy.getInstance().getMessages().send(sender, text().noPermission(), Values.of().put("currency", Economy.info(currency.get()).namePlural()));
            return null;
        }
        return currency.get();
    }

    /**
     * Whether a change to this player lands now or waits for them to be seen.
     *
     * <p>A stored balance is owned by the server the player is on, so a change
     * made anywhere else is a queued row, not a new balance: the sender is
     * told that rather than shown a "now" that is the zero of a balance
     * nothing here holds.
     */
    private static boolean queues(ExyliaPlayer found, String currency) {
        return found.here() == null && Economy.kind(currency) == CurrencyKind.STORED;
    }

    /** One line in the staff log, written only once the change went through. */
    private static void log(String action, CommandSender actor, @Nullable ExyliaPlayer target, String detail) {
        Logs.of(ExyliaEconomy.getInstance().getPlugin()).record(action, actor, target, detail);
    }

    /** Tells the sender a change is waiting, with its sign so it reads right. */
    private static void queued(CommandSender sender, ExyliaPlayer found, String change) {
        ExyliaEconomy.getInstance().getMessages().send(sender, text().queued(), Values.of()
                .put("player", found.name()).put("amount", change));
    }

    /** A ledger reason as players read it: {@code shop:sell} is a shop sale. */
    public static String reasonLabel(String reason) {
        return text().label(text().reasons(), reason);
    }

    /** What kind of currency an id is, as players read it. */
    public static String kindLabel(String currency) {
        return text().label(text().kinds(), Economy.kind(currency).name().toLowerCase(Locale.ROOT));
    }

    /** Runs an answer on the server thread, whichever thread the read landed on. */
    private static void later(CompletableFuture<BigDecimal> read, Consumer<BigDecimal> show) {
        read.thenAccept(amount -> ExyliaEconomy.getInstance().getTasks().run(() -> show.accept(amount)));
    }

    /**
     * Whose open question a confirmation is: a player by id, the console as itself, and anything
     * else — a command block, a remote console — by what it is and its name or place, so two
     * senders never confirm each other's question.
     */
    static String confirmKey(CommandSender sender) {
        if (sender instanceof Player player) return player.getUniqueId().toString();
        if (sender instanceof org.bukkit.command.ConsoleCommandSender) return "console";
        if (sender instanceof org.bukkit.command.BlockCommandSender block) {
            org.bukkit.Location at = block.getBlock().getLocation();
            return "block:" + at.getWorld().getName() + ":" + at.getBlockX() + ":" + at.getBlockY() + ":" + at.getBlockZ();
        }
        return sender.getClass().getSimpleName() + ":" + sender.getName();
    }

    /**
     * {@code command:<plugin>} when another plugin ran the command from the console (a quest,
     * reward or crate paying with {@code eco give}), so the money is filed under that plugin;
     * {@code admin} otherwise. Read here, on the command's own thread, before any lookup hops off it.
     */
    static String commandReason(CommandSender sender, String admin) {
        if (sender instanceof Player) return admin;
        String plugin = VaultBridge.callingPlugin("exyliaeconomy");
        return plugin.isEmpty() ? admin : "command:" + plugin;
    }

    static @Nullable UUID initiator(CommandSender sender) {
        return sender instanceof Player player ? player.getUniqueId() : null;
    }

    /** The ids that get a command of their own, and their aliases. */
    public static List<CurrencyRules> withCommands() {
        List<CurrencyRules> out = new ArrayList<>();
        for (String id : Economy.ordered()) {
            StoredEconomy.rules(id).filter(rules -> rules.commands() && !rules.aliases().isEmpty()).ifPresent(out::add);
        }
        return out;
    }
}
