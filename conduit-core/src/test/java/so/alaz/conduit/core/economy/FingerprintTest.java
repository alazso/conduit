package so.alaz.conduit.core.economy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.MutationRequest.Kind;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class FingerprintTest {

    private static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final Currency GEMS = new SimpleCurrency("gems", "gem", "gems", "G", 0, false);
    private static final UUID ALICE = UUID.randomUUID();
    private static final UUID BOB = UUID.randomUUID();
    private static final BigDecimal TEN = new BigDecimal("10.00");

    /**
     * Stored entries from which no fingerprint can be read.
     *
     * @param name    the defect
     * @param entries the entries
     */
    record Unreadable(String name, List<Transaction> entries) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Unreadable> unreadable() {
        return Stream.of(
                new Unreadable("three entries", List.of(entry(TransactionType.DEPOSIT, ALICE, COINS, TEN),
                        entry(TransactionType.DEPOSIT, BOB, COINS, TEN), entry(TransactionType.DEPOSIT, ALICE, COINS, TEN))),
                new Unreadable("two deposits", List.of(entry(TransactionType.DEPOSIT, ALICE, COINS, TEN),
                        entry(TransactionType.DEPOSIT, BOB, COINS, TEN))),
                new Unreadable("transfer legs on one account", List.of(entry(TransactionType.TRANSFER_OUT, ALICE, COINS, TEN),
                        entry(TransactionType.TRANSFER_IN, ALICE, COINS, TEN))),
                new Unreadable("transfer legs in two currencies", List.of(
                        entry(TransactionType.TRANSFER_OUT, ALICE, COINS, TEN),
                        entry(TransactionType.TRANSFER_IN, BOB, GEMS, TEN))),
                new Unreadable("entry without a target", List.of(entry(TransactionType.DEPOSIT, null, COINS, TEN))),
                new Unreadable("entry without a type", List.of(entry(null, ALICE, COINS, TEN))),
                new Unreadable("entry without a currency", List.of(entry(TransactionType.WITHDRAWAL, ALICE, null, TEN))));
    }

    @Test
    void request_fingerprint_excludes_reason_metadata_actor_and_caller() {
        UUID operationId = UUID.randomUUID();
        MutationRequest plain = new MutationRequest(Kind.TRANSFER, ALICE, BOB, TEN, COINS, operationId, null, null,
                Map.of(), CallerToken.ANONYMOUS);
        MutationRequest described = new MutationRequest(Kind.TRANSFER, ALICE, BOB, new BigDecimal("10.000"),
                new SimpleCurrency("coins", "Coin", "Coins", "c", 3, false), UUID.randomUUID(), UUID.randomUUID(),
                "sale", Map.of("shop", "north"), CallerToken.ANONYMOUS);

        assertThat(Fingerprint.of(described)).isEqualTo(Fingerprint.of(plain));
        assertThat(Fingerprint.of(plain))
                .isEqualTo(new Fingerprint(Kind.TRANSFER, ALICE, BOB, "coins", new BigDecimal("1E+1")));
    }

    @Test
    void transfer_is_read_from_both_legs_in_either_order() {
        Transaction out = entry(TransactionType.TRANSFER_OUT, ALICE, COINS, TEN);
        Transaction in = entry(TransactionType.TRANSFER_IN, BOB, COINS, new BigDecimal("10"));
        Fingerprint expected = new Fingerprint(Kind.TRANSFER, ALICE, BOB, "coins", TEN);

        assertThat(Fingerprint.of(success(List.of(out, in)))).contains(expected);
        assertThat(Fingerprint.of(success(List.of(in, out)))).contains(expected);
    }

    @Test
    void set_is_read_from_balance_after_of_the_ADMIN_SET_entry() {
        Transaction set = new Transaction(UUID.randomUUID(), TransactionType.ADMIN_SET, null, ALICE, COINS,
                new BigDecimal("75.00"), new BigDecimal("100.00"), new BigDecimal("25.00"), null, Map.of(), Instant.now());

        assertThat(Fingerprint.of(success(List.of(set))))
                .contains(new Fingerprint(Kind.SET, ALICE, null, "coins", new BigDecimal("25")));
    }

    @Test
    void system_side_entries_are_skipped() {
        Transaction opening = entry(TransactionType.SYSTEM, ALICE, COINS, new BigDecimal("100.00"));
        Transaction withdrawal = entry(TransactionType.WITHDRAWAL, ALICE, COINS, TEN);

        assertThat(Fingerprint.of(success(List.of(opening, withdrawal))))
                .contains(new Fingerprint(Kind.WITHDRAW, ALICE, null, "coins", TEN));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadable")
    void unreadable_entries_give_no_fingerprint(Unreadable stored) {
        assertThat(Fingerprint.of(success(stored.entries()))).isEmpty();
    }

    private static Transaction entry(TransactionType type, UUID target, Currency currency, BigDecimal amount) {
        return new Transaction(UUID.randomUUID(), type, null, target, currency, amount, BigDecimal.ZERO, amount, null,
                Map.of(), Instant.now());
    }

    private static EconomyResult.Success success(List<Transaction> entries) {
        return new EconomyResult.Success(ALICE, COINS, TEN, entries.get(0), entries, UUID.randomUUID(), true);
    }
}
