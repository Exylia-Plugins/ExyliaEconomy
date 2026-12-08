package net.exylia.exyliaEconomy.service;

import net.exylia.exyliaEconomy.manager.Claims;
import net.exylia.exyliaEconomy.testing.TestServer;
import net.exylia.lib.database.MemoryDatabase;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A store order given with {@code --id} pays once, however often and wherever it is run. */
class StoreOrderTest {

    private static Plugin first;
    private static Plugin second;

    @BeforeAll
    static void servers() {
        TestServer.install();
        first = TestServer.plugin("EconomyOrderA");
        second = TestServer.plugin("EconomyOrderB");
        MemoryDatabase.install(first, "economy-store-orders");
        MemoryDatabase.install(second, "economy-store-orders");
    }

    @Test
    @DisplayName("order ids are lower-cased, and anything that is not one is refused")
    void orderKeys() {
        assertEquals("tbx-1a2b3c", EconomyActions.orderKey("TBX-1A2B3C"));
        assertNull(EconomyActions.orderKey("has space"));
        assertNull(EconomyActions.orderKey(""));
        assertNull(EconomyActions.orderKey("x".repeat(49)));
        assertTrue((EconomyActions.ORDER_REASON + "x".repeat(48)).length()
                <= net.exylia.lib.economy.Transaction.REASON_LENGTH);
    }

    @Test
    @DisplayName("a retried order is claimed once across servers; another currency or a refund is its own")
    void retriedOrderPaysOnce() {
        String give = EconomyActions.orderClaim("give", "credits", "tbx-retry");
        CompletableFuture<Boolean> a = CompletableFuture.supplyAsync(() -> new Claims(first).claim(give, 0)).thenCompose(f -> f);
        CompletableFuture<Boolean> b = CompletableFuture.supplyAsync(() -> new Claims(second).claim(give, 0)).thenCompose(f -> f);
        assertEquals(1, (a.join() ? 1 : 0) + (b.join() ? 1 : 0));
        assertFalse(new Claims(first).claim(give, 0).join());

        assertTrue(new Claims(first).claim(EconomyActions.orderClaim("give", "gems", "tbx-retry"), 0).join());
        assertTrue(new Claims(first).claim(EconomyActions.orderClaim("take", "credits", "tbx-retry"), 0).join());
    }

    @Test
    @DisplayName("an order the currency refused gives its claim back, so the store's retry pays")
    void refusedOrderRetries() {
        String claim = EconomyActions.orderClaim("give", "credits", "tbx-refused");
        Claims claims = new Claims(first);
        assertTrue(claims.claim(claim, 0).join());
        claims.release(claim).join();
        assertTrue(new Claims(second).claim(claim, 0).join());
    }
}
