package so.alaz.conduit.core.support;

import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.economy.support.AbstractEconomyProvider;
import so.alaz.conduit.api.model.Balance;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionFilter;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.testing.IdempotencyStore;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A single-currency {@link TransactionalEconomy} that serves every request
 * through the fixtures {@link IdempotencyStore}, keyed by the request's
 * operation id, and commits as {@link RecordingNativeEconomy#committed}.
 *
 * <p>An execution of a keyed request blocks inside the store until
 * {@link #release()} is called, so concurrent submissions with the same key
 * find it reserved and wait on it. {@link #entered()} lists every thread that
 * entered {@link #execute(MutationRequest)}, and {@link #executing()} is the
 * thread that runs the execution.
 */
public final class GatedTransactionalEconomy extends AbstractEconomyProvider implements TransactionalEconomy {

    private final IdempotencyStore store = new IdempotencyStore();
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger executions = new AtomicInteger();
    private final List<Thread> entered = new CopyOnWriteArrayList<>();
    private volatile Thread executing;

    public GatedTransactionalEconomy() {
        super("Gated", RecordingNativeEconomy.COINS, Set.of());
    }

    @Override
    public @NotNull CompletableFuture<EconomyResult> execute(@NotNull MutationRequest request) {
        entered.add(Thread.currentThread());
        UUID operationId = request.operationId();
        if (operationId == null) {
            return CompletableFuture.completedFuture(RecordingNativeEconomy.committed(request));
        }
        Object fingerprint = IdempotencyStore.fingerprint(request.kind(), request.account(),
                Objects.toString(request.counterparty()), request.amount().stripTrailingZeros(),
                request.currency().id());
        return CompletableFuture.completedFuture(store.execute(operationId, fingerprint, () -> {
            executions.incrementAndGet();
            executing = Thread.currentThread();
            started.countDown();
            awaitRelease();
            return RecordingNativeEconomy.committed(request);
        }));
    }

    private void awaitRelease() {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the gate was not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Wait until an execution has started and is blocked on the gate.
     *
     * @return whether one started within ten seconds
     * @throws InterruptedException if the waiting thread is interrupted
     */
    public boolean awaitStarted() throws InterruptedException {
        return started.await(10, TimeUnit.SECONDS);
    }

    /** Let every blocked execution complete. */
    public void release() {
        release.countDown();
    }

    /**
     * @return the number of executions that ran an operation
     */
    public int executions() {
        return executions.get();
    }

    /**
     * @return every thread that entered {@link #execute(MutationRequest)}, in
     *         entry order
     */
    public List<Thread> entered() {
        return List.copyOf(entered);
    }

    /**
     * @return the thread that runs the execution, or {@code null} before one started
     */
    public Thread executing() {
        return executing;
    }

    @Override
    public @NotNull CompletableFuture<Optional<EconomyResult.Success>> findOperation(@NotNull UUID operationId) {
        return CompletableFuture.completedFuture(store.find(operationId));
    }

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, int limit) {
        return CompletableFuture.completedFuture(List.of());
    }

    @Override
    public @NotNull CompletableFuture<List<Transaction>> getTransactionHistory(@NotNull UUID uuid, @NotNull TransactionFilter filter) {
        return CompletableFuture.completedFuture(List.of());
    }

    @Override public @NotNull CompletableFuture<Boolean> hasAccount(@NotNull UUID uuid) { return CompletableFuture.completedFuture(true); }
    @Override public @NotNull CompletableFuture<EconomyResult> createAccount(@NotNull UUID uuid) { return CompletableFuture.completedFuture(new EconomyResult.Unsupported("account creation")); }
    @Override public @NotNull CompletableFuture<EconomyResult> deleteAccount(@NotNull UUID uuid) { return CompletableFuture.completedFuture(new EconomyResult.Unsupported("account deletion")); }
    @Override public @NotNull CompletableFuture<EconomyResult> renameAccount(@NotNull UUID uuid, @NotNull String newName) { return CompletableFuture.completedFuture(new EconomyResult.Unsupported("account rename")); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithOwnerOf(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithMembershipTo(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }
    @Override public @NotNull CompletableFuture<Set<UUID>> accountsWithAccessTo(@NotNull UUID uuid) { return CompletableFuture.completedFuture(Set.of()); }
    @Override public @NotNull CompletableFuture<Balance> getBalance(@NotNull UUID uuid) { return CompletableFuture.completedFuture(new Balance(uuid, defaultCurrency(), BigDecimal.ZERO)); }
    @Override public @NotNull CompletableFuture<Boolean> canDeposit(@NotNull UUID uuid, @NotNull BigDecimal amount) { return CompletableFuture.completedFuture(true); }
    @Override public @NotNull CompletableFuture<Boolean> canWithdraw(@NotNull UUID uuid, @NotNull BigDecimal amount) { return CompletableFuture.completedFuture(true); }
}
