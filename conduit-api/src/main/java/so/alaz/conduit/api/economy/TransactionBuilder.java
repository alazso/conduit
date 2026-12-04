package so.alaz.conduit.api.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Fluent builder for a single economy operation.
 *
 * <p>Obtain one via {@link Economy#transaction()}. Exactly one of
 * {@link #withdraw}, {@link #deposit}, {@link #set} or {@link #transfer} must be
 * configured before {@link #execute()}.
 *
 * <h3>Optional refinements</h3>
 * {@link #currency(Currency)}, {@link #reason(String)},
 * {@link #metadata(String, String)}, {@link #actor(UUID)} and
 * {@link #idempotencyKey(UUID)} compose freely. {@link #execute()} builds one
 * {@link MutationRequest} from the operation and every refinement and submits
 * it through {@link Economy#execute(MutationRequest)} of the bound economy, with
 * the caller from {@link so.alaz.conduit.api.caller.CallerToken#current()}.
 * Without {@link #currency(Currency)} the request is in the bound economy's
 * {@link Economy#defaultCurrency()}. A combination the provider cannot serve
 * resolves to an {@link EconomyResult.Unsupported} or
 * {@link EconomyResult.CurrencyNotSupported} answer, not an exception.
 */
@ApiStatus.AvailableSince("1.0.0")
public interface TransactionBuilder {

    /**
     * Configure a withdrawal.
     *
     * @param uuid   the account to debit
     * @param amount the positive magnitude to withdraw
     * @return this builder
     */
    @NotNull TransactionBuilder withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount);

    /**
     * Configure a deposit.
     *
     * @param uuid   the account to credit
     * @param amount the positive magnitude to deposit
     * @return this builder
     */
    @NotNull TransactionBuilder deposit(@NotNull UUID uuid, @NotNull BigDecimal amount);

    /**
     * Configure an administrative overwrite of the balance.
     *
     * @param uuid   the account to overwrite
     * @param amount the new balance; zero or greater
     * @return this builder
     */
    @ApiStatus.AvailableSince("1.1.0")
    @NotNull TransactionBuilder set(@NotNull UUID uuid, @NotNull BigDecimal amount);

    /**
     * Configure a transfer. It is atomic only on a provider that declares
     * {@link so.alaz.conduit.api.capability.Capability#ECONOMY_ATOMIC_TRANSFER};
     * see {@link Economy#transfer(UUID, UUID, BigDecimal)}.
     *
     * @param from   the source account
     * @param to     the destination account
     * @param amount the positive magnitude to transfer
     * @return this builder
     */
    @NotNull TransactionBuilder transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount);

    /**
     * Attach a human-readable reason.
     *
     * @param reason the reason
     * @return this builder
     */
    @NotNull TransactionBuilder reason(@NotNull String reason);

    /**
     * Name the player on whose behalf the operation runs. The actor travels in
     * the request and is recorded on the provider's entries.
     *
     * @param actor the acting player's UUID
     * @return this builder
     */
    @ApiStatus.AvailableSince("1.1.0")
    @NotNull TransactionBuilder actor(@NotNull UUID actor);

    /**
     * Attach an economy-scoped audit tag. Tags travel in the request's metadata
     * and are carried into the published
     * {@link so.alaz.conduit.api.event.EconomyTransactionEvent}'s transaction.
     *
     * @param key   the tag key
     * @param value the tag value
     * @return this builder
     */
    @NotNull TransactionBuilder metadata(@NotNull String key, @NotNull String value);

    /**
     * Target a specific currency instead of the economy's default.
     *
     * @param currency the currency to operate in
     * @return this builder
     */
    @NotNull TransactionBuilder currency(@NotNull Currency currency);

    /**
     * Make execution idempotent under the given key. A provider that is not a
     * {@link TransactionalEconomy} answers {@code Unsupported("idempotency")}.
     *
     * @param operationId the idempotency key
     * @return this builder
     */
    @NotNull TransactionBuilder idempotencyKey(@NotNull UUID operationId);

    /**
     * Build one {@link MutationRequest} and submit it through
     * {@link Economy#execute(MutationRequest)} of the bound economy.
     *
     * @return a future completing with the economy result
     * @throws IllegalStateException    if no operation was configured
     * @throws IllegalArgumentException if the amount is null, the request
     *                                  violates an invariant of
     *                                  {@link MutationRequest}, or the bound
     *                                  economy refuses its amount
     */
    @NotNull CompletableFuture<EconomyResult> execute();

    /**
     * Create a builder bound to the given economy. Equivalent to
     * {@link Economy#transaction()}; exposed so the runtime can bind a builder to
     * the outward-facing (dispatch-decorated) economy handle, so that
     * {@link #execute()} submits through that handle.
     *
     * @param economy the economy to bind the builder to
     * @return a fresh builder
     */
    static @NotNull TransactionBuilder forEconomy(@NotNull Economy economy) {
        return new DefaultTransactionBuilder(economy);
    }
}
