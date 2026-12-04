package so.alaz.conduit.bridge.essentialsx;

import org.bukkit.event.Event;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.economy.EconomyDispatcher;
import so.alaz.conduit.core.interceptor.InterceptorBus;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Account lifecycle and read failures in the EssentialsX bridge, against a fake
 * that mirrors EssentialsX: an account appears only on a first join.
 */
class EssentialsXEconomyLifecycleTest {

    private final UUID known = UUID.randomUUID();
    private final UUID unknown = UUID.randomUUID();
    private final List<Event> events = new CopyOnWriteArrayList<>();

    private FakeEssentialsBackend backend;
    private Economy economy;

    @BeforeEach
    void setUp() {
        backend = new FakeEssentialsBackend();
        backend.join(known);
        backend.setBalance(known, new BigDecimal("75.00"));
        economy = new EconomyDispatcher(new EssentialsXEconomy(backend, Runnable::run), new InterceptorBus(), events::add);
    }

    @Test
    void createAccount_is_Unsupported_and_creates_nothing() {
        assertThat(economy.createAccount(unknown).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(economy.createAccount(known).join()).isInstanceOf(EconomyResult.Unsupported.class);

        assertThat(backend.hasAccount(unknown)).isFalse();
        assertThat(backend.balance(known)).isEqualByComparingTo("75.00");
        assertThat(events).isEmpty();
    }

    @Test
    void deleteAccount_is_Unsupported_and_keeps_the_account() {
        assertThat(economy.deleteAccount(known).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(economy.deleteAccount(unknown).join()).isInstanceOf(EconomyResult.Unsupported.class);

        assertThat(backend.hasAccount(known)).isTrue();
        assertThat(backend.balance(known)).isEqualByComparingTo("75.00");
        assertThat(events).isEmpty();
    }

    @Test
    void renameAccount_is_Unsupported() {
        assertThat(economy.renameAccount(known, "Renamed").join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(economy.renameAccount(unknown, "Renamed").join()).isInstanceOf(EconomyResult.Unsupported.class);

        assertThat(backend.hasAccount(unknown)).isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    void lifecycle_declines_do_not_call_the_host() {
        backend.failReads();

        assertThat(economy.createAccount(known).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(economy.deleteAccount(known).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(economy.renameAccount(known, "Renamed").join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(backend.writeAttempts()).isEqualTo(1);
    }

    @Test
    void credit_and_set_to_an_unknown_uuid_are_AccountNotFound_and_create_nothing() {
        assertThat(economy.deposit(unknown, new BigDecimal("5.00")).join())
                .isInstanceOf(EconomyResult.AccountNotFound.class);
        assertThat(economy.set(unknown, new BigDecimal("5.00")).join())
                .isInstanceOf(EconomyResult.AccountNotFound.class);
        assertThat(economy.transfer(known, unknown, new BigDecimal("5.00")).join())
                .isInstanceOf(EconomyResult.AccountNotFound.class);

        assertThat(backend.hasAccount(unknown)).isFalse();
        assertThat(backend.balance(known)).isEqualByComparingTo("75.00");
        assertThat(events).isEmpty();
    }

    @Test
    void relationship_queries_answer_a_set() {
        assertThat(economy.accountsWithOwnerOf(known).join()).containsExactly(known);
        assertThat(economy.accountsWithAccessTo(known).join()).containsExactly(known);
        assertThat(economy.accountsWithMembershipTo(known).join()).isEmpty();
        assertThat(economy.accountsWithOwnerOf(unknown).join()).isEmpty();
        assertThat(economy.accountsWithAccessTo(unknown).join()).isEmpty();
    }

    @Test
    void failed_balance_read_completes_exceptionally() {
        backend.failReads();

        assertThatThrownBy(() -> economy.getBalance(known).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(EssentialsBackendException.class);
    }

    @Test
    void failed_balance_read_during_a_mutation_is_Indeterminate_and_publishes_nothing() {
        backend.failReads();

        EconomyResult result = economy.deposit(known, new BigDecimal("5.00")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.cause()).isInstanceOf(EssentialsBackendException.class));
        assertThat(events).isEmpty();
    }
}
