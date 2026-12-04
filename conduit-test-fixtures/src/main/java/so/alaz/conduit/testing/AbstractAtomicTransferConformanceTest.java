package so.alaz.conduit.testing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Conformance suite for providers that declare
 * {@link Capability#ECONOMY_ATOMIC_TRANSFER}: both legs of a transfer commit in
 * one provider transaction or neither does.
 *
 * <p>A provider that does not declare the flag fails
 * {@link #declares_the_atomic_flag()}; running this suite against it is a setup
 * error, not a case to skip.
 *
 * <p>The provider's test supplies {@link #failNextTransferBetweenLegs()}, which
 * makes the next transfer fail after its debit leg and before its credit leg
 * commits. {@link #prepareAccount} makes an account exist before a case funds
 * it. The cases call the provider directly, without a dispatch layer, so they
 * state at the provider what the dispatch layer turns into events: a transfer
 * {@link EconomyResult.Success} carries both entries of one commit and one
 * operation id.
 */
public abstract class AbstractAtomicTransferConformanceTest {

    private Economy economy;

    /**
     * @return a fresh provider instance with no pre-existing accounts
     */
    protected abstract Economy createEconomy();

    /**
     * Make the next transfer on the provider returned by the last
     * {@link #createEconomy()} fail after its debit leg is applied and before
     * its credit leg commits, for example by failing the storage write of the
     * credit leg. The provider then answers a non-success and leaves both
     * balances as they were.
     */
    protected abstract void failNextTransferBetweenLegs();

    /**
     * Make {@code account} exist on {@code economy} before a case funds it. The
     * default calls {@link Economy#createAccount(UUID)} and accepts
     * {@link EconomyResult.Success} or {@link EconomyResult.Unsupported}.
     *
     * @param economy the provider under test
     * @param account a fresh account UUID
     */
    protected void prepareAccount(Economy economy, UUID account) {
        EconomyResult result = economy.createAccount(account).join();
        assertThat(result).as("createAccount(%s) while preparing the account", account)
                .isInstanceOfAny(EconomyResult.Success.class, EconomyResult.Unsupported.class);
    }

    @BeforeEach
    void initProvider() {
        economy = createEconomy();
    }

    protected final Economy economy() {
        return economy;
    }

    private static BigDecimal money(String value) {
        return new BigDecimal(value);
    }

    private void fund(UUID account, String amount) {
        prepareAccount(economy, account);
        assertThat(economy.set(account, money(amount)).join()).as("funding %s", account)
                .isInstanceOf(EconomyResult.Success.class);
    }

    private BigDecimal balanceOf(UUID account) {
        return economy.getBalance(account).join().amount();
    }

    private List<Transaction> historyOf(UUID account) {
        return ((TransactionalEconomy) economy).getTransactionHistory(account, 1000).join();
    }

    @Test
    void declares_the_atomic_flag() {
        assertThat(economy.capabilities()).contains(Capability.ECONOMY_ATOMIC_TRANSFER);
        assertThat(economy.supports(Capability.ECONOMY_ATOMIC_TRANSFER)).isTrue();
    }

    @Test
    void injected_failure_between_legs_leaves_both_balances_unchanged() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "20.00");
        boolean histories = economy instanceof TransactionalEconomy;
        List<Transaction> fromHistory = histories ? historyOf(from) : List.of();
        List<Transaction> toHistory = histories ? historyOf(to) : List.of();

        failNextTransferBetweenLegs();
        EconomyResult result = economy.transfer(from, to, money("30.00")).join();

        assertThat(result).isNotInstanceOf(EconomyResult.Success.class);
        assertThat(balanceOf(from)).isEqualByComparingTo("100.00");
        assertThat(balanceOf(to)).isEqualByComparingTo("20.00");
        if (histories) {
            assertThat(historyOf(from)).isEqualTo(fromHistory);
            assertThat(historyOf(to)).isEqualTo(toHistory);
        }

        EconomyResult retry = economy.transfer(from, to, money("30.00")).join();
        assertThat(retry).as("the transfer after the injected failure").isInstanceOf(EconomyResult.Success.class);
        assertThat(balanceOf(from)).isEqualByComparingTo("70.00");
        assertThat(balanceOf(to)).isEqualByComparingTo("50.00");
    }

    @Test
    void entries_are_exactly_out_and_in_of_one_commit_with_consistent_balances() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "20.00");

        EconomyResult result = economy.transfer(from, to, money("30.00")).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        EconomyResult.Success success = (EconomyResult.Success) result;
        assertThat(success.account()).isEqualTo(from);
        assertThat(success.newBalance()).isEqualByComparingTo("70.00");
        assertThat(success.entries()).hasSize(2);
        assertThat(success.transaction()).isEqualTo(success.entries().get(0));

        Transaction out = success.entries().get(0);
        Transaction in = success.entries().get(1);
        assertLeg(out, TransactionType.TRANSFER_OUT, from, "100.00", "70.00");
        assertLeg(in, TransactionType.TRANSFER_IN, to, "20.00", "50.00");
        assertThat(in.currency().id()).isEqualTo(out.currency().id());
        assertThat(in.id()).isNotEqualTo(out.id());

        assertThat(balanceOf(from)).isEqualByComparingTo(out.balanceAfter());
        assertThat(balanceOf(to)).isEqualByComparingTo(in.balanceAfter());
    }

    @Test
    void entries_share_Success_operationId() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "0.00");

        EconomyResult plain = economy.transfer(from, to, money("10.00")).join();

        assertThat(plain).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.entries()).hasSize(2));

        if (economy instanceof TransactionalEconomy transactional) {
            UUID operationId = UUID.randomUUID();
            EconomyResult keyed = transactional.transferIdempotent(from, to, money("15.00"), operationId).join();

            assertThat(keyed).isInstanceOf(EconomyResult.Success.class);
            EconomyResult.Success success = (EconomyResult.Success) keyed;
            assertThat(success.operationId()).isEqualTo(operationId);
            assertThat(success.entries()).extracting(Transaction::type)
                    .containsExactly(TransactionType.TRANSFER_OUT, TransactionType.TRANSFER_IN);

            Optional<EconomyResult.Success> stored = transactional.findOperation(operationId).join();
            assertThat(stored).hasValueSatisfying(found -> {
                assertThat(found.operationId()).isEqualTo(operationId);
                assertThat(found.entries()).isEqualTo(success.entries());
            });
        }
    }

    private static void assertLeg(Transaction leg, TransactionType type, UUID target, String before, String after) {
        assertThat(leg.type()).isEqualTo(type);
        assertThat(leg.target()).isEqualTo(target);
        assertThat(leg.amount()).isEqualByComparingTo("30.00");
        assertThat(leg.balanceBefore()).as("balance before the %s entry", type).isEqualByComparingTo(before);
        assertThat(leg.balanceAfter()).as("balance after the %s entry", type).isEqualByComparingTo(after);
    }
}
