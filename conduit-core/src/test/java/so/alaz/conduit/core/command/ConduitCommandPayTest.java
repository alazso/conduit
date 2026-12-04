package so.alaz.conduit.core.command;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers {@code /conduit economy pay} when the source and destination resolve to
 * the same account.
 */
class ConduitCommandPayTest {

    private final UUID alice = UUID.randomUUID();
    private final List<String> messages = new ArrayList<>();

    private MockEconomy backing;
    private RecordingEventPublisher events;

    @BeforeEach
    void setUp() {
        backing = MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withAccount(alice, new BigDecimal("100.00"))
                .build();
        events = new RecordingEventPublisher();
        ProviderRegistryImpl registry = new ProviderRegistryImpl(events, new InterceptorBus());
        registry.register(Economy.class, backing, TestPlugins.named("Test"), ServicePriority.Normal);
        Conduit.init(registry);
        events.clear();
    }

    @AfterEach
    void tearDown() {
        Conduit.shutdown();
    }

    @Test
    void pay_to_the_same_account_is_reported_and_moves_nothing() {
        // Both arguments are UUIDs and the refusal precedes dispatch, so the command never reads its plugin.
        ConduitCommand command = new ConduitCommand(null, InlineScheduler.INSTANCE);

        boolean handled = command.execute(sender(), "conduit",
                new String[]{"economy", "pay", alice.toString(), alice.toString(), "10"});

        assertThat(handled).isTrue();
        assertThat(messages).containsExactly("Cannot pay an account to itself.");
        assertThat(backing.getBalance(alice).join().amount()).isEqualByComparingTo("100.00");
        assertThat(events.events()).isEmpty();
    }

    private CommandSender sender() {
        return (CommandSender) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{CommandSender.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> true;
                    case "getName" -> "Tester";
                    case "sendMessage" -> {
                        if (args != null && args.length == 1 && args[0] instanceof Component component) {
                            messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                        }
                        yield null;
                    }
                    default -> null;
                });
    }
}
