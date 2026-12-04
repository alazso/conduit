package so.alaz.conduit.core.registry;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.ActiveProviderChangeEvent;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.LogCapture;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.ScriptedEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;
import so.alaz.taffy.test.RaceRunner;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers {@code subscribeProvider}: the first call, a call per change of the
 * active backend, the delivery queue that orders the calls, isolation and
 * removal.
 */
class ProviderSubscriptionTest {

    private RecordingEventPublisher events;
    private LogCapture log;
    private ProviderRegistryImpl registry;
    private Plugin subscriber;
    private Plugin providers;

    @BeforeEach
    void setUp() {
        events = new RecordingEventPublisher();
        log = new LogCapture();
        registry = new ProviderRegistryImpl(events, new InterceptorBus(), log.logger());
        subscriber = TestPlugins.named("Subscriber");
        providers = TestPlugins.named("Providers");
    }

    @Test
    void subscriber_called_at_once_when_a_provider_is_present() {
        List<Economy> before = new ArrayList<>();
        registry.subscribeProvider(Economy.class, subscriber, before::add);
        assertThat(before).isEmpty();

        registry.register(mock("Coins"), providers, ServicePriority.Normal);
        List<Economy> seen = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();

        registry.subscribeProvider(Economy.class, subscriber, handle -> {
            seen.add(handle);
            threads.add(Thread.currentThread());
        });

        assertThat(seen).containsExactly(registry.requireProvider(Economy.class));
        assertThat(threads).containsExactly(Thread.currentThread());
        assertThat(before).containsExactly(registry.requireProvider(Economy.class));
    }

    @Test
    void subscriber_called_again_with_the_new_handle_after_every_active_change() {
        List<Economy> seen = new ArrayList<>();
        registry.subscribeProvider(Economy.class, subscriber, seen::add);

        registry.register(mock("First"), providers, ServicePriority.Normal);
        Economy first = registry.getProvider("First").orElseThrow();
        MockEconomy secondProvider = mock("Second");
        registry.register(secondProvider, providers, ServicePriority.High);
        Economy second = registry.getProvider("Second").orElseThrow();
        registry.setEconomyProviderOverride("first");
        registry.register(mock("Third"), providers, ServicePriority.Low);
        registry.setEconomyProviderOverride(null);
        registry.unregister(secondProvider);

        assertThat(seen).containsExactly(first, second, first, second, first);
        assertThat(seen.get(seen.size() - 1)).isSameAs(registry.requireProvider(Economy.class));
    }

