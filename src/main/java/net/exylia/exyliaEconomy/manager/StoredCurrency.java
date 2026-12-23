package net.exylia.exyliaEconomy.manager;

import net.exylia.lib.text.Values;
import net.exylia.exyliaEconomy.config.EconomyMessages;
import net.exylia.exyliaEconomy.database.PendingRow;
import net.exylia.exyliaEconomy.database.CurrencyRow;
import net.exylia.lib.economy.CurrencyInfo;
import net.exylia.lib.economy.CurrencyKind;
import net.exylia.lib.economy.CurrencyProvider;
import net.exylia.lib.economy.EconomyResponse;
import net.exylia.lib.economy.Transaction;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * A currency this plugin keeps itself.
 *
 * <h2>Who may write a balance</h2>
 * The server the player is on. Their balance is loaded into memory when they
 * join, every operation is applied to that number and written through, and
 * the number is dropped when they leave. A server they are not on never
 * touches the snapshot: it writes a {@link PendingRow} and the owner folds it
 * in. So a balance has one writer at a time, and the ordinary "two servers
 * saved different totals" bug cannot happen.
 *
 * <p>The instance outlives a reload: {@link StoredEconomy} hands it new
 * settings and keeps the balances in memory, because a balance read back from
 * the database while a write is still on its way is the balance before the
 * write.
 *
 * <h2>What an operation on somebody who is not here means</h2>
 * A deposit is queued and applied when they are next loaded anywhere: it
 * always lands. A withdrawal from somebody on another server or offline is
 * queued too, and floored at zero when it lands — the admin who takes money
 * from somebody who logged off. A withdrawal from somebody standing on this
 * server whose balance is still being read is refused: nothing here knows
 * yet whether they can pay.
 *
 * <h2>Threads</h2>
 * Every read-modify-write is under one lock per currency. Operations arrive
 * from the game thread, from database callbacks folding in pending rows and
 * from placeholders, and two of them reading the same balance and both writing
 * it back is how a deposit vanishes. The lock is held for a map lookup and an
 * add; nothing under it touches the database.
 */
public final class StoredCurrency implements CurrencyProvider {

    /**
     * The hard ceiling on any balance, whatever the currency's own max.
     *
     * <p>The column is {@code DECIMAL(38,10)}: 28 whole digits. A balance, a
     * queued change, a sum over every balance for the money supply all have to
     * fit, so nothing is let near that: a deposit that would pass this is
     * refused, never written as a number the database rejects.
     */
    public static final BigDecimal LIMIT = new BigDecimal("1000000000000000000");

    private volatile CurrencyFile.Stored settings;
    private final StoredEconomy economy;

    /** The balances of players loaded here, which are the only ones written. */
    private final Map<UUID, BigDecimal> loaded = new ConcurrentHashMap<>();

    /** The row as last written for each loaded player. Only that player's write chain reads or changes it. */
    private final Map<UUID, Written> written = new ConcurrentHashMap<>();

    /** What the database holds: the version compared on the next write, and the amount at that version. */
    record Written(long version, BigDecimal amount) {
    }

    /** Withdrawals by receipt on their way to the database: not spendable meanwhile. */
    private final Map<UUID, BigDecimal> held = new ConcurrentHashMap<>();

    /** What committed for a player unloaded while it was on its way, for the release to write. */
    private final Map<UUID, BigDecimal> late = new ConcurrentHashMap<>();

    /**
     * A change written together with the balance row, planned under the lock and
     * settled into memory only once the database committed it.
     *
     * @param before  the balance in memory when planned
     * @param after   what the row is written as: {@code before} plus {@code moved}
     * @param version the version the row is compared against, and moves up from
     * @param hold    what is held back from spending until it settles
     * @param cut     what a queued deposit lost to the ceiling
     * @param refused set instead of the rest when the change cannot be made
     */
    record Plan(BigDecimal before, BigDecimal after, BigDecimal moved, long version, BigDecimal hold,
                BigDecimal cut, @Nullable EconomyResponse refused) {

        static Plan refusing(EconomyResponse response) {
            return new Plan(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0L, BigDecimal.ZERO, BigDecimal.ZERO,
                    response);
        }
    }

