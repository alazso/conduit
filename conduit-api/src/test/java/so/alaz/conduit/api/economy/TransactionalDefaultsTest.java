package so.alaz.conduit.api.economy;

import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.MutationRequest.Kind;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.result.EconomyResult;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransactionalDefaultsTest {

    private static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final UUID ACCOUNT = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final BigDecimal AMOUNT = new BigDecimal("5.00");

    private final List<String> calls = new ArrayList<>();
    private final List<MutationRequest> requests = new ArrayList<>();

    /**
     * A transactional provider whose only mutation method is {@code execute},
     * built as a proxy so the default keyed methods run with the proxy as
     * {@code this}.
     */
    private TransactionalEconomy provider() {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> "Transactional";
                };
            }
            if (method.getName().equals("execute")) {
                calls.add(method.getName());
                MutationRequest request = (MutationRequest) args[0];
                requests.add(request);
                return CompletableFuture.completedFuture(new EconomyResult.Success(
                        request.account(), request.currency(), request.amount(), null));
            }
            if (method.isDefault()) {
                calls.add(method.getName());
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            return switch (method.getName()) {
                case "getName" -> "Transactional";
                case "defaultCurrency" -> COINS;
                case "capabilities" -> Set.of();
                default -> throw new UnsupportedOperationException(method.getName());
            };
        };
        return (TransactionalEconomy) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {TransactionalEconomy.class}, handler);
    }

    @Test
    void keyed_methods_build_a_keyed_request_and_call_execute() {
        TransactionalEconomy economy = provider();
        Plugin plugin = (Plugin) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Plugin.class},
                (proxy, method, args) -> "getName".equals(method.getName()) ? "Shop" : null);
        CallerToken token = CallerToken.create(plugin, "Shop");
        UUID depositId = UUID.randomUUID();
        UUID withdrawId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();

        CallerToken.runWith(token, () -> {
            economy.depositIdempotent(ACCOUNT, AMOUNT, depositId).join();
            economy.withdrawIdempotent(ACCOUNT, AMOUNT, withdrawId).join();
            economy.transferIdempotent(ACCOUNT, OTHER, AMOUNT, transferId).join();
        });

        assertThat(calls).containsExactly(
                "depositIdempotent", "execute", "withdrawIdempotent", "execute", "transferIdempotent", "execute");
        assertThat(requests).extracting(MutationRequest::kind)
                .containsExactly(Kind.DEPOSIT, Kind.WITHDRAW, Kind.TRANSFER);
        assertThat(requests).extracting(MutationRequest::operationId)
                .containsExactly(depositId, withdrawId, transferId);
        assertThat(requests).extracting(MutationRequest::counterparty).containsExactly(null, null, OTHER);
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.account()).isEqualTo(ACCOUNT);
            assertThat(request.amount()).isSameAs(AMOUNT);
            assertThat(request.currency()).isSameAs(COINS);
            assertThat(request.actor()).isNull();
            assertThat(request.reason()).isNull();
            assertThat(request.metadata()).isEmpty();
            assertThat(request.caller()).isSameAs(token);
        });
    }

    @Test
    void keyed_methods_refuse_a_null_key_and_a_self_transfer_before_execute() {
        TransactionalEconomy economy = provider();

        assertThatThrownBy(() -> economy.depositIdempotent(ACCOUNT, AMOUNT, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> economy.transferIdempotent(ACCOUNT, ACCOUNT, AMOUNT, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(requests).isEmpty();
    }
}
