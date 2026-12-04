package so.alaz.conduit.testing;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.economy.support.AbstractEconomyProvider;
import so.alaz.conduit.api.economy.support.IdempotencyStore;
import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.model.AccountPermission;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionFilter;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.api.result.OperationResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory, fully-featured economy for tests. A native provider: it extends
 * {@link AbstractEconomyProvider}, serves every money mutation through
 * {@link #execute(MutationRequest)}, and implements {@link BankingEconomy},
 * {@link MultiCurrencyEconomy} and {@link TransactionalEconomy} so it can back
 * every conformance suite.
 *
 * <p>{@link #execute(MutationRequest)} serves deposit, withdraw, set and
 * transfer in every supported currency, matched by {@link Currency#id()}. A
 * request in a currency it does not support answers
 * {@link EconomyResult.CurrencyNotSupported}. Each recorded history entry
 * carries the request's actor, reason and metadata. A keyed request runs at
 * most once per {@code (account, operationId)} pair; a resubmission with the
 * same kind, counterparty, amount and currency returns the original result,
 * a success marked {@link EconomyResult.Success#replayed() replayed}, and one
 * with different parameters completes exceptionally with
 * {@link IdempotencyMismatchException}.
 *
 * <p>All operations complete synchronously (the returned futures are already
 * complete); tests {@code join()} them explicitly. Monetary values are
 * {@link BigDecimal} throughout, with no {@code double} anywhere.
 *
 * <p>Safe for concurrent callers: every operation that reads or writes balance,
 * ledger, idempotency or bank state runs under one monitor, so each operation is
 * atomic with respect to all others.
 */
public final class MockEconomy extends AbstractEconomyProvider
        implements BankingEconomy, MultiCurrencyEconomy, TransactionalEconomy {

    private static final UUID NIL = new UUID(0L, 0L);

    private final Map<String, Currency> currencies;

    private final Map<UUID, Map<String, BigDecimal>> balances = new ConcurrentHashMap<>();
    private final Map<UUID, String> names = new ConcurrentHashMap<>();
    private final Map<UUID, List<Transaction>> history = new ConcurrentHashMap<>();
    private final IdempotencyStore idempotency = new IdempotencyStore();
    private final Map<String, Bank> banks = new ConcurrentHashMap<>();

    private MockEconomy(Builder builder) {
        super(builder.name, builder.defaultCurrency, builder.capabilities);
        this.currencies = Map.copyOf(builder.currencies);
        builder.seededAccounts.forEach((uuid, amount) -> {
            Map<String, BigDecimal> acct = new ConcurrentHashMap<>();
            acct.put(defaultCurrency().id(), amount);
            balances.put(uuid, acct);
        });
    }

    public static @NotNull Builder builder() {
        return new Builder();
    }

    // --- Base economy ---

    @Override
    public synchronized @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid) {
        return done(balances.containsKey(uuid));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) {
        balances.computeIfAbsent(uuid, k -> defaultAccount());
        return done(success(uuid, balanceOf(uuid, defaultCurrency()), null));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) {
        if (!balances.containsKey(uuid)) {
            return done(new EconomyResult.AccountNotFound(uuid));
        }
        BigDecimal last = balanceOf(uuid, defaultCurrency());
        balances.remove(uuid);
        names.remove(uuid);
        return done(success(uuid, last, null));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        ensure(uuid);
        names.put(uuid, newName);
        return done(success(uuid, balanceOf(uuid, defaultCurrency()), null));
    }

    @Override
    public synchronized @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) {
        return done(balances.containsKey(uuid) ? Set.of(uuid) : Set.of());
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) {
        return done(Set.of());
    }

    @Override
    public synchronized @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) {
        return done(balances.containsKey(uuid) ? Set.of(uuid) : Set.of());
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) {
        return getBalance(uuid, defaultCurrency());
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return done(true);
    }

    @Override
    public synchronized @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return done(balanceOf(uuid, defaultCurrency()).compareTo(amount) >= 0);
    }

    // --- Mutations ---

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> execute(@NotNull MutationRequest request) {
        UUID operationId = request.operationId();
        if (operationId == null) {
            return done(apply(request));
        }
        Object fingerprint = IdempotencyStore.fingerprint(request.kind(), String.valueOf(request.counterparty()),
                request.amount().stripTrailingZeros(), request.currency().id());
        AtomicBoolean fresh = new AtomicBoolean();
        EconomyResult result;
        try {
            result = idempotency.execute(request.account(), operationId, fingerprint, () -> {
                fresh.set(true);
                return apply(request);
            });
        } catch (IdempotencyMismatchException e) {
            return CompletableFuture.failedFuture(e);
        }
        return done(fresh.get() ? result : replayed(result));
    }

    private static EconomyResult replayed(EconomyResult stored) {
        if (!(stored instanceof EconomyResult.Success success)) {
            return stored;
        }
        return new EconomyResult.Success(success.account(), success.currency(), success.newBalance(),
                success.transaction(), success.entries(), success.operationId(), true);
    }

    private EconomyResult apply(MutationRequest request) {
        Currency currency = currencies.get(request.currency().id());
        if (currency == null) {
            return new EconomyResult.CurrencyNotSupported(request.currency());
        }
        return switch (request.kind()) {
            case DEPOSIT -> credit(request, currency);
            case WITHDRAW -> debit(request, currency);
            case SET -> overwrite(request, currency);
            case TRANSFER -> move(request, currency);
        };
    }

    private EconomyResult credit(MutationRequest request, Currency currency) {
        UUID account = request.account();
        ensure(account);
        BigDecimal before = balanceOf(account, currency);
        BigDecimal after = before.add(request.amount());
        balances.get(account).put(currency.id(), after);
        Transaction txn = record(request, TransactionType.DEPOSIT, account, currency, request.amount(), before, after);
        return committed(request, currency, after, List.of(txn));
    }

    private EconomyResult debit(MutationRequest request, Currency currency) {
        UUID account = request.account();
        ensure(account);
        BigDecimal before = balanceOf(account, currency);
        if (before.compareTo(request.amount()) < 0) {
            return new EconomyResult.InsufficientFunds(before, request.amount(), currency);
        }
        BigDecimal after = before.subtract(request.amount());
        balances.get(account).put(currency.id(), after);
        Transaction txn = record(request, TransactionType.WITHDRAWAL, account, currency, request.amount(), before, after);
        return committed(request, currency, after, List.of(txn));
    }

    private EconomyResult overwrite(MutationRequest request, Currency currency) {
        UUID account = request.account();
        ensure(account);
        BigDecimal before = balanceOf(account, currency);
        BigDecimal after = request.amount();
        balances.get(account).put(currency.id(), after);
        Transaction txn = record(request, TransactionType.ADMIN_SET, account, currency, after.subtract(before).abs(),
                before, after);
        return committed(request, currency, after, List.of(txn));
    }

    private EconomyResult move(MutationRequest request, Currency currency) {
        UUID from = request.account();
        UUID to = Objects.requireNonNull(request.counterparty());
        BigDecimal amount = request.amount();
        ensure(from);
        ensure(to);
        BigDecimal fromBefore = balanceOf(from, currency);
        if (fromBefore.compareTo(amount) < 0) {
            return new EconomyResult.InsufficientFunds(fromBefore, amount, currency);
        }
        BigDecimal fromAfter = fromBefore.subtract(amount);
        BigDecimal toBefore = balanceOf(to, currency);
        BigDecimal toAfter = toBefore.add(amount);
        balances.get(from).put(currency.id(), fromAfter);
        balances.get(to).put(currency.id(), toAfter);
        Transaction out = record(request, TransactionType.TRANSFER_OUT, from, currency, amount, fromBefore, fromAfter);
        Transaction in = record(request, TransactionType.TRANSFER_IN, to, currency, amount, toBefore, toAfter);
        return committed(request, currency, fromAfter, List.of(out, in));
    }

    // --- Multi-currency ---

    @Override
    public @NotNull Set<Currency> supportedCurrencies() {
        return Set.copyOf(currencies.values());
    }

    @Override
    public @NotNull CompletableFuture<Boolean> accountSupportsCurrency(@NotNull UUID uuid, @NotNull Currency currency) {
        return done(currencies.containsKey(currency.id()));
    }

    @Override
    public synchronized @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid, @NotNull Currency currency) {
        return done(new Balance(uuid, currency, balanceOf(uuid, currency)));
    }

    // --- Transactional ---

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, int limit) {
        return getTransactionHistory(uuid, TransactionFilter.recent(limit));
    }

    @Override
    public synchronized @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, @NotNull TransactionFilter filter) {
        List<Transaction> all = new ArrayList<>(history.getOrDefault(uuid, List.of()));
        Collections.reverse(all);
        List<Transaction> filtered = new ArrayList<>();
        for (Transaction t : all) {
            if (filter.type() != null && t.type() != filter.type()) continue;
            if (filter.currency() != null && !t.currency().id().equals(filter.currency().id())) continue;
            if (filter.after() != null && t.timestamp().isBefore(filter.after())) continue;
            if (filter.before() != null && t.timestamp().isAfter(filter.before())) continue;
            filtered.add(t);
            if (filtered.size() >= filter.limit()) break;
        }
        return done(List.copyOf(filtered));
    }

    /**
     * Builds a keyed {@link MutationRequest.Kind#DEPOSIT} request in the
     * default currency and calls {@link #execute(MutationRequest)}.
     */
    @Override
    public @NotNull CompletableFuture<EconomyResult> depositIdempotent(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.DEPOSIT, uuid, null, amount, operationId));
    }

    /**
     * Builds a keyed {@link MutationRequest.Kind#WITHDRAW} request in the
     * default currency and calls {@link #execute(MutationRequest)}.
     */
    @Override
    public @NotNull CompletableFuture<EconomyResult> withdrawIdempotent(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.WITHDRAW, uuid, null, amount, operationId));
    }

    /**
     * Builds a keyed {@link MutationRequest.Kind#TRANSFER} request in the
     * default currency and calls {@link #execute(MutationRequest)}.
     *
     * @throws IllegalArgumentException if {@code from} equals {@code to}
     */
    @Override
    public @NotNull CompletableFuture<EconomyResult> transferIdempotent(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.TRANSFER, from, to, amount, operationId));
    }

    // --- Banking ---

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> createBank(@NotNull String name, @NotNull UUID owner) {
        if (banks.containsKey(name)) {
            return done(new EconomyResult.ProviderError("Bank already exists: " + name, null));
        }
        Bank bank = new Bank(owner);
        bank.members.put(owner, EnumSet.of(AccountPermission.OWNER));
        banks.put(name, bank);
        return done(success(owner, BigDecimal.ZERO, null));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> deleteBank(@NotNull String name) {
        Bank removed = banks.remove(name);
        if (removed == null) {
            return done(new EconomyResult.ProviderError("No such bank: " + name, null));
        }
        return done(success(removed.owner, removed.balance, null));
    }

    @Override
    public synchronized @NotNull CompletableFuture<List<String>> getBanks() {
        return done(List.copyOf(banks.keySet()));
    }

    @Override
    public synchronized @NotNull CompletableFuture<Balance> getBankBalance(@NotNull String name) {
        Bank bank = banks.get(name);
        return done(new Balance(bank == null ? NIL : bank.owner, defaultCurrency(), bank == null ? BigDecimal.ZERO : bank.balance));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> bankDeposit(@NotNull String name, @NotNull UUID depositor, @NotNull BigDecimal amount) {
        Bank bank = banks.get(name);
        if (bank == null) {
            return done(new EconomyResult.ProviderError("No such bank: " + name, null));
        }
        BigDecimal before = bank.balance;
        bank.balance = before.add(amount);
        Transaction txn = entry(TransactionType.BANK_DEPOSIT, null, depositor, defaultCurrency(), amount, before,
                bank.balance, null, Map.of());
        return done(success(depositor, bank.balance, txn));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> bankWithdraw(@NotNull String name, @NotNull UUID withdrawer, @NotNull BigDecimal amount) {
        Bank bank = banks.get(name);
        if (bank == null) {
            return done(new EconomyResult.ProviderError("No such bank: " + name, null));
        }
        if (bank.balance.compareTo(amount) < 0) {
            return done(insufficient(bank.balance, amount));
        }
        BigDecimal before = bank.balance;
        bank.balance = before.subtract(amount);
        Transaction txn = entry(TransactionType.BANK_WITHDRAWAL, null, withdrawer, defaultCurrency(), amount, before,
                bank.balance, null, Map.of());
        return done(success(withdrawer, bank.balance, txn));
    }

    @Override
    public synchronized @NotNull CompletableFuture<Boolean> isBankOwner(@NotNull String name, @NotNull UUID uuid) {
        Bank bank = banks.get(name);
        return done(bank != null && bank.owner.equals(uuid));
    }

    @Override
    public synchronized @NotNull CompletableFuture<Boolean> isBankMember(@NotNull String name, @NotNull UUID uuid) {
        Bank bank = banks.get(name);
        return done(bank != null && bank.members.containsKey(uuid));
    }

    @Override
    public synchronized @NotNull CompletableFuture<Set<UUID>> getBankMembers(@NotNull String name) {
        Bank bank = banks.get(name);
        return done(bank == null ? Set.of() : Set.copyOf(bank.members.keySet()));
    }

    @Override
    public synchronized @NotNull CompletableFuture<Boolean> playerHasBankPermission(@NotNull String name, @NotNull UUID uuid, @NotNull AccountPermission permission) {
        Bank bank = banks.get(name);
        if (bank == null) {
            return done(false);
        }
        Set<AccountPermission> held = bank.members.get(uuid);
        if (held == null) {
            return done(false);
        }
        return done(held.stream().anyMatch(p -> p.includes(permission)));
    }

    @Override
    public synchronized @NotNull CompletableFuture<OperationResult> setBankMemberPermission(@NotNull String name, @NotNull UUID member, @NotNull AccountPermission permission, boolean granted) {
        Bank bank = banks.get(name);
        if (bank == null) {
            return done(OperationResult.failure("No such bank: " + name));
        }
        Set<AccountPermission> held = bank.members.computeIfAbsent(member, k -> EnumSet.noneOf(AccountPermission.class));
        if (granted) {
            held.add(permission);
        } else if (permission == AccountPermission.ALL) {
            held.removeIf(p -> p != AccountPermission.OWNER);
        } else {
            held.remove(permission);
        }
        return done(OperationResult.success());
    }

    @Override
    public synchronized @NotNull CompletableFuture<Set<AccountPermission>> getBankMemberPermissions(@NotNull String name, @NotNull UUID uuid) {
        Bank bank = banks.get(name);
        if (bank == null || !bank.members.containsKey(uuid)) {
            return done(Set.of());
        }
        return done(Set.copyOf(bank.members.get(uuid)));
    }

    // --- Internals ---

    private MutationRequest keyed(MutationRequest.Kind kind, UUID account, @Nullable UUID counterparty,
                                  BigDecimal amount, UUID operationId) {
        return new MutationRequest(kind, account, counterparty, amount, defaultCurrency(), operationId, null, null,
                Map.of(), CallerToken.current());
    }

    private Map<String, BigDecimal> defaultAccount() {
        Map<String, BigDecimal> acct = new ConcurrentHashMap<>();
        acct.put(defaultCurrency().id(), BigDecimal.ZERO);
        return acct;
    }

    private void ensure(UUID uuid) {
        balances.computeIfAbsent(uuid, k -> defaultAccount());
    }

    private BigDecimal balanceOf(UUID uuid, Currency currency) {
        Map<String, BigDecimal> acct = balances.get(uuid);
        if (acct == null) {
            return BigDecimal.ZERO;
        }
        return acct.getOrDefault(currency.id(), BigDecimal.ZERO);
    }

    private Transaction record(MutationRequest request, TransactionType type, UUID target, Currency currency,
                               BigDecimal amount, BigDecimal before, BigDecimal after) {
        Transaction txn = entry(type, request.actor(), target, currency, amount, before, after, request.reason(),
                request.metadata());
        history.computeIfAbsent(target, k -> new ArrayList<>()).add(txn);
        return txn;
    }

    private static Transaction entry(TransactionType type, @Nullable UUID actor, UUID target, Currency currency,
                                     BigDecimal amount, BigDecimal before, BigDecimal after, @Nullable String reason,
                                     Map<String, String> metadata) {
        return new Transaction(UUID.randomUUID(), type, actor, target, currency, amount, before, after, reason,
                metadata, Instant.now());
    }

    private static EconomyResult.Success committed(MutationRequest request, Currency currency, BigDecimal newBalance,
                                                   List<Transaction> entries) {
        return new EconomyResult.Success(request.account(), currency, newBalance, entries.get(0), entries,
                request.operationId(), false);
    }

    private static <T> CompletableFuture<T> done(T value) {
        return CompletableFuture.completedFuture(value);
    }

    private static final class Bank {
        private final UUID owner;
        private BigDecimal balance = BigDecimal.ZERO;
        private final Map<UUID, Set<AccountPermission>> members = new ConcurrentHashMap<>();

        private Bank(UUID owner) {
            this.owner = owner;
        }
    }

    /** Builder for {@link MockEconomy}. */
    public static final class Builder {
        private String name = "MockEconomy";
        private Currency defaultCurrency;
        private final Map<String, Currency> currencies = new LinkedHashMap<>();
        private final Set<Capability> capabilities = EnumSet.of(
                Capability.ECONOMY_OFFLINE_PLAYERS,
                Capability.ECONOMY_FRACTIONAL_BALANCES,
                Capability.ECONOMY_PREFLIGHT);
        private final Map<UUID, BigDecimal> seededAccounts = new LinkedHashMap<>();

        public @NotNull Builder name(@NotNull String name) {
            this.name = name;
            return this;
        }

        public @NotNull Builder withCurrency(@NotNull String id, @NotNull String symbol, int decimalPlaces) {
            boolean isDefault = currencies.isEmpty();
            Currency currency = new SimpleCurrency(id, id, id, symbol, decimalPlaces, isDefault);
            currencies.put(id, currency);
            if (isDefault) {
                defaultCurrency = currency;
            }
            return this;
        }

        public @NotNull Builder withCurrency(@NotNull Currency currency) {
            currencies.put(currency.id(), currency);
            if (currency.isDefault() || defaultCurrency == null) {
                defaultCurrency = currency;
            }
            return this;
        }

        public @NotNull Builder withAccount(@NotNull UUID uuid, @NotNull BigDecimal amount) {
            seededAccounts.put(uuid, amount);
            return this;
        }

        public @NotNull Builder withCapabilities(@NotNull Set<Capability> capabilities) {
            this.capabilities.clear();
            this.capabilities.addAll(capabilities);
            return this;
        }

        public @NotNull MockEconomy build() {
            if (currencies.isEmpty()) {
                withCurrency("coins", "$", 2);
            }
            return new MockEconomy(this);
        }
    }
}
