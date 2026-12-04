package so.alaz.conduit.bridge.playerpoints;

import org.jetbrains.annotations.NotNull;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * In-memory {@link PlayerPointsBackend} for exercising the bridge translation
 * logic without a live PlayerPoints/server.
 *
 * <p>The default mode mirrors production: every UUID has an account, and create,
 * delete and rename answer {@code false}. {@link #withAccountLifecycle()} models
 * a host that tracks accounts and can create, delete and rename them, which
 * PlayerPoints cannot; the shared conformance suite needs it because it asserts
 * existence transitions across create and delete.
 */
class FakePlayerPointsBackend implements PlayerPointsBackend {

    private final Set<UUID> accounts = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<UUID, Integer> points = new ConcurrentHashMap<>();
    private final boolean accountLifecycle;
    private volatile boolean changesVetoed;
    private volatile boolean readsFail;

    FakePlayerPointsBackend() {
        this(false);
    }

    private FakePlayerPointsBackend(boolean accountLifecycle) {
        this.accountLifecycle = accountLifecycle;
    }

    static FakePlayerPointsBackend withAccountLifecycle() {
        return new FakePlayerPointsBackend(true);
    }

    // Mirrors a player PlayerPoints knows: the account exists and holds zero points.
    void join(@NotNull UUID uuid) {
        points.putIfAbsent(uuid, 0);
        accounts.add(uuid);
    }

    // Mirrors a cancelled PlayerPoints change event: give, take, set and pay answer false.
    void vetoChanges() {
        this.changesVetoed = true;
    }

    void failReads() {
        this.readsFail = true;
    }

    @Override
    public boolean hasAccount(@NotNull UUID uuid) {
        return !accountLifecycle || accounts.contains(uuid);
    }

    @Override
    public boolean createAccount(@NotNull UUID uuid) {
        if (!accountLifecycle) {
            return false;
        }
        points.putIfAbsent(uuid, 0);
        return accounts.add(uuid);
    }

    @Override
    public boolean deleteAccount(@NotNull UUID uuid) {
        if (!accountLifecycle) {
            return false;
        }
        points.remove(uuid);
        return accounts.remove(uuid);
    }

    @Override
    public boolean renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        return accountLifecycle && accounts.contains(uuid);
    }

    @Override
    public int look(@NotNull UUID uuid) {
        if (readsFail) {
            throw new PlayerPointsBackendException("simulated read failure for " + uuid, null);
        }
        return points.getOrDefault(uuid, 0);
    }

    @Override
    public boolean give(@NotNull UUID uuid, int amount) {
        if (changesVetoed) {
            return false;
        }
        points.merge(uuid, amount, Integer::sum);
        return true;
    }

    @Override
    public boolean take(@NotNull UUID uuid, int amount) {
        if (changesVetoed) {
            return false;
        }
        int current = points.getOrDefault(uuid, 0);
        if (current < amount) {
            return false;
        }
        points.put(uuid, current - amount);
        return true;
    }

    @Override
    public boolean set(@NotNull UUID uuid, int amount) {
        if (changesVetoed) {
            return false;
        }
        points.put(uuid, amount);
        return true;
    }

    @Override
    public boolean pay(@NotNull UUID from, @NotNull UUID to, int amount) {
        if (changesVetoed) {
            return false;
        }
        int fromBalance = points.getOrDefault(from, 0);
        if (fromBalance < amount) {
            return false;
        }
        points.put(from, fromBalance - amount);
        points.merge(to, amount, Integer::sum);
        return true;
    }
}
