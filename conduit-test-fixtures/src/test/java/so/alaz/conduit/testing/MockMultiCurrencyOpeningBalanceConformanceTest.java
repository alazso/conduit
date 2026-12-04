package so.alaz.conduit.testing;

import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;

import java.math.BigDecimal;

/**
 * Runs the multi-currency suite on a mock whose new accounts open with a
 * non-zero balance in the default currency and none in the other one.
 */
class MockMultiCurrencyOpeningBalanceConformanceTest extends AbstractMultiCurrencyEconomyConformanceTest {

    private static final BigDecimal OPENING = new BigDecimal("100.00");
    private static final Currency GOLD = new SimpleCurrency("gold", "gold", "gold", "G", 0, false);
    private static final Currency RUBIES = new SimpleCurrency("rubies", "ruby", "rubies", "R", 0, false);

    @Override
    protected MultiCurrencyEconomy createMultiCurrencyEconomy() {
        return MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withCurrency(GOLD)
                .openingBalance(OPENING)
                .build();
    }

    @Override
    protected BigDecimal openingBalance(Currency currency) {
        return "coins".equals(currency.id()) ? OPENING : BigDecimal.ZERO;
    }

    @Override
    protected Currency supportedNonDefaultCurrency() {
        return GOLD;
    }

    @Override
    protected Currency unsupportedCurrency() {
        return RUBIES;
    }
}
