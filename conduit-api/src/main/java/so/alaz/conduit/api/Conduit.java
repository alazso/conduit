package so.alaz.conduit.api;

import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.registry.ProviderRegistry;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Static entry point to the Conduit runtime.
 *
 * <p>The {@link ProviderRegistry} is installed by {@code conduit-core} during
 * plugin bootstrap. The registry is the sole owner of dispatch decoration: every
 * resolved {@link Economy} it returns is already wrapped with the dispatch layer
 * (synchronous amount validation, pre-auth interceptors, post-commit events), so
 * this facade simply forwards to it.
 */
public final class Conduit {

    /**
     * The {@code major.minor} contract version of the Conduit API. Providers
     * declare a minimum via {@link Economy#requiredApiVersion()}; the registry
     * compares major and minor and rejects a provider that requires a newer
     * contract than the running one.
     *
     * <p>This is a compile-time constant, so javac inlines it into code compiled
     * against it: in a provider it holds the version the provider was compiled
     * against, not the version of the running Conduit. Use
     * {@link #runtimeApiVersion()} for the running version.
     */
    public static final String API_VERSION = "1.1";

    private static volatile ProviderRegistry registry;

    private Conduit() {
    }

    /**
     * The {@code major.minor} contract version of the running Conduit. This is a
     * method, so the value comes from the Conduit runtime loaded in the JVM and
     * is never inlined into the caller.
     *
     * <p>A provider compiled against contract 1.1 calls this first in
     * {@code onEnable}, inside a handler that treats {@link LinkageError} as
     * "Conduit too old" (on a runtime older than 1.1 the method does not exist),
     * and touches a 1.1 type only after it returns.
     *
     * @return the running contract version, for example {@code "1.1"}
     */
    @ApiStatus.AvailableSince("1.1.0")
    public static @NotNull String runtimeApiVersion() {
        return API_VERSION;
    }

    /**
     * @return {@code true} if the Conduit runtime has been initialised (the
     *         plugin is enabled); {@code false} before enable or after disable
     */
    public static boolean isInitialized() {
        return registry != null;
    }

    /**
     * @return the active provider registry
     * @throws IllegalStateException if the Conduit runtime is not initialised
     */
    public static @NotNull ProviderRegistry getRegistry() {
        ProviderRegistry r = registry;
        if (r == null) {
            throw new IllegalStateException(
                    "Conduit runtime is not initialised. Is the Conduit plugin installed and enabled?");
        }
        return r;
    }

    /**
     * @return the active economy provider, wrapped with the dispatch layer
     * @throws so.alaz.conduit.api.exception.ProviderNotFoundException if none is registered
     * @throws IllegalStateException if the Conduit runtime is not initialised
     */
    public static @NotNull Economy getEconomy() {
        return getRegistry().requireProvider(Economy.class);
    }

    /**
     * @return the active economy provider wrapped with the dispatch layer, or empty
     * @throws IllegalStateException if the Conduit runtime is not initialised
     */
    public static @NotNull Optional<Economy> findEconomy() {
        return getRegistry().getProvider(Economy.class);
    }

    /**
     * Run {@code consumer} once with the provider for {@code service}, now if
     * one is present, otherwise when one becomes present (single-shot). The
     * handle it receives is never replaced; after its backend leaves it is
     * retired. Use {@link #subscribeProvider} to keep a current handle.
     *
     * <p>With a provider present, the consumer runs on the calling thread before
     * this method returns, and an exception it throws reaches the caller.
     * Otherwise it runs later, on the thread of the registry change that made a
     * provider present, and an exception it throws, other than a
     * {@link VirtualMachineError}, is logged at {@code WARNING} and does not
     * leave that call.
     *
     * @param service  the service type of interest
     * @param consumer the consumer of the provider
     * @param <T>      the service type
     * @throws IllegalStateException if the Conduit runtime is not initialised
     * @see ProviderRegistry#whenProviderAvailable(Class, Consumer)
     */
    public static <T> void whenProviderAvailable(@NotNull Class<T> service, @NotNull Consumer<T> consumer) {
        getRegistry().whenProviderAvailable(service, consumer);
    }

    /**
     * Keep {@code consumer} supplied with the current economy handle: it runs
     * now if a provider is present, and again after every change of the active
     * provider. The subscription is removed when {@code plugin} is disabled.
     *
     * @param service  {@link Economy} or one of its extension interfaces
     * @param plugin   the subscribing plugin
     * @param consumer the consumer of each handle
     * @param <T>      the service type
     * @throws IllegalStateException if the Conduit runtime is not initialised,
     *                               or {@code plugin} is not enabled
     * @see ProviderRegistry#subscribeProvider(Class, Plugin, Consumer)
     */
    @ApiStatus.AvailableSince("1.1.0")
    public static <T extends Economy> void subscribeProvider(@NotNull Class<T> service, @NotNull Plugin plugin,
                                                             @NotNull Consumer<T> consumer) {
        getRegistry().subscribeProvider(service, plugin, consumer);
    }

