package so.alaz.conduit.example.shop;

import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class DiamondDeliveryTest {

    /** What the buyer's scheduler does with the delivery task. */
    private enum Scheduling {
        /** Runs the task. */
        RUNS,
        /** Returns null, as for a buyer who has already left. */
        REMOVED,
        /** Accepts the task, then retires it, as for a buyer who leaves before it runs. */
        RETIRED,
        /** Throws IllegalPluginAccessException, as for a plugin that is disabled. */
        REFUSED,
        /** Accepts the task and keeps it and its retired callback for the test to run. */
        HELD
    }

    private static final BigDecimal AFTER_PURCHASE = new BigDecimal("95.00");

    private final UUID id = UUID.randomUUID();
    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final AtomicInteger added = new AtomicInteger();
    private final AtomicReference<Consumer<ScheduledTask>> heldTask = new AtomicReference<>();
    private final AtomicReference<Runnable> heldRetired = new AtomicReference<>();

    private MockEconomy economy;
    private DiamondDelivery delivery;
    private boolean inventoryFull;
    private boolean addItemThrows;

    @BeforeEach
    void setUp() {
        economy = MockEconomy.builder().name("Coins").withCurrency("coins", "$", 2)
                .withAccount(id, new BigDecimal("100.00")).build();
        economy.withdraw(id, ConduitShopPlugin.ITEM_PRICE).join();
        delivery = new DiamondDelivery(stub(Plugin.class), CallerToken.ANONYMOUS, NOPLogger.NOP_LOGGER, () -> null);
    }

    @Test
    void a_delivered_diamond_keeps_the_price() {
        delivery.deliver(buyer(Scheduling.RUNS), economy, AFTER_PURCHASE);

        assertThat(added).hasValue(1);
        assertThat(balance()).isEqualByComparingTo("95.00");
        assertThat(entries(TransactionType.DEPOSIT)).isEmpty();
        assertThat(messages).singleElement().satisfies(message -> assertThat(message).startsWith("Bought a diamond"));
    }

    @Test
    void the_price_is_refunded_when_the_inventory_is_full() {
        inventoryFull = true;

        delivery.deliver(buyer(Scheduling.RUNS), economy, AFTER_PURCHASE);

        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(messages).singleElement().satisfies(message -> assertThat(message).contains("inventory is full"));
    }

    @Test
    void the_price_is_refunded_when_the_buyer_left_before_the_task_was_scheduled() {
        delivery.deliver(buyer(Scheduling.REMOVED), economy, AFTER_PURCHASE);

        assertThat(added).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(messages).singleElement().satisfies(message -> assertThat(message).contains("you left"));
    }

    @Test
    void the_price_is_refunded_when_the_task_is_retired_before_it_runs() {
        delivery.deliver(buyer(Scheduling.RETIRED), economy, AFTER_PURCHASE);

        assertThat(added).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(entries(TransactionType.DEPOSIT)).hasSize(1);
        assertThat(messages).singleElement().satisfies(message -> assertThat(message).contains("you left"));
    }

    @Test
    void the_price_is_refunded_when_adding_the_item_throws() {
        addItemThrows = true;

        delivery.deliver(buyer(Scheduling.RUNS), economy, AFTER_PURCHASE);

        assertThat(added).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(entries(TransactionType.DEPOSIT)).singleElement()
                .satisfies(refund -> assertThat(refund.reason()).isEqualTo("Shop refund: diamond"));
        assertThat(messages).singleElement()
                .satisfies(message -> assertThat(message).contains("could not be delivered"));
    }

    @Test
    void the_price_is_refunded_when_the_scheduler_refuses_the_task_of_a_disabled_plugin() {
        delivery.deliver(buyer(Scheduling.REFUSED), economy, AFTER_PURCHASE);

        assertThat(added).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(entries(TransactionType.DEPOSIT)).singleElement()
                .satisfies(refund -> assertThat(refund.reason()).isEqualTo("Shop refund: diamond"));
        assertThat(messages).singleElement().satisfies(message -> assertThat(message).contains("shop closed"));
    }

    @Test
    void refundPending_refunds_a_purchase_whose_task_has_not_run_and_the_task_then_delivers_nothing() {
        delivery.deliver(buyer(Scheduling.HELD), economy, AFTER_PURCHASE);

        delivery.refundPending();
        delivery.refundPending();
        heldTask.get().accept(stub(ScheduledTask.class));
        heldRetired.get().run();

        assertThat(added).hasValue(0);
        assertThat(balance()).isEqualByComparingTo("100.00");
        assertThat(entries(TransactionType.DEPOSIT)).hasSize(1);
        assertThat(messages).singleElement().satisfies(message -> assertThat(message).contains("shop closed"));
    }

    @Test
    void refundPending_keeps_the_price_of_a_delivered_diamond() {
        delivery.deliver(buyer(Scheduling.HELD), economy, AFTER_PURCHASE);
        heldTask.get().accept(stub(ScheduledTask.class));

        delivery.refundPending();
        heldRetired.get().run();

        assertThat(added).hasValue(1);
        assertThat(balance()).isEqualByComparingTo("95.00");
        assertThat(entries(TransactionType.DEPOSIT)).isEmpty();
    }

    private BigDecimal balance() {
        return economy.getBalance(id).join().amount();
    }

    private List<Transaction> entries(TransactionType type) {
        return economy.getTransactionHistory(id, 100).join().stream().filter(entry -> entry.type() == type).toList();
    }

    private Player buyer(Scheduling scheduling) {
        EntityScheduler scheduler = (EntityScheduler) Proxy.newProxyInstance(EntityScheduler.class.getClassLoader(),
                new Class<?>[]{EntityScheduler.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("run")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    return switch (scheduling) {
                        case RUNS -> {
                            ScheduledTask task = stub(ScheduledTask.class);
                            task(args[1]).accept(task);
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
        PlayerInventory inventory = (PlayerInventory) Proxy.newProxyInstance(PlayerInventory.class.getClassLoader(),
                new Class<?>[]{PlayerInventory.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("addItem")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    if (addItemThrows) {
                        throw new IllegalArgumentException("ItemStack cannot be null");
                    }
                    HashMap<Integer, ItemStack> leftover = new HashMap<>();
                    if (inventoryFull) {
                        leftover.put(0, null);
                    } else {
                        added.incrementAndGet();
                    }
                    return leftover;
                });
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "Alice";
                    case "getScheduler" -> scheduler;
                    case "getInventory" -> inventory;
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

    @SuppressWarnings("unchecked")
    private static Consumer<ScheduledTask> task(Object consumer) {
        return (Consumer<ScheduledTask>) consumer;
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
}
