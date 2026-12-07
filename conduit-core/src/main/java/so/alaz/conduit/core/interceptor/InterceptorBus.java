package so.alaz.conduit.core.interceptor;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.event.EconomyTransactionInterceptor;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Holds registered {@link EconomyTransactionInterceptor}s and runs the
 * synchronous pre-authorisation pass before an economy operation begins.
 *
 * <p>Interceptors run in descending {@link ServicePriority} order; within equal
 * priority, registration order is preserved. The first interceptor to veto
 * aborts the pass and short-circuits the rest. An interceptor that throws
 * vetoes the operation: the throwable is logged with the name of the plugin
 * that registered the interceptor and does not leave {@link #preAuthorize}.
 * A {@link VirtualMachineError} is not caught.
 */
@ApiStatus.Internal
public final class InterceptorBus {

    private record Entry(EconomyTransactionInterceptor interceptor, Plugin plugin, ServicePriority priority, long seq) {}

    private final CopyOnWriteArrayList<Entry> entries = new CopyOnWriteArrayList<>();
    private final AtomicLong sequence = new AtomicLong();
    private final Logger logger;

    /**
     * Create a bus that logs interceptor failures to the {@code Conduit} logger.
     */
    public InterceptorBus() {
        this(Logger.getLogger("Conduit"));
    }

    /**
     * Create a bus that logs interceptor failures to the given logger.
     *
     * @param logger the logger for interceptor failures
     */
    public InterceptorBus(@NotNull Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Register an interceptor.
     *
     * @param interceptor the interceptor
     * @param plugin      the registering plugin
     * @param priority    the priority (highest runs first)
     */
    public void register(@NotNull EconomyTransactionInterceptor interceptor, @NotNull Plugin plugin, @NotNull ServicePriority priority) {
        entries.add(new Entry(interceptor, plugin, priority, sequence.getAndIncrement()));
    }

    /**
     * Remove a registered interceptor (by identity).
     *
     * @param interceptor the interceptor to remove
     */
    public void unregister(@NotNull EconomyTransactionInterceptor interceptor) {
        entries.removeIf(e -> e.interceptor() == interceptor);
    }

    /**
     * Remove every interceptor registered by {@code plugin}.
     *
     * @param plugin the registering plugin, compared by identity
     */
    public void unregisterAll(@NotNull Plugin plugin) {
        entries.removeIf(e -> e.plugin() == plugin);
    }

    /**
     * Remove every registered interceptor.
     */
    public void clear() {
        entries.clear();
    }

    /**
     * Run the synchronous pre-authorisation pass. An interceptor that returns
     * {@code false} or throws vetoes the operation.
     *
     * @param context the operation about to be attempted
     * @return {@code true} if all interceptors allow the operation; {@code false}
     *         if any vetoes it
     */
    public boolean preAuthorize(@NotNull InterceptContext context) {
        for (Entry entry : ordered()) {
            if (!allows(entry, context)) {
                return false;
            }
        }
        return true;
    }

    private boolean allows(Entry entry, InterceptContext context) {
        try {
            return entry.interceptor().intercept(context);
        } catch (VirtualMachineError error) {
            throw error;
        } catch (Throwable failure) {
            logger.log(Level.WARNING, "Economy interceptor registered by " + entry.plugin().getName()
                    + " threw during pre-authorisation of " + context.type() + " for " + context.target()
                    + "; the operation is vetoed", failure);
            return false;
        }
    }

    /**
     * @return the number of registered interceptors
     */
    public int size() {
        return entries.size();
    }

    private List<Entry> ordered() {
        return entries.stream()
                .sorted(Comparator
                        .comparingInt((Entry e) -> e.priority().ordinal()).reversed()
                        .thenComparingLong(Entry::seq))
                .toList();
    }
}
