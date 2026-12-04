package so.alaz.conduit.bridge.template;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A {@code set} on the template never lands between the read and the write of
 * another change to the same account.
 */
class TemplateEconomyConcurrencyTest {

    private static final long TIMEOUT_SECONDS = 10;

    @Test
    void set_waits_for_a_change_in_progress() throws Exception {
        TemplateEconomy economy = new TemplateEconomy();
        UUID account = UUID.randomUUID();
        economy.deposit(account, new BigDecimal("100.00")).join();
        AtomicReference<Thread> setter = new AtomicReference<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<EconomyResult> set;
            // The test thread holds the monitor a deposit holds between its read and its write.
            synchronized (economy) {
                set = pool.submit(() -> {
                    setter.set(Thread.currentThread());
                    return economy.set(account, new BigDecimal("500.00")).join();
                });
                awaitBlocked(setter);

                assertThat(set).isNotDone();
                assertThat(economy.getBalance(account).join().amount()).isEqualByComparingTo("100.00");
            }

            assertThat(set.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOfSatisfying(EconomyResult.Success.class,
                    success -> assertThat(success.newBalance()).isEqualByComparingTo("500.00"));
            assertThat(economy.getBalance(account).join().amount()).isEqualByComparingTo("500.00");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrent_set_and_deposit_end_in_one_of_the_two_orders() throws Exception {
        TemplateEconomy economy = new TemplateEconomy();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 500; round++) {
                UUID account = UUID.randomUUID();
                economy.deposit(account, new BigDecimal("100.00")).join();
                CyclicBarrier start = new CyclicBarrier(2);

                Future<EconomyResult> deposit = pool.submit(() -> {
                    start.await();
                    return economy.deposit(account, new BigDecimal("10.00")).join();
                });
                Future<EconomyResult> set = pool.submit(() -> {
                    start.await();
                    return economy.set(account, new BigDecimal("500.00")).join();
                });
                deposit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                set.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

                // Deposit then set leaves 500.00, set then deposit leaves 510.00.
                assertThat(economy.getBalance(account).join().amount())
                        .as("balance after round %d", round)
                        .usingComparator(BigDecimal::compareTo)
                        .isIn(new BigDecimal("500.00"), new BigDecimal("510.00"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitBlocked(AtomicReference<Thread> thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (thread.get() == null || thread.get().getState() != Thread.State.BLOCKED) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("set did not wait for the monitor; state "
                        + (thread.get() == null ? "not started" : thread.get().getState()));
            }
            Thread.sleep(1);
        }
    }
}
