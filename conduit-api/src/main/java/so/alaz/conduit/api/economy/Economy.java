package so.alaz.conduit.api.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.capability.Capable;
import so.alaz.conduit.api.capability.RequiresCapability;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * The canonical, async-only economy surface.
 *
 * <p>{@link CompletableFuture} is the only return type for operations that touch
 * persistent storage; there are no synchronous overloads and no {@code double}
 * anywhere in this interface.
 *
 * <h3>Amount semantics (normative)</h3>
 * All {@code amount} parameters on {@link #deposit}, {@link #withdraw}, and
 * {@link #transfer} are <strong>magnitudes</strong>: the sign is implied by the
 * method name. {@link #set(UUID, BigDecimal)} additionally permits zero (a
 * legitimate balance state) but rejects negatives.
 *
 * <p>On a Conduit handle, a {@code null}, negative, or zero amount (a negative
 * one for {@code set}) and a transfer from an account to itself are programming
 * errors: they throw {@link IllegalArgumentException} synchronously at the call
 * boundary, before any other check, and the returned future does not carry
 * them. An amount above Conduit's per-operation ceiling of {@code 1e15}, or an
 * amount whose scale exceeds {@link Currency#decimalPlaces()} of the
 * provider's currency once its trailing zeros are removed, also throws
 * {@link IllegalArgumentException} synchronously, but only when the checks
 * before it pass. A retired handle answers {@code Rejected(provider_retired)}, a
 * request with an operation id to a provider that is not a
 * {@link TransactionalEconomy} answers {@code Unsupported("idempotency")}, and a
 * currency the provider does not know answers {@code CurrencyNotSupported} or
 * {@code Unsupported("currency")}; each of these answers comes without the
 * exception.
 *
 * <p>Amounts are never rounded. Removing trailing zeros is the only
 * normalisation: {@code 1.000} on a two-decimal currency is accepted and reaches
 * the provider as {@code 1.00}, and {@code 5.0} on a zero-decimal currency
 * reaches it as {@code 5}.
 */
@ApiStatus.AvailableSince("1.0.0")
public interface Economy extends Capable {

    /**
     * The stable provider id. It is constant for the life of the provider and is
     * compared ignoring case; the registry refuses a second provider with the
     * same id.
     *
     * @return the provider id
     */
    @NotNull String getName();

    /**
     * @return the currency used by all no-currency overloads on this interface
     */
    @NotNull Currency defaultCurrency();

    /**
     * The minimum Conduit contract version this provider requires, as
     * {@code major.minor}. The registry compares major and minor with
     * {@link so.alaz.conduit.api.Conduit#runtimeApiVersion()} and refuses a
     * provider that requires a newer contract. Providers that declare
     * {@code "1.0"} or {@code "1.0.0"} keep registering on a 1.1 runtime.
     *
     * <p>A provider compiled against contract 1.1 returns {@code "1.1"}. Because
     * a class that references a 1.1 type can fail to link on an older runtime
     * before registration is reached, the provider calls
     * {@link so.alaz.conduit.api.Conduit#runtimeApiVersion()} first in
     * {@code onEnable}, inside a handler that treats {@link LinkageError} as
     * "Conduit too old", and only then touches a 1.1 type.
     *
     * @return the minimum Conduit contract version this provider requires
     */
    default @NotNull String requiredApiVersion() {
        return "1.0";
    }

    // --- Account Management ---

    /**
     * Whether the provider holds a record for the account. A deleted account
     * that the provider keeps as a tombstone is not a record and answers
     * {@code false}.
     *
     * <p>A provider may create a record on a first credit (a deposit or the
     * credit leg of a transfer) if it documents that; otherwise a credit to an
     * account with no record answers {@link EconomyResult.AccountNotFound}. A
     * debit or the debit leg of a transfer from an account with no record
     * always answers {@code AccountNotFound}. On a provider that creates on a
     * first credit, a set on an account with no record creates it the same way
     * and never answers {@code AccountNotFound}. A record created by a first
     * credit or a first set receives the provider's opening balance first.
     *
     * @param uuid the account UUID
     * @return a future resolving {@code true} if the provider holds a record
     *         for the account; it completes exceptionally when the read fails
     */
    @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid);

    /**
     * Create the record of an account. A {@link EconomyResult.Success} reports
     * that this call created the record; the dispatch layer publishes the
     * account event {@code CREATED} for it and for nothing else. An existing
     * record answers {@link EconomyResult.Rejected} with a provider code, never
     * {@code Success}. A provider that cannot create accounts answers
     * {@link EconomyResult.Unsupported}. Re-creating a deleted account never
     * grants the opening balance a second time.
     *
     * <p>These rules bind a provider whose {@link #requiredApiVersion()} is
     * {@code 1.1} or later. Contract 1.0 let a provider answer {@code Success}
     * for a record that already existed, so the dispatch layer publishes no
     * {@code CREATED} event for a provider that declares {@code 1.0}.
     *
     * <p>A lifecycle {@code Success} (from this method, {@link #deleteAccount}
     * or {@link #renameAccount}) has one shape: {@code account} is the UUID,
     * {@code currency} is {@link #defaultCurrency()}, {@code newBalance} is the
     * account's balance in that currency at completion (zero when it has
     * none), {@code transaction} is null, {@code entries} is empty,
     * {@code replayed} is false, and {@code operationId} may be null.
     *
     * @param uuid the account UUID to create
     * @return a future resolving the creation result
     */
    @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid);

    /**
     * Delete the record of an account. It succeeds only when every balance of
     * the account is zero; otherwise it answers {@link EconomyResult.Rejected}
     * with a provider code. A provider with a non-zero opening balance keeps a
     * tombstone, so that re-creation never grants the opening balance twice. A
     * provider that cannot delete accounts answers
     * {@link EconomyResult.Unsupported}.
     *
     * @param uuid the account UUID to delete
     * @return a future resolving the deletion result
     */
    @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid);

    /**
     * Change the display name of an existing record. It creates nothing: an
     * account with no record answers {@link EconomyResult.AccountNotFound}. A
     * provider that keeps no display name answers
     * {@link EconomyResult.Unsupported}, never a {@code Success} for a no-op.
     *
     * @param uuid    the account UUID to rename
     * @param newName the new display name
     * @return a future resolving the rename result
     */
    @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName);

    /**
     * The relationship queries have no decline: each answers the set the
     * provider's data supports, possibly empty, and a tombstone is in none of
     * them. An exceptional completion means the read failed.
     *
     * @param uuid the owner UUID
     * @return a future resolving the accounts this UUID owns
     */
    @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid);

    /**
     * Answers as {@link #accountsWithOwnerOf(UUID)} does.
     *
     * @param uuid the member UUID
     * @return a future resolving the accounts this UUID is a member of
     */
    @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid);

    /**
     * Answers as {@link #accountsWithOwnerOf(UUID)} does.
     *
     * @param uuid the UUID to query
     * @return a future resolving accounts this UUID has any access level to
     */
    @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid);

    // --- Balance Queries ---

    /**
     * An account with no record reads zero, never the provider's opening
     * balance. A failed read completes the future exceptionally.
     *
     * @param uuid the account UUID
     * @return a future resolving the account's balance in the default currency
     */
    @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid);

    /**
     * Fetch several balances at once in the default currency.
     *
     * <p>The default implementation fans out to {@link #getBalance(UUID)};
     * providers backed by a database should override this with a single bulk
     * query to avoid N+1 round-trips (leaderboards, GUIs). The returned map
     * preserves the iteration order of {@code uuids} and never contains
     * {@code null} values.
     *
     * @param uuids the account UUIDs to query
     * @return a future resolving a map of UUID to balance
     */
    default @NotNull CompletableFuture<Map<UUID, Balance>> getBalances(@NotNull Collection<UUID> uuids) {
        Map<UUID, CompletableFuture<Balance>> futures = new LinkedHashMap<>();
        for (UUID uuid : uuids) {
            futures.computeIfAbsent(uuid, this::getBalance);
        }
        return CompletableFuture.allOf(futures.values().toArray(CompletableFuture[]::new))
                .thenApply(ignored -> {
                    Map<UUID, Balance> out = new LinkedHashMap<>();
                    futures.forEach((uuid, future) -> out.put(uuid, future.join()));
                    return out;
                });
    }

    // --- Pre-flight Checks ---

    /**
     * @param uuid   the account UUID
     * @param amount the positive magnitude to test
     * @return a future resolving whether a deposit would be permitted
     */
    @RequiresCapability(Capability.ECONOMY_PREFLIGHT)
    @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount);

    /**
     * @param uuid   the account UUID
     * @param amount the positive magnitude to test
     * @return a future resolving whether a withdrawal would be permitted
     */
    @RequiresCapability(Capability.ECONOMY_PREFLIGHT)
    @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount);

    // --- Mutations ---

    /**
     * @param uuid   the account to credit
     * @param amount the positive magnitude to deposit
     * @return a future resolving the result
     */
    @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount);

    /**
     * @param uuid   the account to credit
     * @param amount the positive magnitude to deposit
     * @param reason a human-readable reason
     * @return a future resolving the result
     */
    @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason);

    /**
     * @param uuid   the account to debit
     * @param amount the positive magnitude to withdraw
     * @return a future resolving the result
     */
    @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount);

    /**
     * @param uuid   the account to debit
     * @param amount the positive magnitude to withdraw
     * @param reason a human-readable reason
     * @return a future resolving the result
     */
    @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason);

    /**
     * Overwrite an account's balance.
     *
     * @param uuid   the account to set
     * @param amount the non-negative absolute balance (zero permitted)
     * @return a future resolving the result
     */
    @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount);

    // --- Transfer ---

    /**
     * <p>{@code from} and {@code to} must be different accounts: a transfer from an
     * account to itself throws {@link IllegalArgumentException} or resolves to a
     * non-success result, and never changes a balance.
     *
     * <p>Only a provider that declares
     * {@link Capability#ECONOMY_ATOMIC_TRANSFER} promises that the source is not
     * debited when the transfer fails. Without that flag the transfer may be
     * compensated (debit, credit, undo on failure), and a compensation whose own
     * outcome is unknown resolves to
     * {@link EconomyResult.Indeterminate}.
     *
     * @param from   the source account
     * @param to     the destination account
     * @param amount the positive magnitude to transfer
     * @return a future resolving the result
     */
    @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount);

    /**
     * <p>{@code from} and {@code to} must be different accounts: a transfer from an
     * account to itself throws {@link IllegalArgumentException} or resolves to a
     * non-success result, and never changes a balance.
     *
     * @param from   the source account
     * @param to     the destination account
     * @param amount the positive magnitude to transfer
     * @param reason a human-readable reason
     * @return a future resolving the result
     * @see #transfer(UUID, UUID, BigDecimal)
     */
    @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull String reason);

    // --- Single entry point ---

    /**
     * Perform one money mutation. Every money mutation can be expressed as one
     * {@link MutationRequest}, and this is the single entry point for it.
     *
     * <p>A native provider extends
     * {@link so.alaz.conduit.api.economy.support.AbstractEconomyProvider} and
     * implements this method. The default implementation serves a provider that
     * implements the legacy mutation methods instead, and routes the request to
     * the legacy method that can carry it:
     * <ul>
     *   <li>a request with an {@code operationId} completes with
     *       {@code Unsupported("idempotency")} without calling the provider. The
     *       default never calls the {@code *Idempotent} methods of
     *       {@link TransactionalEconomy}, so a {@code TransactionalEconomy} that
     *       serves keyed requests implements this method itself;</li>
     *   <li>a request in the default currency, compared by {@link Currency#id()}
     *       with {@link #defaultCurrency()}, calls {@link #deposit},
     *       {@link #withdraw} or {@link #transfer}, the overload with a
     *       {@code reason} parameter when the request has a reason, or
     *       {@link #set(UUID, BigDecimal)};</li>
     *   <li>a request in another currency on a {@link MultiCurrencyEconomy}
     *       calls the currency overload of {@code deposit}, {@code withdraw} or
     *       {@code transfer}. No legacy method sets a balance in another
     *       currency, so a {@code SET} in another currency completes with
     *       {@code Unsupported("set in a non-default currency")}, which is not one
     *       of the fixed feature strings;</li>
     *   <li>a request in another currency on any other provider completes with
     *       {@code Unsupported("currency")}.</li>
     * </ul>
     *
     * <p>{@code actor}, {@code reason}, {@code metadata} and {@code caller} never
     * change the route and never cause {@code Unsupported}. The legacy methods
     * have no {@code metadata} parameter, so the default drops the metadata, and
     * it drops the reason on {@code set} and on the currency overloads, which
     * have no {@code reason} parameter. It never drops the actor: before the
     * returned future completes, it copies {@code request.actor()} onto every
     * entry of a returned {@link EconomyResult.Success} whose actor is null, the
     * primary {@code transaction} included. The copy supplies no id, amount or
     * balance and never replaces an actor that the provider set.
     *
     * @param request the mutation to perform
     * @return a future resolving the result
     */
    @ApiStatus.AvailableSince("1.1.0")
    default @NotNull CompletableFuture<EconomyResult> execute(@NotNull MutationRequest request) {
        Objects.requireNonNull(request, "request");
        return stampActor(routeToLegacyMethod(request), request.actor());
    }

    private CompletableFuture<EconomyResult> routeToLegacyMethod(MutationRequest request) {
        if (request.operationId() != null) {
            return unsupported("idempotency");
        }
        UUID account = request.account();
        UUID counterparty = request.counterparty();
        BigDecimal amount = request.amount();
        String reason = request.reason();
        if (request.currency().id().equals(defaultCurrency().id())) {
            return switch (request.kind()) {
                case DEPOSIT -> reason == null ? deposit(account, amount) : deposit(account, amount, reason);
                case WITHDRAW -> reason == null ? withdraw(account, amount) : withdraw(account, amount, reason);
                case SET -> set(account, amount);
                case TRANSFER -> reason == null
                        ? transfer(account, counterparty, amount)
                        : transfer(account, counterparty, amount, reason);
            };
        }
        if (!(this instanceof MultiCurrencyEconomy multi)) {
            return unsupported("currency");
        }
        Currency currency = request.currency();
        return switch (request.kind()) {
            case DEPOSIT -> multi.deposit(account, amount, currency);
            case WITHDRAW -> multi.withdraw(account, amount, currency);
            case TRANSFER -> multi.transfer(account, counterparty, amount, currency);
            case SET -> unsupported("set in a non-default currency");
        };
    }

    private static CompletableFuture<EconomyResult> unsupported(String feature) {
        return CompletableFuture.completedFuture(new EconomyResult.Unsupported(feature));
    }

    private static CompletableFuture<EconomyResult> stampActor(CompletableFuture<EconomyResult> future, UUID actor) {
        if (actor == null || future == null) {
            return future;
        }
        return future.thenApply(result ->
                result instanceof EconomyResult.Success success ? withActor(success, actor) : result);
    }

    private static EconomyResult.Success withActor(EconomyResult.Success success, UUID actor) {
        List<Transaction> entries = success.entries();
        if (entries.stream().allMatch(entry -> entry.actor() != null)) {
            return success;
        }
        List<Transaction> stamped = new ArrayList<>(entries.size());
        for (Transaction entry : entries) {
            stamped.add(entry.actor() != null ? entry : new Transaction(
                    entry.id(), entry.type(), actor, entry.target(), entry.currency(), entry.amount(),
                    entry.balanceBefore(), entry.balanceAfter(), entry.reason(), entry.metadata(),
                    entry.timestamp()));
        }
        return new EconomyResult.Success(success.account(), success.currency(), success.newBalance(),
                stamped.get(0), stamped, success.operationId(), success.replayed());
    }

    // --- Format & Builder ---

    /**
     * @param amount the amount to format
     * @return the amount formatted in the default currency
     */
    default @NotNull String format(@NotNull BigDecimal amount) {
        return defaultCurrency().format(amount);
    }

    /**
     * @return a fresh fluent transaction builder bound to this economy
     */
    default @NotNull TransactionBuilder transaction() {
        return TransactionBuilder.forEconomy(this);
    }
}
