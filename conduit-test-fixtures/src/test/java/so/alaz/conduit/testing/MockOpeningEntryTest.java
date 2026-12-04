package so.alaz.conduit.testing;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class MockOpeningEntryTest {

    private static final BigDecimal OPENING = new BigDecimal("100.00");

    private final MockEconomy economy = MockEconomy.builder()
            .name("Mock")
            .withCurrency("coins", "$", 2)
            .openingBalance(OPENING)
            .build();

    private List<Transaction> history(UUID account) {
        return economy.getTransactionHistory(account, 100).join();
    }

    @Test
    void opening_grant_is_a_SYSTEM_entry_with_the_native_type_key() {
        UUID account = UUID.randomUUID();

        economy.createAccount(account).join();

        assertThat(history(account)).singleElement().satisfies(entry -> {
            assertThat(entry.type()).isEqualTo(TransactionType.SYSTEM);
            assertThat(entry.metadata()).containsEntry(Transaction.NATIVE_TYPE_KEY, MockEconomy.OPENING);
            assertThat(entry.target()).isEqualTo(account);
            assertThat(entry.amount()).isEqualByComparingTo(OPENING);
            assertThat(entry.balanceBefore()).isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(entry.balanceAfter()).isEqualByComparingTo(OPENING);
            assertThat(entry.actor()).isNull();
        });
    }

    @Test
    void first_set_writes_the_opening_entry_first_and_returns_only_the_ADMIN_SET_entry() {
        UUID account = UUID.randomUUID();

        EconomyResult result = economy.set(account, new BigDecimal("7.00")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success ->
                assertThat(success.entries()).singleElement().satisfies(entry -> {
                    assertThat(entry.type()).isEqualTo(TransactionType.ADMIN_SET);
                    assertThat(entry.balanceBefore()).isEqualByComparingTo(OPENING);
                    assertThat(entry.balanceAfter()).isEqualByComparingTo("7.00");
                }));
        assertThat(history(account)).extracting(Transaction::type)
                .containsExactly(TransactionType.ADMIN_SET, TransactionType.SYSTEM);
    }

    @Test
    void first_credit_of_a_transfer_grants_the_recipient_its_opening_balance() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        economy.createAccount(from).join();

        EconomyResult result = economy.transfer(from, to, new BigDecimal("10.00")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success ->
                assertThat(success.entries()).extracting(Transaction::type)
                        .containsExactly(TransactionType.TRANSFER_OUT, TransactionType.TRANSFER_IN));
        assertThat(economy.getBalance(to).join().amount()).isEqualByComparingTo("110.00");
        assertThat(history(to)).extracting(Transaction::type)
                .containsExactly(TransactionType.TRANSFER_IN, TransactionType.SYSTEM);
    }

    @Test
    void transfer_failing_between_legs_creates_no_recipient_record() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        economy.createAccount(from).join();

        economy.failNextTransferBetweenLegs();
        EconomyResult result = economy.transfer(from, to, new BigDecimal("10.00")).join();

        assertThat(result).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(economy.hasAccount(to).join()).isFalse();
        assertThat(history(to)).isEmpty();
        assertThat(history(from)).extracting(Transaction::type).containsExactly(TransactionType.SYSTEM);
        assertThat(economy.getBalance(from).join().amount()).isEqualByComparingTo(OPENING);
    }

    @Test
    void re_creation_after_delete_writes_no_second_opening_entry() {
        UUID account = UUID.randomUUID();
        economy.createAccount(account).join();
        deleteAtZero(account);

        assertThat(economy.createAccount(account).join()).isInstanceOf(EconomyResult.Success.class);
        deleteAtZero(account);
        assertThat(economy.deposit(account, new BigDecimal("5.00")).join()).isInstanceOf(EconomyResult.Success.class);
        deleteAtZero(account);
        assertThat(economy.set(account, new BigDecimal("3.00")).join()).isInstanceOf(EconomyResult.Success.class);

        assertThat(history(account)).filteredOn(entry -> entry.type() == TransactionType.SYSTEM).hasSize(1);
        assertThat(economy.getBalance(account).join().amount()).isEqualByComparingTo("3.00");
    }

    @Test
    void zero_opening_balance_writes_no_entry() {
        MockEconomy plain = MockEconomy.builder().withCurrency("coins", "$", 2).build();
        UUID account = UUID.randomUUID();

        plain.createAccount(account).join();

        assertThat(plain.getTransactionHistory(account, 10).join()).isEmpty();
        assertThat(plain.getBalance(account).join().amount()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void lifecycle_refusals_carry_the_provider_namespace() {
        UUID account = UUID.randomUUID();
        economy.createAccount(account).join();

        assertThat(economy.createAccount(account).join()).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo("mock:account_exists"));
        assertThat(economy.deleteAccount(account).join()).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo("mock:balance_not_zero"));
        assertThat(economy.renameAccount(UUID.randomUUID(), "Nobody").join())
                .isInstanceOf(EconomyResult.AccountNotFound.class);
    }

    @Test
    void seeded_account_receives_no_grant() {
        UUID account = UUID.randomUUID();
        MockEconomy seeded = MockEconomy.builder().withCurrency("coins", "$", 2).openingBalance(OPENING)
                .withAccount(account, new BigDecimal("5.00")).build();

        assertThat(seeded.hasAccount(account).join()).isTrue();
        assertThat(seeded.getBalance(account).join().amount()).isEqualByComparingTo("5.00");
        assertThat(seeded.getTransactionHistory(account, 10).join()).isEmpty();
    }

    private void deleteAtZero(UUID account) {
        economy.set(account, BigDecimal.ZERO).join();
        assertThat(economy.deleteAccount(account).join()).isInstanceOf(EconomyResult.Success.class);
        assertThat(economy.hasAccount(account).join()).isFalse();
    }
}
