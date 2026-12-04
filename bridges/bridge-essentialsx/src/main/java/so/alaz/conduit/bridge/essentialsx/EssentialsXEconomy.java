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
 * change made there never interleave and neither overwrites the other. A change
 * another plugin makes on a different thread is not serialised by EssentialsX
 * itself and can still race with any writer. Changes of the bridge are also
 * serialised per account via {@link AccountLocks}; a transfer locks both
 * endpoints. {@link Capability#ECONOMY_OFFLINE_PLAYERS} is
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
 * setting that cannot be read is {@link EconomyResult.ProviderError}. A write
 * the host fails after it may have applied it is
 * {@link EconomyResult.Indeterminate}. A failed balance read completes the
 * future exceptionally.
 *
 * <p>A transfer is compensated, not atomic: the bridge writes the debit, then
 * the credit, and writes the debit back when the credit fails without having
 * been written. A transfer whose debit was written back is
 * {@link EconomyResult.ProviderError}. A transfer whose credit may have been
 * written, or whose debit could not be written back, is
 * {@link EconomyResult.Indeterminate}, and the bridge then leaves the balances
 * as they are. A completed transfer returns the {@code TRANSFER_OUT} and the
 * {@code TRANSFER_IN} entry, with the balances read and written under the locks
 * of both accounts.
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
        return "1.0.0";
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
            BigDecimal after = before.add(amount);
            try {
                backend.setBalance(uuid, after);
            } catch (RuntimeException failure) {
                return writeFailed("deposit to " + uuid, failure, null);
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
        return write(() -> locks.withLock(uuid, () -> {
            if (!backend.hasAccount(uuid)) {
                return new EconomyResult.AccountNotFound(uuid);
            }
            BigDecimal before = backend.balance(uuid);
            if (before.compareTo(amount) < 0) {
                return new EconomyResult.InsufficientFunds(before, amount, currency);
            }
            BigDecimal after = before.subtract(amount);
            try {
                backend.setBalance(uuid, after);
            } catch (RuntimeException failure) {
                return writeFailed("withdrawal from " + uuid, failure,
                        new EconomyResult.InsufficientFunds(before, amount, currency));
            }
            return success(uuid, after, txn(TransactionType.WITHDRAWAL, uuid, amount, before, after, reason));
        }));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return write(() -> locks.withLock(uuid, () -> {
            if (!backend.hasAccount(uuid)) {
                return new EconomyResult.AccountNotFound(uuid);
            }
            BigDecimal before = backend.balance(uuid);
            try {
                backend.setBalance(uuid, amount);
            } catch (RuntimeException failure) {
                return writeFailed("balance set for " + uuid, failure, null);
            }
            BigDecimal after = backend.balance(uuid);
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
            BigDecimal toBefore = backend.balance(to);
            BigDecimal toAfter = toBefore.add(amount);
            BigDecimal max;
            try {
                max = backend.maxBalance();
            } catch (RuntimeException failure) {
                return writeFailed("transfer credit to " + to, failure, null);
            }
            if (toAfter.compareTo(max) > 0) {
                return writeFailed("transfer credit to " + to, new EssentialsMaxMoneyException(
                        "max-money limit of " + max.toPlainString() + " refuses a balance of "
                                + toAfter.toPlainString() + " for " + to + "; no balance was changed", null), null);
            }
            BigDecimal fromAfter = fromBefore.subtract(amount);
            try {
                backend.setBalance(from, fromAfter);
            } catch (RuntimeException failure) {
                return writeFailed("transfer debit from " + from, failure,
                        new EconomyResult.InsufficientFunds(fromBefore, amount, currency));
            }
            try {
                backend.setBalance(to, toAfter);
            } catch (RuntimeException creditFailure) {
                return compensate(from, to, amount, fromBefore, toBefore, creditFailure);
            }
            Transaction out = txn(TransactionType.TRANSFER_OUT, from, amount, fromBefore, fromAfter, reason);
            Transaction in = txn(TransactionType.TRANSFER_IN, to, amount, toBefore, toAfter, reason);
            return new EconomyResult.Success(from, currency, fromAfter, out, List.of(out, in), null, false);
        }));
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
        try {
            backend.setBalance(from, fromBefore);
        } catch (RuntimeException restoreFailure) {
            creditFailure.addSuppressed(restoreFailure);
            return new EconomyResult.Indeterminate(null, "EssentialsX failed the " + credit
                    + " and writing back the debit from " + from + " failed too; " + from
                    + " may be short by " + amount + ": " + creditFailure.getMessage(), creditFailure);
        }
        return new EconomyResult.ProviderError("EssentialsX failed the " + credit + "; the debit from " + from
                + " was written back: " + creditFailure.getMessage(), creditFailure);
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
     * @param operation    the write, for the message
     * @param failure      what the backend threw
     * @param belowMinimum the answer to a write refused for the host minimum, or
     *                     {@code null} to answer it {@code Rejected} with
     *                     {@code essentialsx:min_money}
     */
    private static EconomyResult writeFailed(String operation, RuntimeException failure,
                                             @Nullable EconomyResult belowMinimum) {
        String refused = "EssentialsX refused the " + operation + ": " + failure.getMessage();
        return switch (failure) {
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
        return CompletableFuture.supplyAsync(work, writes);
    }

    private EconomyResult.Success success(UUID account, BigDecimal newBalance, @Nullable Transaction txn) {
        return new EconomyResult.Success(account, currency, newBalance, txn);
    }

    private Transaction txn(TransactionType type, UUID target, BigDecimal amount, BigDecimal before, BigDecimal after, @Nullable String reason) {
        return new Transaction(UUID.randomUUID(), type, null, target, currency, amount, before, after, reason, Map.of(), Instant.now());
    }
}
