# Conduit bridges

A bridge registers an existing economy plugin as a Conduit provider. Each bridge is its own plugin jar and needs both Conduit and the plugin it bridges on the server.

| Module | Bridges | Currency |
| --- | --- | --- |
| `bridge-essentialsx` | EssentialsX (built against 2.21.2, run with 2.22.0) | One currency, two fractional digits |
| `bridge-playerpoints` | PlayerPoints (built against 3.3.3, run with 3.3.5) | One whole-number currency |
| `bridge-template` | Nothing. An in-memory starting point for your own bridge | One currency, two fractional digits |

The bridges are built against contract 1.1 and return `"1.1"` from `requiredApiVersion()`. They need Conduit 0.4.0 or later: on Conduit 0.3.x a bridge logs one line and disables itself. Update Conduit and the bridges together.

## Servers the bridges ran on

The 0.4.0 bridges were run with Conduit 0.4.0 on these servers, all on Java 25.0.2:

| Server | `bridge-essentialsx` with EssentialsX 2.22.0 | `bridge-playerpoints` with PlayerPoints 3.3.5 |
| --- | --- | --- |
| Paper 26.3 build 262 | Ran | Ran |
| Paper 26.1.2 build 66 | Ran | Not run |
| Folia 26.3 build 28 | Not loadable (see Folia below) | Ran |

Where a bridge ran, it registered with Conduit and served the deposits, withdrawals, transfers, `set` calls and balance reads of a test plugin. Failure paths, such as insufficient funds or a refused PlayerPoints `pay`, were not exercised, and nothing that needs a player was run. EssentialsX 2.22.0 logs `You are running an unsupported server version!` on Paper 26.3 build 262, and still enables and serves the bridge.

## Folia

| Module | `folia-supported` | Why |
| --- | --- | --- |
| `bridge-essentialsx` | `false` | EssentialsX 2.22.0 does not declare Folia support, and the bridge requires it. Folia 26.3 build 28 refuses to load EssentialsX 2.22.0, Vault and the bridge, each as not marked as supporting Folia |
| `bridge-playerpoints` | `true` | PlayerPoints 3.3.5 declares Folia support. The bridge ran on Folia 26.3 build 28 with it |
| `bridge-template` | `true` | No host plugin. Not run on a server |

The Conduit plugin itself (`conduit-core`) declares `folia-supported: true` and ran on Folia 26.3 build 28.

## What the bridges report

Both bridges answer with a result when the host refuses or fails a change. These rules hold for both:

- **Requests.** A bridge implements the classic mutation methods and inherits the default `Economy.execute`, so it serves requests in its one currency without an operation id. A request with an operation id answers `Unsupported("idempotency")` and a request in another currency answers `Unsupported("currency")`; neither reaches the host. A request with an actor is served, and the actor is recorded on the entries the bridge returns.
- **Entries.** A deposit returns a `DEPOSIT` entry, a withdrawal a `WITHDRAWAL` entry, and a `set` an `ADMIN_SET` entry with the balance before and after. A transfer returns its `TRANSFER_OUT` and `TRANSFER_IN` entries (for the PlayerPoints exception, see below). Conduit publishes one event per entry.
- **Refusals.** A change the host refuses answers `Rejected` with a code that starts with the bridge id, `essentialsx:` or `playerpoints:`, and the balance stays as it was.
- **Unknown outcomes.** A change that the host may have applied answers `Indeterminate`. Conduit never retries it, and since the bridges serve no operation id there is no safe automatic resubmission: treat the outcome as unknown, not as a failure.
- **Transfers.** A transfer is compensated, not atomic, and neither bridge declares `ECONOMY_ATOMIC_TRANSFER`. A transfer answers `ProviderError` only when the bridge knows both balances are as they were before; otherwise it answers `Indeterminate`.
- **Accounts.** Neither host has a call to create, delete or name an account, so `createAccount`, `deleteAccount` and `renameAccount` answer `Unsupported` without calling the host. `accountsWithOwnerOf` and `accountsWithAccessTo` answer the account itself when the host knows it and an empty set otherwise, and `accountsWithMembershipTo` answers an empty set.
- **Reads.** A balance read that the host fails with an exception fails the returned future. A read that fails inside a change fails the bridge's future, which Conduit answers with `Indeterminate`.
- **Self-transfer.** A transfer from an account to itself throws `IllegalArgumentException`.

