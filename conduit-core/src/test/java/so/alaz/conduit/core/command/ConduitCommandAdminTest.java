package so.alaz.conduit.core.command;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers the {@code /conduit economy} mutation commands, which submit through
 * the transaction builder of the active handle.
 */
class ConduitCommandAdminTest {

    private final UUID admin = UUID.randomUUID();
    private final UUID alice = UUID.randomUUID();
    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final List<InterceptContext> contexts = new CopyOnWriteArrayList<>();

    private MockEconomy backing;
    private RecordingEventPublisher events;
    private InterceptorBus interceptors;
    private ConduitCommand command;

    @BeforeEach
    void setUp() {
        backing = MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withAccount(alice, new BigDecimal("100.00"))
                .build();
        events = new RecordingEventPublisher();
        interceptors = new InterceptorBus();
        ProviderRegistryImpl registry = new ProviderRegistryImpl(events, interceptors);
        registry.register(Economy.class, backing, TestPlugins.named("Test"), ServicePriority.Normal);
        Conduit.init(registry);
        events.clear();
        command = new ConduitCommand(null, InlineScheduler.INSTANCE);
    }

    @AfterEach
    void tearDown() {
        Conduit.shutdown();
    }

    @Test
    void set_command_is_vetoable_and_carries_the_actor() {
        interceptors.register(context -> {
            contexts.add(context);
            return context.type() != TransactionType.ADMIN_SET;
        }, TestPlugins.named("Freeze"), ServicePriority.Normal);

        boolean handled = command.execute(player(), "conduit",
                new String[]{"economy", "set", alice.toString(), "5"});

        assertThat(handled).isTrue();
        assertThat(contexts).singleElement().satisfies(context -> {
            assertThat(context.type()).isEqualTo(TransactionType.ADMIN_SET);
            assertThat(context.target()).isEqualTo(alice);
            assertThat(context.request()).isNotNull();
            assertThat(context.request().actor()).isEqualTo(admin);
            assertThat(context.request().reason()).isEqualTo("conduit command");
        });
        assertThat(messages).containsExactly("Failed (Rejected): set " + alice);
        assertThat(backing.getBalance(alice).join().amount()).isEqualByComparingTo("100.00");
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void give_command_records_the_player_as_actor_with_the_command_reason() {
        boolean handled = command.execute(player(), "conduit",
                new String[]{"economy", "give", alice.toString(), "7.50"});

        assertThat(handled).isTrue();
        assertThat(messages).containsExactly("OK: give " + alice);
        assertThat(backing.getBalance(alice).join().amount()).isEqualByComparingTo("107.50");
        Transaction entry = backing.getTransactionHistory(alice, 1).join().get(0);
        assertThat(entry.type()).isEqualTo(TransactionType.DEPOSIT);
        assertThat(entry.actor()).isEqualTo(admin);
        assertThat(entry.reason()).isEqualTo("conduit command");
    }

    private Player player() {
        return (Player) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> true;
                    case "getName" -> "Admin";
                    case "getUniqueId" -> admin;
                    case "sendMessage" -> {
                        if (args != null && args.length == 1 && args[0] instanceof Component component) {
                            messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                        }
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }
}
