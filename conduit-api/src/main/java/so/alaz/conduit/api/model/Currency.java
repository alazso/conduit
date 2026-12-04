package so.alaz.conduit.api.model;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.ApiStatus;

import java.math.BigDecimal;

/**
 * Represents a currency within an economy.
 *
 * <p>Economies that support only a single currency expose it via
 * {@link so.alaz.conduit.api.economy.Economy#defaultCurrency()}.
 *
 * <p>A currency is identified by {@link #id()}, never by object identity. The
 * provider's own definition of a currency is authoritative for scale: the
 * dispatch layer resolves a request's currency by id against the provider and
 * validates the amount against the provider's {@link #decimalPlaces()}, so a
 * consumer-built {@code Currency} with the same id and a different scale cannot
 * change validation. An amount whose scale exceeds that value once its trailing
 * zeros are removed is rejected.
 */
@ApiStatus.AvailableSince("1.0.0")
public interface Currency {

    /**
     * @return the stable, machine-readable identifier of this currency
     *         (e.g. {@code "dollars"}, {@code "gold"}, {@code "tokens"}).
     */
    @NotNull String id();

    /**
     * @return the singular human-readable name (e.g. {@code "Dollar"}).
     */
    @NotNull String singularName();

    /**
     * @return the plural human-readable name (e.g. {@code "Dollars"}).
     */
    @NotNull String pluralName();

    /**
     * @return the display symbol (e.g. {@code "$"}).
     */
    @NotNull String symbol();

    /**
     * The number of fractional digits this currency permits. An amount is
     * checked after its trailing zeros are removed: one whose remaining
     * {@link BigDecimal#scale()} exceeds this value is rejected, and one that
     * only carries extra trailing zeros is accepted at this scale. Amounts are
     * never rounded.
     *
     * @return the number of fractional digits this currency permits
     */
    int decimalPlaces();

    /**
     * @return {@code true} if this is the economy's default currency.
     */
    boolean isDefault();

    /**
     * Format an amount to a human-readable string.
     *
     * @param amount the amount to format; never {@code null}
     * @return the formatted representation, including symbol/name as appropriate
     */
    @NotNull String format(@NotNull BigDecimal amount);
}
