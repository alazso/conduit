package so.alaz.conduit.api.economy.support;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SuppressWarnings("removal")
class DeprecatedIdempotencyStoreTest {

    private static final long TIMEOUT_SECONDS = 10;

    @Test
    void alias_replays_and_detects_mismatch() {
        IdempotencyStore store = new IdempotencyStore();
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        AtomicInteger executions = new AtomicInteger();
        Object fp = IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("10"));
        EconomyResult ok = new EconomyResult.Success(account, SimpleCurrency.ofDefault("c", "$", 2), BigDecimal.ONE, null);

        EconomyResult refused = store.execute(account, op, fp, () -> {
            executions.incrementAndGet();
            return new EconomyResult.ProviderError("offline", null);
        });
        EconomyResult first = store.execute(account, op, fp, () -> {
            executions.incrementAndGet();
            return ok;
        });
        EconomyResult replay = store.execute(account, op, fp, () -> {
            executions.incrementAndGet();
            return ok;
        });

        assertThat(refused).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(first).isSameAs(ok);
        assertThat(replay).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(ok);
        });
        assertThat(executions.get()).isEqualTo(2);
        assertThat(store.size()).isEqualTo(1);
        assertThatThrownBy(() -> store.execute(account, op, IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("99")),
                () -> ok)).isInstanceOf(IdempotencyMismatchException.class);
        assertThat(executions.get()).isEqualTo(2);
    }

    @Test
    void caller_that_overlaps_a_running_operation_waits_and_receives_its_success_replayed() throws Exception {
        IdempotencyStore store = new IdempotencyStore();
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        AtomicInteger executions = new AtomicInteger();
        Object fp = IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("10"));
        EconomyResult ok = new EconomyResult.Success(account, SimpleCurrency.ofDefault("c", "$", 2), BigDecimal.ONE, null);
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<EconomyResult> first = pool.submit(() -> store.execute(account, op, fp, () -> {
                executions.incrementAndGet();
                running.countDown();
                await(release);
                return ok;
            }));
            assertThat(running.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            AtomicReference<Thread> waiter = new AtomicReference<>();
            Future<EconomyResult> second = pool.submit(() -> {
                waiter.set(Thread.currentThread());
                return store.execute(account, op, fp, () -> {
                    executions.incrementAndGet();
                    return ok;
                });
            });
            awaitParked(waiter);
            assertThat(second).isNotDone();

            release.countDown();

            assertThat(first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isSameAs(ok);
            assertThat(second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOfSatisfying(EconomyResult.Success.class,
                    success -> {
                        assertThat(success.replayed()).isTrue();
                        assertThat(success).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(ok);
                    });
            assertThat(executions.get()).isEqualTo(1);
            assertThat(store.size()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void awaitParked(AtomicReference<Thread> thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            Thread current = thread.get();
            if (current != null && current.getState() == Thread.State.WAITING) {
                return;
            }
            Thread.sleep(1);
        }
        throw new AssertionError("the second caller never parked on the reserved key");
    }
}
