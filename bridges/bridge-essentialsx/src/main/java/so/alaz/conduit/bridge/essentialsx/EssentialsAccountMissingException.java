package so.alaz.conduit.bridge.essentialsx;

/**
 * EssentialsX refused a balance change because it has no user for the UUID.
 * Nothing was written.
 */
public final class EssentialsAccountMissingException extends EssentialsBackendException {

    public EssentialsAccountMissingException(String message, Throwable cause) {
        super(message, cause);
    }
}
