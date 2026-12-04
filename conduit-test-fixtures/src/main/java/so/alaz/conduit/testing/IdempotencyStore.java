package so.alaz.conduit.testing;

import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.result.EconomyResult;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * In-memory deduplication of keyed operations for test providers such as
 * {@link MockEconomy}.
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
 */
public final class IdempotencyStore {

    private record Entry(Object fingerprint, CompletableFuture<EconomyResult> outcome) {
    }

    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();

    /**
     * Run {@code operation} unless a success is already recorded, or an
     * operation is running, for this {@code operationId}. The key is the id
     * alone, so the fingerprint includes every account the operation names.
     *
     * @param operationId the idempotency key
     * @param fingerprint the operation's intrinsic-parameter fingerprint
     * @param operation   the operation to run when the key is free
     * @return the operation's result for the caller that ran it, or the
     *         recorded success marked replayed
     * @throws IdempotencyMismatchException if the key is reserved or recorded
     *                                      with a different fingerprint
     */
    public @NotNull EconomyResult execute(
            @NotNull UUID operationId, @NotNull Object fingerprint, @NotNull Supplier<EconomyResult> operation) {

        Objects.requireNonNull(fingerprint, "fingerprint");
        Objects.requireNonNull(operation, "operation");
        UUID key = Objects.requireNonNull(operationId, "operationId");
        while (true) {
            Entry reserved = new Entry(fingerprint, new CompletableFuture<>());
            Entry existing = entries.putIfAbsent(key, reserved);
            if (existing == null) {
                return run(key, reserved, operation);
            }
            if (!existing.fingerprint().equals(fingerprint)) {
                throw new IdempotencyMismatchException(operationId,
                        "parameters differ from the original submission");
            }
            EconomyResult recorded = awaitSuccess(existing);
            if (recorded != null) {
                return recorded;
            }
        }
    }

    private EconomyResult run(UUID key, Entry reserved, Supplier<EconomyResult> operation) {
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

    /**
     * The recorded success for {@code operationId}, marked
     * {@link EconomyResult.Success#replayed() replayed}. An operation that is
     * still running has no recorded success yet.
     *
     * @param operationId the idempotency key
     * @return the recorded success, or empty
     */
    public @NotNull Optional<EconomyResult.Success> find(@NotNull UUID operationId) {
        Entry entry = entries.get(Objects.requireNonNull(operationId, "operationId"));
        if (entry == null || !entry.outcome().isDone() || entry.outcome().isCompletedExceptionally()) {
            return Optional.empty();
        }
        return entry.outcome().join() instanceof EconomyResult.Success success
                ? Optional.of(replayed(success))
                : Optional.empty();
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
