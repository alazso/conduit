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
 * that mirrors EssentialsX: no account can be created, deleted or renamed.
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
    void createAccount_for_an_unknown_uuid_is_ProviderError_and_creates_nothing() {
        EconomyResult result = economy.createAccount(unknown).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                error -> assertThat(error.message()).contains("first joins"));
        assertThat(backend.hasAccount(unknown)).isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    void createAccount_for_an_existing_account_succeeds_with_its_balance() {
        EconomyResult result = economy.createAccount(known).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.newBalance()).isEqualByComparingTo("75.00"));
        assertThat(events).isEmpty();
    }

    @Test
    void deleteAccount_for_an_existing_account_is_ProviderError_and_keeps_the_account() {
        EconomyResult result = economy.deleteAccount(known).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                error -> assertThat(error.message()).contains("cannot delete"));
        assertThat(backend.hasAccount(known)).isTrue();
        assertThat(backend.balance(known)).isEqualByComparingTo("75.00");
        assertThat(events).isEmpty();
    }

    @Test
    void deleteAccount_for_an_unknown_uuid_is_AccountNotFound() {
        assertThat(economy.deleteAccount(unknown).join()).isInstanceOf(EconomyResult.AccountNotFound.class);
        assertThat(events).isEmpty();
    }

    @Test
    void renameAccount_for_an_existing_account_is_ProviderError() {
        EconomyResult result = economy.renameAccount(known, "Renamed").join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                error -> assertThat(error.message()).contains("keeps no name"));
        assertThat(events).isEmpty();
    }

    @Test
    void renameAccount_for_an_unknown_uuid_is_AccountNotFound() {
        assertThat(economy.renameAccount(unknown, "Renamed").join()).isInstanceOf(EconomyResult.AccountNotFound.class);
        assertThat(events).isEmpty();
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
