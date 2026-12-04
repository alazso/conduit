package so.alaz.conduit.bridge.essentialsx;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.testing.AbstractEconomyConformanceTest;

import java.util.UUID;

/**
 * Runs the shared economy conformance suite against the EssentialsX bridge,
 * backed by an in-memory fake so the bridge's translation logic is validated
 * without a live server.
 *
 * <p>The suite prepares each account with a first join on the fake, as on a
 * live server. The bridge declines account creation, deletion and rename, so
 * the lifecycle cases that need them are aborted by the suite's assumptions;
 * {@link EssentialsXEconomyLifecycleTest} covers the declines through the
 * dispatch layer.
 */
class EssentialsXEconomyConformanceTest extends AbstractEconomyConformanceTest {

    private FakeEssentialsBackend backend;

    @Override
    protected Economy createEconomy() {
        backend = new FakeEssentialsBackend();
        return new EssentialsXEconomy(backend, Runnable::run);
    }

    @Override
    protected void prepareAccount(Economy economy, UUID account) {
        backend.join(account);
    }
}
