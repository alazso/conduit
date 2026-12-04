package so.alaz.conduit.api.result;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.Transaction;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The outcome of an economy mutation. All monetary values are {@link BigDecimal}.
 *
 * <p>This is a sealed type; consumers exhaustively pattern-match its cases.
 * Every case belongs to exactly one of three classes:
 * <ul>
 *   <li>committed: {@link Success};</li>
 *   <li>known, no effect: {@link InsufficientFunds}, {@link AccountNotFound},
 *       {@link CurrencyNotSupported}, {@link Rejected}, {@link Unsupported} and
 *       {@link ProviderError};</li>
 *   <li>unknown: {@link Indeterminate}.</li>
 * </ul>
 * A provider that cannot prove that a mutation had no effect returns
 * {@link Indeterminate}, never {@link ProviderError}.
 *
 * <p>Invalid <em>input</em> (a null, non-positive or over-scale amount, a
 * negative {@code set}, a self-transfer) is a programming error thrown
 * synchronously at the call boundary and is never represented here. These cases
 * describe runtime money outcomes only.
 */
@ApiStatus.AvailableSince("1.0.0")
public sealed interface EconomyResult permits
        EconomyResult.Success,
        EconomyResult.InsufficientFunds,
        EconomyResult.AccountNotFound,
        EconomyResult.CurrencyNotSupported,
        EconomyResult.Rejected,
        EconomyResult.Unsupported,
        EconomyResult.ProviderError,
        EconomyResult.Indeterminate {

    /**
     * The operation committed.
     *
     * <p>{@code transaction} is {@code null} exactly when {@code entries} is
     * empty, and otherwise equals {@code entries.get(0)}. The constructor refuses
     * any other combination with {@link IllegalArgumentException}.
     *
     * @param account     the primary account: the target, or the source of a transfer
     * @param currency    the currency involved
     * @param newBalance  the balance of {@code account} at commit
     * @param transaction the primary entry, or {@code null} when the provider
     *                    returns no entry for this operation
     * @param entries     the provider-authored entries of this operation, in
     *                    order; an immutable copy. For a transfer stated on both
     *                    sides these are the {@code TRANSFER_OUT} and
     *                    {@code TRANSFER_IN} entries of one commit
     * @param operationId the provider's durable operation id: the request's id
     *                    when one was supplied, possibly one the provider
     *                    assigned, or {@code null} when the provider has no
     *                    durable operation identity
     * @param replayed    {@code true} when this is the stored result of an
     *                    earlier execution; {@code newBalance} and
     *                    {@code entries} are then the values recorded at commit,
     *                    not current balances
     */
    record Success(
            @NotNull UUID account,
            @NotNull Currency currency,
            @NotNull BigDecimal newBalance,
            @Nullable Transaction transaction,
            @NotNull List<Transaction> entries,
            @Nullable UUID operationId,
            boolean replayed
    ) implements EconomyResult {

        /**
         * Canonical constructor.
         *
         * @throws NullPointerException     if {@code entries} or one of its elements is null
         * @throws IllegalArgumentException if {@code transaction} is null while
         *                                  {@code entries} is not empty, is
         *                                  non-null while {@code entries} is
         *                                  empty, or does not equal
         *                                  {@code entries.get(0)}
         */
        public Success {
            entries = List.copyOf(entries);
            if (transaction == null) {
                if (!entries.isEmpty()) {
                    throw new IllegalArgumentException("transaction must equal entries.get(0) when entries is not empty");
                }
            } else if (entries.isEmpty()) {
                throw new IllegalArgumentException("transaction must be null when entries is empty");
            } else if (!transaction.equals(entries.get(0))) {
                throw new IllegalArgumentException("transaction must equal entries.get(0)");
            }
        }

        /**
         * A fresh result with at most one entry and no operation id.
         * {@code entries} is {@code List.of(transaction)}, or empty when
         * {@code transaction} is null; {@code operationId} is null and
         * {@code replayed} is false.
         *
         * @param account     the primary account
         * @param currency    the currency involved
         * @param newBalance  the balance of {@code account} at commit
         * @param transaction the only entry, or {@code null}
         */
        public Success(
                @NotNull UUID account,
                @NotNull Currency currency,
                @NotNull BigDecimal newBalance,
                @Nullable Transaction transaction) {
            this(account, currency, newBalance, transaction,
                    transaction == null ? List.of() : List.of(transaction), null, false);
        }

        @Override
        public boolean isSuccess() {
            return true;
        }
    }

    /**
     * The account lacked sufficient funds for a withdrawal/transfer.
     *
     * @param balance   the current balance
     * @param requested the amount requested
     * @param currency  the currency involved
     */
    record InsufficientFunds(
            @NotNull BigDecimal balance,
            @NotNull BigDecimal requested,
            @NotNull Currency currency
    ) implements EconomyResult {
        @Override
        public boolean isSuccess() {
            return false;
        }
    }

    /**
     * No account exists for the given UUID.
     *
     * @param uuid the account UUID that was not found
     */
    record AccountNotFound(@NotNull UUID uuid) implements EconomyResult {
        @Override
        public boolean isSuccess() {
            return false;
        }
    }

    /**
     * The account does not support the requested currency.
     *
     * @param currency the unsupported currency
     */
    record CurrencyNotSupported(@NotNull Currency currency) implements EconomyResult {
        @Override
        public boolean isSuccess() {
            return false;
        }
    }

    /**
     * A known refusal with no effect, by a pre-authorisation interceptor or by a
     * provider business rule. No funds moved and no
     * {@link so.alaz.conduit.api.event.EconomyTransactionEvent} fired.
     *
     * <p>{@code code} is machine-readable and nullable. Conduit owns three codes:
     * {@link #INTERCEPTOR_VETO} and {@link #PROVIDER_RETIRED}, which only the
     * dispatch layer produces, and {@link #SHUTTING_DOWN}, which a provider may
     * return with its defined meaning. Every other code is owned by a provider
     * and has the form {@code <provider id>:<code>} in lower case, where the
     * provider id is {@code Economy.getName()} in lower case (for example
     * {@code ledger:limit_exceeded}). A provider never returns a code of its own
     * without that namespace.
     *
     * @param code   the machine-readable refusal code, or {@code null}
     * @param reason a human-readable reason
     */
    record Rejected(@Nullable String code, @NotNull String reason) implements EconomyResult {

        /** A pre-authorisation interceptor refused or threw. Produced by the dispatch layer only. */
        public static final String INTERCEPTOR_VETO = "interceptor_veto";

        /** The handle is retired. Produced by the dispatch layer only. */
        public static final String PROVIDER_RETIRED = "provider_retired";

        /** The submission was refused before any work started because the runtime or the provider is shutting down. */
        public static final String SHUTTING_DOWN = "shutting_down";

        /**
         * A refusal without a code.
         *
         * @param reason a human-readable reason
         */
        public Rejected(@NotNull String reason) {
            this(null, reason);
        }

        @Override
        public boolean isSuccess() {
            return false;
        }
    }

    /**
     * A definite no effect: this provider cannot perform this kind of request.
     *
     * <p>Fixed feature strings: {@code idempotency} (the request carries an
     * operation id and the provider does not serve keyed requests) and
     * {@code currency} (a currency other than the default on a provider that is
     * not multi-currency). Other {@code Unsupported} answers carry no fixed
     * feature string.
     *
     * @param feature the feature the provider does not support
     */
    @ApiStatus.AvailableSince("1.1.0")
    record Unsupported(@NotNull String feature) implements EconomyResult {
        @Override
        public boolean isSuccess() {
            return false;
        }
    }

    /**
     * A definite failure with no effect. A provider returns this only when it
     * knows that the mutation changed nothing; otherwise it returns
     * {@link Indeterminate}.
     *
     * @param message a human-readable error message
     * @param cause   the underlying cause, or {@code null}
     */
    record ProviderError(@NotNull String message, @Nullable Throwable cause) implements EconomyResult {
        @Override
        public boolean isSuccess() {
            return false;
        }
    }

    /**
     * The provider cannot say whether the mutation committed. Conduit never
     * retries it automatically. On a provider that serves keyed requests,
     * resubmitting the same request with the same operation id is safe; on any
     * other provider there is no safe automatic recovery and the request must
     * not be resubmitted blindly.
     *
     * @param operationId the operation id: the provider's id for a result it
     *                    authored, the request's id for a result the dispatch
     *                    layer built, or {@code null} when there is none
     * @param message     a human-readable description
     * @param cause       the underlying cause, or {@code null}
     */
    @ApiStatus.AvailableSince("1.1.0")
    record Indeterminate(
            @Nullable UUID operationId,
            @NotNull String message,
            @Nullable Throwable cause
    ) implements EconomyResult {
        @Override
        public boolean isSuccess() {
            return false;
        }
    }

    /**
     * @return {@code true} if this is a {@link Success}
     */
    boolean isSuccess();

    /**
     * @return {@code true} if this is an {@link Indeterminate}
     */
    @ApiStatus.AvailableSince("1.1.0")
    default boolean isIndeterminate() {
        return this instanceof Indeterminate;
    }

    /**
     * @return the {@link Success} case if this is one, else empty
     */
    default @NotNull Optional<Success> success() {
        return this instanceof Success success ? Optional.of(success) : Optional.empty();
    }

    /**
     * Run {@code consumer} with the success case if this committed.
     *
     * @param consumer the success consumer
     * @return this result, for chaining
     */
    default @NotNull EconomyResult ifSuccess(@NotNull Consumer<Success> consumer) {
        if (this instanceof Success success) {
            consumer.accept(success);
        }
        return this;
    }

    /**
     * Experimental sugar: the resulting balance, present only on {@link Success}.
     * Named distinctly from {@link Success#newBalance()} (which is a non-optional
     * record accessor) so it can be called on the sealed type without a cast.
     *
     * @return the new balance if this committed, else empty
     */
    @ApiStatus.Experimental
    default @NotNull Optional<BigDecimal> committedBalance() {
        return this instanceof Success success ? Optional.of(success.newBalance()) : Optional.empty();
    }

    /**
     * Experimental sugar: run {@code consumer} for a known no-effect outcome,
     * that is any case other than {@link Success} and {@link Indeterminate}.
     * An {@link Indeterminate} outcome may have committed, so it is not a
     * failure; handle it with {@link #ifIndeterminate(Consumer)}.
     *
     * @param consumer the failure consumer, invoked with this result
     * @return this result, for chaining
     */
    @ApiStatus.Experimental
    default @NotNull EconomyResult ifFailure(@NotNull Consumer<EconomyResult> consumer) {
        if (!(this instanceof Success) && !(this instanceof Indeterminate)) {
            consumer.accept(this);
        }
        return this;
    }

    /**
     * Experimental sugar: run {@code consumer} if the outcome is unknown.
     *
     * @param consumer the consumer, invoked with this result
     * @return this result, for chaining
     */
    @ApiStatus.Experimental
    @ApiStatus.AvailableSince("1.1.0")
    default @NotNull EconomyResult ifIndeterminate(@NotNull Consumer<Indeterminate> consumer) {
        if (this instanceof Indeterminate indeterminate) {
            consumer.accept(indeterminate);
        }
        return this;
    }

    /**
     * Experimental sugar: a short, non-localized description of this outcome for
     * logging. Not player-facing and not intended for end-user display.
     *
     * @return a concise human-readable summary of this result
     */
    @ApiStatus.Experimental
    default @NotNull String describe() {
        return switch (this) {
            case Success s -> "Success: new balance " + s.newBalance() + " for " + s.account();
            case InsufficientFunds f ->
                    "InsufficientFunds: balance " + f.balance() + ", requested " + f.requested();
            case AccountNotFound f -> "AccountNotFound: " + f.uuid();
            case CurrencyNotSupported f -> "CurrencyNotSupported: " + f.currency().id();
            case Rejected r -> r.code() == null
                    ? "Rejected: " + r.reason()
                    : "Rejected (" + r.code() + "): " + r.reason();
            case Unsupported u -> "Unsupported: " + u.feature();
            case ProviderError e -> "ProviderError: " + e.message();
            case Indeterminate i -> i.operationId() == null
                    ? "Indeterminate (outcome unknown): " + i.message()
                    : "Indeterminate (outcome unknown, operation " + i.operationId() + "): " + i.message();
        };
    }
}