### EssentialsX

- **Threads.** Balance changes run on the server main thread, where EssentialsX applies its own changes (`/pay`, `/eco`, and plugins that call it from that thread), so a change of the bridge never lands between the read and the write of a change made there, nor the other way round. A change requested on the main thread runs before the call returns, except while a balance change is in progress there: a change requested by a listener of the EssentialsX balance event runs after EssentialsX writes, so that listener must not wait for the result on the main thread. Reads run on an async thread.
- **Listeners.** A listener of the EssentialsX balance event can change the balance that EssentialsX writes. The bridge reads every balance back after it writes it. A deposit, a withdrawal, a leg of a transfer or a debit written back whose balance reads back other than requested, or cannot be read back, answers `Indeterminate`, and the bridge leaves the balances as they are. A `set` reports the balance it reads back.
- **Limits.** A deposit, a `set` or a transfer credit above `max-money` answers `Rejected` with `essentialsx:max_money`; a transfer whose credit would go above `max-money` is refused before anything is written. A withdrawal or a transfer debit larger than the balance answers `InsufficientFunds`: the bridge never takes a balance below zero, whatever `min-money` is set to. A deposit or a `set` that EssentialsX refuses for `min-money`, or for a negative balance without `essentials.eco.loan`, answers `Rejected` with `essentialsx:min_money`. A host setting the bridge cannot read answers `ProviderError`. A write that EssentialsX fails after it may have applied it answers `Indeterminate`, including a `max-money` refusal that EssentialsX raises after a listener of its balance event changed the new balance.
- **Transfers.** The bridge writes the debit, then reads the recipient's balance and writes the credit. When the recipient's balance cannot be read, the credit fails before anything was written, or a read shows the recipient's balance unchanged, the bridge writes the debit back, reads it back, and answers `ProviderError`, or `AccountNotFound` when EssentialsX has no user for the recipient. When the credit may have been written, the debit is kept and the transfer answers `Indeterminate`. When writing the debit back fails, the transfer answers `Indeterminate` and the source may be short by the amount.
- **Pre-flight.** `canDeposit` answers `false` for an unknown account and for an amount that would take the balance above `max-money`. It also answers `false` when the deposit would leave the balance below zero, because EssentialsX refuses a negative balance below `min-money` or without the `essentials.eco.loan` permission. This is the cautious answer: EssentialsX would accept such a deposit for a player who holds that permission and stays above `min-money`.
- **Disabled economy.** With `disable-eco: true` in the EssentialsX config the bridge does not register at startup. If the setting is turned on later by an EssentialsX reload, every balance reads as zero, and a deposit or a `set` answers `Rejected` with `essentialsx:economy_disabled`.
- **Accounts.** EssentialsX creates an account when a player first joins, and the bridge never creates one. Any change to a UUID that EssentialsX does not know, a credit or a `set` included, answers `AccountNotFound`, also when EssentialsX finds no user only when it writes. A balance read for an unknown account is zero.
- **Shutdown.** When the bridge is disabled, it runs the balance changes still waiting for the main thread before it stops, so every future it returned completes. A change that cannot start after that answers `Rejected` with `shutting_down` and changes nothing.

Known limits:

- The currency always reports two fractional digits, whatever the EssentialsX currency format is set to.
- A change that another plugin makes from a thread other than the main thread is not serialised by EssentialsX, and can land between a read and a write of the bridge.
- The bridge marks a balance change of EssentialsX as in progress from its own `LOWEST` listener of the balance event to its own `MONITOR` listener. A `LOWEST` listener registered before the bridge's, or a `MONITOR` listener registered after it, runs outside that span: a change it requests through the bridge on the main thread runs at once, and EssentialsX then writes over it the balance it computed before the event.

### PlayerPoints

