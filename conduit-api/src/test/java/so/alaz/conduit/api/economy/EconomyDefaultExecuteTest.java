package so.alaz.conduit.api.economy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.MutationRequest.Kind;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

class EconomyDefaultExecuteTest {

    private static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final Currency GEMS = new SimpleCurrency("gems", "gem", "gems", "G", 0, false);
    private static final UUID ACCOUNT = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final BigDecimal AMOUNT = new BigDecimal("5.00");

    /** One call that reached a legacy method of the recording provider. */
    private record Call(String name, List<Class<?>> parameterTypes, List<Object> args) {
        String signature() {
            return name + parameterTypes.stream().map(Class::getSimpleName).toList();
        }
    }

    /**
     * A provider that implements only the legacy methods, built as a proxy so the
     * default {@code execute} runs with the proxy as {@code this}.
     */
    private static final class Recorder implements InvocationHandler {
        private final List<Call> calls = new ArrayList<>();
        private Function<Call, EconomyResult> answer = call ->
                new EconomyResult.Success(ACCOUNT, COINS, BigDecimal.ONE, entry(null));

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> "Recorder";
                };
            }
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            return switch (method.getName()) {
                case "getName" -> "Legacy";
                case "defaultCurrency" -> COINS;
                case "capabilities" -> Set.of();
                case "supportedCurrencies" -> Set.of(COINS, GEMS);
                default -> {
                    Call call = new Call(method.getName(), List.of(method.getParameterTypes()),
                            args == null ? List.of() : Arrays.asList(args));
                    calls.add(call);
                    yield CompletableFuture.completedFuture(answer.apply(call));
                }
            };
        }

        <T extends Economy> T provider(Class<T> type) {
            return type.cast(Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {type}, this));
        }
    }

    private static Transaction entry(UUID actor) {
        return entry(TransactionType.DEPOSIT, ACCOUNT, actor);
    }

    private static Transaction entry(TransactionType type, UUID target, UUID actor) {
        return new Transaction(UUID.randomUUID(), type, actor, target, COINS, AMOUNT,
                BigDecimal.ZERO, AMOUNT, "provider reason", Map.of("k", "v"), Instant.now());
    }

    private static MutationRequest request(Kind kind, Currency currency, UUID operationId, UUID actor, String reason) {
        UUID counterparty = kind == Kind.TRANSFER ? OTHER : null;
        return new MutationRequest(kind, ACCOUNT, counterparty, AMOUNT, currency, operationId, actor, reason,
                Map.of("source", "test"), CallerToken.ANONYMOUS);
    }

    private static EconomyResult run(Economy economy, MutationRequest request) {
        return economy.execute(request).join();
    }

    @Test
    void deposit_withdraw_transfer_route_to_the_reason_overloads() {
        Recorder recorder = new Recorder();
        Economy economy = recorder.provider(Economy.class);

        run(economy, request(Kind.DEPOSIT, COINS, null, null, "quest"));
        run(economy, request(Kind.WITHDRAW, COINS, null, null, "shop"));
        run(economy, request(Kind.TRANSFER, COINS, null, null, "rent"));

        assertThat(recorder.calls).extracting(Call::signature).containsExactly(
                "deposit[UUID, BigDecimal, String]",
                "withdraw[UUID, BigDecimal, String]",
                "transfer[UUID, UUID, BigDecimal, String]");
        assertThat(recorder.calls.get(0).args()).containsExactly(ACCOUNT, AMOUNT, "quest");
        assertThat(recorder.calls.get(1).args()).containsExactly(ACCOUNT, AMOUNT, "shop");
        assertThat(recorder.calls.get(2).args()).containsExactly(ACCOUNT, OTHER, AMOUNT, "rent");

        recorder.calls.clear();
        run(economy, request(Kind.DEPOSIT, COINS, null, null, null));
        run(economy, request(Kind.WITHDRAW, COINS, null, null, null));
        run(economy, request(Kind.TRANSFER, COINS, null, null, null));

        assertThat(recorder.calls).extracting(Call::signature).containsExactly(
                "deposit[UUID, BigDecimal]",
                "withdraw[UUID, BigDecimal]",
                "transfer[UUID, UUID, BigDecimal]");
    }

    @Test
    void set_routes_to_set() {
        Recorder recorder = new Recorder();

        run(recorder.provider(Economy.class), request(Kind.SET, COINS, null, null, "admin"));

        assertThat(recorder.calls).extracting(Call::signature).containsExactly("set[UUID, BigDecimal]");
        assertThat(recorder.calls.get(0).args()).containsExactly(ACCOUNT, AMOUNT);
    }

    @Test
    void non_default_currency_routes_to_the_multi_currency_overloads_by_id() {
        Recorder recorder = new Recorder();
        MultiCurrencyEconomy economy = recorder.provider(MultiCurrencyEconomy.class);
        Currency gemsCopy = new SimpleCurrency("gems", "Gem", "Gems", "*", 3, false);

        run(economy, request(Kind.DEPOSIT, gemsCopy, null, null, "quest"));
        run(economy, request(Kind.WITHDRAW, gemsCopy, null, null, null));
        run(economy, request(Kind.TRANSFER, gemsCopy, null, null, null));

        assertThat(recorder.calls).extracting(Call::signature).containsExactly(
                "deposit[UUID, BigDecimal, Currency]",
                "withdraw[UUID, BigDecimal, Currency]",
                "transfer[UUID, UUID, BigDecimal, Currency]");
        assertThat(recorder.calls.get(2).args()).containsExactly(ACCOUNT, OTHER, AMOUNT, gemsCopy);

        recorder.calls.clear();
        Currency coinsCopy = new SimpleCurrency("coins", "Coin", "Coins", "c", 4, false);
        run(economy, request(Kind.DEPOSIT, coinsCopy, null, null, null));

        assertThat(recorder.calls).extracting(Call::signature).containsExactly("deposit[UUID, BigDecimal]");
    }

    @Test
    void set_in_a_non_default_currency_is_Unsupported_without_a_fixed_feature_string() {
        Recorder recorder = new Recorder();

        EconomyResult result = run(recorder.provider(MultiCurrencyEconomy.class),
                request(Kind.SET, GEMS, null, null, null));

        assertThat(result).isEqualTo(new EconomyResult.Unsupported("set in a non-default currency"));
        assertThat(recorder.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void non_default_currency_on_a_single_currency_provider_is_Unsupported_currency(Kind kind) {
        Recorder recorder = new Recorder();

        EconomyResult result = run(recorder.provider(Economy.class), request(kind, GEMS, null, null, null));

        assertThat(result).isEqualTo(new EconomyResult.Unsupported("currency"));
        assertThat(recorder.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void operation_id_is_Unsupported_idempotency_and_the_provider_is_not_called(Kind kind) {
        Recorder recorder = new Recorder();

        EconomyResult result = run(recorder.provider(MultiCurrencyEconomy.class),
                request(kind, GEMS, UUID.randomUUID(), null, null));

        assertThat(result).isEqualTo(new EconomyResult.Unsupported("idempotency"));
        assertThat(recorder.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void default_execute_never_calls_Idempotent_methods(Kind kind) {
        Recorder recorder = new Recorder();

        run(recorder.provider(TransactionalEconomy.class), request(kind, COINS, UUID.randomUUID(), null, null));

        assertThat(recorder.calls).extracting(Call::name).noneMatch(name -> name.endsWith("Idempotent"));
        assertThat(recorder.calls).isEmpty();
    }

    @Test
    void transactional_provider_with_inherited_default_execute_answers_Unsupported_idempotency() {
        Recorder recorder = new Recorder();
        TransactionalEconomy economy = recorder.provider(TransactionalEconomy.class);

        EconomyResult keyed = run(economy, request(Kind.DEPOSIT, COINS, UUID.randomUUID(), null, null));
        EconomyResult plain = run(economy, request(Kind.DEPOSIT, COINS, null, null, null));

        assertThat(keyed).isEqualTo(new EconomyResult.Unsupported("idempotency"));
        assertThat(plain).isInstanceOf(EconomyResult.Success.class);
        assertThat(recorder.calls).extracting(Call::signature).containsExactly("deposit[UUID, BigDecimal]");
    }

    @Test
    void actor_is_stamped_on_null_actor_entries_only() {
        UUID actor = UUID.randomUUID();
        UUID providerActor = UUID.randomUUID();
        Transaction out = entry(TransactionType.TRANSFER_OUT, ACCOUNT, null);
        Transaction in = entry(TransactionType.TRANSFER_IN, OTHER, providerActor);
        UUID operationId = UUID.randomUUID();
        Recorder recorder = new Recorder();
        recorder.answer = call -> new EconomyResult.Success(
                ACCOUNT, COINS, BigDecimal.ONE, out, List.of(out, in), operationId, false);

        EconomyResult.Success success = (EconomyResult.Success) run(recorder.provider(Economy.class),
                request(Kind.TRANSFER, COINS, null, actor, null));

        assertThat(success.entries()).hasSize(2);
        Transaction stamped = success.entries().get(0);
        assertThat(stamped.actor()).isEqualTo(actor);
        assertThat(stamped).usingRecursiveComparison().ignoringFields("actor").isEqualTo(out);
        assertThat(success.entries().get(1)).isSameAs(in);
        assertThat(success.account()).isEqualTo(ACCOUNT);
        assertThat(success.newBalance()).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(success.operationId()).isEqualTo(operationId);
        assertThat(success.replayed()).isFalse();
    }

    @Test
    void provider_actor_is_kept() {
        UUID providerActor = UUID.randomUUID();
        Transaction tx = entry(providerActor);
        EconomyResult.Success original = new EconomyResult.Success(ACCOUNT, COINS, BigDecimal.ONE, tx);
        Recorder recorder = new Recorder();
        recorder.answer = call -> original;

        EconomyResult result = run(recorder.provider(Economy.class),
                request(Kind.DEPOSIT, COINS, null, UUID.randomUUID(), null));

        assertThat(result).isSameAs(original);
        assertThat(((EconomyResult.Success) result).transaction().actor()).isEqualTo(providerActor);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void actor_never_causes_Unsupported(Kind kind) {
        Recorder recorder = new Recorder();
        recorder.answer = call -> new EconomyResult.Success(ACCOUNT, COINS, BigDecimal.ONE, null);

        EconomyResult result = run(recorder.provider(Economy.class),
                request(kind, COINS, null, UUID.randomUUID(), "reason"));

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(recorder.calls).hasSize(1);
    }

    @Test
    void stamped_success_keeps_transaction_equal_to_first_entry() {
        UUID actor = UUID.randomUUID();
        Recorder recorder = new Recorder();

        EconomyResult.Success success = (EconomyResult.Success) run(recorder.provider(Economy.class),
                request(Kind.DEPOSIT, COINS, null, actor, null));

        assertThat(success.transaction()).isNotNull();
        assertThat(success.transaction().actor()).isEqualTo(actor);
        assertThat(success.transaction()).isEqualTo(success.entries().get(0));
        assertThat(success.entries()).hasSize(1);
    }
}
