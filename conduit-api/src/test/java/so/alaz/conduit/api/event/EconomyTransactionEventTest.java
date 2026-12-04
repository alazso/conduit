package so.alaz.conduit.api.event;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class EconomyTransactionEventTest {

    private static final Transaction TRANSACTION = new Transaction(UUID.randomUUID(), TransactionType.DEPOSIT, null,
            UUID.randomUUID(), SimpleCurrency.ofDefault("coins", "$", 2), BigDecimal.ONE, BigDecimal.ZERO,
            BigDecimal.ONE, null, Map.of(), Instant.now());

    @Test
    void two_argument_constructor_gives_null_operation_id() {
        EconomyTransactionEvent event = new EconomyTransactionEvent(TRANSACTION, CallerToken.ANONYMOUS);

        assertThat(event.getOperationId()).isNull();
        assertThat(event.getTransaction()).isSameAs(TRANSACTION);
        assertThat(event.getCaller()).isSameAs(CallerToken.ANONYMOUS);
        assertThat(event.isAsynchronous()).isTrue();
    }

    @Test
    void three_argument_constructor_keeps_the_id() {
        UUID operationId = UUID.randomUUID();

        EconomyTransactionEvent event = new EconomyTransactionEvent(TRANSACTION, CallerToken.ANONYMOUS, operationId);

        assertThat(event.getOperationId()).isEqualTo(operationId);
        assertThat(event.getTransaction()).isSameAs(TRANSACTION);
        assertThat(event.isAsynchronous()).isTrue();
    }
}
