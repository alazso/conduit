package so.alaz.conduit.bridge.essentialsx;

/**
 * EssentialsX refused a balance change because its economy is disabled
 * ({@code disable-eco: true}). Nothing was written.
 */
public final class EssentialsEconomyDisabledException extends EssentialsBackendException {

    public EssentialsEconomyDisabledException(String message, Throwable cause) {
        super(message, cause);
    }
}
