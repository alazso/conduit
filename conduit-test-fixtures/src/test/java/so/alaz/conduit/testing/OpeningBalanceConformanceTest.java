package so.alaz.conduit.testing;

import so.alaz.conduit.api.economy.Economy;

import java.math.BigDecimal;

/**
 * Runs the base suite on a mock whose new accounts open with a non-zero
 * balance.
 */
class OpeningBalanceConformanceTest extends AbstractEconomyConformanceTest {

    private static final BigDecimal OPENING = new BigDecimal("100.00");

    @Override
    protected Economy createEconomy() {
        return MockEconomy.builder().withCurrency("coins", "$", 2).openingBalance(OPENING).build();
    }

    @Override
    protected BigDecimal openingBalance() {
        return OPENING;
    }
}