    StoredCurrency(CurrencyFile.Stored settings, StoredEconomy economy) {
        this.settings = settings;
        this.economy = economy;
    }

    public @NotNull CurrencyFile.Stored settings() {
        return settings;
    }

    /** An admin edited the currency: the same balances, new rules. */
    void settings(@NotNull CurrencyFile.Stored changed) {
        settings = changed;
    }

    @Override
    public @NotNull String id() {
        return settings.id();
    }

    @Override
    public @NotNull String displayName() {
        return settings.info().namePlural();
    }

    @Override
    public @NotNull CurrencyInfo info() {
        return settings.info();
    }

    @Override
    public boolean isAvailable() {
        return economy.isReady();
    }

    @Override
    public @NotNull CurrencyKind kind() {
        return CurrencyKind.STORED;
    }

    /**
     * The sort order set in {@code /economyadmin}, so {@code Economy.ordered()} lists the
     * currencies the way the admin arranged them, in this plugin and in every other.
     */
    @Override
    public int order() {
        return economy.currencyStore().get(id()).map(CurrencyRow::sortOrder).orElse(Integer.MAX_VALUE);
    }

    /** The permission its rules name, which {@code Economy.canUse} checks; blank is everybody. */
    @Override
    public @Nullable String permission() {
        String permission = settings.permission();
        return permission == null || permission.isBlank() ? null : permission;
    }

    @Override
    public boolean servesVault() {
        return economy.vault().serving() == this;
    }

    /** Held while another plugin wraps it, so that plugin can see it is already announced. */
    @Override
    public @Nullable Object vaultService() {
        return economy.vault().service(this);
    }

    /**
     * A change asked for here may be queued for the server holding the player,
     * so {@link StoredEconomy} announces each one once it is written, wherever
     * that is.
     */
    @Override
    public boolean announcesChanges() {
        return true;
    }

    @Override
    public @NotNull String currencyName(boolean plural) {
        return plural ? settings.info().namePlural() : settings.info().name();
    }

    @Override
    public @NotNull String symbol() {
        return settings.info().symbol();
    }

    // ------------------------------------------------------------- memory

    /** Whether this player's balance is held here, and so may be written. */
    public boolean isLoaded(@NotNull UUID player) {
        return loaded.containsKey(player);
    }

    /**
     * Puts a claimed balance in memory: the player is now this server's.
     *
     * @param here asked under the lock, so a quit cannot slip between the check and the load
     * @return whether it was loaded; {@code false} when the player has already gone
     */
    synchronized boolean load(@NotNull UUID player, @NotNull BigDecimal amount, long version,
                              @NotNull BooleanSupplier here) {
        if (!here.getAsBoolean()) return false;
        loaded.put(player, amount);
        written.put(player, new Written(version, amount));
        return true;
    }

    /**
     * Forgets a player who has left.
     *
     * @return the balance they had, which is what the release writes; {@code null}
     *         when they were not held, and so have no row to let go of
     */
    synchronized @Nullable BigDecimal unload(@NotNull UUID player) {
        return loaded.remove(player);
    }

    /** Another server took the balance over: nothing here may write it any more. */
    synchronized void lost(@NotNull UUID player) {
        loaded.remove(player);
        written.remove(player);
    }

    /** What committed for a player after they were unloaded, which their release adds; zero when nothing did. */
    @NotNull BigDecimal takeLate(@NotNull UUID player) {
        BigDecimal moved = late.remove(player);
        return moved == null ? BigDecimal.ZERO : moved;
    }

    /** Every player held here right now. */
    Set<UUID> loadedPlayers() {
        return Set.copyOf(loaded.keySet());
    }

    @Nullable Written written(@NotNull UUID player) {
        return written.get(player);
    }

    void wrote(@NotNull UUID player, @NotNull Written row) {
        written.put(player, row);
    }

    @Nullable Written forgetWritten(@NotNull UUID player) {
        return written.remove(player);
    }

