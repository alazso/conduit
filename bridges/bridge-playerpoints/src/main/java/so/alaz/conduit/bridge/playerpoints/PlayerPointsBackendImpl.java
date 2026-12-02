package so.alaz.conduit.bridge.playerpoints;

import org.black_ixx.playerpoints.PlayerPointsAPI;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

/**
 * Production {@link PlayerPointsBackend} backed by the live {@link PlayerPointsAPI}.
 *
 * <p><b>Account-existence caveat.</b> PlayerPoints exposes no existence check; every
 * UUID has an implicit zero balance and {@code look} cannot distinguish a missing
 * account from a real zero. This bridge therefore treats every account as existing
 * ({@link #hasAccount(UUID)} returns {@code true}), which matches PlayerPoints'
 * own behaviour: mutations succeed for any UUID and never resolve to
 * {@link so.alaz.conduit.api.result.EconomyResult.AccountNotFound}.
 *
 * <p>PlayerPoints exposes no call to create, delete or name an account, so
 * {@link #createAccount(UUID)}, {@link #deleteAccount(UUID)} and
 * {@link #renameAccount(UUID, String)} always answer {@code false} and change
 * nothing. {@code PlayerPointsAPI.reset} sets the balance to zero, which is not
 * a deletion, and is never called.
 *
 * <p><b>Read-failure caveat.</b> PlayerPoints 3.3.3 logs a failed database read
 * and answers {@code 0} from {@code PlayerPointsAPI.look}, so {@link #look(UUID)}
 * returns {@code 0} for such a read and the caller cannot tell it from a real
 * zero balance.
 */
public final class PlayerPointsBackendImpl implements PlayerPointsBackend {

    private final PlayerPointsAPI api;

    /**
     * @param api the PlayerPoints API instance
     */
    public PlayerPointsBackendImpl(@NotNull PlayerPointsAPI api) {
        this.api = api;
    }

    @Override
    public boolean hasAccount(@NotNull UUID uuid) {
        return true;
    }

    @Override
    public boolean createAccount(@NotNull UUID uuid) {
        return false;
    }

    @Override
    public boolean deleteAccount(@NotNull UUID uuid) {
        return false;
    }

    @Override
    public boolean renameAccount(@NotNull UUID uuid, @NotNull String newName) {
        return false;
    }

    @Override
    public int look(@NotNull UUID uuid) {
        return api.look(uuid);
    }

    @Override
    public boolean give(@NotNull UUID uuid, int points) {
        return api.give(uuid, points);
    }

    @Override
    public boolean take(@NotNull UUID uuid, int points) {
        return api.take(uuid, points);
    }

    @Override
    public boolean set(@NotNull UUID uuid, int points) {
        return api.set(uuid, points);
    }

    @Override
    public boolean pay(@NotNull UUID from, @NotNull UUID to, int points) {
        return api.pay(from, to, points);
    }
}
