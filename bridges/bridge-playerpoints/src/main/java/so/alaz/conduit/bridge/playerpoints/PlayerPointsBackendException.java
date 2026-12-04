package so.alaz.conduit.bridge.playerpoints;

/**
 * Unchecked wrapper for failures surfaced by the PlayerPoints backend. A failed
 * read completes the bridge's {@link java.util.concurrent.CompletableFuture}
 * exceptionally; a failed change is mapped to an
 * {@link so.alaz.conduit.api.result.EconomyResult}.
 */
public final class PlayerPointsBackendException extends RuntimeException {

    public PlayerPointsBackendException(String message, Throwable cause) {
        super(message, cause);
    }
}
