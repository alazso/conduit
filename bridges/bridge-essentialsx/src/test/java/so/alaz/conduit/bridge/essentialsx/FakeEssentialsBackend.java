package so.alaz.conduit.bridge.essentialsx;

import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory {@link EssentialsEconomyBackend} for exercising the bridge
 * translation logic without a live EssentialsX/server.
 *
 * <p>Like EssentialsX, an account appears only through {@link #join(UUID)}, and
 * a write for a UUID that has not joined throws
 * {@link EssentialsAccountMissingException} before the balance changes.
 *
 * <p>Like EssentialsX, a write outside the configured limits throws before the
 * balance changes. {@link #disableEconomy()} mirrors the EssentialsX
 * {@code disable-eco} setting: every balance reads as zero and every write is
 * refused. {@link #listenerAdds(UUID, BigDecimal)} mirrors a listener of the
 * EssentialsX balance event that changes the new balance.
 */
class FakeEssentialsBackend implements EssentialsEconomyBackend {

    private final ConcurrentHashMap<UUID, BigDecimal> balances = new ConcurrentHashMap<>();
    private volatile BigDecimal maxBalance = new BigDecimal("10000000000000");
    private volatile BigDecimal minBalance = new BigDecimal("-10000");
    private volatile boolean readsFail;
    private volatile boolean economyDisabled;
    private final ConcurrentHashMap<UUID, BigDecimal> listenerChanges = new ConcurrentHashMap<>();
    private final AtomicInteger writeAttempts = new AtomicInteger();

    // Mirrors a first join: the account appears with a zero balance.
    void join(@NotNull UUID uuid) {
        balances.putIfAbsent(uuid, BigDecimal.ZERO);
    }

    void maxBalance(@NotNull BigDecimal max) {
        this.maxBalance = max;
    }

    void minBalance(@NotNull BigDecimal min) {
        this.minBalance = min;
    }

    void failReads() {
        this.readsFail = true;
    }

    void disableEconomy() {
        this.economyDisabled = true;
    }

    // Every later write of the account stores the requested balance plus change.
    void listenerAdds(@NotNull UUID uuid, @NotNull BigDecimal change) {
        listenerChanges.put(uuid, change);
    }

    @NotNull BigDecimal stored(@NotNull UUID uuid) {
        return balances.getOrDefault(uuid, BigDecimal.ZERO);
    }

    int writeAttempts() {
        return writeAttempts.get();
    }

    @Override
    public boolean hasAccount(@NotNull UUID uuid) {
        return balances.containsKey(uuid);
    }

    @Override
    public @NotNull BigDecimal balance(@NotNull UUID uuid) {
        if (readsFail) {
            throw new EssentialsBackendException("simulated read failure for " + uuid, null);
        }
        if (economyDisabled) {
            return BigDecimal.ZERO;
        }
        return balances.getOrDefault(uuid, BigDecimal.ZERO);
    }

    @Override
    public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
        writeAttempts.incrementAndGet();
        if (economyDisabled) {
            throw new EssentialsEconomyDisabledException("EssentialsX economy is disabled (disable-eco: true); the balance of "
                    + uuid + " is unchanged", null);
        }
        if (balance.compareTo(maxBalance) > 0) {
            throw new EssentialsMaxMoneyException("max-money limit of " + maxBalance.toPlainString()
                    + " refuses a balance of " + balance.toPlainString(), null);
        }
        if (balance.compareTo(minBalance) < 0) {
            throw new EssentialsMinMoneyException("min-money limit of " + minBalance.toPlainString()
                    + " refuses a balance of " + balance.toPlainString(), null);
        }
        if (!balances.containsKey(uuid)) {
            throw new EssentialsAccountMissingException("EssentialsX has no user for " + uuid
                    + "; the balance is unchanged", null);
        }
        balances.put(uuid, balance.add(listenerChanges.getOrDefault(uuid, BigDecimal.ZERO)));
    }

    @Override
    public @NotNull BigDecimal maxBalance() {
        return maxBalance;
    }

    @Override
    public @NotNull String currencySymbol() {
        return "$";
    }

    @Override
    public int fractionalDigits() {
        return 2;
    }
}
