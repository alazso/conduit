package so.alaz.conduit.api.economy.support;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.result.EconomyResult;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * In-memory deduplication of keyed operations, scoped per
 * {@code (account, operationId)} pair.
 *
 * <p>Contract 1.1 makes an operation id unique per provider, not per account.
 * This class keeps its 0.3.x per-account key; the replacement in
 * {@code conduit-test-fixtures} is keyed by the operation id alone.
 *
 * <p>A test helper only. It keeps every entry in memory without a bound, loses
 * them all when the instance is discarded, and records a result after the
 * operation has run instead of in the same storage transaction as the balance
 * change. A provider that serves keyed requests stores its operation results
 * durably, in the transaction that changes the balance, and does not use this
 * class.
 *
 * <p>{@link #execute} reserves the key before it runs the operation:
 * <ul>
 *   <li>the first caller for a key runs the operation and receives its result
 *       unchanged;</li>
 *   <li>a caller that finds the key reserved or recorded with a different
 *       fingerprint fails with {@link IdempotencyMismatchException} without
 *       running anything, also while the first operation is still running;</li>
 *   <li>a caller that finds the key reserved with the same fingerprint waits
 *       for the running operation. When it ended in a
 *       {@link EconomyResult.Success}, that caller and every later one receive
 *       the success with {@link EconomyResult.Success#replayed() replayed} set
 *       to {@code true}, and the operation is not run again;</li>
 *   <li>only a {@link EconomyResult.Success} is recorded. Any other result, or
 *       a throw from the operation, releases the key, and a waiting or later
 *       caller with that key runs its own operation.</li>
 * </ul>
 *
 * <p>Safe for concurrent callers.
 *
 * @deprecated moved to {@code so.alaz.conduit.testing.IdempotencyStore} in the
 *             {@code conduit-test-fixtures} artifact; this copy is removed in
 *             0.5.0
 */
@ApiStatus.AvailableSince("1.0.0")
@Deprecated(since = "0.4.0", forRemoval = true)
public final class IdempotencyStore {

    private record Key(UUID account, UUID operationId) {
    }

    private record Entry(Object fingerprint, CompletableFuture<EconomyResult> outcome) {
    }

    private final Map<Key, Entry> entries = new ConcurrentHashMap<>();

    /**
     * Run {@code operation} unless a success is already recorded, or an
     * operation is running, for this {@code (account, operationId)} pair.
     *
     * @param account     the primary account the operation targets
     * @param operationId the idempotency key
     * @param fingerprint the operation's intrinsic-parameter fingerprint
     * @param operation   the operation to run when the key is free
     * @return the operation's result for the caller that ran it, or the
     *         recorded success marked replayed
     * @throws IdempotencyMismatchException if the key is reserved or recorded
     *                                      with a different fingerprint
     */
    public @NotNull EconomyResult execute(
            @NotNull UUID account, @NotNull UUID operationId,
            @NotNull Object fingerprint, @NotNull Supplier<EconomyResult> operation) {

        Objects.requireNonNull(fingerprint, "fingerprint");
        Objects.requireNonNull(operation, "operation");
        Key key = new Key(Objects.requireNonNull(account, "account"),
                Objects.requireNonNull(operationId, "operationId"));
        while (true) {
            Entry reserved = new Entry(fingerprint, new CompletableFuture<>());
            Entry existing = entries.putIfAbsent(key, reserved);
            if (existing == null) {
                return run(key, reserved, operation);
            }
            if (!existing.fingerprint().equals(fingerprint)) {
                throw new IdempotencyMismatchException(operationId,
                        "parameters differ from the original submission for account " + account);
            }
            EconomyResult recorded = awaitSuccess(existing);
            if (recorded != null) {
                return recorded;
            }
        }
    }

    private EconomyResult run(Key key, Entry reserved, Supplier<EconomyResult> operation) {
        EconomyResult result;
        try {
            result = operation.get();
        } catch (Throwable thrown) {
            entries.remove(key, reserved);
            reserved.outcome().completeExceptionally(thrown);
            throw thrown;
        }
        if (!(result instanceof EconomyResult.Success)) {
            entries.remove(key, reserved);
        }
        reserved.outcome().complete(result);
        return result;
    }

    private static EconomyResult awaitSuccess(Entry existing) {
        EconomyResult result;
        try {
            result = existing.outcome().join();
        } catch (CompletionException | CancellationException released) {
            return null;
        }
        return result instanceof EconomyResult.Success success ? replayed(success) : null;
    }

    private static EconomyResult.Success replayed(EconomyResult.Success success) {
        return new EconomyResult.Success(success.account(), success.currency(), success.newBalance(),
                success.transaction(), success.entries(), success.operationId(), true);
    }

    /**
     * Build an order-sensitive fingerprint from the operation's intrinsic
     * parameters. {@code BigDecimal} arguments are compared with
     * {@link Object#equals}, so the caller removes their trailing zeros first
     * when {@code 1.00} and {@code 1.000} must match.
     *
     * @param parts the intrinsic parameters
     * @return a value suitable as a fingerprint
     */
    public static @NotNull Object fingerprint(@NotNull Object... parts) {
        return List.of(Arrays.stream(parts)
                .map(part -> Objects.requireNonNull(part, "fingerprint part"))
                .toArray());
    }

    /**
     * @return the number of recorded and running operations
     */
    public int size() {
        return entries.size();
    }
}
