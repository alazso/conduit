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
import so.alaz.conduit.api.economy.TransactionContext;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.event.EconomyAccountEvent;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.exception.CapabilityNotSupportedException;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Decorates an {@link Economy} provider with Conduit's cross-cutting dispatch
 * behaviour:
 *
 * <ul>
 *   <li>synchronous amount validation at the call boundary;</li>
 *   <li>synchronous refusal of a transfer whose source equals its destination;</li>
 *   <li>a synchronous pre-authorisation interceptor pass before the provider is called;</li>
 *   <li>normalisation of every provider failure by {@link Outcomes};</li>
 *   <li>one post-commit {@link EconomyTransactionEvent} per entry of a fresh
 *       {@link EconomyResult.Success}, and none for any other outcome.</li>
 * </ul>
 *
 * <p>The dispatcher implements <em>every</em> Conduit economy interface
 * ({@link MultiCurrencyEconomy}, {@link TransactionalEconomy},
 * {@link BankingEconomy}, {@link LeaderboardEconomy}) and routes each mutating
 * method through the same pipeline, so dispatch is uniform regardless of which
 * interface a consumer resolves. Extension methods delegate only when the
 * wrapped provider actually implements the interface; calling one against a
 * provider that does not throws {@link UnsupportedOperationException} with a
 * clear message rather than a {@link ClassCastException}. The registry hands out
 * this dispatcher only for interfaces the delegate genuinely supports (resolution
 * is by registered type), so the guards are defensive against manual casts.
 *
 * <p>The caller identity and builder metadata are captured synchronously (from
 * the {@link CallerToken} / {@link TransactionContext} scopes) before the
 * provider is called. An event carries a copy of the provider's entry that takes
 * the call's reason only when the entry has none, and the captured metadata only
 * when the entry has none; ids, amounts and balances are the provider's. A
 * failed publication is logged and never changes the result.
 */