- **Refusals.** Any plugin can cancel a PlayerPoints change. A refused deposit, withdrawal or `set` answers `Rejected` with `playerpoints:give_refused`, `playerpoints:take_refused` or `playerpoints:set_refused`. An amount above 2147483647, and a deposit or transfer that would take the balance it credits above 2147483647, answers `Rejected` with `playerpoints:out_of_range` before PlayerPoints is called. A PlayerPoints command or another plugin that changes the balance between that check and the call can still make PlayerPoints refuse the credit: a deposit then answers `playerpoints:give_refused`, and a transfer follows the `pay` rule below.
- **Failures.** A deposit, withdrawal or `set` that PlayerPoints fails with an exception may have been applied and answers `Indeterminate`.
- **Set.** A `set` reads the balance after the write and reports that value, not the requested one.
- **Listeners.** A listener of the PlayerPoints change event can change the amount PlayerPoints applies without cancelling the change. The bridge reads the balance after a deposit, a withdrawal or a `pay`. When it is not the balance before plus or minus the amount (for a transfer, the source's balance), the change answers `Indeterminate` and the bridge leaves the points as they are. A change made outside the bridge between the change and that read has the same effect.
- **Transfers.** The bridge reads both balances before PlayerPoints' `pay`. When `pay` answers `false`, the bridge reads both again: both unchanged answers `ProviderError`, anything else, or a read that fails, answers `Indeterminate`. A `pay` that throws answers `Indeterminate`. A completed transfer returns the `TRANSFER_IN` entry only when the recipient's balance after `pay` is its balance before plus the amount. Otherwise a change made outside the bridge landed in between, and the transfer returns the `TRANSFER_OUT` entry alone, so no `TRANSFER_IN` event fires.
- **Pre-flight.** Not declared, because a veto cannot be known ahead of time. `canDeposit` and `canWithdraw` through Conduit throw `CapabilityNotSupportedException`.
- **Accounts.** Every UUID has an account with PlayerPoints, so `hasAccount` is always `true`. The points of an account are never reset by the bridge.
- **Amounts.** Whole numbers up to 2147483647, for an amount and for a balance.

Known limits:

- PlayerPoints 3.3.3 logs a failed database read and answers 0 points instead of failing. The bridge cannot tell that from a real zero, so it reports a zero balance, and a withdrawal then answers `InsufficientFunds`. For the same reason, a failed read after a refused `pay` of a recipient who held 0 looks unchanged.
- The bridge orders its own calls with per-account locks. PlayerPoints commands and other plugins change points without those locks.

## Packaging and enable rule

These rules apply to every Conduit provider, a third-party bridge included. A plugin that only calls Conduit follows the same packaging and descriptor rules, and the enable rule when it calls a 1.1 method such as `Conduit.subscribeProvider`.

### Version pair

Contract 1.1 (`Conduit.API_VERSION`, `"1.1"`) ships in the Conduit artifacts 0.4.0. Build against a released `conduit-api` at a pinned version, and run the conformance suites from `conduit-test-fixtures` at the same version. Both are published to `https://repo.alaz.so/releases`.

```kotlin
repositories {
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.alaz.so/releases")
}

dependencies {
    // <conduit> is the Conduit release you build against: 0.4.0 or later for contract 1.1.
    compileOnly("io.papermc.paper:paper-api:<paper>")
    compileOnly("so.alaz.conduit:conduit-api:<conduit>")

    testImplementation("so.alaz.conduit:conduit-api:<conduit>")
    testImplementation("so.alaz.conduit:conduit-test-fixtures:<conduit>")
}
```

`AbstractTransactionalEconomyConformanceTest` also needs `paper-api` on the test runtime classpath, for example as `testImplementation`.

### Never bundle or relocate the API

Exactly one copy of `so.alaz.conduit.api` exists on a server: the one inside the Conduit plugin jar. Depend on `conduit-api` with `compileOnly` only. Never shade, bundle or relocate it, and keep `conduit-api` and `conduit-test-fixtures` off your runtime classpath. A copy inside your jar is a second set of API classes that Conduit does not know.

The first-party build checks this. `verifyNoBundledConduitApi` runs with `check` for every bridge and example, and fails when:

- the plugin jar (the shadow jar, when the project builds one) holds an entry under `so/alaz/conduit/api/` or `so/alaz/conduit/testing/`; or
- the runtime classpath holds `conduit-api` or `conduit-test-fixtures`, as a project or as a `so.alaz.conduit` module, which catches an `implementation` dependency before any shading.

A third-party bridge can copy the task from the root `build.gradle.kts`. Its own check can be stricter: a bridge outside the Conduit repository has no reason to hold any `so/alaz/conduit/` entry.

### Descriptor

Declare Conduit in `paper-plugin.yml`:

```yaml
dependencies:
  server:
    Conduit:
      load: BEFORE
      required: true
      join-classpath: true
```

`load: BEFORE` loads Conduit before your plugin, `required: true` keeps your plugin from loading without it, and `join-classpath: true` gives your plugin access to the classes of the Conduit plugin, where the API lives. A bridge declares the plugin it bridges the same way, without `join-classpath`. Conduit's tests start no server, so this load order is not covered by an automated test.

### Enable rule

A provider built against contract 1.1 returns `"1.1"` from `requiredApiVersion()`. Conduit refuses to register a provider that requires a newer contract than the one it runs, with `IllegalArgumentException`. Providers that declare `"1.0"` or `"1.0.0"` keep registering.

The registration check alone is not enough: on Conduit 0.3.x, a class that references a 1.1 type such as `MutationRequest` can fail to link before `register` is reached. So `onEnable` first calls `Conduit.runtimeApiVersion()`, which Conduit 0.3.x does not have, inside a handler that treats `LinkageError` as "Conduit too old", and touches a 1.1 type only after it returns. `Conduit.API_VERSION` cannot replace that call: it is a compile-time constant, so in your plugin it holds the version you compiled against, not the running one.

Register last in `onEnable` and unregister first in `onDisable`:

```java
public final class MyBridgePlugin extends JavaPlugin {

    private MyEconomy economy;

    @Override
    public void onEnable() {
        try {
            Conduit.runtimeApiVersion();
        } catch (LinkageError conduitTooOld) {
            getLogger().severe("Conduit 0.4.0 or later (contract 1.1) is required; this bridge will not register.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        // Set up the host and the provider here; 1.1 types are safe from this point.
        this.economy = new MyEconomy();
        Conduit.getRegistry().register(economy, this, ServicePriority.Normal);
    }

    @Override
    public void onDisable() {
        if (economy != null && Conduit.isInitialized()) {
            Conduit.getRegistry().unregister(economy);
        }
    }
}
```

`Conduit.isInitialized()` is false when Conduit was disabled before your plugin, for example by `disablePlugin(Conduit)` at runtime. `Conduit.getRegistry()` then throws `IllegalStateException`, so `onDisable` skips the call.

After `unregister` returns, Conduit retires the provider's handle: a consumer that still holds it gets `Rejected(provider_retired)` for a mutation and a failed future for a read, and a call already handed to your provider completes with your provider's answer. When a plugin is disabled without unregistering, Conduit removes its providers itself.

The `runtimeApiVersion()` guard follows from the class loading rules. It has not been run against a Conduit 0.3.x server.

## Writing your own

Start from `bridge-template`: it follows the packaging and enable rule above. Run the conformance suites from `conduit-test-fixtures` against your provider until they pass:

- `AbstractEconomyConformanceTest`, for every provider. It calls the provider from several threads and includes self-transfer and account lifecycle cases. Override `prepareAccount` when accounts appear another way than through `createAccount` (on a player's first join, for example), and `openingBalance` when a new account starts with a balance. A lifecycle case that needs something the provider declines, such as a working `deleteAccount`, is skipped through a JUnit assumption.
- `AbstractAtomicTransferConformanceTest`, for a provider that declares `ECONOMY_ATOMIC_TRANSFER`. The provider's test supplies `failNextTransferBetweenLegs()`. Running it against a provider without the flag fails.
- `AbstractTransactionalEconomyConformanceTest`, for a `TransactionalEconomy`. `restartProvider()` reopens the provider over the same storage, and `failNextLookup()` makes the next `findOperation` fail; the cases that need either are skipped when the hook is not available.
