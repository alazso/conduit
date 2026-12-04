package so.alaz.conduit.api.registry;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The central service registry for Conduit providers.
 *
 * <h3>Economy providers (normative)</h3>
 * <ol>
 *   <li><b>One registration per backend.</b> An {@link Economy} provider is
 *       registered once, with {@link #register(Economy, Plugin, ServicePriority)}.
 *       The extension interfaces it offers ({@code MultiCurrencyEconomy},
 *       {@code TransactionalEconomy}, {@code BankingEconomy},
 *       {@code LeaderboardEconomy}) are derived from the instance, not from a
 *       registered type.</li>
 *   <li><b>Stable id.</b> {@link Economy#getName()} is the provider id. Ids are
 *       compared ignoring case. A second provider whose id equals a registered
 *       one, and a second registration of the same instance, are refused with
 *       {@link IllegalStateException}.</li>
 *   <li><b>Selection.</b> Exactly one backend is active: the configured
 *       provider override if it matches a registered id, otherwise the highest
 *       {@link ServicePriority}, otherwise the earliest registration.</li>
 *   <li><b>Same-backend discovery.</b> {@link #getProvider(Class)} and
 *       {@link #requireProvider(Class)}, for {@link Economy} or an extension
 *       interface {@code X}, return the handle of the active backend only if
 *       that backend implements {@code X}; they never return another backend.
 *       {@link #getProviders(Class)} returns every registered backend that
 *       implements {@code X}, in priority order.</li>
 *   <li><b>Handles.</b> Every economy reference the registry returns is a
 *       handle: it runs the dispatch layer and declares {@link Economy} plus the
 *       extension interfaces its backend implements, and no other type. One
 *       handle is created per registration and stays bound to that backend for
 *       its lifetime; the registry never re-routes it.
 *       {@link #getProvider(String)} resolves the handle as soon as
 *       {@code register} returns, on any thread.</li>
 *   <li><b>Retirement.</b> After {@link #unregister(Economy)} returns, and after
 *       the registrant plugin is disabled, the provider's handle is retired: a
 *       mutation or account lifecycle call on it completes with
 *       {@code Rejected(provider_retired)} without calling the provider, and a
 *       read completes exceptionally with
 *       {@link so.alaz.conduit.api.exception.ProviderNotFoundException}. A call
 *       already handed to the provider completes with the provider's own
 *       outcome. A retired handle never switches to another backend.</li>
 *   <li><b>Change notification.</b> An
 *       {@link so.alaz.conduit.api.event.ActiveProviderChangeEvent} fires once
 *       per change of the active backend, for {@code Economy.class} only, with
 *       handles as payload, and also when the last provider leaves.</li>
 *   <li><b>Purge.</b> When a plugin is disabled, Conduit removes its providers,
 *       its interceptors and its caller token. A
 *       {@link #whenProviderAvailable} consumer has no owner and is not
 *       removed; it leaves the registry when it has run.</li>
 * </ol>
 *
 * <h3>Other service types</h3>
 * A provider of any other type is registered under a service type with
 * {@link #register(Class, Object, Plugin, ServicePriority)}.
 * {@link #getProvider(Class)} returns the highest-priority registration whose
 * registered type is assignable to the queried type, the earlier registration
 * within equal priority. An instance cannot be registered twice.
 */
@ApiStatus.AvailableSince("1.0.0")
public interface ProviderRegistry {

    // --- Lookup ---

    /**
     * @param service the queried service type
     * @param <T>     the service type
     * @return for {@link Economy} or an extension interface, the handle of the
     *         active backend if it implements {@code service}; for any other
     *         type, the highest-priority provider assignable to {@code service};
     *         otherwise empty
     */
    <T> @NotNull Optional<T> getProvider(@NotNull Class<T> service);

    /**
     * @param service the queried service type
     * @param <T>     the service type
     * @return the provider {@link #getProvider(Class)} returns
     * @throws so.alaz.conduit.api.exception.ProviderNotFoundException if
     *         {@link #getProvider(Class)} is empty
     */
    <T> @NotNull T requireProvider(@NotNull Class<T> service);

    /**
     * @param service the queried service type
     * @param <T>     the service type
     * @return for {@link Economy} or an extension interface, the handle of every
     *         registered backend that implements {@code service}; for any other
     *         type, every provider assignable to {@code service}; in priority
     *         order (highest first, the earlier registration within equal
     *         priority)
     */
    <T> @NotNull List<T> getProviders(@NotNull Class<T> service);

    /**
     * Resolve an economy provider by its id.
     *
     * @param providerId the provider id, compared ignoring case
     * @return the handle of the registered economy provider whose
     *         {@link Economy#getName()} equals {@code providerId}, whether or not
     *         it is active, or empty
     */
    @ApiStatus.AvailableSince("1.1.0")
    @NotNull Optional<Economy> getProvider(@NotNull String providerId);

    /**
     * @param service the queried service type
     * @param <T>     the service type
     * @return a snapshot of the registry state for {@code service}
     */
    <T> @NotNull ProviderInfo<T> getProviderInfo(@NotNull Class<T> service);

    // --- Registration ---

    /**
     * Register an economy provider. Its id is {@link Economy#getName()}, and the
     * extension interfaces it offers are those the instance implements.
     *
     * @param provider the provider instance
     * @param plugin   the registering plugin
     * @param priority the service priority
     * @throws IllegalStateException    if the instance, or a provider with the
     *                                  same id ignoring case, is already registered
     * @throws IllegalArgumentException if the provider requires a newer contract
     *                                  version than the running Conduit
     */
    @ApiStatus.AvailableSince("1.1.0")
    void register(@NotNull Economy provider, @NotNull Plugin plugin, @NotNull ServicePriority priority);

    /**
     * Unregister an economy provider and retire its handle. Does nothing if the
     * instance is not registered.
     *
     * @param provider the provider instance
     */
    @ApiStatus.AvailableSince("1.1.0")
    void unregister(@NotNull Economy provider);

    /**
     * Register a provider under a service type.
     *
     * <p>An {@link Economy} provider is registered exactly as by
     * {@link #register(Economy, Plugin, ServicePriority)}; {@code service} is
     * only checked with {@link Class#isInstance(Object)}. Any other provider is
     * registered under {@code service}.
     *
     * @param service  the service type
     * @param provider the provider instance
     * @param plugin   the registering plugin
     * @param priority the service priority
     * @param <T>      the service type
     * @throws IllegalArgumentException if {@code provider} is not an instance of
     *                                  {@code service}
     * @throws IllegalStateException    if the instance, or an economy provider
     *                                  with the same id ignoring case, is already
     *                                  registered
     * @deprecated for {@link Economy} providers; use
     *             {@link #register(Economy, Plugin, ServicePriority)}
     */
    @Deprecated(since = "0.4.0")
    <T> void register(@NotNull Class<T> service, @NotNull T provider, @NotNull Plugin plugin, @NotNull ServicePriority priority);

    /**
     * Unregister a provider. An {@link Economy} provider is unregistered
     * exactly as by {@link #unregister(Economy)}; any other provider is removed
     * from {@code service}.
     *
     * @param service  the service type it was registered under
     * @param provider the provider instance
     * @param <T>      the service type
     * @deprecated for {@link Economy} providers; use {@link #unregister(Economy)}
     */
    @Deprecated(since = "0.4.0")
    <T> void unregister(@NotNull Class<T> service, @NotNull T provider);

    // --- Deferred consumption ---

    /**
     * Run {@code consumer} immediately if {@link #getProvider(Class)} is present
     * for {@code service}, otherwise once it becomes present (single-shot,
     * order-insensitive; removes the onEnable race).
     *
     * @param service  the service type of interest
     * @param consumer the consumer of the provider
     * @param <T>      the service type
     */
    <T> void whenProviderAvailable(@NotNull Class<T> service, @NotNull Consumer<T> consumer);

    // --- Caller identity &amp; interceptors ---

    /**
     * Register a plugin as a caller. Idempotent; call once in {@code onEnable()}.
     *
     * @param plugin the calling plugin
     * @return a caller token tied to the plugin's identity
     */
    @NotNull CallerToken registerCaller(@NotNull Plugin plugin);

    /**
     * Register a synchronous pre-authorisation interceptor for economy operations.
     *
     * @param interceptor the interceptor
     * @param plugin      the registering plugin
     * @param priority    the interceptor priority (highest runs first)
     */
    void registerInterceptor(@NotNull EconomyTransactionInterceptor interceptor, @NotNull Plugin plugin, @NotNull ServicePriority priority);

    /**
     * Remove a registered interceptor.
     *
     * @param interceptor the interceptor to remove
     */
    void unregisterInterceptor(@NotNull EconomyTransactionInterceptor interceptor);
}
