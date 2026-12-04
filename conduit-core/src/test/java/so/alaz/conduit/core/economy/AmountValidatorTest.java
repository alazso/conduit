package so.alaz.conduit.core.economy;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AmountValidatorTest {

    private static final Currency TWO_DECIMALS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final Currency ZERO_DECIMALS = SimpleCurrency.ofDefault("points", "P", 0);
    private static final Set<String> MUTATIONS = Set.of("deposit", "withdraw", "set", "transfer");

    private final UUID alice = UUID.randomUUID();
    private final List<BigDecimal> providerAmounts = new ArrayList<>();

    @Test
    void trailing_zeros_accepted() {
        EconomyDispatcher dispatcher = dispatcher("coins", 2);

        EconomyResult result = dispatcher.deposit(alice, new BigDecimal("1.000")).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(providerAmounts).containsExactly(new BigDecimal("1.00"));
        assertThat(AmountValidator.validateMagnitude(new BigDecimal("1.000"), TWO_DECIMALS))
                .isEqualTo(new BigDecimal("1.00"));
        assertThat(AmountValidator.validateAbsolute(new BigDecimal("0.000"), TWO_DECIMALS))
                .isEqualTo(new BigDecimal("0.00"));
    }

    @Test
    void trailing_zeros_reach_the_provider_normalised_on_every_mutation() {
        EconomyDispatcher dispatcher = dispatcher("coins", 2);
        UUID bob = UUID.randomUUID();

        dispatcher.withdraw(alice, new BigDecimal("1.000")).join();
        dispatcher.set(alice, new BigDecimal("50.0000")).join();
        dispatcher.transfer(alice, bob, new BigDecimal("2.500")).join();

        assertThat(providerAmounts).containsExactly(
                new BigDecimal("1.00"), new BigDecimal("50.00"), new BigDecimal("2.50"));
    }

    @Test
    void amount_within_the_scale_is_passed_unchanged() {
        BigDecimal amount = new BigDecimal("1.5");

        assertThat(AmountValidator.validateMagnitude(amount, TWO_DECIMALS)).isSameAs(amount);
    }

    @Test
    void exponent_form_accepted() {
        BigDecimal thousand = new BigDecimal("1E+3");

        assertThat(AmountValidator.validateMagnitude(thousand, TWO_DECIMALS)).isEqualByComparingTo("1000");
        assertThat(AmountValidator.validateMagnitude(thousand, ZERO_DECIMALS)).isEqualByComparingTo("1000");
    }

    @Test
    void over_scale_refused() {
        assertThatThrownBy(() -> AmountValidator.validateMagnitude(new BigDecimal("1.001"), TWO_DECIMALS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scale 3");
        assertThatThrownBy(() -> AmountValidator.validateAbsolute(new BigDecimal("1.0010"), TWO_DECIMALS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scale 3");
        assertThatThrownBy(() -> dispatcher("coins", 2).deposit(alice, new BigDecimal("1.001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(providerAmounts).isEmpty();
    }

    @Test
    void amount_above_1e15_throws() {
        assertThatThrownBy(() -> AmountValidator.validateMagnitude(new BigDecimal("1E+30"), TWO_DECIMALS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1000000000000000")
                .hasMessageNotContaining("scale");
        assertThatThrownBy(() -> AmountValidator.validateAbsolute(new BigDecimal("1000000000000000.001"), TWO_DECIMALS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1000000000000000")
                .hasMessageNotContaining("scale");
        assertThat(AmountValidator.validateMagnitude(AmountValidator.MAX_TRANSACTION_AMOUNT, TWO_DECIMALS))
                .isEqualByComparingTo(AmountValidator.MAX_TRANSACTION_AMOUNT);
    }

    @Test
    void whole_value_with_zero_fraction_accepted_on_a_zero_decimal_currency() {
        EconomyDispatcher dispatcher = dispatcher("points", 0);

        EconomyResult result = dispatcher.deposit(alice, new BigDecimal("5.0")).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(providerAmounts).containsExactly(new BigDecimal("5"));
        assertThatThrownBy(() -> AmountValidator.validateMagnitude(new BigDecimal("5.5"), ZERO_DECIMALS))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private EconomyDispatcher dispatcher(String currencyId, int decimalPlaces) {
        MockEconomy backing = MockEconomy.builder()
                .withCurrency(currencyId, "$", decimalPlaces)
                .withAccount(alice, new BigDecimal("100"))
                .build();
        Economy recording = (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                new Class<?>[]{Economy.class}, (proxy, method, args) -> {
                    if (args != null && MUTATIONS.contains(method.getName())) {
                        for (Object arg : args) {
                            if (arg instanceof BigDecimal amount) {
                                providerAmounts.add(amount);
                            }
                        }
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        return new EconomyDispatcher(recording, new InterceptorBus(), new RecordingEventPublisher());
    }
}
