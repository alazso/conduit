package so.alaz.conduit.api.economy.support;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SuppressWarnings("removal")
class DeprecatedIdempotencyStoreTest {

    @Test
    void alias_replays_and_detects_mismatch() {
        IdempotencyStore store = new IdempotencyStore();
        UUID account = UUID.randomUUID();
        UUID op = UUID.randomUUID();
        AtomicInteger executions = new AtomicInteger();
        Object fp = IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("10"));
        EconomyResult ok = new EconomyResult.Success(account, SimpleCurrency.ofDefault("c", "$", 2), BigDecimal.ONE, null);

        EconomyResult refused = store.execute(account, op, fp, () -> {
            executions.incrementAndGet();
            return new EconomyResult.ProviderError("offline", null);
        });
        EconomyResult first = store.execute(account, op, fp, () -> {
            executions.incrementAndGet();
            return ok;
        });
        EconomyResult replay = store.execute(account, op, fp, () -> {
            executions.incrementAndGet();
            return ok;
        });

        assertThat(refused).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(first).isSameAs(ok);
        assertThat(replay).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(ok);
        });
        assertThat(executions.get()).isEqualTo(2);
        assertThat(store.size()).isEqualTo(1);
        assertThatThrownBy(() -> store.execute(account, op, IdempotencyStore.fingerprint("DEPOSIT", new BigDecimal("99")),
                () -> ok)).isInstanceOf(IdempotencyMismatchException.class);
        assertThat(executions.get()).isEqualTo(2);
    }
}
