package so.alaz.conduit.core.registry;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.LeaderboardEconomy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.economy.ContractVersions;
import so.alaz.conduit.core.economy.DispatchInvocationHandler;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.LogCapture;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.util.UUID;
import java.util.logging.Level;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderRegistryEconomyTest {

    private ProviderRegistryImpl registry;
    private Plugin plugin;

    @BeforeEach
    void setUp() {
        registry = new ProviderRegistryImpl(new RecordingEventPublisher(), new InterceptorBus());
        plugin = TestPlugins.named("Test");
    }

    private MockEconomy mock(String name) {
        return MockEconomy.builder().name(name).withCurrency("coins", "$", 2).build();
    }

    @Test
    void economy_resolution_returns_a_dispatcher_with_stable_identity() {
        registry.register(mock("A"), plugin, ServicePriority.Normal);

        Economy first = registry.requireProvider(Economy.class);
        Economy second = registry.requireProvider(Economy.class);

        assertThat(DispatchInvocationHandler.isDecorated(first)).isTrue();
        assertThat(first).isSameAs(second);
    }

    @Test
    @SuppressWarnings("deprecation")
    void registered_view_resolves_to_a_total_dispatcher() {
        MockEconomy provider = mock("Bank");
        registry.register(BankingEconomy.class, provider, plugin, ServicePriority.Normal);

        BankingEconomy banking = registry.requireProvider(BankingEconomy.class);
        Economy base = registry.requireProvider(Economy.class);

        assertThat(DispatchInvocationHandler.isDecorated(banking)).isTrue();
        assertThat(DispatchInvocationHandler.unwrap(base)).isSameAs(provider);
        assertThat(base).isSameAs(banking);
        // The handle is total: although the provider was registered only as a
        // BankingEconomy, the returned handle can be used as every economy
        // interface the delegate actually implements.
        assertThat(banking).isInstanceOf(MultiCurrencyEconomy.class);
        assertThat(((MultiCurrencyEconomy) banking).supportedCurrencies()).isNotEmpty();
    }

    @Test
    void extension_view_present_when_the_active_backend_implements_it() {
        registry.register(mock("Plainish"), plugin, ServicePriority.Normal);

        Economy base = registry.requireProvider(Economy.class);

        assertThat(registry.getProvider(BankingEconomy.class)).containsSame((BankingEconomy) base);
        assertThat(registry.getProvider(MultiCurrencyEconomy.class)).containsSame((MultiCurrencyEconomy) base);
    }

    @Test
    void decorated_handle_does_not_lie_about_unsupported_interfaces() {
        // A genuinely base-only provider: the decorated handle must report the
        // extension interfaces as absent (instanceof is truthful), not always-true.
        registry.register(new VersionedEconomy("BaseOnly", "1.0"), plugin, ServicePriority.Normal);

        Economy handle = registry.requireProvider(Economy.class);

        assertThat(handle).isNotInstanceOf(MultiCurrencyEconomy.class);
        assertThat(handle).isNotInstanceOf(TransactionalEconomy.class);
        assertThat(handle).isNotInstanceOf(BankingEconomy.class);
        assertThat(handle).isNotInstanceOf(LeaderboardEconomy.class);
    }

    @Test
    void builder_currency_refinement_on_single_currency_provider_answers_Unsupported_currency() {
        registry.register(new VersionedEconomy("BaseOnly", "1.0"), plugin, ServicePriority.Normal);
        Economy handle = registry.requireProvider(Economy.class);

        EconomyResult result = handle.transaction()
                .deposit(UUID.randomUUID(), new java.math.BigDecimal("1.00"))
                .currency(SimpleCurrency.ofDefault("eur", "€", 2))
                .execute()
                .join();

        assertThat(result).isEqualTo(new EconomyResult.Unsupported("currency"));
    }

    @Test
    void builder_currency_and_key_on_a_single_currency_provider_answers_Unsupported_without_exception() {
        registry.register(new VersionedEconomy("BaseOnly", "1.0"), plugin, ServicePriority.Normal);
        Economy handle = registry.requireProvider(Economy.class);

        EconomyResult result = handle.transaction()
                .deposit(UUID.randomUUID(), new java.math.BigDecimal("1.00"))
                .currency(SimpleCurrency.ofDefault("eur", "€", 2))
                .idempotencyKey(UUID.randomUUID())
                .execute()
                .join();

        assertThat(result).isEqualTo(new EconomyResult.Unsupported("idempotency"));
    }

    @Test
    void provider_requiring_newer_api_is_rejected_at_registration() {
        Economy future = new VersionedEconomy("Future", "2.0");

        assertThatThrownBy(() -> registry.register(future, plugin, ServicePriority.Normal))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires Conduit API");
    }

    @Test
    void provider_requiring_older_api_is_accepted() {
        Economy legacy = new VersionedEconomy("Legacy", "0.9");
        registry.register(legacy, plugin, ServicePriority.Normal);
        assertThat(registry.getProvider(Economy.class)).isPresent();
    }

    @Test
    void provider_requiring_1_1_is_accepted() {
        registry.register(new VersionedEconomy("Current", "1.1"), plugin, ServicePriority.Normal);

        assertThat(registry.getProvider(Economy.class)).isPresent();
    }

    @Test
    void provider_requiring_1_2_is_rejected() {
        Economy newer = new VersionedEconomy("Newer", "1.2");

        assertThatThrownBy(() -> registry.register(newer, plugin, ServicePriority.Normal))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires Conduit API 1.2")
                .hasMessageContaining("provides 1.1");
        assertThat(registry.getProvider(Economy.class)).isEmpty();
    }

    @Test
    void provider_declaring_1_0_0_still_registers() {
        registry.register(new VersionedEconomy("Patch", "1.0.0"), plugin, ServicePriority.Normal);

        assertThat(registry.getProvider(Economy.class)).isPresent();
    }

    @Test
    void gate_refuses_1_1_on_a_1_0_runtime() {
        assertThat(ContractVersions.satisfied("1.1", "1.0")).isFalse();
        assertThat(ContractVersions.satisfied("1.0", "1.0")).isTrue();
        assertThat(ContractVersions.satisfied("1.0.0", "1.1")).isTrue();
        assertThat(ContractVersions.satisfied("1.1", "2.0")).isTrue();
    }

    @Test
    void provider_override_wins_regardless_of_priority() {
        MockEconomy high = mock("HighPriority");
        MockEconomy preferred = mock("Preferred");
        registry.register(high, plugin, ServicePriority.Highest);
        registry.register(preferred, plugin, ServicePriority.Low);

        registry.setEconomyProviderOverride("Preferred");

        Economy active = registry.requireProvider(Economy.class);
        assertThat(DispatchInvocationHandler.unwrap(active)).isSameAs(preferred);

        // Clearing the override restores priority-based selection.
        registry.setEconomyProviderOverride(null);
        assertThat(DispatchInvocationHandler.unwrap(registry.requireProvider(Economy.class))).isSameAs(high);
    }

    @Test
    void unmatched_override_logs_one_warning() {
        LogCapture log = new LogCapture();
        ProviderRegistryImpl logged = new ProviderRegistryImpl(new RecordingEventPublisher(), new InterceptorBus(), log.logger());
        logged.armOverrideWarning();

        logged.setEconomyProviderOverride("Missing");
        assertThat(log.records()).isEmpty();

        logged.register(mock("First"), plugin, ServicePriority.Normal);
        MockEconomy second = mock("Second");
        logged.register(second, plugin, ServicePriority.High);
        logged.unregister(second);
        logged.setEconomyProviderOverride("MISSING");

        assertThat(log.records()).singleElement().satisfies(record -> {
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getMessage()).contains("'Missing'").contains("'First'");
        });

        logged.setEconomyProviderOverride("Absent");

        assertThat(log.records()).hasSize(2);
        assertThat(log.records().get(1).getMessage()).contains("'Absent'");
    }

    @Test
    void unmatched_override_is_reported_until_a_matching_provider_registers() {
        LogCapture log = new LogCapture();
        registry = new ProviderRegistryImpl(new RecordingEventPublisher(), new InterceptorBus(), log.logger());
        registry.setEconomyProviderOverride("Ledger");
        assertThat(registry.unmatchedOverride()).contains("Ledger");

        registry.register(mock("Coins"), plugin, ServicePriority.Highest);
        assertThat(registry.unmatchedOverride()).contains("Ledger");

        MockEconomy ledger = mock("ledger");
        registry.register(ledger, plugin, ServicePriority.Lowest);
        registry.armOverrideWarning();

        assertThat(registry.unmatchedOverride()).isEmpty();
        assertThat(DispatchInvocationHandler.unwrap(registry.requireProvider(Economy.class))).isSameAs(ledger);
        assertThat(log.records()).isEmpty();

        registry.setEconomyProviderOverride(null);
        assertThat(registry.unmatchedOverride()).isEmpty();
    }

    @Test
    void override_warning_armed_while_only_another_provider_is_registered_logs_once() {
        LogCapture log = new LogCapture();
        ProviderRegistryImpl logged = new ProviderRegistryImpl(new RecordingEventPublisher(), new InterceptorBus(), log.logger());
        logged.setEconomyProviderOverride("Ledger");
        logged.register(mock("EssentialsX"), plugin, ServicePriority.Normal);
        assertThat(log.records()).isEmpty();

        logged.armOverrideWarning();
        logged.armOverrideWarning();
        logged.register(mock("Coins"), plugin, ServicePriority.Low);

        assertThat(log.records()).singleElement().satisfies(record -> {
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getMessage()).contains("'Ledger'").contains("'EssentialsX'");
        });
    }

    @Test
    void armed_override_warning_is_logged_when_the_overridden_provider_leaves() {
        LogCapture log = new LogCapture();
        ProviderRegistryImpl logged = new ProviderRegistryImpl(new RecordingEventPublisher(), new InterceptorBus(), log.logger());
        Plugin ledger = TestPlugins.named("Ledger");
        logged.setEconomyProviderOverride("Ledger");
        logged.register(mock("Ledger"), ledger, ServicePriority.Normal);
        logged.register(mock("EssentialsX"), TestPlugins.named("ConduitEssentialsX"), ServicePriority.Normal);
        logged.armOverrideWarning();
        assertThat(log.records()).isEmpty();

        logged.purge(ledger);

        assertThat(log.records()).singleElement().satisfies(
                record -> assertThat(record.getMessage()).contains("'Ledger'").contains("'EssentialsX'"));
    }

    @Test
    void disarmed_override_warning_is_not_logged_when_the_overridden_provider_leaves() {
        LogCapture log = new LogCapture();
        ProviderRegistryImpl logged = new ProviderRegistryImpl(new RecordingEventPublisher(), new InterceptorBus(), log.logger());
        Plugin ledger = TestPlugins.named("Ledger");
        logged.setEconomyProviderOverride("Ledger");
        logged.register(mock("Ledger"), ledger, ServicePriority.Normal);
        logged.register(mock("EssentialsX"), TestPlugins.named("ConduitEssentialsX"), ServicePriority.Normal);
        logged.armOverrideWarning();

        logged.disarmOverrideWarning();
        logged.purge(ledger);

        assertThat(logged.unmatchedOverride()).contains("Ledger");
        assertThat(log.records()).isEmpty();
    }

    /** Minimal economy whose required API version is configurable. */
    private static final class VersionedEconomy implements Economy {
        private final String name;
        private final String apiVersion;
        private final so.alaz.conduit.api.model.Currency currency =
                so.alaz.conduit.api.model.SimpleCurrency.ofDefault("coins", "$", 2);

        VersionedEconomy(String name, String apiVersion) {
            this.name = name;
            this.apiVersion = apiVersion;
        }

        @Override public String getName() { return name; }
        @Override public String requiredApiVersion() { return apiVersion; }
        @Override public so.alaz.conduit.api.model.Currency defaultCurrency() { return currency; }
        @Override public java.util.Set<so.alaz.conduit.api.capability.Capability> capabilities() { return java.util.Set.of(); }
        @Override public java.util.concurrent.CompletableFuture<Boolean> hasAccount(java.util.UUID u) { return done(false); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> createAccount(java.util.UUID u) { return done(ok(u)); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> deleteAccount(java.util.UUID u) { return done(ok(u)); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> renameAccount(java.util.UUID u, String n) { return done(ok(u)); }
        @Override public java.util.concurrent.CompletableFuture<java.util.Set<java.util.UUID>> accountsWithOwnerOf(java.util.UUID u) { return done(java.util.Set.of()); }
        @Override public java.util.concurrent.CompletableFuture<java.util.Set<java.util.UUID>> accountsWithMembershipTo(java.util.UUID u) { return done(java.util.Set.of()); }
        @Override public java.util.concurrent.CompletableFuture<java.util.Set<java.util.UUID>> accountsWithAccessTo(java.util.UUID u) { return done(java.util.Set.of()); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.model.Balance> getBalance(java.util.UUID u) {
            return done(new so.alaz.conduit.api.model.Balance(u, currency, java.math.BigDecimal.ZERO));
        }
        @Override public java.util.concurrent.CompletableFuture<Boolean> canDeposit(java.util.UUID u, java.math.BigDecimal a) { return done(true); }
        @Override public java.util.concurrent.CompletableFuture<Boolean> canWithdraw(java.util.UUID u, java.math.BigDecimal a) { return done(true); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> deposit(java.util.UUID u, java.math.BigDecimal a) { return done(ok(u)); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> deposit(java.util.UUID u, java.math.BigDecimal a, String r) { return done(ok(u)); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> withdraw(java.util.UUID u, java.math.BigDecimal a) { return done(ok(u)); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> withdraw(java.util.UUID u, java.math.BigDecimal a, String r) { return done(ok(u)); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> set(java.util.UUID u, java.math.BigDecimal a) { return done(ok(u)); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> transfer(java.util.UUID f, java.util.UUID t, java.math.BigDecimal a) { return done(ok(f)); }
        @Override public java.util.concurrent.CompletableFuture<so.alaz.conduit.api.result.EconomyResult> transfer(java.util.UUID f, java.util.UUID t, java.math.BigDecimal a, String r) { return done(ok(f)); }

        private so.alaz.conduit.api.result.EconomyResult ok(java.util.UUID u) {
            return new so.alaz.conduit.api.result.EconomyResult.Success(u, currency, java.math.BigDecimal.ZERO, null);
        }
        private static <T> java.util.concurrent.CompletableFuture<T> done(T v) { return java.util.concurrent.CompletableFuture.completedFuture(v); }
    }
}
