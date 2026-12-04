package so.alaz.conduit.testing;

import so.alaz.conduit.api.economy.Economy;

class MockAtomicTransferConformanceTest extends AbstractAtomicTransferConformanceTest {

    private MockEconomy economy;

    @Override
    protected Economy createEconomy() {
        economy = MockEconomy.builder().withCurrency("coins", "$", 2).build();
        return economy;
    }

    @Override
    protected void failNextTransferBetweenLegs() {
        economy.failNextTransferBetweenLegs();
    }
}
