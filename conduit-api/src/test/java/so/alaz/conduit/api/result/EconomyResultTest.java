package so.alaz.conduit.api.result;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EconomyResultTest {

    private static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final UUID ACCOUNT = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();

    private static Transaction entry(TransactionType type, UUID target) {
        return new Transaction(UUID.randomUUID(), type, null, target, COINS, new BigDecimal("5.00"),
                new BigDecimal("10.00"), new BigDecimal("5.00"), null, Map.of(), Instant.now());
    }

    private static List<EconomyResult> allCases() {
        return List.of(
                new EconomyResult.Success(ACCOUNT, COINS, BigDecimal.ONE, null),
                new EconomyResult.InsufficientFunds(BigDecimal.ONE, BigDecimal.TEN, COINS),
                new EconomyResult.AccountNotFound(ACCOUNT),
                new EconomyResult.CurrencyNotSupported(COINS),
                new EconomyResult.Rejected("veto"),
                new EconomyResult.Unsupported("idempotency"),
                new EconomyResult.ProviderError("down", null),
                new EconomyResult.Indeterminate(null, "unknown", null));
    }

    @Test
    void retained_success_constructor_fills_entries_from_transaction() {
        Transaction tx = entry(TransactionType.DEPOSIT, ACCOUNT);
        EconomyResult.Success success = new EconomyResult.Success(ACCOUNT, COINS, BigDecimal.ONE, tx);

        assertThat(success.transaction()).isSameAs(tx);
        assertThat(success.entries()).containsExactly(tx);
        assertThat(success.operationId()).isNull();
        assertThat(success.replayed()).isFalse();
    }

    @Test
    void retained_success_constructor_with_null_transaction_has_no_entries() {
        EconomyResult.Success success = new EconomyResult.Success(ACCOUNT, COINS, BigDecimal.ONE, null);

        assertThat(success.transaction()).isNull();
        assertThat(success.entries()).isEmpty();
        assertThat(success.operationId()).isNull();
        assertThat(success.replayed()).isFalse();
    }

    @Test
    void success_entries_are_an_immutable_copy() {
        Transaction out = entry(TransactionType.TRANSFER_OUT, ACCOUNT);
        Transaction in = entry(TransactionType.TRANSFER_IN, OTHER);
        List<Transaction> source = new ArrayList<>(List.of(out, in));
        UUID operationId = UUID.randomUUID();

        EconomyResult.Success success = new EconomyResult.Success(
                ACCOUNT, COINS, BigDecimal.ONE, out, source, operationId, true);
        source.clear();

        assertThat(success.entries()).containsExactly(out, in);
        assertThat(success.operationId()).isEqualTo(operationId);
        assertThat(success.replayed()).isTrue();
        assertThatThrownBy(() -> success.entries().add(in)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void success_transaction_must_equal_first_entry() {
        Transaction out = entry(TransactionType.TRANSFER_OUT, ACCOUNT);
        Transaction in = entry(TransactionType.TRANSFER_IN, OTHER);

        assertThatThrownBy(() -> new EconomyResult.Success(
                ACCOUNT, COINS, BigDecimal.ONE, in, List.of(out, in), null, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EconomyResult.Success(
                ACCOUNT, COINS, BigDecimal.ONE, out, List.of(), null, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void success_with_entries_and_null_transaction_is_refused() {
        Transaction out = entry(TransactionType.TRANSFER_OUT, ACCOUNT);

        assertThatThrownBy(() -> new EconomyResult.Success(
                ACCOUNT, COINS, BigDecimal.ONE, null, List.of(out), null, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retained_rejected_constructor_has_null_code() {
        EconomyResult.Rejected rejected = new EconomyResult.Rejected("blocked");

        assertThat(rejected.code()).isNull();
        assertThat(rejected.reason()).isEqualTo("blocked");
        assertThat(rejected).isEqualTo(new EconomyResult.Rejected(null, "blocked"));
    }

    @Test
    void rejected_constants_are_the_three_fixed_strings() {
        assertThat(EconomyResult.Rejected.INTERCEPTOR_VETO).isEqualTo("interceptor_veto");
        assertThat(EconomyResult.Rejected.PROVIDER_RETIRED).isEqualTo("provider_retired");
        assertThat(EconomyResult.Rejected.SHUTTING_DOWN).isEqualTo("shutting_down");
    }

    @Test
    void isSuccess_is_false_and_isIndeterminate_true_only_for_Indeterminate() {
        for (EconomyResult result : allCases()) {
            String name = result.getClass().getSimpleName();
            assertThat(result.isSuccess()).as(name).isEqualTo(result instanceof EconomyResult.Success);
            assertThat(result.isIndeterminate()).as(name).isEqualTo(result instanceof EconomyResult.Indeterminate);
        }
        assertThat(new EconomyResult.Unsupported("currency").isSuccess()).isFalse();
        assertThat(new EconomyResult.Indeterminate(UUID.randomUUID(), "unknown", null).isSuccess()).isFalse();
    }

    @Test
    void ifFailure_does_not_fire_for_Indeterminate() {
        AtomicInteger seen = new AtomicInteger();
        EconomyResult indeterminate = new EconomyResult.Indeterminate(UUID.randomUUID(), "timeout", null);

        assertThat(indeterminate.ifFailure(r -> seen.incrementAndGet())).isSameAs(indeterminate);
        assertThat(seen).hasValue(0);
    }

    @Test
    void ifIndeterminate_fires_only_for_Indeterminate() {
        for (EconomyResult result : allCases()) {
            AtomicInteger seen = new AtomicInteger();
            EconomyResult returned = result.ifIndeterminate(i -> {
                assertThat(i).isSameAs(result);
                seen.incrementAndGet();
            });
            assertThat(returned).isSameAs(result);
            assertThat(seen).as(result.getClass().getSimpleName())
                    .hasValue(result instanceof EconomyResult.Indeterminate ? 1 : 0);
        }
    }
}
