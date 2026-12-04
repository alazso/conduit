package so.alaz.conduit.core.command;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;
import so.alaz.conduit.core.support.LogCapture;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers {@code /conduit info} and {@code /conduit economy providers}.
 */
class ConduitCommandInfoTest {

    private final List<String> messages = new CopyOnWriteArrayList<>();

    private ProviderRegistryImpl registry;
    private ConduitCommand command;

    @BeforeEach
    void setUp() {
        registry = new ProviderRegistryImpl(new RecordingEventPublisher(), new InterceptorBus(), new LogCapture().logger());
        registry.register(MockEconomy.builder().name("Coins").build(), TestPlugins.named("Coins"), ServicePriority.Normal);
        registry.register(MockEconomy.builder().name("Gems").build(), TestPlugins.named("Gems"), ServicePriority.Low);
        Conduit.init(registry);
        command = new ConduitCommand(null, InlineScheduler.INSTANCE, registry, "1.2.3");
    }

    @AfterEach
    void tearDown() {
        Conduit.shutdown();
    }

    @Test
    void info_shows_the_unmatched_override() {
        registry.setEconomyProviderOverride("Ledger");

        command.execute(sender(), "conduit", new String[]{"info"});

        assertThat(messages).containsExactly(
                "Conduit 1.2.3",
                "Economy providers registered: 2",
                "Active economy: Coins",
                "Provider override 'Ledger' matches no registered provider");
    }

    @Test
    void info_shows_no_override_line_when_the_override_matches() {
        registry.setEconomyProviderOverride("gems");

        command.execute(sender(), "conduit", new String[]{"info"});

        assertThat(messages).containsExactly(
                "Conduit 1.2.3",
                "Economy providers registered: 2",
                "Active economy: Gems");
    }

    @Test
    void providers_marks_the_active_provider() {
        registry.setEconomyProviderOverride("GEMS");

        command.execute(sender(), "conduit", new String[]{"economy", "providers"});

        assertThat(messages).containsExactly("  Coins", "* Gems");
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
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }
}
