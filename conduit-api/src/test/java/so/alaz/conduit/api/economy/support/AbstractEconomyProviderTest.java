package so.alaz.conduit.api.economy.support;

import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.MutationRequest.Kind;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.result.EconomyResult;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AbstractEconomyProviderTest {

    private static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final Currency GEMS = new SimpleCurrency("gems", "gem", "gems", "G", 0, false);
    private static final UUID ACCOUNT = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final BigDecimal AMOUNT = new BigDecimal("3.50");

    /** A native provider that records every request handed to {@code execute}. */
    private static class Native extends AbstractEconomyProvider {
        final List<MutationRequest> requests = new ArrayList<>();

        Native() {
            super("Native", COINS, Set.of(Capability.ECONOMY_OFFLINE_PLAYERS));
        }

        @Override
        public @NotNull CompletableFuture<EconomyResult> execute(@NotNull MutationRequest request) {
            requests.add(request);
            return CompletableFuture.completedFuture(success(request.account(), BigDecimal.ONE, null));
        }

        @Override public @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid) { return unused(); }
        @Override public @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) { return unused(); }
        @Override public @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) { return unused(); }
        @Override public @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) { return unused(); }
        @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) { return unused(); }
        @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) { return unused(); }
        @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) { return unused(); }
        @Override public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) { return unused(); }
        @Override public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) { return unused(); }
        @Override public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) { return unused(); }

        private static <T> CompletableFuture<T> unused() {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }
    }

    /** A multi-currency native provider that declares only {@code execute} and {@code supportedCurrencies} for mutations. */
    private static final class NativeMulti extends Native implements MultiCurrencyEconomy {
        @Override public @NotNull Set<Currency> supportedCurrencies() { return Set.of(COINS, GEMS); }
        @Override public @NotNull CompletableFuture<Boolean> accountSupportsCurrency(@NotNull UUID uuid, @NotNull Currency currency) { return CompletableFuture.completedFuture(true); }
        @Override public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid, @NotNull Currency currency) { return CompletableFuture.failedFuture(new UnsupportedOperationException()); }
    }

    private record Expected(Kind kind, UUID account, UUID counterparty, Currency currency, String reason) {
    }

    private static Stream<Arguments> finalMethods() {
        return Stream.of(
                arguments("deposit(UUID, BigDecimal)", p -> p.deposit(ACCOUNT, AMOUNT),
                        new Expected(Kind.DEPOSIT, ACCOUNT, null, COINS, null)),
                arguments("deposit(UUID, BigDecimal, String)", p -> p.deposit(ACCOUNT, AMOUNT, "quest"),
                        new Expected(Kind.DEPOSIT, ACCOUNT, null, COINS, "quest")),
                arguments("deposit(UUID, BigDecimal, Currency)", p -> p.deposit(ACCOUNT, AMOUNT, GEMS),
                        new Expected(Kind.DEPOSIT, ACCOUNT, null, GEMS, null)),
                arguments("withdraw(UUID, BigDecimal)", p -> p.withdraw(ACCOUNT, AMOUNT),
                        new Expected(Kind.WITHDRAW, ACCOUNT, null, COINS, null)),
                arguments("withdraw(UUID, BigDecimal, String)", p -> p.withdraw(ACCOUNT, AMOUNT, "shop"),
                        new Expected(Kind.WITHDRAW, ACCOUNT, null, COINS, "shop")),
                arguments("withdraw(UUID, BigDecimal, Currency)", p -> p.withdraw(ACCOUNT, AMOUNT, GEMS),
                        new Expected(Kind.WITHDRAW, ACCOUNT, null, GEMS, null)),
                arguments("set(UUID, BigDecimal)", p -> p.set(ACCOUNT, AMOUNT),
                        new Expected(Kind.SET, ACCOUNT, null, COINS, null)),
                arguments("transfer(UUID, UUID, BigDecimal)", p -> p.transfer(ACCOUNT, OTHER, AMOUNT),
                        new Expected(Kind.TRANSFER, ACCOUNT, OTHER, COINS, null)),
                arguments("transfer(UUID, UUID, BigDecimal, String)", p -> p.transfer(ACCOUNT, OTHER, AMOUNT, "rent"),
                        new Expected(Kind.TRANSFER, ACCOUNT, OTHER, COINS, "rent")),
                arguments("transfer(UUID, UUID, BigDecimal, Currency)", p -> p.transfer(ACCOUNT, OTHER, AMOUNT, GEMS),
                        new Expected(Kind.TRANSFER, ACCOUNT, OTHER, GEMS, null)));
    }

    private static Arguments arguments(String name, Function<Native, CompletableFuture<EconomyResult>> call,
                                       Expected expected) {
        return Arguments.of(name, call, expected);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("finalMethods")
    void each_final_method_builds_the_expected_request_and_calls_execute_once(
            String name, Function<Native, CompletableFuture<EconomyResult>> call, Expected expected)
            throws NoSuchMethodException {
        Native provider = new Native();

        EconomyResult result = call.apply(provider).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(provider.requests).hasSize(1);
        MutationRequest request = provider.requests.get(0);
        assertThat(request.kind()).isEqualTo(expected.kind());
        assertThat(request.account()).isEqualTo(expected.account());
        assertThat(request.counterparty()).isEqualTo(expected.counterparty());
        assertThat(request.amount()).isEqualTo(AMOUNT);
        assertThat(request.currency()).isSameAs(expected.currency());
        assertThat(request.reason()).isEqualTo(expected.reason());
        assertThat(request.operationId()).isNull();
        assertThat(request.actor()).isNull();

        Method method = AbstractEconomyProvider.class.getDeclaredMethod(
                name.substring(0, name.indexOf('(')), parameterTypes(name));
        assertThat(Modifier.isFinal(method.getModifiers())).as(name + " is final").isTrue();
    }

    private static Class<?>[] parameterTypes(String signature) {
        String list = signature.substring(signature.indexOf('(') + 1, signature.indexOf(')'));
        return Stream.of(list.split(", ")).map(type -> switch (type) {
            case "UUID" -> UUID.class;
            case "BigDecimal" -> BigDecimal.class;
            case "String" -> String.class;
            case "Currency" -> Currency.class;
            default -> throw new IllegalArgumentException(type);
        }).toArray(Class<?>[]::new);
    }

    @Test
    void reason_overloads_carry_the_reason() {
        Native provider = new Native();

        provider.deposit(ACCOUNT, AMOUNT, "a").join();
        provider.withdraw(ACCOUNT, AMOUNT, "b").join();
        provider.transfer(ACCOUNT, OTHER, AMOUNT, "c").join();

        assertThat(provider.requests).extracting(MutationRequest::reason).containsExactly("a", "b", "c");
    }

    @Test
    void final_methods_take_the_caller_from_CallerToken_current_with_empty_metadata() {
        Native provider = new Native();
        Plugin plugin = (Plugin) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Plugin.class},
                (proxy, method, args) -> "getName".equals(method.getName()) ? "Shop" : null);
        CallerToken token = CallerToken.create(plugin, "Shop");

        CallerToken.runWith(token, () -> provider.deposit(ACCOUNT, AMOUNT).join());
        provider.withdraw(ACCOUNT, AMOUNT).join();

        assertThat(provider.requests.get(0).caller()).isSameAs(token);
        assertThat(provider.requests.get(1).caller()).isSameAs(CallerToken.ANONYMOUS);
        assertThat(provider.requests).allSatisfy(request -> assertThat(request.metadata()).isEmpty());
    }

    @Test
    void multi_currency_subclass_compiles_with_only_execute() {
        MultiCurrencyEconomy multi = new NativeMulti();
        NativeMulti provider = (NativeMulti) multi;

        multi.deposit(ACCOUNT, AMOUNT, GEMS).join();
        multi.withdraw(ACCOUNT, AMOUNT, GEMS).join();
        multi.transfer(ACCOUNT, OTHER, AMOUNT, GEMS).join();

        assertThat(provider.requests).extracting(MutationRequest::kind)
                .containsExactly(Kind.DEPOSIT, Kind.WITHDRAW, Kind.TRANSFER);
        assertThat(provider.requests).extracting(MutationRequest::currency).containsOnly(GEMS);
        assertThat(Stream.of(NativeMulti.class.getDeclaredMethods()).map(Method::getName))
                .doesNotContain("deposit", "withdraw", "set", "transfer");
    }

    @Test
    void self_transfer_through_a_final_method_throws_IAE() {
        Native provider = new Native();

        assertThatThrownBy(() -> provider.transfer(ACCOUNT, ACCOUNT, AMOUNT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> provider.transfer(ACCOUNT, ACCOUNT, AMOUNT, "self"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> provider.transfer(ACCOUNT, ACCOUNT, AMOUNT, GEMS))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(provider.requests).isEmpty();
    }

    @Test
    void subclass_requires_contract_1_1() {
        assertThat(new Native().requiredApiVersion()).isEqualTo("1.1");
        assertThat(new NativeMulti().requiredApiVersion()).isEqualTo("1.1");
    }
}
