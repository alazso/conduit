package so.alaz.conduit.api.event;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.model.Transaction;

import java.util.UUID;

/**
 * Fired after an economy transaction commits.
 *
 * <p>Post-commit and non-cancellable: by the time a handler sees this event the
 * transaction is already committed. For pre-authorisation use
 * {@link EconomyTransactionInterceptor} instead.
 *
 * <p>The event is asynchronous ({@code async = true}) and is published from the
 * completion of the mutation's {@link java.util.concurrent.CompletableFuture}.
 * The thread that completes that future is provider-defined, so a listener must
 * not block and must hop to a region or entity thread itself before touching
 * world state. Events are observations delivered at most once; they are not an
 * audit log.
 *
 * <p>Only Conduit's dispatch layer constructs and fires this event. A provider
 * never does, although the constructors are public.
 */
@ApiStatus.AvailableSince("1.0.0")
public class EconomyTransactionEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Transaction transaction;
    private final CallerToken caller;
    private final @Nullable UUID operationId;

    /**
     * An event without an operation id.
     *
     * @param transaction the committed transaction
     * @param caller      the caller that initiated the operation
     */
    public EconomyTransactionEvent(@NotNull Transaction transaction, @NotNull CallerToken caller) {
        this(transaction, caller, null);
    }

    /**
     * @param transaction the committed transaction
     * @param caller      the caller that initiated the operation
     * @param operationId the provider's operation id of the operation this
     *                    transaction belongs to, or {@code null}
     */
    @ApiStatus.AvailableSince("1.1.0")
    public EconomyTransactionEvent(@NotNull Transaction transaction, @NotNull CallerToken caller,
                                   @Nullable UUID operationId) {
        super(true);
        this.transaction = transaction;
        this.caller = caller;
        this.operationId = operationId;
    }

    /**
     * @return the committed transaction
     */
    public @NotNull Transaction getTransaction() {
        return transaction;
    }

    /**
     * @return the caller that initiated the operation
     */
    public @NotNull CallerToken getCaller() {
        return caller;
    }

    /**
     * Every transaction event of one operation carries the same operation id,
     * which pairs the two events of a transfer.
     *
     * @return the provider's operation id of the operation this transaction
     *         belongs to, or {@code null} when the provider has none
     */
    @ApiStatus.AvailableSince("1.1.0")
    public @Nullable UUID getOperationId() {
        return operationId;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    /**
     * @return the shared handler list for this event type
     */
    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
