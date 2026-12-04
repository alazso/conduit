package so.alaz.conduit.testing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Shared behavioural conformance suite every {@link Economy} provider must pass.
 *
 * <p>Scope note: this suite verifies provider <em>domain behaviour</em> (credits,
 * debits, atomic transfers, result shapes). Synchronous amount validation
 * (null/negative/zero magnitude, scale overflow) is enforced at the Conduit
 * dispatch boundary, not by individual providers, and is covered by the core
 * dispatcher tests: providers may assume amounts are already validated.
 *
 * <p>The concurrency cases call the provider from several threads at once, so a
 * provider must be safe for concurrent callers to pass.
 *
 * <p>Two hooks adapt the suite to a provider. {@link #prepareAccount} makes an
 * account exist before a case funds or reads it, and {@link #openingBalance()}
 * states the balance a freshly prepared account holds.
 *
 * <p>The account lifecycle cases follow what the provider declares through its
 * answers. A case that needs a capability the provider declines is aborted
 * through a JUnit assumption: the cases about an account with no record need
 * {@link Economy#hasAccount(UUID)} to answer {@code false} for a fresh UUID,
 * the cases after a deletion need {@link Economy#deleteAccount(UUID)} to
 * succeed, and the first-credit cases need a deposit to an account with no
 * record to succeed.
 */
public abstract class AbstractEconomyConformanceTest {

    private static final int CONCURRENT_WORKERS = 8;
    private static final long CONCURRENCY_TIMEOUT_SECONDS = 30;
    private static final long MODEL_SEED = 20260305L;
    private static final int MODEL_ACCOUNTS = 6;
    private static final int MODEL_OPERATIONS = 3000;
    private static final BigDecimal EXACTNESS_CEILING = new BigDecimal("1000000000000000");

    private Economy economy;

    /**
     * @return a fresh provider instance with no pre-existing accounts
     */
    protected abstract Economy createEconomy();

    @BeforeEach
    void initProvider() {
        economy = createEconomy();
    }

    protected final Economy economy() {
        return economy;
    }

    /**
     * The balance, in the default currency, that an account holds right after
     * {@link #prepareAccount} on a fresh UUID.
     *
     * @return the opening balance; zero unless overridden
     */
    protected BigDecimal openingBalance() {
        return BigDecimal.ZERO;
    }

    /**
     * Make {@code account} exist on {@code economy} before a case funds or reads
     * it. The default calls {@link Economy#createAccount(UUID)} and accepts
     * {@link EconomyResult.Success} or {@link EconomyResult.Unsupported}. A
     * provider whose accounts appear another way, for example on a player's
     * first join, overrides this to create the account the way its host does.
     *
     * @param economy the provider under test
     * @param account a fresh account UUID
     */
    protected void prepareAccount(Economy economy, UUID account) {
        EconomyResult result = economy.createAccount(account).join();
        assertThat(result).as("createAccount(%s) while preparing the account", account)
                .isInstanceOfAny(EconomyResult.Success.class, EconomyResult.Unsupported.class);
    }

    protected final BigDecimal money(String value) {
        return new BigDecimal(value);
    }

    protected final void fund(UUID uuid, String amount) {
        prepareAccount(economy, uuid);
        economy.set(uuid, money(amount)).join();
    }

    protected final BigDecimal balanceOf(UUID uuid) {
        return economy.getBalance(uuid).join().amount();
    }

    @Test
    void mutations_return_nonnull_futures() {
        UUID uuid = UUID.randomUUID();
        assertThat(economy.deposit(uuid, money("1.00"))).isNotNull();
        assertThat(economy.getBalance(uuid)).isNotNull();
    }

    @Test
    void fresh_account_has_zero_balance() {
        UUID uuid = UUID.randomUUID();
        prepareAccount(economy, uuid);
        assertThat(balanceOf(uuid)).isEqualByComparingTo(openingBalance());
    }

    @Test
    void hasAccount_reflects_creation() {
        UUID uuid = UUID.randomUUID();
        prepareAccount(economy, uuid);
        assertThat(economy.hasAccount(uuid).join()).isTrue();
    }

    @Test
    void deleteAccount_at_zero_removes_the_account_or_is_Unsupported() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");

        EconomyResult result = economy.deleteAccount(uuid).join();

        assertThat(result).isInstanceOfAny(EconomyResult.Success.class, EconomyResult.Unsupported.class);
        if (result.isSuccess()) {
            assertThat(economy.hasAccount(uuid).join()).isFalse();
        }
    }

    @Test
    void deposit_credits_account() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        EconomyResult result = economy.deposit(uuid, money("50.00")).join();
        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(balanceOf(uuid)).isEqualByComparingTo("50.00");
    }

    @Test
    void withdraw_debits_account() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "100.00");
        EconomyResult result = economy.withdraw(uuid, money("30.00")).join();
        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(balanceOf(uuid)).isEqualByComparingTo("70.00");
    }

    @Test
    void withdraw_when_account_is_empty_returns_InsufficientFunds() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        EconomyResult result = economy.withdraw(uuid, money("10.00")).join();
        assertThat(result).isInstanceOf(EconomyResult.InsufficientFunds.class);
    }

    @Test
    void insufficientFunds_includes_balance_and_requested() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "5.00");
        EconomyResult result = economy.withdraw(uuid, money("10.00")).join();
        assertThat(result).isInstanceOfSatisfying(EconomyResult.InsufficientFunds.class, funds -> {
            assertThat(funds.balance()).isEqualByComparingTo("5.00");
            assertThat(funds.requested()).isEqualByComparingTo("10.00");
        });
    }

    @Test
    void set_overwrites_balance() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "100.00");
        economy.set(uuid, money("25.00")).join();
        assertThat(balanceOf(uuid)).isEqualByComparingTo("25.00");
    }

    @Test
    void transfer_credits_destination_and_debits_source() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "0.00");

        EconomyResult result = economy.transfer(from, to, money("40.00")).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(balanceOf(from)).isEqualByComparingTo("60.00");
        assertThat(balanceOf(to)).isEqualByComparingTo("40.00");
    }

    @Test
    void transfer_with_insufficient_source_does_not_debit() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "5.00");
        fund(to, "0.00");

        EconomyResult result = economy.transfer(from, to, money("40.00")).join();

        assertThat(result).isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertThat(balanceOf(from)).isEqualByComparingTo("5.00");
        assertThat(balanceOf(to)).isEqualByComparingTo("0.00");
    }

    @Test
    void renameAccount_of_a_record_succeeds_or_is_Unsupported() {
        UUID uuid = UUID.randomUUID();
        prepareAccount(economy, uuid);

        EconomyResult result = economy.renameAccount(uuid, "Renamed").join();

        assertThat(result).isInstanceOfAny(EconomyResult.Success.class, EconomyResult.Unsupported.class);
    }

    @Test
    void success_includes_newBalance_currency_and_transaction() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        EconomyResult result = economy.deposit(uuid, money("10.00")).join();
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.newBalance()).isEqualByComparingTo("10.00");
            assertThat(success.currency()).isEqualTo(economy.defaultCurrency());
            assertThat(success.transaction()).isNotNull();
        });
    }

    @Test
    void getBalances_returns_each_requested_account() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        fund(a, "10.00");
        fund(b, "20.00");

        Map<UUID, Balance> balances = economy.getBalances(List.of(a, b)).join();

        assertThat(balances).containsOnlyKeys(a, b);
        assertThat(balances.get(a).amount()).isEqualByComparingTo("10.00");
        assertThat(balances.get(b).amount()).isEqualByComparingTo("20.00");
    }

    @Test
    void transfer_to_the_same_account_is_refused_and_changes_nothing() {
        UUID account = UUID.randomUUID();
        fund(account, "100.00");

        assertRefused(() -> economy.transfer(account, account, money("10.00")).join());
        assertRefused(() -> economy.transfer(account, account, money("10.00"), "self").join());

        assertThat(balanceOf(account)).isEqualByComparingTo("100.00");
    }

    // --- Outcome classes, entries and exact amounts ---

    @Test
    void no_ProviderError_after_an_effect() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        fund(a, "100.00");
        fund(b, "5.00");
        BigDecimal huge = money("9999999999999");
        List<UUID> both = List.of(a, b);

        assertNoEffectUnlessCommitted("withdraw above the balance", both,
                () -> economy.withdraw(b, money("50.00")).join());
        assertNoEffectUnlessCommitted("transfer above the balance", both,
                () -> economy.transfer(b, a, money("50.00")).join());
        assertNoEffectUnlessCommitted("deposit of a very large amount", both,
                () -> economy.deposit(a, huge).join());
        assertNoEffectUnlessCommitted("set to a very large amount", both,
                () -> economy.set(b, huge.multiply(BigDecimal.TEN)).join());
        assertNoEffectUnlessCommitted("transfer of a very large amount", both,
                () -> economy.transfer(a, b, huge).join());
        assertNoEffectUnlessCommitted("deposit", both, () -> economy.deposit(b, money("1.00")).join());
        assertNoEffectUnlessCommitted("withdraw", both, () -> economy.withdraw(b, money("1.00")).join());
        assertNoEffectUnlessCommitted("transfer", both, () -> economy.transfer(a, b, money("1.00")).join());
        assertNoEffectUnlessCommitted("set", both, () -> economy.set(a, money("3.00")).join());
    }

    @Test
    void entries_consistent_with_balances() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        fund(a, "100.00");
        fund(b, "20.00");

        assertEntriesMatchBalances(TransactionType.DEPOSIT, a, null, money("15.00"),
                () -> economy.deposit(a, money("15.00")).join());
        assertEntriesMatchBalances(TransactionType.WITHDRAWAL, a, null, money("40.00"),
                () -> economy.withdraw(a, money("40.00")).join());
        assertEntriesMatchBalances(TransactionType.TRANSFER_OUT, a, b, money("25.00"),
                () -> economy.transfer(a, b, money("25.00")).join());
        assertEntriesMatchBalances(TransactionType.ADMIN_SET, b, null, null,
                () -> economy.set(b, money("8.00")).join());
    }

    @Test
    void set_yields_ADMIN_SET_entry_when_provider_can_state_before_and_after() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "100.00");

        EconomyResult result = economy.set(uuid, money("25.00")).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        List<Transaction> entries = ((EconomyResult.Success) result).entries();
        if (!entries.isEmpty()) {
            assertThat(entries).singleElement().satisfies(entry -> {
                assertThat(entry.type()).isEqualTo(TransactionType.ADMIN_SET);
                assertThat(entry.target()).isEqualTo(uuid);
                assertThat(entry.balanceBefore()).isEqualByComparingTo("100.00");
                assertThat(entry.balanceAfter()).isEqualByComparingTo("25.00");
            });
        }
    }

    @Test
    void exact_amount_stored_exactly() {
        int scale = economy.defaultCurrency().decimalPlaces();
        BigDecimal deposited = BigDecimal.valueOf(1234567, scale);
        BigDecimal withdrawn = BigDecimal.valueOf(7654, scale);
        BigDecimal set = BigDecimal.valueOf(9876543, scale);
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0");

        EconomyResult credit = economy.deposit(uuid, deposited).join();
        assertThat(credit).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.newBalance()).isEqualByComparingTo(deposited));
        assertThat(balanceOf(uuid)).isEqualByComparingTo(deposited);

        economy.withdraw(uuid, withdrawn).join();
        assertThat(balanceOf(uuid)).isEqualByComparingTo(deposited.subtract(withdrawn));

        economy.set(uuid, set).join();
        assertThat(balanceOf(uuid)).isEqualByComparingTo(set);

        if (scale >= 1) {
            economy.set(uuid, BigDecimal.ZERO).join();
            economy.deposit(uuid, BigDecimal.valueOf(1, 1)).join();
            EconomyResult second = economy.deposit(uuid, BigDecimal.valueOf(2, 1)).join();
            assertThat(second).as("the second of two fractional deposits").isInstanceOfSatisfying(
                    EconomyResult.Success.class, success -> assertThat(success.newBalance()).isEqualByComparingTo("0.3"));
            assertThat(balanceOf(uuid)).as("balance after depositing 0.1 and 0.2").isEqualByComparingTo("0.3");
        }

        BigDecimal sixteenDigits = BigDecimal.valueOf(9_999_999_999_999_999L, scale);
        if (sixteenDigits.compareTo(EXACTNESS_CEILING) <= 0) {
            BigDecimal before = balanceOf(uuid);
            EconomyResult wide = economy.set(uuid, sixteenDigits).join();
            if (wide instanceof EconomyResult.Rejected rejected) {
                assertThat(rejected.code()).as("code of a refused 16-digit balance")
                        .isNotNull().startsWith(economy.getName().toLowerCase(Locale.ROOT) + ":");
                assertThat(balanceOf(uuid)).isEqualByComparingTo(before);
            } else {
                assertThat(wide).as("set of a 16-digit balance").isInstanceOf(EconomyResult.Success.class);
                assertThat(balanceOf(uuid)).as("16-digit balance read back").isEqualByComparingTo(sixteenDigits);
            }
        }
    }

    private void assertNoEffectUnlessCommitted(String operation, List<UUID> accounts, Supplier<EconomyResult> call) {
        Map<UUID, BigDecimal> before = balances(accounts);
        EconomyResult result = call.get();
        if (result.isSuccess() || result.isIndeterminate()) {
            return;
        }
        Map<UUID, BigDecimal> after = balances(accounts);
        for (UUID account : accounts) {
            assertThat(after.get(account)).as("%s answered %s, so the balance of %s is unchanged",
                    operation, result.describe(), account).isEqualByComparingTo(before.get(account));
        }
    }

    private void assertEntriesMatchBalances(TransactionType type, UUID account, UUID counterparty,
                                            BigDecimal amount, Supplier<EconomyResult> call) {
        List<UUID> accounts = counterparty == null ? List.of(account) : List.of(account, counterparty);
        Map<UUID, BigDecimal> before = balances(accounts);
        EconomyResult result = call.get();
        Map<UUID, BigDecimal> after = balances(accounts);

        assertThat(result).as(type.name()).isInstanceOf(EconomyResult.Success.class);
        EconomyResult.Success success = (EconomyResult.Success) result;
        assertThat(success.account()).isEqualTo(account);
        assertThat(success.newBalance()).as("newBalance of %s", type).isEqualByComparingTo(after.get(account));
        if (success.entries().isEmpty()) {
            return;
        }
        assertThat(success.entries().get(0).type()).as("primary entry of %s", type).isEqualTo(type);
        assertThat(success.entries().get(0).target()).as("primary entry target of %s", type).isEqualTo(account);
        for (Transaction entry : success.entries()) {
            assertThat(accounts).as("target of a %s entry", entry.type()).contains(entry.target());
            assertThat(entry.currency().id()).isEqualTo(economy.defaultCurrency().id());
            assertThat(entry.balanceBefore()).as("balanceBefore of the %s entry", entry.type())
                    .isEqualByComparingTo(before.get(entry.target()));
            assertThat(entry.balanceAfter()).as("balanceAfter of the %s entry", entry.type())
                    .isEqualByComparingTo(after.get(entry.target()));
            if (amount != null) {
                assertThat(entry.amount()).as("amount of the %s entry", entry.type()).isEqualByComparingTo(amount);
                assertThat(entry.balanceAfter().subtract(entry.balanceBefore()).abs())
                        .as("balance change of the %s entry", entry.type()).isEqualByComparingTo(amount);
            }
        }
        if (type == TransactionType.TRANSFER_OUT && success.entries().size() > 1) {
            assertThat(success.entries()).extracting(Transaction::type)
                    .containsExactly(TransactionType.TRANSFER_OUT, TransactionType.TRANSFER_IN);
            assertThat(success.entries().get(1).target()).isEqualTo(counterparty);
        }
    }

    private Map<UUID, BigDecimal> balances(List<UUID> accounts) {
        Map<UUID, BigDecimal> balances = new HashMap<>();
        for (UUID account : accounts) {
            balances.put(account, balanceOf(account));
        }
        return balances;
    }

    // --- Account lifecycle ---

    @Test
    void lifecycle_decline_is_Unsupported_or_has_an_observable_effect() {
        UUID fresh = UUID.randomUUID();
        boolean existed = economy.hasAccount(fresh).join();
        EconomyResult created = economy.createAccount(fresh).join();
        if (created.isSuccess()) {
            assertThat(existed).as("createAccount answered Success for an account that already had a record")
                    .isFalse();
            assertThat(economy.hasAccount(fresh).join()).as("hasAccount after a successful createAccount").isTrue();
        }
        if (declaresContract11()) {
            if (existed) {
                assertDeclinedAsExisting(created, "createAccount for a UUID the provider already holds");
            } else {
                assertThat(created).as("createAccount for a new account")
                        .isInstanceOfAny(EconomyResult.Success.class, EconomyResult.Unsupported.class);
            }
        }

        UUID existing = UUID.randomUUID();
        prepareAccount(economy, existing);
        EconomyResult again = economy.createAccount(existing).join();
        assertThat(again).as("createAccount for an existing record").isNotInstanceOf(EconomyResult.Success.class);
        if (declaresContract11()) {
            assertDeclinedAsExisting(again, "createAccount for an existing record");
        }

        UUID nobody = UUID.randomUUID();
        if (!economy.hasAccount(nobody).join()) {
            assertThat(economy.renameAccount(nobody, "Nobody").join()).as("renameAccount with no record")
                    .isNotInstanceOf(EconomyResult.Success.class);
            assertThat(economy.deleteAccount(nobody).join()).as("deleteAccount with no record")
                    .isNotInstanceOf(EconomyResult.Success.class);
            assertThat(economy.hasAccount(nobody).join()).as("hasAccount after rename and delete with no record")
                    .isFalse();
        }
    }

    @Test
    void lifecycle_Success_has_the_fixed_shape() {
        UUID uuid = UUID.randomUUID();
        EconomyResult created = economy.createAccount(uuid).join();
        if (created instanceof EconomyResult.Success success) {
            assertLifecycleShape(success, uuid, openingBalance());
        } else {
            prepareAccount(economy, uuid);
        }

        economy.set(uuid, money("12.00")).join();
        if (economy.renameAccount(uuid, "Shape").join() instanceof EconomyResult.Success success) {
            assertLifecycleShape(success, uuid, money("12.00"));
        }

        economy.set(uuid, BigDecimal.ZERO).join();
        if (economy.deleteAccount(uuid).join() instanceof EconomyResult.Success success) {
            assertLifecycleShape(success, uuid, BigDecimal.ZERO);
        }
    }

    @Test
    void no_record_reads_zero() {
        UUID uuid = UUID.randomUUID();
        assumeNoRecord(uuid);

        assertThat(balanceOf(uuid)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(economy.hasAccount(uuid).join()).as("hasAccount after a balance read").isFalse();
    }

    @Test
    void debit_from_no_record_is_AccountNotFound() {
        UUID nobody = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        assumeNoRecord(nobody);
        fund(other, "10.00");

        assertThat(economy.withdraw(nobody, money("1.00")).join()).isInstanceOfSatisfying(
                EconomyResult.AccountNotFound.class, missing -> assertThat(missing.uuid()).isEqualTo(nobody));
        assertThat(economy.transfer(nobody, other, money("1.00")).join()).isInstanceOfSatisfying(
                EconomyResult.AccountNotFound.class, missing -> assertThat(missing.uuid()).isEqualTo(nobody));

        assertThat(economy.hasAccount(nobody).join()).isFalse();
        assertThat(balanceOf(other)).isEqualByComparingTo("10.00");
    }

    @Test
    void set_on_no_record_creates_it_on_a_first_credit_provider() {
        UUID probe = UUID.randomUUID();
        assumeNoRecord(probe);
        EconomyResult firstCredit = economy.deposit(probe, money("1.00")).join();
        assumeTrue(firstCredit.isSuccess(), "the provider does not create an account on a first credit");
        assertThat(economy.hasAccount(probe).join()).as("hasAccount after a first credit").isTrue();
        assertThat(balanceOf(probe)).as("balance after a first credit")
                .isEqualByComparingTo(openingBalance().add(money("1.00")));

        UUID target = UUID.randomUUID();
        assumeNoRecord(target);
        EconomyResult result = economy.set(target, money("7.00")).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(economy.hasAccount(target).join()).as("hasAccount after a first set").isTrue();
        assertThat(balanceOf(target)).isEqualByComparingTo("7.00");
    }

    @Test
    void delete_with_a_balance_is_Rejected_with_a_provider_code() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "10.00");

        EconomyResult result = economy.deleteAccount(uuid).join();

        assumeFalse(result instanceof EconomyResult.Unsupported, "the provider cannot delete accounts");
        String namespace = economy.getName().toLowerCase(Locale.ROOT) + ":";
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isNotNull().startsWith(namespace));
        assertThat(economy.hasAccount(uuid).join()).isTrue();
        assertThat(balanceOf(uuid)).isEqualByComparingTo("10.00");
    }

    /** The ways an account with no record becomes a record again. */
    private enum Recreation {
        CREATE_ACCOUNT, FIRST_CREDIT, FIRST_SET
    }

    @ParameterizedTest
    @EnumSource(Recreation.class)
    void re_creation_after_delete_does_not_grant_opening_again(Recreation way) {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        assumeTrue(economy.deleteAccount(uuid).join().isSuccess(), "the provider cannot delete accounts");

        switch (way) {
            case CREATE_ACCOUNT -> {
                EconomyResult result = economy.createAccount(uuid).join();
                assumeFalse(result instanceof EconomyResult.Unsupported, "the provider cannot create accounts");
                assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class,
                        success -> assertThat(success.newBalance()).isEqualByComparingTo(BigDecimal.ZERO));
                assertThat(balanceOf(uuid)).isEqualByComparingTo(BigDecimal.ZERO);
            }
            case FIRST_CREDIT -> {
                EconomyResult result = economy.deposit(uuid, money("5.00")).join();
                assumeFalse(result instanceof EconomyResult.AccountNotFound,
                        "the provider does not create an account on a first credit");
                assertThat(result).isInstanceOf(EconomyResult.Success.class);
                assertEntryStartsFromZero((EconomyResult.Success) result, TransactionType.DEPOSIT);
                assertThat(balanceOf(uuid)).isEqualByComparingTo("5.00");
            }
            case FIRST_SET -> {
                EconomyResult result = economy.set(uuid, money("7.00")).join();
                assumeFalse(result instanceof EconomyResult.AccountNotFound,
                        "the provider does not create an account on a first set");
                assertThat(result).isInstanceOf(EconomyResult.Success.class);
                assertEntryStartsFromZero((EconomyResult.Success) result, TransactionType.ADMIN_SET);
                assertThat(balanceOf(uuid)).isEqualByComparingTo("7.00");
            }
        }
        assertThat(economy.hasAccount(uuid).join()).as("hasAccount after re-creation").isTrue();
    }

    @Test
    void after_delete_hasAccount_is_false_and_account_in_none_of_the_three_sets() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        assumeTrue(economy.deleteAccount(uuid).join().isSuccess(), "the provider cannot delete accounts");

        assertThat(economy.hasAccount(uuid).join()).isFalse();
        assertThat(economy.accountsWithOwnerOf(uuid).join()).doesNotContain(uuid);
        assertThat(economy.accountsWithMembershipTo(uuid).join()).doesNotContain(uuid);
        assertThat(economy.accountsWithAccessTo(uuid).join()).doesNotContain(uuid);
        assertThat(balanceOf(uuid)).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void each_accountsWith_query_completes_normally_with_a_set() {
        UUID known = UUID.randomUUID();
        UUID unknown = UUID.randomUUID();
        prepareAccount(economy, known);

        for (UUID each : List.of(known, unknown)) {
            Set<UUID> owned = economy.accountsWithOwnerOf(each).join();
            Set<UUID> member = economy.accountsWithMembershipTo(each).join();
            Set<UUID> access = economy.accountsWithAccessTo(each).join();
            assertThat(owned).as("accountsWithOwnerOf(%s)", each).isNotNull();
            assertThat(member).as("accountsWithMembershipTo(%s)", each).isNotNull();
            assertThat(access).as("accountsWithAccessTo(%s)", each).isNotNull();
        }
    }

    private void assumeNoRecord(UUID uuid) {
        assumeFalse(economy.hasAccount(uuid).join(), "the provider holds a record for every account");
    }

    /**
     * Whether the provider's {@link Economy#requiredApiVersion()} is 1.1 or
     * later, which binds its {@code createAccount} answers to contract 1.1.
     */
    private boolean declaresContract11() {
        String[] parts = economy.requiredApiVersion().trim().split("\\.");
        int major = Integer.parseInt(parts[0]);
        int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        return major > 1 || (major == 1 && minor >= 1);
    }

    /**
     * A {@code createAccount} answer for an account the provider already holds:
     * {@code Unsupported}, or {@code Rejected} with the code
     * {@code <provider id>:account_exists}.
     */
    private void assertDeclinedAsExisting(EconomyResult result, String call) {
        assertThat(result).as(call).isInstanceOfAny(EconomyResult.Unsupported.class, EconomyResult.Rejected.class);
        if (result instanceof EconomyResult.Rejected rejected) {
            assertThat(rejected.code()).as("code of the Rejected answer to " + call)
                    .isEqualTo(economy.getName().toLowerCase(Locale.ROOT) + ":account_exists");
        }
    }

    private void assertLifecycleShape(EconomyResult.Success success, UUID account, BigDecimal balance) {
        assertThat(success.account()).isEqualTo(account);
        assertThat(success.currency().id()).isEqualTo(economy.defaultCurrency().id());
        assertThat(success.newBalance()).isEqualByComparingTo(balance);
        assertThat(success.transaction()).isNull();
        assertThat(success.entries()).isEmpty();
        assertThat(success.replayed()).isFalse();
    }

    private static void assertEntryStartsFromZero(EconomyResult.Success success, TransactionType type) {
        for (Transaction entry : success.entries()) {
            if (entry.type() == type) {
                assertThat(entry.balanceBefore()).as("balance before the %s entry of a re-created account", type)
                        .isEqualByComparingTo(BigDecimal.ZERO);
            }
        }
    }

    // --- Concurrency ---

    @Test
    void concurrent_withdrawals_never_overdraw() throws Exception {
        UUID account = UUID.randomUUID();
        fund(account, "100.00");
        BigDecimal ten = money("10.00");
        int attemptsPerWorker = 7;

        List<Callable<Integer>> workers = new ArrayList<>();
        for (int w = 0; w < CONCURRENT_WORKERS; w++) {
            workers.add(() -> {
                int successes = 0;
                for (int i = 0; i < attemptsPerWorker; i++) {
                    if (economy.withdraw(account, ten).join() instanceof EconomyResult.Success) {
                        successes++;
                    }
                }
                return successes;
            });
        }

        int successes = runTogether(workers).stream().mapToInt(Integer::intValue).sum();

        assertThat(successes).isEqualTo(10);
        assertThat(balanceOf(account)).isEqualByComparingTo("0.00");
    }

    @Test
    void concurrent_opposite_transfers_conserve_supply() throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        fund(a, "10000.00");
        fund(b, "10000.00");
        BigDecimal aToB = money("3.00");
        BigDecimal bToA = money("2.00");
        int transfersPerWorker = 200;

        List<Callable<Integer>> workers = new ArrayList<>();
        for (int w = 0; w < CONCURRENT_WORKERS; w++) {
            boolean forward = w % 2 == 0;
            workers.add(() -> {
                int successes = 0;
                for (int i = 0; i < transfersPerWorker; i++) {
                    EconomyResult result = forward
                            ? economy.transfer(a, b, aToB).join()
                            : economy.transfer(b, a, bToA).join();
                    if (result instanceof EconomyResult.Success) {
                        successes++;
                    }
                }
                return successes;
            });
        }

        List<Integer> successes = runTogether(workers);

        assertThat(successes).containsOnly(transfersPerWorker);
        // 800 transfers of 3.00 one way and 800 of 2.00 the other net 800.00 from a to b.
        assertThat(balanceOf(a)).isEqualByComparingTo("9200.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("10800.00");
    }

    @Test
    void random_operation_sequence_matches_reference_model() {
        Random random = new Random(MODEL_SEED);
        List<UUID> accounts = new ArrayList<>();
        Map<UUID, BigDecimal> model = new HashMap<>();
        for (int i = 0; i < MODEL_ACCOUNTS; i++) {
            UUID account = UUID.randomUUID();
            fund(account, "0.00");
            accounts.add(account);
            model.put(account, BigDecimal.ZERO);
        }

        for (int step = 0; step < MODEL_OPERATIONS; step++) {
            int index = random.nextInt(MODEL_ACCOUNTS);
            UUID account = accounts.get(index);
            BigDecimal amount = BigDecimal.valueOf(1 + random.nextInt(50));
            BigDecimal held = model.get(account);
            String operation;

            switch (random.nextInt(5)) {
                case 0 -> {
                    operation = "deposit " + amount + " onto " + held;
                    EconomyResult result = economy.deposit(account, amount).join();
                    assertThat(result).as("step %d: %s", step, operation).isInstanceOf(EconomyResult.Success.class);
                    model.put(account, held.add(amount));
                }
                case 1 -> {
                    operation = "withdraw " + amount + " from " + held;
                    EconomyResult result = economy.withdraw(account, amount).join();
                    if (held.compareTo(amount) >= 0) {
                        assertThat(result).as("step %d: %s", step, operation).isInstanceOf(EconomyResult.Success.class);
                        model.put(account, held.subtract(amount));
                    } else {
                        assertThat(result).as("step %d: %s", step, operation)
                                .isInstanceOf(EconomyResult.InsufficientFunds.class);
                    }
                }
                case 2 -> {
                    UUID other = accounts.get((index + 1 + random.nextInt(MODEL_ACCOUNTS - 1)) % MODEL_ACCOUNTS);
                    operation = "transfer " + amount + " from " + held;
                    EconomyResult result = economy.transfer(account, other, amount).join();
                    if (held.compareTo(amount) >= 0) {
                        assertThat(result).as("step %d: %s", step, operation).isInstanceOf(EconomyResult.Success.class);
                        model.put(account, held.subtract(amount));
                        model.put(other, model.get(other).add(amount));
                    } else {
                        assertThat(result).as("step %d: %s", step, operation)
                                .isInstanceOf(EconomyResult.InsufficientFunds.class);
                    }
                }
                case 3 -> {
                    BigDecimal absolute = BigDecimal.valueOf(random.nextInt(500));
                    operation = "set " + absolute;
                    EconomyResult result = economy.set(account, absolute).join();
                    assertThat(result).as("step %d: %s", step, operation).isInstanceOf(EconomyResult.Success.class);
                    model.put(account, absolute);
                }
                default -> {
                    operation = "self-transfer " + amount + " on " + held;
                    assertRefused(() -> economy.transfer(account, account, amount).join());
                }
            }

            for (UUID each : accounts) {
                assertThat(balanceOf(each)).as("step %d: %s", step, operation).isEqualByComparingTo(model.get(each));
            }
        }
    }

    static void assertRefused(Callable<EconomyResult> transfer) {
        EconomyResult result;
        try {
            result = transfer.call();
        } catch (IllegalArgumentException refused) {
            return;
        } catch (Exception unexpected) {
            throw new AssertionError("Expected a refusal, got " + unexpected, unexpected);
        }
        assertThat(result).isNotInstanceOf(EconomyResult.Success.class);
    }

    private static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            assertThat(ready.await(CONCURRENCY_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(CONCURRENCY_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
