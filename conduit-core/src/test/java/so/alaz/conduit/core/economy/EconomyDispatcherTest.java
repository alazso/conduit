package so.alaz.conduit.core.economy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.EconomyAccountEvent;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.model.AccountEventType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.bukkit.plugin.ServicePriority;

class EconomyDispatcherTest {

    private static final Set<String> MUTATIONS = Set.of("deposit", "withdraw", "set", "transfer", "execute");
    private static final Set<String> LIFECYCLE = Set.of("createAccount", "deleteAccount", "renameAccount");
    private static final long TIMEOUT_SECONDS = 10;

    private final UUID alice = UUID.randomUUID();

    private MockEconomy backing;
    private RecordingEventPublisher events;
    private InterceptorBus interceptors;
    private EconomyDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        backing = MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withAccount(alice, new BigDecimal("100.00"))
                .build();
        events = new RecordingEventPublisher();
        interceptors = new InterceptorBus();
        dispatcher = new EconomyDispatcher(backing, interceptors, events);
    }

    @Test
    void negative_magnitude_throws_synchronously() {
        assertThatThrownBy(() -> dispatcher.deposit(alice, new BigDecimal("-5.00")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void zero_magnitude_throws_synchronously() {
        assertThatThrownBy(() -> dispatcher.withdraw(alice, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void over_scaled_amount_throws_synchronously() {
        assertThatThrownBy(() -> dispatcher.deposit(alice, new BigDecimal("1.234")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scale");
    }

    @Test
    void set_accepts_zero_but_rejects_negative() {
        EconomyResult zero = dispatcher.set(alice, BigDecimal.ZERO).join();
        assertThat(zero).isInstanceOf(EconomyResult.Success.class);

        assertThatThrownBy(() -> dispatcher.set(alice, new BigDecimal("-1.00")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void successful_deposit_publishes_transaction_event() {
        EconomyResult result = dispatcher.deposit(alice, new BigDecimal("25.00")).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(backing.getBalance(alice).join().amount()).isEqualByComparingTo("125.00");

        List<EconomyTransactionEvent> published = events.ofType(EconomyTransactionEvent.class);
        assertThat(published).hasSize(1);
        assertThat(published.get(0).getTransaction().amount()).isEqualByComparingTo("25.00");
    }

    @Test
    void interceptor_veto_aborts_with_Rejected_and_publishes_no_event() {
        interceptors.register(ctx -> false, TestPlugins.named("Guard"), ServicePriority.Normal);

        EconomyResult result = dispatcher.withdraw(alice, new BigDecimal("10.00")).join();

        // A policy veto is a Rejected, not a ProviderError (the backend was never asked).
        assertThat(result).isInstanceOf(EconomyResult.Rejected.class);
        assertThat(((EconomyResult.Rejected) result).code()).isEqualTo(EconomyResult.Rejected.INTERCEPTOR_VETO);
        assertThat(((EconomyResult.Rejected) result).reason()).contains("interceptor");
        // Balance untouched; no event fired.
        assertThat(backing.getBalance(alice).join().amount()).isEqualByComparingTo("100.00");
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void throwing_interceptor_rejects_with_interceptor_veto_without_calling_the_provider() {
        AtomicInteger providerCalls = new AtomicInteger();
        Economy counting = (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                new Class<?>[]{Economy.class}, (proxy, method, args) -> {
                    if (MUTATIONS.contains(method.getName())) {
                        providerCalls.incrementAndGet();
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        EconomyDispatcher guarded = new EconomyDispatcher(counting, interceptors, events);
        interceptors.register(ctx -> { throw new IllegalStateException("policy store offline"); },
                TestPlugins.named("Guard"), ServicePriority.Normal);

        EconomyResult withdraw = guarded.withdraw(alice, new BigDecimal("10.00")).join();
        EconomyResult deposit = guarded.deposit(alice, new BigDecimal("10.00")).join();
        EconomyResult set = guarded.set(alice, new BigDecimal("10.00")).join();
        EconomyResult transfer = guarded.transfer(alice, UUID.randomUUID(), new BigDecimal("10.00")).join();

        assertThat(List.of(withdraw, deposit, set, transfer)).allSatisfy(result -> {
            assertThat(result).isInstanceOf(EconomyResult.Rejected.class);
            assertThat(((EconomyResult.Rejected) result).code()).isEqualTo(EconomyResult.Rejected.INTERCEPTOR_VETO);
        });
        assertThat(providerCalls).hasValue(0);
        assertThat(backing.getBalance(alice).join().amount()).isEqualByComparingTo("100.00");
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void caller_token_is_attributed_to_published_event() {
        CallerToken token = CallerToken.create(TestPlugins.named("Shop"), "Shop");

        CallerToken.runWith(token, () -> dispatcher.deposit(alice, new BigDecimal("5.00")).join());

        List<EconomyTransactionEvent> published = events.ofType(EconomyTransactionEvent.class);
        assertThat(published).hasSize(1);
        assertThat(published.get(0).getCaller()).isSameAs(token);
    }

    @Test
    void create_and_delete_account_publish_account_events() {
        UUID bob = UUID.randomUUID();
        dispatcher.createAccount(bob).join();
        dispatcher.deleteAccount(bob).join();

        List<EconomyAccountEvent> published = events.ofType(EconomyAccountEvent.class);
        assertThat(published).hasSize(2);
        assertThat(published.get(0).getType()).isEqualTo(AccountEventType.CREATED);
        assertThat(published.get(1).getType()).isEqualTo(AccountEventType.DELETED);
    }

    @Test
    void createAccount_on_an_existing_account_is_Rejected_and_publishes_no_account_event() {
        EconomyResult result = dispatcher.createAccount(alice).join();

        assertThat(result).isInstanceOf(EconomyResult.Rejected.class);
        assertThat(backing.getBalance(alice).join().amount()).isEqualByComparingTo("100.00");
        assertThat(events.ofType(EconomyAccountEvent.class)).isEmpty();
    }

    @Test
    void createAccount_publishes_CREATED_from_the_provider_answer_without_a_hasAccount_read() {
        AtomicInteger hasAccountCalls = new AtomicInteger();
        Economy noReads = forwarding((method, args) -> {
            if (method.getName().equals("hasAccount")) {
                hasAccountCalls.incrementAndGet();
                throw new IllegalStateException("account store offline");
            }
            return NOT_HANDLED;
        });
        EconomyDispatcher guarded = new EconomyDispatcher(noReads, interceptors, events);
        UUID bob = UUID.randomUUID();

        EconomyResult result = guarded.createAccount(bob).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(hasAccountCalls).hasValue(0);
        assertThat(events.ofType(EconomyAccountEvent.class)).singleElement().satisfies(event -> {
            assertThat(event.getType()).isEqualTo(AccountEventType.CREATED);
            assertThat(event.getUuid()).isEqualTo(bob);
        });
    }

    @Test
    void first_credit_and_first_SET_publish_no_account_event() {
        UUID credited = UUID.randomUUID();
        UUID set = UUID.randomUUID();

        assertThat(dispatcher.deposit(credited, new BigDecimal("5.00")).join()).isInstanceOf(EconomyResult.Success.class);
        assertThat(dispatcher.set(set, new BigDecimal("7.00")).join()).isInstanceOf(EconomyResult.Success.class);

        assertThat(backing.hasAccount(credited).join()).isTrue();
        assertThat(backing.hasAccount(set).join()).isTrue();
        assertThat(events.ofType(EconomyAccountEvent.class)).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).hasSize(2);
    }

    @Test
    void unsupported_lifecycle_decline_publishes_no_account_event() {
        Economy declining = forwarding((method, args) -> switch (method.getName()) {
            case "createAccount", "deleteAccount", "renameAccount" -> CompletableFuture.completedFuture(
                    (EconomyResult) new EconomyResult.Unsupported("account lifecycle"));
            default -> NOT_HANDLED;
        });
        EconomyDispatcher guarded = new EconomyDispatcher(declining, interceptors, events);

        assertThat(guarded.createAccount(alice).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(guarded.deleteAccount(alice).join()).isInstanceOf(EconomyResult.Unsupported.class);
        assertThat(guarded.renameAccount(alice, "Alice").join()).isInstanceOf(EconomyResult.Unsupported.class);

        assertThat(events.ofType(EconomyAccountEvent.class)).isEmpty();
    }

    @Test
    void createAccount_on_a_new_account_publishes_one_CREATED_event() {
        UUID bob = UUID.randomUUID();

        dispatcher.createAccount(bob).join();
        dispatcher.createAccount(bob).join();

        List<EconomyAccountEvent> published = events.ofType(EconomyAccountEvent.class);
        assertThat(published).hasSize(1);
        assertThat(published.get(0).getType()).isEqualTo(AccountEventType.CREATED);
    }

    @Test
    void concurrent_createAccount_calls_publish_CREATED_once_per_creation() throws Exception {
        Set<UUID> records = ConcurrentHashMap.newKeySet();
        CyclicBarrier bothInside = new CyclicBarrier(2);
        Economy racing = forwarding((method, args) -> {
            if (!method.getName().equals("createAccount")) {
                return NOT_HANDLED;
            }
            UUID uuid = (UUID) args[0];
            try {
                bothInside.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (Exception notOverlapped) {
                throw new AssertionError("the two createAccount calls did not overlap", notOverlapped);
            }
            return CompletableFuture.completedFuture(records.add(uuid)
                    ? new EconomyResult.Success(uuid, backing.defaultCurrency(), BigDecimal.ZERO, null)
                    : new EconomyResult.Rejected("mockeconomy:account_exists", "exists"));
        });
        EconomyDispatcher guarded = new EconomyDispatcher(racing, interceptors, events);
        UUID bob = UUID.randomUUID();
        ExecutorService callers = Executors.newFixedThreadPool(2);
        List<EconomyResult> results;
        try {
            Future<EconomyResult> first = callers.submit(() -> guarded.createAccount(bob).join());
            Future<EconomyResult> second = callers.submit(() -> guarded.createAccount(bob).join());
            results = List.of(first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            callers.shutdownNow();
        }

        assertThat(results).filteredOn(EconomyResult::isSuccess).hasSize(1);
        assertThat(results).filteredOn(EconomyResult.Rejected.class::isInstance).hasSize(1);
        assertThat(events.ofType(EconomyAccountEvent.class)).singleElement().satisfies(event -> {
            assertThat(event.getType()).isEqualTo(AccountEventType.CREATED);
            assertThat(event.getUuid()).isEqualTo(bob);
        });
    }

    @Test
    void createAccount_Success_of_a_contract_1_0_provider_publishes_no_account_event() {
        Economy legacy = forwarding((method, args) ->
                method.getName().equals("requiredApiVersion") ? "1.0" : NOT_HANDLED);
        EconomyDispatcher guarded = new EconomyDispatcher(legacy, interceptors, events);
        UUID bob = UUID.randomUUID();

        assertThat(guarded.createAccount(bob).join()).isInstanceOf(EconomyResult.Success.class);
        assertThat(guarded.deleteAccount(bob).join()).isInstanceOf(EconomyResult.Success.class);

        assertThat(events.ofType(EconomyAccountEvent.class)).singleElement()
                .satisfies(event -> assertThat(event.getType()).isEqualTo(AccountEventType.DELETED));
    }

    @Test
    void cancelled_lifecycle_futures_do_not_suppress_the_account_events_of_a_later_Success() {
        CompletableFuture<EconomyResult> created = new CompletableFuture<>();
        CompletableFuture<EconomyResult> deleted = new CompletableFuture<>();
        CompletableFuture<EconomyResult> renamed = new CompletableFuture<>();
        Economy pending = forwarding((method, args) -> switch (method.getName()) {
            case "createAccount" -> created;
            case "deleteAccount" -> deleted;
            case "renameAccount" -> renamed;
            default -> NOT_HANDLED;
        });
        EconomyDispatcher guarded = new EconomyDispatcher(pending, interceptors, events);
        UUID bob = UUID.randomUUID();

        List<CompletableFuture<EconomyResult>> returned = List.of(
                guarded.createAccount(bob), guarded.renameAccount(bob, "Bob"), guarded.deleteAccount(bob));
        returned.forEach(future -> future.cancel(false));
        EconomyResult.Success lifecycle = new EconomyResult.Success(bob, backing.defaultCurrency(), BigDecimal.ZERO, null);
        created.complete(lifecycle);
        renamed.complete(lifecycle);
        deleted.complete(lifecycle);

        assertThat(returned).allSatisfy(future -> assertThat(future).isCancelled());
        assertThat(events.ofType(EconomyAccountEvent.class)).extracting(EconomyAccountEvent::getType)
                .containsExactly(AccountEventType.CREATED, AccountEventType.RENAMED, AccountEventType.DELETED);
    }

    @Test
    void lifecycle_call_whose_provider_throws_fails_the_returned_future_and_publishes_nothing() {
        IllegalStateException closed = new IllegalStateException("storage closed");
        Economy throwing = forwarding((method, args) -> {
            if (LIFECYCLE.contains(method.getName())) {
                throw closed;
            }
            return NOT_HANDLED;
        });
        EconomyDispatcher guarded = new EconomyDispatcher(throwing, interceptors, events);
        UUID bob = UUID.randomUUID();

        List<CompletableFuture<EconomyResult>> returned = List.of(
                guarded.createAccount(bob), guarded.deleteAccount(bob), guarded.renameAccount(bob, "Bob"));

        assertThat(returned).allSatisfy(future -> assertThatThrownBy(future::join)
                .isInstanceOf(CompletionException.class)
                .cause().isSameAs(closed));
        assertThat(events.ofType(EconomyAccountEvent.class)).isEmpty();
    }

    @Test
    void lifecycle_call_whose_provider_returns_no_future_fails_the_returned_future_and_publishes_nothing() {
        Economy futureless = forwarding((method, args) -> LIFECYCLE.contains(method.getName()) ? null : NOT_HANDLED);
        EconomyDispatcher guarded = new EconomyDispatcher(futureless, interceptors, events);
        UUID bob = UUID.randomUUID();

        List<CompletableFuture<EconomyResult>> returned = List.of(
                guarded.createAccount(bob), guarded.deleteAccount(bob), guarded.renameAccount(bob, "Bob"));

        assertThat(returned).allSatisfy(future -> assertThatThrownBy(future::join)
                .isInstanceOf(CompletionException.class)
                .cause().isInstanceOf(IllegalStateException.class)
                .hasMessage("The provider returned no future"));
        assertThat(events.ofType(EconomyAccountEvent.class)).isEmpty();
    }

    @Test
    void dispatcher_exposes_unwrapped_delegate() {
        Economy delegate = dispatcher.delegate();
        assertThat(delegate).isSameAs(backing);
    }

    private static final Object NOT_HANDLED = new Object();

    /** An {@link Economy} over the backing mock whose calls {@code override} may answer first. */
    private Economy forwarding(BiFunction<Method, Object[], Object> override) {
        return (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(), new Class<?>[]{Economy.class},
                (proxy, method, args) -> {
                    Object answer = override.apply(method, args);
                    if (answer != NOT_HANDLED) {
                        return answer;
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
