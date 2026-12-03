package so.alaz.conduit.bridge.essentialsx;

import org.bukkit.event.Event;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.economy.EconomyDispatcher;
import so.alaz.conduit.core.interceptor.InterceptorBus;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Host write refusals in the EssentialsX bridge: each resolves to a completed
 * future with a typed result, leaves the balance unchanged and publishes no
 * event through the Conduit dispatcher.
 */
class EssentialsXEconomyHostLimitTest {

    private static final BigDecimal MAX = new BigDecimal("1000.00");
    private static final BigDecimal MIN = new BigDecimal("50.00");

    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();
    private final List<Event> events = new CopyOnWriteArrayList<>();

    private FakeEssentialsBackend backend;

    @BeforeEach
    void setUp() {
        backend = new FakeEssentialsBackend();
        backend.join(alice);
        backend.join(bob);
        backend.setBalance(alice, new BigDecimal("100.00"));
        backend.setBalance(bob, new BigDecimal("100.00"));
        backend.maxBalance(MAX);
        backend.minBalance(MIN);
    }

    @Test
    void deposit_above_max_money_is_ProviderError_naming_the_limit() {
        EconomyResult result = settled(dispatched(backend).deposit(alice, new BigDecimal("950.00")));

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class, error -> {
            assertThat(error.message()).contains("max-money").contains("1000.00");
            assertThat(error.cause()).isInstanceOf(EssentialsMaxMoneyException.class);
        });
        assertNothingChanged();
    }

    @Test
    void withdraw_below_min_money_is_InsufficientFunds() {
        EconomyResult result = settled(dispatched(backend).withdraw(alice, new BigDecimal("60.00")));

        assertThat(result).isInstanceOfSatisfying(EconomyResult.InsufficientFunds.class, funds -> {
            assertThat(funds.balance()).isEqualByComparingTo("100.00");
            assertThat(funds.requested()).isEqualByComparingTo("60.00");
        });
        assertNothingChanged();
    }

    @Test
    void set_above_max_money_is_ProviderError_naming_the_limit() {
        EconomyResult result = settled(dispatched(backend).set(alice, new BigDecimal("1000.01")));

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                error -> assertThat(error.message()).contains("max-money").contains("1000.00"));
        assertNothingChanged();
    }

    @Test
    void set_below_min_money_is_ProviderError_naming_the_limit() {
        EconomyResult result = settled(dispatched(backend).set(alice, new BigDecimal("49.99")));

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                error -> assertThat(error.message()).contains("min-money").contains("50.00"));
        assertNothingChanged();
    }

    @Test
    void transfer_debit_below_min_money_is_InsufficientFunds() {
        EconomyResult result = settled(dispatched(backend).transfer(alice, bob, new BigDecimal("60.00")));

        assertThat(result).isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertNothingChanged();
    }

    @Test
    void transfer_credit_above_max_money_is_ProviderError_and_writes_nothing_to_the_host() {
        backend.minBalance(BigDecimal.ZERO);
        backend.setBalance(bob, new BigDecimal("990.00"));
        int writesBefore = backend.writeAttempts();

        EconomyResult result = settled(dispatched(backend).transfer(alice, bob, new BigDecimal("20.00")));

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class, error -> {
            assertThat(error.message()).contains("max-money").contains("1000.00");
            assertThat(error.cause()).isInstanceOf(EssentialsMaxMoneyException.class);
        });
        assertThat(backend.writeAttempts()).isEqualTo(writesBefore);
        assertThat(backend.balance(alice)).isEqualByComparingTo("100.00");
        assertThat(backend.balance(bob)).isEqualByComparingTo("990.00");
        assertThat(events).isEmpty();
    }

    @Test
    void transfer_with_an_unreadable_max_money_is_ProviderError_and_writes_nothing_to_the_host() {
        FakeEssentialsBackend unreadableLimit = new FakeEssentialsBackend() {
            @Override
            public @NotNull BigDecimal maxBalance() {
                throw new EssentialsBackendException("max-money unreadable", null);
            }
        };
        unreadableLimit.join(alice);
        unreadableLimit.join(bob);
        unreadableLimit.setBalance(alice, new BigDecimal("100.00"));
        int writesBefore = unreadableLimit.writeAttempts();

        EconomyResult result = settled(dispatched(unreadableLimit).transfer(alice, bob, new BigDecimal("20.00")));

        assertThat(result).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(unreadableLimit.writeAttempts()).isEqualTo(writesBefore);
        assertThat(unreadableLimit.balance(alice)).isEqualByComparingTo("100.00");
        assertThat(events).isEmpty();
    }

    @Test
    void disabled_host_economy_refuses_deposit_and_set_with_ProviderError_and_no_event() {
        backend.disableEconomy();
        Economy economy = dispatched(backend);

        assertThat(settled(economy.deposit(alice, new BigDecimal("10.00"))))
                .isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                        error -> assertThat(error.message()).contains("disable-eco"));
        assertThat(settled(economy.set(alice, new BigDecimal("500.00"))))
                .isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                        error -> assertThat(error.message()).contains("disable-eco"));
        assertThat(settled(economy.withdraw(alice, new BigDecimal("10.00"))))
                .isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertThat(settled(economy.transfer(alice, bob, new BigDecimal("10.00"))))
                .isInstanceOf(EconomyResult.InsufficientFunds.class);

        assertThat(backend.stored(alice)).isEqualByComparingTo("100.00");
        assertThat(backend.stored(bob)).isEqualByComparingTo("100.00");
        assertThat(events).isEmpty();
    }

    @Test
    void every_typed_write_failure_maps_to_a_result_on_deposit_withdraw_and_set() {
        BigDecimal ten = new BigDecimal("10.00");

        Economy maxRefusing = dispatched(failingWrites(() -> new EssentialsMaxMoneyException("max-money", null)));
        assertThat(settled(maxRefusing.deposit(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(maxRefusing.withdraw(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(maxRefusing.set(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);

        Economy minRefusing = dispatched(failingWrites(() -> new EssentialsMinMoneyException("min-money", null)));
        assertThat(settled(minRefusing.deposit(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(minRefusing.withdraw(alice, ten))).isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertThat(settled(minRefusing.set(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(minRefusing.transfer(alice, bob, ten))).isInstanceOf(EconomyResult.InsufficientFunds.class);

        Economy failing = dispatched(failingWrites(() -> new EssentialsBackendException("host failure", null)));
        assertThat(settled(failing.deposit(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(failing.withdraw(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(failing.set(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(failing.transfer(alice, bob, ten))).isInstanceOf(EconomyResult.ProviderError.class);

        assertThat(events).isEmpty();
    }

    @Test
    void canDeposit_is_false_for_an_amount_the_host_would_refuse() {
        Economy economy = dispatched(backend);

        assertThat(economy.capabilities()).contains(Capability.ECONOMY_PREFLIGHT);
        assertThat(economy.canDeposit(alice, new BigDecimal("900.00")).join()).isTrue();
        assertThat(economy.canDeposit(alice, new BigDecimal("900.01")).join()).isFalse();
        assertThat(economy.canDeposit(UUID.randomUUID(), new BigDecimal("1.00")).join()).isFalse();
        assertThat(settled(economy.deposit(alice, new BigDecimal("900.01"))))
                .isInstanceOf(EconomyResult.ProviderError.class);
    }

    @Test
    void canDeposit_is_false_for_a_deposit_that_leaves_the_balance_below_zero() {
        backend.minBalance(new BigDecimal("-10000"));
        backend.setBalance(alice, new BigDecimal("-30.00"));
        backend.minBalance(BigDecimal.ZERO);
        Economy economy = dispatched(backend);

        assertThat(economy.canDeposit(alice, new BigDecimal("10.00")).join()).isFalse();
        assertThat(settled(economy.deposit(alice, new BigDecimal("10.00"))))
                .isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(backend.balance(alice)).isEqualByComparingTo("-30.00");
        assertThat(events).isEmpty();

        assertThat(economy.canDeposit(alice, new BigDecimal("30.00")).join()).isTrue();
        assertThat(economy.canDeposit(alice, new BigDecimal("40.00")).join()).isTrue();
    }

    private Economy dispatched(EssentialsEconomyBackend target) {
        return new EconomyDispatcher(new EssentialsXEconomy(target, Runnable::run), new InterceptorBus(), events::add);
    }

    private FakeEssentialsBackend failingWrites(Supplier<RuntimeException> failure) {
        FakeEssentialsBackend failing = new FakeEssentialsBackend() {
            @Override
            public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
                throw failure.get();
            }

            @Override
            public @NotNull BigDecimal balance(@NotNull UUID uuid) {
                return new BigDecimal("100.00");
            }
        };
        failing.join(alice);
        failing.join(bob);
        return failing;
    }

    private static EconomyResult settled(CompletableFuture<EconomyResult> future) {
        assertThat(future).isCompleted();
        return future.join();
    }

    private void assertNothingChanged() {
        assertThat(backend.balance(alice)).isEqualByComparingTo("100.00");
        assertThat(backend.balance(bob)).isEqualByComparingTo("100.00");
        assertThat(events).isEmpty();
    }
}
