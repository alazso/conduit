<div align="center">

# Conduit
## **A modern Economy abstraction for Minecraft.**

[![Build](https://img.shields.io/github/actions/workflow/status/alazso/Conduit/ci.yml?branch=main&style=flat-square&label=build)](https://github.com/alazso/Conduit/actions/workflows/ci.yml)
[![Code quality](https://img.shields.io/codefactor/grade/github/alazso/Conduit?style=flat-square&label=code%20quality)](https://www.codefactor.io/repository/github/alazso/Conduit)
[![Release](https://img.shields.io/github/v/release/alazso/Conduit?style=flat-square&sort=semver)](https://github.com/alazso/Conduit/releases)
[![License](https://img.shields.io/github/license/alazso/Conduit?style=flat-square)](LICENSE)
[![Java](https://img.shields.io/badge/java-25-orange?style=flat-square)](https://openjdk.org/projects/jdk/25/)
[![Paper](https://img.shields.io/badge/server-Paper%2FFolia%2026.1%2B-blue?style=flat-square)](https://papermc.io/)
[![Stars](https://img.shields.io/github/stars/alazso/Conduit?style=flat-square)](https://github.com/alazso/Conduit/stargazers)

[**Docs**](https://alaz.so/conduit/docs) · [**Developer Guide**](https://alaz.so/conduit/docs/consumer-guide)

</div>

---

## Why Conduit

- **Async by default.** Every operation returns a `CompletableFuture`. There's no blocking facade to fall back on.
- **`BigDecimal` everywhere.** No `double` anywhere in the API. We're not a fan of rounding bugs.
- **UUID-first.** Accounts are keyed by `UUID`.
- **Capability-aware.** You ask a provider what it supports before you call it, both through extension interfaces and through capability flags. No more catching `UnsupportedOperationException` in production.
- **Typed results and events.** Sealed `EconomyResult` cases tell you exactly what happened. Post-commit events and synchronous pre-auth interceptors let other plugins react or veto.
- **Not a Vault fork.** Conduit is its own API under `so.alaz.conduit`. It doesn't shim, wrap, or pretend to be Vault.

> Need permissions? We recommend LuckPerms. Need chat formatting? Grab LPC Minimessage. Conduit is for plugins and servers that want `so.alaz.conduit.api` for one thing: Economy.

## Quick start

Add the API as a `compileOnly` dependency. The actual runtime ships with the installed Conduit plugin, so you don't bundle it yourself.

```kotlin
repositories {
    maven("https://repo.alaz.so/releases")
}

dependencies {
    compileOnly("so.alaz.conduit:conduit-api:0.4.0")
}
```

Move some money around! The one-liner below is the beginner path. It accepts a
player or a `UUID`, a `long` or a `BigDecimal`, and stays fully async:

```java
import so.alaz.conduit.api.Conduit;

// Beginner one-liner (experimental).
Conduit.deposit(player, 100, "daily reward")
    .thenAccept(result -> result
        .ifSuccess(s -> getLogger().info("New balance: " + s.newBalance()))
        .ifIndeterminate(i -> getLogger().warning("Outcome unknown, not retried: " + i.describe()))
        .ifFailure(r -> getLogger().warning(r.describe())));
```

`ifFailure` runs only when nothing changed. An `Indeterminate` result may have
committed, so it goes to `ifIndeterminate` and never to `ifFailure` (see
[`Indeterminate` is never a failure](#indeterminate-is-never-a-failure)).

The convenience surface on `Conduit` is `@ApiStatus.Experimental` for the 0.x
line; it only delegates to the active provider and adds no behaviour. Advanced
users keep using `Conduit.getEconomy()` or the registry directly.

A plugin that keeps the economy around keeps a handle that the registry keeps
current. `Conduit.subscribeProvider` runs your consumer now if a provider is
registered, and again after every change of the active provider, whatever the
load order:

```java
import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.economy.Economy;

public final class RewardPlugin extends JavaPlugin {

    // Written by the subscription, read by commands and listeners.
    private volatile Economy economy;

    @Override
    public void onEnable() {
        Conduit.subscribeProvider(Economy.class, this, handle -> this.economy = handle);
    }

    void reward(UUID player) {
        Economy current = economy;
        if (current == null) {
            return; // no economy provider has registered yet
        }
        current.deposit(player, new BigDecimal("100.00"), "daily reward")
            .thenAccept(result -> result
                .ifSuccess(s -> getLogger().info("New balance: " + current.format(s.newBalance())))
                .ifIndeterminate(i -> getLogger().warning("Outcome unknown: " + i.describe()))
                .ifFailure(r -> getLogger().warning(r.describe())));
    }
}
```

The consumer runs on the thread that changed the registry, so it only stores
the handle. The subscription ends when your plugin is disabled.
`Conduit.whenProviderAvailable` runs its consumer once: a handle stored from it
is never replaced, and after its provider leaves it answers
`Rejected(provider_retired)` for good.

A future completes on a thread the provider chooses. Hop to the player's region
or entity thread before you touch the world.

Want a feature that not every provider has, like banks? Ask for it. An empty `Optional` just means the active provider doesn't do banking. `BankingEconomy` is `@ApiStatus.Experimental`.

```java
Conduit.getRegistry().getProvider(BankingEconomy.class)
    .ifPresent(bank -> bank.getBankBalance("spawn_bank").thenAccept(...));
```

## Installing

Each [release](https://github.com/alazso/Conduit/releases) carries these plugin jars. `<version>` is the release version.

| File | What it is | Needs |
| --- | --- | --- |
| `conduit-<version>.jar` | The Conduit plugin. The API is bundled inside it. | Paper 26.1 or newer |
| `conduit-bridge-essentialsx-<version>.jar` | Makes EssentialsX the Conduit economy provider. | Conduit and EssentialsX |
| `conduit-bridge-playerpoints-<version>.jar` | Makes PlayerPoints the Conduit economy provider. | Conduit and PlayerPoints |

Conduit and the PlayerPoints bridge declare `folia-supported: true`, the EssentialsX bridge declares `false`.

Conduit 0.4.0 and its bridges were run on these servers, all on Java 25.0.2:

| Server | Conduit 0.4.0 | EssentialsX bridge 0.4.0 with EssentialsX 2.22.0 | PlayerPoints bridge 0.4.0 with PlayerPoints 3.3.5 |
| --- | --- | --- | --- |
| Paper 26.3 build 262 | Ran | Ran | Ran |
| Paper 26.1.2 build 66 | Ran | Ran | Not run |
| Folia 26.3 build 28 | Ran | Not loadable: Folia refuses EssentialsX 2.22.0, Vault and the bridge as not marked as supporting Folia | Ran |

Put `conduit-<version>.jar` in `plugins/`, then add the bridge for the economy plugin you run. Conduit with no provider installed is valid but inert. [`bridges/README.md`](bridges/README.md) lists what each bridge reports, its limits, its Folia status and what the runs above covered.

## Upgrading from 0.3.x to 0.4.0

Conduit 0.4.0 implements contract 1.1: `Conduit.API_VERSION` is `"1.1"`, and the new `Conduit.runtimeApiVersion()` returns the contract version of the Conduit that is running. The release breaks source and binary compatibility in the places listed below. Recompile against 0.4.0 once. The convenience methods (`deposit`, `withdraw`, `set`, `transfer` and the `Conduit` one-liners) keep their signatures.

Server owners update Conduit and both bridges together. A 0.4.0 bridge checks the running Conduit when it enables; on Conduit 0.3.x it logs one line and disables itself.

### Two new result cases: `Unsupported` and `Indeterminate`

`EconomyResult` has eight cases, in three classes:

| Class | Cases |
| --- | --- |
| Committed | `Success` |
| Known, no effect | `InsufficientFunds`, `AccountNotFound`, `CurrencyNotSupported`, `Rejected`, `Unsupported`, `ProviderError` |
| Unknown | `Indeterminate` |

- `Unsupported(feature)`: the provider cannot perform this kind of request, and it was not called. A request with an operation id to a provider that is not a `TransactionalEconomy` answers `Unsupported("idempotency")`. A currency other than the default on a provider that is not multi-currency answers `Unsupported("currency")`. Both bridges answer `createAccount`, `deleteAccount` and `renameAccount` with `Unsupported`. A builder combination that threw `IllegalStateException` in 0.3.x now resolves to one of these answers.
- `Indeterminate(operationId, message, cause)`: nobody can say whether the mutation committed. Conduit answers with it when the provider throws, completes its future exceptionally, or returns a null future or a null result. A bridge answers with it when a write may have landed. `ProviderError` now always means that nothing changed.

An exhaustive `switch` without a `default` needs both new arms:

```java
switch (result) {
    case EconomyResult.Success s              -> granted(s.newBalance());
    case EconomyResult.InsufficientFunds f    -> fail("insufficient funds");
    case EconomyResult.AccountNotFound f      -> fail("no account");
    case EconomyResult.CurrencyNotSupported f -> fail("currency");
    case EconomyResult.Rejected r             -> fail("refused: " + r.reason());
    case EconomyResult.Unsupported u          -> fail("not supported: " + u.feature());
    case EconomyResult.ProviderError e        -> fail("failed, nothing changed");
    case EconomyResult.Indeterminate i        -> holdAndReport(i.operationId()); // never grant, never retry blindly
}
```

A plugin compiled against 0.3.x still loads, but its `switch` without a `default` throws `MatchException` when it meets one of the new cases. Recompile it.

### Changed record shapes: `Success`, `Rejected`, `InterceptContext`

Code that builds a `Success` or a `Rejected` with the old constructors keeps compiling. Record patterns that list the components of any of the three must be rewritten.

- `Success` has seven components: `account`, `currency`, `newBalance`, `transaction`, `entries`, `operationId` and `replayed`. `entries` are the provider's entries of the operation, both sides of a transfer when the provider can state them. `transaction` is `entries.get(0)`, or null when there are none. `operationId` is the provider's durable operation id, or null. `replayed` marks a stored result returned again for the same operation id. The four-argument constructor stays.
- `Rejected` has two components, `code` and `reason`. `new Rejected(reason)` stays and gives a null code. Conduit's own codes are the constants `Rejected.INTERCEPTOR_VETO` (`interceptor_veto`), `Rejected.PROVIDER_RETIRED` (`provider_retired`) and `Rejected.SHUTTING_DOWN` (`shutting_down`). A provider's own codes have the form `<provider id>:<code>` in lower case, for example `essentialsx:max_money`.
- `EconomyTransactionInterceptor.InterceptContext` has a sixth component, `request`: the whole `MutationRequest`, with the counterparty, actor, metadata and operation id. It is null for a bank mutation. Only Conduit constructs the context, and its five-argument constructor is gone.

`EconomyTransactionEvent` has a new `getOperationId()`. It is the same on every event of one operation, which pairs the two events of a transfer.

### Registry: `getProvider(Extension.class)`, ids and handles

- `getProvider(X.class)` and `requireProvider(X.class)`, for `Economy` or an extension interface (`MultiCurrencyEconomy`, `TransactionalEconomy`, `BankingEconomy`, `LeaderboardEconomy`), return the handle of the active backend only if that backend implements `X`. They are empty where 0.3.x returned a lower-ranked, different backend. `getProviders(X.class)` lists every registered backend that implements `X`, in priority order. `getProvider("EssentialsX")` resolves a provider by its id, active or not.
- `Economy.getName()` is the provider id. Ids are unique ignoring case, and a second provider with a registered id is refused with `IllegalStateException`.
- Every economy reference the registry returns is a handle bound to one backend for its lifetime. After its provider unregisters, or its plugin is disabled, the handle is retired: mutations and account calls answer `Rejected(provider_retired)` without calling the provider, and reads fail with `ProviderNotFoundException`. A handle never switches to another backend.
- `ActiveProviderChangeEvent` fires for `Economy` only, once per change of the active backend, with handles as payload. `getNewProvider()` is null when the last provider leaves. Other service types no longer get change events.
- `ProviderRegisterEvent` and `ProviderUnregisterEvent` carry the raw provider instance. An economy provider is reported under the service type `Economy`.
- Providers register with `register(Economy, Plugin, ServicePriority)` and unregister with `unregister(Economy)`. For economy providers, the typed `register(Class, T, Plugin, ServicePriority)` and `unregister(Class, T)` are deprecated.
- When a plugin is disabled, Conduit removes its providers, interceptors, provider subscriptions and caller token. A plugin that is not enabled cannot register any of them: `register`, `subscribeProvider`, `registerCaller` and `registerInterceptor` throw `IllegalStateException`.

### `Indeterminate` is never a failure

An `Indeterminate` mutation may have committed. Do not refund, do not tell the player it failed, and do not resubmit it without an operation id. Conduit never retries a mutation.

- `ifFailure` runs for the six known no-effect cases only. In 0.3.x it ran for every result that was not a `Success`, so a handler that refunds or reports a failure there no longer runs for an unknown outcome. Handle that case with `ifIndeterminate`.
- On a `TransactionalEconomy`, resubmit the same request with the same operation id. If the first attempt committed, the answer is its stored `Success` with `replayed()` set, and no money moves again. `findOperation(operationId)` answers the same question without resubmitting; a lookup that fails means "unknown", never "not committed".
- On any other provider there is no safe automatic recovery. Keep the action pending and report it.

```java
// One id per logical action, stored with the order.
UUID operationId = UUID.nameUUIDFromBytes(("shop:order:" + orderId).getBytes(UTF_8));

tx.transaction()
    .withdraw(playerId, price)
    .idempotencyKey(operationId)
    .reason("order " + orderId)
    .execute()
    .thenAccept(result -> {
        switch (result) {
            case EconomyResult.Success s       -> fulfil(orderId);      // committed now, or the first attempt had
            case EconomyResult.Indeterminate i -> keepPending(orderId); // still unknown: try again later with the same id
            default                            -> cancel(orderId);      // known no effect
        }
    });
```

Cancelling on a no-effect answer is safe once the first attempt's future has completed. While the first attempt may still be running in the provider, keep the order pending.

### No synthesised events

A provider that returns `Success` without an entry produces no `EconomyTransactionEvent`. In 0.3.x Conduit built an entry for deposits, withdrawals, the source side of a transfer, and bank deposits and withdrawals; 0.4.0 builds none. A `TRANSFER_IN` event appears only when the provider returns that entry. Conduit publishes one event per entry of a fresh `Success`, none for a replay and none for any other result. Both first-party bridges return their entries, so their events stay; the PlayerPoints bridge leaves out the recipient entry when it cannot state the recipient's balance (see [`bridges/README.md`](bridges/README.md)).

### Request metadata on events

In 0.3.x the request's metadata was merged into every published entry and replaced the provider's own keys. In 0.4.0 the event's copy of an entry takes the request's metadata only when the entry has no metadata of its own, and the request's reason only when the entry has no reason. Ids, amounts and balances are always the provider's. A provider that records the request's metadata in its own entries carries it itself.

### Keeping a handle

`whenProviderAvailable` runs once. A plugin that stores the provider subscribes with `Conduit.subscribeProvider` and replaces its handle on every call, as in the quick start above.

- The consumer runs now if a provider is registered, and again after every change of the active provider. When the last provider leaves it is not called, and the stored handle answers `Rejected(provider_retired)` until a new provider registers and the subscription delivers its handle.
- Calls to one consumer run one at a time, in the order of the changes, on a thread inside a registry call or a plugin disable. The consumer must not block and must not assume the server thread.
- The subscription is removed when the plugin is disabled, or by `getRegistry().unsubscribeProvider(consumer)`. No call starts after either returns.
- `subscribeProvider` is new in contract 1.1. A plugin that calls it on Conduit 0.3.x fails with `NoSuchMethodError`; guard it as described in [`bridges/README.md`](bridges/README.md#packaging-and-enable-rule).

### Banks

`BankingEconomy` is `@ApiStatus.Experimental`. Bank mutations (`bankDeposit`, `bankWithdraw`) run through the same interceptors as every other mutation, with one context whose `request` is null. A policy plugin therefore sees no actor, no metadata and no operation id for them, and no idempotency key exists for them. A veto, or an interceptor that throws, answers `Rejected(interceptor_veto)`; in 0.3.x the exception left the bank call. A banking provider that throws, completes its future exceptionally, or returns a null future or a null result is answered with `Indeterminate`, where 0.3.x let the failure through. A banking provider that returns no entry no longer gets a synthesised bank event.

### Keyed calls and idempotency

- A request with an operation id (`idempotencyKey(...)` on the builder, or a `*Idempotent` method) to a provider that is not a `TransactionalEconomy` answers `Unsupported("idempotency")` without calling the provider. In 0.3.x it threw.
- Keyed calls run through the same pipeline as every other mutation: both legs of a transfer are intercepted, and a fresh `Success` publishes one event per entry. A replay publishes nothing.
- An operation id is unique per provider, not per account. The same id with a different kind, account, counterparty, currency or amount fails the future with `IdempotencyMismatchException`.
- When an interceptor vetoes a keyed request, Conduit asks the provider's `findOperation` before it answers. A committed operation with the same parameters comes back as a replay, one with different parameters fails with `IdempotencyMismatchException`, no committed operation answers `Rejected(interceptor_veto)`, and a failed lookup answers `Indeterminate`.
- `TransactionalEconomy` has a new method, `findOperation(UUID)`, and its `*Idempotent` methods are default methods that build a keyed `MutationRequest` and call `execute`. An implementation of `TransactionalEconomy` implements `execute` and `findOperation`.
- A `TransactionalEconomy` compiled against 0.3.x and run unchanged on 0.4.0 loses its idempotency through Conduit without an error: it inherits the default `execute`, so keyed calls through a handle answer `Unsupported("idempotency")`, and on a veto its missing `findOperation` raises `AbstractMethodError`, which Conduit answers with `Indeterminate`. Rebuild it against 0.4.0 and implement both methods.
- `IdempotencyStore` moved to `so.alaz.conduit.testing.IdempotencyStore` in `conduit-test-fixtures`. The class in `conduit-api` is deprecated for removal. It is an in-memory test helper: a provider stores its operation results durably, together with the balance change.

### Interceptors and events

- An interceptor that throws vetoes the operation exactly as `false` does. Conduit logs the exception with the plugin that registered the interceptor, and the caller gets `Rejected(interceptor_veto)`. In 0.3.x the exception reached the caller.
- Events are asynchronous Bukkit events, delivered at most once and published from the completion of the mutation's future. The thread that completes the future is the provider's. A listener or a `thenAccept` callback must not block, and hops to a region or entity thread before it touches the world.
- Conduit sees only the mutations that enter through a handle. A provider's own operations, such as EssentialsX `/eco`, the PlayerPoints commands, or a provider's exchange, import or opening balance, run no interceptor and fire no Conduit event. A guard plugin that freezes a player through an interceptor does not stop those.

### Amounts and currencies

- Trailing zeros are accepted: `1.000` on a two-decimal currency and `5.0` on a zero-decimal currency pass. Amounts are never rounded.
- The scale is checked against the provider's own definition of the currency, found by `Currency.id()`. A currency id the provider does not know answers `CurrencyNotSupported` on a multi-currency provider and `Unsupported("currency")` on any other.

### For provider authors

- A provider built against 0.4.0 returns `"1.1"` from `requiredApiVersion()` and follows the [packaging and enable rule](bridges/README.md#packaging-and-enable-rule). Providers that declare `"1.0"` or `"1.0.0"` keep registering.
- `Economy.execute(MutationRequest)` is the single entry point for a money mutation. A native provider extends `AbstractEconomyProvider` and implements `execute` only; the legacy mutation methods are final there. A subclass that overrides one of them stops compiling, and one compiled against 0.3.x fails to load.
- A provider that implements the legacy mutation methods itself, like both bridges, inherits the default `execute`. It routes a request to the matching legacy method, answers a keyed request `Unsupported("idempotency")`, and copies the request's actor onto every returned entry that has none.
- Return your entries: the `DEPOSIT` or `WITHDRAWAL` entry, an `ADMIN_SET` entry for a set, and both `TRANSFER_OUT` and `TRANSFER_IN` for a transfer when you can state both sides. No entry, no event.
- Answer `ProviderError` only when you know that nothing changed, otherwise `Indeterminate`. A failed balance read completes the future exceptionally and never reads as zero.
- `createAccount` answers `Success` only when it created the record, and Conduit publishes `CREATED` for that answer alone; it no longer calls `hasAccount` first. A provider that still declares `"1.0"` may answer `Success` for an existing record, so Conduit publishes no `CREATED` event for it. An existing record answers `Rejected` with a provider code, and a provider that cannot create accounts answers `Unsupported`. `deleteAccount` succeeds only at a zero balance, and `renameAccount` creates nothing.
- Only a provider that declares `Capability.ECONOMY_ATOMIC_TRANSFER` promises that a failed transfer debits nothing.
- A provider reads metadata from `MutationRequest.metadata()`. `TransactionContext` is deprecated. `MutationRequest` refuses metadata that holds the reserved key `conduit.native-type` (`Transaction.NATIVE_TYPE_KEY`), which a provider writes on its own native entries.
- `conduit-test-fixtures` has an atomic transfer suite and stricter base and transactional suites; [`CHANGELOG.md`](CHANGELOG.md) lists the new cases and hooks.

## Modules

| Module | Description |
| --- | --- |
| `conduit-api` | The public API: interfaces, records, results, the default `execute` routing and the transaction builder. No shaded dependencies. |
| `conduit-core` | The runtime plugin: provider registry, dispatch, events, commands, metrics. |
| `bridges/bridge-essentialsx` | Native EssentialsX Economy bridge. |
| `bridges/bridge-playerpoints` | Native PlayerPoints bridge. |
| `bridges/bridge-template` | A starting point for writing your own economy bridge. |
| `conduit-test-fixtures` | Conformance tests every provider implementation should pass. |
| `examples/` | Reference plugins: a shop, points, per-action fees, and multi-economy. |

## Building

You'll need a Java 25 toolchain. If it isn't installed, Gradle provisions one through Foojay.

```bash
./gradlew build
```

That runs the full test suite and enforces the JaCoCo coverage gate.

## Documentation

- **[User and operator docs](https://alaz.so/conduit/docs)**: installation, commands, configuration
- **[Developer guide](https://alaz.so/conduit/docs/consumer-guide)**: building plugins against the API, with the [provider guide](https://alaz.so/conduit/docs/provider-guide) and [building a bridge](https://alaz.so/conduit/docs/building-a-bridge) for economy providers and bridges

## Contributing

We ship our own Conduit Bridges, but we know we'll never cover every plugin out there. Bridges are hot-pluggable and we actively encourage the community to build their own.

To make that easier, we include a [`bridge-template`](bridges/bridge-template) to start from. It comes with tests so you can run your bridge against the conformance fixtures until it's green. Issues and pull requests are welcome.

## License

Released under the [MIT License](LICENSE). © 2026 Alazso.
