package so.alaz.conduit.bridge.essentialsx;

import com.earth2me.essentials.api.Economy;
import com.earth2me.essentials.api.NoLoanPermittedException;
import net.ess3.api.IEssentials;
import net.ess3.api.MaxMoneyException;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Production {@link EssentialsEconomyBackend} backed by the EssentialsX economy
 * API ({@link com.earth2me.essentials.api.Economy} UUID methods).
 *
 * <p>EssentialsX creates a user account when a player first joins and exposes
 * no call to create, delete or name an account by UUID, so
 * {@link #createAccount(UUID)}, {@link #deleteAccount(UUID)} and
 * {@link #renameAccount(UUID, String)} always answer {@code false}. Checked
 * EssentialsX exceptions surface as {@link EssentialsBackendException}.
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
    public boolean createAccount(@NotNull UUID uuid) {
        return false;
    }

    @Override
    public boolean deleteAccount(@NotNull UUID uuid) {
        return false;
    }

    @Override
    public boolean renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        return false;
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
            throw new EssentialsBackendException("EssentialsX economy is disabled (disable-eco: true); the balance of "
                    + uuid + " is unchanged", null);
        }
        // EssentialsX fires UserBalanceUpdateEvent and writes the selected economy
        // layer before it enforces max-money, so the limit is checked before the call.
        BigDecimal max = maxBalance();
        if (balance.compareTo(max) > 0) {
            throw new EssentialsMaxMoneyException(maxMoneyMessage(uuid, balance, max), null);
        }
        try {
            Economy.setMoney(uuid, balance);
        } catch (MaxMoneyException e) {
            throw new EssentialsMaxMoneyException(maxMoneyMessage(uuid, balance, max), e);
        } catch (NoLoanPermittedException e) {
            throw new EssentialsMinMoneyException("EssentialsX refuses a balance of " + balance.toPlainString()
                    + " for " + uuid + ": below min-money, or negative without essentials.eco.loan", e);
        } catch (Exception e) {
            throw new EssentialsBackendException("Failed to set EssentialsX balance for " + uuid, e);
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
