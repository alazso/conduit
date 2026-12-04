package so.alaz.conduit.api.economy.support;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Base class for native {@link Economy} providers.
 *
 * <p>A native provider implements {@link #execute(MutationRequest)} and no other
 * mutation method. The legacy mutation methods of {@link Economy}, and methods
 * with the signatures of the three {@link MultiCurrencyEconomy} mutation
 * overloads, are final here: each builds one {@link MutationRequest} and calls
 * {@link #execute(MutationRequest)} once. A subclass that implements
 * {@link MultiCurrencyEconomy} therefore writes one mutation method. A provider
 * that implements the legacy methods itself (a bridge) does not extend this
 * class and inherits the default {@link Economy#execute(MutationRequest)}.
 *
 * <p>The requests built by the final methods carry the caller from
 * {@link CallerToken#current()}, empty metadata, no actor and no operation id.
 *
 * <p>The class also holds the name, default currency and capability set, and
 * offers helpers for building {@link EconomyResult.Success} outcomes and
 * {@link Transaction} records with derived before and after balances. The
 * account and balance storage model is left to the subclass.
 *
 * <p>Providers do <em>not</em> publish events or run interceptors: Conduit's
 * dispatch layer owns both. Providers only return accurate
 * {@link EconomyResult}s.
 */
@ApiStatus.AvailableSince("1.0.0")
public abstract class AbstractEconomyProvider implements Economy {

    private final String name;
    private final Currency defaultCurrency;
    private final Set<Capability> capabilities;

    /**
     * @param name            the provider display name
     * @param defaultCurrency the default currency
     * @param capabilities    the declared fine-grained capabilities
     */
    protected AbstractEconomyProvider(@NotNull String name, @NotNull Currency defaultCurrency,
                                      @NotNull Set<Capability> capabilities) {
        this.name = Objects.requireNonNull(name, "name");
        this.defaultCurrency = Objects.requireNonNull(defaultCurrency, "defaultCurrency");
        this.capabilities = Set.copyOf(capabilities);
    }

    @Override
    public @NotNull String getName() {
        return name;
    }

    @Override
    public @NotNull Currency defaultCurrency() {
        return defaultCurrency;
    }

    /**
     * A subclass implements {@link #execute(MutationRequest)}, so it requires
     * contract 1.1.
     *
     * @return {@code "1.1"}
     */
    @Override
    public @NotNull String requiredApiVersion() {
        return "1.1";
    }

    @Override
    public @NotNull Set<Capability> capabilities() {
        return capabilities;
    }

    /**
     * Perform one money mutation. This is the only mutation method a native
     * provider implements.
     *
     * @param request the mutation to perform
     * @return a future resolving the result
     */
    @Override
    @ApiStatus.AvailableSince("1.1.0")
    public abstract @NotNull CompletableFuture<EconomyResult> execute(@NotNull MutationRequest request);

    /**
     * Builds a {@link MutationRequest.Kind#DEPOSIT} request in the default
     * currency and calls {@link #execute(MutationRequest)}.
     */
    @Override
    public final @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return submit(MutationRequest.Kind.DEPOSIT, uuid, null, amount, defaultCurrency(), null);
    }

    /**
     * Builds a {@link MutationRequest.Kind#DEPOSIT} request in the default
     * currency with {@code reason} and calls {@link #execute(MutationRequest)}.
     */
    @Override
    public final @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount,
                                                                   @NotNull String reason) {
        return submit(MutationRequest.Kind.DEPOSIT, uuid, null, amount, defaultCurrency(), reason);
    }

    /**
     * Builds a {@link MutationRequest.Kind#DEPOSIT} request in {@code currency}
     * and calls {@link #execute(MutationRequest)}. Has the signature of
     * {@link MultiCurrencyEconomy#deposit(UUID, BigDecimal, Currency)}.
     *
     * @param uuid     the account to credit
     * @param amount   the positive magnitude to deposit
     * @param currency the currency to deposit
     * @return a future resolving the result
     */
    public final @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount,
                                                                   @NotNull Currency currency) {
        return submit(MutationRequest.Kind.DEPOSIT, uuid, null, amount, currency, null);
    }

    /**
     * Builds a {@link MutationRequest.Kind#WITHDRAW} request in the default
     * currency and calls {@link #execute(MutationRequest)}.
     */
    @Override
    public final @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return submit(MutationRequest.Kind.WITHDRAW, uuid, null, amount, defaultCurrency(), null);
    }

    /**
     * Builds a {@link MutationRequest.Kind#WITHDRAW} request in the default
     * currency with {@code reason} and calls {@link #execute(MutationRequest)}.
     */
    @Override
    public final @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount,
                                                                    @NotNull String reason) {
        return submit(MutationRequest.Kind.WITHDRAW, uuid, null, amount, defaultCurrency(), reason);
    }

    /**
     * Builds a {@link MutationRequest.Kind#WITHDRAW} request in {@code currency}
     * and calls {@link #execute(MutationRequest)}. Has the signature of
     * {@link MultiCurrencyEconomy#withdraw(UUID, BigDecimal, Currency)}.
     *
     * @param uuid     the account to debit
     * @param amount   the positive magnitude to withdraw
     * @param currency the currency to withdraw
     * @return a future resolving the result
     */
    public final @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount,
                                                                    @NotNull Currency currency) {
        return submit(MutationRequest.Kind.WITHDRAW, uuid, null, amount, currency, null);
    }

    /**
     * Builds a {@link MutationRequest.Kind#SET} request in the default currency
     * and calls {@link #execute(MutationRequest)}.
     */
    @Override
    public final @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return submit(MutationRequest.Kind.SET, uuid, null, amount, defaultCurrency(), null);
    }

    /**
     * Builds a {@link MutationRequest.Kind#TRANSFER} request in the default
     * currency and calls {@link #execute(MutationRequest)}.
     *
     * @throws IllegalArgumentException if {@code from} equals {@code to}
     */
    @Override
    public final @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to,
                                                                    @NotNull BigDecimal amount) {
        return submit(MutationRequest.Kind.TRANSFER, from, to, amount, defaultCurrency(), null);
    }

    /**
     * Builds a {@link MutationRequest.Kind#TRANSFER} request in the default
     * currency with {@code reason} and calls {@link #execute(MutationRequest)}.
     *
     * @throws IllegalArgumentException if {@code from} equals {@code to}
     */
    @Override
    public final @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to,
                                                                    @NotNull BigDecimal amount,
                                                                    @NotNull String reason) {
        return submit(MutationRequest.Kind.TRANSFER, from, to, amount, defaultCurrency(), reason);
    }

    /**
     * Builds a {@link MutationRequest.Kind#TRANSFER} request in {@code currency}
     * and calls {@link #execute(MutationRequest)}. Has the signature of
     * {@link MultiCurrencyEconomy#transfer(UUID, UUID, BigDecimal, Currency)}.
     *
     * @param from     the source account
     * @param to       the destination account
     * @param amount   the positive magnitude to transfer
     * @param currency the currency to transfer
     * @return a future resolving the result
     * @throws IllegalArgumentException if {@code from} equals {@code to}
     */
    public final @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to,
                                                                    @NotNull BigDecimal amount,
                                                                    @NotNull Currency currency) {
        return submit(MutationRequest.Kind.TRANSFER, from, to, amount, currency, null);
    }

    private CompletableFuture<EconomyResult> submit(MutationRequest.Kind kind, UUID account, @Nullable UUID counterparty,
                                                    BigDecimal amount, Currency currency, @Nullable String reason) {
        return execute(new MutationRequest(kind, account, counterparty, amount, currency, null, null, reason,
                Map.of(), CallerToken.current()));
    }

    /**
     * Build a success in the default currency.
     *
     * @param account    the affected account
     * @param newBalance the resulting balance
     * @param transaction the recorded transaction, or {@code null}
     * @return a success result
     */
    protected @NotNull EconomyResult.Success success(@NotNull UUID account, @NotNull BigDecimal newBalance,
                                                     @Nullable Transaction transaction) {
        return new EconomyResult.Success(account, defaultCurrency, newBalance, transaction);
    }

    /**
     * Build a success in a specific currency.
     *
     * @param account     the affected account
     * @param currency    the currency involved
     * @param newBalance  the resulting balance
     * @param transaction the recorded transaction, or {@code null}
     * @return a success result
     */
    protected @NotNull EconomyResult.Success success(@NotNull UUID account, @NotNull Currency currency,
                                                     @NotNull BigDecimal newBalance, @Nullable Transaction transaction) {
        return new EconomyResult.Success(account, currency, newBalance, transaction);
    }

    /**
     * @param balance   the current balance
     * @param requested the requested amount
     * @return an insufficient-funds result in the default currency
     */
    protected @NotNull EconomyResult insufficient(@NotNull BigDecimal balance, @NotNull BigDecimal requested) {
        return new EconomyResult.InsufficientFunds(balance, requested, defaultCurrency);
    }

    /**
     * Synthesise a transaction record with before/after derived from the type.
     *
     * @param type     the transaction type
     * @param target   the affected account
     * @param currency the currency involved
     * @param amount   the magnitude moved
     * @param after    the post-operation balance
     * @param actor    the initiating player, or {@code null}
     * @param reason   a human-readable reason, or {@code null}
     * @param metadata economy-scoped audit tags
     * @return a fresh transaction
     */
    protected @NotNull Transaction transaction(
            @NotNull TransactionType type, @NotNull UUID target, @NotNull Currency currency,
            @NotNull BigDecimal amount, @NotNull BigDecimal after, @Nullable UUID actor,
            @Nullable String reason, @NotNull Map<String, String> metadata) {

        BigDecimal before = switch (type) {
            case DEPOSIT, BANK_DEPOSIT, TRANSFER_IN -> after.subtract(amount);
            case WITHDRAWAL, BANK_WITHDRAWAL, TRANSFER_OUT -> after.add(amount);
            default -> after;
        };
        return new Transaction(UUID.randomUUID(), type, actor, target, currency, amount, before, after,
                reason, metadata, Instant.now());
    }
}
