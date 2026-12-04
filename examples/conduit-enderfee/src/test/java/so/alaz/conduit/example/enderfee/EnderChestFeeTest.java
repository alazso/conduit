package so.alaz.conduit.example.enderfee;

import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Marker;
import org.slf4j.event.Level;
import org.slf4j.helpers.LegacyAbstractLogger;
import org.slf4j.helpers.MessageFormatter;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class EnderChestFeeTest {

    /** What the player's scheduler does with the task that opens the chest. */
    private enum Scheduling {
        /** Runs the task. */
        RUNS,
        /** Returns null, as for a player who has already left. */
        REMOVED,
        /** Accepts the task, then retires it, as for a player who leaves before it runs. */
        RETIRED,
        /** Throws IllegalPluginAccessException, as for a plugin that is disabled. */
        REFUSED,
        /** Accepts the task and keeps it and its retired callback for the test to run. */
        HELD
    }

    private final UUID id = UUID.randomUUID();
    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicReference<Consumer<ScheduledTask>> heldTask = new AtomicReference<>();
    private final AtomicReference<Runnable> heldRetired = new AtomicReference<>();

    private MockEconomy economy;
    private EnderChestFee fee;

    @BeforeEach
    void setUp() {
        economy = MockEconomy.builder().name("Coins").withCurrency("coins", "$", 2)
                .withAccount(id, new BigDecimal("100.00")).build();
        fee = new EnderChestFee(plugin(), CallerToken.ANONYMOUS, new RecordingLogger());
    }

    @Test
    void a_paid_fee_opens_the_chest_and_is_kept() {
        fee.chargeThenOpen(player(Scheduling.RUNS), economy);

        assertThat(opened).hasValue(1);
        assertThat(balance()).isEqualByComparingTo("90.00");
        assertThat(entries(TransactionType.DEPOSIT)).isEmpty();
    }

    @Test
    void the_fee_is_refunded_when_the_player_left_before_the_task_was_scheduled() {
        fee.chargeThenOpen(player(Scheduling.REMOVED), economy);

        assertThat(opened).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(entries(TransactionType.DEPOSIT)).singleElement()
                .satisfies(refund -> assertThat(refund.reason()).isEqualTo("Ender chest access fee refund"));
    }

    @Test
    void the_fee_is_refunded_when_the_task_is_retired_before_it_runs() {
        fee.chargeThenOpen(player(Scheduling.RETIRED), economy);

        assertThat(opened).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(entries(TransactionType.DEPOSIT)).hasSize(1);
    }

    @Test
    void the_fee_is_refunded_when_the_scheduler_refuses_the_task_of_a_disabled_plugin() {
        fee.chargeThenOpen(player(Scheduling.REFUSED), economy);

        assertThat(opened).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(entries(TransactionType.DEPOSIT)).hasSize(1);
        assertThat(messages).isEmpty();
    }

    @Test
    void refundPending_refunds_a_fee_whose_chest_task_has_not_run_and_the_task_then_opens_nothing() {
        fee.chargeThenOpen(player(Scheduling.HELD), economy);

        fee.refundPending();
        fee.refundPending();
        heldTask.get().accept(stub(ScheduledTask.class));
        heldRetired.get().run();

        assertThat(opened).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(entries(TransactionType.DEPOSIT)).hasSize(1);
    }

    @Test
    void refundPending_keeps_a_fee_whose_chest_has_opened() {
        fee.chargeThenOpen(player(Scheduling.HELD), economy);
        heldTask.get().accept(stub(ScheduledTask.class));

        fee.refundPending();
        heldRetired.get().run();

        assertThat(opened).hasValue(1);
        assertThat(balance()).isEqualByComparingTo("90.00");
        assertThat(entries(TransactionType.DEPOSIT)).isEmpty();
    }

    @Test
    void a_refund_that_does_not_succeed_is_logged() {
        Economy refusingRefunds = refusingDeposits(economy);

        fee.chargeThenOpen(player(Scheduling.REMOVED), refusingRefunds);

        assertThat(balance()).isEqualByComparingTo("90.00");
        assertThat(warnings).singleElement().satisfies(warning -> assertThat(warning)
                .contains(id.toString()).contains("Coins").contains("refunds are closed"));
    }

    @Test
    void no_economy_keeps_the_chest_closed_and_tells_the_player() {
        fee.chargeThenOpen(player(Scheduling.RUNS), null);

        assertThat(opened).hasValue(0);
        assertThat(messages).singleElement().satisfies(message -> assertThat(message).contains("No economy"));
    }

    private BigDecimal balance() {
        return economy.getBalance(id).join().amount();
    }

    private List<Transaction> entries(TransactionType type) {
        return economy.getTransactionHistory(id, 100).join().stream().filter(entry -> entry.type() == type).toList();
    }

    private Player player(Scheduling scheduling) {
        EntityScheduler scheduler = (EntityScheduler) Proxy.newProxyInstance(EntityScheduler.class.getClassLoader(),
                new Class<?>[]{EntityScheduler.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("run")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    return switch (scheduling) {
                        case RUNS -> {
                            ScheduledTask task = stub(ScheduledTask.class);
                            accept(args[1], task);
                            yield task;
                        }
                        case REMOVED -> null;
                        case RETIRED -> {
                            ((Runnable) args[2]).run();
                            yield stub(ScheduledTask.class);
                        }
                        case REFUSED -> throw new IllegalPluginAccessException(
                                "Plugin attempted to register task while disabled");
                        case HELD -> {
                            heldTask.set(task(args[1]));
                            heldRetired.set((Runnable) args[2]);
                            yield stub(ScheduledTask.class);
                        }
                    };
                });
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "Alice";
                    case "getScheduler" -> scheduler;
                    case "getEnderChest" -> null;
                    case "openInventory" -> {
                        opened.incrementAndGet();
                        yield null;
                    }
                    case "sendMessage" -> {
                        if (args.length == 1 && args[0] instanceof Component component) {
                            messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                        }
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "Player[Alice]";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static void accept(Object consumer, ScheduledTask task) {
        task(consumer).accept(task);
    }

    @SuppressWarnings("unchecked")
    private static Consumer<ScheduledTask> task(Object consumer) {
        return (Consumer<ScheduledTask>) consumer;
    }

    /** An economy that serves every call from {@code delegate} and answers each deposit with a ProviderError. */
    private static Economy refusingDeposits(Economy delegate) {
        return (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(), new Class<?>[]{Economy.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("deposit")) {
                        return CompletableFuture.completedFuture(
                                new EconomyResult.ProviderError("refunds are closed", null));
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static Plugin plugin() {
        return stub(Plugin.class);
    }

    private static <T> T stub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> type.getSimpleName();
                    default -> throw new UnsupportedOperationException(method.getName());
                }));
    }

    /** Records each WARN message with its arguments applied. */
    private final class RecordingLogger extends LegacyAbstractLogger {

        @Override
        protected String getFullyQualifiedCallerName() {
            return null;
        }

        @Override
        protected void handleNormalizedLoggingCall(Level level, Marker marker, String messagePattern,
                                                   Object[] arguments, Throwable throwable) {
            if (level == Level.WARN) {
                warnings.add(MessageFormatter.basicArrayFormat(messagePattern, arguments));
            }
        }

        @Override
        public boolean isTraceEnabled() {
            return false;
        }

        @Override
        public boolean isDebugEnabled() {
            return false;
        }

        @Override
        public boolean isInfoEnabled() {
            return true;
        }

        @Override
        public boolean isWarnEnabled() {
            return true;
        }

        @Override
        public boolean isErrorEnabled() {
            return true;
        }
    }
}
