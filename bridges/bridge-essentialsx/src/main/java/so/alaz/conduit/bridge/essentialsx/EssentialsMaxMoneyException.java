package so.alaz.conduit.bridge.essentialsx;

/**
 * EssentialsX refused a balance above its {@code max-money} setting.
 */
public final class EssentialsMaxMoneyException extends EssentialsBackendException {

    public EssentialsMaxMoneyException(String message, Throwable cause) {
        super(message, cause);
    }
}
