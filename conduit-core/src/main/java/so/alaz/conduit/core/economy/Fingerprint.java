package so.alaz.conduit.core.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The parameters that identify one keyed operation: kind, account,
 * counterparty, currency id and amount. Reason, metadata, actor and caller are
 * not part of it.
 *
 * <p>The amount is held without trailing zeros, so two fingerprints are equal
 * exactly when every component is equal and the amounts are equal by
 * {@link BigDecimal#compareTo}.
 *
 * @param kind         the kind of mutation
 * @param account      the target account, or the source account of a transfer
 * @param counterparty the destination account of a transfer, otherwise {@code null}
 * @param currencyId   the {@link Currency#id()} of the currency
 * @param amount       the magnitude, or the new balance of a set
 */
@ApiStatus.Internal
public record Fingerprint(
        @NotNull MutationRequest.Kind kind,
        @NotNull UUID account,
        @Nullable UUID counterparty,
        @NotNull String currencyId,
        @NotNull BigDecimal amount
) {

    /**
     * Canonical constructor; removes the trailing zeros of {@code amount}.
     *
     * @throws NullPointerException if a required component is null
     */
    public Fingerprint {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(currencyId, "currencyId");
        amount = Objects.requireNonNull(amount, "amount").stripTrailingZeros();
    }

    /**
     * @param request the request
     * @return the fingerprint of {@code request}
     */
    public static @NotNull Fingerprint of(@NotNull MutationRequest request) {
        return new Fingerprint(request.kind(), request.account(), request.counterparty(),
                request.currency().id(), request.amount());
    }

    /**
     * Read the fingerprint of a stored success from its entries. Entries of
     * type {@link TransactionType#SYSTEM} are side entries and are skipped. The
     * remaining entries must be exactly one of:
     * <ul>
     *   <li>one {@link TransactionType#DEPOSIT} or
     *       {@link TransactionType#WITHDRAWAL} entry, whose target is the
     *       account and whose amount is the amount;</li>
     *   <li>one {@link TransactionType#ADMIN_SET} entry, whose target is the
     *       account and whose {@link Transaction#balanceAfter()} is the
     *       amount;</li>
     *   <li>one {@link TransactionType#TRANSFER_OUT} and one
     *       {@link TransactionType#TRANSFER_IN} entry in the same currency, with
     *       equal amounts and different targets: the source target is the
     *       account and the destination target the counterparty.</li>
     * </ul>
     * The currency id is read from the entries.
     *
     * @param success the stored success
     * @return the fingerprint, or empty when a component cannot be read
     */
    public static @NotNull Optional<Fingerprint> of(@NotNull EconomyResult.Success success) {
        List<Transaction> entries = success.entries().stream()
                .filter(entry -> entry.type() != TransactionType.SYSTEM)
                .toList();
        if (entries.size() == 1) {
            return single(entries.get(0));
        }
        if (entries.size() == 2) {
            return transfer(entries.get(0), entries.get(1));
        }
        return Optional.empty();
    }

    private static Optional<Fingerprint> single(Transaction entry) {
        if (entry.type() == null) {
            return Optional.empty();
        }
        MutationRequest.Kind kind = switch (entry.type()) {
            case DEPOSIT -> MutationRequest.Kind.DEPOSIT;
            case WITHDRAWAL -> MutationRequest.Kind.WITHDRAW;
            case ADMIN_SET -> MutationRequest.Kind.SET;
            default -> null;
        };
        if (kind == null) {
            return Optional.empty();
        }
        BigDecimal amount = kind == MutationRequest.Kind.SET ? entry.balanceAfter() : entry.amount();
        String currencyId = currencyId(entry);
        if (entry.target() == null || currencyId == null || amount == null) {
            return Optional.empty();
        }
        return Optional.of(new Fingerprint(kind, entry.target(), null, currencyId, amount));
    }

    private static Optional<Fingerprint> transfer(Transaction first, Transaction second) {
        Transaction out = first.type() == TransactionType.TRANSFER_OUT ? first : second;
        Transaction in = out == first ? second : first;
        if (out.type() != TransactionType.TRANSFER_OUT || in.type() != TransactionType.TRANSFER_IN) {
            return Optional.empty();
        }
        String currencyId = currencyId(out);
        if (out.target() == null || in.target() == null || out.target().equals(in.target())
                || currencyId == null || !currencyId.equals(currencyId(in))
                || out.amount() == null || in.amount() == null || out.amount().compareTo(in.amount()) != 0) {
            return Optional.empty();
        }
        return Optional.of(new Fingerprint(MutationRequest.Kind.TRANSFER, out.target(), in.target(),
                currencyId, out.amount()));
    }

    private static @Nullable String currencyId(Transaction entry) {
        Currency currency = entry.currency();
        return currency == null ? null : currency.id();
    }
}
