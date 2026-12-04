package so.alaz.conduit.bridge.playerpoints;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.testing.AbstractEconomyConformanceTest;

import java.util.UUID;

/**
 * Runs the shared Conduit economy conformance suite against the PlayerPoints
 * bridge, driven by an in-memory fake backend and a synchronous executor.
 *
 * <p>The suite prepares each account as a player PlayerPoints knows, seeded on
 * the fake. Every UUID has an account on PlayerPoints and the bridge declines
 * account creation, deletion and rename, so the lifecycle cases that need an
 * account with no record or a deletion are aborted by the suite's assumptions;
 * {@link PlayerPointsEconomyLifecycleTest} covers the declines through the
 * dispatch layer.
 */
class PlayerPointsEconomyConformanceTest extends AbstractEconomyConformanceTest {

    private FakePlayerPointsBackend backend;

    @Override
    protected Economy createEconomy() {
        backend = new FakePlayerPointsBackend();
        return new PlayerPointsEconomy(backend, Runnable::run);
    }

    @Override
    protected void prepareAccount(Economy economy, UUID account) {
        backend.join(account);
    }
}
