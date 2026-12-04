package so.alaz.conduit.api.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.Transaction;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable description of one logical money mutation.
 *
 * <p>The constructor enforces these invariants, so no request that violates
 * them can exist on any path:
 * <ol>
 *   <li>{@code counterparty} is non-null if and only if {@code kind} is
 *       {@link Kind#TRANSFER};</li>
 *   <li>a {@link Kind#TRANSFER} has {@code account} different from
 *       {@code counterparty};</li>
 *   <li>{@code amount} is greater than zero for {@link Kind#DEPOSIT},
 *       {@link Kind#WITHDRAW} and {@link Kind#TRANSFER}, and zero or greater
 *       for {@link Kind#SET};</li>
 *   <li>{@code metadata} is an immutable copy of the supplied map;</li>
 *   <li>{@code metadata} does not contain the reserved key
 *       {@link Transaction#NATIVE_TYPE_KEY}.</li>
 * </ol>
 * A violation throws {@link IllegalArgumentException}; a null required
 * component throws {@link NullPointerException}. The scale and range of
 * {@code amount} are not checked here, because they depend on the provider's
 * definition of the currency.
 *
 * @param kind         the kind of mutation
 * @param account      the target account, or the source account of a transfer
 * @param counterparty the destination account of a transfer, otherwise {@code null}
 * @param amount       the exact amount: a magnitude for deposit, withdraw and
 *                     transfer, the absolute new balance for set
 * @param currency     the currency, identified by {@link Currency#id()}
 * @param operationId  the idempotency key, or {@code null} for a request that is
 *                     not idempotent
 * @param actor        the initiating player, or {@code null} for the console, the
 *                     system, or an actor that is not stated
 * @param reason       a human-readable reason, or {@code null}
 * @param metadata     economy-scoped audit tags
 * @param caller       the plugin responsible for the request
 */
@ApiStatus.AvailableSince("1.1.0")
public record MutationRequest(
        @NotNull Kind kind,
        @NotNull UUID account,
        @Nullable UUID counterparty,
        @NotNull BigDecimal amount,
        @NotNull Currency currency,
        @Nullable UUID operationId,
        @Nullable UUID actor,
        @Nullable String reason,
        @NotNull Map<String, String> metadata,
        @NotNull CallerToken caller
) {

    /** The kind of a money mutation. */
    public enum Kind {
        /** Credit {@code amount} to {@code account}. */
        DEPOSIT,
        /** Debit {@code amount} from {@code account}. */
        WITHDRAW,
        /** Overwrite the balance of {@code account} with {@code amount}. */
        SET,
        /** Move {@code amount} from {@code account} to {@code counterparty}. */
        TRANSFER
    }

    /**
     * Canonical constructor; enforces the invariants listed on the type.
     *
     * @throws NullPointerException     if {@code kind}, {@code account},
     *                                  {@code amount}, {@code currency},
     *                                  {@code metadata} or {@code caller} is
     *                                  null, or {@code metadata} holds a null
     *                                  key or value
     * @throws IllegalArgumentException if an invariant is violated
     */
    public MutationRequest {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(caller, "caller");

        if (kind == Kind.TRANSFER) {
            if (counterparty == null) {
                throw new IllegalArgumentException("a transfer requires a counterparty");
            }
            if (account.equals(counterparty)) {
                throw new IllegalArgumentException("transfer source and destination must differ: " + account);
            }
        } else if (counterparty != null) {
            throw new IllegalArgumentException("counterparty is only allowed on a transfer, got kind " + kind);
        }

        if (kind == Kind.SET) {
            if (amount.signum() < 0) {
                throw new IllegalArgumentException("set amount must not be negative, got " + amount);
            }
        } else if (amount.signum() <= 0) {
            throw new IllegalArgumentException(kind + " amount must be positive, got " + amount);
        }

        metadata = Map.copyOf(metadata);
        if (metadata.containsKey(Transaction.NATIVE_TYPE_KEY)) {
            throw new IllegalArgumentException(
                    "metadata key " + Transaction.NATIVE_TYPE_KEY + " is reserved for provider entries");
        }
    }
}
