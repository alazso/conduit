package so.alaz.conduit.bridge.essentialsx;

import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Narrow seam over the EssentialsX economy. Isolating the EssentialsX static
 * API behind this interface lets the bridge translation logic be exercised by
 * a fast in-memory fake in tests while the production implementation talks to
 * EssentialsX.
 */
public interface EssentialsEconomyBackend {

    /**
     * @param uuid account owner
     * @return {@code true} if EssentialsX has a user account for the UUID
     */
    boolean hasAccount(@NotNull UUID uuid);

    /**
     * @param uuid account owner
     * @return the current balance, or {@link BigDecimal#ZERO} if the host has no
     *         account for the UUID
     * @throws EssentialsBackendException if the host fails to read the balance
     */
    @NotNull BigDecimal balance(@NotNull UUID uuid);

    /**
     * Set the absolute balance. A refused write leaves the balance unchanged.
     *
     * @param uuid    account owner
     * @param balance the new balance
     * @throws EssentialsMaxMoneyException if the balance is above the host maximum
     * @throws EssentialsMinMoneyException if the balance is below the host minimum
     * @throws EssentialsBackendException  if the host fails the write for any other reason
     */
    void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance);

    /**
     * @return the highest balance the host accepts for one account
     * @throws EssentialsBackendException if the host fails to read the limit
     */
    @NotNull BigDecimal maxBalance();

    /**
     * @return the configured currency symbol
     */
    @NotNull String currencySymbol();

    /**
     * @return the number of fractional digits the currency supports
     */
    int fractionalDigits();
}
