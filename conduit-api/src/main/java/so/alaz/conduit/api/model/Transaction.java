package so.alaz.conduit.api.model;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * An immutable record of a committed economy operation.
 *
 * @param id            the unique identifier of this transaction
 * @param type          the kind of operation
 * @param actor         the player who initiated the operation, or {@code null}
 *                      for system/scheduled operations
 * @param target        the account affected
 * @param currency      the currency the operation was denominated in
 * @param amount        the magnitude moved (always non-negative)
 * @param balanceBefore the target balance prior to the operation
 * @param balanceAfter  the target balance after the operation
 * @param reason        a human-readable reason, or {@code null} if not provided
 * @param metadata      economy-scoped audit tags (e.g. {@code shop_id},
 *                      {@code item_id}) — <strong>not</strong> a general metadata
 *                      domain; defensively copied to preserve immutability
 * @param timestamp     when the operation committed
 */
@ApiStatus.AvailableSince("1.0.0")
public record Transaction(
        @NotNull UUID id,
        @NotNull TransactionType type,
        @Nullable UUID actor,
        @NotNull UUID target,
        @NotNull Currency currency,
        @NotNull BigDecimal amount,
        @NotNull BigDecimal balanceBefore,
        @NotNull BigDecimal balanceAfter,
        @Nullable String reason,
        @NotNull Map<String, String> metadata,
        @NotNull Instant timestamp
) {

    /**
     * Reserved metadata key that names a provider-native entry type,
     * {@value}. A provider that shows its own journal entries in transaction
     * history maps each of them onto an existing {@link TransactionType} and
     * writes its own name for the entry type under this key, for example
     * {@code EXCHANGE_OUT}. The mapping is: the debit leg of an exchange is
     * {@link TransactionType#WITHDRAWAL}, the credit leg of an exchange is
     * {@link TransactionType#DEPOSIT}, and import and opening entries are
     * {@link TransactionType#SYSTEM}.
     *
     * <p>Only a provider writes this key, on entries it returns. It sets the key
     * on every entry whose native type has no {@link TransactionType} constant
     * of its own, and may set or omit it on an entry that maps one to one. The
     * key adds to the metadata of an entry and never replaces a key of the
     * request. A {@link so.alaz.conduit.api.economy.MutationRequest} whose
     * metadata contains this key cannot be constructed.
     */
    @ApiStatus.AvailableSince("1.1.0")
    public static final String NATIVE_TYPE_KEY = "conduit.native-type";

    /**
     * Canonical constructor; defensively copies {@code metadata} so the record
     * stays immutable even if the caller mutates the supplied map afterwards.
     */
    public Transaction {
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
