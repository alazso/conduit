package so.alaz.conduit.bridge.essentialsx;

/**
 * A failure from the EssentialsX economy API, carried unchecked through the
 * bridge. A failed read completes the bridge's {@code CompletableFuture}
 * exceptionally; a failed write is mapped to a result.
 */
public class EssentialsBackendException extends RuntimeException {

    public EssentialsBackendException(String message, Throwable cause) {
        super(message, cause);
    }
}
