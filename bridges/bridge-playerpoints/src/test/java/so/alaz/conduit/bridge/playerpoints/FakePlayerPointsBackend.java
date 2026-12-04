package so.alaz.conduit.bridge.playerpoints;

import org.jetbrains.annotations.NotNull;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory {@link PlayerPointsBackend} for exercising the bridge translation
 * logic without a live PlayerPoints/server.
 *
 * <p>Like the production backend, every UUID has an account.
 */
class FakePlayerPointsBackend implements PlayerPointsBackend {

    private final ConcurrentMap<UUID, Integer> points = new ConcurrentHashMap<>();
    private volatile boolean changesVetoed;
    private volatile boolean readsFail;
    private final AtomicInteger hostCalls = new AtomicInteger();

    // Mirrors a player PlayerPoints knows: the account exists and holds zero points.
    void join(@NotNull UUID uuid) {
        points.putIfAbsent(uuid, 0);
    }

    // Mirrors a cancelled PlayerPoints change event: give, take, set and pay answer false.
    void vetoChanges() {
        this.changesVetoed = true;
    }

    void failReads() {
        this.readsFail = true;
    }

    // Counts every call of hasAccount, look, give, take, set and pay.
    int hostCalls() {
        return hostCalls.get();
    }

    @Override
    public boolean hasAccount(@NotNull UUID uuid) {
        hostCalls.incrementAndGet();
        return true;
    }

    @Override
    public int look(@NotNull UUID uuid) {
        hostCalls.incrementAndGet();
        if (readsFail) {
            throw new PlayerPointsBackendException("simulated read failure for " + uuid, null);
        }
        return points.getOrDefault(uuid, 0);
    }

    @Override
    public boolean give(@NotNull UUID uuid, int amount) {
        hostCalls.incrementAndGet();
        if (changesVetoed || overflows(points.getOrDefault(uuid, 0), amount)) {
            return false;
        }
        points.merge(uuid, amount, Integer::sum);
        return true;
    }

    @Override
    public boolean take(@NotNull UUID uuid, int amount) {
        hostCalls.incrementAndGet();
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
        hostCalls.incrementAndGet();
        if (changesVetoed) {
            return false;
        }
        points.put(uuid, amount);
        return true;
    }

    @Override
    public boolean pay(@NotNull UUID from, @NotNull UUID to, int amount) {
        hostCalls.incrementAndGet();
        if (changesVetoed) {
            return false;
        }
        int fromBalance = points.getOrDefault(from, 0);
        if (fromBalance < amount || overflows(points.getOrDefault(to, 0), amount)) {
            return false;
        }
        points.put(from, fromBalance - amount);
        points.merge(to, amount, Integer::sum);
        return true;
    }

    // Mirrors PlayerPoints 3.3.3, which refuses a credit whose int sum wraps negative.
    private static boolean overflows(int balance, int amount) {
        return balance + amount < 0;
    }
}
