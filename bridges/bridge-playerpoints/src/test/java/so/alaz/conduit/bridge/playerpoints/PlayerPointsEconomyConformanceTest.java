package so.alaz.conduit.bridge.playerpoints;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.testing.AbstractEconomyConformanceTest;

import java.util.UUID;

/**
 * Runs the shared Conduit economy conformance suite against the PlayerPoints
 * bridge, driven by an in-memory fake backend and a synchronous executor.
 *
 * <p>The suite prepares each account as a player PlayerPoints knows, seeded on
 * the fake. It also creates, deletes and renames accounts through the provider,
 * so it runs against the fake's account-lifecycle mode. PlayerPoints itself
 * supports none of the three; {@link PlayerPointsEconomyLifecycleTest} covers
 * the bridge against a fake that mirrors it.
 */
class PlayerPointsEconomyConformanceTest extends AbstractEconomyConformanceTest {

    private FakePlayerPointsBackend backend;

    @Override
    protected Economy createEconomy() {
        backend = FakePlayerPointsBackend.withAccountLifecycle();
        return new PlayerPointsEconomy(backend, Runnable::run);
    }

    @Override
    protected void prepareAccount(Economy economy, UUID account) {
        backend.join(account);
    }
}
