package so.alaz.conduit.bridge.essentialsx;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The calling thread stands in for the host thread while {@code onHost} is
 * set; the scheduler queues tasks and runs them only when the test asks.
 */
class HostThreadExecutorTest {

    private static final BigDecimal TEN = new BigDecimal("10.00");

    private volatile boolean onHost;
    private final Queue<Runnable> scheduled = new ConcurrentLinkedQueue<>();
    private final HostThreadExecutor writes = new HostThreadExecutor(() -> onHost, scheduled::add);
    private final List<String> trace = new CopyOnWriteArrayList<>();

    @Test
    void task_submitted_on_the_host_thread_runs_before_execute_returns() {
        onHost = true;

        writes.execute(() -> trace.add("task"));

        assertThat(trace).containsExactly("task");
        assertThat(scheduled).isEmpty();
    }

    @Test
    void task_submitted_during_a_host_change_runs_after_it() {
        onHost = true;

        writes.hostChangeStarted();
        writes.execute(() -> trace.add("bridge"));
        trace.add("host write");
        writes.hostChangeFinished();
        runScheduled();

        assertThat(trace).containsExactly("host write", "bridge");
    }

    @Test
    void task_submitted_after_a_host_change_runs_before_execute_returns() {
        onHost = true;
        writes.hostChangeStarted();
        writes.hostChangeStarted();
        writes.hostChangeFinished();
        writes.hostChangeFinished();
        writes.hostChangeFinished();

        writes.execute(() -> trace.add("task"));

        assertThat(trace).containsExactly("task");
    }

    @Test
    void host_change_reported_off_the_host_thread_is_ignored() {
        writes.hostChangeStarted();
        onHost = true;

        writes.execute(() -> trace.add("task"));

        assertThat(trace).containsExactly("task");
    }

    @Test
    void task_submitted_inside_a_task_runs_after_it() {
        onHost = true;

        writes.execute(() -> {
            writes.execute(() -> trace.add("inner"));
            trace.add("outer");
        });
        runScheduled();

        assertThat(trace).containsExactly("outer", "inner");
    }

    @Test
    void close_runs_the_tasks_the_scheduler_dropped_once() {
        writes.execute(() -> trace.add("first"));
        writes.execute(() -> trace.add("second"));

        onHost = true;
        writes.close();
        runScheduled();

        assertThat(trace).containsExactly("first", "second");
    }

    @Test
    void task_the_scheduler_ran_is_not_run_again_on_close() {
        writes.execute(() -> trace.add("task"));
        runScheduled();

        writes.close();

        assertThat(trace).containsExactly("task");
    }

    @Test
    void after_close_a_task_that_cannot_run_at_once_is_refused() {
        writes.close();

        Throwable refusal = catchThrowable(() -> writes.execute(() -> trace.add("late")));
        onHost = true;
        writes.execute(() -> trace.add("inline"));

        assertThat(refusal).isInstanceOf(RejectedExecutionException.class);
        assertThat(scheduled).isEmpty();
        assertThat(trace).containsExactly("inline");
    }

    @Test
    void task_the_scheduler_refuses_is_refused_and_not_run_on_close() {
        IllegalStateException disabled = new IllegalStateException("plugin disabled");
        HostThreadExecutor refusing = new HostThreadExecutor(() -> false, task -> {
            throw disabled;
        });

        Throwable refusal = catchThrowable(() -> refusing.execute(() -> trace.add("task")));
        refusing.close();

        assertThat(refusal).isInstanceOf(RejectedExecutionException.class).hasCause(disabled);
        assertThat(trace).isEmpty();
    }

    @Test
    void balance_change_the_scheduler_dropped_completes_on_close() {
        UUID account = UUID.randomUUID();
        FakeEssentialsBackend backend = new FakeEssentialsBackend();
        backend.join(account);
        EssentialsXEconomy economy = new EssentialsXEconomy(backend, Runnable::run, writes);

        CompletableFuture<EconomyResult> deposit = economy.deposit(account, TEN);
        assertThat(deposit).isNotDone();
        onHost = true;
        writes.close();

        assertThat(deposit.join()).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.newBalance()).isEqualByComparingTo("10.00"));
        assertThat(backend.stored(account)).isEqualByComparingTo("10.00");
    }

    @Test
    void balance_change_after_close_is_Rejected_shutting_down_and_writes_nothing() {
        UUID account = UUID.randomUUID();
        FakeEssentialsBackend backend = new FakeEssentialsBackend();
        backend.join(account);
        Executor scheduler = task -> {
            throw new IllegalStateException("plugin disabled");
        };
        EssentialsXEconomy refused = new EssentialsXEconomy(backend, Runnable::run,
                new HostThreadExecutor(() -> false, scheduler));
        EssentialsXEconomy closed = new EssentialsXEconomy(backend, Runnable::run, writes);
        writes.close();

        List<EconomyResult> results = List.of(
                refused.deposit(account, TEN).join(),
                closed.deposit(account, TEN).join(),
                closed.transfer(account, UUID.randomUUID(), TEN).join(),
                closed.set(account, TEN).join());

        assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOfSatisfying(
                EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.SHUTTING_DOWN)));
        assertThat(backend.writeAttempts()).isZero();
    }

    private void runScheduled() {
        Runnable next;
        while ((next = scheduled.poll()) != null) {
            next.run();
        }
    }
}
