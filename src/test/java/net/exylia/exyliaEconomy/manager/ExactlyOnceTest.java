package net.exylia.exyliaEconomy.manager;

import net.exylia.exyliaEconomy.database.BalanceRow;
import net.exylia.exyliaEconomy.database.ClaimRow;
import net.exylia.exyliaEconomy.database.LedgerRow;
import net.exylia.exyliaEconomy.database.PendingRow;
import net.exylia.exyliaEconomy.database.TakenRow;
import net.exylia.exyliaEconomy.model.CurrencyScope;
import net.exylia.exyliaEconomy.testing.TestServer;
import net.exylia.lib.database.Databases;
import net.exylia.lib.database.FlakyRepository;
import net.exylia.lib.database.MemoryDatabase;
import net.exylia.lib.database.Repository;
import net.exylia.lib.economy.BalanceChangeEvent;
import net.exylia.lib.economy.CurrencyInfo;
import net.exylia.lib.economy.EconomyResponse;
import net.exylia.lib.economy.Transaction;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Changes that must land exactly once: a queued row taken into a balance, and a
 * change by receipt. Each is one commit; a failure after any of its steps, or a
 * commit whose answer is lost, leaves everything as it was or applied once.
 */
class ExactlyOnceTest {

    private static final BigDecimal START = new BigDecimal("100");
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static Plugin plugin;

    @BeforeAll
    static void server() {
        TestServer.install();
        plugin = TestServer.plugin("EconomyOnce");
        MemoryDatabase.install(plugin, "economy-once");
    }

    private static StoredEconomy economy(String id) throws Exception {
        Constructor<StoredEconomy> constructor = StoredEconomy.class.getDeclaredConstructor(Plugin.class, Runnable.class);
        constructor.setAccessible(true);
        StoredEconomy economy = constructor.newInstance(plugin, (Runnable) () -> { });
        TestServer.set(economy, "server", "S");
        CurrencyInfo plain = CurrencyInfo.of(id, id, id, "$");
        CurrencyInfo info = new CurrencyInfo(plain.id(), plain.name(), plain.namePlural(), plain.symbol(), plain.icon(),
                2, plain.format(), plain.compactFormat());
        CurrencyFile.Stored settings = new CurrencyFile.Stored(id, info, List.of(), START, BigDecimal.ZERO, "", true,
                BigDecimal.ZERO, 0, true, Map.of(), true, CurrencyScope.GLOBAL, List.of(), true);
        TestServer.set(economy, "stored", Map.of(id, new StoredCurrency(settings, economy)));
        TestServer.set(economy, "contents", new CurrencyFile.Contents(Map.of(id, settings), Map.of(), Map.of(),
                false, false, "", false, true));
        TestServer.set(economy, "ready", true);
        return economy;
    }

    private static StoredCurrency loaded(StoredEconomy economy, String id, UUID player) throws Exception {
        Map<UUID, Long> sessions = TestServer.get(economy, "sessions");
        AtomicLong next = TestServer.get(economy, "nextSession");
        sessions.put(player, next.incrementAndGet());
        TestServer.call(economy, "load", player);
        StoredCurrency currency = economy.currency(id);
        TestServer.await("the balance loads", WAIT, () -> currency.isLoaded(player));
        return currency;
    }

    private static <T> Repository<T> repository(Class<T> type) {
        return Databases.of(plugin).repository(type);
    }

    private static BalanceRow row(UUID player, String currency) {
        return repository(BalanceRow.class).findFresh(BalanceRow.id(player, currency)).join().orElseThrow();
    }

    private static List<PendingRow> pending(UUID player) {
        return repository(PendingRow.class).where("player", player.toString()).find().join();
    }

    private static List<LedgerRow> ledger(UUID player) {
        return repository(LedgerRow.class).where("player", player.toString()).find().join();
    }

    private static boolean same(BigDecimal a, String b) {
        return a.compareTo(new BigDecimal(b)) == 0;
    }

    private static long changes(UUID player) {
        return TestServer.events(BalanceChangeEvent.class).stream().filter(event -> event.player().equals(player))
                .count();
    }

    private static void claimPending(StoredEconomy economy, UUID player) throws Exception {
        ((CompletableFuture<?>) TestServer.call(economy, "claimPending", player)).join();
    }

    /** A failing step after step {@code index} of the next unit sent through a field's repository. */
    private static <T> void failAt(StoredEconomy economy, String field, int index, boolean throwing) throws Exception {
        Repository<T> real = TestServer.get(economy, field);
        TestServer.set(economy, field, FlakyRepository.failingAt(real, repository(ClaimRow.class),
                id -> new ClaimRow(id, 1L, 0L), index, throwing, new AtomicInteger(1)));
    }

    private static <T> void lie(StoredEconomy economy, String field, boolean commit) throws Exception {
        Repository<T> real = TestServer.get(economy, field);
        TestServer.set(economy, field, FlakyRepository.failing(real, "atomic", commit, new AtomicInteger(1)));
    }

    // ------------------------------------------------------------ pending