@ApiStatus.Internal
public final class EconomyDispatcher implements
        MultiCurrencyEconomy, TransactionalEconomy, BankingEconomy, LeaderboardEconomy {

    private final Economy delegate;
    private final InterceptorBus interceptors;
    private final EventPublisher events;
    private final Logger logger;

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
        return Outcomes.read(() -> delegate.hasAccount(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) {
        return Outcomes.read(() -> delegate.accountsWithOwnerOf(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) {
        return Outcomes.read(() -> delegate.accountsWithMembershipTo(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) {
        return Outcomes.read(() -> delegate.accountsWithAccessTo(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) {
        return Outcomes.read(() -> delegate.getBalance(uuid));
    }

    @Override
    public @NotNull CompletableFuture<Map<UUID, Balance>> getBalances(@NotNull Collection<UUID> uuids) {
        return Outcomes.read(() -> delegate.getBalances(uuids));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        requireCapability(Capability.ECONOMY_PREFLIGHT);
        return Outcomes.read(() -> delegate.canDeposit(uuid, amount));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        requireCapability(Capability.ECONOMY_PREFLIGHT);
        return Outcomes.read(() -> delegate.canWithdraw(uuid, amount));
    }

    // --- Account lifecycle (account events) ---

    @Override
    public @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) {
        return delegate.hasAccount(uuid).thenCompose(existed -> delegate.createAccount(uuid).thenApply(result -> {
            if (result.isSuccess() && !existed) {
                publish(new EconomyAccountEvent(uuid, AccountEventType.CREATED));
            }
            return result;
        }));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) {
        return delegate.deleteAccount(uuid).thenApply(result -> {
            if (result.isSuccess()) {
                publish(new EconomyAccountEvent(uuid, AccountEventType.DELETED));
            }
            return result;
        });
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        return delegate.renameAccount(uuid, newName).thenApply(result -> {
            if (result.isSuccess()) {
                publish(new EconomyAccountEvent(uuid, AccountEventType.RENAMED));
            }
            return result;
        });
    }

    // --- Base mutations (validation + interceptor + transaction events) ---

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return depositInternal(uuid, amount, null);
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) {
        return depositInternal(uuid, amount, reason);
    }

    private CompletableFuture<EconomyResult> depositInternal(UUID uuid, BigDecimal amount, @Nullable String reason) {
        BigDecimal checked = AmountValidator.validateMagnitude(amount, defaultCurrency());
        return mutate(uuid, checked, defaultCurrency(), TransactionType.DEPOSIT, reason,
                reason == null ? () -> delegate.deposit(uuid, checked) : () -> delegate.deposit(uuid, checked, reason));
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
        BigDecimal checked = AmountValidator.validateMagnitude(amount, defaultCurrency());
        return mutate(uuid, checked, defaultCurrency(), TransactionType.WITHDRAWAL, reason,
                reason == null ? () -> delegate.withdraw(uuid, checked) : () -> delegate.withdraw(uuid, checked, reason));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        BigDecimal checked = AmountValidator.validateAbsolute(amount, defaultCurrency());
        return mutate(uuid, checked, defaultCurrency(), TransactionType.ADMIN_SET, null, () -> delegate.set(uuid, checked));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount) {
        requireDistinctAccounts(from, to);
        return transferInternal(from, to, amount, defaultCurrency(), null,
                checked -> delegate.transfer(from, to, checked));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull String reason) {
        requireDistinctAccounts(from, to);
        return transferInternal(from, to, amount, defaultCurrency(), reason,
                checked -> delegate.transfer(from, to, checked, reason));
    }

    // --- Multi-currency ---

    @Override
    public @NotNull Set<Currency> supportedCurrencies() {
        return multi().supportedCurrencies();
    }

    @Override
    public @NotNull CompletableFuture<Boolean> accountSupportsCurrency(@NotNull UUID uuid, @NotNull Currency currency) {
        MultiCurrencyEconomy multi = multi();
        return Outcomes.read(() -> multi.accountSupportsCurrency(uuid, currency));
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid, @NotNull Currency currency) {
        MultiCurrencyEconomy multi = multi();
        return Outcomes.read(() -> multi.getBalance(uuid, currency));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull Currency currency) {
        BigDecimal checked = AmountValidator.validateMagnitude(amount, currency);
        MultiCurrencyEconomy multi = multi();
        return mutate(uuid, checked, currency, TransactionType.DEPOSIT, null, () -> multi.deposit(uuid, checked, currency));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull Currency currency) {
        BigDecimal checked = AmountValidator.validateMagnitude(amount, currency);
        MultiCurrencyEconomy multi = multi();
        return mutate(uuid, checked, currency, TransactionType.WITHDRAWAL, null, () -> multi.withdraw(uuid, checked, currency));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull Currency currency) {
        BigDecimal checked = AmountValidator.validateMagnitude(amount, currency);
        MultiCurrencyEconomy multi = multi();
        return transferInternal(from, to, checked, currency, null, normalised -> multi.transfer(from, to, normalised, currency));
    }

    // --- Transactional ---

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, int limit) {
        TransactionalEconomy tx = transactional();
        return Outcomes.read(() -> tx.getTransactionHistory(uuid, limit));
    }

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, @NotNull TransactionFilter filter) {
        TransactionalEconomy tx = transactional();
        return Outcomes.read(() -> tx.getTransactionHistory(uuid, filter));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> depositIdempotent(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        TransactionalEconomy tx = transactional();
        return idempotent(uuid, amount, TransactionType.DEPOSIT, operationId,
                checked -> tx.depositIdempotent(uuid, checked, operationId));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> withdrawIdempotent(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        TransactionalEconomy tx = transactional();
        return idempotent(uuid, amount, TransactionType.WITHDRAWAL, operationId,
                checked -> tx.withdrawIdempotent(uuid, checked, operationId));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> transferIdempotent(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull UUID operationId) {
        TransactionalEconomy tx = transactional();
        requireDistinctAccounts(from, to);
        return idempotent(from, amount, TransactionType.TRANSFER_OUT, operationId,
                checked -> tx.transferIdempotent(from, to, checked, operationId));
    }

    // --- Banking ---

    @Override
    public @NotNull CompletableFuture<EconomyResult> createBank(@NotNull String name, @NotNull UUID owner) {
        return banking().createBank(name, owner);
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> deleteBank(@NotNull String name) {
        return banking().deleteBank(name);
    }

    @Override
    public @NotNull CompletableFuture<List<String>> getBanks() {
        BankingEconomy banking = banking();
        return Outcomes.read(banking::getBanks);
    }

    @Override
    public @NotNull CompletableFuture<Balance> getBankBalance(@NotNull String name) {
        BankingEconomy banking = banking();
        return Outcomes.read(() -> banking.getBankBalance(name));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> bankDeposit(@NotNull String name, @NotNull UUID depositor, @NotNull BigDecimal amount) {
        BigDecimal checked = AmountValidator.validateMagnitude(amount, defaultCurrency());
        BankingEconomy banking = banking();
        return mutate(depositor, checked, defaultCurrency(), TransactionType.BANK_DEPOSIT, null,
                () -> banking.bankDeposit(name, depositor, checked));
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> bankWithdraw(@NotNull String name, @NotNull UUID withdrawer, @NotNull BigDecimal amount) {
        BigDecimal checked = AmountValidator.validateMagnitude(amount, defaultCurrency());
        BankingEconomy banking = banking();
        return mutate(withdrawer, checked, defaultCurrency(), TransactionType.BANK_WITHDRAWAL, null,
                () -> banking.bankWithdraw(name, withdrawer, checked));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> isBankOwner(@NotNull String name, @NotNull UUID uuid) {
        BankingEconomy banking = banking();
        return Outcomes.read(() -> banking.isBankOwner(name, uuid));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> isBankMember(@NotNull String name, @NotNull UUID uuid) {
        BankingEconomy banking = banking();
        return Outcomes.read(() -> banking.isBankMember(name, uuid));
    }

    @Override
    public @NotNull CompletableFuture<Set<UUID>> getBankMembers(@NotNull String name) {
        BankingEconomy banking = banking();
        return Outcomes.read(() -> banking.getBankMembers(name));
    }

    @Override
    public @NotNull CompletableFuture<Boolean> playerHasBankPermission(@NotNull String bank, @NotNull UUID uuid, @NotNull AccountPermission permission) {
        BankingEconomy banking = banking();
        return Outcomes.read(() -> banking.playerHasBankPermission(bank, uuid, permission));
    }

    @Override
    public @NotNull CompletableFuture<OperationResult> setBankMemberPermission(
            @NotNull String bank, @NotNull UUID member, @NotNull AccountPermission permission, boolean granted) {
        return banking().setBankMemberPermission(bank, member, permission, granted);
    }

    @Override
    public @NotNull CompletableFuture<Set<AccountPermission>> getBankMemberPermissions(@NotNull String bank, @NotNull UUID uuid) {
        BankingEconomy banking = banking();
        return Outcomes.read(() -> banking.getBankMemberPermissions(bank, uuid));
    }

    // --- Leaderboard ---

    @Override
    public @NotNull CompletableFuture<List<RankedBalance>> getTopBalances(int offset, int limit) {
        LeaderboardEconomy leaderboard = leaderboard();
        return Outcomes.read(() -> leaderboard.getTopBalances(offset, limit));
    }

    // --- Shared dispatch ---

    @SuppressWarnings("deprecation")
    private CompletableFuture<EconomyResult> mutate(
            UUID target, BigDecimal amount, Currency currency, TransactionType type, @Nullable String reason,
            Supplier<CompletableFuture<EconomyResult>> op) {

        CallerToken caller = CallerToken.current();
        Map<String, String> metadata = TransactionContext.currentMetadata();

        if (!interceptors.preAuthorize(new InterceptContext(target, amount, type, currency, caller, null))) {
            return vetoed();
        }

        return Outcomes.normalise(op, null)
                .thenApply(result -> publishEntries(result, caller, reason, metadata));
    }

    /**
     * Transfers run the interceptor for both legs ({@code TRANSFER_OUT} for the
     * source and {@code TRANSFER_IN} for the recipient), so either endpoint can
     * be vetoed.
     */
    @SuppressWarnings("deprecation")
    private CompletableFuture<EconomyResult> transferInternal(
            UUID from, UUID to, BigDecimal requested, Currency currency, @Nullable String reason,
            Function<BigDecimal, CompletableFuture<EconomyResult>> op) {

        requireDistinctAccounts(from, to);
        BigDecimal amount = AmountValidator.validateMagnitude(requested, currency);
        CallerToken caller = CallerToken.current();
        Map<String, String> metadata = TransactionContext.currentMetadata();

        if (!interceptors.preAuthorize(new InterceptContext(from, amount, TransactionType.TRANSFER_OUT, currency, caller, null))
                || !interceptors.preAuthorize(new InterceptContext(to, amount, TransactionType.TRANSFER_IN, currency, caller, null))) {
            return vetoed();
        }

        return Outcomes.normalise(() -> op.apply(amount), null)
                .thenApply(result -> publishEntries(result, caller, reason, metadata));
    }

    private CompletableFuture<EconomyResult> idempotent(
            UUID target, BigDecimal requested, TransactionType type, UUID operationId,
            Function<BigDecimal, CompletableFuture<EconomyResult>> op) {

        BigDecimal amount = AmountValidator.validateMagnitude(requested, defaultCurrency());
        CallerToken caller = CallerToken.current();

        if (!interceptors.preAuthorize(new InterceptContext(target, amount, type, defaultCurrency(), caller, null))) {
            return vetoed();
        }
        return Outcomes.normalise(() -> op.apply(amount), operationId);
    }

    private static CompletableFuture<EconomyResult> vetoed() {
        return CompletableFuture.completedFuture(new EconomyResult.Rejected(
                EconomyResult.Rejected.INTERCEPTOR_VETO, "Aborted by pre-authorisation interceptor"));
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

    private static void requireDistinctAccounts(UUID from, UUID to) {
        if (from.equals(to)) {
            throw new IllegalArgumentException("Cannot transfer from an account to itself: " + from);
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
