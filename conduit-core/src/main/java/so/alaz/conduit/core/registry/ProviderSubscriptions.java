package so.alaz.conduit.core.registry;

import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.economy.Economy;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The provider subscriptions of one registry and their delivery queue.
 *
 * <p>The subscription list is guarded by the registry lock: {@link #add},
 * {@link #remove}, both {@code removeAll} methods, {@link #enqueueFirst} and
 * {@link #enqueueChange} are always invoked under it, so the queue holds the
 * deliveries in the order of the registry's changes. {@link #retire},
 * {@link Delivery#ready()} and {@link #drain} are invoked after the registry
 * lock is released.
 *
 * <p>One thread at a time drains the queue, in order, and stops at the first
 * delivery that is not ready. A thread that cannot become the drainer returns
 * at once; the drainer checks the queue again before it leaves, so a delivery
 * made ready meanwhile is not left behind. The first call of a subscription
 * made on the draining thread, from inside a call, runs at once through
 * {@link #deliverFirst}: no delivery queued before it targets that
 * subscription, and the ones queued after it are handed out by the same
 * thread later. Each call holds the monitor of its subscription and re-reads
 * its liveness first, so no call starts after {@link #retire} has returned for
 * that subscription.
 */
final class ProviderSubscriptions {

    /** One subscription; {@code live} is guarded by the subscription's monitor. */
    static final class Subscription {

        private final Class<? extends Economy> service;
        private final Plugin plugin;
        private final Consumer<Object> consumer;
        private boolean live = true;

        private Subscription(Class<? extends Economy> service, Plugin plugin, Consumer<Object> consumer) {
            this.service = service;
            this.plugin = plugin;
            this.consumer = consumer;
        }
    }

    /** One handle to hand to a fixed set of subscriptions. */
    static final class Delivery {

        private final Economy handle;
        private final List<Subscription> targets;
        private volatile boolean ready;

        private Delivery(Economy handle, List<Subscription> targets, boolean ready) {
            this.handle = handle;
            this.targets = targets;
            this.ready = ready;
        }

        /** Allow the drainer to hand this delivery out. */
        void ready() {
            ready = true;
        }
    }

    private final List<Subscription> subscriptions = new ArrayList<>();
    private final Queue<Delivery> queue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean draining = new AtomicBoolean();
    private volatile @Nullable Thread drainer;
    private final Logger logger;

    ProviderSubscriptions(Logger logger) {
        this.logger = logger;
    }

    @SuppressWarnings("unchecked")
    Subscription add(Class<? extends Economy> service, Plugin plugin, Consumer<?> consumer) {
        Subscription subscription = new Subscription(service, plugin, (Consumer<Object>) consumer);
        subscriptions.add(subscription);
        return subscription;
    }

    /**
     * @return the removed subscriptions of {@code consumer}, compared by identity
     */
    List<Subscription> remove(Consumer<?> consumer) {
        return removeIf(subscription -> subscription.consumer == consumer);
    }

    /**
     * @return the removed subscriptions of {@code plugin}, compared by identity
     */
    List<Subscription> removeAll(Plugin plugin) {
        return removeIf(subscription -> subscription.plugin == plugin);
    }

    /**
     * @return every subscription, all of which are removed
     */
    List<Subscription> removeAll() {
        List<Subscription> removed = List.copyOf(subscriptions);
        subscriptions.clear();
        return removed;
    }

    private List<Subscription> removeIf(Predicate<Subscription> filter) {
        List<Subscription> removed = new ArrayList<>();
        for (Iterator<Subscription> it = subscriptions.iterator(); it.hasNext(); ) {
            Subscription subscription = it.next();
            if (filter.test(subscription)) {
                it.remove();
                removed.add(subscription);
            }
        }
        return removed;
    }

    /**
     * Queue the first call of a new subscription. The delivery is ready at once.
     *
     * @return the delivery, for {@link #deliverFirst}
     */
    Delivery enqueueFirst(Subscription subscription, Economy handle) {
        Delivery first = new Delivery(handle, List.of(subscription), true);
        queue.add(first);
        return first;
    }

    /**
     * Queue the calls of one change of the active backend for every current
     * subscription. The delivery is not ready until {@link Delivery#ready()}.
     *
     * @param handle the active handle after the change, or {@code null} when no
     *               provider is left
     * @return the delivery, or {@code null} when there is nothing to deliver
     */
    @Nullable Delivery enqueueChange(@Nullable Economy handle) {
        if (handle == null || subscriptions.isEmpty()) {
            return null;
        }
        Delivery delivery = new Delivery(handle, List.copyOf(subscriptions), false);
        queue.add(delivery);
        return delivery;
    }

    /**
     * Stop every later call to the given subscriptions. Waits for a call to one
     * of them that is running on another thread.
     */
    static void retire(List<Subscription> removed) {
        for (Subscription subscription : removed) {
            synchronized (subscription) {
                subscription.live = false;
            }
        }
    }

    /**
     * Deliver every ready delivery at the head of the queue, unless another
     * thread is already draining.
     */
    void drain() {
        while (draining.compareAndSet(false, true)) {
            drainer = Thread.currentThread();
            try {
                Delivery next;
                while ((next = queue.peek()) != null && next.ready) {
                    queue.poll();
                    deliver(next);
                }
            } finally {
                drainer = null;
                draining.set(false);
            }
            Delivery head = queue.peek();
            if (head == null || !head.ready) {
                return;
            }
        }
    }

    /**
     * Hand out the first call of a new subscription. On the thread that is
     * draining, the call runs before this method returns; on any other thread
     * the queue is drained as by {@link #drain}.
     *
     * @param first the delivery {@link #enqueueFirst} returned, or {@code null}
     *              when the subscription has no first call
     */
    void deliverFirst(@Nullable Delivery first) {
        if (first != null && drainer == Thread.currentThread() && queue.remove(first)) {
            deliver(first);
            return;
        }
        drain();
    }

    private void deliver(Delivery delivery) {
        for (Subscription subscription : delivery.targets) {
            if (subscription.service.isInstance(delivery.handle)) {
                call(subscription, delivery.handle);
            }
        }
    }

    private void call(Subscription subscription, Economy handle) {
        synchronized (subscription) {
            if (!subscription.live) {
                return;
            }
            try {
                subscription.consumer.accept(handle);
            } catch (VirtualMachineError error) {
                throw error;
            } catch (Throwable failure) {
                logger.log(Level.WARNING, "A subscribeProvider consumer of plugin " + subscription.plugin.getName()
                        + " for " + subscription.service.getName() + " threw", failure);
            }
        }
    }
}
