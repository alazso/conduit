package so.alaz.conduit.testing;

import org.junit.jupiter.api.AfterEach;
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
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdempotencyStoreTest {

    private static final long TIMEOUT_SECONDS = 10;

    private final IdempotencyStore store = new IdempotencyStore();
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final AtomicInteger executions = new AtomicInteger();

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    private static EconomyResult ok(UUID account) {
        return new EconomyResult.Success(account, SimpleCurrency.ofDefault("c", "$", 2), BigDecimal.ONE, null);
    }

    private Supplier<EconomyResult> counted(Supplier<EconomyResult> result) {
        return () -> {
            executions.incrementAndGet();
            return result.get();
        };
    }

    @Test
    void replay_returns_original_without_reexecuting() {
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        Object fp = IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("10.00"));

        EconomyResult first = store.execute(op, fp, counted(() -> ok(account)));
        EconomyResult second = store.execute(op, fp, counted(() -> ok(account)));

        assertThat(executions.get()).isEqualTo(1);
        assertThat(first).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.replayed()).isFalse());
        assertThat(second).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(first);
        });
    }

    @Test
    void different_fingerprint_for_same_id_throws_mismatch() {
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        store.execute(op, IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("10")), () -> ok(account));

        assertThatThrownBy(() -> store.execute(op,
                IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("99")), () -> ok(account)))
                .isInstanceOf(IdempotencyMismatchException.class);
    }

    @Test
    void same_id_on_a_different_account_is_a_mismatch() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID op = UUID.randomUUID();

        store.execute(op, IdempotencyStore.fingerprint("DEPOSIT", a, new BigDecimal("10")), counted(() -> ok(a)));

        assertThatThrownBy(() -> store.execute(op, IdempotencyStore.fingerprint("DEPOSIT", b, new BigDecimal("10")),
                counted(() -> ok(b)))).isInstanceOf(IdempotencyMismatchException.class);
        assertThat(executions.get()).isEqualTo(1);
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void find_returns_the_recorded_success_only() {
        UUID account = UUID.randomUUID();
        UUID committed = UUID.randomUUID();
        UUID refused = UUID.randomUUID();
        Object fp = IdempotencyStore.fingerprint("DEPOSIT", account, new BigDecimal("10"));
        EconomyResult first = store.execute(committed, fp, () -> ok(account));
        store.execute(refused, fp, () -> new EconomyResult.ProviderError("offline", null));

        assertThat(store.find(committed)).hasValueSatisfying(success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(first);
        });
        assertThat(store.find(refused)).isEmpty();
        assertThat(store.find(UUID.randomUUID())).isEmpty();
    }

    @Test
    void find_while_the_operation_runs_is_empty() throws Exception {
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Future<EconomyResult> first = pool.submit(() -> store.execute(op,
                IdempotencyStore.fingerprint("DEPOSIT", account, new BigDecimal("10")), () -> {
                    running.countDown();
                    await(release);
                    return ok(account);
                }));
        assertThat(running.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();

        assertThat(store.find(op)).isEmpty();

        release.countDown();
        first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThat(store.find(op)).isPresent();
    }

    @Test
    void identical_key_race_executes_once_and_both_see_the_same_result() throws Exception {
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        Object fp = IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("10"));
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Future<EconomyResult> first = pool.submit(() -> store.execute(op, fp, counted(() -> {
            running.countDown();
            await(release);
            return ok(account);
        })));
        assertThat(running.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        AtomicReference<Thread> waiter = new AtomicReference<>();
        Future<EconomyResult> second = pool.submit(() -> {
            waiter.set(Thread.currentThread());
            return store.execute(op, fp, counted(() -> ok(account)));
        });
        awaitParked(waiter);
        assertThat(second).isNotDone();

        release.countDown();
        EconomyResult firstResult = first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        EconomyResult secondResult = second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(executions.get()).isEqualTo(1);
        assertThat(firstResult).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.replayed()).isFalse());
        assertThat(secondResult).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(firstResult);
        });
    }

    @Test
    void conflicting_fingerprint_race_executes_once_and_the_other_gets_mismatch() throws Exception {
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Future<EconomyResult> first = pool.submit(() -> store.execute(op,
                IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("10")), counted(() -> {
                    running.countDown();
                    await(release);
                    return ok(account);
                })));
        assertThat(running.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> store.execute(op,
                IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("99")), counted(() -> ok(account))))
                .isInstanceOfSatisfying(IdempotencyMismatchException.class,
                        mismatch -> assertThat(mismatch.operationId()).isEqualTo(op));
        assertThat(first).isNotDone();

        release.countDown();
        assertThat(first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(EconomyResult.Success.class);
        assertThat(executions.get()).isEqualTo(1);
    }

    @Test
    void provider_error_under_a_key_can_be_retried_under_the_same_key() {
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        Object fp = IdempotencyStore.fingerprint("WITHDRAW", new BigDecimal("10"));

        EconomyResult failed = store.execute(op, fp,
                counted(() -> new EconomyResult.ProviderError("storage offline", null)));
        EconomyResult retried = store.execute(op, fp, counted(() -> ok(account)));

        assertThat(failed).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(retried).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.replayed()).isFalse());
        assertThat(executions.get()).isEqualTo(2);
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void throwing_operation_releases_the_key() {
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        Object fp = IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("10"));

        assertThatThrownBy(() -> store.execute(op, fp, counted(() -> {
            throw new IllegalStateException("connection reset");
        }))).isInstanceOf(IllegalStateException.class);
        assertThat(store.size()).isZero();

        EconomyResult retried = store.execute(op, fp, counted(() -> ok(account)));

        assertThat(retried).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.replayed()).isFalse());
        assertThat(executions.get()).isEqualTo(2);
    }

    @Test
    void waiter_runs_its_own_operation_after_a_refused_first_execution() throws Exception {
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        Object fp = IdempotencyStore.fingerprint("WITHDRAW", new BigDecimal("10"));
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Future<EconomyResult> first = pool.submit(() -> store.execute(op, fp, counted(() -> {
            running.countDown();
            await(release);
            return new EconomyResult.InsufficientFunds(BigDecimal.ZERO, BigDecimal.TEN,
                    SimpleCurrency.ofDefault("c", "$", 2));
        })));
        assertThat(running.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        AtomicReference<Thread> waiter = new AtomicReference<>();
        Future<EconomyResult> second = pool.submit(() -> {
            waiter.set(Thread.currentThread());
            return store.execute(op, fp, counted(() -> ok(account)));
        });
        awaitParked(waiter);
        assertThat(second).isNotDone();
        assertThat(executions.get()).isEqualTo(1);

        release.countDown();

        assertThat(first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertThat(second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.replayed()).isFalse());
        assertThat(executions.get()).isEqualTo(2);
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
