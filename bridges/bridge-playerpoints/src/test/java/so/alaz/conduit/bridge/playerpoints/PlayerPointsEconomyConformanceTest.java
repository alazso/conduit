package so.alaz.conduit.bridge.playerpoints;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.testing.AbstractEconomyConformanceTest;

/**
 * Runs the shared Conduit economy conformance suite against the PlayerPoints
 * bridge, driven by an in-memory fake backend and a synchronous executor.
 *
 * <p>The suite creates, deletes and renames accounts through the provider, so it
 * runs against the fake's account-lifecycle mode. PlayerPoints itself supports
 * none of the three; {@link PlayerPointsEconomyLifecycleTest} covers the bridge
 * against a fake that mirrors it.
 */
class PlayerPointsEconomyConformanceTest extends AbstractEconomyConformanceTest {

    @Override
    protected Economy createEconomy() {
        return new PlayerPointsEconomy(FakePlayerPointsBackend.withAccountLifecycle(), Runnable::run);
    }
}
