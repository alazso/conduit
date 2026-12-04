package so.alaz.conduit.bridge.essentialsx;

import com.earth2me.essentials.api.Economy;
import com.earth2me.essentials.api.NoLoanPermittedException;
import com.earth2me.essentials.api.UserDoesNotExistException;
import net.ess3.api.IEssentials;
import net.ess3.api.MaxMoneyException;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Production {@link EssentialsEconomyBackend} backed by the EssentialsX economy
 * API ({@link com.earth2me.essentials.api.Economy} UUID methods).
 *
 * <p>Checked EssentialsX exceptions surface as {@link EssentialsBackendException}
 * and its subclasses. EssentialsX refuses a balance below {@code min-money}, or
 * a negative one without {@code essentials.eco.loan}, before it writes anything.
 * It fires {@code UserBalanceUpdateEvent}, whose listeners may change the new
 * balance, and writes a selected economy layer before it enforces
 * {@code max-money}, so a {@link MaxMoneyException} from EssentialsX may follow
 * a write.
 */
public final class EssentialsXBackend implements EssentialsEconomyBackend {

    private static final int DEFAULT_FRACTIONAL_DIGITS = 2;

    private final IEssentials essentials;

    public EssentialsXBackend(@NotNull IEssentials essentials) {
        this.essentials = essentials;
    }

    @Override
    public boolean hasAccount(@NotNull UUID uuid) {
        return Economy.playerExists(uuid);
    }

    @Override
    public @NotNull BigDecimal balance(@NotNull UUID uuid) {
        if (!Economy.playerExists(uuid)) {
            return BigDecimal.ZERO;
        }
        try {
            return Economy.getMoneyExact(uuid);
        } catch (Exception e) {
            throw new EssentialsBackendException("Failed to read EssentialsX balance for " + uuid, e);
        }
    }

    @Override
    public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
        // With disable-eco set, EssentialsX returns from a balance change without
        // writing and without throwing. The setting is re-read on an EssentialsX reload.
        if (economyDisabled()) {
            throw new EssentialsEconomyDisabledException("EssentialsX economy is disabled (disable-eco: true); the balance of "
                    + uuid + " is unchanged", null);
        }
        BigDecimal max = maxBalance();
        if (balance.compareTo(max) > 0) {
            throw new EssentialsMaxMoneyException(maxMoneyMessage(uuid, balance, max), null);
        }
        try {
            Economy.setMoney(uuid, balance);
        } catch (UserDoesNotExistException e) {
            throw new EssentialsAccountMissingException("EssentialsX has no user for " + uuid
                    + "; the balance is unchanged", e);
        } catch (NoLoanPermittedException e) {
            throw new EssentialsMinMoneyException("EssentialsX refuses a balance of " + balance.toPlainString()
                    + " for " + uuid + ": below min-money, or negative without essentials.eco.loan", e);
        } catch (MaxMoneyException e) {
            throw new EssentialsWriteFailedException(maxMoneyMessage(uuid, balance, max)
                    + " after a balance event; a selected economy layer may already hold the new balance", e);
        } catch (Exception e) {
            throw new EssentialsWriteFailedException("Failed to set EssentialsX balance for " + uuid
                    + "; the write may have been applied", e);
        }
    }

    @Override
    public @NotNull BigDecimal maxBalance() {
        try {
            return essentials.getSettings().getMaxMoney();
        } catch (RuntimeException e) {
            throw new EssentialsBackendException("Failed to read the EssentialsX max-money setting", e);
        }
    }

    private boolean economyDisabled() {
        try {
            return essentials.getSettings().isEcoDisabled();
        } catch (RuntimeException e) {
            throw new EssentialsBackendException("Failed to read the EssentialsX disable-eco setting", e);
        }
    }

    @Override
    public @NotNull String currencySymbol() {
        try {
            return essentials.getSettings().getCurrencySymbol();
        } catch (Exception e) {
            return "$";
        }
    }

    @Override
    public int fractionalDigits() {
        return DEFAULT_FRACTIONAL_DIGITS;
    }

    private static String maxMoneyMessage(UUID uuid, BigDecimal balance, BigDecimal max) {
        return "EssentialsX max-money limit of " + max.toPlainString() + " refuses a balance of "
                + balance.toPlainString() + " for " + uuid;
    }
}
