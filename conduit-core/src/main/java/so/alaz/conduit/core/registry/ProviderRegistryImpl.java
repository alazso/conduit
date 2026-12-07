package so.alaz.conduit.core.registry;

import org.bukkit.event.Event;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.ActiveProviderChangeEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor;
import so.alaz.conduit.api.event.ProviderRegisterEvent;
import so.alaz.conduit.api.event.ProviderUnregisterEvent;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.api.registry.ProviderInfo;
import so.alaz.conduit.api.registry.ProviderRegistry;
import so.alaz.conduit.core.economy.ContractVersions;
import so.alaz.conduit.core.economy.DispatchInvocationHandler;
import so.alaz.conduit.core.events.EventPublisher;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderSubscriptions.Delivery;
import so.alaz.conduit.core.registry.ProviderSubscriptions.Subscription;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Thread-safe {@link ProviderRegistry} implementation.
 *
 * <p>An {@link Economy} provider is one registration per backend, keyed by its
 * id ({@link Economy#getName()}, compared ignoring case). Its handle is created
 * once, when it registers, and every economy lookup returns that handle. The
 * handle is retired when the provider is unregistered, its plugin is purged or
 * the registry is closed.
 * A provider, subscription, caller token or interceptor is accepted only from a
 * plugin that is enabled, and only until {@link #close()}.
 * Every change of the active economy backend publishes one
 * {@link ActiveProviderChangeEvent} carrying handles. From a call of
 * {@link #armOverrideWarning()} to a call of {@link #disarmOverrideWarning()},
 * a configured provider override that matches no registered id while a
 * provider is registered is logged once per distinct value. Any other provider
 * keeps the hierarchy rules of the registered type and publishes no change
 * event.
 *
 * <p>All mutation and resolution happens under a single monitor; events and
 * deferred consumers are collected under the lock and dispatched after it is
 * released, so listeners may safely call back into the registry. Each event
 * publication and each deferred consumer runs in its own try and catch: a
 * failure is logged and never leaves {@code register} or {@code unregister},
 * and the remaining events and consumers still run. A deferred consumer has
 * no owning plugin, so its failure is logged without one.
 *
 * <p>Provider subscriptions are delivered through {@link ProviderSubscriptions}:
 * every change of the active backend is queued under the lock, made ready after
 * its {@link ActiveProviderChangeEvent} has been handed to the publisher, and
 * delivered by the thread that drains the queue after the lock is released.
 *
 * <p>{@link #close()} ends the registry when Conduit is disabled. It publishes
 * no event and calls no consumer, because the scheduler of a disabled plugin
 * refuses tasks.
 */
@ApiStatus.Internal
public final class ProviderRegistryImpl implements ProviderRegistry {

    /**
     * One registration. An economy registration has the service type
     * {@code Economy.class}, a handle and an id; any other registration has
     * neither.
     */
    private record Registration(Class<?> service, Object provider, @Nullable Economy handle, @Nullable String id,
                                Plugin plugin, ServicePriority priority, long seq) {

        boolean economy() {
            return handle != null;
        }

        Object exposed() {
            return handle != null ? handle : provider;
        }
    }

    private record DeferredConsumer(Class<?> service, Consumer<Object> consumer, Object provider) {}

    private final Object lock = new Object();
    private final List<Registration> registrations = new ArrayList<>();
    private final Set<Object> instances = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Class<?>, List<Consumer<?>>> pending = new HashMap<>();
    private final Map<Plugin, CallerToken> callers = new IdentityHashMap<>();
    private final Set<String> warnedOverrides = new HashSet<>();

    private final EventPublisher events;
    private final InterceptorBus interceptors;
    private final Logger logger;
    private final ProviderSubscriptions subscriptions;

    private long seq;
    private boolean closed;
    private boolean overrideWarningArmed;
    private volatile @Nullable String economyProviderOverride;

    /**
     * Create a registry that logs listener and consumer failures to the
     * {@code Conduit} logger.
     *
     * @param events       publisher for registry lifecycle events
     * @param interceptors the shared interceptor bus
     */
    public ProviderRegistryImpl(@NotNull EventPublisher events, @NotNull InterceptorBus interceptors) {
        this(events, interceptors, Logger.getLogger("Conduit"));
    }

    /**
     * @param events       publisher for registry lifecycle events
     * @param interceptors the shared interceptor bus
     * @param logger       the logger for event publication, deferred consumer
     *                     and subscription failures and for the unmatched
     *                     override warning
     */
    public ProviderRegistryImpl(@NotNull EventPublisher events, @NotNull InterceptorBus interceptors, @NotNull Logger logger) {
        this.events = events;
        this.interceptors = interceptors;
        this.logger = Objects.requireNonNull(logger, "logger");
        this.subscriptions = new ProviderSubscriptions(this.logger);
    }

    // --- Lookup ---

    @Override
    public <T> @NotNull Optional<T> getProvider(@NotNull Class<T> service) {
        synchronized (lock) {
            return Optional.ofNullable(resolveActive(service));
        }
    }

    @Override
    public <T> @NotNull T requireProvider(@NotNull Class<T> service) {
        T provider;
        synchronized (lock) {
            provider = resolveActive(service);
        }
        if (provider == null) {
            throw new ProviderNotFoundException(service);
        }
        return provider;
    }

    @Override
    public <T> @NotNull List<T> getProviders(@NotNull Class<T> service) {
        synchronized (lock) {
            return resolveAll(service);
        }
    }

    @Override
    public @NotNull Optional<Economy> getProvider(@NotNull String providerId) {
        Objects.requireNonNull(providerId, "providerId");
        synchronized (lock) {
            Registration registration = economyById(providerId);
            return Optional.ofNullable(registration == null ? null : registration.handle());
        }
    }

    @Override
    public <T> @NotNull ProviderInfo<T> getProviderInfo(@NotNull Class<T> service) {
        synchronized (lock) {
            List<T> all = resolveAll(service);
            Registration active = activeRegistration(service);
            return new ProviderInfo<>(
                    Optional.ofNullable(active == null ? null : service.cast(active.exposed())),
                    all,
                    active == null ? null : active.priority(),
                    active == null ? null : active.plugin());
        }
    }

    // --- Registration ---

    @Override
    public void register(@NotNull Economy provider, @NotNull Plugin plugin, @NotNull ServicePriority priority) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(priority, "priority");
        requireEnabled(plugin);
        requireCompatibleApiVersion(provider);
        String id = Objects.requireNonNull(provider.getName(), "provider id");
        Economy handle = DispatchInvocationHandler.decorate(provider, interceptors, events, logger);

        Batch batch = new Batch();
        synchronized (lock) {
            requireOpen();
            requireUnregistered(provider);
            Registration sameId = economyById(id);
            if (sameId != null) {
                throw new IllegalStateException("An economy provider with id '" + sameId.id()
                        + "' is already registered; provider ids are compared ignoring case.");
            }
            Economy before = activeHandle();

            instances.add(provider);
            registrations.add(new Registration(Economy.class, provider, handle, id, plugin, priority, seq++));
            batch.events.add(new ProviderRegisterEvent<>(Economy.class, provider, priority, plugin));

            collect(before, batch);
        }
        deliver(batch);
    }

    @Override
    @Deprecated(since = "0.4.0")
    public <T> void register(@NotNull Class<T> service, @NotNull T provider, @NotNull Plugin plugin, @NotNull ServicePriority priority) {
        if (!service.isInstance(provider)) {
            throw new IllegalArgumentException(
                    "Provider " + provider.getClass().getName() + " is not an instance of service " + service.getName());
        }
        if (provider instanceof Economy economy) {
            register(economy, plugin, priority);
            return;
        }
        requireEnabled(plugin);

        Batch batch = new Batch();
        synchronized (lock) {
            requireOpen();
            requireUnregistered(provider);
            Economy before = activeHandle();

            instances.add(provider);
            registrations.add(new Registration(service, provider, null, null, plugin, priority, seq++));
            batch.events.add(new ProviderRegisterEvent<>(service, provider, priority, plugin));

            collect(before, batch);
        }
        deliver(batch);
    }

    @Override
    public void unregister(@NotNull Economy provider) {
        Objects.requireNonNull(provider, "provider");
        remove(Economy.class, provider);
    }

    @Override
    @Deprecated(since = "0.4.0")
    public <T> void unregister(@NotNull Class<T> service, @NotNull T provider) {
        if (provider instanceof Economy economy) {
            unregister(economy);
            return;
        }
        remove(service, provider);
    }

    private void remove(Class<?> service, Object provider) {
        Batch batch = new Batch();
        synchronized (lock) {
            Registration found = null;
            for (Registration r : registrations) {
                if (r.service().equals(service) && r.provider() == provider) {
                    found = r;
                    break;
                }
            }
            if (found == null) {
                return;
            }
            Economy before = activeHandle();

            removeRegistration(found, batch);

            collect(before, batch);
        }
        deliver(batch);
    }

    /**
     * Remove everything {@code plugin} registered: its providers, whose economy
     * handles are retired as by {@link #unregister(Economy)}, its interceptors,
     * its provider subscriptions and its caller token. A
     * {@code whenProviderAvailable} consumer has no owner and is kept.
     *
     * @param plugin the disabled plugin, compared by identity
     */
    public void purge(@NotNull Plugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        Batch batch = new Batch();
        List<Subscription> removed;
        synchronized (lock) {
            Economy before = activeHandle();
            callers.remove(plugin);
            removed = subscriptions.removeAll(plugin);
            for (Registration r : List.copyOf(registrations)) {
                if (r.plugin() == plugin) {
                    removeRegistration(r, batch);
                }
            }

            collect(before, batch);
        }
        interceptors.unregisterAll(plugin);
        ProviderSubscriptions.retire(removed);
        deliver(batch);
    }

    /**
     * Close the registry when Conduit is disabled. Every economy handle is
     * retired as by {@link #unregister(Economy)}, and every registration,
     * provider subscription, caller token, interceptor and waiting
     * {@code whenProviderAvailable} consumer is removed. No event is published
     * and no consumer is called. After this call {@link #unregister(Economy)},
     * {@link #purge(Plugin)}, {@link #unsubscribeProvider(Consumer)} and
     * {@link #unregisterInterceptor(EconomyTransactionInterceptor)} do nothing
     * and publish nothing, every lookup finds no provider, and the
     * {@code register} methods, {@link #subscribeProvider},
     * {@link #whenProviderAvailable}, {@link #registerCaller(Plugin)} and
     * {@link #registerInterceptor} throw {@link IllegalStateException}. Calling
     * it again has no effect.
     */
    public void close() {
        List<Subscription> removed;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            for (Registration r : registrations) {
                if (r.economy()) {
                    DispatchInvocationHandler.retire(Objects.requireNonNull(r.handle()));
                }
            }
            registrations.clear();
            instances.clear();
            pending.clear();
            callers.clear();
            removed = subscriptions.removeAll();
            interceptors.clear();
        }
        ProviderSubscriptions.retire(removed);
    }

    /** Always invoked under {@code lock}. */
    private void removeRegistration(Registration registration, Batch batch) {
        registrations.remove(registration);
        instances.remove(registration.provider());
        if (registration.economy()) {
            DispatchInvocationHandler.retire(Objects.requireNonNull(registration.handle()));
        }
        batch.events.add(unregisterEvent(registration.service(), registration.provider()));
    }

    private static <T> ProviderUnregisterEvent<T> unregisterEvent(Class<T> service, Object provider) {
        return new ProviderUnregisterEvent<>(service, service.cast(provider));
    }

    // --- Deferred consumption ---

    @Override
    public <T> void whenProviderAvailable(@NotNull Class<T> service, @NotNull Consumer<T> consumer) {
        T active;
        synchronized (lock) {
            requireOpen();
            active = resolveActive(service);
            if (active == null) {
                pending.computeIfAbsent(service, k -> new ArrayList<>()).add(consumer);
                return;
            }
        }
        consumer.accept(active);
    }

    @Override
    public <T extends Economy> void subscribeProvider(@NotNull Class<T> service, @NotNull Plugin plugin,
                                                      @NotNull Consumer<T> consumer) {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(consumer, "consumer");
        requireEnabled(plugin);
        Delivery first = null;
        synchronized (lock) {
            requireOpen();
            Subscription subscription = subscriptions.add(service, plugin, consumer);
            T active = resolveActive(service);
            if (active != null) {
                first = subscriptions.enqueueFirst(subscription, active);
            }
        }
        subscriptions.deliverFirst(first);
    }

    @Override
    public void unsubscribeProvider(@NotNull Consumer<?> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        List<Subscription> removed;
        synchronized (lock) {
            removed = subscriptions.remove(consumer);
        }
        ProviderSubscriptions.retire(removed);
    }

    // --- Caller identity & interceptors ---

    @Override
    public @NotNull CallerToken registerCaller(@NotNull Plugin plugin) {
        requireEnabled(plugin);
        synchronized (lock) {
            requireOpen();
            return callers.computeIfAbsent(plugin, p -> CallerToken.create(p, p.getName()));
        }
    }

    @Override
    public void registerInterceptor(@NotNull EconomyTransactionInterceptor interceptor, @NotNull Plugin plugin, @NotNull ServicePriority priority) {
        requireEnabled(plugin);
        synchronized (lock) {
            requireOpen();
            interceptors.register(interceptor, plugin, priority);
        }
    }

    @Override
    public void unregisterInterceptor(@NotNull EconomyTransactionInterceptor interceptor) {
        interceptors.unregister(interceptor);
    }

    /**
     * Force economy resolution to prefer the provider with this id, compared
     * ignoring case, regardless of priority. {@code null} restores automatic
     * (priority-based) selection. A change of the active backend publishes an
     * {@link ActiveProviderChangeEvent}.
     *
     * @param name the provider id to prefer, or {@code null}
     */
    public void setEconomyProviderOverride(@Nullable String name) {
        Batch batch = new Batch();
        synchronized (lock) {
            Economy before = activeHandle();
            this.economyProviderOverride = name;

            collect(before, batch);
        }
        deliver(batch);
    }

    /**
     * Start logging the unmatched override warning; before the first call no
     * such warning is logged. The warning is logged at once when an override
     * is configured, at least one economy provider is registered and none has
     * the override's id, and after that by every later change that leaves the
     * registry in that state, once per distinct override value ignoring case,
     * until {@link #disarmOverrideWarning()} is called. Calling it again logs
     * nothing new.
     */
    public void armOverrideWarning() {
        String warning;
        synchronized (lock) {
            overrideWarningArmed = true;
            warning = overrideWarning();
        }
        if (warning != null) {
            logger.warning(warning);
        }
    }

    /**
     * Stop logging the unmatched override warning. No change after this call
     * logs it, until {@link #armOverrideWarning()} is called again.
     */
    public void disarmOverrideWarning() {
        synchronized (lock) {
            overrideWarningArmed = false;
        }
    }

    /**
     * @return the configured provider override while it matches no registered
     *         economy provider id, otherwise empty
     */
    public @NotNull Optional<String> unmatchedOverride() {
        synchronized (lock) {
            String override = economyProviderOverride;
            return override != null && economyById(override) == null ? Optional.of(override) : Optional.empty();
        }
    }

    // --- Internals ---

    /**
     * Refuse a registration from a plugin that is not enabled. A plugin is
     * purged once, when it is disabled, so a registration made after that would
     * never be removed.
     */
    private static void requireEnabled(Plugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        if (!plugin.isEnabled()) {
            throw new IllegalStateException("Plugin " + plugin.getName() + " is not enabled.");
        }
    }

    /**
     * Refuse a registration after {@link #close()}. Always invoked under
     * {@code lock}.
     */
    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Conduit is disabled; its provider registry accepts no registration.");
        }
    }

    private void requireUnregistered(Object provider) {
        if (instances.contains(provider)) {
            throw new IllegalStateException(
                    "Provider instance already registered: " + provider.getClass().getName() + ".");
        }
    }

    private @Nullable Registration economyById(String id) {
        for (Registration r : registrations) {
            if (r.economy() && Objects.requireNonNull(r.id()).equalsIgnoreCase(id)) {
                return r;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private <T> @Nullable T resolveActive(Class<T> service) {
        Registration active = activeRegistration(service);
        return active == null ? null : (T) active.exposed();
    }

    private static boolean isEconomyType(Class<?> service) {
        return Economy.class.isAssignableFrom(service);
    }

    /**
     * For {@link Economy} or one of its subtypes, the active economy
     * registration if its handle is an instance of {@code service}; for any
     * other type, the highest-priority registration whose registered type is
     * assignable to {@code service}.
     */
    private @Nullable Registration activeRegistration(Class<?> service) {
        if (isEconomyType(service)) {
            Registration active = activeEconomy();
            return active != null && service.isInstance(active.handle()) ? active : null;
        }
        Registration best = null;
        for (Registration r : registrations) {
            if (service.isAssignableFrom(r.service()) && (best == null || higherPriority(r, best))) {
                best = r;
            }
        }
        return best;
    }

    private @Nullable Registration activeEconomy() {
        String override = economyProviderOverride;
        if (override != null) {
            Registration overridden = economyById(override);
            if (overridden != null) {
                return overridden;
            }
        }
        Registration best = null;
        for (Registration r : registrations) {
            if (r.economy() && (best == null || higherPriority(r, best))) {
                best = r;
            }
        }
        return best;
    }

    private static boolean matches(Registration r, Class<?> service) {
        return isEconomyType(service)
                ? r.economy() && service.isInstance(r.handle())
                : service.isAssignableFrom(r.service());
    }

    @SuppressWarnings("unchecked")
    private <T> List<T> resolveAll(Class<T> service) {
        List<Registration> matches = new ArrayList<>();
        for (Registration r : registrations) {
            if (matches(r, service)) {
                matches.add(r);
            }
        }
        matches.sort(Comparator
                .comparingInt((Registration r) -> r.priority().ordinal()).reversed()
                .thenComparingLong(Registration::seq));
        List<T> out = new ArrayList<>(matches.size());
        for (Registration r : matches) {
            out.add((T) r.exposed());
        }
        return List.copyOf(out);
    }

    private static void requireCompatibleApiVersion(Economy economy) {
        String required = economy.requiredApiVersion();
        String runtime = Conduit.runtimeApiVersion();
        if (!ContractVersions.satisfied(required, runtime)) {
            throw new IllegalArgumentException(
                    "Economy provider '" + economy.getName() + "' requires Conduit API " + required
                            + " but this runtime provides " + runtime
                            + "; refusing to register an incompatible provider.");
        }
    }

    /** Higher priority wins; within equal priority, earlier registration (lower seq) wins. */
    private static boolean higherPriority(Registration candidate, Registration current) {
        int byPriority = Integer.compare(candidate.priority().ordinal(), current.priority().ordinal());
        if (byPriority != 0) {
            return byPriority > 0;
        }
        return candidate.seq() < current.seq();
    }

    private @Nullable Economy activeHandle() {
        Registration active = activeEconomy();
        return active == null ? null : active.handle();
    }

    /**
     * Hand every waiting {@code whenProviderAvailable} consumer whose service
     * now resolves to the provider it resolves to, and forget it.
     */
    private void collectPending(List<DeferredConsumer> out) {
        Iterator<Map.Entry<Class<?>, List<Consumer<?>>>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Class<?>, List<Consumer<?>>> entry = it.next();
            Object active = resolveActive(entry.getKey());
            if (active == null) {
                continue;
            }
            for (Consumer<?> consumer : entry.getValue()) {
                @SuppressWarnings("unchecked")
                Consumer<Object> typed = (Consumer<Object>) consumer;
                out.add(new DeferredConsumer(entry.getKey(), typed, active));
            }
            it.remove();
        }
    }

    /**
     * Collect the work a state change leaves for after the lock: the change
     * event and the subscription calls of a change of the active backend, the
     * {@code whenProviderAvailable} consumers that can now run, and the
     * unmatched override warning. Always invoked under {@code lock}.
     */
    private void collect(@Nullable Economy before, Batch batch) {
        Economy now = activeHandle();
        if (now != before) {
            batch.events.add(new ActiveProviderChangeEvent<>(Economy.class, before, now));
            batch.delivery = subscriptions.enqueueChange(now);
        }
        collectPending(batch.deferred);
        batch.warning = overrideWarning();
    }

    /**
     * A warning, once per distinct override value ignoring case, when the
     * warning is armed, an override is configured, at least one economy
     * provider is registered and none has the override's id. Always invoked
     * under {@code lock}.
     */
    private @Nullable String overrideWarning() {
        String override = economyProviderOverride;
        Registration active = activeEconomy();
        if (!overrideWarningArmed || override == null || active == null || economyById(override) != null
                || !warnedOverrides.add(override.toLowerCase(Locale.ROOT))) {
            return null;
        }
        return "The economy provider override '" + override + "' matches no registered provider; '"
                + active.id() + "' is active by priority.";
    }

    /**
     * Run the work of a state change after the lock is released: log the
     * warning, hand the events to the publisher, release the subscription calls
     * of the change, run the {@code whenProviderAvailable} consumers, then
     * drain the delivery queue. The subscription calls are released before the
     * consumers run, so a {@code subscribeProvider} call made by one of them
     * drains the calls of this change and its own first call before it returns.
     */
    private void deliver(Batch batch) {
        try {
            if (batch.warning != null) {
                logger.warning(batch.warning);
            }
            for (Event event : batch.events) {
                try {
                    events.publish(event);
                } catch (VirtualMachineError error) {
                    throw error;
                } catch (Throwable failure) {
                    logger.log(Level.WARNING, "Publishing " + event.getEventName() + " failed", failure);
                }
            }
        } finally {
            if (batch.delivery != null) {
                batch.delivery.ready();
            }
        }
        for (DeferredConsumer pendingConsumer : batch.deferred) {
            try {
                pendingConsumer.consumer().accept(pendingConsumer.provider());
            } catch (VirtualMachineError error) {
                throw error;
            } catch (Throwable failure) {
                logger.log(Level.WARNING, "A whenProviderAvailable consumer for "
                        + pendingConsumer.service().getName() + " threw", failure);
            }
        }
        subscriptions.drain();
    }

    /** The work one state change leaves for after the lock is released. */
    private static final class Batch {
        final List<Event> events = new ArrayList<>();
        final List<DeferredConsumer> deferred = new ArrayList<>();
        @Nullable String warning;
        @Nullable Delivery delivery;
    }
}
