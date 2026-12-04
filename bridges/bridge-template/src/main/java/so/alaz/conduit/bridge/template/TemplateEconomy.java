package so.alaz.conduit.bridge.template;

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
import java.util.concurrent.ConcurrentHashMap;

/**
 * Starter template for a Conduit economy bridge.
 *
 * <p>This reference implements the base {@link Economy} contract over a simple
 * in-memory store. Replace the storage calls with your backend, decide which
 * extension interfaces ({@code BankingEconomy}, {@code TransactionalEconomy},
 * {@code MultiCurrencyEconomy}) you can faithfully support, and validate against
 * the shared conformance suites in {@code conduit-test-fixtures}.
 *
 * <p>An account exists when the store holds a record for it.
 * {@link #createAccount(UUID)} creates one, and so does a first credit (a
 * deposit or the credit leg of a transfer) and a first set; the opening
 * balance is zero. A withdrawal or the debit leg of a transfer from an account
 * with no record answers {@link EconomyResult.AccountNotFound}.
 * {@code createAccount} for an existing record answers
 * {@link EconomyResult.Rejected} with the code {@code template:account_exists}.
 * {@link #deleteAccount(UUID)} succeeds only when the balance is zero and
 * otherwise answers {@code Rejected} with the code
 * {@code template:balance_not_zero}. The store keeps no display name, so
 * {@link #renameAccount(UUID, String)} answers {@link EconomyResult.Unsupported}.
 *
 * <p>Safe for concurrent callers: every operation that changes a balance or an
 * account record runs while holding the monitor of this instance, so no change
 * can land between the read and the write of another.
 */
public final class TemplateEconomy implements Economy {

    private final Currency currency = SimpleCurrency.ofDefault("template", "$", 2);
    private final Map<UUID, BigDecimal> balances = new ConcurrentHashMap<>();

    @Override
    public @NotNull String getName() {
        return "Template";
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
        return EnumSet.of(Capability.ECONOMY_OFFLINE_PLAYERS, Capability.ECONOMY_FRACTIONAL_BALANCES);
    }

    @Override
    public @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid) {
        return done(balances.containsKey(uuid));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) {
        if (balances.putIfAbsent(uuid, BigDecimal.ZERO) != null) {
            return done(new EconomyResult.Rejected("template:account_exists", "An account already exists for " + uuid));
        }
        return done(success(uuid, BigDecimal.ZERO, null));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) {
        BigDecimal balance = balances.get(uuid);
        if (balance == null) {
            return done(new EconomyResult.AccountNotFound(uuid));
        }
        if (balance.signum() != 0) {
            return done(new EconomyResult.Rejected("template:balance_not_zero",
                    "The account of " + uuid + " still holds a balance"));
        }
        balances.remove(uuid);
        return done(success(uuid, BigDecimal.ZERO, null));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        return done(new EconomyResult.Unsupported("account rename"));
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) {
        return done(new Balance(uuid, currency, balances.getOrDefault(uuid, BigDecimal.ZERO)));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) {
        return done(balances.containsKey(uuid) ? Set.of(uuid) : Set.of());
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) {
        return done(Set.of());
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) {
        return done(balances.containsKey(uuid) ? Set.of(uuid) : Set.of());
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return done(true);
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return done(balances.getOrDefault(uuid, BigDecimal.ZERO).compareTo(amount) >= 0);
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        BigDecimal before = balances.getOrDefault(uuid, BigDecimal.ZERO);
        BigDecimal after = before.add(amount);
        balances.put(uuid, after);
        return done(success(uuid, after, txn(TransactionType.DEPOSIT, uuid, amount, before, after)));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) {
        return deposit(uuid, amount);
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        BigDecimal before = balances.get(uuid);
        if (before == null) {
            return done(new EconomyResult.AccountNotFound(uuid));
        }
        if (before.compareTo(amount) < 0) {
            return done(new EconomyResult.InsufficientFunds(before, amount, currency));
        }
        BigDecimal after = before.subtract(amount);
        balances.put(uuid, after);
        return done(success(uuid, after, txn(TransactionType.WITHDRAWAL, uuid, amount, before, after)));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) {
        return withdraw(uuid, amount);
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        BigDecimal before = balances.getOrDefault(uuid, BigDecimal.ZERO);
        balances.put(uuid, amount);
        return done(success(uuid, amount,
                txn(TransactionType.ADMIN_SET, uuid, amount.subtract(before).abs(), before, amount)));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount) {
        if (from.equals(to)) {
            throw new IllegalArgumentException("Cannot transfer from an account to itself: " + from);
        }
        BigDecimal fromBefore = balances.get(from);
        if (fromBefore == null) {
            return done(new EconomyResult.AccountNotFound(from));
        }
        if (fromBefore.compareTo(amount) < 0) {
            return done(new EconomyResult.InsufficientFunds(fromBefore, amount, currency));
        }
        BigDecimal fromAfter = fromBefore.subtract(amount);
        BigDecimal toBefore = balances.getOrDefault(to, BigDecimal.ZERO);
        BigDecimal toAfter = toBefore.add(amount);
        balances.put(from, fromAfter);
        balances.put(to, toAfter);
        Transaction out = txn(TransactionType.TRANSFER_OUT, from, amount, fromBefore, fromAfter);
        Transaction in = txn(TransactionType.TRANSFER_IN, to, amount, toBefore, toAfter);
        return done(new EconomyResult.Success(from, currency, fromAfter, out, List.of(out, in), null, false));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull String reason) {
        return transfer(from, to, amount);
    }

    private EconomyResult.Success success(UUID account, BigDecimal newBalance, @Nullable Transaction txn) {
        return new EconomyResult.Success(account, currency, newBalance, txn);
    }

    private Transaction txn(TransactionType type, UUID target, BigDecimal amount, BigDecimal before, BigDecimal after) {
        return new Transaction(UUID.randomUUID(), type, null, target, currency, amount, before, after, null, Map.of(), Instant.now());
    }

    private static <T> CompletableFuture<T> done(T value) {
        return CompletableFuture.completedFuture(value);
    }
}
