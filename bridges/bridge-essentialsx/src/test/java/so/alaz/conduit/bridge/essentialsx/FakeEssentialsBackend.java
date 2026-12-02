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
 * <p>The default mode mirrors production: an account appears only through
 * {@link #join(UUID)}, and create, delete and rename answer {@code false}.
 * {@link #withAccountLifecycle()} models a host that can also create, delete and
 * rename accounts, which EssentialsX cannot; the shared conformance suite needs
 * it because it creates and deletes accounts through the provider.
 *
 * <p>Like EssentialsX, a write outside the configured limits throws before the
 * balance changes. {@link #disableEconomy()} mirrors the EssentialsX
 * {@code disable-eco} setting: every balance reads as zero and every write is
 * refused.
 */
class FakeEssentialsBackend implements EssentialsEconomyBackend {

    private final ConcurrentHashMap<UUID, BigDecimal> balances = new ConcurrentHashMap<>();
    private final boolean accountLifecycle;
    private volatile BigDecimal maxBalance = new BigDecimal("10000000000000");
    private volatile BigDecimal minBalance = new BigDecimal("-10000");
    private volatile boolean readsFail;
    private volatile boolean economyDisabled;
    private final AtomicInteger writeAttempts = new AtomicInteger();

    FakeEssentialsBackend() {
        this(false);
    }

    private FakeEssentialsBackend(boolean accountLifecycle) {
        this.accountLifecycle = accountLifecycle;
    }

    static FakeEssentialsBackend withAccountLifecycle() {
        return new FakeEssentialsBackend(true);
    }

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
    public boolean createAccount(@NotNull UUID uuid) {
        if (!accountLifecycle) {
            return false;
        }
        return balances.putIfAbsent(uuid, BigDecimal.ZERO) == null;
    }

    @Override
    public boolean deleteAccount(@NotNull UUID uuid) {
        if (!accountLifecycle) {
            return false;
        }
        return balances.remove(uuid) != null;
    }

    @Override
    public boolean renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        return accountLifecycle && balances.containsKey(uuid);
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
            throw new EssentialsBackendException("EssentialsX economy is disabled (disable-eco: true); the balance of "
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
        balances.put(uuid, balance);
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
