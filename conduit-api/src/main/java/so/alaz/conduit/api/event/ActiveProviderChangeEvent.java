package so.alaz.conduit.api.event;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Fired once per change of the active economy backend, for the service type
 * {@code Economy} only, whatever caused the change: a registration, an
 * unregistration, a disabled plugin or a change of the provider override. No
 * event is fired for any other service type.
 *
 * <p>The providers it carries are registry handles, never raw provider
 * instances: {@link #getNewProvider()} is the object
 * {@code getProvider(Economy.class)} returns after the change, and
 * {@link #getPreviousProvider()} is the handle that was active before it
 * (retired if its provider has left). The event also fires when the last
 * provider leaves, with a {@code null} new provider.
 *
 * @param <T> the service type
 */
@ApiStatus.AvailableSince("1.0.0")
public class ActiveProviderChangeEvent<T> extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Class<T> service;
    private final @Nullable T previousProvider;
    private final @Nullable T newProvider;

    /**
     * @param service          the service type
     * @param previousProvider the previously active handle, or {@code null}
     * @param newProvider      the newly active handle, or {@code null} when no
     *                         provider is left
     */
    public ActiveProviderChangeEvent(@NotNull Class<T> service, @Nullable T previousProvider, @Nullable T newProvider) {
        this.service = service;
        this.previousProvider = previousProvider;
        this.newProvider = newProvider;
    }

    /**
     * @return the service type
     */
    public @NotNull Class<T> getService() {
        return service;
    }

    /**
     * @return the previously active handle, or {@code null} if there was none
     */
    public @Nullable T getPreviousProvider() {
        return previousProvider;
    }

    /**
     * @return the newly active handle, or {@code null} when the last provider
     *         has left
     */
    public @Nullable T getNewProvider() {
        return newProvider;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    /**
     * @return the shared handler list for this event type
     */
    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
