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
import so.alaz.conduit.core.economy.DispatchInvocationHandler;
import so.alaz.conduit.core.events.EventPublisher;
import so.alaz.conduit.core.interceptor.InterceptorBus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
 * handle is retired when the provider is unregistered or its plugin is purged.
 * Any other provider keeps the hierarchy rules of the registered type.
 *
 * <p>All mutation and resolution happens under a single monitor; events and
 * deferred consumers are collected under the lock and dispatched after it is
 * released, so listeners may safely call back into the registry. Each event
 * publication and each deferred consumer runs in its own try and catch: a
 * failure is logged and never leaves {@code register} or {@code unregister},
 * and the remaining events and consumers still run. A deferred consumer has
 * no owning plugin, so its failure is logged without one.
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
    private final Set<Class<?>> trackedBases = new LinkedHashSet<>();

    private final EventPublisher events;
    private final InterceptorBus interceptors;
    private final Logger logger;

    private long seq;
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
     * @param logger       the logger for event publication and deferred
     *                     consumer failures
     */
    public ProviderRegistryImpl(@NotNull EventPublisher events, @NotNull InterceptorBus interceptors, @NotNull Logger logger) {
        this.events = events;
        this.interceptors = interceptors;
        this.logger = Objects.requireNonNull(logger, "logger");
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
        requireCompatibleApiVersion(provider);
        String id = Objects.requireNonNull(provider.getName(), "provider id");
        Economy handle = DispatchInvocationHandler.decorate(provider, interceptors, events, logger);

        List<Event> toPublish = new ArrayList<>();
        List<DeferredConsumer> deferred = new ArrayList<>();

        synchronized (lock) {
            requireUnregistered(provider);
            Registration sameId = economyById(id);
            if (sameId != null) {
                throw new IllegalStateException("An economy provider with id '" + sameId.id()
                        + "' is already registered; provider ids are compared ignoring case.");
            }

            trackedBases.addAll(conduitBases(Economy.class));
            Map<Class<?>, Object> before = snapshotActives();

            instances.add(provider);
            registrations.add(new Registration(Economy.class, provider, handle, id, plugin, priority, seq++));

            Map<Class<?>, Object> after = snapshotActives();

            toPublish.add(new ProviderRegisterEvent<>(Economy.class, provider, priority, plugin));
            collectActiveChanges(before, after, toPublish);
            collectPending(deferred);
        }

        dispatch(toPublish, deferred);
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

        List<Event> toPublish = new ArrayList<>();
        List<DeferredConsumer> deferred = new ArrayList<>();

        synchronized (lock) {
            requireUnregistered(provider);

            trackedBases.addAll(conduitBases(service));
            Map<Class<?>, Object> before = snapshotActives();

            instances.add(provider);
            registrations.add(new Registration(service, provider, null, null, plugin, priority, seq++));

            Map<Class<?>, Object> after = snapshotActives();

            toPublish.add(new ProviderRegisterEvent<>(service, provider, priority, plugin));
            collectActiveChanges(before, after, toPublish);
            collectPending(deferred);
        }

        dispatch(toPublish, deferred);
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
        List<Event> toPublish = new ArrayList<>();
        List<DeferredConsumer> deferred = new ArrayList<>();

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
            Map<Class<?>, Object> before = snapshotActives();
            removeRegistration(found, toPublish);
            Map<Class<?>, Object> after = snapshotActives();

            collectActiveChanges(before, after, toPublish);
            collectPending(deferred);
        }

        dispatch(toPublish, deferred);
    }

    /**
     * Remove everything {@code plugin} registered: its providers, whose economy
     * handles are retired as by {@link #unregister(Economy)}, its interceptors
     * and its caller token. A {@code whenProviderAvailable} consumer has no
     * owner and is kept.
     *
     * @param plugin the disabled plugin, compared by identity
     */
    public void purge(@NotNull Plugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        List<Event> toPublish = new ArrayList<>();
        List<DeferredConsumer> deferred = new ArrayList<>();

        synchronized (lock) {
            callers.remove(plugin);
            List<Registration> owned = new ArrayList<>();
            for (Registration r : registrations) {
                if (r.plugin() == plugin) {
                    owned.add(r);
                }
            }
            if (!owned.isEmpty()) {
                Map<Class<?>, Object> before = snapshotActives();
                for (Registration r : owned) {
                    removeRegistration(r, toPublish);
                }
                Map<Class<?>, Object> after = snapshotActives();

                collectActiveChanges(before, after, toPublish);
                collectPending(deferred);
            }
        }

        interceptors.unregisterAll(plugin);
        dispatch(toPublish, deferred);
    }

    /** Always invoked under {@code lock}. */
    private void removeRegistration(Registration registration, List<Event> toPublish) {
        registrations.remove(registration);
        instances.remove(registration.provider());
        if (registration.economy()) {
            DispatchInvocationHandler.retire(Objects.requireNonNull(registration.handle()));
        }
        toPublish.add(unregisterEvent(registration.service(), registration.provider()));
    }

    private static <T> ProviderUnregisterEvent<T> unregisterEvent(Class<T> service, Object provider) {
        return new ProviderUnregisterEvent<>(service, service.cast(provider));
    }

    // --- Deferred consumption ---

    @Override
    public <T> void whenProviderAvailable(@NotNull Class<T> service, @NotNull Consumer<T> consumer) {
        T active;
        synchronized (lock) {
            active = resolveActive(service);
            if (active == null) {
                pending.computeIfAbsent(service, k -> new ArrayList<>()).add(consumer);
                return;
            }
        }
        consumer.accept(active);
    }

    // --- Caller identity & interceptors ---

    @Override
    public @NotNull CallerToken registerCaller(@NotNull Plugin plugin) {
        synchronized (lock) {
            return callers.computeIfAbsent(plugin, p -> CallerToken.create(p, p.getName()));
        }
    }

    @Override
    public void registerInterceptor(@NotNull EconomyTransactionInterceptor interceptor, @NotNull Plugin plugin, @NotNull ServicePriority priority) {
        interceptors.register(interceptor, plugin, priority);
    }

    @Override
    public void unregisterInterceptor(@NotNull EconomyTransactionInterceptor interceptor) {
        interceptors.unregister(interceptor);
    }

    /**
     * Force economy resolution to prefer the provider with this id, compared
     * ignoring case, regardless of priority. {@code null} restores automatic
     * (priority-based) selection.
     *
     * @param name the provider id to prefer, or {@code null}
     */
    public void setEconomyProviderOverride(@Nullable String name) {
        synchronized (lock) {
            this.economyProviderOverride = name;
        }
    }

    // --- Internals ---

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
        if (!apiVersionSatisfied(required, runtime)) {
            throw new IllegalArgumentException(
                    "Economy provider '" + economy.getName() + "' requires Conduit API " + required
                            + " but this runtime provides " + runtime
                            + "; refusing to register an incompatible provider.");
        }
    }

    /**
     * @param required the provider's required version, {@code major.minor} with
     *                 an optional patch component that is ignored
     * @param runtime  the runtime's version, {@code major.minor}
     * @return {@code true} if {@code required} is not newer than {@code runtime}
     *         by major and minor
     */
    static boolean apiVersionSatisfied(String required, String runtime) {
        int[] req = parseMajorMinor(required);
        int[] cur = parseMajorMinor(runtime);
        if (req[0] != cur[0]) {
            return req[0] < cur[0];
        }
        return req[1] <= cur[1];
    }

    private static int[] parseMajorMinor(String version) {
        String[] parts = version.trim().split("\\.");
        try {
            int major = parts.length > 0 && !parts[0].isEmpty() ? Integer.parseInt(parts[0]) : 0;
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return new int[]{major, minor};
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Unparseable API version: " + version, e);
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

    private Map<Class<?>, Object> snapshotActives() {
        Map<Class<?>, Object> snapshot = new LinkedHashMap<>();
        for (Class<?> base : trackedBases) {
            Registration active = activeRegistration(base);
            snapshot.put(base, active == null ? null : active.provider());
        }
        return snapshot;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void collectActiveChanges(Map<Class<?>, Object> before, Map<Class<?>, Object> after, List<Event> out) {
        for (Class<?> base : trackedBases) {
            Object old = before.get(base);
            Object now = after.get(base);
            if (now != null && now != old) {
                out.add(new ActiveProviderChangeEvent(base, old, now));
            }
        }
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

    private void dispatch(List<Event> toPublish, List<DeferredConsumer> deferred) {
        for (Event event : toPublish) {
            try {
                events.publish(event);
            } catch (VirtualMachineError error) {
                throw error;
            } catch (Throwable failure) {
                logger.log(Level.WARNING, "Publishing " + event.getEventName() + " failed", failure);
            }
        }
        for (DeferredConsumer pendingConsumer : deferred) {
            try {
                pendingConsumer.consumer().accept(pendingConsumer.provider());
            } catch (VirtualMachineError error) {
                throw error;
            } catch (Throwable failure) {
                logger.log(Level.WARNING, "A whenProviderAvailable consumer for "
                        + pendingConsumer.service().getName() + " threw", failure);
            }
        }
    }

    /**
     * Collect the non-JDK service interfaces/classes in {@code service}'s type
     * hierarchy (including {@code service} itself). These are the base keys
     * tracked for active-provider change events; JDK marker interfaces
     * ({@code java.*} / {@code javax.*}) are excluded to avoid spurious events.
     */
    private static Set<Class<?>> conduitBases(Class<?> service) {
        Set<Class<?>> bases = new LinkedHashSet<>();
        collectTrackableTypes(service, bases);
        return bases;
    }

    private static void collectTrackableTypes(@Nullable Class<?> type, Set<Class<?>> out) {
        if (type == null || type == Object.class) {
            return;
        }
        String name = type.getName();
        if (!name.startsWith("java.") && !name.startsWith("javax.")) {
            out.add(type);
        }
        for (Class<?> iface : type.getInterfaces()) {
            collectTrackableTypes(iface, out);
        }
        collectTrackableTypes(type.getSuperclass(), out);
    }
}
