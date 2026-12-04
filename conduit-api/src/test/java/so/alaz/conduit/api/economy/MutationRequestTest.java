package so.alaz.conduit.api.economy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.MutationRequest.Kind;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MutationRequestTest {

    private static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final UUID ACCOUNT = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final CallerToken CALLER = CallerToken.ANONYMOUS;

    private static MutationRequest request(Kind kind, UUID counterparty, BigDecimal amount) {
        return new MutationRequest(kind, ACCOUNT, counterparty, amount, COINS, null, null, null, Map.of(), CALLER);
    }

    @Test
    void counterparty_is_required_for_transfer() {
        assertThatThrownBy(() -> request(Kind.TRANSFER, null, BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class);

        MutationRequest transfer = request(Kind.TRANSFER, OTHER, BigDecimal.ONE);
        assertThat(transfer.counterparty()).isEqualTo(OTHER);
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"DEPOSIT", "WITHDRAW", "SET"})
    void counterparty_is_refused_for_other_kinds(Kind kind) {
        assertThatThrownBy(() -> request(kind, OTHER, BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(request(kind, null, BigDecimal.ONE).counterparty()).isNull();
    }

    @Test
    void self_transfer_cannot_be_constructed() {
        assertThatThrownBy(() -> request(Kind.TRANSFER, ACCOUNT, BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(Kind.TRANSFER, UUID.fromString(ACCOUNT.toString()), BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"DEPOSIT", "WITHDRAW", "TRANSFER"})
    void non_positive_amount_is_refused_for_deposit_withdraw_transfer(Kind kind) {
        UUID counterparty = kind == Kind.TRANSFER ? OTHER : null;

        assertThatThrownBy(() -> request(kind, counterparty, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(kind, counterparty, new BigDecimal("0.00")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(kind, counterparty, new BigDecimal("-1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(request(kind, counterparty, new BigDecimal("0.01")).amount()).isEqualByComparingTo("0.01");
    }

    @Test
    void set_accepts_zero_and_refuses_negative() {
        assertThat(request(Kind.SET, null, BigDecimal.ZERO).amount()).isEqualByComparingTo("0");
        assertThatThrownBy(() -> request(Kind.SET, null, new BigDecimal("-0.01")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void metadata_is_an_immutable_copy() {
        Map<String, String> source = new HashMap<>();
        source.put("shop", "diamonds");

        MutationRequest request = new MutationRequest(
                Kind.DEPOSIT, ACCOUNT, null, BigDecimal.ONE, COINS, null, null, null, source, CALLER);
        source.put("later", "ignored");

        assertThat(request.metadata()).containsExactly(Map.entry("shop", "diamonds"));
        assertThatThrownBy(() -> request.metadata().put("x", "y"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void reserved_key_is_refused() {
        assertThat(Transaction.NATIVE_TYPE_KEY).isEqualTo("conduit.native-type");

        Map<String, String> metadata = Map.of(Transaction.NATIVE_TYPE_KEY, "EXCHANGE_OUT");
        assertThatThrownBy(() -> new MutationRequest(
                Kind.DEPOSIT, ACCOUNT, null, BigDecimal.ONE, COINS, null, null, null, metadata, CALLER))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(Transaction.NATIVE_TYPE_KEY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"kind", "account", "amount", "currency", "metadata", "caller"})
    void null_required_component_throws_NPE(String component) {
        Kind kind = component.equals("kind") ? null : Kind.DEPOSIT;
        UUID account = component.equals("account") ? null : ACCOUNT;
        BigDecimal amount = component.equals("amount") ? null : BigDecimal.ONE;
        Currency currency = component.equals("currency") ? null : COINS;
        Map<String, String> metadata = component.equals("metadata") ? null : Map.of();
        CallerToken caller = component.equals("caller") ? null : CALLER;

        assertThatThrownBy(() -> new MutationRequest(
                kind, account, null, amount, currency, null, null, null, metadata, caller))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining(component);
    }

    @Test
    void constructor_accepts_over_scale_amounts() {
        MutationRequest request = request(Kind.WITHDRAW, null, new BigDecimal("1.23456789"));

        assertThat(request.amount()).isEqualTo(new BigDecimal("1.23456789"));
        assertThat(request(Kind.DEPOSIT, null, new BigDecimal("1E+30")).amount())
                .isEqualTo(new BigDecimal("1E+30"));
    }

    @Test
    void operationId_actor_and_reason_accept_null() {
        assertThatCode(() -> request(Kind.DEPOSIT, null, BigDecimal.ONE)).doesNotThrowAnyException();

        UUID operationId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MutationRequest keyed = new MutationRequest(
                Kind.TRANSFER, ACCOUNT, OTHER, BigDecimal.TEN, COINS, operationId, actor, "rent", Map.of(), CALLER);
        assertThat(keyed.operationId()).isEqualTo(operationId);
        assertThat(keyed.actor()).isEqualTo(actor);
        assertThat(keyed.reason()).isEqualTo("rent");

        MutationRequest plain = request(Kind.DEPOSIT, null, BigDecimal.ONE);
        assertThat(plain.operationId()).isNull();
        assertThat(plain.actor()).isNull();
        assertThat(plain.reason()).isNull();
    }
}