    // --------------------------------------------------------- operations

    @Override
    public @NotNull BigDecimal balance(@NotNull UUID player) {
        BigDecimal here = loaded.get(player);
        if (here != null) return here;
        return economy.snapshot(this, player);
    }

    /** {@link #balance}, with somebody not held here read from their row in line: what Vault's callers expect. */
    @NotNull BigDecimal balanceNow(@NotNull UUID player) {
        BigDecimal here = loaded.get(player);
        return here != null ? here : economy.snapshotNow(this, player);
    }

    @Override
    public @NotNull CompletableFuture<BigDecimal> balanceLater(@NotNull UUID player) {
        BigDecimal here = loaded.get(player);
        if (here != null) return CompletableFuture.completedFuture(here);
        return economy.snapshotLater(this, player);
    }

    @Override
    public @NotNull EconomyResponse deposit(@NotNull UUID player, @NotNull BigDecimal amount) {
        return deposit(player, amount, Transaction.NONE);
    }

    /**
     * Adds an amount, all of it or none: one that would take the balance over
     * its ceiling is refused, never cut down to fit. A caller told "paid" has
     * paid in full — a transfer charged the sender the whole amount.
     */
    @Override
    public @NotNull EconomyResponse deposit(@NotNull UUID player, @NotNull BigDecimal amount,
                                            @NotNull Transaction transaction) {
        BigDecimal scaled = info().scale(amount);
        if (scaled.signum() <= 0) return EconomyResponse.invalidAmount();
        synchronized (this) {
            BigDecimal ceiling = ceiling();
            if (scaled.compareTo(ceiling) > 0) return overCeiling(ceiling);
            BigDecimal current = loaded.get(player);
            if (current == null) {
                // Somebody held elsewhere: checked against the last read of
                // their row, which is as far as this server can see. What
                // still slips past is handled where it lands, see applyPending.
                if (economy.snapshot(this, player).add(scaled).compareTo(ceiling) > 0) return overCeiling(ceiling);
                economy.queue(this, player, scaled, false, transaction);
                return EconomyResponse.success(scaled, BigDecimal.ZERO);
            }
            BigDecimal after = current.add(scaled);
            if (after.compareTo(ceiling) > 0) {
                return current.compareTo(ceiling) >= 0
                        ? EconomyResponse.failure(Values.of("amount", info().format(ceiling))
                                .apply(EconomyMessages.get().atCeiling()))
                        : overCeiling(ceiling);
            }
            apply(player, after, scaled, transaction);
            return EconomyResponse.success(scaled, after);
        }
    }

    @Override
    public @NotNull EconomyResponse withdraw(@NotNull UUID player, @NotNull BigDecimal amount) {
        return withdraw(player, amount, Transaction.NONE);
    }

    @Override
    public @NotNull EconomyResponse withdraw(@NotNull UUID player, @NotNull BigDecimal amount,
                                             @NotNull Transaction transaction) {
        BigDecimal scaled = info().scale(amount);
        if (scaled.signum() <= 0) return EconomyResponse.invalidAmount();
        // More than any balance can hold: refused here rather than queued as a
        // row the column cannot store.
        if (scaled.compareTo(LIMIT) > 0) return EconomyResponse.insufficientFunds(scaled, loaded.getOrDefault(player, BigDecimal.ZERO));
        synchronized (this) {
            BigDecimal current = loaded.get(player);
            if (current == null) {
                if (economy.isHere(player)) {
                    return EconomyResponse.failure(StoredEconomy.LOADING);
                }
                economy.queue(this, player, scaled.negate(), false, transaction);
                return EconomyResponse.success(scaled, BigDecimal.ZERO);
            }
            BigDecimal spendable = current.subtract(held.getOrDefault(player, BigDecimal.ZERO));
            if (spendable.compareTo(scaled) < 0) {
                return EconomyResponse.insufficientFunds(scaled, spendable);
            }
            BigDecimal after = current.subtract(scaled);
            apply(player, after, scaled.negate(), transaction);
            return EconomyResponse.success(scaled, after);
        }
    }

