package so.alaz.conduit.bridge.playerpoints;

import org.bukkit.event.Event;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.economy.EconomyDispatcher;
import so.alaz.conduit.core.interceptor.InterceptorBus;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Money-integrity tests for the PlayerPoints bridge: transfer atomicity when the
 * native {@code pay} fails, account guards, and concurrent read-modify-write
 * safety.
 */
class PlayerPointsEconomyIntegrityTest {

    private static final BigDecimal TEN = new BigDecimal("10");

    @Test
    void transfer_does_not_destroy_points_when_pay_fails() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // Backend whose native pay fails atomically (no balances moved).
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean pay(@NotNull UUID source, @NotNull UUID target, int amount) {
                throw new PlayerPointsBackendException("simulated transfer failure", null);
            }
        };
        backend.set(from, 100);

        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40")).join();

        assertThat(result).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(backend.look(from)).isEqualTo(100);
        assertThat(backend.look(to)).isZero();
    }

    @Test
    void transfer_to_the_same_account_is_refused_and_changes_nothing() {
        UUID account = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend();
        backend.set(account, 100);
        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);

        assertThatThrownBy(() -> economy.transfer(account, account, TEN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> economy.transfer(account, account, TEN, "self"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(backend.look(account)).isEqualTo(100);
    }

    @Test
    void mutation_on_unknown_account_resolves_to_AccountNotFound() {
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean hasAccount(@NotNull UUID uuid) {
                return false;
            }
        };
        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);

        EconomyResult deposit = economy.deposit(UUID.randomUUID(), TEN).join();
        EconomyResult set = economy.set(UUID.randomUUID(), TEN).join();

        assertThat(deposit).isInstanceOf(EconomyResult.AccountNotFound.class);
        assertThat(set).isInstanceOf(EconomyResult.AccountNotFound.class);
    }

    @Test
    void set_returns_ADMIN_SET_entry_with_the_balance_read_after_write() {
        UUID account = UUID.randomUUID();
        // The host stores at most 50 points on a set, as a change listener that lowers the new balance does.
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean set(@NotNull UUID uuid, int amount) {
                return super.set(uuid, Math.min(amount, 50));
            }
        };
        backend.give(account, 100);
        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);

        EconomyResult result = economy.set(account, new BigDecimal("80")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.newBalance()).isEqualByComparingTo("50");
            assertThat(success.entries()).singleElement().satisfies(entry -> {
                assertThat(entry.type()).isEqualTo(TransactionType.ADMIN_SET);
                assertThat(entry.target()).isEqualTo(account);
                assertThat(entry.balanceBefore()).isEqualByComparingTo("100");
                assertThat(entry.balanceAfter()).isEqualByComparingTo("50");
                assertThat(entry.amount()).isEqualByComparingTo("50");
            });
        });
        assertThat(backend.look(account)).isEqualTo(50);
    }

    @Test
    void set_through_the_dispatcher_publishes_exactly_one_event() {
        UUID account = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend();
        backend.give(account, 100);
        List<Event> events = new CopyOnWriteArrayList<>();
        Economy economy = new EconomyDispatcher(new PlayerPointsEconomy(backend, Runnable::run),
                new InterceptorBus(), events::add);

        assertThat(economy.set(account, new BigDecimal("30")).join()).isInstanceOf(EconomyResult.Success.class);

        assertThat(events).singleElement().isInstanceOfSatisfying(EconomyTransactionEvent.class, event -> {
            assertThat(event.getTransaction().type()).isEqualTo(TransactionType.ADMIN_SET);
            assertThat(event.getTransaction().target()).isEqualTo(account);
            assertThat(event.getTransaction().balanceBefore()).isEqualByComparingTo("100");
            assertThat(event.getTransaction().balanceAfter()).isEqualByComparingTo("30");
        });
    }

    @Test
    void amount_beyond_int_range_is_Rejected() {
        UUID account = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend();
        backend.give(account, 100);
        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);
        BigDecimal beyond = BigDecimal.valueOf(Integer.MAX_VALUE).add(BigDecimal.ONE);

        assertThat(List.of(
                economy.deposit(account, beyond).join(),
                economy.withdraw(account, beyond).join(),
                economy.set(account, beyond).join(),
                economy.transfer(account, UUID.randomUUID(), beyond).join()))
                .allSatisfy(result -> assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                        rejected -> {
                            assertThat(rejected.code()).isEqualTo("playerpoints:out_of_range");
                            assertThat(rejected.reason()).contains(String.valueOf(Integer.MAX_VALUE));
                        }));
        assertThat(backend.look(account)).isEqualTo(100);
    }

    @Test
    void five_point_zero_is_accepted() {
        UUID account = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend();
        Economy raw = new PlayerPointsEconomy(backend, Runnable::run);
        Economy dispatched = new EconomyDispatcher(raw, new InterceptorBus(), event -> { });

        assertThat(dispatched.deposit(account, new BigDecimal("5.0")).join())
                .isInstanceOfSatisfying(EconomyResult.Success.class,
                        success -> assertThat(success.newBalance()).isEqualByComparingTo("5"));
        assertThat(raw.deposit(account, new BigDecimal("5.0")).join()).isInstanceOf(EconomyResult.Success.class);
        assertThat(backend.look(account)).isEqualTo(10);
    }

    @Test
    void concurrent_withdrawals_never_overdraw() throws Exception {
        UUID account = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend();
        backend.set(account, 100); // exactly 10 withdrawals of 10

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            Economy economy = new PlayerPointsEconomy(backend, pool);
            int attempts = 50; // far more than the balance allows

            CompletableFuture<?>[] futures = new CompletableFuture<?>[attempts];
            for (int i = 0; i < attempts; i++) {
                futures[i] = economy.withdraw(account, TEN);
            }
            CompletableFuture.allOf(futures).join();

            long successes = 0;
            for (CompletableFuture<?> future : futures) {
                if (((EconomyResult) future.join()) instanceof EconomyResult.Success) {
                    successes++;
                }
            }
            // Without per-account locking this races and overdraws; with it,
            // exactly 10 succeed and the balance never goes negative.
            assertThat(successes).isEqualTo(10);
            assertThat(backend.look(account)).isZero();
        } finally {
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
