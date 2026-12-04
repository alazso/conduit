package so.alaz.conduit.core;

import io.papermc.paper.plugin.loader.PluginClasspathBuilder;
import io.papermc.paper.plugin.loader.PluginLoader;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * Paper plugin loader. Conduit declares no classpath libraries: Paper API is
 * provided by the server, PlaceholderAPI is a soft dependency loaded from the
 * server when present, and the FastStats SDK is shaded into the plugin jar.
 */
@ApiStatus.Internal
public final class ConduitLoader implements PluginLoader {

    @Override
    public void classloader(@NotNull PluginClasspathBuilder classpathBuilder) {
        // No additional runtime libraries to inject.
    }
}
