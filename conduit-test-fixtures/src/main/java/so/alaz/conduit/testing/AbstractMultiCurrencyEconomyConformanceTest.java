package so.alaz.conduit.testing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Conformance suite for {@link MultiCurrencyEconomy} providers, covering
 * default-currency equivalence and unsupported-currency semantics.
 *
 * <p>{@link #openingBalance(Currency)} states the balance a freshly created
 * account holds in each currency; every balance a case expects is that
 * opening balance plus the case's own changes.
 */
public abstract class AbstractMultiCurrencyEconomyConformanceTest {

    private MultiCurrencyEconomy economy;

    /**
     * @return a fresh multi-currency provider
     */
    protected abstract MultiCurrencyEconomy createMultiCurrencyEconomy();

    /**
     * @return a supported, non-default currency the provider recognises
     */
    protected abstract Currency supportedNonDefaultCurrency();

    /**
     * @return a currency the provider does <em>not</em> support
     */
    protected abstract Currency unsupportedCurrency();

    /**
     * The balance in {@code currency} that an account holds right after
     * {@link MultiCurrencyEconomy#createAccount(UUID)} on a fresh UUID.
     *
     * @param currency a currency the provider supports
     * @return the opening balance; zero unless overridden
     */
    protected BigDecimal openingBalance(Currency currency) {
        return BigDecimal.ZERO;
    }

    @BeforeEach
    void initProvider() {
        economy = createMultiCurrencyEconomy();
    }

    private BigDecimal money(String value) {
        return new BigDecimal(value);
    }

    private BigDecimal opened(Currency currency, String change) {
        return openingBalance(currency).add(money(change));
    }

    @Test
    void supportedCurrencies_includes_default_and_secondary() {
        assertThat(economy.supportedCurrencies()).contains(economy.defaultCurrency(), supportedNonDefaultCurrency());
    }

    @Test
    void default_operations_are_equivalent_to_default_currency_overload() {
        UUID uuid = UUID.randomUUID();
        economy.createAccount(uuid).join();

        economy.deposit(uuid, money("15.00")).join();

        BigDecimal expected = opened(economy.defaultCurrency(), "15.00");
        assertThat(economy.getBalance(uuid).join().amount()).isEqualByComparingTo(expected);
        assertThat(economy.getBalance(uuid, economy.defaultCurrency()).join().amount()).isEqualByComparingTo(expected);
    }

    @Test
    void balances_are_tracked_per_currency() {
        UUID uuid = UUID.randomUUID();
        economy.createAccount(uuid).join();
        Currency secondary = supportedNonDefaultCurrency();

        economy.deposit(uuid, money("10.00"), economy.defaultCurrency()).join();
        economy.deposit(uuid, money("3.00"), secondary).join();

        assertThat(economy.getBalance(uuid, economy.defaultCurrency()).join().amount())
                .isEqualByComparingTo(opened(economy.defaultCurrency(), "10.00"));
        assertThat(economy.getBalance(uuid, secondary).join().amount())
                .isEqualByComparingTo(opened(secondary, "3.00"));
    }

    @Test
    void unsupported_currency_resolves_to_CurrencyNotSupported() {
        UUID uuid = UUID.randomUUID();
        economy.createAccount(uuid).join();

        EconomyResult result = economy.deposit(uuid, money("5.00"), unsupportedCurrency()).join();
        assertThat(result).isInstanceOf(EconomyResult.CurrencyNotSupported.class);
    }

    @Test
    void accountSupportsCurrency_reflects_support() {
        UUID uuid = UUID.randomUUID();
        economy.createAccount(uuid).join();

        assertThat(economy.accountSupportsCurrency(uuid, supportedNonDefaultCurrency()).join()).isTrue();
        assertThat(economy.accountSupportsCurrency(uuid, unsupportedCurrency()).join()).isFalse();
    }

    @Test
    void transfer_in_unsupported_currency_resolves_to_CurrencyNotSupported_without_debit() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        economy.createAccount(from).join();
        economy.createAccount(to).join();
        economy.deposit(from, money("50.00")).join();

        EconomyResult result = economy.transfer(from, to, money("5.00"), unsupportedCurrency()).join();

        assertThat(result).isInstanceOf(EconomyResult.CurrencyNotSupported.class);
        assertThat(economy.getBalance(from).join().amount())
                .isEqualByComparingTo(opened(economy.defaultCurrency(), "50.00"));
    }

    @Test
    void withdraw_in_unsupported_currency_resolves_to_CurrencyNotSupported() {
        UUID uuid = UUID.randomUUID();
        economy.createAccount(uuid).join();

        EconomyResult result = economy.withdraw(uuid, money("5.00"), unsupportedCurrency()).join();
        assertThat(result).isInstanceOf(EconomyResult.CurrencyNotSupported.class);
    }

    @Test
    void transfer_to_the_same_account_is_refused_and_changes_nothing() {
        UUID account = UUID.randomUUID();
        Currency currency = supportedNonDefaultCurrency();
        economy.createAccount(account).join();
        economy.deposit(account, money("50"), currency).join();

        AbstractEconomyConformanceTest.assertRefused(
                () -> economy.transfer(account, account, money("5"), currency).join());

        assertThat(economy.getBalance(account, currency).join().amount())
                .isEqualByComparingTo(opened(currency, "50"));
    }
}
