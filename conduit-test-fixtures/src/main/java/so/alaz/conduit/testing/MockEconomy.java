package so.alaz.conduit.testing;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.economy.support.AbstractEconomyProvider;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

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
 * carries the request's actor, reason and metadata. Every success of a
 * mutation carries an operation id: the request's, or, for a request without
 * one, a fresh id that the mock assigns before it runs the request and records
 * like a supplied one.
 *
 * <p>A request runs at most once per operation id across the provider,
 * whether the id was supplied or assigned. A keyed resubmission with the same
 * kind, account, counterparty, currency id and amount, compared without
 * trailing zeros, returns the original success marked
 * {@link EconomyResult.Success#replayed() replayed}; one with different
 * parameters completes exceptionally with {@link IdempotencyMismatchException}.
 * Only a success is recorded. {@link #findOperation(UUID)} returns the recorded
 * success for a supplied or an assigned id; {@link #failNextLookup()} makes the
 * next lookup fail. A transfer returns both entries and a set returns its
 * {@link TransactionType#ADMIN_SET} entry. The record is kept in memory
 * through {@link IdempotencyStore} and is lost with the instance.
 *
 * <p>An account exists when the mock holds a record for it. A record is
 * created by {@link #createAccount(UUID)}, by a first credit (a deposit or the
 * credit leg of a transfer) and by a first set. A withdrawal or the debit leg
 * of a transfer from an account with no record answers
 * {@link EconomyResult.AccountNotFound}, and a balance read for it returns
 * zero. A new record receives the opening balance of
 * {@link Builder#openingBalance(BigDecimal)} in the default currency, written
 * to history as a {@link TransactionType#SYSTEM} entry whose metadata maps
 * {@link Transaction#NATIVE_TYPE_KEY} to {@value #OPENING}; that entry is not
 * part of the mutation's {@link EconomyResult.Success#entries()}. A zero
 * opening balance writes no entry.
 *
 * <p>{@link #createAccount(UUID)} for an existing record answers
 * {@link EconomyResult.Rejected} with the code
 * {@code <name>:account_exists}, where {@code <name>} is
 * {@link #getName()} in lower case. {@link #deleteAccount(UUID)} succeeds only
 * when every balance of the account is zero, otherwise it answers
 * {@code Rejected} with the code {@code <name>:balance_not_zero}. A deleted
 * account leaves a tombstone: {@link #hasAccount(UUID)} answers {@code false},
 * the account reads zero and is in none of the relationship sets, and a later
 * {@code createAccount}, first credit or first set makes it a record again
 * without a second opening grant. {@link #renameAccount(UUID, String)} answers
 * {@code AccountNotFound} for an account with no record and creates nothing.
 * A lifecycle success has the account's default-currency balance, no
 * transaction, no entries and no operation id.
 *
 * <p>{@link #createBank(String, UUID)} for a bank that exists answers
 * {@code Rejected} with the code {@code <name>:bank_exists}, and
 * {@link #deleteBank(String)}, {@link #bankDeposit} and {@link #bankWithdraw}
 * for a bank that does not exist answer {@code Rejected} with
 * {@code <name>:no_such_bank}.
 *
 * <p>A transfer commits both legs or neither, and the mock declares
 * {@link Capability#ECONOMY_ATOMIC_TRANSFER} by default.
 * {@link #failNextTransferBetweenLegs()} makes the next transfer fail after its
 * debit leg is applied and before its credit leg: the debit is rolled back and
 * the transfer answers {@link EconomyResult.ProviderError}.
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

    /** Native type of the opening grant entry. */
    public static final String OPENING = "OPENING";

    private final Map<String, Currency> currencies;
    private final BigDecimal openingBalance;

    private final Map<UUID, Map<String, BigDecimal>> balances = new ConcurrentHashMap<>();
    private final Map<UUID, String> names = new ConcurrentHashMap<>();
    private final Set<UUID> tombstones = ConcurrentHashMap.newKeySet();
    private final Map<UUID, List<Transaction>> history = new ConcurrentHashMap<>();
    private final IdempotencyStore idempotency = new IdempotencyStore();
    private final Map<String, Bank> banks = new ConcurrentHashMap<>();
    private boolean failBetweenLegs;
    private boolean lookupFails;

    private MockEconomy(Builder builder) {
        super(builder.name, builder.defaultCurrency, builder.capabilities);
        this.currencies = Map.copyOf(builder.currencies);
        this.openingBalance = builder.openingBalance;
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
        if (balances.containsKey(uuid)) {
            return done(new EconomyResult.Rejected(code("account_exists"), "An account already exists for " + uuid));
        }
        open(uuid);
        return done(lifecycle(uuid));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) {
        Map<String, BigDecimal> account = balances.get(uuid);
        if (account == null) {
            return done(new EconomyResult.AccountNotFound(uuid));
        }
        if (account.values().stream().anyMatch(balance -> balance.signum() != 0)) {
            return done(new EconomyResult.Rejected(code("balance_not_zero"),
                    "The account of " + uuid + " still holds a balance"));
        }
        balances.remove(uuid);
        names.remove(uuid);
        tombstones.add(uuid);
        return done(lifecycle(uuid));
    }

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        if (!balances.containsKey(uuid)) {
            return done(new EconomyResult.AccountNotFound(uuid));
        }
        names.put(uuid, newName);
        return done(lifecycle(uuid));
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
        UUID operationId = request.operationId() != null ? request.operationId() : UUID.randomUUID();
        Object fingerprint = IdempotencyStore.fingerprint(request.kind(), request.account(),
                String.valueOf(request.counterparty()), request.currency().id(), request.amount().stripTrailingZeros());
        try {
            return done(idempotency.execute(operationId, fingerprint, () -> apply(request, operationId)));
        } catch (IdempotencyMismatchException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private EconomyResult apply(MutationRequest request, UUID operationId) {
        Currency currency = currencies.get(request.currency().id());
        if (currency == null) {
            return new EconomyResult.CurrencyNotSupported(request.currency());
        }
        return switch (request.kind()) {
            case DEPOSIT -> credit(request, operationId, currency);
            case WITHDRAW -> debit(request, operationId, currency);
            case SET -> overwrite(request, operationId, currency);
            case TRANSFER -> move(request, operationId, currency);
        };
    }

    private EconomyResult credit(MutationRequest request, UUID operationId, Currency currency) {
        UUID account = request.account();
        Map<String, BigDecimal> balance = open(account);
        BigDecimal before = balance.getOrDefault(currency.id(), BigDecimal.ZERO);
        BigDecimal after = before.add(request.amount());
        balance.put(currency.id(), after);
        Transaction txn = record(request, TransactionType.DEPOSIT, account, currency, request.amount(), before, after);
        return committed(request, operationId, currency, after, List.of(txn));
    }

    private EconomyResult debit(MutationRequest request, UUID operationId, Currency currency) {
        UUID account = request.account();
        Map<String, BigDecimal> balance = balances.get(account);
        if (balance == null) {
            return new EconomyResult.AccountNotFound(account);
        }
        BigDecimal before = balance.getOrDefault(currency.id(), BigDecimal.ZERO);
        if (before.compareTo(request.amount()) < 0) {
            return new EconomyResult.InsufficientFunds(before, request.amount(), currency);
        }
        BigDecimal after = before.subtract(request.amount());
        balance.put(currency.id(), after);
        Transaction txn = record(request, TransactionType.WITHDRAWAL, account, currency, request.amount(), before, after);
        return committed(request, operationId, currency, after, List.of(txn));
    }

    private EconomyResult overwrite(MutationRequest request, UUID operationId, Currency currency) {
        UUID account = request.account();
        Map<String, BigDecimal> balance = open(account);
        BigDecimal before = balance.getOrDefault(currency.id(), BigDecimal.ZERO);
        BigDecimal after = request.amount();
        balance.put(currency.id(), after);
        Transaction txn = record(request, TransactionType.ADMIN_SET, account, currency, after.subtract(before).abs(),
                before, after);
        return committed(request, operationId, currency, after, List.of(txn));
    }

    private EconomyResult move(MutationRequest request, UUID operationId, Currency currency) {
        UUID from = request.account();
        UUID to = Objects.requireNonNull(request.counterparty());
        BigDecimal amount = request.amount();
        Map<String, BigDecimal> source = balances.get(from);
        if (source == null) {
            return new EconomyResult.AccountNotFound(from);
        }
        BigDecimal fromBefore = source.getOrDefault(currency.id(), BigDecimal.ZERO);
        if (fromBefore.compareTo(amount) < 0) {
            return new EconomyResult.InsufficientFunds(fromBefore, amount, currency);
        }
        BigDecimal fromAfter = fromBefore.subtract(amount);
        source.put(currency.id(), fromAfter);
        if (failBetweenLegs) {
            failBetweenLegs = false;
            source.put(currency.id(), fromBefore);
            return new EconomyResult.ProviderError(
                    "Injected failure between the legs of the transfer; neither leg was committed", null);
        }
        Map<String, BigDecimal> target = open(to);
        BigDecimal toBefore = target.getOrDefault(currency.id(), BigDecimal.ZERO);
        BigDecimal toAfter = toBefore.add(amount);
        target.put(currency.id(), toAfter);
        Transaction out = record(request, TransactionType.TRANSFER_OUT, from, currency, amount, fromBefore, fromAfter);
        Transaction in = record(request, TransactionType.TRANSFER_IN, to, currency, amount, toBefore, toAfter);
        return committed(request, operationId, currency, fromAfter, List.of(out, in));
    }

    /**
     * Make the next transfer fail after its debit leg is applied and before its
     * credit leg. The debit is rolled back, no record or history entry is
     * written, and the transfer answers {@link EconomyResult.ProviderError}. A
     * transfer refused before its debit leg (an unknown currency, no source
     * record, insufficient funds) leaves the failure armed.
     */
    public synchronized void failNextTransferBetweenLegs() {
        failBetweenLegs = true;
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

    @Override
    public synchronized @NotNull CompletableFuture<Optional<EconomyResult.Success>> findOperation(@NotNull UUID operationId) {
        if (lookupFails) {
            lookupFails = false;
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Injected lookup failure for operation " + operationId));
        }
        return done(idempotency.find(operationId));
    }

    /**
     * Make the next {@link #findOperation(UUID)} complete exceptionally with an
     * {@link IllegalStateException}, whatever the id.
     */
    public synchronized void failNextLookup() {
        lookupFails = true;
    }

    // --- Banking ---

    @Override
    public synchronized @NotNull CompletableFuture<EconomyResult> createBank(@NotNull String name, @NotNull UUID owner) {
        if (banks.containsKey(name)) {
            return done(new EconomyResult.Rejected(code("bank_exists"), "Bank already exists: " + name));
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
            return done(noSuchBank(name));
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
            return done(noSuchBank(name));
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
            return done(noSuchBank(name));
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

    /**
     * The record of {@code uuid}, created when there is none. A new record that
     * is not a tombstone receives the opening grant.
     */
    private Map<String, BigDecimal> open(UUID uuid) {
        Map<String, BigDecimal> existing = balances.get(uuid);
        if (existing != null) {
            return existing;
        }
        Map<String, BigDecimal> created = new ConcurrentHashMap<>();
        balances.put(uuid, created);
        if (!tombstones.remove(uuid) && openingBalance.signum() > 0) {
            Currency currency = defaultCurrency();
            created.put(currency.id(), openingBalance);
            history.computeIfAbsent(uuid, k -> new ArrayList<>()).add(entry(TransactionType.SYSTEM, null, uuid,
                    currency, openingBalance, BigDecimal.ZERO, openingBalance, null,
                    Map.of(Transaction.NATIVE_TYPE_KEY, OPENING)));
        }
        return created;
    }

    private EconomyResult.Success lifecycle(UUID uuid) {
        return success(uuid, balanceOf(uuid, defaultCurrency()), null);
    }

    private String code(String reason) {
        return getName().toLowerCase(Locale.ROOT) + ":" + reason;
    }

    private EconomyResult noSuchBank(String name) {
        return new EconomyResult.Rejected(code("no_such_bank"), "No such bank: " + name);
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

    private static EconomyResult.Success committed(MutationRequest request, UUID operationId, Currency currency,
                                                   BigDecimal newBalance, List<Transaction> entries) {
        return new EconomyResult.Success(request.account(), currency, newBalance, entries.get(0), entries,
                operationId, false);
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
                Capability.ECONOMY_PREFLIGHT,
                Capability.ECONOMY_ATOMIC_TRANSFER);
        private final Map<UUID, BigDecimal> seededAccounts = new LinkedHashMap<>();
        private BigDecimal openingBalance = BigDecimal.ZERO;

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

        /**
         * Set the balance, in the default currency, that an account receives
         * when the mock creates its record: through
         * {@link MockEconomy#createAccount(UUID)}, a first credit or a first set.
         * A non-zero grant is written to history as a
         * {@link TransactionType#SYSTEM} entry. An account that was deleted
         * receives no second grant. Accounts added with
         * {@link #withAccount(UUID, BigDecimal)} hold the amount given there and
         * receive no grant.
         *
         * @param amount the opening balance; zero by default
         * @return this builder
         * @throws IllegalArgumentException if {@code amount} is negative
         */
        public @NotNull Builder openingBalance(@NotNull BigDecimal amount) {
            if (Objects.requireNonNull(amount, "amount").signum() < 0) {
                throw new IllegalArgumentException("opening balance must not be negative, got " + amount);
            }
            this.openingBalance = amount;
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