    @Test
    @DisplayName("a queued row, its mark, the balance and the ledger line commit together: a failure after any step changes nothing")
    void pendingIsAllOrNothing() throws Exception {
        for (boolean throwing : new boolean[]{false, true}) {
            // balance, ledger line, delete, taken mark
            for (int step = 0; step < 4; step++) {
                StoredEconomy economy = economy("p" + step + throwing);
                String id = "p" + step + throwing;
                UUID player = UUID.randomUUID();
                StoredCurrency currency = loaded(economy, id, player);
                long version = row(player, id).version();
                PendingRow queued = new PendingRow(player, id, new BigDecimal("40"), false, "pay", null);
                repository(PendingRow.class).insert(queued).join();
                Repository<BalanceRow> real = TestServer.get(economy, "balances");
                failAt(economy, "balances", step, throwing);

                claimPending(economy, player);

                String where = "failure after step " + step + (throwing ? " (error)" : " (condition)");
                assertTrue(same(currency.balance(player), "100"), where + ": memory moved");
                assertTrue(same(row(player, id).amount(), "100"), where + ": the balance was written");
                assertEquals(version, row(player, id).version(), where);
                assertEquals(1, pending(player).size(), where + ": the row went away");
                assertTrue(ledger(player).isEmpty(), where + ": a ledger line landed");
                assertFalse(repository(TakenRow.class).exists(pending(player).get(0).token()).join(), where);

                // The next sweep takes it, once.
                TestServer.set(economy, "balances", real);
                claimPending(economy, player);
                claimPending(economy, player);
                assertTrue(same(currency.balance(player), "140"), where + ": not applied once");
                assertTrue(same(row(player, id).amount(), "140"), where);
                assertTrue(pending(player).isEmpty(), where);
                assertEquals(1, ledger(player).size(), where);
                assertTrue(repository(TakenRow.class).exists(queued.token()).join(), where + ": no mark");
            }
        }
    }

    @Test
    @DisplayName("a queued row whose commit landed but whose answer was lost is applied once")
    void pendingLostAnswer() throws Exception {
        for (boolean commit : new boolean[]{true, false}) {
            String id = "pl" + commit;
            StoredEconomy economy = economy(id);
            UUID player = UUID.randomUUID();
            StoredCurrency currency = loaded(economy, id, player);
            repository(PendingRow.class).insert(new PendingRow(player, id, new BigDecimal("40"), false, "pay", null)).join();
            Repository<BalanceRow> real = TestServer.get(economy, "balances");
            lie(economy, "balances", commit);
            long before = changes(player);

            claimPending(economy, player);
            assertEquals(commit ? "140" : "100", currency.balance(player).stripTrailingZeros().toPlainString());
            assertEquals(commit ? 1 : 0, changes(player) - before, "events");

            TestServer.set(economy, "balances", real);
            claimPending(economy, player);
            assertTrue(same(currency.balance(player), "140"));
            assertTrue(same(row(player, id).amount(), "140"));
            assertEquals(1, ledger(player).size());
            assertEquals(1, changes(player) - before, "events");
        }
    }

    @Test
    @DisplayName("a balance changed in memory while a queued row commits keeps both")
    void pendingKeepsWhatChangedMeanwhile() throws Exception {
        StoredEconomy economy = economy("pm");
        UUID player = UUID.randomUUID();
        StoredCurrency currency = loaded(economy, "pm", player);
        currency.deposit(player, new BigDecimal("5"), Transaction.of("test"));
        repository(PendingRow.class).insert(new PendingRow(player, "pm", new BigDecimal("40"), false, "pay", null)).join();
        claimPending(economy, player);
        currency.deposit(player, new BigDecimal("1"), Transaction.of("test"));
        assertTrue(same(currency.balance(player), "146"));
        TestServer.await("the batch is written", WAIT, () -> same(row(player, "pm").amount(), "146"));
    }

    // ------------------------------------------------------------ receipts

    @Test
    @DisplayName("a deposit by receipt to a player held here lands once; a repeat says already applied")
    void receiptHere() throws Exception {
        StoredEconomy economy = economy("rh");
        UUID player = UUID.randomUUID();
        StoredCurrency currency = loaded(economy, "rh", player);
        long before = changes(player);
        Transaction reason = Transaction.of("test:grant");

        EconomyResponse first = currency.depositOnce(player, new BigDecimal("25"), reason, "rh-1").join();
        EconomyResponse again = currency.depositOnce(player, new BigDecimal("25"), reason, "rh-1").join();

        assertTrue(first.isSuccess(), String.valueOf(first));
        assertTrue(again.isAlreadyApplied(), String.valueOf(again));
        assertFalse(again.isSuccess());
        assertTrue(same(currency.balance(player), "125"));
        assertTrue(same(row(player, "rh").amount(), "125"), "not written with the receipt");
        assertEquals(1, ledger(player).size());
        assertEquals("test:grant", ledger(player).get(0).reason());
        assertEquals(1, changes(player) - before);

        EconomyResponse taken = currency.withdrawOnce(player, new BigDecimal("30"), reason, "rh-2").join();
        assertTrue(taken.isSuccess(), String.valueOf(taken));
        assertTrue(currency.withdrawOnce(player, new BigDecimal("30"), reason, "rh-2").join().isAlreadyApplied());
        EconomyResponse broke = currency.withdrawOnce(player, new BigDecimal("1000"), reason, "rh-3").join();
        assertEquals(EconomyResponse.Type.INSUFFICIENT_FUNDS, broke.type());
        assertTrue(same(currency.balance(player), "95"));
        assertFalse(repository(ClaimRow.class).exists(StoredEconomy.RECEIPT + "rh-3").join(), "a refusal kept its claim");
    }

