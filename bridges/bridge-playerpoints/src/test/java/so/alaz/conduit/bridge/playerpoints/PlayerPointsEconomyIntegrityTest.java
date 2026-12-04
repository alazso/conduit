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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Money-integrity tests for the PlayerPoints bridge: transfer outcomes when the
 * native {@code pay} fails, transfer and set entries, account guards, and
 * concurrent read-modify-write safety.
 */
class PlayerPointsEconomyIntegrityTest {

    private static final BigDecimal TEN = new BigDecimal("10");

    @Test
    void pay_throwing_is_Indeterminate() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean pay(@NotNull UUID source, @NotNull UUID target, int amount) {
                throw new PlayerPointsBackendException("simulated transfer failure", null);
            }
        };
        backend.give(from, 100);

        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown -> {
            assertThat(unknown.operationId()).isNull();
            assertThat(unknown.cause()).isInstanceOf(PlayerPointsBackendException.class);
        });
    }

    @Test
    void pay_false_with_both_unchanged_is_ProviderError() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend();
        backend.give(from, 100);
        backend.give(to, 5);
        backend.vetoChanges();

        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                error -> assertThat(error.message()).contains("unchanged"));
        assertThat(backend.look(from)).isEqualTo(100);
        assertThat(backend.look(to)).isEqualTo(5);
    }

    @Test
    void pay_false_with_a_changed_balance_is_Indeterminate() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // PlayerPoints debited the source, the credit failed and its refund failed too.
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean pay(@NotNull UUID source, @NotNull UUID target, int amount) {
                take(source, amount);
                return false;
            }
        };
        backend.give(from, 100);

        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown -> {
            assertThat(unknown.operationId()).isNull();
            assertThat(unknown.message()).contains("100 to 60");
        });
    }

    @Test
    void pay_false_with_only_the_recipient_changed_is_Indeterminate() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // PlayerPoints credited the recipient and answered false without debiting the source.
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean pay(@NotNull UUID source, @NotNull UUID target, int amount) {
                give(target, amount);
                return false;
            }
        };
        backend.give(from, 100);
        backend.give(to, 5);

        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown -> {
            assertThat(unknown.operationId()).isNull();
            assertThat(unknown.message()).contains(from + " 100 to 100", to + " 5 to 45");
        });
        assertThat(backend.look(from)).isEqualTo(100);
        assertThat(backend.look(to)).isEqualTo(45);
    }

    @Test
    void pay_false_with_a_failed_read_back_is_Indeterminate() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean pay(@NotNull UUID source, @NotNull UUID target, int amount) {
                failReads();
                return false;
            }
        };
        backend.give(from, 100);

        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.cause()).isInstanceOf(PlayerPointsBackendException.class));
    }

    @Test
    void transfer_supplies_both_entries() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend();
        backend.give(from, 100);
        backend.give(to, 5);
        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);

        EconomyResult result = economy.transfer(from, to, new BigDecimal("40"), "trade").join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.newBalance()).isEqualByComparingTo("60");
            assertThat(success.transaction()).isEqualTo(success.entries().get(0));
            assertThat(success.entries()).satisfiesExactly(
                    out -> {
                        assertThat(out.type()).isEqualTo(TransactionType.TRANSFER_OUT);
                        assertThat(out.target()).isEqualTo(from);
                        assertThat(out.balanceBefore()).isEqualByComparingTo("100");
                        assertThat(out.balanceAfter()).isEqualByComparingTo("60");
                        assertThat(out.reason()).isEqualTo("trade");
                    },
                    in -> {
                        assertThat(in.type()).isEqualTo(TransactionType.TRANSFER_IN);
                        assertThat(in.target()).isEqualTo(to);
                        assertThat(in.amount()).isEqualByComparingTo("40");
                        assertThat(in.balanceBefore()).isEqualByComparingTo("5");
                        assertThat(in.balanceAfter()).isEqualByComparingTo("45");
                        assertThat(in.reason()).isEqualTo("trade");
                    });
        });
    }

    @Test
    void source_only_entry_when_recipient_cannot_be_stated() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // A change made outside the bridge credits the recipient while pay runs.
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean pay(@NotNull UUID source, @NotNull UUID target, int amount) {
                boolean paid = super.pay(source, target, amount);
                give(target, 7);
                return paid;
            }
        };
        backend.give(from, 100);
        List<Event> events = new CopyOnWriteArrayList<>();
        Economy economy = new EconomyDispatcher(new PlayerPointsEconomy(backend, Runnable::run),
                new InterceptorBus(), events::add);

        EconomyResult result = economy.transfer(from, to, new BigDecimal("40")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.newBalance()).isEqualByComparingTo("60");
            assertThat(success.entries()).singleElement()
                    .satisfies(out -> assertThat(out.type()).isEqualTo(TransactionType.TRANSFER_OUT));
        });
        assertThat(events).singleElement().isInstanceOfSatisfying(EconomyTransactionEvent.class,
                event -> assertThat(event.getTransaction().type()).isEqualTo(TransactionType.TRANSFER_OUT));
        assertThat(backend.look(to)).isEqualTo(47);
    }

    @Test
    void deposit_and_withdrawal_whose_applied_change_differs_are_Indeterminate() {
        UUID account = UUID.randomUUID();
        // A listener of the change event doubles gains and halves takes.
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean give(@NotNull UUID uuid, int amount) {
                return super.give(uuid, amount * 2);
            }

            @Override
            public boolean take(@NotNull UUID uuid, int amount) {
                return super.take(uuid, amount / 2);
            }
        };
        backend.set(account, 100);
        List<Event> events = new CopyOnWriteArrayList<>();
        Economy economy = new EconomyDispatcher(new PlayerPointsEconomy(backend, Runnable::run),
                new InterceptorBus(), events::add);

        EconomyResult deposit = economy.deposit(account, TEN).join();
        EconomyResult withdrawal = economy.withdraw(account, TEN).join();

        assertThat(deposit).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown ->
                assertThat(unknown.message()).contains("deposit").contains("reads 120 instead of 110"));
        assertThat(withdrawal).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown ->
                assertThat(unknown.message()).contains("withdrawal").contains("reads 115 instead of 110"));
        assertThat(events).isEmpty();
        assertThat(backend.look(account)).isEqualTo(115);
    }

    @Test
    void transfer_whose_source_change_differs_is_Indeterminate() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // A listener of the sender's change event lowers the amount taken by one point.
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean pay(@NotNull UUID source, @NotNull UUID target, int amount) {
                boolean paid = super.pay(source, target, amount);
                give(source, 1);
                return paid;
            }
        };
        backend.give(from, 100);
        List<Event> events = new CopyOnWriteArrayList<>();
        Economy economy = new EconomyDispatcher(new PlayerPointsEconomy(backend, Runnable::run),
                new InterceptorBus(), events::add);

        EconomyResult result = economy.transfer(from, to, new BigDecimal("40")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown ->
                assertThat(unknown.message()).contains("transfer").contains(from.toString())
                        .contains("reads 61 instead of 60"));
        assertThat(events).isEmpty();
        assertThat(backend.look(from)).isEqualTo(61);
        assertThat(backend.look(to)).isEqualTo(40);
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
    void deposit_that_would_take_the_balance_beyond_int_range_is_Rejected_before_give() {
        UUID account = UUID.randomUUID();
        AtomicInteger gives = new AtomicInteger();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean give(@NotNull UUID uuid, int amount) {
                gives.incrementAndGet();
                return super.give(uuid, amount);
            }
        };
        backend.set(account, Integer.MAX_VALUE - 10);
        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);

        assertThat(economy.deposit(account, new BigDecimal("11")).join())
                .isInstanceOfSatisfying(EconomyResult.Rejected.class, rejected -> {
                    assertThat(rejected.code()).isEqualTo("playerpoints:out_of_range");
                    assertThat(rejected.reason()).contains(String.valueOf(Integer.MAX_VALUE));
                });
        assertThat(gives).hasValue(0);
        assertThat(backend.look(account)).isEqualTo(Integer.MAX_VALUE - 10);

        assertThat(economy.deposit(account, TEN).join()).isInstanceOf(EconomyResult.Success.class);
        assertThat(backend.look(account)).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void transfer_that_would_take_the_recipient_beyond_int_range_is_Rejected_before_pay() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        AtomicInteger pays = new AtomicInteger();
        FakePlayerPointsBackend backend = new FakePlayerPointsBackend() {
            @Override
            public boolean pay(@NotNull UUID source, @NotNull UUID target, int amount) {
                pays.incrementAndGet();
                return super.pay(source, target, amount);
            }
        };
        backend.give(from, 1000);
        backend.set(to, Integer.MAX_VALUE - 500);
        Economy economy = new PlayerPointsEconomy(backend, Runnable::run);

        assertThat(economy.transfer(from, to, new BigDecimal("501")).join())
                .isInstanceOfSatisfying(EconomyResult.Rejected.class, rejected -> {
                    assertThat(rejected.code()).isEqualTo("playerpoints:out_of_range");
                    assertThat(rejected.reason()).contains(to.toString());
                });
        assertThat(pays).hasValue(0);
        assertThat(backend.look(from)).isEqualTo(1000);
        assertThat(backend.look(to)).isEqualTo(Integer.MAX_VALUE - 500);

        assertThat(economy.transfer(from, to, new BigDecimal("500")).join()).isInstanceOf(EconomyResult.Success.class);
        assertThat(backend.look(from)).isEqualTo(500);
        assertThat(backend.look(to)).isEqualTo(Integer.MAX_VALUE);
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