    @Override
    public @NotNull EconomyResponse set(@NotNull UUID player, @NotNull BigDecimal amount) {
        return set(player, amount, Transaction.NONE);
    }

    @Override
    public @NotNull EconomyResponse set(@NotNull UUID player, @NotNull BigDecimal amount,
                                        @NotNull Transaction transaction) {
        BigDecimal after = info().scale(amount.max(BigDecimal.ZERO));
        synchronized (this) {
            BigDecimal ceiling = ceiling();
            if (after.compareTo(ceiling) > 0) return overCeiling(ceiling);
            BigDecimal current = loaded.get(player);
            if (current == null) {
                economy.queue(this, player, after, true, transaction);
                return EconomyResponse.success(after, after);
            }
            apply(player, after, after.subtract(current), transaction);
            return EconomyResponse.success(after, after);
        }
    }

    @Override
    public @NotNull CompletableFuture<EconomyResponse> depositOnce(@NotNull UUID player, @NotNull BigDecimal amount,
                                                                    @NotNull Transaction transaction,
                                                                    @NotNull String receipt) {
        return once(player, amount, true, transaction, StoredEconomy.RECEIPT + receipt);
    }

    @Override
    public @NotNull CompletableFuture<EconomyResponse> withdrawOnce(@NotNull UUID player, @NotNull BigDecimal amount,
                                                                     @NotNull Transaction transaction,
                                                                     @NotNull String receipt) {
        return once(player, amount, false, transaction, StoredEconomy.RECEIPT + receipt);
    }

    /**
     * A deposit or withdrawal made once per claim, with the same refusals as the plain ones.
     *
     * @param claim the row in {@code exylia_economy_claims} that remembers it was made
     */
    @NotNull CompletableFuture<EconomyResponse> once(@NotNull UUID player, @NotNull BigDecimal amount, boolean deposit,
                                                     @NotNull Transaction transaction, @NotNull String claim) {
        BigDecimal scaled = info().scale(amount);
        if (scaled.signum() <= 0) return CompletableFuture.completedFuture(EconomyResponse.invalidAmount());
        if (deposit) {
            BigDecimal ceiling = ceiling();
            if (scaled.compareTo(ceiling) > 0
                    || !isLoaded(player) && economy.snapshot(this, player).add(scaled).compareTo(ceiling) > 0) {
                return CompletableFuture.completedFuture(overCeiling(ceiling));
            }
        } else if (scaled.compareTo(LIMIT) > 0) {
            return CompletableFuture.completedFuture(EconomyResponse.insufficientFunds(scaled,
                    loaded.getOrDefault(player, BigDecimal.ZERO)));
        }
        return economy.once(this, player, scaled, deposit, transaction, claim);
    }

    /**
     * Plans a queued change on a loaded balance; {@code null} when it is not held here.
     *
     * <p>Clamped, because it was already promised; whatever a deposit loses to
     * the ceiling is the plan's cut, handed to {@link StoredEconomy#overflowed}
     * once it committed, never simply dropped.
     */
    synchronized @Nullable Plan planPending(@NotNull UUID player, @NotNull PendingRow pending) {
        BigDecimal current = loaded.get(player);
        Written row = written.get(player);
        if (current == null || row == null) return null;
        BigDecimal wanted = pending.absolute() ? pending.amount() : current.add(pending.amount());
        // A balance already over a ceiling lowered since keeps what it had: only the deposit is cut.
        BigDecimal after = pending.absolute() ? clamp(wanted) : clamp(wanted, current);
        // Only what the ceiling took from a deposit: a withdrawal floored at zero takes nobody's money,
        // and a set says what the balance is, not what anybody paid.
        BigDecimal cut = !pending.absolute() && pending.amount().signum() > 0
                ? info().scale(wanted).subtract(after).max(BigDecimal.ZERO).min(pending.amount()) : BigDecimal.ZERO;
        return new Plan(current, after, after.subtract(current), row.version(), BigDecimal.ZERO, cut, null);
    }