    @Test
    @DisplayName("a deposit by receipt is all or nothing at every step, and lands once when retried")
    void receiptIsAllOrNothing() throws Exception {
        for (boolean throwing : new boolean[]{false, true}) {
            // claim, balance, ledger line
            for (int step = 0; step < 3; step++) {
                String id = "ra" + step + throwing;
                StoredEconomy economy = economy(id);
                UUID player = UUID.randomUUID();
                StoredCurrency currency = loaded(economy, id, player);
                failAt(economy, "claims", step, throwing);

                // The failed commit is tried again a second later, and lands.
                EconomyResponse paid = currency.depositOnce(player, new BigDecimal("25"), Transaction.of("t"), id).join();
                assertTrue(paid.isSuccess(), String.valueOf(paid));
                assertTrue(currency.depositOnce(player, new BigDecimal("25"), Transaction.of("t"), id).join()
                        .isAlreadyApplied());
                String where = "failure after step " + step + (throwing ? " (error)" : " (condition)");
                assertTrue(same(currency.balance(player), "125"), where);
                assertTrue(same(row(player, id).amount(), "125"), where);
                assertEquals(1, ledger(player).size(), where);
            }
        }
    }

    @Test
    @DisplayName("a receipt whose commit landed but whose answer was lost is applied once")
    void receiptLostAnswer() throws Exception {
        StoredEconomy economy = economy("rl");
        UUID player = UUID.randomUUID();
        StoredCurrency currency = loaded(economy, "rl", player);
        lie(economy, "claims", true);
        assertTrue(currency.depositOnce(player, new BigDecimal("25"), Transaction.of("t"), "rl-1").join().isSuccess());
        assertTrue(currency.depositOnce(player, new BigDecimal("25"), Transaction.of("t"), "rl-1").join().isAlreadyApplied());
        assertTrue(same(currency.balance(player), "125"));
        assertEquals(1, ledger(player).size());
    }

    @Test
    @DisplayName("a receipt for a player held elsewhere queues one row with its claim, and lands once on join")
    void receiptAway() throws Exception {
        StoredEconomy economy = economy("ry");
        UUID player = UUID.randomUUID();
        StoredCurrency currency = economy.currency("ry");
        lie(economy, "claims", true);

        assertTrue(currency.depositOnce(player, new BigDecimal("25"), Transaction.of("t"), "ry-1").join().isSuccess());
        assertTrue(currency.depositOnce(player, new BigDecimal("25"), Transaction.of("t"), "ry-1").join().isAlreadyApplied());
        assertEquals(1, pending(player).size());

        loaded(economy, "ry", player);
        TestServer.await("the queued row lands", WAIT, () -> same(currency.balance(player), "125"));
        assertTrue(pending(player).isEmpty());
        assertTrue(currency.depositOnce(player, new BigDecimal("25"), Transaction.of("t"), "ry-1").join().isAlreadyApplied());
        assertTrue(same(currency.balance(player), "125"));
    }

    @Test
    @DisplayName("an order claimed by the old two-step path still reads as applied")
    void oldClaimsStayApplied() throws Exception {
        StoredEconomy economy = economy("ro");
        UUID player = UUID.randomUUID();
        StoredCurrency currency = loaded(economy, "ro", player);
        String claim = "order|give|ro|tbx-old";
        assertTrue(new Claims(plugin).claim(claim, 0).join());
        assertTrue(currency.once(player, BigDecimal.TEN, true, Transaction.of("store:tbx-old"), claim).join()
                .isAlreadyApplied());
        // A claim left at zero by a crash halfway through the old path is nobody's.
        repository(ClaimRow.class).save(new ClaimRow("order|give|ro|tbx-half", 0L, 0L)).join();
        assertTrue(currency.once(player, BigDecimal.TEN, true, Transaction.of("store:tbx-half"), "order|give|ro|tbx-half")
                .join().isSuccess());
        assertTrue(same(currency.balance(player), "110"));
    }

    @Test
    @DisplayName("a withdrawal by receipt on its way cannot be spent again")
    void heldWithdrawal() throws Exception {
        StoredEconomy economy = economy("rw");
        UUID player = UUID.randomUUID();
        StoredCurrency currency = loaded(economy, "rw", player);
        StoredCurrency.Plan plan = currency.planOnce(player, new BigDecimal("80"), false);
        assertFalse(currency.withdraw(player, new BigDecimal("30"), Transaction.of("t")).isSuccess());
        currency.abandon(player, plan);
        assertTrue(currency.withdraw(player, new BigDecimal("30"), Transaction.of("t")).isSuccess());
    }
}