    // --- Convenience surface (experimental) ---------------------------------
    //
    // Opt-in one-liners for the common "mutate and react" path. Every method
    // here delegates to the active Economy and adds no behaviour of its own:
    // same async CompletableFuture, same BigDecimal, same synchronous amount
    // validation. Advanced consumers should keep using getEconomy() / the
    // registry directly. This whole surface is @ApiStatus.Experimental for the
    // 0.x line and may move before 1.0; the core Economy contract is stable.

    /**
     * Soft no-provider outcome for mutations: a <em>completed</em> future
     * carrying {@link EconomyResult.ProviderError}, so a beginner's
     * {@code thenAccept} always runs even when no economy plugin is installed.
     *
     * @return a completed future describing the missing provider
     */
    private static @NotNull CompletableFuture<EconomyResult> noProvider() {
        return CompletableFuture.completedFuture(new EconomyResult.ProviderError(
                "No economy provider is registered. Is an economy plugin installed?", null));
    }

    /**
     * Experimental sugar over {@link Economy#deposit(UUID, BigDecimal, String)};
     * delegates to the active provider and adds no behaviour.
     *
     * <p><strong>Attribution:</strong> this does not bind a {@link so.alaz.conduit.api.caller.CallerToken};
     * attribution flows from whatever the caller bound via
     * {@link so.alaz.conduit.api.caller.CallerToken#runWith}, else
     * {@link so.alaz.conduit.api.caller.CallerToken#ANONYMOUS}.
     *
     * <p><strong>No provider:</strong> returns a completed future carrying
     * {@link EconomyResult.ProviderError} (soft), so {@code thenAccept} still runs.
     *
     * <p><strong>Validation:</strong> exactly as on
     * {@link Economy#deposit(UUID, BigDecimal, String)}. A {@code null},
     * negative, or zero {@code amount} throws {@link IllegalArgumentException}
     * <em>synchronously</em> at this call, before the future exists, and is not
     * delivered via {@code exceptionally}. An amount above the ceiling or with
     * more decimal places than the provider's currency throws the same way,
     * unless the provider has left the registry since it was resolved, which
     * answers {@code Rejected(provider_retired)}; see the amount semantics of
     * {@link Economy}.
     *
     * @param account the account to credit
     * @param amount  the positive magnitude to deposit
     * @param reason  a human-readable audit reason
     * @return a future resolving the result; completed {@link EconomyResult.ProviderError} if none is registered
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> deposit(
            @NotNull UUID account, @NotNull BigDecimal amount, @NotNull String reason) {
        return findEconomy().map(e -> e.deposit(account, amount, reason)).orElseGet(Conduit::noProvider);
    }

    /**
     * Experimental sugar over {@link Economy#withdraw(UUID, BigDecimal, String)};
     * delegates to the active provider and adds no behaviour. See
     * {@link #deposit(UUID, BigDecimal, String)} for attribution, no-provider,
     * and validation semantics.
     *
     * @param account the account to debit
     * @param amount  the positive magnitude to withdraw
     * @param reason  a human-readable audit reason
     * @return a future resolving the result; completed {@link EconomyResult.ProviderError} if none is registered
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> withdraw(
            @NotNull UUID account, @NotNull BigDecimal amount, @NotNull String reason) {
        return findEconomy().map(e -> e.withdraw(account, amount, reason)).orElseGet(Conduit::noProvider);
    }

    /**
     * Experimental sugar over {@link Economy#transfer(UUID, UUID, BigDecimal, String)};
     * delegates to the active provider and adds no behaviour. See
     * {@link #deposit(UUID, BigDecimal, String)} for attribution, no-provider,
     * and validation semantics.
     *
     * @param from   the source account
     * @param to     the destination account
     * @param amount the positive magnitude to transfer
     * @param reason a human-readable audit reason
     * @return a future resolving the result; completed {@link EconomyResult.ProviderError} if none is registered
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> transfer(
            @NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull String reason) {
        return findEconomy().map(e -> e.transfer(from, to, amount, reason)).orElseGet(Conduit::noProvider);
    }

    /**
     * Experimental sugar over {@link Economy#getBalance(UUID)}; delegates to the
     * active provider and adds no behaviour.
     *
     * <p><strong>No provider:</strong> unlike the mutations, this returns an
     * <em>exceptionally</em> completed future carrying
     * {@link ProviderNotFoundException}, because {@link Balance} has no neutral
     * inhabitant. Handle it with {@code exceptionally}.
     *
     * @param account the account to query
     * @return a future resolving the balance; exceptionally completed with {@link ProviderNotFoundException} if none is registered
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<Balance> balance(@NotNull UUID account) {
        return findEconomy().map(e -> e.getBalance(account))
                .orElseGet(() -> CompletableFuture.failedFuture(new ProviderNotFoundException(Economy.class)));
    }

    // long-amount overloads: BigDecimal.valueOf(long) has scale 0 and never
    // trips scale validation. Each delegates to the canonical BigDecimal method.

    /**
     * {@code long}-amount overload of {@link #deposit(UUID, BigDecimal, String)}.
     *
     * @param account the account to credit
     * @param amount  the positive magnitude to deposit
     * @param reason  a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> deposit(
            @NotNull UUID account, long amount, @NotNull String reason) {
        return deposit(account, BigDecimal.valueOf(amount), reason);
    }

    /**
     * {@code long}-amount overload of {@link #withdraw(UUID, BigDecimal, String)}.
     *
     * @param account the account to debit
     * @param amount  the positive magnitude to withdraw
     * @param reason  a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> withdraw(
            @NotNull UUID account, long amount, @NotNull String reason) {
        return withdraw(account, BigDecimal.valueOf(amount), reason);
    }

    /**
     * {@code long}-amount overload of {@link #transfer(UUID, UUID, BigDecimal, String)}.
     *
     * @param from   the source account
     * @param to     the destination account
     * @param amount the positive magnitude to transfer
     * @param reason a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> transfer(
            @NotNull UUID from, @NotNull UUID to, long amount, @NotNull String reason) {
        return transfer(from, to, BigDecimal.valueOf(amount), reason);
    }

    // OfflinePlayer overloads: resolve to player.getUniqueId(). Kept homogeneous
    // (no mixed player/UUID signatures) to avoid ambiguous overload resolution.

    /**
     * {@link OfflinePlayer} overload of {@link #deposit(UUID, BigDecimal, String)}.
     *
     * @param player the account owner to credit
     * @param amount the positive magnitude to deposit
     * @param reason a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> deposit(
            @NotNull OfflinePlayer player, @NotNull BigDecimal amount, @NotNull String reason) {
        return deposit(player.getUniqueId(), amount, reason);
    }

    /**
     * {@link OfflinePlayer}, {@code long}-amount overload of {@link #deposit(UUID, BigDecimal, String)}.
     *
     * @param player the account owner to credit
     * @param amount the positive magnitude to deposit
     * @param reason a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> deposit(
            @NotNull OfflinePlayer player, long amount, @NotNull String reason) {
        return deposit(player.getUniqueId(), BigDecimal.valueOf(amount), reason);
    }

    /**
     * {@link OfflinePlayer} overload of {@link #withdraw(UUID, BigDecimal, String)}.
     *
     * @param player the account owner to debit
     * @param amount the positive magnitude to withdraw
     * @param reason a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> withdraw(
            @NotNull OfflinePlayer player, @NotNull BigDecimal amount, @NotNull String reason) {
        return withdraw(player.getUniqueId(), amount, reason);
    }

    /**
     * {@link OfflinePlayer}, {@code long}-amount overload of {@link #withdraw(UUID, BigDecimal, String)}.
     *
     * @param player the account owner to debit
     * @param amount the positive magnitude to withdraw
     * @param reason a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> withdraw(
            @NotNull OfflinePlayer player, long amount, @NotNull String reason) {
        return withdraw(player.getUniqueId(), BigDecimal.valueOf(amount), reason);
    }

    /**
     * {@link OfflinePlayer} overload of {@link #transfer(UUID, UUID, BigDecimal, String)}.
     *
     * @param from   the source account owner
     * @param to     the destination account owner
     * @param amount the positive magnitude to transfer
     * @param reason a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> transfer(
            @NotNull OfflinePlayer from, @NotNull OfflinePlayer to, @NotNull BigDecimal amount, @NotNull String reason) {
        return transfer(from.getUniqueId(), to.getUniqueId(), amount, reason);
    }

    /**
     * {@link OfflinePlayer}, {@code long}-amount overload of {@link #transfer(UUID, UUID, BigDecimal, String)}.
     *
     * @param from   the source account owner
     * @param to     the destination account owner
     * @param amount the positive magnitude to transfer
     * @param reason a human-readable audit reason
     * @return a future resolving the result
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<EconomyResult> transfer(
            @NotNull OfflinePlayer from, @NotNull OfflinePlayer to, long amount, @NotNull String reason) {
        return transfer(from.getUniqueId(), to.getUniqueId(), BigDecimal.valueOf(amount), reason);
    }

    /**
     * {@link OfflinePlayer} overload of {@link #balance(UUID)}.
     *
     * @param player the account owner to query
     * @return a future resolving the balance; exceptionally completed with {@link ProviderNotFoundException} if none is registered
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<Balance> balance(@NotNull OfflinePlayer player) {
        return balance(player.getUniqueId());
    }

    /**
     * Install the runtime registry. Called once by {@code conduit-core}.
     *
     * @param providerRegistry the registry implementation
     */
    @ApiStatus.Internal
    public static void init(@NotNull ProviderRegistry providerRegistry) {
        registry = providerRegistry;
    }

    /**
     * Tear down the runtime references. Called by {@code conduit-core} on disable
     * and usable by tests to reset global state.
     */
    @ApiStatus.Internal
    public static void shutdown() {
        registry = null;
    }
}
