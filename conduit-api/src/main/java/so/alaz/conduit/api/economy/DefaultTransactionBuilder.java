package so.alaz.conduit.api.economy;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Default {@link TransactionBuilder} that records a single operation and its
 * refinements and, on {@link #execute()}, submits them as one
 * {@link MutationRequest} through {@link Economy#execute(MutationRequest)} of
 * the owning {@link Economy}.
 *
 * <p>Package-private and lives in {@code conduit-api} (not {@code conduit-core})
 * because {@link Economy#transaction()} is a default method and the API module
 * must not depend on the runtime module.
 */
final class DefaultTransactionBuilder implements TransactionBuilder {

    private final Economy economy;
    private final Map<String, String> metadata = new LinkedHashMap<>();

    private MutationRequest.Kind kind;
    private UUID primary;
    private UUID destination;
    private BigDecimal amount;
    private String reason;
    private Currency currency;
    private UUID operationId;
    private UUID actor;

    DefaultTransactionBuilder(@NotNull Economy economy) {
        this.economy = economy;
    }

    @Override
    public @NotNull TransactionBuilder withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return operation(MutationRequest.Kind.WITHDRAW, uuid, null, amount);
    }

    @Override
    public @NotNull TransactionBuilder deposit(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return operation(MutationRequest.Kind.DEPOSIT, uuid, null, amount);
    }

    @Override
    public @NotNull TransactionBuilder set(@NotNull UUID uuid, @NotNull BigDecimal amount) {
        return operation(MutationRequest.Kind.SET, uuid, null, amount);
    }

    @Override
    public @NotNull TransactionBuilder transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount) {
        return operation(MutationRequest.Kind.TRANSFER, from, to, amount);
    }

    @Override
    public @NotNull TransactionBuilder reason(@NotNull String reason) {
        this.reason = reason;
        return this;
    }

    @Override
    public @NotNull TransactionBuilder actor(@NotNull UUID actor) {
        this.actor = actor;
        return this;
    }

    @Override
    public @NotNull TransactionBuilder metadata(@NotNull String key, @NotNull String value) {
        this.metadata.put(key, value);
        return this;
    }

    @Override
    public @NotNull TransactionBuilder currency(@NotNull Currency currency) {
        this.currency = currency;
        return this;
    }

    @Override
    public @NotNull TransactionBuilder idempotencyKey(@NotNull UUID operationId) {
        this.operationId = operationId;
        return this;
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> execute() {
        if (kind == null) {
            throw new IllegalStateException(
                    "No operation configured on TransactionBuilder; call withdraw/deposit/set/transfer first");
        }
        if (amount == null) {
            throw new IllegalArgumentException("Amount cannot be null");
        }
        return economy.execute(new MutationRequest(kind, primary, destination, amount,
                currency != null ? currency : economy.defaultCurrency(), operationId, actor, reason, metadata,
                CallerToken.current()));
    }

    private TransactionBuilder operation(MutationRequest.Kind kind, UUID primary, @Nullable UUID destination,
                                         BigDecimal amount) {
        if (this.kind != null) {
            throw new IllegalStateException("TransactionBuilder already has a configured operation: " + this.kind);
        }
        this.kind = kind;
        this.primary = primary;
        this.destination = destination;
        this.amount = amount;
        return this;
    }
}
