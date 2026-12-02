package so.alaz.conduit.bridge.essentialsx;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.testing.AbstractEconomyConformanceTest;

/**
 * Runs the shared economy conformance suite against the EssentialsX bridge,
 * backed by an in-memory fake so the bridge's translation logic is validated
 * without a live server.
 *
 * <p>The suite creates, deletes and renames accounts through the provider, so it
 * runs against the fake's account-lifecycle mode. EssentialsX itself supports
 * none of the three; {@link EssentialsXEconomyLifecycleTest} covers the bridge
 * against a fake that mirrors it.
 */
class EssentialsXEconomyConformanceTest extends AbstractEconomyConformanceTest {

    @Override
    protected Economy createEconomy() {
        return new EssentialsXEconomy(FakeEssentialsBackend.withAccountLifecycle(), Runnable::run);
    }
}
