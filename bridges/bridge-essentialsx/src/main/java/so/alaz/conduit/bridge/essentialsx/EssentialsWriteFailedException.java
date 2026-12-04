package so.alaz.conduit.bridge.essentialsx;

/**
 * EssentialsX failed a balance write after it may have applied it, so the
 * balance may or may not have changed.
 */
public final class EssentialsWriteFailedException extends EssentialsBackendException {

    public EssentialsWriteFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
