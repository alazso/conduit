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
 * live server. It also creates, deletes and renames accounts through the
 * provider, so it runs against the fake's account-lifecycle mode. EssentialsX
 * itself supports none of the three; {@link EssentialsXEconomyLifecycleTest}
 * covers the bridge against a fake that mirrors it.
 */
class EssentialsXEconomyConformanceTest extends AbstractEconomyConformanceTest {

    private FakeEssentialsBackend backend;

    @Override
    protected Economy createEconomy() {
        backend = FakeEssentialsBackend.withAccountLifecycle();
        return new EssentialsXEconomy(backend, Runnable::run);
    }

    @Override
    protected void prepareAccount(Economy economy, UUID account) {
        backend.join(account);
    }
}
