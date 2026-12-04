package so.alaz.conduit.api.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.Map;
import java.util.function.Supplier;

/**
 * Binds economy-scoped audit metadata to the current thread for the synchronous
 * duration of an action, following the
 * {@link so.alaz.conduit.api.caller.CallerToken} {@link ScopedValue} pattern.
 * The value is only observable on the binding thread for the lifetime of the
 * bound action; continuations on other threads observe an empty map.
 *
 * <p>The Conduit dispatch layer copies the bound metadata into the
 * {@link MutationRequest} it builds for a convenience method of a handle (the
 * base mutation methods, the {@link MultiCurrencyEconomy} overloads and the
 * {@link TransactionalEconomy} keyed methods), and onto the event copy of a
 * {@link BankingEconomy#bankDeposit bankDeposit} or
 * {@link BankingEconomy#bankWithdraw bankWithdraw} entry that has no metadata
 * of its own. Bound metadata that holds
 * {@link so.alaz.conduit.api.model.Transaction#NATIVE_TYPE_KEY} makes such a
 * call throw {@link IllegalArgumentException}. A request built by a
 * {@link TransactionBuilder} or passed to {@link Economy#execute(MutationRequest)}
 * carries only its own metadata; a builder takes metadata through
 * {@link TransactionBuilder#metadata(String, String)}.
 *
 * @deprecated A provider receives metadata in {@link MutationRequest#metadata()}
 *             and must not read it from scoped state. In 0.4.x the Conduit
 *             dispatch layer still reads metadata bound through this class into
 *             the request it builds for a convenience call.
 */
@Deprecated(since = "0.4.0")
@ApiStatus.AvailableSince("1.0.0")
public final class TransactionContext {

    private static final ScopedValue<Map<String, String>> METADATA = ScopedValue.newInstance();

    private TransactionContext() {
    }

    /**
     * @return the metadata bound to the current scope, or an empty map if none
     */
    public static @NotNull Map<String, String> currentMetadata() {
        return METADATA.orElse(Map.of());
    }

    /**
     * Run a metadata-bound supplier, returning its value.
     *
     * @param metadata the metadata to bind (defensively copied)
     * @param action   the action to invoke with the metadata bound
     * @param <T>      the action's return type
     * @return the action's result
     */
    public static <T> T supplyWith(@NotNull Map<String, String> metadata, @NotNull Supplier<T> action) {
        // Java 25's stable ScopedValue.Carrier#call accepts a CallableOp; adapt
        // the Supplier via a method reference (it declares no checked exception).
        return ScopedValue.where(METADATA, Map.copyOf(metadata)).call(action::get);
    }
}
