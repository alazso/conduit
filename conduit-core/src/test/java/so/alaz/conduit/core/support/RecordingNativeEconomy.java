package so.alaz.conduit.core.support;

import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.economy.support.AbstractEconomyProvider;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionFilter;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * A native multi-currency, transactional provider that records every request
 * it receives and the thread it was received on, and answers from a
 * replaceable script. The default script commits with one entry per affected
 * account, carrying the request's actor and operation id and no reason or
 * metadata.
 */
public final class RecordingNativeEconomy extends AbstractEconomyProvider
        implements MultiCurrencyEconomy, TransactionalEconomy {

    public static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    public static final Currency GEMS = new SimpleCurrency("gems", "gem", "gems", "G", 0, false);

    private final Set<Currency> currencies;
    private final List<MutationRequest> requests = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private volatile Function<MutationRequest, CompletableFuture<EconomyResult>> script =
            request -> CompletableFuture.completedFuture(committed(request));

    public RecordingNativeEconomy() {
        this(COINS, Set.of(COINS, GEMS));
    }

    public RecordingNativeEconomy(Currency defaultCurrency, Set<Currency> currencies) {
        super("RecordingNative", defaultCurrency, Set.of());
        this.currencies = Set.copyOf(currencies);
    }

    /**
     * @param script the answer to every later request
     * @return this provider
     */
    public RecordingNativeEconomy answering(Function<MutationRequest, CompletableFuture<EconomyResult>> script) {
        this.script = script;
        return this;
    }

    public List<MutationRequest> requests() {
        return List.copyOf(requests);
    }

    public List<Thread> threads() {
        return List.copyOf(threads);
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> execute(@NotNull MutationRequest request) {
        requests.add(request);
        threads.add(Thread.currentThread());
        return script.apply(request);
    }

    /**
     * @param request the request
     * @return a fresh success with one entry per affected account
     */
    public static EconomyResult.Success committed(MutationRequest request) {
        List<Transaction> entries = new ArrayList<>();
        switch (request.kind()) {
            case DEPOSIT -> entries.add(entry(request, TransactionType.DEPOSIT, request.account()));
            case WITHDRAW -> entries.add(entry(request, TransactionType.WITHDRAWAL, request.account()));
            case SET -> entries.add(entry(request, TransactionType.ADMIN_SET, request.account()));
            case TRANSFER -> {
                entries.add(entry(request, TransactionType.TRANSFER_OUT, request.account()));
                entries.add(entry(request, TransactionType.TRANSFER_IN, Objects.requireNonNull(request.counterparty())));
            }
        }
        return new EconomyResult.Success(request.account(), request.currency(), request.amount(), entries.get(0),
                entries, request.operationId(), false);
    }

    private static Transaction entry(MutationRequest request, TransactionType type, UUID target) {
        return new Transaction(UUID.randomUUID(), type, request.actor(), target, request.currency(), request.amount(),
                BigDecimal.ZERO, request.amount(), null, Map.of(), Instant.now());
    }

    @Override
    public @NotNull Set<Currency> supportedCurrencies() {
        return currencies;
    }

    @Override
    public @NotNull CompletableFuture<Boolean> accountSupportsCurrency(@NotNull UUID uuid, @NotNull Currency currency) {
        return CompletableFuture.completedFuture(currencies.stream().anyMatch(c -> c.id().equals(currency.id())));
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid, @NotNull Currency currency) {
        return CompletableFuture.completedFuture(new Balance(uuid, currency, BigDecimal.ZERO));
    }

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, int limit) {
        return CompletableFuture.completedFuture(List.of());
    }

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, @NotNull TransactionFilter filter) {
        return CompletableFuture.completedFuture(List.of());
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> depositIdempotent(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.DEPOSIT, uuid, null, amount, operationId));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdrawIdempotent(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.WITHDRAW, uuid, null, amount, operationId));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transferIdempotent(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return execute(keyed(MutationRequest.Kind.TRANSFER, from, to, amount, operationId));
    }

    private MutationRequest keyed(MutationRequest.Kind kind, UUID account, UUID counterparty, BigDecimal amount, UUID operationId) {
        return new MutationRequest(kind, account, counterparty, amount, defaultCurrency(), operationId, null, null,
                Map.of(), CallerToken.current());
    }

    @Override public @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid) { return CompletableFuture.completedFuture(true); }
    @Override public @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) { return CompletableFuture.completedFuture(success(uuid, BigDecimal.ZERO, null)); }
    @Override public @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) { return CompletableFuture.completedFuture(success(uuid, BigDecimal.ZERO, null)); }
    @Override public @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) { return CompletableFuture.completedFuture(success(uuid, BigDecimal.ZERO, null)); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }
    @Override public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) { return getBalance(uuid, defaultCurrency()); }
    @Override public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) { return CompletableFuture.completedFuture(true); }
    @Override public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) { return CompletableFuture.completedFuture(true); }
}
