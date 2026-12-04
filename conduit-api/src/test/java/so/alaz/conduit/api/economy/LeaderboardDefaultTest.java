package so.alaz.conduit.api.economy;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.RankedBalance;
import so.alaz.conduit.api.model.SimpleCurrency;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers the default currency overload of
 * {@link LeaderboardEconomy#getTopBalances(Currency, int, int)}.
 */
class LeaderboardDefaultTest {

    private static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final RankedBalance TOP = new RankedBalance(3, UUID.randomUUID(), COINS, new BigDecimal("40.00"));

    private final List<List<Integer>> pages = new CopyOnWriteArrayList<>();

    @Test
    void leaderboard_overload_serves_the_default_currency() {
        LeaderboardEconomy economy = leaderboard();
        Currency sameId = new SimpleCurrency("coins", "Coin", "Coins", "c", 2, true);

        List<RankedBalance> ranked = economy.getTopBalances(sameId, 2, 5).join();

        assertThat(ranked).containsExactly(TOP);
        assertThat(pages).containsExactly(List.of(2, 5));
    }

    @Test
    void leaderboard_overload_fails_for_a_non_default_currency() {
        LeaderboardEconomy economy = leaderboard();
        Currency gems = new SimpleCurrency("gems", "gem", "gems", "G", 0, false);

        CompletableFuture<List<RankedBalance>> ranked = economy.getTopBalances(gems, 0, 10);

        assertThat(ranked).isCompletedExceptionally();
        assertThatThrownBy(ranked::join)
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("gems");
        assertThat(pages).isEmpty();
    }

    private LeaderboardEconomy leaderboard() {
        return (LeaderboardEconomy) Proxy.newProxyInstance(LeaderboardEconomy.class.getClassLoader(),
                new Class<?>[]{LeaderboardEconomy.class}, (proxy, method, args) -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    return switch (method.getName()) {
                        case "getName" -> "Ranks";
                        case "defaultCurrency" -> COINS;
                        case "getTopBalances" -> {
                            pages.add(List.of((Integer) args[0], (Integer) args[1]));
                            yield CompletableFuture.completedFuture(List.of(TOP));
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });
    }
}
