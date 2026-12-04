package so.alaz.conduit.api;

import org.bukkit.event.Listener;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.LeaderboardEconomy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the contract 1.1 surface of {@code conduit-api}: the shapes the contract
 * fixes and the types and members it excludes.
 */
class ContractSurfaceTest {

    private static final List<Class<?>> ECONOMY_INTERFACES = List.of(
            Economy.class, MultiCurrencyEconomy.class, TransactionalEconomy.class,
            BankingEconomy.class, LeaderboardEconomy.class);

    /** Members of the economy interfaces that touch no storage and so return a plain value. */
    private static final Set<String> PLAIN_VALUE_METHODS = Set.of(
            "getName", "defaultCurrency", "requiredApiVersion", "capabilities", "supports",
            "format", "transaction", "supportedCurrencies");

    private static final Set<String> MUTATIONS = Set.of(
            "execute", "deposit", "withdraw", "set", "transfer",
            "depositIdempotent", "withdrawIdempotent", "transferIdempotent", "bankDeposit", "bankWithdraw");

    private static List<Method> economyMethods() {
        return ECONOMY_INTERFACES.stream()
                .flatMap(type -> Arrays.stream(type.getMethods()))
                .filter(method -> !Modifier.isStatic(method.getModifiers()))
                .distinct()
                .toList();
    }