    @Test
    void subscriber_not_called_when_the_last_provider_leaves() {
        MockEconomy only = mock("Only");
        registry.register(only, providers, ServicePriority.Normal);
        AtomicReference<Economy> held = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        registry.subscribeProvider(Economy.class, subscriber, handle -> {
            calls.incrementAndGet();
            held.set(handle);
        });

        registry.unregister(only);

        assertThat(calls).hasValue(1);
        assertThat(events.ofType(ActiveProviderChangeEvent.class)).last()
                .satisfies(change -> assertThat(change.getNewProvider()).isNull());
        EconomyResult retired = held.get().deposit(UUID.randomUUID(), BigDecimal.ONE).join();
        assertThat(retired).isInstanceOfSatisfying(EconomyResult.Rejected.class, rejected ->
                assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.PROVIDER_RETIRED));
    }

    @Test
    void subscriber_not_called_when_the_new_backend_lacks_the_extension() {
        List<BankingEconomy> banks = new ArrayList<>();
        List<Economy> all = new ArrayList<>();
        registry.subscribeProvider(BankingEconomy.class, subscriber, banks::add);
        registry.subscribeProvider(Economy.class, subscriber, all::add);
        ScriptedEconomy plain = new ScriptedEconomy();

        registry.register(mock("Rich"), providers, ServicePriority.Normal);
        registry.register(plain, providers, ServicePriority.Highest);
        registry.unregister(plain);

        Economy rich = registry.getProvider("Rich").orElseThrow();
        assertThat(banks).containsExactly((BankingEconomy) rich, (BankingEconomy) rich);
        assertThat(all).hasSize(3);
        assertThat(all.get(1)).isNotInstanceOf(BankingEconomy.class);
    }

    @Test
    void calls_are_serialised_and_in_change_order_with_two_concurrent_changers() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Economy> seen = new CopyOnWriteArrayList<>();
        List<Thread> threads = new CopyOnWriteArrayList<>();
        AtomicInteger running = new AtomicInteger();
        AtomicInteger overlap = new AtomicInteger();
        registry.subscribeProvider(Economy.class, subscriber, handle -> {
            if (running.incrementAndGet() > 1) {
                overlap.incrementAndGet();
            }
            seen.add(handle);
            threads.add(Thread.currentThread());
            if (seen.size() == 1) {
                entered.countDown();
                await(release);
            }
            running.decrementAndGet();
        });

        AtomicReference<Thread> drainer = new AtomicReference<>();
        AtomicBoolean drainerReturned = new AtomicBoolean();
        AtomicBoolean drainerReturnedWhileBlocked = new AtomicBoolean(true);
        AtomicInteger seenWhileBlocked = new AtomicInteger(-1);
        AtomicReference<Thread.State> drainerStateWhileBlocked = new AtomicReference<>();
        RaceRunner.<Void>race(2, changer -> {
            if (changer == 0) {
                drainer.set(Thread.currentThread());
                registry.register(mock("First"), providers, ServicePriority.Normal);
                drainerReturned.set(true);
                return null;
            }
            try {
                await(entered);
                registry.register(mock("Second"), providers, ServicePriority.High);
                registry.register(mock("Third"), providers, ServicePriority.Highest);
                seenWhileBlocked.set(seen.size());
                drainerReturnedWhileBlocked.set(drainerReturned.get());
                drainerStateWhileBlocked.set(awaitParked(drainer.get()));
            } finally {
                release.countDown();
            }
            return null;
        });

        assertThat(seenWhileBlocked).hasValue(1);
        assertThat(drainerReturnedWhileBlocked).isFalse();
        assertThat(drainerStateWhileBlocked.get()).isIn(Thread.State.WAITING, Thread.State.TIMED_WAITING);
        assertThat(threads).containsOnly(drainer.get());
        assertThat(seen).containsExactly(
                registry.getProvider("First").orElseThrow(),
                registry.getProvider("Second").orElseThrow(),
                registry.getProvider("Third").orElseThrow());
        assertThat(seen.get(2)).isSameAs(registry.requireProvider(Economy.class));
        assertThat(overlap).hasValue(0);
    }

    @Test
    void change_made_inside_a_consumer_is_delivered_after_it_returns() {
        List<String> trace = new ArrayList<>();
        MockEconomy inner = mock("Inner");
        registry.subscribeProvider(Economy.class, subscriber, handle -> {
            trace.add("enter " + handle.getName());
            if (handle.getName().equals("Outer")) {
                registry.register(inner, providers, ServicePriority.High);
                trace.add("registered Inner");
            }
            trace.add("leave " + handle.getName());
        });

        registry.register(mock("Outer"), providers, ServicePriority.Normal);

        assertThat(trace).containsExactly(
                "enter Outer", "registered Inner", "leave Outer", "enter Inner", "leave Inner");
    }

    @Test
    void subscription_made_inside_a_consumer_gets_its_first_call_before_subscribeProvider_returns() {
        List<String> trace = new ArrayList<>();
        AtomicBoolean subscribed = new AtomicBoolean();
        registry.register(mock("First"), providers, ServicePriority.Normal);

        registry.subscribeProvider(Economy.class, subscriber, outer -> {
            trace.add("outer " + outer.getName());
            if (subscribed.compareAndSet(false, true)) {
                registry.subscribeProvider(Economy.class, subscriber, inner -> trace.add("inner " + inner.getName()));
                trace.add("subscribed");
            }
        });
        registry.register(mock("Second"), providers, ServicePriority.High);

        assertThat(trace).containsExactly("outer First", "inner First", "subscribed", "outer Second", "inner Second");
    }

    @Test
    void subscription_made_inside_a_whenProviderAvailable_consumer_gets_its_first_call_before_subscribeProvider_returns() {
        List<String> trace = new ArrayList<>();
        registry.subscribeProvider(Economy.class, subscriber, handle -> trace.add("shop " + handle.getName()));
        registry.whenProviderAvailable(Economy.class, available -> {
            registry.subscribeProvider(Economy.class, TestPlugins.named("Other"),
                    handle -> trace.add("other " + handle.getName()));
            trace.add("subscribeProvider returned");
        });

        registry.register(mock("Coins"), providers, ServicePriority.Normal);
        trace.add("register returned");

        assertThat(trace).containsExactly("shop Coins", "other Coins", "subscribeProvider returned", "register returned");
    }

    @Test
    @SuppressWarnings("rawtypes")
    void subscriber_call_follows_the_hand_off_of_its_change_event() {
        List<Integer> eventsHandedOff = new ArrayList<>();
        List<Object> latestPayloads = new ArrayList<>();
        List<Economy> seen = new ArrayList<>();
        registry.subscribeProvider(Economy.class, subscriber, handle -> {
            List<ActiveProviderChangeEvent> changes = events.ofType(ActiveProviderChangeEvent.class);
            eventsHandedOff.add(changes.size());
            latestPayloads.add(changes.get(changes.size() - 1).getNewProvider());
            seen.add(handle);
        });

        registry.register(mock("First"), providers, ServicePriority.Normal);
        registry.register(mock("Second"), providers, ServicePriority.High);
        registry.setEconomyProviderOverride("First");

        assertThat(eventsHandedOff).containsExactly(1, 2, 3);
        assertThat(latestPayloads).containsExactlyElementsOf(seen);
    }

    @Test
    void throwing_subscriber_is_isolated() {
        IllegalStateException failure = new IllegalStateException("subscriber failed");
        AtomicInteger thrown = new AtomicInteger();
        List<Economy> healthy = new ArrayList<>();
        registry.subscribeProvider(Economy.class, TestPlugins.named("Broken"), handle -> {
            thrown.incrementAndGet();
            throw failure;
        });
        registry.subscribeProvider(Economy.class, subscriber, healthy::add);

        registry.register(mock("First"), providers, ServicePriority.Normal);
        registry.register(mock("Second"), providers, ServicePriority.High);

        assertThat(registry.getProviders(Economy.class)).hasSize(2);
        assertThat(healthy).hasSize(2);
        assertThat(thrown).hasValue(2);
        assertThat(log.records()).hasSize(2).allSatisfy(record -> {
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getMessage()).contains("Broken").contains(Economy.class.getName());
            assertThat(record.getThrown()).isSameAs(failure);
        });
    }

    @Test
    void unsubscribeProvider_removes_the_consumer_for_every_service_type() {
        registry.register(mock("First"), providers, ServicePriority.Normal);
        List<Object> seen = new ArrayList<>();
        List<Object> other = new ArrayList<>();
        Consumer<Object> consumer = seen::add;
        registry.subscribeProvider(Economy.class, subscriber, as(consumer));
        registry.subscribeProvider(BankingEconomy.class, subscriber, as(consumer));
        registry.subscribeProvider(Economy.class, subscriber, other::add);
        assertThat(seen).hasSize(2);

        registry.unsubscribeProvider(consumer);
        registry.unsubscribeProvider(consumer);
        registry.register(mock("Second"), providers, ServicePriority.High);

        assertThat(seen).hasSize(2);
        assertThat(other).hasSize(2);
    }

    @Test
    void no_call_after_unsubscribe_or_plugin_disable() {
        Plugin leaving = TestPlugins.named("Leaving");
        List<Economy> purged = new ArrayList<>();
        List<Economy> selfRemoving = new ArrayList<>();
        List<Economy> staying = new ArrayList<>();
        registry.subscribeProvider(Economy.class, leaving, purged::add);
        registry.subscribeProvider(Economy.class, subscriber, new Consumer<>() {
            @Override
            public void accept(Economy handle) {
                selfRemoving.add(handle);
                registry.unsubscribeProvider(this);
            }
        });
        registry.subscribeProvider(Economy.class, subscriber, staying::add);
        registry.register(mock("Kept"), providers, ServicePriority.Normal);
        registry.register(mock("Leaving"), leaving, ServicePriority.High);

        registry.purge(leaving);
        registry.register(mock("Later"), providers, ServicePriority.Highest);

        assertThat(purged).hasSize(2);
        assertThat(selfRemoving).hasSize(1);
        assertThat(staying).extracting(Economy::getName).containsExactly("Kept", "Leaving", "Kept", "Later");
    }

    @Test
    void whenProviderAvailable_still_runs_once() {
        List<Economy> once = new ArrayList<>();
        registry.whenProviderAvailable(Economy.class, once::add);

        MockEconomy first = mock("First");
        registry.register(first, providers, ServicePriority.Normal);
        registry.register(mock("Second"), providers, ServicePriority.High);
        registry.setEconomyProviderOverride("First");
        registry.unregister(first);

        assertThat(once).extracting(Economy::getName).containsExactly("First");
    }

    @SuppressWarnings("unchecked")
    private static <T> Consumer<T> as(Consumer<?> consumer) {
        return (Consumer<T>) consumer;
    }

    /**
     * Polls the state of {@code thread} until it is parked or ten seconds pass.
     *
     * @return the last state seen
     */
    private static Thread.State awaitParked(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Thread.State state = thread.getState();
        while (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            state = thread.getState();
        }
        return state;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static MockEconomy mock(String name) {
        return MockEconomy.builder().name(name).withCurrency("coins", "$", 2).build();
    }
}
