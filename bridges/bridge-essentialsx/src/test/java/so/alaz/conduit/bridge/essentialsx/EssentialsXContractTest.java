package so.alaz.conduit.bridge.essentialsx;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.LeaderboardEconomy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the contract 1.1 surface of the EssentialsX bridge: the declared API
 * version, the interfaces and capabilities it claims, the routing of the
 * default {@link Economy#execute(MutationRequest)}, and registration through
 * the deprecated typed overload.
 */
class EssentialsXContractTest {

    private final FakeEssentialsBackend backend = new FakeEssentialsBackend();
    private final EssentialsXEconomy economy = new EssentialsXEconomy(backend, Runnable::run);

    @Test
    void requires_api_1_1() {
        assertThat(economy.requiredApiVersion()).isEqualTo("1.1");
    }

    @Test
    void implements_no_extension_interface() {
        assertThat(economy)
                .isNotInstanceOf(TransactionalEconomy.class)
                .isNotInstanceOf(BankingEconomy.class)
                .isNotInstanceOf(MultiCurrencyEconomy.class)
                .isNotInstanceOf(LeaderboardEconomy.class);
    }

    @Test
    void does_not_override_execute() throws NoSuchMethodException {
        assertThat(economy.getClass().getMethod("execute", MutationRequest.class).getDeclaringClass())
                .isEqualTo(Economy.class);
    }

    @Test
    void declares_no_atomic_flag() {
        assertThat(economy.capabilities()).doesNotContain(Capability.ECONOMY_ATOMIC_TRANSFER);
    }

    @Test
    void preflight_declared_only_if_checks_are_real() {
        UUID player = UUID.randomUUID();
        backend.join(player);
        backend.setBalance(player, new BigDecimal("50.00"));
        backend.maxBalance(new BigDecimal("100.00"));

        assertThat(economy.capabilities()).contains(Capability.ECONOMY_PREFLIGHT);
        assertThat(economy.canDeposit(player, new BigDecimal("50.00")).join()).isTrue();
        assertThat(economy.canDeposit(player, new BigDecimal("50.01")).join()).isFalse();
        assertThat(economy.canWithdraw(player, new BigDecimal("50.00")).join()).isTrue();
        assertThat(economy.canWithdraw(player, new BigDecimal("50.01")).join()).isFalse();
        assertThat(economy.canDeposit(UUID.randomUUID(), BigDecimal.ONE).join()).isFalse();
    }

    @Test
    void keyed_request_is_Unsupported_idempotency() {
        UUID player = UUID.randomUUID();
        backend.join(player);

        EconomyResult result = economy.execute(request(MutationRequest.Kind.DEPOSIT, player, null,
                UUID.randomUUID(), null)).join();

        assertThat(result).isEqualTo(new EconomyResult.Unsupported("idempotency"));
        assertThat(backend.balance(player)).isEqualByComparingTo("0.00");
    }

    @Test
    void non_default_currency_is_Unsupported_currency() {
        UUID player = UUID.randomUUID();
        backend.join(player);
        MutationRequest gems = new MutationRequest(MutationRequest.Kind.DEPOSIT, player, null, BigDecimal.TEN,
                new SimpleCurrency("gems", "gem", "gems", "G", 0, false), null, null, null, Map.of(),
                CallerToken.ANONYMOUS);

        EconomyResult result = economy.execute(gems).join();

        assertThat(result).isEqualTo(new EconomyResult.Unsupported("currency"));
        assertThat(backend.balance(player)).isEqualByComparingTo("0.00");
    }

    @Test
    void actor_is_stamped_on_returned_entries() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        backend.join(from);
        backend.join(to);

        EconomyResult deposit = economy.execute(request(MutationRequest.Kind.DEPOSIT, from, null, null, actor)).join();
        EconomyResult set = economy.execute(request(MutationRequest.Kind.SET, to, null, null, actor)).join();
        EconomyResult transfer = economy.execute(request(MutationRequest.Kind.TRANSFER, from, to, null, actor)).join();

        for (EconomyResult result : new EconomyResult[]{deposit, set, transfer}) {
            assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success ->
                    assertThat(success.entries()).isNotEmpty().extracting(Transaction::actor).containsOnly(actor));
        }
        assertThat(((EconomyResult.Success) transfer).entries()).hasSize(2);
    }

    @Test
    @SuppressWarnings("deprecation")
    void registers_through_the_deprecated_typed_overload() {
        ProviderRegistryImpl registry = new ProviderRegistryImpl(event -> { }, new InterceptorBus());

        registry.register(Economy.class, economy, plugin("ConduitEssentialsX"), ServicePriority.Normal);

        assertThat(registry.getProvider("EssentialsX")).isPresent();
        assertThat(registry.getProvider(Economy.class)).isPresent();
    }

    private MutationRequest request(MutationRequest.Kind kind, UUID account, UUID counterparty, UUID operationId,
                                    UUID actor) {
        return new MutationRequest(kind, account, counterparty, BigDecimal.TEN, economy.defaultCurrency(),
                operationId, actor, null, Map.of(), CallerToken.ANONYMOUS);
    }

    private static Plugin plugin(String name) {
        return (Plugin) Proxy.newProxyInstance(EssentialsXContractTest.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "isEnabled" -> true;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "Plugin[" + name + "]";
                    default -> method.getReturnType() == boolean.class ? false : null;
                });
    }
}
