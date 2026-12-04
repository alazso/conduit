package so.alaz.conduit.api.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionFilter;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Economy providers that keep an append-only transaction history and serve
 * keyed mutations.
 *
 * <p>A keyed mutation is a {@link MutationRequest} with a non-null
 * {@link MutationRequest#operationId() operationId}, passed to
 * {@link #execute(MutationRequest)}. Only a provider that implements this
 * interface offers idempotency: Conduit answers a keyed request to any other
 * provider with {@link EconomyResult.Unsupported Unsupported("idempotency")}
 * without calling it. A provider that implements this interface implements
 * {@link #execute(MutationRequest)} itself; with the inherited default it
 * answers every keyed request with {@code Unsupported("idempotency")}.
 *
 * <h3>Idempotency contract (normative)</h3>
 * <ol>
 *   <li><b>Scope.</b> An {@code operationId} is unique per provider. One id
 *       denotes one logical operation and is reused only to retry that
 *       operation. The caller is an attribute of the stored operation, not part
 *       of the key. A provider that keeps internal namespaces stores every id
 *       that arrives through Conduit under one fixed namespace.</li>
 *   <li><b>Fingerprint.</b> Two submissions of one id have the same fingerprint
 *       when their kind, account, counterparty, currency id and amount are
 *       equal. Amounts are equal when {@link BigDecimal#compareTo} is zero after
 *       their trailing zeros are removed. Reason, metadata, actor and caller are
 *       not part of the fingerprint.</li>
 *   <li><b>Conflict.</b> The same id with a different fingerprint has no
 *       effect: the returned future completes exceptionally with
 *       {@link IdempotencyMismatchException}, decided before any mutation, also
 *       when the submissions race.</li>
 *   <li><b>Replay.</b> The same id with the same fingerprint after a commit
 *       returns the stored {@link EconomyResult.Success} with
 *       {@link EconomyResult.Success#replayed() replayed} set to {@code true}.
 *       It executes nothing, appends nothing and consumes no limit, and Conduit
 *       publishes no event for it.</li>
 *   <li><b>What is stored.</b> Committed results only, in the same provider
 *       transaction as the balance change. A known no-effect outcome is not
 *       stored and does not consume the id: an id whose first submission was
 *       refused can commit on a later submission, and a later submission of
 *       that id with a different fingerprint is then not a mismatch.
 *       {@code ProviderError} and {@code Indeterminate} are never stored or
 *       replayed. Concurrent submissions of one id execute at most once; they
 *       observe the same result only when the first execution commits.</li>
 *   <li><b>Retention.</b> The stored result survives a restart. A provider
 *       does not discard an operation identity while a retry can still arrive,
 *       nor before the journal entry it belongs to. The provider documents its
 *       retention horizon; after that horizon a reused id may execute
 *       again.</li>
 *   <li><b>Results.</b> Every {@code Success} and {@code Indeterminate} that the
 *       provider returns for a mutation carries a non-null operation id: the
 *       request's when it has one, otherwise one the provider assigns. Every
 *       {@code Success} of a keyed request and every present result of
 *       {@link #findOperation} carries entries from which all five fingerprint
 *       components can be read: both entries of a transfer, the
 *       {@code ADMIN_SET} entry of a set, and the one entry of a deposit or
 *       withdrawal.</li>
 *   <li><b>Result access.</b> Holding the id is the only condition for reading
 *       a stored result. Another plugin that resubmits the same fingerprint
 *       under the same id receives the stored result, and no money
 *       moves.</li>
 * </ol>
 *
 * <p>After an {@code Indeterminate}, resubmitting the same request with the
 * same id is safe and is the preferred recovery. {@link #findOperation} serves
 * a caller that must know the outcome without resubmitting. Conduit never
 * retries an indeterminate mutation.
 */
@ApiStatus.AvailableSince("1.0.0")
public interface TransactionalEconomy extends Economy {

    /**
     * @param uuid  the account UUID
     * @param limit the maximum number of transactions to return
     * @return a future resolving the most recent transactions, newest first
     */
    @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, int limit);

    /**
     * @param uuid   the account UUID
     * @param filter the filter criteria
     * @return a future resolving the matching transactions, newest first
     */
    @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, @NotNull TransactionFilter filter);

    /**
     * Look up a committed operation by its id. This is a read: Conduit runs no
     * interceptor for it, and it changes nothing.
     *
     * <p>The future completes with the stored {@link EconomyResult.Success},
     * marked {@link EconomyResult.Success#replayed() replayed} and carrying the
     * stored entries, when the operation committed; with empty when no
     * committed effect exists for the id at the time of the lookup, while work
     * that is still queued may commit later; and exceptionally when the lookup
     * could not be performed or cannot be conclusive. A failed lookup never
     * completes with empty.
     *
     * <p>Conduit calls this method when an interceptor vetoes a keyed request,
     * and answers the vetoed request from its result, as described on
     * {@link so.alaz.conduit.api.event.EconomyTransactionInterceptor}.
     *
     * @param operationId the operation id
     * @return a future resolving the stored success, or empty
     */
    @ApiStatus.AvailableSince("1.1.0")
    @NotNull CompletableFuture<Optional<EconomyResult.Success>> findOperation(@NotNull UUID operationId);

    /**
     * Builds a keyed {@link MutationRequest.Kind#DEPOSIT} request in the
     * {@link #defaultCurrency() default currency}, with the caller from
     * {@link CallerToken#current()}, no actor, no reason and no metadata, and
     * passes it to {@link #execute(MutationRequest)}.
     *
     * @param uuid        the account to credit
     * @param amount      the positive magnitude to deposit
     * @param operationId the idempotency key
     * @return a future resolving the result
     */
    default @NotNull CompletableFuture<EconomyResult> depositIdempotent(
            @NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.DEPOSIT, uuid, null, amount, operationId));
    }

    /**
     * Builds a keyed {@link MutationRequest.Kind#WITHDRAW} request in the
     * {@link #defaultCurrency() default currency}, with the caller from
     * {@link CallerToken#current()}, no actor, no reason and no metadata, and
     * passes it to {@link #execute(MutationRequest)}.
     *
     * @param uuid        the account to debit
     * @param amount      the positive magnitude to withdraw
     * @param operationId the idempotency key
     * @return a future resolving the result
     */
    default @NotNull CompletableFuture<EconomyResult> withdrawIdempotent(
            @NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.WITHDRAW, uuid, null, amount, operationId));
    }

    /**
     * Builds a keyed {@link MutationRequest.Kind#TRANSFER} request in the
     * {@link #defaultCurrency() default currency}, with the caller from
     * {@link CallerToken#current()}, no actor, no reason and no metadata, and
     * passes it to {@link #execute(MutationRequest)}.
     *
     * <p>{@code from} and {@code to} must be different accounts: a transfer from an
     * account to itself throws {@link IllegalArgumentException} and never changes
     * a balance.
     *
     * @param from        the source account
     * @param to          the destination account
     * @param amount      the positive magnitude to transfer
     * @param operationId the idempotency key
     * @return a future resolving the result
     */
    default @NotNull CompletableFuture<EconomyResult> transferIdempotent(
            @NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.TRANSFER, from, to, amount, operationId));
    }

    private MutationRequest keyed(MutationRequest.Kind kind, UUID account, @Nullable UUID counterparty,
                                  BigDecimal amount, UUID operationId) {
        return new MutationRequest(kind, account, counterparty, amount, defaultCurrency(),
                Objects.requireNonNull(operationId, "operationId"), null, null, Map.of(), CallerToken.current());
    }
}
