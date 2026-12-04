package so.alaz.conduit.bridge.essentialsx;

/**
 * A failure from the EssentialsX economy API, carried unchecked through the
 * bridge. A failed read completes the bridge's {@code CompletableFuture}
 * exceptionally; a failed write is mapped to a result. Thrown as this type
 * itself by a write, it means a setting the write depends on could not be read
 * and nothing was written; the subclasses name the other write failures.
 */
public class EssentialsBackendException extends RuntimeException {

    public EssentialsBackendException(String message, Throwable cause) {
        super(message, cause);
    }
}
