package so.alaz.conduit.bridge.playerpoints;

import org.bukkit.event.Event;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.exception.CapabilityNotSupportedException;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Account lifecycle, host refusals and read failures in the PlayerPoints bridge,
 * against a fake that mirrors PlayerPoints: every UUID has an account.
 */
class PlayerPointsEconomyLifecycleTest {

    private static final BigDecimal TEN = new BigDecimal("10");

    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();
    private final List<Event> events = new CopyOnWriteArrayList<>();

    private FakePlayerPointsBackend backend;
    private Economy economy;

    @BeforeEach
    void setUp() {
        backend = new FakePlayerPointsBackend();
        backend.set(alice, 75);
        economy = dispatched(backend);
    }

    @Test
    void deleteAccount_is_Unsupported_and_leaves_the_balance_unchanged() {
        EconomyResult result = economy.deleteAccount(alice).join();

        assertThat(result).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(backend.look(alice)).isEqualTo(75);
        assertThat(events).isEmpty();
    }

    @Test
    void renameAccount_is_Unsupported() {
        EconomyResult result = economy.renameAccount(alice, "Renamed").join();

        assertThat(result).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(backend.look(alice)).isEqualTo(75);
        assertThat(events).isEmpty();
    }

    @Test
    void createAccount_is_Unsupported_and_changes_nothing() {
        assertThat(economy.createAccount(alice).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(economy.createAccount(bob).join()).isInstanceOf(EconomyResult.Unsupported.class);

        assertThat(backend.look(alice)).isEqualTo(75);
        assertThat(backend.look(bob)).isZero();
        assertThat(events).isEmpty();
    }

    @Test
    void lifecycle_declines_do_not_call_the_host() {
        int before = backend.hostCalls();

        assertThat(economy.createAccount(alice).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(economy.deleteAccount(alice).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(economy.renameAccount(alice, "Renamed").join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(backend.hostCalls()).isEqualTo(before);
        assertThat(events).isEmpty();
    }

    @Test
    void relationship_queries_answer_a_set() {
        assertThat(economy.accountsWithOwnerOf(alice).join()).containsExactly(alice);
        assertThat(economy.accountsWithAccessTo(alice).join()).containsExactly(alice);
        assertThat(economy.accountsWithMembershipTo(alice).join()).isEmpty();
    }

    @Test
    void refused_give_take_set_are_Rejected_with_playerpoints_code() {
        backend.vetoChanges();
        String prefix = economy.getName().toLowerCase(Locale.ROOT) + ":";

        assertRejected(settled(economy.deposit(alice, TEN)), "playerpoints:give_refused", prefix);
        assertRejected(settled(economy.withdraw(alice, TEN)), "playerpoints:take_refused", prefix);
        assertRejected(settled(economy.set(alice, TEN)), "playerpoints:set_refused", prefix);
        assertThat(settled(economy.transfer(alice, bob, TEN))).isInstanceOf(EconomyResult.ProviderError.class);

        assertThat(backend.look(alice)).isEqualTo(75);
        assertThat(backend.look(bob)).isZero();
        assertThat(events).isEmpty();
    }

    @Test
    void throwing_give_take_set_are_Indeterminate() {
        FakePlayerPointsBackend throwing = new FakePlayerPointsBackend() {
            @Override
            public boolean give(@NotNull UUID uuid, int amount) {
                throw new PlayerPointsBackendException("simulated give failure", null);
            }

            @Override
            public boolean take(@NotNull UUID uuid, int amount) {
                throw new PlayerPointsBackendException("simulated take failure", null);
            }

            @Override
            public boolean set(@NotNull UUID uuid, int amount) {
                throw new PlayerPointsBackendException("simulated set failure", null);
            }

            @Override
            public int look(@NotNull UUID uuid) {
                return 75;
            }
        };
        Economy failing = dispatched(throwing);

        assertIndeterminate(settled(failing.deposit(alice, TEN)));
        assertIndeterminate(settled(failing.withdraw(alice, TEN)));
        assertIndeterminate(settled(failing.set(alice, TEN)));
        assertThat(events).isEmpty();
    }

    @Test
    void failed_balance_read_completes_exceptionally() {
        backend.failReads();

        assertThatThrownBy(() -> economy.getBalance(alice).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(PlayerPointsBackendException.class);
    }

    @Test
    void preflight_capability_is_not_declared() {
        assertThat(economy.capabilities()).doesNotContain(Capability.ECONOMY_PREFLIGHT);
        assertThatThrownBy(() -> economy.canDeposit(alice, TEN))
                .isInstanceOf(CapabilityNotSupportedException.class);
    }

    private Economy dispatched(PlayerPointsBackend target) {
        return new EconomyDispatcher(new PlayerPointsEconomy(target, Runnable::run), new InterceptorBus(), events::add);
    }

    private static void assertRejected(EconomyResult result, String code, String prefix) {
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class, rejected -> assertThat(rejected.code())
                .isEqualTo(code)
                .startsWith(prefix)
                .isEqualTo(code.toLowerCase(Locale.ROOT)));
    }

    private static void assertIndeterminate(EconomyResult result) {
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown -> {
            assertThat(unknown.operationId()).isNull();
            assertThat(unknown.cause()).isInstanceOf(PlayerPointsBackendException.class);
        });
    }

    private static EconomyResult settled(CompletableFuture<EconomyResult> future) {
        assertThat(future).isCompleted();
        return future.join();
    }
}
