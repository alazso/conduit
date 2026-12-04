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
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Host write refusals and read failures in the EssentialsX bridge. Each write
 * refusal resolves to a completed future with a typed result and publishes no
 * event through the Conduit dispatcher; a refusal made before writing leaves
 * the balance unchanged. A failed balance read fails the future.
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
    void deposit_above_max_money_is_Rejected_naming_the_limit() {
        EconomyResult result = settled(dispatched(backend).deposit(alice, new BigDecimal("950.00")));

        assertRejected(result, "essentialsx:max_money", "max-money", "1000.00");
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
    void set_above_max_money_is_Rejected_naming_the_limit() {
        EconomyResult result = settled(dispatched(backend).set(alice, new BigDecimal("1000.01")));

        assertRejected(result, "essentialsx:max_money", "max-money", "1000.00");
        assertNothingChanged();
    }

    @Test
    void set_below_min_money_is_Rejected_naming_the_limit() {
        EconomyResult result = settled(dispatched(backend).set(alice, new BigDecimal("49.99")));

        assertRejected(result, "essentialsx:min_money", "min-money", "50.00");
        assertNothingChanged();
    }

    @Test
    void deposit_that_leaves_the_balance_below_min_money_is_Rejected() {
        backend.minBalance(new BigDecimal("-10000"));
        backend.setBalance(alice, new BigDecimal("-30.00"));
        backend.minBalance(BigDecimal.ZERO);

        EconomyResult result = settled(dispatched(backend).deposit(alice, new BigDecimal("10.00")));

        assertRejected(result, "essentialsx:min_money", "min-money");
        assertThat(backend.balance(alice)).isEqualByComparingTo("-30.00");
        assertThat(events).isEmpty();
    }

    @Test
    void transfer_debit_below_min_money_is_InsufficientFunds() {
        EconomyResult result = settled(dispatched(backend).transfer(alice, bob, new BigDecimal("60.00")));

        assertThat(result).isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertNothingChanged();
    }

    @Test
    void transfer_credit_above_max_money_is_Rejected_and_writes_nothing_to_the_host() {
        backend.minBalance(BigDecimal.ZERO);
        backend.setBalance(bob, new BigDecimal("990.00"));
        int writesBefore = backend.writeAttempts();

        EconomyResult result = settled(dispatched(backend).transfer(alice, bob, new BigDecimal("20.00")));

        assertRejected(result, "essentialsx:max_money", "max-money", "1000.00");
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
    void disabled_host_economy_refuses_deposit_and_set_with_Rejected_and_no_event() {
        backend.disableEconomy();
        Economy economy = dispatched(backend);

        assertRejected(settled(economy.deposit(alice, new BigDecimal("10.00"))),
                "essentialsx:economy_disabled", "disable-eco");
        assertRejected(settled(economy.set(alice, new BigDecimal("500.00"))),
                "essentialsx:economy_disabled", "disable-eco");
        assertThat(settled(economy.withdraw(alice, new BigDecimal("10.00"))))
                .isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertThat(settled(economy.transfer(alice, bob, new BigDecimal("10.00"))))
                .isInstanceOf(EconomyResult.InsufficientFunds.class);

        assertThat(backend.stored(alice)).isEqualByComparingTo("100.00");
        assertThat(backend.stored(bob)).isEqualByComparingTo("100.00");
        assertThat(events).isEmpty();
    }

    @Test
    void every_typed_write_failure_maps_to_a_result_on_deposit_withdraw_set_and_the_transfer_debit() {
        BigDecimal ten = new BigDecimal("10.00");

        Economy maxRefusing = dispatched(failingWrites(() -> new EssentialsMaxMoneyException("max-money", null)));
        assertRejected(settled(maxRefusing.deposit(alice, ten)), "essentialsx:max_money");
        assertRejected(settled(maxRefusing.withdraw(alice, ten)), "essentialsx:max_money");
        assertRejected(settled(maxRefusing.set(alice, ten)), "essentialsx:max_money");
        assertRejected(settled(maxRefusing.transfer(alice, bob, ten)), "essentialsx:max_money");

        Economy minRefusing = dispatched(failingWrites(() -> new EssentialsMinMoneyException("min-money", null)));
        assertRejected(settled(minRefusing.deposit(alice, ten)), "essentialsx:min_money");
        assertThat(settled(minRefusing.withdraw(alice, ten))).isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertRejected(settled(minRefusing.set(alice, ten)), "essentialsx:min_money");
        assertThat(settled(minRefusing.transfer(alice, bob, ten))).isInstanceOf(EconomyResult.InsufficientFunds.class);

        Economy disabled = dispatched(failingWrites(() -> new EssentialsEconomyDisabledException("disable-eco", null)));
        assertRejected(settled(disabled.deposit(alice, ten)), "essentialsx:economy_disabled");
        assertRejected(settled(disabled.withdraw(alice, ten)), "essentialsx:economy_disabled");
        assertRejected(settled(disabled.set(alice, ten)), "essentialsx:economy_disabled");
        assertRejected(settled(disabled.transfer(alice, bob, ten)), "essentialsx:economy_disabled");

        Economy failing = dispatched(failingWrites(() -> new EssentialsBackendException("host failure", null)));
        assertThat(settled(failing.deposit(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(failing.withdraw(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(failing.set(alice, ten))).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(settled(failing.transfer(alice, bob, ten))).isInstanceOf(EconomyResult.ProviderError.class);

        Economy writeFailed = dispatched(failingWrites(() -> new EssentialsWriteFailedException("write failed", null)));
        assertIndeterminate(settled(writeFailed.deposit(alice, ten)));
        assertIndeterminate(settled(writeFailed.withdraw(alice, ten)));
        assertIndeterminate(settled(writeFailed.set(alice, ten)));
        assertIndeterminate(settled(writeFailed.transfer(alice, bob, ten)));

        assertThat(events).isEmpty();
    }

    @Test
    void host_refusal_codes_are_namespaced_lower_case() {
        Economy economy = dispatched(backend);
        String prefix = economy.getName().toLowerCase(Locale.ROOT) + ":";
        EconomyResult aboveMax = settled(economy.deposit(alice, new BigDecimal("950.00")));
        EconomyResult belowMin = settled(economy.set(alice, new BigDecimal("1.00")));
        backend.disableEconomy();
        EconomyResult disabled = settled(economy.set(alice, new BigDecimal("1.00")));

        assertThat(List.of(aboveMax, belowMin, disabled))
                .allSatisfy(result -> assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                        rejected -> assertThat(rejected.code())
                                .startsWith(prefix)
                                .isEqualTo(rejected.code().toLowerCase(Locale.ROOT))
                                .matches("essentialsx:[a-z_]+")))
                .extracting(result -> ((EconomyResult.Rejected) result).code())
                .containsExactly("essentialsx:max_money", "essentialsx:min_money", "essentialsx:economy_disabled");
    }

    @Test
    void failed_host_read_fails_the_future() {
        backend.failReads();
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        Throwable failure = catchThrowable(() -> economy.getBalance(alice).join());

        assertThat(failure).isInstanceOf(CompletionException.class)
                .cause().isInstanceOf(EssentialsBackendException.class);
    }

    @Test
    void canDeposit_is_false_for_an_amount_the_host_would_refuse() {
        Economy economy = dispatched(backend);

        assertThat(economy.capabilities()).contains(Capability.ECONOMY_PREFLIGHT);
        assertThat(economy.canDeposit(alice, new BigDecimal("900.00")).join()).isTrue();
        assertThat(economy.canDeposit(alice, new BigDecimal("900.01")).join()).isFalse();
        assertThat(economy.canDeposit(UUID.randomUUID(), new BigDecimal("1.00")).join()).isFalse();
        assertRejected(settled(economy.deposit(alice, new BigDecimal("900.01"))), "essentialsx:max_money");
    }

    @Test
    void canDeposit_is_false_for_a_deposit_that_leaves_the_balance_below_zero() {
        backend.minBalance(new BigDecimal("-10000"));
        backend.setBalance(alice, new BigDecimal("-30.00"));
        backend.minBalance(BigDecimal.ZERO);
        Economy economy = dispatched(backend);

        assertThat(economy.canDeposit(alice, new BigDecimal("10.00")).join()).isFalse();
        assertRejected(settled(economy.deposit(alice, new BigDecimal("10.00"))), "essentialsx:min_money");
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

    private static void assertRejected(EconomyResult result, String code, String... reasonParts) {
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class, rejected -> {
            assertThat(rejected.code()).isEqualTo(code);
            for (String part : reasonParts) {
                assertThat(rejected.reason()).contains(part);
            }
        });
    }

    private static void assertIndeterminate(EconomyResult result) {
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown -> {
            assertThat(unknown.operationId()).isNull();
            assertThat(unknown.cause()).isInstanceOf(EssentialsWriteFailedException.class);
        });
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
