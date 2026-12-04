package so.alaz.conduit.core.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.model.Currency;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Synchronous, boundary-level validation of economy amounts.
 *
 * <p>These checks throw {@link IllegalArgumentException} at the call site rather
 * than failing the returned future, because they catch caller programming errors
 * (null/negative/zero magnitude, scale overflow), not runtime money outcomes.
 *
 * <p>Amounts are never rounded. The only normalisation removes trailing zeros:
 * an amount is accepted when its scale without trailing zeros is at most the
 * currency's {@link Currency#decimalPlaces()}, and an accepted amount written
 * with more fractional digits than that is returned at scale
 * {@code decimalPlaces()}. The ceiling is checked before the scale.
 */
@ApiStatus.Internal
public final class AmountValidator {

    /**
     * The largest amount any single operation may move or set. Guards against
     * overflow and obviously-bogus values.
     */
    public static final BigDecimal MAX_TRANSACTION_AMOUNT = new BigDecimal("1000000000000000"); // 1e15

    private AmountValidator() {
    }

    /**
     * Validate a strictly-positive magnitude for deposit/withdraw/transfer.
     *
     * @param amount   the amount (must be {@code > 0})
     * @param currency the active currency defining allowed precision
     * @return the amount, normalised by {@link #normalise(BigDecimal, Currency)}
     * @throws IllegalArgumentException if the amount is null, non-positive,
     *                                  above the maximum, or over-scaled
     */
    public static @NotNull BigDecimal validateMagnitude(@Nullable BigDecimal amount, @NotNull Currency currency) {
        requirePresent(amount);
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException(
                    "Amount must be positive (negative is not implicit reversal; zero is a no-op caller bug)");
        }
        checkMaximum(amount);
        checkScale(amount, currency);
        return normalise(amount, currency);
    }

    /**
     * Validate a non-negative absolute balance for {@code set()}.
     *
     * @param amount   the amount (must be {@code >= 0})
     * @param currency the active currency defining allowed precision
     * @return the amount, normalised by {@link #normalise(BigDecimal, Currency)}
     * @throws IllegalArgumentException if the amount is null, negative,
     *                                  above the maximum, or over-scaled
     */
    public static @NotNull BigDecimal validateAbsolute(@Nullable BigDecimal amount, @NotNull Currency currency) {
        requirePresent(amount);
        if (amount.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("set() amount must be non-negative");
        }
        checkMaximum(amount);
        checkScale(amount, currency);
        return normalise(amount, currency);
    }

    /**
     * Remove the trailing zeros that take an amount's scale above the
     * currency's {@link Currency#decimalPlaces()}. An amount whose scale is at
     * most {@code decimalPlaces()} is returned unchanged.
     *
     * @param amount   the amount
     * @param currency the currency defining allowed precision
     * @return the amount at scale {@code decimalPlaces()} when its scale was
     *         higher, otherwise {@code amount} itself
     * @throws ArithmeticException if a digit other than a trailing zero lies
     *                             beyond {@code decimalPlaces()}
     */
    public static @NotNull BigDecimal normalise(@NotNull BigDecimal amount, @NotNull Currency currency) {
        int decimalPlaces = currency.decimalPlaces();
        if (amount.scale() > decimalPlaces) {
            return amount.setScale(decimalPlaces, RoundingMode.UNNECESSARY);
        }
        return amount;
    }

    /**
     * Refuse a missing amount.
     *
     * @param amount the amount
     * @throws IllegalArgumentException if {@code amount} is null
     */
    static void requirePresent(@Nullable BigDecimal amount) {
        if (amount == null) {
            throw new IllegalArgumentException("Amount cannot be null");
        }
    }

    private static void checkScale(BigDecimal amount, Currency currency) {
        int scale = Math.max(0, amount.stripTrailingZeros().scale());
        if (scale > currency.decimalPlaces()) {
            throw new IllegalArgumentException(
                    "Amount scale " + scale + " exceeds currency precision " + currency.decimalPlaces());
        }
    }

    private static void checkMaximum(BigDecimal amount) {
        if (amount.compareTo(MAX_TRANSACTION_AMOUNT) > 0) {
            throw new IllegalArgumentException(
                    "Amount exceeds the per-operation maximum of " + MAX_TRANSACTION_AMOUNT.toPlainString());
        }
    }
}
