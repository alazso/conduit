package so.alaz.conduit.core.economy;

import org.bukkit.event.Event;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.LeaderboardEconomy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionContext;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.event.EconomyAccountEvent;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.exception.CapabilityNotSupportedException;
import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.api.model.AccountEventType;
import so.alaz.conduit.api.model.AccountPermission;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.RankedBalance;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionFilter;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.api.result.OperationResult;
import so.alaz.conduit.core.events.EventPublisher;
import so.alaz.conduit.core.interceptor.InterceptorBus;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Decorates an {@link Economy} provider with Conduit's dispatch pipeline.
 *
 * <p>Every money mutation on a handle (the base mutation methods, the
 * {@link MultiCurrencyEconomy} overloads, the {@link TransactionalEconomy}
 * keyed methods, the {@code Conduit} static methods that delegate to them, and
 * a direct {@link #execute(MutationRequest)}) is one {@link MutationRequest}
 * that passes these steps in order:
 * <ol>
 *   <li>the request is built; its invariants throw synchronously. A
 *       convenience method takes the caller from {@link CallerToken#current()}
 *       and the metadata from {@link TransactionContext}, and refuses a null
 *       amount with {@link IllegalArgumentException};</li>
 *   <li>a retired handle answers {@code Rejected(provider_retired)};</li>
 *   <li>a request with an operation id on a provider that is not a
 *       {@link TransactionalEconomy} answers {@code Unsupported("idempotency")};</li>
 *   <li>the currency is resolved by {@link Currency#id()} against the
 *       provider's {@link Economy#defaultCurrency()} and, on a
 *       {@link MultiCurrencyEconomy}, its
 *       {@link MultiCurrencyEconomy#supportedCurrencies()}, and the request
 *       carries the provider's own {@link Currency} from here on. An unknown id
 *       answers {@code CurrencyNotSupported} on a {@link MultiCurrencyEconomy}
 *       and {@code Unsupported("currency")} on any other provider;</li>
 *   <li>the amount is validated and normalised by {@link AmountValidator}
 *       against the provider's currency; a failure throws
 *       {@link IllegalArgumentException} synchronously;</li>
 *   <li>the interceptors run on the submitting thread, one context per affected
 *       account, each carrying the request; a veto answers
 *       {@code Rejected(interceptor_veto)}, except for a request with an
 *       operation id, which is answered from the provider's record as described
 *       below;</li>
 *   <li>{@code execute} of the provider is called on the submitting thread
 *       before this method returns;</li>
 *   <li>the outcome is normalised by {@link Outcomes}; an {@code Indeterminate}
 *       built there carries the request's operation id;</li>
 *   <li>one {@link EconomyTransactionEvent} is published per entry of a fresh
 *       {@link EconomyResult.Success}, and none for a replayed success or any
 *       other outcome.</li>
 * </ol>
 * Steps 2 to 5 are evaluated in that order and the first failing check
 * decides the answer. No outcome is retried.
 *
 * <p>When an interceptor vetoes a request with an operation id (the provider is
 * then a {@link TransactionalEconomy}), the dispatcher calls
 * {@link TransactionalEconomy#findOperation} with that id before it answers,
 * and the provider is not asked to execute:
 * <ul>
 *   <li>a stored success with the request's {@link Fingerprint} is returned as
 *       a replay, with {@link EconomyResult.Success#replayed() replayed} set
 *       and no event;</li>
 *   <li>a stored success with any other fingerprint completes the future
 *       exceptionally with {@link IdempotencyMismatchException};</li>
 *   <li>an empty lookup answers {@code Rejected(interceptor_veto)};</li>
 *   <li>a lookup that throws, returns no future, completes exceptionally or
 *       completes with no value, and a stored success whose fingerprint cannot
 *       be read, answer {@link EconomyResult.Indeterminate} carrying the
 *       request's operation id.</li>
 * </ul>
 * The dispatcher keeps no record of its own.
 *
 * <p>An event carries a copy of the provider's entry that takes the request's
 * reason only when the entry has none, and the request's metadata only when the
 * entry has none; ids, amounts and balances are the provider's. A failed
 * publication is logged and never changes the result.
 *
 * <p>Events are published from a stage of the provider's future that the
 * caller never receives. A mutation, bank mutation or lifecycle call returns a
 * {@link CompletableFuture#copy() copy} of that stage, so a caller that
 * completes, cancels or times out the returned future does not stop the events
 * of the provider's answer.
 *
 * <p>{@link #bankDeposit} and {@link #bankWithdraw} carry no request. Metadata
 * bound through {@link TransactionContext} that holds the reserved key
 * {@link Transaction#NATIVE_TYPE_KEY} throws {@link IllegalArgumentException},
 * as it does in a request. A retired
 * handle answers {@code Rejected(provider_retired)}; the amount is validated
 * against the provider's default currency; the interceptors run with one context
 * whose target is the depositor or withdrawer and whose request is null; the
 * provider is called on the submitting thread; the outcome is normalised with no
 * operation id; and one event is published per entry of a fresh success, its
 * copy taking the {@link TransactionContext} metadata only when the entry has
 * none and no reason.
 *
 * <p>{@link #createAccount}, {@link #deleteAccount} and {@link #renameAccount}
 * publish one {@link EconomyAccountEvent} ({@code CREATED}, {@code DELETED},
 * {@code RENAMED}) exactly when the provider answers
 * {@link EconomyResult.Success}, and none for any other answer. {@code CREATED}
 * is published only for a provider whose {@link Economy#requiredApiVersion()}
 * is {@code 1.1} or later, because a {@code createAccount} {@code Success}
 * reports a creation from contract 1.1 on. The dispatcher reads no account
 * state to decide it. An account that a provider creates on a first credit or a
 * first set gets no account event.
 *
 * <p>A lifecycle call ({@link #createAccount}, {@link #deleteAccount},
 * {@link #renameAccount}, {@link #createBank}, {@link #deleteBank} and
 * {@link #setBankMemberPermission}) whose provider call throws completes the
 * returned future exceptionally with that exception, and one whose provider
 * call returns no future completes it exceptionally with
 * {@link IllegalStateException}. Neither is converted into a result, and
 * neither publishes an event.
 *
 * <p>A retired dispatcher (see {@link #retire()}) fails every read with
 * {@link ProviderNotFoundException} and answers every mutation and lifecycle
 * call with {@code Rejected(provider_retired)} without reaching the delegate.
 * Reads run no interceptor and publish nothing.
 *
 * <p>The dispatcher implements <em>every</em> Conduit economy interface
 * ({@link MultiCurrencyEconomy}, {@link TransactionalEconomy},
 * {@link BankingEconomy}, {@link LeaderboardEconomy}). Extension reads delegate
 * only when the wrapped provider implements the interface; calling one against
 * a provider that does not throws {@link UnsupportedOperationException} rather
 * than a {@link ClassCastException}. The registry hands out this dispatcher only
 * behind a handle that declares the interfaces the delegate implements, so the
 * guards are defensive against manual casts.
 */
@ApiStatus.Internal
public final class EconomyDispatcher implements
        MultiCurrencyEconomy, TransactionalEconomy, BankingEconomy, LeaderboardEconomy {

    private static final String RETIRED_MESSAGE = "The provider behind this handle is no longer registered";
    private static final String CREATION_ANSWER_VERSION = "1.1";

    private final Economy delegate;
    private final InterceptorBus interceptors;
    private final EventPublisher events;
    private final Logger logger;
    private volatile boolean retired;

    /**
     * Create a dispatcher that logs publication failures to the {@code Conduit}
     * logger.
     *
     * @param delegate     the wrapped provider
     * @param interceptors the shared interceptor bus
     * @param events       the event publisher
     */
    public EconomyDispatcher(@NotNull Economy delegate, @NotNull InterceptorBus interceptors, @NotNull EventPublisher events) {
        this(delegate, interceptors, events, Logger.getLogger("Conduit"));
    }

    /**
     * @param delegate     the wrapped provider
     * @param interceptors the shared interceptor bus
     * @param events       the event publisher
     * @param logger       the logger for publication failures
     */
    public EconomyDispatcher(@NotNull Economy delegate, @NotNull InterceptorBus interceptors,
                             @NotNull EventPublisher events, @NotNull Logger logger) {
        this.delegate = delegate;
        this.interceptors = interceptors;
        this.events = events;
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @return the wrapped provider (unwrapped, for identity comparisons)
     */
    public @NotNull Economy delegate() {
        return delegate;
    }

    /**
     * Retire this dispatcher. From then on every read completes exceptionally
     * with {@link ProviderNotFoundException}, and every mutation, account
     * lifecycle call and bank lifecycle call answers
     * {@code Rejected(provider_retired)} ({@link OperationResult.Failure} for
     * {@link #setBankMemberPermission}), without reaching the delegate. A call
     * already past the check completes with the provider's outcome.
     */
    void retire() {
        retired = true;
    }

    // --- Pass-through, non-mutating ---

    @Override
    public @NotNull String getName() {
        return delegate.getName();
    }

    @Override
    public @NotNull Currency defaultCurrency() {
        return delegate.defaultCurrency();
    }

    @Override
    public @NotNull String requiredApiVersion() {
        return delegate.requiredApiVersion();
    }

    @Override
    public @NotNull Set<Capability> capabilities() {
        return delegate.capabilities();
    }

    @Override
    public @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid) {
        return read(() -> delegate.hasAccount(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) {
        return read(() -> delegate.accountsWithOwnerOf(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) {
        return read(() -> delegate.accountsWithMembershipTo(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) {
        return read(() -> delegate.accountsWithAccessTo(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) {
        return read(() -> delegate.getBalance(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Map<UUID, Balance>> getBalances(@NotNull Collection<UUID> uuids) {
        return read(() -> delegate.getBalances(uuids));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        if (retired) {
            return notFound();
        }
        requireCapability(Capability.ECONOMY_PREFLIGHT);
        return read(() -> delegate.canDeposit(uuid, amount));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        if (retired) {
            return notFound();
        }
        requireCapability(Capability.ECONOMY_PREFLIGHT);
        return read(() -> delegate.canWithdraw(uuid, amount));
    }

    // --- Account lifecycle (account events) ---

    @Override
    public @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) {
        if (retired) {
            return retiredResult();
        }
        return Outcomes.read(() -> delegate.createAccount(uuid)).thenApply(result -> {
            if (result.isSuccess() && successReportsCreation()) {
                publish(new EconomyAccountEvent(uuid, AccountEventType.CREATED));
            }
            return result;
        }).copy();
    }

    private boolean successReportsCreation() {
        return ContractVersions.satisfied(CREATION_ANSWER_VERSION, delegate.requiredApiVersion());
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) {
        if (retired) {
            return retiredResult();
        }
        return Outcomes.read(() -> delegate.deleteAccount(uuid)).thenApply(result -> {
            if (result.isSuccess()) {
                publish(new EconomyAccountEvent(uuid, AccountEventType.DELETED));
            }
            return result;
        }).copy();
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        if (retired) {
            return retiredResult();
        }
        return Outcomes.read(() -> delegate.renameAccount(uuid, newName)).thenApply(result -> {
            if (result.isSuccess()) {
                publish(new EconomyAccountEvent(uuid, AccountEventType.RENAMED));
            }
            return result;
        }).copy();
    }

    // --- Single entry point ---

    @Override
    public @NotNull CompletableFuture<EconomyResult> execute(@NotNull MutationRequest request) {
        return run(Objects.requireNonNull(request, "request"));
    }

    // --- Base mutations ---

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return run(convenience(MutationRequest.Kind.DEPOSIT, uuid, null, amount, defaultCurrency(), null));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) {
        return run(convenience(MutationRequest.Kind.DEPOSIT, uuid, null, amount, defaultCurrency(), reason));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return run(convenience(MutationRequest.Kind.WITHDRAW, uuid, null, amount, defaultCurrency(), null));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) {
        return run(convenience(MutationRequest.Kind.WITHDRAW, uuid, null, amount, defaultCurrency(), reason));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return run(convenience(MutationRequest.Kind.SET, uuid, null, amount, defaultCurrency(), null));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount) {
        return run(convenience(MutationRequest.Kind.TRANSFER, from, to, amount, defaultCurrency(), null));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull String reason) {
        return run(convenience(MutationRequest.Kind.TRANSFER, from, to, amount, defaultCurrency(), reason));
    }

    // --- Multi-currency ---

    @Override
    public @NotNull Set<Currency> supportedCurrencies() {
        return multi().supportedCurrencies();
    }

    @Override
    public @NotNull CompletableFuture<Boolean> accountSupportsCurrency(@NotNull UUID uuid, @NotNull Currency currency) {
        MultiCurrencyEconomy multi = multi();
        return read(() -> multi.accountSupportsCurrency(uuid, currency));
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid, @NotNull Currency currency) {
        MultiCurrencyEconomy multi = multi();
        return read(() -> multi.getBalance(uuid, currency));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull Currency currency) {
        return run(convenience(MutationRequest.Kind.DEPOSIT, uuid, null, amount, currency, null));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull Currency currency) {
        return run(convenience(MutationRequest.Kind.WITHDRAW, uuid, null, amount, currency, null));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull Currency currency) {
        return run(convenience(MutationRequest.Kind.TRANSFER, from, to, amount, currency, null));
    }

    // --- Transactional ---

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, int limit) {
        TransactionalEconomy tx = transactional();
        return read(() -> tx.getTransactionHistory(uuid, limit));
    }

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, @NotNull TransactionFilter filter) {
        TransactionalEconomy tx = transactional();
        return read(() -> tx.getTransactionHistory(uuid, filter));
    }

    /**
     * Forwards to the provider. This is a read: no interceptor runs and nothing
     * is published. A retired handle completes exceptionally with
     * {@link ProviderNotFoundException}.
     */
    @Override
    public @NotNull CompletableFuture<Optional<EconomyResult.Success>> findOperation(@NotNull UUID operationId) {
        TransactionalEconomy tx = transactional();
        Objects.requireNonNull(operationId, "operationId");
        return read(() -> tx.findOperation(operationId));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> depositIdempotent(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return run(keyed(MutationRequest.Kind.DEPOSIT, uuid, null, amount, operationId));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdrawIdempotent(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return run(keyed(MutationRequest.Kind.WITHDRAW, uuid, null, amount, operationId));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transferIdempotent(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        return run(keyed(MutationRequest.Kind.TRANSFER, from, to, amount, operationId));
    }

    // --- Banking ---

    @Override
    public @NotNull CompletableFuture<EconomyResult> createBank(@NotNull String name, @NotNull UUID owner) {
        BankingEconomy banking = banking();
        if (retired) {
            return retiredResult();
        }
        return Outcomes.read(() -> banking.createBank(name, owner));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deleteBank(@NotNull String name) {
        BankingEconomy banking = banking();
        if (retired) {
            return retiredResult();
        }
        return Outcomes.read(() -> banking.deleteBank(name));
    }

    @Override
    public @NotNull CompletableFuture<List<String>> getBanks() {
        BankingEconomy banking = banking();
        return read(banking::getBanks);
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBankBalance(@NotNull String name) {
        BankingEconomy banking = banking();
        return read(() -> banking.getBankBalance(name));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> bankDeposit(@NotNull String name, @NotNull UUID depositor, @NotNull BigDecimal amount) {
        BankingEconomy banking = banking();
        return bankMutate(depositor, amount, TransactionType.BANK_DEPOSIT,
                checked -> banking.bankDeposit(name, depositor, checked));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> bankWithdraw(@NotNull String name, @NotNull UUID withdrawer, @NotNull BigDecimal amount) {
        BankingEconomy banking = banking();
        return bankMutate(withdrawer, amount, TransactionType.BANK_WITHDRAWAL,
                checked -> banking.bankWithdraw(name, withdrawer, checked));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> isBankOwner(@NotNull String name, @NotNull UUID uuid) {
        BankingEconomy banking = banking();
        return read(() -> banking.isBankOwner(name, uuid));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> isBankMember(@NotNull String name, @NotNull UUID uuid) {
        BankingEconomy banking = banking();
        return read(() -> banking.isBankMember(name, uuid));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> getBankMembers(@NotNull String name) {
        BankingEconomy banking = banking();
        return read(() -> banking.getBankMembers(name));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> playerHasBankPermission(@NotNull String bank, @NotNull UUID uuid, @NotNull AccountPermission permission) {
        BankingEconomy banking = banking();
        return read(() -> banking.playerHasBankPermission(bank, uuid, permission));
    }

    @Override
    public @NotNull CompletableFuture<OperationResult> setBankMemberPermission(
            @NotNull String bank, @NotNull UUID member, @NotNull AccountPermission permission, boolean granted) {
        BankingEconomy banking = banking();
        if (retired) {
            return CompletableFuture.completedFuture(new OperationResult.Failure(RETIRED_MESSAGE, null));
        }
        return Outcomes.read(() -> banking.setBankMemberPermission(bank, member, permission, granted));
    }

    @Override
    public @NotNull CompletableFuture<Set<AccountPermission>> getBankMemberPermissions(@NotNull String bank, @NotNull UUID uuid) {
        BankingEconomy banking = banking();
        return read(() -> banking.getBankMemberPermissions(bank, uuid));
    }

    // --- Leaderboard ---

    @Override
    public @NotNull CompletableFuture<List<RankedBalance>> getTopBalances(int offset, int limit) {
        LeaderboardEconomy leaderboard = leaderboard();
        return read(() -> leaderboard.getTopBalances(offset, limit));
    }

    /**
     * A retired handle completes exceptionally with
     * {@link ProviderNotFoundException}. Otherwise {@code currency} is resolved
     * by {@link Currency#id()} against the provider and the provider's own
     * {@link Currency} is forwarded; an unknown id completes exceptionally with
     * {@link UnsupportedOperationException} without calling the provider.
     */
    @Override
    public @NotNull CompletableFuture<List<RankedBalance>> getTopBalances(@NotNull Currency currency, int offset, int limit) {
        LeaderboardEconomy leaderboard = leaderboard();
        Objects.requireNonNull(currency, "currency");
        if (retired) {
            return notFound();
        }
        Currency resolved = resolve(currency);
        if (resolved == null) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException(
                    "Provider '" + delegate.getName() + "' does not support currency '" + currency.id() + "'"));
        }
        return read(() -> leaderboard.getTopBalances(resolved, offset, limit));
    }

    // --- Shared dispatch ---

    private static MutationRequest convenience(
            MutationRequest.Kind kind, UUID account, @Nullable UUID counterparty, @Nullable BigDecimal amount,
            Currency currency, @Nullable String reason) {

        return request(kind, account, counterparty, amount, currency, null, reason);
    }

    private MutationRequest keyed(
            MutationRequest.Kind kind, UUID account, @Nullable UUID counterparty, @Nullable BigDecimal amount,
            UUID operationId) {

        return request(kind, account, counterparty, amount, defaultCurrency(),
                Objects.requireNonNull(operationId, "operationId"), null);
    }

    @SuppressWarnings("deprecation")
    private static MutationRequest request(
            MutationRequest.Kind kind, UUID account, @Nullable UUID counterparty, @Nullable BigDecimal amount,
            Currency currency, @Nullable UUID operationId, @Nullable String reason) {

        AmountValidator.requirePresent(amount);
        return new MutationRequest(kind, account, counterparty, amount, currency, operationId, null, reason,
                TransactionContext.currentMetadata(), CallerToken.current());
    }

    private CompletableFuture<EconomyResult> run(MutationRequest submitted) {
        if (retired) {
            return retiredResult();
        }
        if (submitted.operationId() != null && !(delegate instanceof TransactionalEconomy)) {
            return CompletableFuture.completedFuture(new EconomyResult.Unsupported("idempotency"));
        }
        Currency currency = resolve(submitted.currency());
        if (currency == null) {
            return CompletableFuture.completedFuture(delegate instanceof MultiCurrencyEconomy
                    ? new EconomyResult.CurrencyNotSupported(submitted.currency())
                    : new EconomyResult.Unsupported("currency"));
        }
        MutationRequest request = validated(submitted, currency);
        if (!authorised(request)) {
            return vetoed(request);
        }
        return Outcomes.normalise(() -> delegate.execute(request), request.operationId())
                .thenApply(result -> publishEntries(result, request.caller(), request.reason(), request.metadata()))
                .copy();
    }

    private @Nullable Currency resolve(Currency requested) {
        Currency defaultCurrency = delegate.defaultCurrency();
        if (defaultCurrency.id().equals(requested.id())) {
            return defaultCurrency;
        }
        if (delegate instanceof MultiCurrencyEconomy multi) {
            for (Currency supported : multi.supportedCurrencies()) {
                if (supported.id().equals(requested.id())) {
                    return supported;
                }
            }
        }
        return null;
    }

    private static MutationRequest validated(MutationRequest request, Currency currency) {
        BigDecimal amount = request.kind() == MutationRequest.Kind.SET
                ? AmountValidator.validateAbsolute(request.amount(), currency)
                : AmountValidator.validateMagnitude(request.amount(), currency);
        if (amount.equals(request.amount()) && currency == request.currency()) {
            return request;
        }
        return new MutationRequest(request.kind(), request.account(), request.counterparty(), amount,
                currency, request.operationId(), request.actor(), request.reason(), request.metadata(),
                request.caller());
    }

    private boolean authorised(MutationRequest request) {
        return switch (request.kind()) {
            case DEPOSIT -> authorised(request, request.account(), TransactionType.DEPOSIT);
            case WITHDRAW -> authorised(request, request.account(), TransactionType.WITHDRAWAL);
            case SET -> authorised(request, request.account(), TransactionType.ADMIN_SET);
            case TRANSFER -> authorised(request, request.account(), TransactionType.TRANSFER_OUT)
                    && authorised(request, Objects.requireNonNull(request.counterparty()), TransactionType.TRANSFER_IN);
        };
    }

    private boolean authorised(MutationRequest request, UUID target, TransactionType type) {
        return interceptors.preAuthorize(
                new InterceptContext(target, request.amount(), type, request.currency(), request.caller(), request));
    }

    @SuppressWarnings("deprecation")
    private CompletableFuture<EconomyResult> bankMutate(
            UUID target, @Nullable BigDecimal requested, TransactionType type,
            Function<BigDecimal, CompletableFuture<EconomyResult>> op) {

        Map<String, String> metadata = TransactionContext.currentMetadata();
        if (metadata.containsKey(Transaction.NATIVE_TYPE_KEY)) {
            throw new IllegalArgumentException(
                    "metadata key " + Transaction.NATIVE_TYPE_KEY + " is reserved for provider entries");
        }
        if (retired) {
            return retiredResult();
        }
        Currency currency = delegate.defaultCurrency();
        BigDecimal amount = AmountValidator.validateMagnitude(requested, currency);
        CallerToken caller = CallerToken.current();

        if (!interceptors.preAuthorize(new InterceptContext(target, amount, type, currency, caller, null))) {
            return vetoed();
        }
        return Outcomes.normalise(() -> op.apply(amount), null)
                .thenApply(result -> publishEntries(result, caller, null, metadata))
                .copy();
    }

    private <T> CompletableFuture<T> read(Supplier<CompletableFuture<T>> call) {
        if (retired) {
            return notFound();
        }
        return Outcomes.read(call);
    }

    private static <T> CompletableFuture<T> notFound() {
        return CompletableFuture.failedFuture(new ProviderNotFoundException(Economy.class));
    }

    private static CompletableFuture<EconomyResult> retiredResult() {
        return CompletableFuture.completedFuture(new EconomyResult.Rejected(
                EconomyResult.Rejected.PROVIDER_RETIRED, RETIRED_MESSAGE));
    }

    private static CompletableFuture<EconomyResult> vetoed() {
        return CompletableFuture.completedFuture(new EconomyResult.Rejected(
                EconomyResult.Rejected.INTERCEPTOR_VETO, "Aborted by pre-authorisation interceptor"));
    }

    private CompletableFuture<EconomyResult> vetoed(MutationRequest request) {
        UUID operationId = request.operationId();
        if (operationId == null || !(delegate instanceof TransactionalEconomy transactional)) {
            return vetoed();
        }
        return Outcomes.read(() -> transactional.findOperation(operationId))
                .handle((found, failure) -> answerVeto(request, operationId, found, failure))
                .thenCompose(Function.identity());
    }

    private static CompletableFuture<EconomyResult> answerVeto(
            MutationRequest request, UUID operationId, @Nullable Optional<EconomyResult.Success> found,
            @Nullable Throwable failure) {

        if (failure != null) {
            Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                    ? failure.getCause() : failure;
            String detail = cause.getMessage() == null ? cause.getClass().getName() : cause.getMessage();
            return indeterminate(operationId, "The operation lookup after a veto failed: " + detail, cause);
        }
        if (found == null) {
            return indeterminate(operationId, "The operation lookup after a veto completed with no value", null);
        }
        if (found.isEmpty()) {
            return vetoed();
        }
        EconomyResult.Success stored = found.get();
        Optional<Fingerprint> committed = Fingerprint.of(stored);
        if (committed.isEmpty()) {
            return indeterminate(operationId,
                    "The stored result of the operation names no readable kind, account, currency or amount", null);
        }
        if (!committed.get().equals(Fingerprint.of(request))) {
            return CompletableFuture.failedFuture(new IdempotencyMismatchException(operationId,
                    "parameters differ from the committed operation"));
        }
        return CompletableFuture.completedFuture(stored.replayed() ? stored : new EconomyResult.Success(
                stored.account(), stored.currency(), stored.newBalance(), stored.transaction(), stored.entries(),
                stored.operationId(), true));
    }

    private static CompletableFuture<EconomyResult> indeterminate(
            UUID operationId, String message, @Nullable Throwable cause) {
        return CompletableFuture.completedFuture(new EconomyResult.Indeterminate(operationId, message, cause));
    }

    private EconomyResult publishEntries(
            EconomyResult result, CallerToken caller, @Nullable String reason, Map<String, String> metadata) {

        if (result instanceof EconomyResult.Success success && !success.replayed()) {
            for (Transaction entry : success.entries()) {
                publish(() -> new EconomyTransactionEvent(annotate(entry, reason, metadata), caller, success.operationId()));
            }
        }
        return result;
    }

    private static Transaction annotate(Transaction entry, @Nullable String reason, Map<String, String> metadata) {
        boolean addReason = entry.reason() == null && reason != null;
        boolean addMetadata = entry.metadata().isEmpty() && !metadata.isEmpty();
        if (!addReason && !addMetadata) {
            return entry;
        }
        return new Transaction(
                entry.id(), entry.type(), entry.actor(), entry.target(), entry.currency(), entry.amount(),
                entry.balanceBefore(), entry.balanceAfter(),
                addReason ? reason : entry.reason(),
                addMetadata ? metadata : entry.metadata(),
                entry.timestamp());
    }

    private void publish(Event event) {
        publish(() -> event);
    }

    private void publish(Supplier<Event> event) {
        try {
            events.publish(event.get());
        } catch (VirtualMachineError error) {
            throw error;
        } catch (Throwable failure) {
            logger.log(Level.WARNING, "Publishing an economy event for provider '" + delegate.getName()
                    + "' failed; the result is returned unchanged", failure);
        }
    }

    private void requireCapability(Capability capability) {
        if (!delegate.supports(capability)) {
            throw new CapabilityNotSupportedException(capability, delegate.getName());
        }
    }

    private MultiCurrencyEconomy multi() {
        if (delegate instanceof MultiCurrencyEconomy m) {
            return m;
        }
        throw unsupported(MultiCurrencyEconomy.class);
    }

    private TransactionalEconomy transactional() {
        if (delegate instanceof TransactionalEconomy t) {
            return t;
        }
        throw unsupported(TransactionalEconomy.class);
    }

    private BankingEconomy banking() {
        if (delegate instanceof BankingEconomy b) {
            return b;
        }
        throw unsupported(BankingEconomy.class);
    }

    private LeaderboardEconomy leaderboard() {
        if (delegate instanceof LeaderboardEconomy l) {
            return l;
        }
        throw unsupported(LeaderboardEconomy.class);
    }

    private UnsupportedOperationException unsupported(Class<?> iface) {
        return new UnsupportedOperationException(
                "Provider '" + delegate.getName() + "' does not implement " + iface.getSimpleName());
    }
}
