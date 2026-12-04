package so.alaz.conduit.api.event;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.TransactionType;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Synchronous pre-authorisation hook for economy operations.
 *
 * <p>Runs before the provider is called, on the thread that submitted the
 * economy call (on Folia, the entity's region thread; on Paper, typically the
 * main thread). Implementations must be thread-safe and must not block. Return
 * {@code false} to abort; no {@link EconomyTransactionEvent} fires for an
 * aborted operation.
 *
 * <p>An interceptor that throws vetoes the operation exactly as a {@code false}
 * return does: Conduit logs the throwable with the plugin that registered the
 * interceptor, and the exception does not reach the consumer. A vetoed call
 * answers {@link so.alaz.conduit.api.result.EconomyResult.Rejected Rejected}
 * with code
 * {@link so.alaz.conduit.api.result.EconomyResult.Rejected#INTERCEPTOR_VETO
 * interceptor_veto}. Bank mutations are bound by the same rule. Interceptors
 * are cooperative policy, not a security boundary.
 *
 * <p>Interceptors run on every submission, including a resubmission of an
 * operation id that already committed. When they veto a request with an
 * operation id on a
 * {@link so.alaz.conduit.api.economy.TransactionalEconomy TransactionalEconomy},
 * Conduit looks the id up with
 * {@link so.alaz.conduit.api.economy.TransactionalEconomy#findOperation
 * findOperation} before it answers. A committed operation with the same kind,
 * account, counterparty, currency id and amount is answered with its stored
 * result as a replay; a committed operation that differs in any of them fails
 * the future with
 * {@link so.alaz.conduit.api.exception.IdempotencyMismatchException
 * IdempotencyMismatchException}; no committed operation answers
 * {@code Rejected(interceptor_veto)}; and a lookup that fails, or a stored
 * result whose parameters cannot be read, answers
 * {@link so.alaz.conduit.api.result.EconomyResult.Indeterminate Indeterminate}
 * carrying the operation id. A veto therefore never reports "no effect" for
 * money that was committed.
 *
 * <p>The provider's future of an allowed operation completes on a thread the
 * provider defines, and the events that follow it are asynchronous and
 * delivered at most once.
 */
@FunctionalInterface
@ApiStatus.AvailableSince("1.0.0")
public interface EconomyTransactionInterceptor {

    /**
     * @param context the operation about to be attempted
     * @return {@code true} to allow, {@code false} to abort
     */
    boolean intercept(@NotNull InterceptContext context);

    /**
     * The operation about to be attempted, for one affected account. Only
     * Conduit constructs it.
     *
     * @param target   the account affected
     * @param amount   the operation magnitude
     * @param type     the operation type
     * @param currency the currency involved
     * @param caller   the initiating caller
     * @param request  the whole request, which also carries the counterparty,
     *                 actor, metadata and operation id; {@code null} only for a
     *                 bank mutation, which has no request
     */
    record InterceptContext(
            @NotNull UUID target,
            @NotNull BigDecimal amount,
            @NotNull TransactionType type,
            @NotNull Currency currency,
            @NotNull CallerToken caller,
            @Nullable MutationRequest request
    ) {}
}
