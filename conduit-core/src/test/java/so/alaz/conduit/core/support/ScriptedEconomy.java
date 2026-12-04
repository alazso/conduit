package so.alaz.conduit.core.support;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.capability.Capability;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A provider written against the legacy mutation methods whose every mutation
 * answers from a replaceable script. It records each mutation call and counts
 * balance reads.
 */
public final class ScriptedEconomy implements Economy {

    public static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);

    /**
     * One legacy mutation call.
     *
     * @param method       the legacy method name
     * @param account      the target, or the source of a transfer
     * @param counterparty the destination of a transfer, otherwise null
     * @param amount       the amount passed to the provider
     * @param reason       the reason passed to the provider, or null
     */
    public record Call(String method, UUID account, @Nullable UUID counterparty, BigDecimal amount, @Nullable String reason) {
    }

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger balanceReads = new AtomicInteger();
    private volatile Function<Call, CompletableFuture<EconomyResult>> script =
            call -> CompletableFuture.completedFuture(new EconomyResult.Success(call.account(), COINS, BigDecimal.ZERO, null));
    private volatile Supplier<CompletableFuture<Balance>> balance =
            () -> CompletableFuture.completedFuture(new Balance(new UUID(0, 0), COINS, BigDecimal.ZERO));

    /**
     * @param script the answer to every later mutation call
     * @return this provider
     */
    public ScriptedEconomy answering(Function<Call, CompletableFuture<EconomyResult>> script) {
        this.script = script;
        return this;
    }

    /**
     * @param result the result every later mutation call completes with
     * @return this provider
     */
    public ScriptedEconomy answering(EconomyResult result) {
        return answering(call -> CompletableFuture.completedFuture(result));
    }

    /**
     * @param balance the answer to every later balance read
     * @return this provider
     */
    public ScriptedEconomy balances(Supplier<CompletableFuture<Balance>> balance) {
        this.balance = balance;
        return this;
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    public int balanceReads() {
        return balanceReads.get();
    }

    private CompletableFuture<EconomyResult> answer(String method, UUID account, @Nullable UUID counterparty,
                                                    BigDecimal amount, @Nullable String reason) {
        Call call = new Call(method, account, counterparty, amount, reason);
        calls.add(call);
        return script.apply(call);
    }

    @Override public @NotNull String getName() { return "Scripted"; }
    @Override public @NotNull Currency defaultCurrency() { return COINS; }
    @Override public @NotNull Set<Capability> capabilities() { return Set.of(); }

    @Override public @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid) { return CompletableFuture.completedFuture(true); }
    @Override public @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) { return answer("createAccount", uuid, null, BigDecimal.ZERO, null); }
    @Override public @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) { return answer("deleteAccount", uuid, null, BigDecimal.ZERO, null); }
    @Override public @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) { return answer("renameAccount", uuid, null, BigDecimal.ZERO, null); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }

    @Override
    public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) {
        balanceReads.incrementAndGet();
        return balance.get();
    }

    @Override public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) { return CompletableFuture.completedFuture(true); }
    @Override public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) { return CompletableFuture.completedFuture(true); }

    @Override public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount) { return answer("deposit", uuid, null, amount, null); }
    @Override public @NotNull CompletableFuture<EconomyResult> deposit(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) { return answer("deposit", uuid, null, amount, reason); }
    @Override public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) { return answer("withdraw", uuid, null, amount, null); }
    @Override public @NotNull CompletableFuture<EconomyResult> withdraw(@NotNull UUID uuid, @NotNull BigDecimal amount, @NotNull String reason) { return answer("withdraw", uuid, null, amount, reason); }
    @Override public @NotNull CompletableFuture<EconomyResult> set(@NotNull UUID uuid, @NotNull BigDecimal amount) { return answer("set", uuid, null, amount, null); }
    @Override public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount) { return answer("transfer", from, to, amount, null); }
    @Override public @NotNull CompletableFuture<EconomyResult> transfer(@NotNull UUID from, @NotNull UUID to, @NotNull BigDecimal amount, @NotNull String reason) { return answer("transfer", from, to, amount, reason); }
}
