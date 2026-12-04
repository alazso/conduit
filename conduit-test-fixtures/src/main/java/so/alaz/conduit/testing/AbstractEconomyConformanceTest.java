package so.alaz.conduit.testing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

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
 */
public abstract class AbstractEconomyConformanceTest {

    private static final int CONCURRENT_WORKERS = 8;
    private static final long CONCURRENCY_TIMEOUT_SECONDS = 30;
    private static final long MODEL_SEED = 20260305L;
    private static final int MODEL_ACCOUNTS = 6;
    private static final int MODEL_OPERATIONS = 3000;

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
    void deleteAccount_removes_the_account() {
        UUID uuid = UUID.randomUUID();
        economy.createAccount(uuid).join();
        economy.deleteAccount(uuid).join();
        assertThat(economy.hasAccount(uuid).join()).isFalse();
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
    void renameAccount_succeeds() {
        UUID uuid = UUID.randomUUID();
        economy.createAccount(uuid).join();
        EconomyResult result = economy.renameAccount(uuid, "Renamed").join();
        assertThat(result).isInstanceOf(EconomyResult.Success.class);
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