    private static List<Class<?>> apiTypes() {
        Path root;
        try {
            root = Path.of(Conduit.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
        List<String> names = new ArrayList<>();
        try {
            if (Files.isDirectory(root)) {
                try (Stream<Path> files = Files.walk(root)) {
                    files.filter(file -> file.toString().endsWith(".class"))
                            .map(file -> root.relativize(file).toString().replace('\\', '/'))
                            .forEach(names::add);
                }
            } else {
                try (JarFile jar = new JarFile(root.toFile())) {
                    jar.stream().map(entry -> entry.getName())
                            .filter(name -> name.endsWith(".class"))
                            .forEach(names::add);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<Class<?>> types = new ArrayList<>();
        for (String name : names) {
            if (name.endsWith("module-info.class") || name.endsWith("package-info.class")) {
                continue;
            }
            String className = name.substring(0, name.length() - ".class".length()).replace('/', '.');
            try {
                types.add(Class.forName(className, false, Conduit.class.getClassLoader()));
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(className, e);
            }
        }
        return types;
    }

    @Test
    void economy_reads_and_mutations_return_CompletableFuture() {
        for (Method method : economyMethods()) {
            String name = method.getDeclaringClass().getSimpleName() + "." + method.getName();
            assertThat(Stream.concat(Stream.of(method.getReturnType()), Arrays.stream(method.getParameterTypes())))
                    .as(name + " uses exact amounts")
                    .doesNotContain(double.class, float.class, Double.class, Float.class);
            if (PLAIN_VALUE_METHODS.contains(method.getName())) {
                continue;
            }
            assertThat(method.getReturnType()).as(name).isEqualTo(CompletableFuture.class);
            if (MUTATIONS.contains(method.getName())) {
                Type returned = method.getGenericReturnType();
                assertThat(returned).as(name).isInstanceOf(ParameterizedType.class);
                assertThat(((ParameterizedType) returned).getActualTypeArguments())
                        .as(name).containsExactly(EconomyResult.class);
            }
        }
        assertThat(economyMethods()).extracting(Method::getName).contains("execute", "getBalance", "transfer");
    }

    @Test
    void mutation_request_has_ten_components_with_UUID_accounts_and_a_BigDecimal_amount() {
        RecordComponent[] components = MutationRequest.class.getRecordComponents();

        assertThat(components).extracting(RecordComponent::getName).containsExactly(
                "kind", "account", "counterparty", "amount", "currency",
                "operationId", "actor", "reason", "metadata", "caller");
        assertThat(components).extracting(RecordComponent::getType).containsExactly(
                MutationRequest.Kind.class, UUID.class, UUID.class, BigDecimal.class, Currency.class,
                UUID.class, UUID.class, String.class, Map.class, so.alaz.conduit.api.caller.CallerToken.class);
        assertThat(MutationRequest.Kind.values()).extracting(Enum::name)
                .containsExactly("DEPOSIT", "WITHDRAW", "SET", "TRANSFER");
    }

    @Test
    void mutation_request_and_new_result_cases_are_records() {
        assertThat(MutationRequest.class.isRecord()).isTrue();
        assertThat(EconomyResult.Unsupported.class.isRecord()).isTrue();
        assertThat(EconomyResult.Indeterminate.class.isRecord()).isTrue();
        assertThat(EconomyResult.Success.class.isRecord()).isTrue();
        assertThat(EconomyResult.Rejected.class.isRecord()).isTrue();
        assertThat(EconomyResult.Success.class.getRecordComponents()).extracting(RecordComponent::getName)
                .containsExactly("account", "currency", "newBalance", "transaction", "entries", "operationId", "replayed");
        assertThat(EconomyResult.Rejected.class.getRecordComponents()).extracting(RecordComponent::getName)
                .containsExactly("code", "reason");
        assertThat(EconomyResult.Indeterminate.class.getRecordComponents()).extracting(RecordComponent::getName)
                .containsExactly("operationId", "message", "cause");
    }

    @Test
    void economy_result_permits_exactly_eight_cases() {
        assertThat(EconomyResult.class.isSealed()).isTrue();
        assertThat(EconomyResult.class.getPermittedSubclasses()).containsExactlyInAnyOrder(
                EconomyResult.Success.class,
                EconomyResult.InsufficientFunds.class,
                EconomyResult.AccountNotFound.class,
                EconomyResult.CurrencyNotSupported.class,
                EconomyResult.Rejected.class,
                EconomyResult.Unsupported.class,
                EconomyResult.ProviderError.class,
                EconomyResult.Indeterminate.class);
    }

    @Test
    void transaction_type_keeps_its_eight_constants() {
        assertThat(TransactionType.values()).extracting(Enum::name).containsExactly(
                "DEPOSIT", "WITHDRAWAL", "TRANSFER_IN", "TRANSFER_OUT",
                "BANK_DEPOSIT", "BANK_WITHDRAWAL", "ADMIN_SET", "SYSTEM");
    }

    @Test
    void currency_declares_no_range_accessor() {
        assertThat(Arrays.stream(Currency.class.getMethods()).map(Method::getName).distinct())
                .containsExactlyInAnyOrder(
                        "id", "singularName", "pluralName", "symbol", "decimalPlaces", "isDefault", "format");
    }

    @Test
    void preflight_has_no_currency_overload() {
        List<Method> preflight = apiTypes().stream()
                .flatMap(type -> Arrays.stream(type.getDeclaredMethods()))
                .filter(method -> method.getName().equals("canDeposit") || method.getName().equals("canWithdraw"))
                .toList();

        assertThat(preflight).isNotEmpty();
        assertThat(preflight).allSatisfy(method -> assertThat(method.getParameterTypes())
                .as(method.toString())
                .containsExactly(UUID.class, BigDecimal.class));
    }

    @Test
    void economy_keeps_lifecycle_and_relationship_queries() {
        assertThat(Arrays.stream(Economy.class.getDeclaredMethods()).map(Method::getName))
                .contains("hasAccount", "createAccount", "deleteAccount", "renameAccount",
                        "accountsWithOwnerOf", "accountsWithMembershipTo", "accountsWithAccessTo");
    }

    @Test
    void no_spi_exchange_or_account_ref_type_in_the_api() {
        List<Class<?>> types = apiTypes();

        assertThat(types).contains(Conduit.class, Economy.class, MutationRequest.class);
        for (Class<?> type : types) {
            String binaryName = type.getName().substring(type.getName().lastIndexOf('.') + 1);
            List<String> words = Arrays.stream(binaryName.split("(?<=[a-z0-9])(?=[A-Z])|\\$"))
                    .map(String::toLowerCase)
                    .toList();
            assertThat(words).as(type.getName()).doesNotContain("spi", "exchange");
            assertThat(binaryName).as(type.getName())
                    .doesNotContain("AccountRef", "CurrencyRef")
                    .isNotEqualTo("EconomyProvider");
            assertThat(type.getPackageName().split("\\.")).as(type.getName()).doesNotContain("spi");
            for (Method method : type.getDeclaredMethods()) {
                if (method.isSynthetic()) {
                    continue;
                }
                assertThat(method.getName().toLowerCase()).as(method.toString()).doesNotContain("exchange");
                if (Arrays.asList(method.getParameterTypes()).contains(MutationRequest.class)) {
                    assertThat(Economy.class.isAssignableFrom(type))
                            .as(method + " takes a request outside the Economy hierarchy")
                            .isTrue();
                }
            }
        }
    }

    @Test
    void no_economy_interface_method_takes_an_observer() {
        for (Method method : economyMethods()) {
            for (Class<?> parameter : method.getParameterTypes()) {
                boolean observer = parameter.getPackageName().equals("java.util.function")
                        || parameter == Runnable.class
                        || parameter == Callable.class
                        || parameter.isAnnotationPresent(FunctionalInterface.class)
                        || Listener.class.isAssignableFrom(parameter)
                        || parameter.getPackageName().equals("so.alaz.conduit.api.event");
                assertThat(observer).as(method + " parameter " + parameter.getName()).isFalse();
            }
        }
    }
}
