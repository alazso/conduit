package so.alaz.conduit.bridge.essentialsx;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Races balance changes EssentialsX makes on the server main thread against
 * balance changes of the bridge. A single-thread executor stands in for the main
 * thread; a host change is a read followed by a write on it, as
 * {@code /eco give} is. Each race is forced: one side is held between its read
 * and its write until the other side has been submitted.
 */
class EssentialsXHostWriteRaceTest {

    private static final long TIMEOUT_SECONDS = 10;
    private static final BigDecimal TEN = new BigDecimal("10.00");
    private static final BigDecimal FIVE = new BigDecimal("5.00");

    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();
    private final HostBackend backend = new HostBackend();

    private volatile Thread mainThread;
    private ThreadPoolExecutor main;
    private HostThreadExecutor writes;
    private EssentialsXEconomy economy;

    @BeforeEach
    void setUp() {
        main = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "server main thread");
            mainThread = thread;
            return thread;
        });
        backend.join(alice);
        backend.setBalance(alice, new BigDecimal("100.00"));
        backend.join(bob);
        writes = new HostThreadExecutor(() -> Thread.currentThread() == mainThread, main);
        economy = new EssentialsXEconomy(backend, Runnable::run, writes);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        main.shutdownNow();
        main.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @Test
    void bridge_change_requested_during_a_host_change_lands_after_it() throws Exception {
        CountDownLatch hostRead = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> hostChange = main.submit(() -> hostAdd(alice, FIVE, hostRead, release));
        await(hostRead);

        CompletableFuture<EconomyResult> deposit = economy.deposit(alice, TEN);
        awaitUntil(() -> main.getQueue().size() == 1 || deposit.isDone());
        release.countDown();

        assertThat(deposit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.newBalance()).isEqualByComparingTo("115.00"));
        hostChange.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThat(backend.stored(alice)).isEqualByComparingTo("115.00");
    }

    @Test
    void host_change_requested_during_a_bridge_change_lands_after_it() throws Exception {
        CountDownLatch bridgeRead = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        backend.holdNextRead(bridgeRead, release);

        CompletableFuture<EconomyResult> deposit = economy.deposit(alice, TEN);
        await(bridgeRead);
        Future<?> hostChange = main.submit(() -> hostAdd(alice, FIVE, null, null));
        awaitUntil(() -> main.getQueue().size() == 1 || hostChange.isDone());
        release.countDown();

        assertThat(deposit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.newBalance()).isEqualByComparingTo("110.00"));
        hostChange.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThat(backend.stored(alice)).isEqualByComparingTo("115.00");
    }

    @Test
    void change_requested_on_the_main_thread_completes_before_the_call_returns() throws Exception {
        CompletableFuture<EconomyResult> deposit = main.submit(() -> economy.deposit(alice, TEN))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        EconomyResult joined = main.submit(() -> economy.withdraw(alice, FIVE).join())
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(deposit).isCompleted();
        assertThat(deposit.join()).isInstanceOf(EconomyResult.Success.class);
        assertThat(joined).isInstanceOf(EconomyResult.Success.class);
        assertThat(backend.stored(alice)).isEqualByComparingTo("105.00");
    }

    @Test
    void change_requested_inside_a_bridge_write_runs_after_that_write() throws Exception {
        AtomicReference<CompletableFuture<EconomyResult>> nested = new AtomicReference<>();
        // EssentialsX fires its balance event before it writes; a listener deposits through the bridge.
        backend.beforeNextWrite(() -> nested.set(economy.deposit(alice, FIVE)));

        CompletableFuture<EconomyResult> outer = main.submit(() -> economy.deposit(alice, TEN))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(outer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.newBalance()).isEqualByComparingTo("110.00"));
        assertThat(nested.get().get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                .isInstanceOfSatisfying(EconomyResult.Success.class,
                        success -> assertThat(success.newBalance()).isEqualByComparingTo("115.00"));
        assertThat(backend.stored(alice)).isEqualByComparingTo("115.00");
    }

    @Test
    void change_requested_by_a_listener_of_a_host_change_lands_after_the_host_write() throws Exception {
        AtomicReference<CompletableFuture<EconomyResult>> tax = new AtomicReference<>();
        // EssentialsX reads, fires its balance event, then writes the value it computed before the event;
        // a listener withdraws through the bridge, as an income tax plugin would.
        Future<?> hostChange = main.submit(() -> {
            BigDecimal before = backend.balance(alice);
            writes.hostChangeStarted();
            tax.set(economy.withdraw(alice, TEN));
            writes.hostChangeFinished();
            backend.setBalance(alice, before.add(new BigDecimal("50.00")));
        });
        hostChange.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(tax.get().get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.newBalance()).isEqualByComparingTo("140.00"));
        assertThat(backend.stored(alice)).isEqualByComparingTo("140.00");
    }

    @Test
    void recipient_change_made_by_a_listener_of_the_debit_is_kept() throws Exception {
        // A listener of the debit's balance event credits the recipient through EssentialsX itself.
        backend.beforeNextWrite(() -> backend.setBalance(bob, backend.balance(bob).add(FIVE)));

        EconomyResult result = main.submit(() -> economy.transfer(alice, bob, TEN).join())
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success ->
                assertThat(success.entries().get(1)).satisfies(in -> {
                    assertThat(in.balanceBefore()).isEqualByComparingTo("5.00");
                    assertThat(in.balanceAfter()).isEqualByComparingTo("15.00");
                }));
        assertThat(backend.stored(alice)).isEqualByComparingTo("90.00");
        assertThat(backend.stored(bob)).isEqualByComparingTo("15.00");
    }

    // A host balance change: EssentialsX reads the balance, then writes the new absolute value.
    private void hostAdd(UUID account, BigDecimal amount, CountDownLatch read, CountDownLatch release) {
        BigDecimal before = backend.balance(account);
        if (read != null) {
            read.countDown();
            await(release);
        }
        backend.setBalance(account, before.add(amount));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for the race to reach its hold point");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void awaitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the second change was neither queued nor completed");
            }
            Thread.sleep(1);
        }
    }

    /** The fake host with one-shot hooks on the next balance read and the next write. */
    private static final class HostBackend extends FakeEssentialsBackend {

        private final AtomicReference<Runnable> onRead = new AtomicReference<>();
        private final AtomicReference<Runnable> onWrite = new AtomicReference<>();

        void holdNextRead(CountDownLatch reached, CountDownLatch release) {
            onRead.set(() -> {
                reached.countDown();
                await(release);
            });
        }

        void beforeNextWrite(Runnable hook) {
            onWrite.set(hook);
        }

        @Override
        public @NotNull BigDecimal balance(@NotNull UUID uuid) {
            BigDecimal balance = super.balance(uuid);
            Runnable hook = onRead.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            return balance;
        }

        @Override
        public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
            Runnable hook = onWrite.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            super.setBalance(uuid, balance);
        }
    }
}
