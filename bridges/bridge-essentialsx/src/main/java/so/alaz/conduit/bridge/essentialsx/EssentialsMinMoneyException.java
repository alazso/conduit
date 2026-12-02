package so.alaz.conduit.bridge.essentialsx;

/**
 * EssentialsX refused a balance below its {@code min-money} setting, or a
 * negative balance for a user without the loan permission.
 */
public final class EssentialsMinMoneyException extends EssentialsBackendException {

    public EssentialsMinMoneyException(String message, Throwable cause) {
        super(message, cause);
    }
}