    /**
     * Plans a change by receipt on a loaded balance; {@code null} when it is not held here.
     *
     * <p>A withdrawal is held back from spending until it settles or is
     * abandoned, so the balance cannot be spent twice while it is on its way.
     */
    synchronized @Nullable Plan planOnce(@NotNull UUID player, @NotNull BigDecimal amount, boolean deposit) {
        BigDecimal current = loaded.get(player);
        Written row = written.get(player);
        if (current == null || row == null) return null;
        if (deposit) {
            BigDecimal ceiling = ceiling();
            BigDecimal after = current.add(amount);
            if (after.compareTo(ceiling) > 0) {
                return Plan.refusing(current.compareTo(ceiling) >= 0
                        ? EconomyResponse.failure(Values.of("amount", info().format(ceiling))
                                .apply(EconomyMessages.get().atCeiling()))
                        : overCeiling(ceiling));
            }
            return new Plan(current, after, amount, row.version(), BigDecimal.ZERO, BigDecimal.ZERO, null);
        }
        BigDecimal spendable = current.subtract(held.getOrDefault(player, BigDecimal.ZERO));
        if (spendable.compareTo(amount) < 0) return Plan.refusing(EconomyResponse.insufficientFunds(amount, spendable));
        held.merge(player, amount, BigDecimal::add);
        return new Plan(current, current.subtract(amount), amount.negate(), row.version(), amount, BigDecimal.ZERO, null);
    }

    /**
     * Folds a committed plan into memory: the row is at the next version, and
     * the balance moves by what the plan moved, on top of whatever changed here
     * while it was on its way.
     *
     * @return the balance in memory now
     */
    synchronized @NotNull BigDecimal settle(@NotNull UUID player, @NotNull Plan plan) {
        unhold(player, plan);
        written.put(player, new Written(plan.version() + 1, plan.after()));
        BigDecimal now = loaded.get(player);
        if (now == null) {
            // Unloaded while it was committing: their release, queued behind it, adds it.
            late.merge(player, plan.moved(), BigDecimal::add);
            return plan.after();
        }
        BigDecimal next = now.add(plan.moved()).max(BigDecimal.ZERO);
        loaded.put(player, next);
        economy.rebased(this, player, next);
        return next;
    }

    /** A plan that did not commit: nothing in memory changes but what it held back. */
    synchronized void abandon(@NotNull UUID player, @NotNull Plan plan) {
        unhold(player, plan);
    }

    private void unhold(UUID player, Plan plan) {
        if (plan.hold().signum() == 0) return;
        held.computeIfPresent(player, (id, amount) -> {
            BigDecimal rest = amount.subtract(plan.hold());
            return rest.signum() <= 0 ? null : rest;
        });
    }

    /** Writes a new balance to memory, then hands it to the player's write chain. */
    private void apply(UUID player, BigDecimal after, BigDecimal moved, Transaction transaction) {
        loaded.put(player, after);
        economy.written(this, player, after, moved, transaction);
    }

    /**
     * Never below zero, never above the ceiling, never finer than the currency.
     *
     * <p>For what was already promised — a starting balance, a queued change
     * landing — which can only be cut, not refused.
     */
    BigDecimal clamp(BigDecimal amount) {
        return clamp(amount, BigDecimal.ZERO);
    }

    /**
     * {@link #clamp(BigDecimal)} for a change on an existing balance: a ceiling an admin lowered
     * stops it growing, and never takes what was already there.
     */
    BigDecimal clamp(BigDecimal amount, BigDecimal held) {
        return info().scale(amount.max(BigDecimal.ZERO)).min(ceiling().max(held));
    }

    /** The most a balance may hold: the currency's own max, and never more than {@link #LIMIT}. */
    BigDecimal ceiling() {
        BigDecimal limit = info().scale(LIMIT);
        return settings.isCapped() ? info().scale(settings.max()).min(limit) : limit;
    }

    private EconomyResponse overCeiling(BigDecimal ceiling) {
        return EconomyResponse.failure(Values.of("amount", info().format(ceiling))
                .apply(EconomyMessages.get().overCeiling()));
    }
}
