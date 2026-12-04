package so.alaz.conduit.core.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.result.EconomyResult;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * Converts every way a provider can fail to answer into an outcome.
 *
 * <p>For a mutation, a synchronous throw, an exceptional completion, a null
 * future and a null result each become
 * {@link EconomyResult.Indeterminate}, carrying the given operation id. An
 * {@link IdempotencyMismatchException} found anywhere in the cause chain is the
 * one exception: the returned future completes exceptionally with it. For a
 * read, a synchronous throw and a null future become a failed future.
 *
 * <p>A {@link VirtualMachineError} thrown by the provider call is rethrown.
 */
@ApiStatus.Internal
public final class Outcomes {

    private Outcomes() {
    }

    /**
     * Call a provider mutation and normalise its outcome.
     *
     * @param call        the provider call, invoked once on the calling thread
     * @param operationId the operation id for an {@code Indeterminate} built
     *                    here: the request's key, or {@code null} for an
     *                    unkeyed request
     * @return a future that completes normally with a non-null result, or
     *         exceptionally with an {@link IdempotencyMismatchException}
     */
    public static @NotNull CompletableFuture<EconomyResult> normalise(
            @NotNull Supplier<CompletableFuture<EconomyResult>> call, @Nullable UUID operationId) {

        CompletableFuture<EconomyResult> future;
        try {
            future = call.get();
        } catch (VirtualMachineError error) {
            throw error;
        } catch (Throwable thrown) {
            return failure(thrown, operationId, "The provider threw before answering");
        }
        if (future == null) {
            return CompletableFuture.completedFuture(
                    new EconomyResult.Indeterminate(operationId, "The provider returned no future", null));
        }
        return future
                .thenApply(result -> result != null ? result
                        : new EconomyResult.Indeterminate(operationId, "The provider completed with no result", null))
                .exceptionallyCompose(thrown ->
                        failure(unwrap(thrown), operationId, "The provider's future completed exceptionally"));
    }

    /**
     * Call a provider read so that every failure reaches the caller through the
     * returned future.
     *
     * @param call the provider call, invoked once on the calling thread
     * @param <T>  the value type
     * @return the provider's future, or a failed future when the call threw or
     *         returned no future
     */
    public static <T> @NotNull CompletableFuture<T> read(@NotNull Supplier<CompletableFuture<T>> call) {
        CompletableFuture<T> future;
        try {
            future = call.get();
        } catch (VirtualMachineError error) {
            throw error;
        } catch (Throwable thrown) {
            return CompletableFuture.failedFuture(thrown);
        }
        if (future == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("The provider returned no future"));
        }
        return future;
    }

    private static CompletableFuture<EconomyResult> failure(Throwable thrown, @Nullable UUID operationId, String message) {
        IdempotencyMismatchException mismatch = mismatchIn(thrown);
        if (mismatch != null) {
            return CompletableFuture.failedFuture(mismatch);
        }
        String detail = thrown.getMessage() == null ? thrown.getClass().getName() : thrown.getMessage();
        return CompletableFuture.completedFuture(
                new EconomyResult.Indeterminate(operationId, message + ": " + detail, thrown));
    }

    private static @Nullable IdempotencyMismatchException mismatchIn(Throwable thrown) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = thrown; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof IdempotencyMismatchException mismatch) {
                return mismatch;
            }
        }
        return null;
    }

    private static Throwable unwrap(Throwable thrown) {
        Throwable current = thrown;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
