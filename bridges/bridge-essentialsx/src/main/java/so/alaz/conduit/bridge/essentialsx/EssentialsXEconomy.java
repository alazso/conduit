package so.alaz.conduit.bridge.essentialsx;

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
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Conduit {@link Economy} provider backed by EssentialsX.
 *
 * <p>EssentialsX is single-currency and exposes no first-class bank, history,
 * or idempotency API, so this bridge implements only the base economy contract.
 * EssentialsX operations are blocking, so every method is dispatched onto an
 * {@link Executor}: reads onto the read executor (an async worker in
 * production), balance changes onto the write executor.
 *
 * <p>EssentialsX has no transactional API and no atomic balance update, so each
 * balance change is a read-modify-write. EssentialsX applies its own changes
 * ({@code /pay}, {@code /eco}, and Vault consumers that call from the main
 * thread) on the server main thread, and in production the write executor is a
 * {@link HostThreadExecutor} on that thread, so a change of the bridge and a
 * change made there never interleave. A change of the bridge requested while
 * EssentialsX changes a balance, by a listener of its balance event, runs after
 * the write of EssentialsX. A change another plugin makes on a different thread
 * is not serialised by EssentialsX itself and can still race with any writer.
 * Changes of the bridge are also serialised per account via
 * {@link AccountLocks}; a transfer locks both endpoints. {@link Capability#ECONOMY_OFFLINE_PLAYERS} is
 * honoured for offline players that already have an EssentialsX account;
 * operations targeting a never-seen UUID resolve to
 * {@link EconomyResult.AccountNotFound} rather than throwing. The bridge never
 * creates an account: a credit or a set for a UUID the host does not know is
 * {@code AccountNotFound} too.
 *
 * <p>A write the host refuses before writing resolves to a result and leaves
 * the balance unchanged. A balance above {@code max-money} is
 * {@link EconomyResult.Rejected} with the code {@code essentialsx:max_money}, and a
 * write while the host economy is disabled is {@code Rejected} with
 * {@code essentialsx:economy_disabled}. A balance below {@code min-money}, or a negative
 * one without {@code essentials.eco.loan}, is
 * {@link EconomyResult.InsufficientFunds} for a withdrawal or a transfer debit
 * and {@code Rejected} with {@code essentialsx:min_money} for a deposit or a set. A host
 * setting that cannot be read is {@link EconomyResult.ProviderError}, and a
 * write for a UUID the host has no user for is
 * {@link EconomyResult.AccountNotFound}. A write the host fails after it may
 * have applied it is {@link EconomyResult.Indeterminate}. A failed balance read
 * completes the future exceptionally.
 *
 * <p>A listener of the EssentialsX balance event can change the balance that
 * EssentialsX writes, so the bridge reads every balance back after it writes
 * it. A balance change whose balance cannot be read back, and a deposit, a
 * withdrawal, a leg of a transfer or a debit written back whose balance reads
 * back other than requested, is {@link EconomyResult.Indeterminate}, and the
 * bridge leaves the balances as they are. A {@code set} reports the balance it
 * reads back. The balances and the entries of a {@link EconomyResult.Success}
 * are the ones read back.
 *
 * <p>A transfer is compensated, not atomic: the bridge writes the debit, reads
 * the recipient's balance, then writes the credit. It writes the debit back
 * when the recipient's balance cannot be read, and when the credit fails
 * without having been written. A transfer whose debit was written back and
 * reads back as before is {@link EconomyResult.ProviderError}, or
 * {@code AccountNotFound} when the host has no user for the recipient. A
 * transfer whose credit may have been written, or whose debit could not be
 * written back, is {@link EconomyResult.Indeterminate}, and the bridge then
 * leaves the balances as they are. A completed transfer returns the
 * {@code TRANSFER_OUT} and the {@code TRANSFER_IN} entry, with the balances
 * read under the locks of both accounts.
 *
 * <p>A balance change that the write executor refuses because the bridge is
 * shutting down is {@link EconomyResult.Rejected} with
 * {@link EconomyResult.Rejected#SHUTTING_DOWN} and changes nothing.
 *
 * <p>EssentialsX creates an account when a player first joins and has no call
 * to create, delete or name one, so {@link #createAccount(UUID)},
 * {@link #deleteAccount(UUID)} and {@link #renameAccount(UUID, String)} answer
 * {@link EconomyResult.Unsupported} without calling the host. The relationship
 * queries answer the account itself when the host knows it and an empty set
 * otherwise.
 */
public final class EssentialsXEconomy implements Economy {

    private static final String MAX_MONEY = "essentialsx:max_money";
    private static final String MIN_MONEY = "essentialsx:min_money";
    private static final String ECONOMY_DISABLED = "essentialsx:economy_disabled";

    private final EssentialsEconomyBackend backend;
    private final Executor reads;
    private final Executor writes;
    private final Currency currency;
    private final AccountLocks locks = new AccountLocks();

    /**
     * Create a bridge that runs reads and balance changes on one executor.
     *
     * @param backend  the EssentialsX seam
     * @param executor the executor every blocking call is dispatched onto
     */
    public EssentialsXEconomy(@NotNull EssentialsEconomyBackend backend, @NotNull Executor executor) {
        this(backend, executor, executor);
    }

    /**
     * @param backend the EssentialsX seam
     * @param reads   the executor balance and account reads are dispatched onto
     * @param writes  the executor balance changes are dispatched onto; a host
     *                change made on a thread other than the one this executor
     *                runs on can land between a read and a write of the bridge
     */
    public EssentialsXEconomy(@NotNull EssentialsEconomyBackend backend, @NotNull Executor reads,
                              @NotNull Executor writes) {
        this.backend = backend;
        this.reads = reads;
        this.writes = writes;
        this.currency = new SimpleCurrency("essentials", "money", "money",
                backend.currencySymbol(), backend.fractionalDigits(), true);
    }

    @Override
    public @NotNull String getName() {
        return "EssentialsX";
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
        return EnumSet.of(Capability.ECONOMY_OFFLINE_PLAYERS, Capability.ECONOMY_FRACTIONAL_BALANCES, Capability.ECONOMY_PREFLIGHT);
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
        return async(() -> new Balance(uuid, currency, backend.balance(uuid)));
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
        return async(() -> {
            if (!backend.hasAccount(uuid)) {
                return false;
            }
            BigDecimal after = backend.balance(uuid).add(amount);
            // EssentialsX refuses a negative balance below min-money or without the
            // essentials.eco.loan permission, and min-money is never above zero.
            return after.signum() >= 0 && after.compareTo(backend.maxBalance()) <= 0;
        });
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return async(() -> backend.balance(uuid).compareTo(amount) >= 0);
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
        return write(() -> locks.withLock(uuid, () -> {
            if (!backend.hasAccount(uuid)) {
                return new EconomyResult.AccountNotFound(uuid);
            }
            BigDecimal before = backend.balance(uuid);
            String operation = "deposit to " + uuid;
            try {
                backend.setBalance(uuid, before.add(amount));
            } catch (RuntimeException failure) {
                return writeFailed(uuid, operation, failure, null);
            }
            return readBack(uuid, before.add(amount), operation, after ->
                    success(uuid, after, txn(TransactionType.DEPOSIT, uuid, amount, before, after, reason)));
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
        return write(() -> locks.withLock(uuid, () -> {
            if (!backend.hasAccount(uuid)) {
                return new EconomyResult.AccountNotFound(uuid);
            }
            BigDecimal before = backend.balance(uuid);
            if (before.compareTo(amount) < 0) {
                return new EconomyResult.InsufficientFunds(before, amount, currency);
            }
            String operation = "withdrawal from " + uuid;
            try {
                backend.setBalance(uuid, before.subtract(amount));
            } catch (RuntimeException failure) {
                return writeFailed(uuid, operation, failure,
                        new EconomyResult.InsufficientFunds(before, amount, currency));
            }
            return readBack(uuid, before.subtract(amount), operation, after ->
                    success(uuid, after, txn(TransactionType.WITHDRAWAL, uuid, amount, before, after, reason)));
        }));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return write(() -> locks.withLock(uuid, () -> {
            if (!backend.hasAccount(uuid)) {
                return new EconomyResult.AccountNotFound(uuid);
            }
            BigDecimal before = backend.balance(uuid);
            String operation = "balance set for " + uuid;
            try {
                backend.setBalance(uuid, amount);
            } catch (RuntimeException failure) {
                return writeFailed(uuid, operation, failure, null);
            }
            return readBack(uuid, null, operation, after -> success(uuid, after,
                    txn(TransactionType.ADMIN_SET, uuid, after.subtract(before).abs(), before, after, null)));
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
        return write(() -> locks.withLocks(from, to, () -> {
            if (!backend.hasAccount(from)) {
                return new EconomyResult.AccountNotFound(from);
            }
            if (!backend.hasAccount(to)) {
                return new EconomyResult.AccountNotFound(to);
            }
            BigDecimal fromBefore = backend.balance(from);
            if (fromBefore.compareTo(amount) < 0) {
                return new EconomyResult.InsufficientFunds(fromBefore, amount, currency);
            }
            String creditLeg = "transfer credit to " + to;
            String debitLeg = "transfer debit from " + from;
            BigDecimal max;
            try {
                max = backend.maxBalance();
            } catch (RuntimeException failure) {
                return writeFailed(to, creditLeg, failure, null);
            }
            BigDecimal credited = backend.balance(to).add(amount);
            if (credited.compareTo(max) > 0) {
                return writeFailed(to, creditLeg, new EssentialsMaxMoneyException(
                        "max-money limit of " + max.toPlainString() + " refuses a balance of "
                                + credited.toPlainString() + " for " + to + "; no balance was changed", null), null);
            }
            try {
                backend.setBalance(from, fromBefore.subtract(amount));
            } catch (RuntimeException failure) {
                return writeFailed(from, debitLeg, failure,
                        new EconomyResult.InsufficientFunds(fromBefore, amount, currency));
            }
            return readBack(from, fromBefore.subtract(amount), debitLeg + "; nothing was credited",
                    fromAfter -> credit(from, to, amount, fromBefore, fromAfter, reason));
        }));
    }

    // Runs under the locks of both accounts, after the debit is written and read back.
    private EconomyResult credit(UUID from, UUID to, BigDecimal amount, BigDecimal fromBefore,
                                 BigDecimal fromAfter, @Nullable String reason) {
        BigDecimal toBefore;
        try {
            toBefore = backend.balance(to);
        } catch (RuntimeException readFailure) {
            return restoreDebit(from, to, amount, fromBefore,
                    "EssentialsX could not read the balance of " + to + " for the transfer credit", readFailure);
        }
        try {
            backend.setBalance(to, toBefore.add(amount));
        } catch (RuntimeException creditFailure) {
            return compensate(from, to, amount, fromBefore, toBefore, creditFailure);
        }
        return readBack(to, toBefore.add(amount), "transfer credit to " + to + "; the debit of " + amount
                + " from " + from + " was kept", toAfter -> {
            Transaction out = txn(TransactionType.TRANSFER_OUT, from, amount, fromBefore, fromAfter, reason);
            Transaction in = txn(TransactionType.TRANSFER_IN, to, amount, toBefore, toAfter, reason);
            return new EconomyResult.Success(from, currency, fromAfter, out, List.of(out, in), null, false);
        });
    }

    /**
     * Reads back a balance the bridge has just written. A balance that cannot be
     * read, and a balance other than a non-null {@code expected}, which a listener
     * of the EssentialsX balance event can cause, answer
     * {@link EconomyResult.Indeterminate}.
     */
    private EconomyResult readBack(UUID account, @Nullable BigDecimal expected, String operation,
                                   Function<BigDecimal, EconomyResult> written) {
        BigDecimal after;
        try {
            after = backend.balance(account);
        } catch (RuntimeException readFailure) {
            return new EconomyResult.Indeterminate(null, "EssentialsX wrote the " + operation
                    + ", and the balance could not be read back: " + readFailure.getMessage(), readFailure);
        }
        if (expected != null && after.compareTo(expected) != 0) {
            return new EconomyResult.Indeterminate(null, "A listener of the EssentialsX balance event changed the "
                    + operation + ": the balance of " + account + " reads " + after.toPlainString() + " instead of "
                    + expected.toPlainString(), null);
        }
        return written.apply(after);
    }

    /**
     * Answers a transfer whose debit is written and whose credit failed. The
     * debit is written back only when the credit was certainly not written: the
     * credit failed before writing, or a read of the recipient shows its balance
     * from before the transfer.
     */
    private EconomyResult compensate(UUID from, UUID to, BigDecimal amount, BigDecimal fromBefore,
                                     BigDecimal toBefore, RuntimeException creditFailure) {
        String credit = "transfer credit to " + to;
        if (!failedBeforeWriting(creditFailure)) {
            BigDecimal toNow;
            try {
                toNow = backend.balance(to);
            } catch (RuntimeException readFailure) {
                creditFailure.addSuppressed(readFailure);
                return kept(credit, from, amount, creditFailure);
            }
            if (toNow.compareTo(toBefore) != 0) {
                return kept(credit, from, amount, creditFailure);
            }
        }
        return restoreDebit(from, to, amount, fromBefore, "EssentialsX failed the " + credit, creditFailure);
    }

    /**
     * Writes back the debit of a transfer whose credit was not written, and
     * reads the source balance back. A restored balance that reads as it was
     * before the transfer is {@link EconomyResult.AccountNotFound} when the
     * host has no user for the recipient, otherwise
     * {@link EconomyResult.ProviderError}. A write-back that fails, and a
     * restored balance that cannot be read back or reads otherwise, is
     * {@link EconomyResult.Indeterminate}.
     *
     * @param failed  what failed, for the message
     * @param failure the failure of the credit or of the recipient read
     */
    private EconomyResult restoreDebit(UUID from, UUID to, BigDecimal amount, BigDecimal fromBefore,
                                       String failed, RuntimeException failure) {
        try {
            backend.setBalance(from, fromBefore);
        } catch (RuntimeException restoreFailure) {
            failure.addSuppressed(restoreFailure);
            return new EconomyResult.Indeterminate(null, failed + " and writing back the debit from " + from
                    + " failed too; " + from + " may be short by " + amount + ": " + failure.getMessage(), failure);
        }
        return readBack(from, fromBefore, "restored balance of " + from + " after the failed credit to " + to,
                _ -> failure instanceof EssentialsAccountMissingException
                        ? new EconomyResult.AccountNotFound(to)
                        : new EconomyResult.ProviderError(failed + "; the debit from " + from
                                + " was written back: " + failure.getMessage(), failure));
    }

    private static EconomyResult kept(String credit, UUID from, BigDecimal amount, RuntimeException creditFailure) {
        return new EconomyResult.Indeterminate(null, "EssentialsX failed the " + credit
                + " and may have applied it; the debit of " + amount + " from " + from + " was kept: "
                + creditFailure.getMessage(), creditFailure);
    }

    // A plain EssentialsBackendException and its refusal subclasses are thrown before anything is written.
    private static boolean failedBeforeWriting(RuntimeException failure) {
        return failure instanceof EssentialsBackendException && !(failure instanceof EssentialsWriteFailedException);
    }

    /**
     * Maps a failed balance write to a result.
     *
     * @param account      the account written
     * @param operation    the write, for the message
     * @param failure      what the backend threw
     * @param belowMinimum the answer to a write refused for the host minimum, or
     *                     {@code null} to answer it {@code Rejected} with
     *                     {@code essentialsx:min_money}
     */
    private static EconomyResult writeFailed(UUID account, String operation, RuntimeException failure,
                                             @Nullable EconomyResult belowMinimum) {
        String refused = "EssentialsX refused the " + operation + ": " + failure.getMessage();
        return switch (failure) {
            case EssentialsAccountMissingException _ -> new EconomyResult.AccountNotFound(account);
            case EssentialsMaxMoneyException _ -> new EconomyResult.Rejected(MAX_MONEY, refused);
            case EssentialsMinMoneyException _ -> belowMinimum != null
                    ? belowMinimum
                    : new EconomyResult.Rejected(MIN_MONEY, refused);
            case EssentialsEconomyDisabledException _ -> new EconomyResult.Rejected(ECONOMY_DISABLED, refused);
            case EssentialsWriteFailedException _ -> mayHaveApplied(operation, failure);
            case EssentialsBackendException _ -> new EconomyResult.ProviderError(
                    "EssentialsX failed the " + operation + " before writing: " + failure.getMessage(), failure);
            default -> mayHaveApplied(operation, failure);
        };
    }

    private static EconomyResult mayHaveApplied(String operation, Throwable failure) {
        return new EconomyResult.Indeterminate(null,
                "EssentialsX failed the " + operation + " and may have applied it: " + failure.getMessage(), failure);
    }

    private static CompletableFuture<EconomyResult> unsupported(String feature) {
        return CompletableFuture.completedFuture(new EconomyResult.Unsupported(feature));
    }

    private <T> CompletableFuture<T> async(Supplier<T> work) {
        return CompletableFuture.supplyAsync(work, reads);
    }

    private CompletableFuture<EconomyResult> write(Supplier<EconomyResult> work) {
        try {
            return CompletableFuture.supplyAsync(work, writes);
        } catch (RejectedExecutionException shutDown) {
            return CompletableFuture.completedFuture(new EconomyResult.Rejected(EconomyResult.Rejected.SHUTTING_DOWN,
                    "The EssentialsX bridge is shutting down; the balance change was not started"));
        }
    }

    private EconomyResult.Success success(UUID account, BigDecimal newBalance, @Nullable Transaction txn) {
        return new EconomyResult.Success(account, currency, newBalance, txn);
    }

    private Transaction txn(TransactionType type, UUID target, BigDecimal amount, BigDecimal before, BigDecimal after, @Nullable String reason) {
        return new Transaction(UUID.randomUUID(), type, null, target, currency, amount, before, after, reason, Map.of(), Instant.now());
    }
}
