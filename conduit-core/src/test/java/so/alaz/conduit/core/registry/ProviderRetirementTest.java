package so.alaz.conduit.core.registry;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.event.EconomyAccountEvent;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.event.ProviderUnregisterEvent;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.api.model.AccountPermission;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.api.result.OperationResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.RecordingNativeEconomy;
import so.alaz.conduit.core.support.ScriptedEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers retired handles (after {@code unregister} and after the registrant
 * plugin is disabled) and the purge of a disabled plugin's registrations.
 */
class ProviderRetirementTest {

    private static final UUID ALICE = new UUID(0, 1);
    private static final UUID BOB = new UUID(0, 2);
    private static final BigDecimal TEN = new BigDecimal("10.00");

    private RecordingEventPublisher events;
    private InterceptorBus interceptors;
    private ProviderRegistryImpl registry;
    private Plugin owner;
    private Plugin other;

    @BeforeEach
    void setUp() {
        events = new RecordingEventPublisher();
        interceptors = new InterceptorBus();
        registry = new ProviderRegistryImpl(events, interceptors);
        owner = TestPlugins.named("Owner");
        other = TestPlugins.named("Other");
    }

    @Test
    void retired_handle_answers_provider_retired_without_reaching_the_delegate() {
        ScriptedEconomy provider = new ScriptedEconomy();
        registry.register(provider, owner, ServicePriority.Normal);
        Economy handle = registry.requireProvider(Economy.class);

        registry.unregister(provider);

        List<EconomyResult> results = List.of(
                handle.deposit(ALICE, TEN).join(),
                handle.deposit(ALICE, TEN, "reward").join(),
                handle.withdraw(ALICE, TEN).join(),
                handle.withdraw(ALICE, TEN, "fee").join(),
                handle.set(ALICE, TEN).join(),
                handle.transfer(ALICE, BOB, TEN).join(),
                handle.transfer(ALICE, BOB, TEN, "gift").join(),
                handle.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null, TEN,
                        ScriptedEconomy.COINS, null, null, null, Map.of(), CallerToken.ANONYMOUS)).join(),
                handle.transaction().deposit(ALICE, TEN).reason("builder").execute().join());

        assertThat(results).allSatisfy(ProviderRetirementTest::assertRetired);
        assertThat(provider.calls()).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
        assertThat(registry.getProvider(Economy.class)).isEmpty();
    }

    @Test
    void retired_handle_fails_reads_with_ProviderNotFoundException() {
        ScriptedEconomy scripted = new ScriptedEconomy();
        MockEconomy rich = MockEconomy.builder().name("Rich").withCurrency("coins", "$", 2).build();
        registry.register(scripted, owner, ServicePriority.Normal);
        registry.register(rich, owner, ServicePriority.Low);
        Economy plain = registry.getProvider("Scripted").orElseThrow();
        Economy handle = registry.getProvider("Rich").orElseThrow();
        MultiCurrencyEconomy multi = (MultiCurrencyEconomy) handle;
        TransactionalEconomy history = (TransactionalEconomy) handle;
        BankingEconomy banks = (BankingEconomy) handle;

        registry.unregister(scripted);
        registry.unregister(rich);

        List<CompletableFuture<?>> reads = List.of(
                plain.hasAccount(ALICE),
                plain.getBalance(ALICE),
                plain.getBalances(List.of(ALICE, BOB)),
                plain.accountsWithOwnerOf(ALICE),
                plain.accountsWithMembershipTo(ALICE),
                plain.accountsWithAccessTo(ALICE),
                plain.canDeposit(ALICE, TEN),
                plain.canWithdraw(ALICE, TEN),
                multi.getBalance(ALICE, handle.defaultCurrency()),
                multi.accountSupportsCurrency(ALICE, handle.defaultCurrency()),
                history.getTransactionHistory(ALICE, 10),
                banks.getBanks(),
                banks.getBankBalance("vault"),
                banks.isBankOwner("vault", ALICE),
                banks.isBankMember("vault", ALICE),
                banks.getBankMembers("vault"),
                banks.playerHasBankPermission("vault", ALICE, AccountPermission.BALANCE),
                banks.getBankMemberPermissions("vault", ALICE));

        assertThat(reads).allSatisfy(read -> assertThatThrownBy(read::join)
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(ProviderNotFoundException.class));
        assertThat(scripted.balanceReads()).isZero();
    }

    @Test
    void in_flight_call_completes_with_the_provider_outcome_and_is_published() {
        CompletableFuture<EconomyResult> pending = new CompletableFuture<>();
        RecordingNativeEconomy provider = new RecordingNativeEconomy().answering(request -> pending);
        registry.register(provider, owner, ServicePriority.Normal);
        Economy handle = registry.requireProvider(Economy.class);

        CompletableFuture<EconomyResult> inFlight = handle.transfer(ALICE, BOB, TEN);
        registry.unregister(provider);
        assertThat(inFlight).isNotDone();

        EconomyResult.Success committed = RecordingNativeEconomy.committed(provider.requests().get(0));
        pending.complete(committed);

        assertThat(inFlight.join()).isSameAs(committed);
        assertThat(events.ofType(EconomyTransactionEvent.class))
                .extracting(event -> event.getTransaction().id())
                .containsExactly(committed.entries().get(0).id(), committed.entries().get(1).id());
        assertRetired(handle.transfer(ALICE, BOB, TEN).join());
        assertThat(provider.requests()).hasSize(1);
    }

    @Test
    void retired_handle_answers_lifecycle_calls_without_reaching_the_delegate() {
        ScriptedEconomy scripted = new ScriptedEconomy();
        MockEconomy rich = MockEconomy.builder().name("Rich").withCurrency("coins", "$", 2).build();
        registry.register(scripted, owner, ServicePriority.Normal);
        registry.register(rich, owner, ServicePriority.Low);
        Economy plain = registry.getProvider("Scripted").orElseThrow();
        BankingEconomy banks = (BankingEconomy) registry.getProvider("Rich").orElseThrow();
        rich.createBank("vault", ALICE).join();

        registry.unregister(scripted);
        registry.unregister(rich);

        assertRetired(plain.createAccount(ALICE).join());
        assertRetired(plain.deleteAccount(ALICE).join());
        assertRetired(plain.renameAccount(ALICE, "Alice").join());
        assertRetired(banks.createBank("vault", ALICE).join());
        assertRetired(banks.deleteBank("vault").join());
        assertRetired(banks.bankDeposit("vault", ALICE, TEN).join());
        assertRetired(banks.bankWithdraw("vault", ALICE, TEN).join());
        assertThat(banks.setBankMemberPermission("vault", BOB, AccountPermission.DEPOSIT, true).join())
                .isInstanceOfSatisfying(OperationResult.Failure.class, failure -> assertThat(failure.reason())
                        .isEqualTo("The provider behind this handle is no longer registered"));
        assertThat(scripted.calls()).isEmpty();
        assertThat(rich.getBanks().join()).containsExactly("vault");
        assertThat(rich.getBankMemberPermissions("vault", BOB).join()).isEmpty();
        assertThat(events.ofType(EconomyAccountEvent.class)).isEmpty();
    }

    @Test
    void handle_retires_when_the_registrant_plugin_is_disabled() {
        ScriptedEconomy scripted = new ScriptedEconomy();
        MockEconomy survivor = MockEconomy.builder().name("Survivor").withCurrency("coins", "$", 2).build();
        registry.register(scripted, owner, ServicePriority.Highest);
        registry.register(survivor, other, ServicePriority.Low);
        Economy handle = registry.requireProvider(Economy.class);
        events.clear();

        registry.purge(owner);

        assertRetired(handle.deposit(ALICE, TEN).join());
        assertThatThrownBy(() -> handle.getBalance(ALICE).join()).hasCauseInstanceOf(ProviderNotFoundException.class);
        assertThat(scripted.calls()).isEmpty();
        assertThat(registry.getProvider("Scripted")).isEmpty();
        assertThat(registry.getProvider("Survivor")).isPresent();
        assertThat(registry.requireProvider(Economy.class)).isNotSameAs(handle);
        assertThat(events.ofType(ProviderUnregisterEvent.class)).singleElement()
                .satisfies(event -> assertThat(event.getProvider()).isSameAs(scripted));
    }

    @Test
    void plugin_disable_purges_providers_interceptors_and_caller_token() {
        List<InterceptContext> consulted = new CopyOnWriteArrayList<>();
        registry.register(new ScriptedEconomy(), owner, ServicePriority.Highest);
        registry.registerInterceptor(context -> {
            consulted.add(context);
            return false;
        }, owner, ServicePriority.Normal);
        CallerToken token = registry.registerCaller(owner);
        MockEconomy survivor = MockEconomy.builder().name("Survivor").withCurrency("coins", "$", 2).build();
        registry.register(survivor, other, ServicePriority.Low);
        Economy surviving = registry.getProvider("Survivor").orElseThrow();
        assertThat(surviving.deposit(ALICE, TEN).join()).isInstanceOf(EconomyResult.Rejected.class);
        assertThat(consulted).hasSize(1);

        registry.purge(owner);

        assertThat(registry.getProviders(Economy.class)).containsExactly(surviving);
        assertThat(surviving.deposit(ALICE, TEN).join()).isInstanceOf(EconomyResult.Success.class);
        assertThat(consulted).hasSize(1);
        assertThat(interceptors.size()).isZero();
        assertThat(registry.registerCaller(owner)).isNotSameAs(token);
    }

    @Test
    void whenProviderAvailable_consumer_is_not_purged() {
        List<Economy> seen = new ArrayList<>();
        registry.whenProviderAvailable(Economy.class, seen::add);
        registry.registerInterceptor(context -> true, owner, ServicePriority.Normal);

        registry.purge(owner);
        registry.register(new ScriptedEconomy(), other, ServicePriority.Normal);

        assertThat(seen).containsExactly(registry.requireProvider(Economy.class));
    }

    @Test
    void reads_run_no_interceptor_and_publish_nothing() {
        List<InterceptContext> consulted = new CopyOnWriteArrayList<>();
        interceptors.register(context -> {
            consulted.add(context);
            return true;
        }, owner, ServicePriority.Normal);
        MockEconomy rich = MockEconomy.builder().name("Rich").withCurrency("coins", "$", 2)
                .withAccount(ALICE, new BigDecimal("50.00")).build();
        registry.register(rich, owner, ServicePriority.Normal);
        Economy handle = registry.requireProvider(Economy.class);
        events.clear();

        assertThat(handle.getBalance(ALICE).join().amount()).isEqualByComparingTo("50.00");
        assertThat(handle.hasAccount(ALICE).join()).isTrue();
        handle.getBalances(List.of(ALICE, BOB)).join();
        handle.accountsWithAccessTo(ALICE).join();
        ((MultiCurrencyEconomy) handle).getBalance(ALICE, handle.defaultCurrency()).join();
        ((TransactionalEconomy) handle).getTransactionHistory(ALICE, 10).join();
        ((BankingEconomy) handle).getBanks().join();

        assertThat(consulted).isEmpty();
        assertThat(events.events()).isEmpty();

        registry.unregister(rich);
        events.clear();

        assertThatThrownBy(() -> handle.getBalance(ALICE).join()).hasCauseInstanceOf(ProviderNotFoundException.class);
        assertThat(consulted).isEmpty();
        assertThat(events.events()).isEmpty();
    }

    private static void assertRetired(EconomyResult result) {
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.PROVIDER_RETIRED));
    }
}
