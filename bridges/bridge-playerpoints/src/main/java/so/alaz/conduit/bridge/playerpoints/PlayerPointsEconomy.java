package so.alaz.conduit.bridge.playerpoints;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Conduit {@link Economy} provider backed by PlayerPoints.
 *
 * <p>PlayerPoints is a single, whole-number ("points") currency with no decimal
 * places, bank, history, or idempotency API, so this bridge implements only the
 * base economy contract and does not declare
 * {@link Capability#ECONOMY_FRACTIONAL_BALANCES}. It does not declare
 * {@link Capability#ECONOMY_PREFLIGHT} either: any plugin can cancel a
 * PlayerPoints change event, so no check can tell ahead of time whether a
 * deposit will be accepted. Conduit's dispatch layer rejects
 * any amount whose scale exceeds the currency's zero decimal places before it
 * reaches the bridge, so every amount here is a whole number.
 *
 * <p>PlayerPoints operations are blocking, so every method is dispatched onto the
 * supplied {@link Executor} (an async worker in production). Balance reads and
 * writes are a check-then-act pair serialized per account via {@link AccountLocks}
 * so concurrent operations cannot overdraw; transfers use PlayerPoints' native
 * {@code pay} and lock both endpoints. Deposits, withdrawals, and transfers
 * route through the native {@code give}/{@code take}/{@code pay} calls so other
 * plugins listening for PlayerPoints change events still observe them. The
 * locks order calls of the bridge only: PlayerPoints commands and other plugins
 * change points without them.
 *
 * <p>A transfer is not atomic across both accounts: PlayerPoints compensates a
 * failed credit itself, and that compensation can fail too. The bridge reads
 * both balances before {@code pay}. When {@code pay} answers {@code false} it
 * reads both again: both unchanged is {@link EconomyResult.ProviderError},
 * anything else is {@link EconomyResult.Indeterminate}. A {@code pay} that
 * throws is {@code Indeterminate}. A completed transfer returns the
 * {@code TRANSFER_OUT} entry, and the {@code TRANSFER_IN} entry too when the
 * recipient's balance read after {@code pay} is its balance read before plus
 * the amount; otherwise a change made outside the bridge landed in between and
 * the bridge cannot state the recipient side.
 *
 * <p>A listener of the PlayerPoints change event can change the amount that
 * PlayerPoints applies, and a change made outside the bridge can land between
 * the change and the read after it. A deposit, a withdrawal or the source side
 * of a transfer whose balance read after the change is not the balance read
 * before plus or minus the amount is {@link EconomyResult.Indeterminate}, and
 * the bridge leaves the points as they are.
 *
 * <p>Account existence follows the backend: with the live PlayerPoints API every
 * account exists implicitly (see {@link PlayerPointsBackendImpl}), so operations
 * against a never-seen UUID succeed rather than resolving to
 * {@link EconomyResult.AccountNotFound}.
 *
 * <p>A change PlayerPoints refuses (any plugin can cancel a PlayerPoints change
 * event) leaves the points unchanged and resolves to
 * {@link EconomyResult.Rejected} with the code
 * {@code playerpoints:give_refused}, {@code playerpoints:take_refused} or
 * {@code playerpoints:set_refused}. An amount that does not fit in an
 * {@code int}, and a deposit or transfer that would take the credited balance
 * above {@link Integer#MAX_VALUE}, is {@code Rejected} with
 * {@code playerpoints:out_of_range} before PlayerPoints is called. A change
 * made outside the bridge between that check and the call can still make
 * PlayerPoints refuse the credit, which then answers
 * {@code playerpoints:give_refused} for a deposit and follows the refused
 * {@code pay} rule above for a transfer. A deposit, withdrawal or set that
 * throws may have been applied and resolves to
 * {@link EconomyResult.Indeterminate}. An exception thrown by a backend balance
 * read completes the future exceptionally. The live
 * PlayerPoints API reports a failed database read as {@code 0} instead of
 * throwing (see {@link PlayerPointsBackendImpl}).
 *
 * <p>PlayerPoints has no call to create, delete or name an account, so
 * {@link #createAccount(UUID)}, {@link #deleteAccount(UUID)} and
 * {@link #renameAccount(UUID, String)} answer {@link EconomyResult.Unsupported}
 * without calling the host. The relationship queries answer the account itself
 * when the backend reports it as existing and an empty set otherwise.
 */
public final class PlayerPointsEconomy implements Economy {

    private static final String GIVE_REFUSED = "playerpoints:give_refused";
    private static final String TAKE_REFUSED = "playerpoints:take_refused";
    private static final String SET_REFUSED = "playerpoints:set_refused";
    private static final String OUT_OF_RANGE = "playerpoints:out_of_range";
    private static final BigDecimal MAX_POINTS = BigDecimal.valueOf(Integer.MAX_VALUE);

    private final PlayerPointsBackend backend;
    private final Executor executor;
    private final Currency currency = SimpleCurrency.ofDefault("playerpoints", "pts ", 0);
    private final AccountLocks locks = new AccountLocks();

    /**
     * @param backend  the PlayerPoints seam
     * @param executor the executor blocking calls are dispatched onto
     */
    public PlayerPointsEconomy(@NotNull PlayerPointsBackend backend, @NotNull Executor executor) {
        this.backend = backend;
        this.executor = executor;
    }

    @Override
    public @NotNull String getName() {
        return "PlayerPoints";
    }

    @Override
    public @NotNull Currency defaultCurrency() {
        return currency;
    }

    @Override
    public @NotNull String requiredApiVersion() {
        return "1.1";
    }

    @Override
    public @NotNull Set<Capability> capabilities() {
        return EnumSet.of(Capability.ECONOMY_OFFLINE_PLAYERS);
    }

    @Override
    public @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid) {
        return async(() -> backend.hasAccount(uuid));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) {
        return unsupported("account creation");
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) {
        return unsupported("account deletion");
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        return unsupported("account rename");
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) {
        return async(() -> new Balance(uuid, currency, balanceOf(uuid)));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) {
        return async(() -> backend.hasAccount(uuid) ? Set.of(uuid) : Set.of());
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) {
        return CompletableFuture.completedFuture(Set.of());
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) {
        return async(() -> backend.hasAccount(uuid) ? Set.of(uuid) : Set.of());
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return CompletableFuture.completedFuture(true);
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return async(() -> balanceOf(uuid).compareTo(amount) >= 0);
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return depositInternal(uuid, amount, null);
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) {
        return depositInternal(uuid, amount, reason);
    }

    private CompletableFuture<EconomyResult> depositInternal(UUID uuid, BigDecimal amount, @Nullable String reason) {
        return async(() -> locks.withLock(uuid, () -> {
            if (!backend.hasAccount(uuid)) {
                return new EconomyResult.AccountNotFound(uuid);
            }
            int points = toPoints(amount);
            if (points < 0) {
                return overflow(amount);
            }
            BigDecimal before = balanceOf(uuid);
            if (exceedsRange(before, amount)) {
                return overflowingBalance(uuid, before);
            }
            try {
                if (!backend.give(uuid, points)) {
                    return new EconomyResult.Rejected(GIVE_REFUSED, "PlayerPoints refused the deposit for " + uuid);
                }
            } catch (RuntimeException failure) {
                return mayHaveApplied("deposit for " + uuid, failure);
            }
            BigDecimal after = balanceOf(uuid);
            if (after.compareTo(before.add(amount)) != 0) {
                return changedAmount("deposit", uuid, after, before.add(amount));
            }
            return success(uuid, after, txn(TransactionType.DEPOSIT, uuid, amount, before, after, reason));
        }));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return withdrawInternal(uuid, amount, null);
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) {
        return withdrawInternal(uuid, amount, reason);
    }

    private CompletableFuture<EconomyResult> withdrawInternal(UUID uuid, BigDecimal amount, @Nullable String reason) {
        return async(() -> locks.withLock(uuid, () -> {
            if (!backend.hasAccount(uuid)) {
                return new EconomyResult.AccountNotFound(uuid);
            }
            int points = toPoints(amount);
            if (points < 0) {
                return overflow(amount);
            }
            BigDecimal before = balanceOf(uuid);
            if (before.compareTo(amount) < 0) {
                return new EconomyResult.InsufficientFunds(before, amount, currency);
            }
            try {
                if (!backend.take(uuid, points)) {
                    return new EconomyResult.Rejected(TAKE_REFUSED, "PlayerPoints refused the withdrawal for " + uuid);
                }
            } catch (RuntimeException failure) {
                return mayHaveApplied("withdrawal for " + uuid, failure);
            }
            BigDecimal after = balanceOf(uuid);
            if (after.compareTo(before.subtract(amount)) != 0) {
                return changedAmount("withdrawal", uuid, after, before.subtract(amount));
            }
            return success(uuid, after, txn(TransactionType.WITHDRAWAL, uuid, amount, before, after, reason));
        }));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return async(() -> locks.withLock(uuid, () -> {
            if (!backend.hasAccount(uuid)) {
                return new EconomyResult.AccountNotFound(uuid);
            }
            int points = toPoints(amount);
            if (points < 0) {
                return overflow(amount);
            }
            BigDecimal before = balanceOf(uuid);
            try {
                if (!backend.set(uuid, points)) {
                    return new EconomyResult.Rejected(SET_REFUSED, "PlayerPoints refused the balance set for " + uuid);
                }
            } catch (RuntimeException failure) {
                return mayHaveApplied("balance set for " + uuid, failure);
            }
            BigDecimal after = balanceOf(uuid);
            return success(uuid, after,
                    txn(TransactionType.ADMIN_SET, uuid, after.subtract(before).abs(), before, after, null));
        }));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount) {
        return transferInternal(from, to, amount, null);
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull String reason) {
        return transferInternal(from, to, amount, reason);
    }

    private CompletableFuture<EconomyResult> transferInternal(UUID from, UUID to, BigDecimal amount, @Nullable String reason) {
        if (from.equals(to)) {
            throw new IllegalArgumentException("Cannot transfer from an account to itself: " + from);
        }
        return async(() -> locks.withLocks(from, to, () -> {
            if (!backend.hasAccount(from)) {
                return new EconomyResult.AccountNotFound(from);
            }
            if (!backend.hasAccount(to)) {
                return new EconomyResult.AccountNotFound(to);
            }
            int points = toPoints(amount);
            if (points < 0) {
                return overflow(amount);
            }
            BigDecimal fromBefore = balanceOf(from);
            if (fromBefore.compareTo(amount) < 0) {
                return new EconomyResult.InsufficientFunds(fromBefore, amount, currency);
            }
            BigDecimal toBefore = balanceOf(to);
            if (exceedsRange(toBefore, amount)) {
                return overflowingBalance(to, toBefore);
            }
            String transfer = "transfer of " + amount.toPlainString() + " from " + from + " to " + to;
            // pay() is compensated by PlayerPoints, not atomic across both accounts.
            boolean paid;
            try {
                paid = backend.pay(from, to, points);
            } catch (RuntimeException failure) {
                return mayHaveApplied(transfer, failure);
            }
            if (!paid) {
                return refusedPay(transfer, from, to, fromBefore, toBefore);
            }
            BigDecimal fromAfter = balanceOf(from);
            if (fromAfter.compareTo(fromBefore.subtract(amount)) != 0) {
                return changedAmount("transfer", from, fromAfter, fromBefore.subtract(amount));
            }
            BigDecimal toAfter = balanceOf(to);
            Transaction out = txn(TransactionType.TRANSFER_OUT, from, amount, fromBefore, fromAfter, reason);
            if (toAfter.compareTo(toBefore.add(amount)) != 0) {
                return success(from, fromAfter, out);
            }
            Transaction in = txn(TransactionType.TRANSFER_IN, to, amount, toBefore, toAfter, reason);
            return new EconomyResult.Success(from, currency, fromAfter, out, List.of(out, in), null, false);
        }));
    }

    private EconomyResult refusedPay(String transfer, UUID from, UUID to, BigDecimal fromBefore, BigDecimal toBefore) {
        BigDecimal fromNow;
        BigDecimal toNow;
        try {
            fromNow = balanceOf(from);
            toNow = balanceOf(to);
        } catch (RuntimeException readFailure) {
            return new EconomyResult.Indeterminate(null, "PlayerPoints refused the " + transfer
                    + " and the balances could not be read back: " + readFailure.getMessage(), readFailure);
        }
        if (fromNow.compareTo(fromBefore) == 0 && toNow.compareTo(toBefore) == 0) {
            return new EconomyResult.ProviderError("PlayerPoints refused the " + transfer
                    + "; both balances are unchanged", null);
        }
        return new EconomyResult.Indeterminate(null, "PlayerPoints refused the " + transfer
                + " but a balance changed: " + from + " " + fromBefore.toPlainString() + " to "
                + fromNow.toPlainString() + ", " + to + " " + toBefore.toPlainString() + " to "
                + toNow.toPlainString(), null);
    }

    private BigDecimal balanceOf(UUID uuid) {
        return BigDecimal.valueOf(backend.look(uuid));
    }

    /**
     * @return the amount as whole points, or {@code -1} if it does not fit in an
     *         {@code int} (amounts are pre-validated to whole numbers by dispatch)
     */
    private static int toPoints(BigDecimal amount) {
        try {
            return amount.intValueExact();
        } catch (ArithmeticException overflow) {
            return -1;
        }
    }

    private static EconomyResult overflow(BigDecimal amount) {
        return new EconomyResult.Rejected(OUT_OF_RANGE,
                "PlayerPoints supports whole-number amounts up to " + Integer.MAX_VALUE + "; got " + amount.toPlainString());
    }

    /**
     * @return whether crediting {@code amount} to {@code balance} goes above
     *         {@link Integer#MAX_VALUE}, which PlayerPoints refuses
     */
    private static boolean exceedsRange(BigDecimal balance, BigDecimal amount) {
        return balance.add(amount).compareTo(MAX_POINTS) > 0;
    }

    private static EconomyResult overflowingBalance(UUID account, BigDecimal balance) {
        return new EconomyResult.Rejected(OUT_OF_RANGE, "PlayerPoints balances hold up to " + Integer.MAX_VALUE
                + "; " + account + " holds " + balance.toPlainString());
    }

    private static EconomyResult changedAmount(String operation, UUID account, BigDecimal actual, BigDecimal expected) {
        return new EconomyResult.Indeterminate(null, "PlayerPoints applied the " + operation + " but the balance of "
                + account + " reads " + actual.toPlainString() + " instead of " + expected.toPlainString(), null);
    }

    private static EconomyResult mayHaveApplied(String operation, RuntimeException failure) {
        return new EconomyResult.Indeterminate(null,
                "PlayerPoints failed the " + operation + " and may have applied it: " + failure.getMessage(), failure);
    }

    private static CompletableFuture<EconomyResult> unsupported(String feature) {
        return CompletableFuture.completedFuture(new EconomyResult.Unsupported(feature));
    }

    private <T> CompletableFuture<T> async(Supplier<T> work) {
        return CompletableFuture.supplyAsync(work, executor);
    }

    private EconomyResult.Success success(UUID account, BigDecimal newBalance, @Nullable Transaction txn) {
        return new EconomyResult.Success(account, currency, newBalance, txn);
    }

    private Transaction txn(TransactionType type, UUID target, BigDecimal amount, BigDecimal before, BigDecimal after, @Nullable String reason) {
        return new Transaction(UUID.randomUUID(), type, null, target, currency, amount, before, after, reason, Map.of(), Instant.now());
    }
}
