package so.alaz.conduit.testing;

import so.alaz.conduit.api.economy.TransactionalEconomy;

class MockTransactionalEconomyConformanceTest extends AbstractTransactionalEconomyConformanceTest {

    private MockEconomy economy;

    @Override
    protected TransactionalEconomy createTransactionalEconomy() {
        economy = MockEconomy.builder().withCurrency("coins", "$", 2).withCurrency("gems", "G", 0).build();
        return economy;
    }

    @Override
    protected boolean failNextLookup() {
        economy.failNextLookup();
        return true;
    }
}
