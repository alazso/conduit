# Conduit Design Document

> **Project:** Conduit | **Author:** Alazso | **Package:** `so.alaz.conduit`
>
> **Status:** this document specifies Conduit contract 1.1 (`Conduit.API_VERSION` is `"1.1"`), first shipped in the Conduit artifacts 0.4.0. The contract version and the artifact version form a pair (section 15). The architecture that Conduit shares with Ledger and Taffy is described in `ECOSYSTEM_ARCHITECTURE.md`, in the Alazso ecosystem notes.
>
> A ground-up, single-domain **Economy** abstraction for modern Minecraft (26.1+),
> targeting Paper/Folia, Java 25, async-first, `BigDecimal`-everywhere, with
> structurally decomposed extensions for banks, multi-currency, and transactional
> ledgers. Conduit is **not** a Vault fork, shim, or drop-in replacement; it is
> its own API under `so.alaz.conduit`. Plugins and servers choose Conduit or Vault;
> Conduit does not pretend to be either.

**Reading this document.** Sections and rules marked *normative* are the contract. Interface listings show the shape of each type; the source of `conduit-api` holds the exact declarations, annotations and Javadoc. Code under a **Sample** label shows usage and is not part of the contract. A *handle* is the object a consumer receives from the registry for a provider; the *dispatch layer* is the Conduit code between a handle and its provider.

---

## Table of Contents

1. [Vision & Goals](#1-vision--goals)
2. [What We Keep, What We Cut](#2-what-we-keep-what-we-cut)
3. [Project & Build Infrastructure](#3-project--build-infrastructure)
4. [Core Architecture](#4-core-architecture)
5. [Economy API](#5-economy-api)
6. [Event System](#6-event-system)
7. [Provider System](#7-provider-system)
8. [Platform Support](#8-platform-support)
9. [First-Party Bridges](#9-first-party-bridges)
10. [PlaceholderAPI Integration](#10-placeholderapi-integration)
11. [Security Considerations](#11-security-considerations)
12. [Developer Experience](#12-developer-experience)
13. [Testing Strategy](#13-testing-strategy)
14. [Adoption Strategy & Migration](#14-adoption-strategy--migration)
15. [Versioning & Stability Contract](#15-versioning--stability-contract)
16. [Roadmap](#16-roadmap)

---

## 1. Vision & Goals

### Scope

Conduit gives plugins one interface to call for money. The plugins that call it (consumers) and the plugins that implement it (providers) never depend on each other: consumers compile against `conduit-api`, providers register with the running Conduit plugin, and Conduit routes each call to the active provider.

Conduit covers one domain, economy: exact amounts, asynchronous calls, typed outcomes, events and interceptors, and an idempotency contract for providers that can keep one. Permission, chat and metadata are not Conduit's concern (section 2).

### Design Principles

**Async by default.** Every operation that touches a database, file, or network is non-blocking. There is no synchronous convenience facade on the public API; callers use `CompletableFuture` chains. Tests may block with `.join()` explicitly.

**UUID-first.** Accounts are identified by `UUID` everywhere. There is no name-based fallback on the primary API surface.

**`BigDecimal` everywhere.** No `double` anywhere in the public API: interfaces, records, result types, or facades. Floating-point money is structurally excluded, not merely discouraged.

**Immutable value objects.** `Balance`, `Transaction`, `MutationRequest` and the `EconomyResult` cases are records. No mutable state leaks out of providers.

**Capability-aware.** Consumers ask at runtime what a provider supports, both structurally (the extension interface set the provider implements) and as fine-grained flags (`Capability.ECONOMY_PREFLIGHT`, `Capability.ECONOMY_ATOMIC_TRANSFER`, etc.), before calling it. A provider that cannot serve a request answers with a typed result (`Unsupported`) instead of throwing.

**Fail loudly, fail fast.** A misconfigured or missing provider throws a clear, descriptive exception immediately rather than silently returning `false` or `0`. A failed read fails its future; an unknown balance is never reported as zero.

**Paper only.** Conduit and its bridges ship `paper-plugin.yml` descriptors and use Paper APIs. Conduit 0.4.0 ran on Paper 26.3, Paper 26.1.2 and Folia 26.3 (section 8).

**Zero dead weight.** No bridges for abandoned plugins. No compile-time dependencies on decade-old JARs. Bridges are community-contributed and hot-pluggable.

**Out of scope: Permission, Chat, Metadata, Vault compatibility.** Conduit will not grow a Permission API, a Chat API, or a general-purpose Metadata API. It also will not ship `net.milkbowl.vault.*` shims, Vault consumer bridges, or any mechanism that lets Vault plugins run unchanged. If you need permissions, depend on LuckPerms directly; if you need chat formatting, use a chat plugin's native API; if you need typed plugin metadata, use PDC or your plugin's own storage; if you want Vault, keep Vault. Conduit is for plugins and servers that deliberately adopt `so.alaz.conduit.api` for economy only.

---

## 2. What We Keep, What We Cut

### Keep (from Vault, conceptually)

- The abstraction-layer model itself: one interface, many backends, zero coupling between consumers and providers
- Priority-based provider registration, in Conduit's own registry rather than Bukkit's `ServicesManager` (section 4)
- An admin command surface (`/conduit ...`)
- Usage metrics, through FastStats, shaded and relocated into the Conduit plugin jar; `metrics.enabled: false` in `config.yml` turns them off
- A permissive license: Conduit is MIT licensed

### Cut (from Vault)

- **Permission domain.** Conduit ships no Permission API. Use LuckPerms directly.
- **Chat domain.** Conduit ships no Chat API. Use a chat plugin's native API.
- **Metadata domain.** Conduit ships no general-purpose Metadata API (`MetadataStore`, typed cross-plugin key-value, player/group/world meta). Use LuckPerms meta, PDC, or plugin-specific storage.
- **Vault back-compat.** No `vault-compat` module, no `net.milkbowl.vault.*` shims, no Vault v1 consumer bridge, no runtime dependency on Vault. Conduit is not a drop-in replacement and does not pretend to be one.
- **Economy conversion.** Conduit has no command that copies balances from one economy to another. A one-time import belongs to the provider that receives the data (in the target architecture, Ledger).
- Bridges for abandoned plugins, in any domain
- `String playerName` as the primary player identifier
- Synchronous-only method signatures on async-capable operations
- `double` for monetary amounts
- `json-simple` dependency
- CurseForge update checker
- Travis CI
- `Double`-based version comparison
- `build.xml` (Ant)
- The `private Vault plugin = this` antipattern
- HTTP Maven repositories
- Java 8 source/target

### Restructure

- The API and implementation are separate artifacts, with the API as a proper multi-module Gradle project
- The bridge system is a documented extension point, not internal coupling
- Version comparison uses semantic versioning properly

---

## 3. Project & Build Infrastructure

### Build System: Gradle (Kotlin DSL)

Conduit builds with Gradle and the Kotlin DSL: one multi-module build, build caching, incremental compilation, and the dependency versions in one place (the root `build.gradle.kts`).

```
conduit/
+-- conduit-api/              Public API artifact: economy interfaces, records, results, events
+-- conduit-core/             The Conduit plugin: registry, dispatch layer, commands, metrics, update check
+-- conduit-test-fixtures/    Conformance suites and MockEconomy, published with conduit-api
+-- bridges/
|   +-- bridge-essentialsx/   EssentialsX economy bridge
|   +-- bridge-playerpoints/  PlayerPoints bridge
|   +-- bridge-template/      In-memory starting point for a third-party bridge
+-- examples/
|   +-- conduit-economy/      In-memory provider and consumer for a development server
|   +-- conduit-enderfee/     Consumer that charges a fee to open an ender chest
|   +-- conduit-points/       Second in-memory provider ("points")
|   +-- conduit-shop/         Consumer whose server owner selects the economy it uses
+-- build.gradle.kts
```

### Java Version: 25

Paper 26.1 requires Java 25. Conduit uses:
- Records (immutable value objects throughout the API)
- Sealed interfaces (the `EconomyResult` outcome model, `Result`, `OperationResult`)
- Pattern matching (`instanceof` and `switch`)
- Scoped values (JEP 506, final in Java 25), the mechanism behind `CallerToken`

### Dependencies (api module)

**Sample** (simplified from `conduit-api/build.gradle.kts` and the root build):

```kotlin
dependencies {
    compileOnly("io.papermc.paper:paper-api:26.1.2.build.66-stable")
    compileOnly("org.jetbrains:annotations:24.1.0")   // added to every module by the root build
}
```

The API module has **zero shaded dependencies**. It depends only on Paper API (which every consumer already has) and the JetBrains annotations, both `compileOnly`. Consumers and providers add `conduit-api` as `compileOnly`; at runtime the API classes come from the Conduit plugin jar (section 7, packaging rule).

`conduit-test-fixtures` adds JUnit 5 and AssertJ, in which its suites are written. Neither published library carries a Taffy type or a Vault type: `verifyDependencyBoundaries` fails the build when `conduit-api` or `conduit-test-fixtures` resolves or names Taffy or `conduit-core`, when any runtime classpath holds Taffy, or when any classpath holds Vault.

### paper-plugin.yml

Conduit's descriptor (`conduit-core/src/main/resources/paper-plugin.yml`; the build fills in `${version}`):

```yaml
name: Conduit
version: "${version}"
description: Gold-standard Economy abstraction for Paper/Folia plugins
authors: [Alazso]
website: https://github.com/alazso/conduit
api-version: "26.1"
folia-supported: true
load: STARTUP
bootstrapper: so.alaz.conduit.core.ConduitBootstrapper
loader: so.alaz.conduit.core.ConduitLoader
main: so.alaz.conduit.core.ConduitPlugin
dependencies:
  server:
    PlaceholderAPI:
      load: BEFORE
      required: false
```

`paper-plugin.yml` gives Conduit Paper's bootstrapper and loader lifecycle and declared load ordering. Providers declare Conduit as a dependency in their own descriptor (section 7), so no bridge needs a `PluginEnableEvent` listener to find Conduit.

### CI/CD: GitHub Actions

`.github/workflows/ci.yml` runs on every push to `main` and on every pull request against it, on Ubuntu with Temurin Java 25:

```yaml
- run: ./gradlew build --no-configuration-cache --stacktrace
- run: bash .github/scripts/release-selftest.sh
```

`build` runs the unit tests and conformance suites of every module, the coverage gate of `conduit-core` and the verification tasks listed in section 13. The test and coverage reports are uploaded as a workflow artifact. Releases are built by `.github/workflows/release.yml`.

### Update Checking

On startup Conduit asks the GitHub Releases API once, asynchronously, for the latest Conduit release, and logs a notice when that release is newer than the running version. `update-checker.enabled: false` in `config.yml` turns the check off. No request is made per player join.

---

## 4. Core Architecture

### Module Boundaries

```
+-------------------------------------------------------------+
|                         conduit-api                         |
|  Economy + extensions (MultiCurrency, Transactional,        |
|  Banking, Leaderboard), MutationRequest, results, events    |
|  (interfaces, records, enums, default methods)              |
+------------------------------+------------------------------+
                               | embedded, unrelocated
+------------------------------v------------------------------+
|              conduit-core (the Conduit plugin)              |
|  Registry, dispatch layer, interceptor bus, event           |
|  publisher, commands, metrics, update check                 |
+------------------------------+------------------------------+
                               | providers register at runtime
+------------------------------v------------------------------+
|  Providers: bridges (separate jars) and native providers    |
|  EssentialsX bridge, PlayerPoints bridge, Ledger (target)   |
+-------------------------------------------------------------+
```

Consumer plugins and providers compile against `conduit-api` only. They never import from `conduit-core`, which is not published as a library, or from a bridge. Exactly one copy of the API classes exists on a server, inside the Conduit plugin jar (section 7, packaging rule).

### ProviderRegistry

The registry is Conduit's own list of providers; it does not use Bukkit's `ServicesManager`. It provides:

- One registration per backend, with the extension interfaces derived from the provider instance
- Stable provider ids and explicit selection by id
- Handles that route every call through the dispatch layer and are retired with their provider
- Nullable vs. required provider access
- Provider-change events and repeating provider subscriptions
- Thread-safe hot-swap

```java
public interface ProviderRegistry {

    // --- Lookup ---
    <T> Optional<T> getProvider(Class<T> service);
    <T> T requireProvider(Class<T> service);                 // throws ProviderNotFoundException
    <T> List<T> getProviders(Class<T> service);              // every registered backend implementing service
    Optional<Economy> getProvider(String providerId);        // by stable provider id
    <T> ProviderInfo<T> getProviderInfo(Class<T> service);

    // --- Registration ---
    void register(Economy provider, Plugin plugin, ServicePriority priority);
    void unregister(Economy provider);

    // Deprecated for Economy providers: an Economy provider is registered exactly as by
    // register(Economy, ...); `service` is only checked with Class.isInstance.
    @Deprecated <T> void register(Class<T> service, T provider, Plugin plugin, ServicePriority priority);
    @Deprecated <T> void unregister(Class<T> service, T provider);

    // --- Deferred consumption ---
    <T> void whenProviderAvailable(Class<T> service, Consumer<T> consumer);               // single-shot
    <T extends Economy> void subscribeProvider(Class<T> service, Plugin plugin, Consumer<T> consumer); // repeating
    void unsubscribeProvider(Consumer<?> consumer);

    // --- Caller identity & interceptors ---
    CallerToken registerCaller(Plugin plugin);
    void registerInterceptor(EconomyTransactionInterceptor interceptor, Plugin plugin, ServicePriority priority);
    void unregisterInterceptor(EconomyTransactionInterceptor interceptor);
}

public record ProviderInfo<T>(
    Optional<T> activeProvider,
    List<T> allProviders,
    @Nullable ServicePriority activePriority,
    @Nullable Plugin activeRegistrant
) {}
```

#### Registration & Resolution (normative)

The registry's job is to make the extension-interface decomposition (Appendix A) safe: an extension never resolves to a different backend than `Economy`.

1. **One registration per backend.** A provider instance is registered once, with `register(Economy, Plugin, ServicePriority)`. The set of extension interfaces it offers is derived from the instance, not from a registered type. A second registration of the same instance is refused with `IllegalStateException`.
2. **Provider identity.** `Economy.getName()` is the stable provider id. It is constant for the life of the provider and is compared ignoring case. A registration whose id equals that of a registered provider is refused with `IllegalStateException`. The first-party ids are `"EssentialsX"` and `"PlayerPoints"`; Ledger uses `"Ledger"`.
3. **Selection.** Exactly one backend is active: the configured override (`economy.provider-override` in `config.yml`) if it matches a registered id, otherwise the highest `ServicePriority`, otherwise the earliest registration. An override that matches nothing is logged as a warning and shown by `/conduit info`.
4. **Same-backend extension discovery.** `getProvider(X.class)` and `requireProvider(X.class)`, for `Economy` or any extension interface X, resolve the active backend first and return its handle only if that backend implements X. They never return a different backend than `getProvider(Economy.class)`. `getProviders(X.class)` is the only lookup that returns backends that are not active: every registered backend that implements X, in priority order.
5. **Handles.** The registry hands out handles, never raw providers. A handle declares `Economy` plus those of `MultiCurrencyEconomy`, `TransactionalEconomy`, `BankingEconomy` and `LeaderboardEconomy` that its provider implements, and no other interface; a provider-defined composite interface cannot be served and must not be declared. `getProvider(providerId)` resolves to the provider's handle as soon as `register` returns, on any thread. A handle is bound to one backend for its lifetime and is never re-routed. A consumer that needs a specific backend (a provider's own commands, a retry of an earlier operation) obtains the handle by id and keeps it.
6. **Retirement.** After `unregister` returns, after the registering plugin is disabled, and after Conduit is disabled, the provider's handles are retired. A mutation submitted to a retired handle answers `Rejected(provider_retired)` without reaching the provider. A read on a retired handle fails with `ProviderNotFoundException`. A call already handed to the provider completes with the provider's own outcome. Its events are published while Conduit is enabled; once Conduit is disabled the scheduler refuses them, and the dispatcher logs the failure at `WARNING` and returns the outcome unchanged. There is no silent switch to another backend.
7. **Change notification.** `ActiveProviderChangeEvent` fires once per change of the active backend, for `Economy.class` only, with handles (never raw providers) as payload, and also when the last provider leaves; `getNewProvider()` is then null. None fires when Conduit is disabled (rule 8).
8. **Isolation and purge.** Deferred consumers, provider subscriptions and lifecycle event publication run after the registry lock is released, each in its own try and catch. A failure other than a `VirtualMachineError` is logged, with the owning plugin where the registry knows one, and never leaves `register` or `unregister`. When a plugin is disabled, the registry removes its providers, interceptors, provider subscriptions and caller token. A plugin that is not enabled cannot register a provider, a subscription, a caller or an interceptor: the call throws `IllegalStateException`, so nothing outlives the purge. A `whenProviderAvailable` consumer has no owning plugin; it leaves the registry once it has run. `whenProviderAvailable` defers its consumer only when no provider is present: with a provider present, the consumer runs on the calling thread before the method returns, and an exception it throws reaches the caller. A deferred consumer runs later, on the thread of the registry change that made a provider present, and an exception it throws, other than a `VirtualMachineError`, is logged at `WARNING` and does not leave that call. When the Conduit plugin is disabled, the registry retires every handle and removes every provider, provider subscription, caller token, interceptor and waiting `whenProviderAvailable` consumer, and publishes no event and calls no consumer, because the scheduler refuses the tasks of a disabled plugin. A registry reference kept after that finds no provider: `unregister`, `unsubscribeProvider`, `unregisterInterceptor` and the purge of a disabled plugin do nothing and publish nothing, and `register`, `subscribeProvider`, `whenProviderAvailable`, `registerCaller` and `registerInterceptor` throw `IllegalStateException`.
9. **Repeating subscription.** `subscribeProvider(service, plugin, consumer)` is how a consumer keeps a current handle across provider changes. `service` is `Economy` or one of its extension interfaces, because `ActiveProviderChangeEvent` exists for economy providers only.
   - First call: if `getProvider(service)` is present when `subscribeProvider` is called, the consumer runs once with that handle, on the calling thread before the method returns. When another thread is delivering at that moment, that thread delivers it in order, possibly after the method has returned.
   - Later calls: after every `ActiveProviderChangeEvent`, the consumer runs once with the handle that `getProvider(service)` then returns. For an extension interface X it runs only when the new active backend implements X.
   - No new provider: when the last provider leaves, or the new active backend does not implement X, the consumer is not called. The handle it holds keeps rules 5 and 6: it serves its own backend while that backend is registered and is retired otherwise. A consumer that must react to the absence itself listens to `ActiveProviderChangeEvent`.
   - Threading: deliveries to a consumer are serialised, one at a time and in the order of the changes, so the last call carries the handle of the latest change. A change that a consumer makes from inside its call is delivered after it returns. A call runs after the event of its change has been handed to the event publisher; no order relative to the listeners of `ActiveProviderChangeEvent` is promised. The consumer must not block, must not assume the server thread, and stores the handle in a `volatile` field or an `AtomicReference`.
   - Isolation: each call runs in its own try and catch with the owning plugin logged. A throwing consumer never fails `register` or `unregister` and never stops delivery to other subscribers.
   - Unsubscription: `unsubscribeProvider(consumer)` removes every subscription of that consumer instance (compared by identity), for every service type, and is idempotent. No call starts after it returns; a call that is already running completes. The registry removes a plugin's subscriptions when that plugin is disabled, so a consumer that subscribes in `onEnable` needs no code in `onDisable`.
   - `whenProviderAvailable` is unchanged and runs once.

### Capability System

Every provider declares what it can do before you call it.

```java
public interface Capable {
    Set<Capability> capabilities();

    default boolean supports(Capability capability) {
        return capabilities().contains(capability);
    }
}

public enum Capability {
    // Fine-grained flags within the Economy interface and its extensions.
    // BankingEconomy, TransactionalEconomy, MultiCurrencyEconomy and LeaderboardEconomy are
    // extension interfaces, not capabilities: implementing one is the capability signal.
    // See the "Capability enforcement boundary" below for why the two are separate.
    ECONOMY_OFFLINE_PLAYERS,     // provider can act on accounts for offline players
    ECONOMY_FRACTIONAL_BALANCES, // balances support sub-integer precision
    ECONOMY_PREFLIGHT,           // provider implements canDeposit / canWithdraw checks
    ECONOMY_ATOMIC_TRANSFER,     // transfer commits both legs in one provider transaction or neither
}
```

**Sample:**
```java
// Structural capability: provided by implementing the extension interface
Optional<BankingEconomy> banking = registry.getProvider(BankingEconomy.class);
banking.ifPresent(b -> b.getBankBalance("spawn_bank").thenAccept(bal -> { ... }));

// Fine-grained flag: queried on a provider that implements the interface
Economy economy = registry.requireProvider(Economy.class);
if (economy.supports(Capability.ECONOMY_PREFLIGHT)) {
    economy.canDeposit(uuid, amount).thenAccept(allowed -> { ... });
}
```

#### Capability enforcement boundary (normative)

Capability is enforced **two different ways** in this API, and an implementer must not blur the two:

- **Structural capabilities** (banking, transaction history, multi-currency, leaderboards) are expressed by the type system through the `BankingEconomy` / `TransactionalEconomy` / `MultiCurrencyEconomy` / `LeaderboardEconomy` extension interfaces. Discovery is by `registry.getProvider(BankingEconomy.class)` returning `Optional.empty()` for providers that don't implement it. Calling a method on a structural-capability interface MUST NOT throw `CapabilityNotSupportedException`: if the consumer holds a reference to a `BankingEconomy`, the methods are unconditionally callable. The type system is the enforcement mechanism; runtime checks on top would be redundant and contradict the decomposition design (Appendix A, *Extension Interfaces over Separate Services*).

- **Fine-grained capabilities** (`Capability.ECONOMY_PREFLIGHT`, `ECONOMY_OFFLINE_PLAYERS`, `ECONOMY_FRACTIONAL_BALANCES`, `ECONOMY_ATOMIC_TRANSFER`) are runtime-flagged within an interface that the provider already implements. These ARE the cases where `CapabilityNotSupportedException` and `@RequiresCapability` apply: the provider implements the interface, but a specific method on that interface depends on a feature the provider doesn't have. The consumer queries `provider.supports(Capability.X)` first; a handle throws `CapabilityNotSupportedException` when a method annotated `@RequiresCapability` (`canDeposit`, `canWithdraw`) is called on a provider without the flag. `ECONOMY_ATOMIC_TRANSFER` gates no method: `transfer` exists on every provider, and the flag states how the provider performs it (section 5, Atomic transfer).

Concretely: there is no `Capability.BANKING`, no `Capability.MULTI_CURRENCY`, no `Capability.TRANSACTION_HISTORY` in the enum. If you find yourself wanting one, you are recreating the structural decomposition as a runtime check, which is exactly the dual-surface pattern the project was designed to eliminate. Use the extension interface.

### CallerToken

A `CallerToken` attributes an economy call to a plugin. A plugin obtains one from the registry at startup and binds it with a `ScopedValue` (JEP 506) around its economy calls.

Tokens are cooperative attribution, not authentication. `CallerToken.create` is a public static factory and `registerCaller` accepts any `Plugin`, so a token states which plugin claims to make a call, not which plugin made it. Interceptors and listeners may use it for logging, policy and analytics, never as a security boundary.

```java
public final class CallerToken {
    /** Sentinel for calls made without a bound token. */
    public static final CallerToken ANONYMOUS = ...;

    private static final ScopedValue<CallerToken> CURRENT = ScopedValue.newInstance();

    @ApiStatus.Internal
    public static CallerToken create(Plugin plugin, String pluginName);   // what registerCaller uses

    /** Run action with this token bound for the duration. */
    public static void runWith(CallerToken token, Runnable action);

    /** Run a returning action with this token bound (use when wrapping CF start). */
    public static <T> T callWith(CallerToken token, Callable<T> action) throws Exception;

    /** Read the current token anywhere in the call stack. Returns ANONYMOUS if unset. */
    public static CallerToken current();

    /** Capture current() now and bind it again when the returned task or executor runs. */
    public static Runnable wrapping(Runnable action);
    public static Executor propagating(Executor delegate);

    public @Nullable Plugin plugin();
    public String pluginName();
    public UUID tokenId();                 // random per token
}
```

**Sample:**

```java
// Plugin startup: once
CallerToken token = Conduit.getRegistry().registerCaller(this);

// At each call site
CallerToken.runWith(token, () -> economy.deposit(uuid, amount));

// When you need the CompletableFuture back:
CompletableFuture<EconomyResult> future = null;
try {
    future = CallerToken.callWith(token, () -> economy.deposit(uuid, amount));
} catch (Exception e) { /* Callable wrapping only; deposit() itself is async */ }
```

**Threading contract (normative):** for the convenience methods and the builder, the caller is read from `CallerToken.current()` synchronously at the call boundary, on the submitting thread, and travels in the request (section 5, MutationRequest); a consumer that builds a `MutationRequest` itself supplies the `caller` component. Nothing after that boundary reads the scoped value: the provider receives the caller in the request, and interceptors and events receive it from there. A continuation of the returned future therefore needs no token for the call that is already running. A continuation that starts a further economy call on another thread binds the token again (`CallerToken.runWith`, `CallerToken.wrapping` or an executor from `CallerToken.propagating`). Calls made without a bound token carry `CallerToken.ANONYMOUS`: detectable, loggable, not a failure.

### Result Types

All fallible operations return typed results rather than raw primitives or booleans.

```java
// For operations that return a typed value on success
public sealed interface Result<T> permits Result.Success, Result.Failure {
    record Success<T>(T value) implements Result<T> {}
    record Failure<T>(String reason, @Nullable Throwable cause) implements Result<T> {}

    boolean isSuccess();
    T getOrThrow();
    T getOrDefault(T fallback);
    Optional<T> toOptional();
}

// For void-returning fallible operations; replaces Result<Void> (null success inhabitant is a smell)
public sealed interface OperationResult permits OperationResult.Success, OperationResult.Failure {
    record Success() implements OperationResult {}
    record Failure(String reason, @Nullable Throwable cause) implements OperationResult {}

    boolean isSuccess();
    void orThrow() throws OperationException;

    static OperationResult success() { return new Success(); }
    static OperationResult failure(String reason) { return new Failure(reason, null); }
    static OperationResult failure(String reason, Throwable cause) { return new Failure(reason, cause); }
}

// Economy-specific: all monetary values are BigDecimal, no double anywhere
public sealed interface EconomyResult permits
    EconomyResult.Success, EconomyResult.InsufficientFunds, EconomyResult.AccountNotFound,
    EconomyResult.CurrencyNotSupported, EconomyResult.Rejected, EconomyResult.Unsupported,
    EconomyResult.ProviderError, EconomyResult.Indeterminate {

    record Success(
        UUID account,                  // primary account: target, or source for a transfer
        Currency currency,
        BigDecimal newBalance,         // balance of `account` at commit
        @Nullable Transaction transaction,  // primary entry; equals entries.get(0) when present
        List<Transaction> entries,     // provider-authored entries of this operation
        @Nullable UUID operationId,    // the provider's durable operation id
        boolean replayed               // true for a stored result of an earlier execution
    ) implements EconomyResult {
        // For providers without entries lists or operation ids:
        // entries = transaction == null ? List.of() : List.of(transaction), operationId = null, replayed = false.
        public Success(UUID account, Currency currency, BigDecimal newBalance, @Nullable Transaction transaction) { ... }
    }

    record InsufficientFunds(BigDecimal balance, BigDecimal requested, Currency currency) implements EconomyResult {}
    record AccountNotFound(UUID uuid) implements EconomyResult {}
    record CurrencyNotSupported(Currency currency) implements EconomyResult {}

    /** Known refusal with no effect, by an interceptor or by a provider business rule. */
    record Rejected(@Nullable String code, String reason) implements EconomyResult {
        public static final String INTERCEPTOR_VETO = "interceptor_veto";
        public static final String PROVIDER_RETIRED = "provider_retired";
        public static final String SHUTTING_DOWN = "shutting_down";
        public Rejected(String reason) { this(null, reason); }
    }

    /** Definite no effect: this provider cannot perform this kind of request. */
    record Unsupported(String feature) implements EconomyResult {}

    /** Definite failure with no effect. */
    record ProviderError(String message, @Nullable Throwable cause) implements EconomyResult {}

    /** The provider cannot say whether the mutation committed. Never retried automatically. */
    record Indeterminate(@Nullable UUID operationId, String message, @Nullable Throwable cause)
            implements EconomyResult {}

    boolean isSuccess();
    default boolean isIndeterminate() { ... }

    // Helpers: success(), ifSuccess(...), committedBalance(), ifFailure(...) (every case except
    // Success and Indeterminate), ifIndeterminate(...), describe().
}
```

#### Outcome model (normative)

1. **Three classes of outcome.** Every case belongs to exactly one:
   - committed: `Success`;
   - known, no effect: `InsufficientFunds`, `AccountNotFound`, `CurrencyNotSupported`, `Rejected`, `Unsupported`, `ProviderError`;
   - unknown: `Indeterminate`.

   A provider that cannot prove "no effect" returns `Indeterminate`, never `ProviderError`. No result claims more than its source knows. `Indeterminate` is never a failure: the mutation may have committed.
2. **`Rejected`.** A known refusal with no effect, by an interceptor or by a provider business rule. `code` is nullable and machine-readable. Conduit owns three codes: `interceptor_veto` (an interceptor refused or threw; section 6), `provider_retired` (the handle is retired; section 4) and `shutting_down` (the submission was refused before any work started because the runtime or the provider is shutting down). The dispatch layer is the only source of the first two; a provider may return `shutting_down` with that meaning. A provider-owned code is namespaced `<provider id>:<code>` in lower case, where the provider id is `getName()` in lower case, for example `ledger:limit_exceeded`, `essentialsx:max_money` or `playerpoints:give_refused`. A provider maps insufficient funds to `InsufficientFunds`, an unknown currency to `CurrencyNotSupported`, a missing account to `AccountNotFound`, and every other business refusal to `Rejected`.
3. **Operation id.** `Success.operationId` and `Indeterminate.operationId` carry the provider's durable operation id. It equals the request's `operationId` when one was supplied; otherwise the provider may assign one. It is non-null on every `Success` and `Indeterminate` that a `TransactionalEconomy` authors in answer to a mutation. An `Indeterminate` that the dispatch layer builds (rule 6) carries the request's `operationId`, null for a request without one. The results of `createAccount`, `deleteAccount` and `renameAccount` may carry a null operation id. A provider without durable operation identity (both first-party bridges) leaves it null. The same id is carried on every transaction event of the operation (section 6).
4. **Entries.** `entries` holds the provider-authored `Transaction` records of the requested operation, in order, at least one per affected account when the provider can state it authoritatively: for a transfer, the `TRANSFER_OUT` and the `TRANSFER_IN` entry of the same commit. Provider-native side entries written in the same commit (an opening balance, for example) need not appear. A provider that cannot state the recipient side authoritatively supplies the source entry only; a `TransactionalEconomy` answering a keyed request may not (section 5, Idempotency). The dispatch layer never reads a balance to build or complete an entry. The constructor enforces that `transaction` is `entries.get(0)`, or null when `entries` is empty.
5. **Replay.** `replayed = true` marks the stored result of an earlier execution. On a replay, `newBalance` and the entries are the values recorded at commit, not current balances.
6. **Normalisation.** The dispatch layer turns every way a provider can fail to answer into a result. A provider method that throws synchronously, a future that completes exceptionally, a null future and a null result all answer `Indeterminate` (with the cause, where there is one). The one exception: an `IdempotencyMismatchException` anywhere in the cause chain passes through as an exceptional completion of the consumer's future. A bridge catches the known no-effect refusals of its host and returns a typed result; anything it lets escape is reported as `Indeterminate`. A native provider never completes a mutation future exceptionally, except with `IdempotencyMismatchException`.
7. **What stays a synchronous exception.** Invalid input is a programming error and throws at the call boundary, before any interceptor or provider call: a null or non-positive amount, a negative `set`, and `from.equals(to)` on every transfer entry point throw `IllegalArgumentException` (`NullPointerException` for a null required component). An over-scale amount throws `IllegalArgumentException` at the amount check of the pipeline (section 5), after the retirement and keyed-request checks: a retired handle answers `Rejected(provider_retired)` whatever else is wrong with the request. A raw provider called directly (conformance tests do this) may either throw or return a non-success for a self-transfer; it never changes a balance and never returns `Success`.

Fixed strings:

| String | Carried in | Produced by | Meaning |
|---|---|---|---|
| `interceptor_veto` | `Rejected.code` | Dispatch layer only | An interceptor refused or threw (section 6), bank mutations included |
| `provider_retired` | `Rejected.code` | Dispatch layer only | The handle is retired (section 4) |
| `shutting_down` | `Rejected.code` | Provider | Refused before any work started because the runtime or the provider is shutting down |
| `<provider id>:<code>`, lower case | `Rejected.code` | Provider | A provider business refusal |
| `idempotency` | `Unsupported.feature` | Dispatch layer, default `execute` | The request carries an `operationId` and the provider is not a `TransactionalEconomy`, or does not implement `execute` itself |
| `currency` | `Unsupported.feature` | Dispatch layer, default `execute` | A currency other than the default on a provider that is not a `MultiCurrencyEconomy`, or a `set` in a non-default currency through the default `execute` |

### Exception Types

Defined in `conduit-api`. All are unchecked (`RuntimeException`).

```java
/** Thrown by OperationResult.orThrow() when the result is a failure. */
public class OperationException extends RuntimeException {
    public OperationException(OperationResult.Failure failure) { ... }
    public OperationResult result() { ... }
}

/** Thrown when a method is called on a provider that does not declare the required Capability. */
public class CapabilityNotSupportedException extends RuntimeException {
    public CapabilityNotSupportedException(Capability capability, String providerName) { ... }
    public Capability capability() { ... }
    public String providerName() { ... }
}

/**
 * Thrown by ProviderRegistry.requireProvider() when no provider is registered for a service,
 * and carried by the failed future of a read on a retired handle.
 */
public class ProviderNotFoundException extends RuntimeException {
    public ProviderNotFoundException(Class<?> service) { ... }
    public Class<?> service() { ... }
}

/**
 * Carried by the failed CompletableFuture of a keyed mutation (a MutationRequest with an
 * operationId, the TransactionalEconomy.*Idempotent methods included) when the same
 * operationId is submitted with a kind, account, counterparty, currency id or amount that
 * does not match the committed operation. Operation ids are unique per provider.
 * This is a corruption-detection path, not an undefined-behaviour case.
 * See the idempotency contract in section 5.
 */
public class IdempotencyMismatchException extends RuntimeException {
    public IdempotencyMismatchException(UUID operationId, String message) { ... }
    public UUID operationId() { ... }
}
```

### Supporting Enums

```java
/** Used by EconomyAccountEvent to describe what happened to the account. */
public enum AccountEventType { CREATED, DELETED, RENAMED }
```

### Nullable Annotation

This project uses JetBrains annotations for `@Nullable` and `@NotNull`. Add to all modules:

```kotlin
// build.gradle.kts
dependencies {
    compileOnly("org.jetbrains:annotations:24.1.0")
}
```

Import: `import org.jetbrains.annotations.Nullable;`

---

## 5. Economy API

### Design Goals

- Async-only public surface; `CompletableFuture` throughout, with no synchronous overloads and no blocking facade
- `BigDecimal` everywhere; no `double` in the interface, records, or result types
- Immutable `Balance`, `Transaction` and `MutationRequest` records
- One canonical mutation request (`MutationRequest`) and one entry point (`Economy.execute`); every convenience method routes into it
- Multi-currency via `MultiCurrencyEconomy` extension interface
- Transfer as a first-class operation (not manual withdraw+deposit), atomic where the provider declares `ECONOMY_ATOMIC_TRANSFER`
- Post-commit, non-cancellable economy events; synchronous `EconomyTransactionInterceptor` for pre-auth
- Structural decomposition: `BankingEconomy`, `MultiCurrencyEconomy`, `TransactionalEconomy`, `LeaderboardEconomy` as extension interfaces preserving backend identity

### Currency

```java
/**
 * Represents a currency within an economy.
 * Economies that support only a single currency expose it via Economy.defaultCurrency().
 */
public interface Currency {
    String id();                    // "dollars", "gold", "tokens"; the identity of the currency
    String singularName();          // "Dollar"
    String pluralName();            // "Dollars"
    String symbol();                // "$"
    int decimalPlaces();            // 2
    boolean isDefault();

    /** Format an amount to a human-readable string. */
    String format(BigDecimal amount);
}
```

`SimpleCurrency` is a record implementation of `Currency` in the API.

**Identity and authority (normative).** A currency is identified by `id()`, never by object identity. The provider's own definition is authoritative for scale and range. The dispatch layer resolves a request's currency by id against the provider (`defaultCurrency()`, and `supportedCurrencies()` on a `MultiCurrencyEconomy`), validates the amount's scale against the provider's `Currency`, and hands the provider its own `Currency` object. A consumer-built `Currency` with the same id and a different `decimalPlaces()` cannot change validation. An id the provider does not know answers `CurrencyNotSupported` on a `MultiCurrencyEconomy` and `Unsupported("currency")` otherwise. `Currency` exposes scale, not range: an amount the provider cannot represent or hold answers `Rejected` with a provider code.

### Balance

```java
public record Balance(UUID owner, Currency currency, BigDecimal amount) {

    public boolean isNegative() { return amount.compareTo(BigDecimal.ZERO) < 0; }
}
```

### Transaction

```java
public record Transaction(
    UUID id,
    TransactionType type,
    @Nullable UUID actor,        // player who initiated; null for console, system or not stated
    UUID target,                 // account affected
    Currency currency,
    BigDecimal amount,
    BigDecimal balanceBefore,
    BigDecimal balanceAfter,
    @Nullable String reason,     // human-readable reason; null if not provided
    Map<String, String> metadata, // economy-scoped audit tags (shop_id, item_id, etc.), NOT the cut Metadata API domain
    Instant timestamp
) {
    /** Reserved metadata key that names a provider-native entry type. */
    public static final String NATIVE_TYPE_KEY = "conduit.native-type";

    // Compact constructor: defensively copy the mutable Map to preserve record immutability
    public Transaction {
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}

public enum TransactionType {
    DEPOSIT, WITHDRAWAL, TRANSFER_IN, TRANSFER_OUT,
    BANK_DEPOSIT, BANK_WITHDRAWAL, ADMIN_SET, SYSTEM
}

/**
 * Granular permissions for shared bank account membership.
 * Used by BankingEconomy to model what a member can do on an account they don't own.
 */
public enum AccountPermission {
    /** Can view the account balance. */
    BALANCE,
    /** Can deposit into the account. */
    DEPOSIT,
    /** Can withdraw from the account. */
    WITHDRAW,
    /** Can transfer funds out of the account. */
    TRANSFER,
    /** Full owner rights; implies all others. */
    OWNER,
    /** Shorthand for all permissions. Useful for granting full access without OWNER semantics. */
    ALL;

    public boolean includes(AccountPermission other) {
        return this == ALL || this == other || (this == OWNER && other != ALL);
    }
}
```

**Native entry types (normative).** A provider that shows provider-native journal entries in its history maps each of them onto an existing `TransactionType` constant and names its own entry type in the metadata key `Transaction.NATIVE_TYPE_KEY` (`"conduit.native-type"`), for example `EXCHANGE_OUT`. Mapping: the debit leg of an exchange is `WITHDRAWAL`, the credit leg is `DEPOSIT`, and import and opening entries are `SYSTEM`. The provider sets the key on every entry whose native type has no constant of its own, and may set or omit it on an entry that maps one to one. The key is reserved: only the provider writes it, on entries it returns, and the `MutationRequest` constructor refuses request metadata that contains it. The key adds to an entry's metadata and never replaces a key of the request.

### Economy Interface

The canonical `Economy` surface is async-only. `CompletableFuture` is the only return type for operations that touch persistent storage. There are no synchronous overloads on this interface.

**Amount semantics (normative; section 11 shows the validation):**

- All `BigDecimal amount` parameters on `deposit`, `withdraw`, and `transfer` are **magnitudes**. The sign is implied by the method name; the API never reverses an operation because the caller passed a negative number.
- A null amount, `amount < 0` or `amount == 0` throws `IllegalArgumentException` synchronously at the call boundary. The returned `CompletableFuture` does **not** carry these failures: they are programming errors, not runtime money outcomes.
- `set(uuid, amount)` accepts `amount >= 0`. A negative amount throws `IllegalArgumentException`. Zero is permitted (zero is a legitimate balance state, unlike a zero-magnitude transaction, which is a no-op caller bug).
- A transfer from an account to itself throws `IllegalArgumentException` on every transfer entry point; no request for it can be built.
- Amounts are never rounded. Normalisation removes trailing zeros only: on a two-decimal currency `1.000` is accepted as `1.00`. An amount whose scale without trailing zeros exceeds the `decimalPlaces()` of the provider's currency throws `IllegalArgumentException`. The provider's definition of the currency, not a consumer-built `Currency`, sets the allowed precision.
- Conduit's per-operation ceiling is `1e15`. It is a sanity bound, not a statement about any provider's range.

```java
public interface Economy extends Capable {

    String getName();                                   // stable provider id
    Currency defaultCurrency();
    default String requiredApiVersion() { return "1.0"; } // contract version the provider was built against

    // --- Account Management ---

    CompletableFuture<Boolean> hasAccount(UUID uuid);
    CompletableFuture<EconomyResult> createAccount(UUID uuid);
    CompletableFuture<EconomyResult> deleteAccount(UUID uuid);
    CompletableFuture<EconomyResult> renameAccount(UUID uuid, String newName);

    // Account relationship queries
    CompletableFuture<Set<UUID>> accountsWithOwnerOf(UUID uuid);     // accounts this uuid owns
    CompletableFuture<Set<UUID>> accountsWithMembershipTo(UUID uuid); // accounts this uuid is a member of
    CompletableFuture<Set<UUID>> accountsWithAccessTo(UUID uuid);     // any access level

    // --- Balance Queries ---

    CompletableFuture<Balance> getBalance(UUID uuid);
    default CompletableFuture<Map<UUID, Balance>> getBalances(Collection<UUID> uuids) { ... } // one getBalance per distinct UUID

    // --- Pre-flight Checks (check Capability.ECONOMY_PREFLIGHT first) ---

    @RequiresCapability(Capability.ECONOMY_PREFLIGHT)
    CompletableFuture<Boolean> canDeposit(UUID uuid, BigDecimal amount);
    @RequiresCapability(Capability.ECONOMY_PREFLIGHT)
    CompletableFuture<Boolean> canWithdraw(UUID uuid, BigDecimal amount);

    // --- Mutations ---
    // amount must be > 0 for deposit/withdraw/transfer (magnitude; sign is
    // implied by the method). Negative or zero amount throws
    // IllegalArgumentException synchronously.

    CompletableFuture<EconomyResult> deposit(UUID uuid, BigDecimal amount);
    CompletableFuture<EconomyResult> deposit(UUID uuid, BigDecimal amount, String reason);
    CompletableFuture<EconomyResult> withdraw(UUID uuid, BigDecimal amount);
    CompletableFuture<EconomyResult> withdraw(UUID uuid, BigDecimal amount, String reason);

    // set() accepts amount >= 0; negative throws IllegalArgumentException.
    CompletableFuture<EconomyResult> set(UUID uuid, BigDecimal amount);

    // --- Transfer (atomic only with Capability.ECONOMY_ATOMIC_TRANSFER) ---

    CompletableFuture<EconomyResult> transfer(UUID from, UUID to, BigDecimal amount);
    CompletableFuture<EconomyResult> transfer(UUID from, UUID to, BigDecimal amount, String reason);

    // --- Single entry point ---

    default CompletableFuture<EconomyResult> execute(MutationRequest request) { ... } // routes to the methods above

    // --- Format & Builder ---

    default String format(BigDecimal amount) {
        return defaultCurrency().format(amount);
    }

    default TransactionBuilder transaction() {
        return TransactionBuilder.forEconomy(this);
    }
}
```

**Reads (normative).** A failed read completes its future exceptionally; an unknown balance is never reported as zero. This binds `getBalance`, `getBalances`, `hasAccount`, the relationship queries, history and leaderboard reads. There is no result type for reads. Reads are not intercepted and publish nothing. A read on a retired handle fails with `ProviderNotFoundException`. The default `getBalances` reads each distinct UUID with `getBalance` and fails when any of those reads fails; a provider may override it with a batch read.

**Account lifecycle (normative).**

- `hasAccount` means the provider holds a record for the account. A tombstone (a closed account a provider keeps so that an opening balance is never granted twice) is not a record: `hasAccount` answers false for it, it is in no relationship query set, and the rules below treat it as an account with no record.
- A provider may create the record on first credit (deposit or transfer-in) if it documents that. Otherwise a credit to an account with no record is `AccountNotFound`. A debit or transfer-out from an account with no record is always `AccountNotFound`. A `set` on an account with no record is treated exactly like a first credit: a provider that creates on first credit creates the record, writing its opening entry before the set, and is never `AccountNotFound` for it.
- `getBalance` for an account with no record returns zero, never the provider's opening balance.
- `deleteAccount` succeeds only when every balance of the account is zero; otherwise it answers `Rejected` with a provider code. A provider with a non-zero opening balance keeps a tombstone so that re-creation never grants the opening balance twice.
- A provider that cannot create, delete or rename accounts declines truthfully: `Unsupported` from `createAccount`, `deleteAccount` and `renameAccount`. It never returns `Success` for a no-op. The three relationship queries have no decline: each answers a truthful set from what the provider knows, possibly empty; an exceptional completion is reserved for a failed read. `renameAccount` changes the stored name of an existing record and creates nothing.
- A lifecycle `Success` (from `createAccount`, `deleteAccount` or `renameAccount`) has one shape: `account` is the UUID, `currency` is the provider's default currency, `newBalance` is the account's balance in that currency at completion (zero when it has no balance row), `transaction` is null, `entries` is empty, `replayed` is false, and `operationId` may be null.
- The dispatch layer publishes one `EconomyAccountEvent` (`CREATED`, `DELETED`, `RENAMED`) exactly when the provider answers `Success` to `createAccount`, `deleteAccount` or `renameAccount`, and none for any other answer. `CREATED` needs a provider whose `requiredApiVersion()` is `1.1` or later: contract 1.0 let `createAccount` answer `Success` for an existing record, so a provider that declares `1.0` gets no `CREATED` event. The dispatch layer reads no account state to decide. An account that a provider creates on a first credit or a first `set` gets no account event; the transaction event of that mutation is the signal.

### MutationRequest and execute (normative)

```java
/** Immutable description of one logical money mutation. */
public record MutationRequest(
        Kind kind,
        UUID account,                 // target; source for TRANSFER
        @Nullable UUID counterparty,  // destination for TRANSFER, otherwise null
        BigDecimal amount,            // exact
        Currency currency,            // identified by Currency.id()
        @Nullable UUID operationId,   // null means not idempotent
        @Nullable UUID actor,         // initiating player; null means console, system or not stated
        @Nullable String reason,
        Map<String, String> metadata,
        CallerToken caller) {

    public enum Kind { DEPOSIT, WITHDRAW, SET, TRANSFER }

    public MutationRequest {
        // A violation throws IllegalArgumentException (NullPointerException for a null required
        // component). No request that violates these invariants can exist on any path.
        //  1. counterparty != null if and only if kind == TRANSFER
        //  2. kind == TRANSFER implies !account.equals(counterparty)
        //  3. amount > 0 for DEPOSIT, WITHDRAW, TRANSFER; amount >= 0 for SET
        //  4. metadata = Map.copyOf(metadata)
        //  5. metadata does not contain Transaction.NATIVE_TYPE_KEY
    }
}
```

1. **One canonical request.** Every money mutation is one `MutationRequest`. A self-transfer cannot be constructed. Scale and range are not checked by the constructor, because they depend on the provider's currency (pipeline step 5).
2. **Default `execute`.** The default implementation of `Economy.execute` serves providers written against the classic mutation methods (both first-party bridges). It routes a request to the classic method that can carry it and never silently drops `currency` or `operationId`:
   - default currency, no `operationId`: `deposit`, `withdraw`, `set` or `transfer` on `Economy`, with the `reason` overload where one exists (`set` has no reason parameter);
   - another currency on a `MultiCurrencyEconomy`: the currency overloads for DEPOSIT, WITHDRAW and TRANSFER; SET in a non-default currency has no classic route and answers `Unsupported` with a feature string that is not one of the fixed strings;
   - another currency on a provider that is not a `MultiCurrencyEconomy`: `Unsupported("currency")`;
   - `operationId` present: `Unsupported("idempotency")`. The default never routes to the `*Idempotent` methods.

   `actor`, `reason` and `metadata` are descriptive: they never change the route and never cause `Unsupported`. A classic route that cannot carry `reason` or `metadata` drops it. `actor` is never dropped: no classic method has an actor parameter, so the default `execute` copies `request.actor()` onto every entry of the returned `Success` whose `actor` is null before it completes its future. It supplies no id, amount or balance and never replaces an actor the provider set.
3. **One pipeline.** Every consumer entry point on a handle (the base mutation methods, the `MultiCurrencyEconomy` overloads, the `*Idempotent` methods, the builder, the `Conduit` static convenience methods and a direct `execute`) becomes one `MutationRequest` and passes through the same steps in this order:
   1. build the request (constructor invariants; synchronous `IllegalArgumentException`);
   2. retired handle: `Rejected(provider_retired)`;
   3. `operationId` present and the provider is not a `TransactionalEconomy`: `Unsupported("idempotency")`, provider not called;
   4. resolve the currency by `id()` against the provider's own definitions and replace the request's `Currency` with the provider's object;
   5. normalise and validate the amount against the provider's currency (synchronous `IllegalArgumentException`);
   6. capture caller and context, run interceptors, apply the veto rule (section 6);
   7. call `provider.execute(request)`;
   8. normalise the outcome (section 4, Outcome model);
   9. publish events for a fresh `Success` (section 6).

   Steps 2 to 5 are evaluated in the listed order and the first failing check decides the answer. No path skips a step.
4. **Synchronous invocation.** The dispatch layer calls `provider.execute(request)` synchronously on the submitting thread, after the interceptors and before the consumer-facing method returns. It never inserts an executor between the interceptor pass and the provider.
5. **Context is data.** The provider receives caller, actor, reason, metadata and operation id in the request and journals them from the request. A provider must not rely on `ScopedValue` state for them. `TransactionContext` is deprecated; in 0.4.x the dispatch layer still copies metadata bound through it into the request of the convenience methods.
6. **No administrative bypass.** Administrative origin is expressed by `actor`, the caller token and metadata. Interceptors may veto an administrative request like any other.
7. **Outside the request.** Pre-flight (`canDeposit`, `canWithdraw`) is advisory: not an authorisation and not a reservation. Bank mutations (`bankDeposit`, `bankWithdraw`) have no request; their rules are under `BankingEconomy` below.

### AbstractEconomyProvider (native provider base class)

```java
// so.alaz.conduit.api.economy.support
public abstract class AbstractEconomyProvider implements Economy {
    protected AbstractEconomyProvider(String name, Currency defaultCurrency, Set<Capability> capabilities) { ... }

    @Override public abstract CompletableFuture<EconomyResult> execute(MutationRequest request);

    // The classic mutation methods are final: each builds a request and calls execute(request).
    @Override public final CompletableFuture<EconomyResult> deposit(UUID uuid, BigDecimal amount) { ... }
    // likewise deposit(uuid, amount, reason), withdraw x2, set, transfer x2,
    // and final methods with the signatures of the three MultiCurrencyEconomy mutation overloads
}
```

- **Two provider styles, never mixed.** A native provider extends `AbstractEconomyProvider` and implements `execute` and nothing else for mutations. A bridge implements the classic mutation methods and inherits the default `execute`. No class does both, so the default `execute` (which calls the classic methods) and the base class (whose classic methods call `execute`) never recurse.
- `TransactionalEconomy.depositIdempotent`, `withdrawIdempotent` and `transferIdempotent` are default methods that build a keyed request and call `execute`. A `TransactionalEconomy` therefore implements `execute` itself; with the inherited default it answers `Unsupported("idempotency")`, which is truthful.
- The final methods with the signatures of the `MultiCurrencyEconomy` mutation overloads let a subclass that implements `MultiCurrencyEconomy` write one mutation method. `MockEconomy` in `conduit-test-fixtures` is such a subclass.

### Extension Interfaces

Banks, transaction history, multi-currency and leaderboards are extension interfaces, not methods on the core. Each extends `Economy`, guaranteeing backend identity: the same provider handles both the base account and its extensions. `registry.getProvider(BankingEconomy.class)` returns empty if the active economy doesn't support banks; there is no separate bank service that could resolve to a different backend (section 4, rule 4).

```java
/** Economy providers that support shared bank accounts. Experimental. */
@ApiStatus.Experimental
public interface BankingEconomy extends Economy {

    // --- Lifecycle ---
    CompletableFuture<EconomyResult> createBank(String name, UUID owner);
    CompletableFuture<EconomyResult> deleteBank(String name);
    CompletableFuture<List<String>> getBanks();

    // --- Balance ---
    CompletableFuture<Balance> getBankBalance(String name);
    CompletableFuture<EconomyResult> bankDeposit(String name, UUID depositor, BigDecimal amount);
    CompletableFuture<EconomyResult> bankWithdraw(String name, UUID withdrawer, BigDecimal amount);

    // --- Membership (simple) ---
    CompletableFuture<Boolean> isBankOwner(String name, UUID uuid);
    CompletableFuture<Boolean> isBankMember(String name, UUID uuid);
    CompletableFuture<Set<UUID>> getBankMembers(String name);

    // --- Granular AccountPermission membership ---

    /** Returns true if the player has the specified permission on this bank account. */
    CompletableFuture<Boolean> playerHasBankPermission(String bank, UUID uuid, AccountPermission permission);

    /**
     * Grant or revoke a specific AccountPermission for a member of a bank.
     * Granting OWNER implies all other permissions. Revoking ALL removes all non-OWNER entries.
     */
    CompletableFuture<OperationResult> setBankMemberPermission(
        String bank, UUID member, AccountPermission permission, boolean granted);

    /** Returns the effective set of permissions a player has on this bank. */
    CompletableFuture<Set<AccountPermission>> getBankMemberPermissions(String bank, UUID uuid);
}
```

**Bank mutations (normative).** `bankDeposit` and `bankWithdraw` have no `MutationRequest`, so they carry no operation id, no actor and no request metadata, and none of the request rules apply to them. They run through the same interceptor bus as every other mutation, with one context per call built from the depositor or withdrawer, the amount, the default currency, the type `BANK_DEPOSIT` or `BANK_WITHDRAWAL` and the caller; the `request` component of that context is null, so an interceptor sees no bank name, counterparty, metadata or operation id. An interceptor that returns `false` or throws vetoes the call with `Rejected(interceptor_veto)`; its exception never escapes the bank call. Retirement, the amount check against the default currency (with normalisation and the ceiling), synchronous invocation, outcome normalisation and publication without synthesis apply as on every other path. In this repository only `MockEconomy` implements `BankingEconomy`.

```java
/**
 * Economy providers that support multiple currencies on a single account.
 *
 * <h3>Default-currency semantics</h3>
 * The inherited no-currency operations from {@link Economy} are contractually
 * equivalent to invoking the currency-bearing overload below with
 * {@link Economy#defaultCurrency()}. A provider MUST implement both such that
 * this equivalence holds.
 *
 * <h3>Unsupported-currency semantics</h3>
 * If a target account does not support the requested currency
 * ({@link #accountSupportsCurrency} returns {@code false}), the operation
 * resolves to {@link EconomyResult.CurrencyNotSupported}. For {@link #transfer}
 * this applies symmetrically: if either endpoint lacks the currency, the future
 * resolves to {@code CurrencyNotSupported} and the source is not debited.
 */
public interface MultiCurrencyEconomy extends Economy {
    Set<Currency> supportedCurrencies();
    CompletableFuture<Boolean> accountSupportsCurrency(UUID uuid, Currency currency);
    CompletableFuture<Balance> getBalance(UUID uuid, Currency currency);
    CompletableFuture<EconomyResult> deposit(UUID uuid, BigDecimal amount, Currency currency);
    CompletableFuture<EconomyResult> withdraw(UUID uuid, BigDecimal amount, Currency currency);
    CompletableFuture<EconomyResult> transfer(UUID from, UUID to, BigDecimal amount, Currency currency);
}
```

On a handle, the currency overloads are convenience routes into `execute`. A transfer in any currency is atomic only on a provider that declares `ECONOMY_ATOMIC_TRANSFER` (Atomic transfer, below).

```java
/**
 * Economy providers that keep a transaction history and can execute keyed
 * (idempotent) mutations. Designed for native implementation by engines
 * (e.g. Ledger) that keep a complete journal and durable operation identity.
 */
public interface TransactionalEconomy extends Economy {

    // History queries
    CompletableFuture<List<Transaction>> getTransactionHistory(UUID uuid, int limit);
    CompletableFuture<List<Transaction>> getTransactionHistory(UUID uuid, TransactionFilter filter);

    // Unintercepted lookup of a committed operation by its id
    CompletableFuture<Optional<EconomyResult.Success>> findOperation(UUID operationId);

    // Keyed mutations in the default currency; each builds a keyed request and calls execute
    default CompletableFuture<EconomyResult> depositIdempotent(UUID uuid, BigDecimal amount, UUID operationId) { ... }
    default CompletableFuture<EconomyResult> withdrawIdempotent(UUID uuid, BigDecimal amount, UUID operationId) { ... }
    default CompletableFuture<EconomyResult> transferIdempotent(UUID from, UUID to, BigDecimal amount, UUID operationId) { ... }
}

public record TransactionFilter(
    @Nullable TransactionType type,
    @Nullable Currency currency,
    @Nullable Instant after,
    @Nullable Instant before,
    int limit
) {
    public static TransactionFilter recent(int limit) {
        return new TransactionFilter(null, null, null, null, limit);
    }
}
```

#### Idempotency contract (normative)

This is the canonical idempotency contract for the entire API. Ledger implements exactly this contract; no parallel contract is specified in this document or in Ledger's own surface.

1. **Opt-in and truthful.** Idempotency is a property of `execute` with a non-null `operationId`, offered only by a `TransactionalEconomy`. For any other provider the dispatch layer answers `Unsupported("idempotency")` without calling it. The first-party bridges do not offer it. Conduit provides no durable store.
2. **Scope.** An `operationId` is unique per provider. One id denotes one logical operation, and the same id is used only for a retry of that operation. The caller is an attribute of the stored operation, not part of the key. A provider that keeps internal namespaces stores every id that arrives through Conduit under one fixed namespace.
3. **Fingerprint.** Kind, account, counterparty, currency id and amount. Amounts are equal when `compareTo` is zero after trailing-zero normalisation. Reason, metadata, actor and caller are excluded.
4. **Conflict.** The same id with a different fingerprint has no effect and completes the future exceptionally with `IdempotencyMismatchException`, decided before any mutation, also under a race.
5. **Replay.** The same id and fingerprint after a commit returns the stored `Success` with `replayed = true`, executes nothing, appends nothing, consumes no limit and emits no event.
6. **What is stored.** Committed results only, in the same provider transaction as the balance change. A known no-effect outcome is not stored and does not consume the id: an id whose first submission was refused can commit on a later submission, and a later submission of it with a different fingerprint is not a mismatch. `ProviderError` and `Indeterminate` are never stored or replayed. Concurrent submissions of the same id execute at most once; they observe the same result when the first execution commits.
7. **Veto on a keyed resubmission.** Interceptors run on every submission, a retry included. When an interceptor vetoes a keyed request on a `TransactionalEconomy`, the dispatch layer calls `findOperation` before it answers (section 6).
8. **`findOperation`.** A read, never intercepted. It completes with a present `Success` (`replayed = true`) when the operation committed; with empty when no committed effect exists for the id at the time of the lookup (work that is still queued may commit later); and exceptionally when the lookup could not be performed or cannot be conclusive. A failed lookup is never reported as empty. On every `Success` of a keyed request and on every present result of `findOperation`, a `TransactionalEconomy` returns entries from which all five fingerprint components can be read: both entries of a transfer, the `ADMIN_SET` entry of a set, and the one entry of a deposit or withdrawal. A provider that purges entry rows keeps enough in its stored result to return them.
9. **Retention.** The stored result survives a restart. A provider does not discard an operation identity while a retry could still arrive, and never before the journal entry it belongs to. The provider documents its retention horizon; after that horizon a reused id may execute again.
10. **Recovery.** After `Indeterminate`, resubmitting the same request with the same id is always safe on a `TransactionalEconomy` and is the preferred recovery. `findOperation` is for callers that need to know without resubmitting. Conduit and its helpers never retry an indeterminate mutation. On a provider without idempotency there is no safe automatic recovery: the consumer must not resubmit blindly.
11. **Result access.** Possession of the id is the only condition for reading a stored result. A plugin that learns another plugin's id and resubmits the same fingerprint receives that receipt; no money moves.
12. **`IdempotencyStore`.** The in-memory `IdempotencyStore` in `conduit-test-fixtures` is a test helper. It does not satisfy rules 6 and 9 and is never the way a provider meets this contract. The alias in `conduit-api` (`so.alaz.conduit.api.economy.support.IdempotencyStore`) is deprecated for removal.

```java
/** Economy providers that can rank balances. */
public interface LeaderboardEconomy extends Economy {
    CompletableFuture<List<RankedBalance>> getTopBalances(int offset, int limit);   // default currency
    default CompletableFuture<List<RankedBalance>> getTopBalances(int limit) { return getTopBalances(0, limit); }

    // Serves the default currency through getTopBalances(offset, limit); for any other
    // currency the future fails unless the provider overrides it.
    default CompletableFuture<List<RankedBalance>> getTopBalances(Currency currency, int offset, int limit) { ... }
}

public record RankedBalance(int rank, UUID owner, Currency currency, BigDecimal amount) {}   // rank >= 1
```

### Atomic transfer (normative)

- `ECONOMY_ATOMIC_TRANSFER` is a declared flag on `transfer`, a method every provider implements. It means both legs of a transfer commit in one provider transaction or neither does, so no partial state is ever observable. It does not mean "never `Indeterminate`": the commit of an atomic transfer can still have an unknown outcome, and then either both legs landed or neither did.
- The promise that the source is not debited when a transfer fails holds only for providers that declare the flag. Without it a transfer may be compensated (debit, credit, undo on failure), and a failed compensation answers `Indeterminate`. A consumer that requires atomicity checks `supports(Capability.ECONOMY_ATOMIC_TRANSFER)`.

### TransactionBuilder

Fluent builder for one economy operation. Accessible via `economy.transaction()` (a default method). Returns `CompletableFuture<EconomyResult>` on `execute()`.

```java
public interface TransactionBuilder {
    // Exactly one operation per builder
    TransactionBuilder withdraw(UUID uuid, BigDecimal amount);
    TransactionBuilder deposit(UUID uuid, BigDecimal amount);
    TransactionBuilder set(UUID uuid, BigDecimal amount);
    TransactionBuilder transfer(UUID from, UUID to, BigDecimal amount);

    // Optional refinements; they compose freely
    TransactionBuilder reason(String reason);
    TransactionBuilder actor(UUID actor);
    TransactionBuilder metadata(String key, String value);
    TransactionBuilder currency(Currency currency);
    TransactionBuilder idempotencyKey(UUID operationId);

    CompletableFuture<EconomyResult> execute();

    static TransactionBuilder forEconomy(Economy economy) { return new DefaultTransactionBuilder(economy); }
}
```

`currency`, `reason`, `metadata`, `actor` and `idempotencyKey` compose freely. `execute()` builds one `MutationRequest` from the operation and every refinement, with the caller from `CallerToken.current()` and the bound economy's default currency unless `currency(...)` was given, and submits it through `Economy.execute`. On a handle that request takes the pipeline above. A combination the provider cannot serve answers `Unsupported` or `CurrencyNotSupported`, not an exception. `DefaultTransactionBuilder` is a package-private class in the API jar (`so.alaz.conduit.api.economy`).

### Economy Admin Command

Economy admin commands for server operators (permission `conduit.admin`):

```
/conduit info
/conduit economy info
/conduit economy providers
/conduit economy balance <player|uuid>
/conduit economy give <player|uuid> <amount>
/conduit economy take <player|uuid> <amount>
/conduit economy set <player|uuid> <amount>
/conduit economy pay <from> <to> <amount>
```

`info` shows the active provider and an override that matches no registered provider; `providers` lists every registered provider. The mutation commands act on the active provider's handle in its default currency, so interceptors and events apply to them as to any consumer. Player commands and economy conversion are not part of Conduit: they belong to the economy provider.

---

## 6. Event System

Conduit publishes Bukkit events for committed economy changes and for provider changes, and runs synchronous interceptors before a change.

### Economy Events

Economy events are **post-commit and non-cancellable**. By the time an event handler sees `EconomyTransactionEvent`, the provider has reported the change as committed.

**Delivery (normative).**

- Events are at-most-once observations. They are published only for a fresh `Success`: nothing is published for a replay or for any other outcome, and an operation whose first answer was `Indeterminate` and that is later confirmed by a resubmission or by `findOperation` emits no event. Events are not an audit log; the provider's journal is.
- One `EconomyTransactionEvent` is published per entry in `Success.entries`. The events are asynchronous Bukkit events (`super(true)`), scheduled on the async scheduler, not on the server thread, with no ordering guarantee between them. A `Success` with no entries publishes nothing: the dispatch layer never synthesises an entry, so a provider that returns no transaction produces no Conduit event.
- The dispatch layer may copy the request's metadata and reason onto the event's copy of an entry that has no metadata, respectively no reason, of its own. For a bank mutation, metadata bound through `TransactionContext` takes the place of the request's. It never supplies or changes an id, an amount or a balance, and `Success.entries` reaches the consumer exactly as the provider wrote it.
- Every transaction event of one operation carries the same `getOperationId()`, taken from `Success.operationId` (null when the provider has none). This is what pairs the two events of a transfer. A provider never constructs or fires an `EconomyTransactionEvent` itself, although the constructor is public.
- Publication never changes a result: each publish is wrapped, a failure is logged, and the provider's result is returned.
- The thread that completes a mutation future is provider-defined, and events are published from that completion. Consumers must not block on it and hop to a region or entity thread themselves before touching world state.

This is a deliberate constraint. Firing a cancellable Bukkit event from an async `CompletableFuture` chain is not safe: handlers assume the main thread, and the only way to satisfy that assumption is to serialise every economy operation through main, destroying the async benefit entirely. Post-commit events work correctly across async without any serialization cost.

For pre-authorisation (anti-cheat, gating logic), use `EconomyTransactionInterceptor` instead.

**Visibility limit (normative).** Conduit observes only mutations that enter through a handle. Provider-native operations that do not (exchange, import, opening balances, maintenance, reconciliation, a host plugin's own commands such as EssentialsX `/eco`) run no interceptor and emit no Conduit event. A guard plugin that freezes a player through an interceptor therefore does not stop that player's exchange on a provider that offers one.

```java
// Fired after a transaction commits, once per provider-authored entry. Asynchronous, non-cancellable.
public class EconomyTransactionEvent extends Event {
    private final Transaction transaction;      // immutable record with full context
    private final CallerToken caller;           // which plugin initiated the operation
    private final @Nullable UUID operationId;   // the provider's operation id, shared by every event of the operation

    public EconomyTransactionEvent(Transaction transaction, CallerToken caller) { ... }
    public EconomyTransactionEvent(Transaction transaction, CallerToken caller, @Nullable UUID operationId) { ... }
}

// Fired when createAccount, deleteAccount or renameAccount answers Success. Asynchronous.
public class EconomyAccountEvent extends Event {
    private final UUID uuid;
    private final AccountEventType type;        // CREATED, DELETED, RENAMED
}
```

### EconomyTransactionInterceptor

A synchronous pre-authorisation hook, not a Bukkit event. It runs before the provider is called, on the thread that submitted the economy call.

```java
/**
 * Called synchronously before an economy operation reaches the provider.
 * Return false to abort the operation; no EconomyTransactionEvent will fire.
 *
 * Threading contract: runs on the calling thread. On Folia, this is the entity's
 * region thread. On Paper, typically the main thread. Implementations must be
 * thread-safe and must not block.
 */
@FunctionalInterface
public interface EconomyTransactionInterceptor {
    boolean intercept(InterceptContext context);

    record InterceptContext(
        UUID target,                          // the account affected
        BigDecimal amount,
        TransactionType type,
        Currency currency,
        CallerToken caller,
        @Nullable MutationRequest request     // the whole request; null only for a bank mutation
    ) {}
}

// Registration
Conduit.getRegistry().registerInterceptor(interceptor, plugin, priority);
```

**Interception rules (normative).**

- Interceptors run synchronously on the submitting thread, before the provider is called, on every submission and on every path, once per affected account: one context for a deposit, withdrawal or set (type `ADMIN_SET` for a set), two for a transfer (`TRANSFER_OUT` for the source, `TRANSFER_IN` for the destination). The context carries the whole request, so policy sees counterparty, actor, metadata and operation id. Only Conduit constructs it.
- An interceptor that returns `false` or throws is a veto. The call answers `Rejected(interceptor_veto)` (subject to the next rule), the failure is logged with the plugin that registered the interceptor, and nothing propagates to the consumer.
- **Veto on a keyed resubmission.** Interceptors run on every submission, fresh or retry, because Conduit holds no operation state. When an interceptor vetoes a request that carries an `operationId` and the provider is a `TransactionalEconomy`, the dispatch layer calls `findOperation(operationId)` before it answers:
  - committed with the request's fingerprint (kind, account, counterparty, currency id and amount, read from the stored `Success` and its entries): the stored result, as a replay (`replayed = true`, no event);
  - committed with any fingerprint component different: the future completes exceptionally with `IdempotencyMismatchException`;
  - not committed: `Rejected(interceptor_veto)`;
  - the lookup failed, or a component cannot be read from the stored result: `Indeterminate` carrying the operation id, never `Rejected`.

  A veto therefore never reports "no effect" about committed money, and never confirms parameters that were not the committed ones. No Conduit state is added.
- Bank mutations run through the same bus, one context per call, with a null `request` (section 5, Bank mutations). The veto rule binds them; the keyed rule does not apply, because a bank mutation has no operation id.
- Interceptors are cooperative policy, not a security boundary.

Anti-cheat and economy-gate plugins use interceptors. Analytics plugins use events. An audit trail reads the provider's journal (`TransactionalEconomy.getTransactionHistory`). These are different concerns with different mechanisms.

### Provider Events

```java
// Fired when a provider registers. Carries the raw provider instance, not a handle;
// an economy provider is reported under the service type Economy.
public class ProviderRegisterEvent<T> extends Event {
    private final Class<T> service;
    private final T provider;
    private final ServicePriority priority;
    private final Plugin registrant;
}

// Fired when a provider unregisters. Carries the raw provider instance.
public class ProviderUnregisterEvent<T> extends Event {
    private final Class<T> service;
    private final T provider;
}

// Fired when the active economy provider changes. Service type Economy only; payloads are handles.
public class ActiveProviderChangeEvent<T> extends Event {
    private final Class<T> service;
    private final @Nullable T previousProvider;   // null when no provider was active
    private final @Nullable T newProvider;        // null when the last provider left
}
```

---

## 7. Provider System

### Registration

The current Vault hook pattern requires every bridge to:
1. Check if the plugin class exists via `Class.forName()`
2. Listen for `PluginEnableEvent` / `PluginDisableEvent`
3. Cast and store a reference

With `paper-plugin.yml` load ordering, this is unnecessary. Providers declare their dependencies in their own descriptor:

```yaml
# bridges/bridge-essentialsx/src/main/resources/paper-plugin.yml (excerpt)
dependencies:
  server:
    Conduit:
      load: BEFORE
      required: true
      join-classpath: true
    Essentials:
      load: BEFORE
      required: true
```

Then the provider registers in `onEnable()`.

**Sample** (simplified from `EssentialsXBridgePlugin`):

```java
@Override
public void onEnable() {
    try {
        Conduit.runtimeApiVersion();                     // absent on Conduit 0.3.x
    } catch (LinkageError conduitTooOld) {
        getLogger().severe("Conduit 0.4.0 or later (contract 1.1) is required.");
        getServer().getPluginManager().disablePlugin(this);
        return;
    }
    // Essentials is loaded before this plugin (paper-plugin.yml dependency)
    IEssentials essentials = (IEssentials) getServer().getPluginManager().getPlugin("Essentials");
    this.economy = new EssentialsXEconomy(new EssentialsXBackend(essentials), reads, writes);
    Conduit.getRegistry().register(economy, this, ServicePriority.Normal);   // last
}

@Override
public void onDisable() {
    if (economy != null && Conduit.isInitialized()) {                       // false once Conduit is disabled
        Conduit.getRegistry().unregister(economy);                          // first
    }
}
```

No class-sniffing and no `PluginEnableEvent` listener.

### Packaging rule (normative)

- Exactly one copy of `so.alaz.conduit.api.*` exists in the JVM: the one inside the Conduit plugin jar, which embeds the API classes unrelocated. A provider or consumer depends on a pinned, released `conduit-api` as `compileOnly` and never bundles or relocates it. In this repository `verifyNoBundledConduitApi` fails the build of a bridge or example whose jar holds an entry under `so/alaz/conduit/api/` or `so/alaz/conduit/testing/`, or whose runtime classpath holds `conduit-api` or `conduit-test-fixtures`.
- Descriptor: `dependencies.server.Conduit` with `load: BEFORE`, `required: true` and `join-classpath: true`.
- Lifecycle: register last in `onEnable`, unregister first in `onDisable`. `onDisable` unregisters only while `Conduit.isInitialized()` is true: when Conduit was disabled first, `Conduit.getRegistry()` throws `IllegalStateException`.
- No foreign types: no Taffy type, relocated or not, appears in `conduit-api` or `conduit-test-fixtures`, or in any object that crosses the Conduit boundary. Conformance tests come from `conduit-test-fixtures` at the same version as the pinned `conduit-api`; both are published to `https://repo.alaz.so/releases`.

### Enable rule (normative)

A provider compiled against contract 1.1 returns `"1.1"` from `requiredApiVersion()`. In `onEnable` it calls `Conduit.runtimeApiVersion()` first, inside a handler that treats `LinkageError` as "Conduit too old", and only then touches a 1.1 type. The registration check alone is not enough: on a 0.3.x runtime, a class that references a 1.1 type such as `MutationRequest` can fail to link before `register` is reached. `Conduit.API_VERSION` cannot replace the call, because javac inlines the constant into the provider. Providers that declare `"1.0"` or `"1.0.0"` keep registering.

The descriptor semantics and the 0.3.x linkage failure follow from Paper's documented behaviour and the JVM class loading rules; no automated test in this repository starts a server to cover them. `bridges/README.md` (section "Packaging and enable rule") shows the build setup for a third-party provider.

### Priority

ServicePriority is retained but documented more clearly:

| Priority   | Intended Use |
|------------|-------------|
| `Highest`  | Server-specific override (a custom plugin on this server) |
| `High`     | A full-featured native economy provider |
| `Normal`   | Standard economy providers, bridges included (the first-party bridges register at `Normal`) |
| `Low`      | Legacy or read-only providers |
| `Lowest`   | Last-resort fallback providers |

`economy.provider-override` in `config.yml` selects a provider by id regardless of priority (section 4).

### Provider Discovery API

```java
// In the Conduit static API
public static ProviderRegistry getRegistry() { ... }
public static boolean isInitialized() { ... }
public static String runtimeApiVersion() { ... }   // contract version of the running Conduit
public static Economy getEconomy() { return getRegistry().requireProvider(Economy.class); }
public static Optional<Economy> findEconomy() { return getRegistry().getProvider(Economy.class); }

// Deferred consumption, single-shot: delegates to ProviderRegistry.whenProviderAvailable.
public static <T> void whenProviderAvailable(Class<T> service, Consumer<T> consumer) { ... }

// Repeating subscription: delegates to ProviderRegistry.subscribeProvider.
public static <T extends Economy> void subscribeProvider(Class<T> service, Plugin plugin, Consumer<T> consumer) { ... }
```

`Conduit.deposit`, `withdraw`, `transfer` and `balance` (with `long` and `OfflinePlayer` overloads) are `@ApiStatus.Experimental` one-liners on the active provider's handle. Without a provider, a mutation answers `ProviderError` and `balance` fails with `ProviderNotFoundException`.

**Sample:**

```java
// A specific backend, by stable provider id
Optional<Economy> ledger = Conduit.getRegistry().getProvider("Ledger");

// Provider info snapshot via ProviderRegistry
ProviderInfo<Economy> info = Conduit.getRegistry().getProviderInfo(Economy.class);
info.activeProvider().ifPresent(p -> log.info("Active economy: " + p.getName()));
```

---

## 8. Platform Support

### Paper (Primary)

Paper is the target platform. Conduit uses:
- `paper-plugin.yml`, with a bootstrapper and a loader, for dependency ordering
- `net.kyori.adventure` components for command output and log messages
- Paper's async scheduler and global region scheduler, through the core-internal `SchedulerAdapter` below

### Folia Support

Conduit's descriptor declares `folia-supported: true`, and the core schedules its own work through the async and global region schedulers. Conduit 0.4.0 ran on Folia 26.3 build 28, Paper 26.3 build 262 and Paper 26.1.2 build 66, on Java 25.0.2. Of the bridges, PlayerPoints and the template declare Folia support and EssentialsX does not; the PlayerPoints bridge ran on Folia 26.3 build 28, which refuses to load EssentialsX and the EssentialsX bridge (`bridges/README.md`).

The threading rules that matter on Folia hold on Paper as well: the dispatch layer runs interceptors and calls the provider on the submitting thread (a region or entity thread on Folia), events are asynchronous, and the thread that completes a mutation future is provider-defined. A consumer hops to the right region or entity thread itself before touching world state.

### SchedulerAdapter (core-internal)

```java
// so.alaz.conduit.core.scheduler.SchedulerAdapter: @ApiStatus.Internal, in conduit-core, not in conduit-api
public interface SchedulerAdapter {
    void runAsync(Runnable task);    // asynchronous worker thread
    void runGlobal(Runnable task);   // global region scheduler (Folia) or main thread (Paper)
}
```

`conduit-core` uses it for event publication, the update check and the replies of the admin commands. It is not API: providers and consumers schedule their own work with Paper's schedulers. The first-party bridges build their own executors.

---

## 9. First-Party Bridges

These ship as optional modules within the same repository, maintained by the core team. Conduit ships **economy bridges only**; permission and chat bridges are out of scope.

### Economy Bridges

| Bridge | Host | Notes |
|--------|------|-------|
| **EssentialsX** (`bridge-essentialsx`) | EssentialsX, built against 2.21.2 | One currency with two fractional digits. Writes run on the server main thread, where EssentialsX applies its own changes, under per-account bridge locks, and each written balance is read back; reads run on an async thread |
| **PlayerPoints** (`bridge-playerpoints`) | PlayerPoints, built against 3.3.3 | One whole-number currency, up to 2147483647. Calls run on an async thread under per-account bridge locks |

Every bridge implements `so.alaz.conduit.api.economy.Economy` directly. There is no Vault consumer bridge: servers choose Conduit or Vault; running both as parallel economy abstractions is unsupported.

#### What the bridges declare and decline (normative)

| Topic | EssentialsX bridge | PlayerPoints bridge |
|---|---|---|
| Interfaces | `Economy` only | `Economy` only |
| Requests | Inherits the default `execute`: default currency, no operation id. A request with an operation id answers `Unsupported("idempotency")`, another currency `Unsupported("currency")`; neither reaches the host. A request with an actor is served, and the actor is stamped on the returned entries | Same |
| Capabilities | `ECONOMY_OFFLINE_PLAYERS`, `ECONOMY_FRACTIONAL_BALANCES`, `ECONOMY_PREFLIGHT` (the checks consult the account, `max-money` and the resulting balance). Not `ECONOMY_ATOMIC_TRANSFER` | `ECONOMY_OFFLINE_PLAYERS`. Not `ECONOMY_PREFLIGHT`, because a veto by another plugin cannot be known ahead of time. Not `ECONOMY_ATOMIC_TRANSFER` |
| Transfer | Compensated, under bridge-local locks on both accounts: the debit, then the credit, and the debit written back when the credit fails. Credit failed and debit restored: `ProviderError`. Credit possibly written, or the write-back failed: `Indeterminate`. Returns both entries | Reads both balances under bridge-local locks, then calls PlayerPoints' `pay`. `pay` answering `false` with both balances unchanged on a re-read: `ProviderError`. Anything else, a failed re-read, or `pay` throwing: `Indeterminate`. Returns the `TRANSFER_IN` entry only when the recipient's balance after `pay` is its balance before plus the amount, otherwise the `TRANSFER_OUT` entry alone |
| `set` | Returns an `ADMIN_SET` entry with the balance before and after | Reads the balance after the write and reports that value, never the requested amount |
| Host refusals | `Rejected` with `essentialsx:max_money`, `essentialsx:min_money` or `essentialsx:economy_disabled` | `Rejected` with `playerpoints:give_refused`, `playerpoints:take_refused`, `playerpoints:set_refused` or `playerpoints:out_of_range` |
| Lifecycle | `createAccount`, `deleteAccount`, `renameAccount`: `Unsupported`. `accountsWithOwnerOf` and `accountsWithAccessTo` answer the account itself when the host knows it and an empty set otherwise; `accountsWithMembershipTo` answers an empty set | Same |
| Reads | A host read that throws fails the future. A UUID EssentialsX does not know reads as zero, with `hasAccount` false | A host read that throws fails the future. PlayerPoints answers a failed database read as 0, which the bridge cannot tell from a real zero |
| Idempotency, history, banks, multi-currency, leaderboard | Not offered | Not offered |

The bridge locks order the bridge's own calls only. A change made outside the bridge (EssentialsX `/eco`, PlayerPoints commands, other plugins) takes no bridge lock; on EssentialsX, the main-thread rule orders such a change against the bridge's writes when it runs on the main thread, and a bridge change requested by a listener of the EssentialsX balance event runs after EssentialsX writes. `bridges/README.md` documents each bridge's behaviour and known limits in full.

Bridges for other economy plugins are backlog, not part of this design.

### Community Bridge Template

A `bridge-template` module ships with the repo, containing:
- `TemplateEconomy`, an in-memory economy that implements `Economy` with the classic mutation methods and inherits the default `execute`
- `TemplateBridgePlugin`, with the descriptor and the enable rule of section 7
- `TemplateEconomyConformanceTest`, which extends `AbstractEconomyConformanceTest`, a concurrency test, and a test of the unregistration step of `onDisable`

`bridges/README.md` explains how to write a bridge from it.

---

## 10. PlaceholderAPI Integration

When PlaceholderAPI is installed (an optional dependency in Conduit's descriptor), Conduit registers a one-way PAPI expansion exposing economy state.

### Conduit Provides Placeholders to PAPI

```
%conduit_balance%              player balance in the default currency, as a plain number
%conduit_balance_formatted%    player balance, formatted by the default currency
%conduit_currency_symbol%      default currency symbol
%conduit_provider%             id of the active economy provider, or "none"
```

PlaceholderAPI resolves placeholders synchronously, while Conduit balances are async. Each lookup serves the last cached value while it is fresh and, when it is stale or missing, starts one throttled async refresh, so later lookups converge on the live balance without blocking the main thread. Until a value is known, and while no provider is registered, the expansion returns `...` rather than a misleading `0`. A cached balance belongs to the provider that answered it: after the active provider changes, the previous provider's value is never rendered. The cache is a bounded LRU keyed by player UUID.

---

## 11. Security Considerations

### Economy Transaction Validation

All transaction amounts are validated at the API boundary before reaching any interceptor or provider. Validation is **synchronous**: it throws at the call site, not via the returned `CompletableFuture`, because these are caller programming errors, not runtime money outcomes (section 5, amount semantics). The currency is the provider's own definition, resolved by id (section 5, Currency).

**Sample** (simplified from `AmountValidator` in `conduit-core`):

```java
// For deposit/withdraw/transfer: amount is a strictly positive magnitude.
static BigDecimal validateMagnitude(BigDecimal amount, Currency providerCurrency) {
    if (amount == null) throw new IllegalArgumentException("Amount cannot be null");
    if (amount.compareTo(BigDecimal.ZERO) <= 0)
        throw new IllegalArgumentException("Amount must be positive (negative is not implicit reversal; zero is a no-op caller bug)");
    checkMaximum(amount);
    checkScale(amount, providerCurrency);
    return normalise(amount, providerCurrency);
}

// For set(): amount is a non-negative absolute balance (zero is a valid state).
static BigDecimal validateAbsolute(BigDecimal amount, Currency providerCurrency) {
    if (amount == null) throw new IllegalArgumentException("Amount cannot be null");
    if (amount.compareTo(BigDecimal.ZERO) < 0)
        throw new IllegalArgumentException("set() amount must be non-negative");
    checkMaximum(amount);
    checkScale(amount, providerCurrency);
    return normalise(amount, providerCurrency);
}

private static void checkMaximum(BigDecimal amount) {
    if (amount.compareTo(MAX_TRANSACTION_AMOUNT) > 0)          // 1e15
        throw new IllegalArgumentException("Amount exceeds the per-operation maximum");
}

// Trailing zeros do not count towards the scale.
private static void checkScale(BigDecimal amount, Currency currency) {
    int scale = Math.max(0, amount.stripTrailingZeros().scale());
    if (scale > currency.decimalPlaces())
        throw new IllegalArgumentException("Amount scale " + scale + " exceeds currency precision " + currency.decimalPlaces());
}

// Removes trailing zeros above the currency's scale; never rounds.
static BigDecimal normalise(BigDecimal amount, Currency currency) {
    return amount.scale() > currency.decimalPlaces()
            ? amount.setScale(currency.decimalPlaces(), RoundingMode.UNNECESSARY)
            : amount;
}
```

### Sensitive Data in Logs

Transaction amounts and balance values are not logged at INFO level.

### Plugin Trust

Providers, consumers and Conduit run in the same JVM, with no isolation between plugins. `Conduit.getRegistry()` is public, so any plugin can register providers and interceptors and obtain caller tokens. Caller tokens are cooperative attribution and interceptors are cooperative policy; neither is a security boundary (sections 4 and 6). The plugins installed on a server are trusted by that server.

### Thread Safety

Providers must be thread-safe for reads and writes. The dispatch layer calls a provider synchronously on the thread that submitted the call, which can be any thread, and does not serialise calls to a provider. A provider whose host is not thread-safe orders its own calls (the EssentialsX bridge runs its writes on the main thread).

---

## 12. Developer Experience

### Static Access API

**Sample:**

```java
// In any plugin that depends on conduit-api
Economy eco = Conduit.getEconomy();             // the active provider's handle; throws if none

// Nullable version
Optional<Economy> ecoOpt = Conduit.findEconomy();

// Keep a current handle across provider changes (repeating; see the quickstart below)
Conduit.subscribeProvider(Economy.class, this, handle -> this.economy = handle);

// One-time setup when a provider first becomes available (single-shot)
Conduit.whenProviderAvailable(Economy.class, provider -> { /* one-time hook */ });
```

### Fluent Transaction Builder

**Sample:** a consumer deposit. Player messaging is omitted; a consumer hops to the player's thread before touching the player.

```java
CallerToken token = Conduit.getRegistry().registerCaller(plugin);          // once, in onEnable
Economy economy = Conduit.getEconomy();                                     // the active backend's handle

CallerToken.runWith(token, () -> economy.transaction()
        .deposit(playerId, new BigDecimal("12.50"))
        .reason("quest reward")
        .metadata("quest", "q7")
        .execute()
        .thenAccept(result -> {
            switch (result) {
                case EconomyResult.Success s              -> granted(s.newBalance());
                case EconomyResult.InsufficientFunds f    -> fail("insufficient funds");
                case EconomyResult.AccountNotFound f      -> fail("no account");
                case EconomyResult.CurrencyNotSupported f -> fail("currency");
                case EconomyResult.Rejected r             -> fail("refused: " + r.reason());   // no effect
                case EconomyResult.Unsupported u          -> fail("not supported: " + u.feature());
                case EconomyResult.ProviderError e        -> fail("failed, nothing changed");
                case EconomyResult.Indeterminate i        -> holdAndReport(i.operationId());   // do NOT grant, do NOT retry blindly
            }
        }));
```

The handle builds `MutationRequest(DEPOSIT, playerId, null, 12.5, <provider default currency>, null, null, "quest reward", {quest=q7}, token)`, validates it, runs one interceptor context, calls the provider on this thread, and on a fresh `Success` publishes one event per entry. `economy.deposit(playerId, amount, "quest reward")` and `Conduit.deposit(...)` take the same pipeline.

### Atomic Transfer

**Sample:** a transfer on a provider that declares `ECONOMY_ATOMIC_TRANSFER`, such as Ledger.

```java
Economy ledger = Conduit.getRegistry().getProvider("Ledger").orElseThrow(); // pinned by provider id
if (!ledger.supports(Capability.ECONOMY_ATOMIC_TRANSFER)) { refuseTrade(); return; }

ledger.transaction()
        .transfer(buyer, seller, new BigDecimal("250.00"))
        .actor(buyer)
        .reason("market purchase")
        .execute()
        .thenAccept(result -> {
            if (result instanceof EconomyResult.Success s) {
                // s.account() = buyer, s.newBalance() = buyer's balance at commit
                // s.entries() = [TRANSFER_OUT for buyer, TRANSFER_IN for seller], same commit
                // s.operationId() = the provider's durable id, non-null even though the request had no key
                deliver(s.operationId());
            } else if (result instanceof EconomyResult.Indeterminate i) {
                // both legs landed or neither did; ask later, do not deliver now
                reconcileLater(i.operationId());
            } // every other case: no effect
        });
```

Interceptors see two contexts (`TRANSFER_OUT` for the buyer, `TRANSFER_IN` for the seller), each carrying the request. Listeners receive two events with the same `getOperationId()`. `transfer(buyer, buyer, ...)` cannot be built: the request constructor throws.

### Retry after Indeterminate

**Sample:**

```java
TransactionalEconomy tx = Conduit.getRegistry().requireProvider(TransactionalEconomy.class);
UUID operationId = UUID.nameUUIDFromBytes(("shop:order:" + orderId).getBytes(UTF_8)); // one id per logical action, persisted with the order

CompletableFuture<EconomyResult> first = tx.transaction()
        .withdraw(playerId, price).idempotencyKey(operationId).reason("order " + orderId).execute();

// Later, after the first answer was Indeterminate (or the consumer restarted and does not know):
tx.transaction()
        .withdraw(playerId, price).idempotencyKey(operationId).reason("order " + orderId).execute()
        .thenAccept(result -> {
            switch (result) {
                case EconomyResult.Success s when s.replayed() -> fulfil(orderId);  // the first attempt had committed; no second debit, no event
                case EconomyResult.Success s                   -> fulfil(orderId);  // it had not; this attempt committed once
                case EconomyResult.Indeterminate i             -> keepPending(orderId); // still unknown; try again later with the same id
                default                                        -> cancel(orderId);  // known no effect now, and nothing was committed earlier
            }
        });

// Alternative for a caller that must not resubmit:
tx.findOperation(operationId).whenComplete((found, error) -> {
    if (error != null)          keepPending(orderId);   // lookup failed: unknown, never "not committed"
    else if (found.isPresent()) fulfil(orderId);
    else                        decideLater(orderId);   // no committed effect at lookup time
});
```

`default -> cancel` is safe because, had the first attempt committed, the resubmission would have been a replay, and a veto on it would have been answered with the stored result, never with `Rejected`. This holds once the first attempt is no longer queued or running in the provider. While it is, the lookup on the veto path can be empty and the first attempt can still commit afterwards, so a consumer whose first future has not completed keeps the order pending instead of cancelling on a `Rejected`.

### A Bridge Declining a Request

**Sample:**

```java
Economy essentials = Conduit.getRegistry().getProvider("EssentialsX").orElseThrow();

EconomyResult result = essentials.transaction()
        .deposit(playerId, new BigDecimal("5.00"))
        .idempotencyKey(UUID.randomUUID())
        .execute()
        .join();   // tests only

// result is Unsupported("idempotency"). The EssentialsX backend was not called, no interceptor ran,
// no event fired, no balance changed. The consumer decides: proceed without a key (accepting that a
// later Indeterminate has no safe retry), or refuse the feature on this backend.
```

The same shape answers a non-default currency (`Unsupported("currency")`) and `createAccount` (`Unsupported`). A consumer can ask first: `essentials instanceof TransactionalEconomy` is false. A request with an `actor` is not declined: the bridge serves it, and the default `execute` it inherits stamps the actor on the entries the bridge returns.

### Annotation-Driven Capability Checking

```java
// Documents which capability a method requires.
// See "Capability enforcement boundary" in section 4 for when @RequiresCapability
// is the right enforcement mechanism (fine-grained enum flags) vs. when
// extension interfaces (BankingEconomy / TransactionalEconomy / MultiCurrencyEconomy /
// LeaderboardEconomy) are the right mechanism (structural capabilities).
@RequiresCapability(Capability.ECONOMY_PREFLIGHT)
CompletableFuture<Boolean> canDeposit(UUID uuid, BigDecimal amount);

@RequiresCapability(Capability.ECONOMY_PREFLIGHT)
CompletableFuture<Boolean> canWithdraw(UUID uuid, BigDecimal amount);
```

At runtime, calling such a method through a handle whose provider doesn't declare the required capability throws `CapabilityNotSupportedException` with a clear message rather than returning null or false silently.

### Javadoc Quality

Every public API method documents:
- A one-line description
- `@param` for every parameter, including what null means
- `@return` describing possible values (including null if applicable)
- `@throws` for every exception that can escape
- `@see` links to related methods
- A thread-safety note where relevant

### Plugin Developer Quickstart

**Sample:**

```java
public final class ShopPlugin extends JavaPlugin {
    private volatile Economy economy;   // written by the subscription, read by commands and listeners

    @Override public void onEnable() {
        // Runs now if a provider is registered, and again after every change of the active provider.
        Conduit.subscribeProvider(Economy.class, this, handle -> this.economy = handle);
    }

    void pay(UUID player, BigDecimal price) {
        Economy current = economy;
        if (current == null) { tellNoEconomy(player); return; }   // no provider has registered yet
        current.withdraw(player, price, "shop purchase").thenAccept(this::handle);
    }
}
```

The consumer is called on a thread that is inside a registry call, not on a thread the plugin chose, so it only stores the handle. No `onDisable` code is needed: the registry removes the subscription when the plugin is disabled. `Conduit.whenProviderAvailable` runs once and is right only for one-time setup: a handle stored from it is never replaced, and after its backend leaves it answers `Rejected(provider_retired)` for good. When the last provider leaves, the subscription is not called and the stored handle answers `Rejected(provider_retired)` until a new provider registers and the subscription delivers its handle.

---

## 13. Testing Strategy

### What the Build Runs

`./gradlew build`, locally and in CI, runs:
- the unit tests of every module (JUnit 5, AssertJ), the registry and dispatcher tests of `conduit-core` included;
- the conformance suites of `conduit-test-fixtures` against `MockEconomy`, both bridges and the template;
- an 80 percent instruction coverage gate on `conduit-core`, with the classes that need a live server excluded (the plugin entry points, the Paper scheduler and event publisher, metrics, the PlaceholderAPI expansion, commands and the update checker);
- `verifyDependencyBoundaries` (section 3), `verifyNoBundledConduitApi` (section 7) and `verifyReadmeVersion` (the README coordinates match the build version).

No test starts a Paper or Folia server. Load order, disable order and event delivery on a real server are not covered by an automated test in this repository.

### Conformance Suites (normative)

The suites live in `conduit-test-fixtures` and run against a raw provider, without a handle or the dispatch layer. Dispatch-level rules are tested in `conduit-core`; no dispatch harness is published. Provider database tests stay in the provider's repository. Passing the suites is the minimum bar for a provider, not a proof that it is correct.

| Suite | Who runs it | Hooks | What it asserts |
|---|---|---|---|
| `AbstractEconomyConformanceTest` | Every provider | `createEconomy()`; `openingBalance()` (default zero); `prepareAccount(...)` | A self-transfer changes no balance and never returns `Success`; concurrent withdrawals never overdraw; opposing concurrent transfers conserve the total supply; no `ProviderError` after an effect; entries consistent with balances, and a `set` yields an `ADMIN_SET` entry where the provider can state before and after; lifecycle (a decline is `Unsupported`, a fresh account holds `openingBalance()`, no record reads zero, delete with a balance is `Rejected`, re-creation after delete does not grant the opening balance again, each relationship query completes with a set); an exact amount is stored exactly |
| `AbstractAtomicTransferConformanceTest` | Providers that declare `ECONOMY_ATOMIC_TRANSFER` (`MockEconomy`; Ledger) | `createEconomy()`; `failNextTransferBetweenLegs()` | An injected failure between the legs leaves both balances unchanged; `Success.entries` is exactly the OUT and IN entries of one commit, with consistent before and after; the two entries share `Success.operationId` |
| `AbstractTransactionalEconomyConformanceTest` | `TransactionalEconomy` providers (`MockEconomy`; Ledger) | `createTransactionalEconomy()`; `restartProvider()` (an in-memory provider returns null and the restart cases are skipped); `failNextLookup()` | Same id on a different account is a mismatch; fingerprint; mismatch also under a race; replay (`replayed = true`, nothing appended); a refused submission is not stored and a retry re-evaluates; concurrent submissions of one id execute once; `findOperation` (present after commit, empty when nothing committed, exceptional on a failed lookup; the entries of a keyed transfer hold both sides and those of a keyed set the `ADMIN_SET` entry); the stored result survives `restartProvider()`; a non-null operation id on every `Success`, which `findOperation` finds and a keyed resubmission under it replays also when the request had none; currency, reason, metadata (asserted as containment) and actor of a request appear in the history entry |
| `AbstractMultiCurrencyEconomyConformanceTest`, `AbstractBankingEconomyConformanceTest` | Providers of those extensions | `createMultiCurrencyEconomy()`, `supportedNonDefaultCurrency()`, `unsupportedCurrency()`, `openingBalance(Currency)` (default zero); `createBankingEconomy()` | Default-currency equivalence and `CurrencyNotSupported`; bank lifecycle, balances and membership |

### Registry and Dispatcher Tests

`conduit-core` tests the registry (two backends, same-backend extension lookup, lookup by id on return, retirement, in-flight completion, change events with handles, subscriptions with their ordering and isolation, purge on plugin disable) and the dispatch layer (identical interceptor and event behaviour on every route, the order of the synchronous checks, bank interception, outcome normalisation, the veto lookup with its four answers, one event per entry and none on replay, currency resolution and amount normalisation) against `MockEconomy` and test doubles.

### MockEconomy

**Sample:**

```java
// In-memory economy for tests. Operations are async; tests join() the futures explicitly.
MockEconomy economy = MockEconomy.builder()
    .withCurrency("dollars", "$", 2)
    .withAccount(playerUUID, new BigDecimal("100.00"))
    .build();

EconomyResult result = economy.withdraw(playerUUID, new BigDecimal("50.00")).join();
assertThat(result).isInstanceOf(EconomyResult.Success.class);
assertThat(economy.getBalance(playerUUID).join().amount())
    .isEqualByComparingTo(new BigDecimal("50.00"));
```

`MockEconomy` extends `AbstractEconomyProvider`, implements `MultiCurrencyEconomy`, `TransactionalEconomy` and `BankingEconomy`, and declares `ECONOMY_ATOMIC_TRANSFER` by default.

---

## 14. Adoption Strategy & Migration

### Explicit opt-in, not a Vault replacement

Conduit does not ship Vault compatibility. There is no `net.milkbowl.vault.*` shim, no consumer bridge that wraps Vault's `ServicesManager`, and no supported configuration where Vault plugins run unchanged against Conduit. **Servers and plugin authors choose Conduit or Vault.**

**The sequence is:**

1. **Ship the API + native bridges.** `conduit-api`, `conduit-core`, and first-party bridges (EssentialsX, PlayerPoints), so there is a real provider on day one without depending on Vault.
2. **Consumer adoption.** Plugin authors add `conduit-api` as a `compileOnly` dependency and port call sites deliberately: `Conduit.subscribeProvider` or `Conduit.getEconomy()`, `BigDecimal`, `EconomyResult` pattern matching, `CallerToken`, async chains.
3. **Provider native support.** Economy backends ship Conduit bridges, or implement Conduit natively, as Ledger will. The conformance suites (`conduit-test-fixtures`) are the minimum bar for shipping a provider; passing them does not prove a provider correct.
4. **Vault stays on Vault.** Plugins that have not migrated continue to depend on Vault. There is no Conduit-side adapter for them. Migration is a one-time port, not a runtime translation layer.

### Ledger as First Native Provider

This section describes the target architecture; `ECOSYSTEM_ARCHITECTURE.md` and Ledger's own design are the reference for its state.

Ledger is the planned first native provider of this abstraction: an economy engine built on the Conduit contract rather than alongside it. It will extend `AbstractEconomyProvider`, implement `execute(MutationRequest)` as its one mutation entry, and implement `Economy`, `MultiCurrencyEconomy`, `TransactionalEconomy` and `LeaderboardEconomy` as its canonical public API, with the provider id `"Ledger"`. `BankingEconomy` is not committed. Ledger will declare `ECONOMY_ATOMIC_TRANSFER` once its transfer commits both legs in one transaction. There is no separate `LedgerService` public interface: that would recreate the dual-surface problem this project was designed to eliminate.

Ledger's distinctive properties (BigDecimal end-to-end, an append-only journal, durable operation identity) are either already expressed by the Conduit interfaces or are implementation details behind the `TransactionalEconomy` contract. Idempotency reaches Ledger through a keyed `execute`, the path every `TransactionalEconomy` uses, so Ledger needs no parallel API surface.

When Ledger is the active economy provider, a consumer calling `Conduit.getRegistry().getProvider(TransactionalEconomy.class)` will get Ledger's handle, with history, idempotency and `findOperation`. A consumer calling `getProvider(Economy.class)` gets the same backend's handle for basic balance operations. Ledger's native operations that do not enter through a handle (exchange, import, opening balances) stay outside Conduit's view (section 6, visibility limit).

### Migration Guide (switching from Vault)

For plugin authors deliberately porting from Vault to Conduit:

1. Replace `getServer().getServicesManager().getRegistration(net.milkbowl.vault.economy.Economy.class).getProvider()` with `Conduit.getEconomy()`, or keep a current handle with `Conduit.subscribeProvider(Economy.class, this, handle -> economy = handle)`.
2. Change the dependency from Vault API to `conduit-api` (`compileOnly`). Remove Vault from `plugin.yml` / `paper-plugin.yml` dependencies; add Conduit.
3. Replace `EconomyResponse.type == ResponseType.SUCCESS` with exhaustive pattern matching: `switch (result) { case Success s -> ...; case InsufficientFunds i -> ...; case AccountNotFound a -> ...; case CurrencyNotSupported c -> ...; case Rejected r -> ...; case Unsupported u -> ...; case ProviderError e -> ...; case Indeterminate i -> ...; }`. Treat `Indeterminate` as an unknown outcome, never as a failure.
4. Replace `String player` / `OfflinePlayer` with `UUID uuid` in all economy calls.
5. Replace `double amount` with `java.math.BigDecimal amount`. There is no `double` overload on the Conduit API.
6. Wrap economy operations in `CompletableFuture` chains rather than synchronous calls. In unit tests, block with `.join()` explicitly if needed.
7. Bind a `CallerToken` once in `onEnable()` (`Conduit.getRegistry().registerCaller(this)`) and surround economy calls with `CallerToken.runWith(token, () -> ...)` so events and interceptors see your plugin identity.

For server operators: install Conduit, install a native Conduit bridge for your economy backend (e.g. `bridge-essentialsx`), and migrate consumer plugins one at a time. Do not run Conduit and Vault as parallel economy layers on the same server; pick one.

### Permission / chat plugins

Conduit does not provide Permission or Chat APIs and does not shim Vault's permission or chat surfaces. Continue to depend on LuckPerms / your chat plugin directly. Vault permission/chat plugins are unaffected by Conduit because Conduit never registers Vault services.

### Bridge policy

| Target | Conduit policy |
|--------|----------------|
| Native economy backends (EssentialsX, PlayerPoints, and others) | First-party or community Conduit bridges via `bridge-template` |
| Stock Vault | **Not supported.** No consumer bridge, no shim. Use Vault if you need Vault. |
| Dead economy plugins | Not provided. If a backend still has users, write a Conduit bridge and submit it. |

---

## 15. Versioning & Stability Contract

### Contract Version and Artifact Version

Conduit carries two version numbers, and they form a pair:

- The **contract version** is `Conduit.API_VERSION` (`"1.1"`). It names the rules in this document. The registration check compares its major and minor with a provider's `requiredApiVersion()`.
- The **artifact version** is the version of the published `conduit-api` and `conduit-test-fixtures` and of the Conduit plugin. Builds pin it.

| Contract | Artifacts |
|---|---|
| 1.0 | 0.3.x |
| 1.1 | 0.4.0 and later 0.4.x |

`Conduit.API_VERSION` is a compile-time constant: javac copies it into every class that reads it, so a provider cannot learn the running contract through it. `Conduit.runtimeApiVersion()` is a method and returns the contract version of the running Conduit.

### Artifact Versions

- Before 1.0, a minor artifact version may break source and binary compatibility; 0.4.0 does. `CHANGELOG.md` lists every break, and the README carries an upgrade section for it. A patch version adds no break.
- From 1.0, the artifact follows semantic versioning: MAJOR for breaking changes, MINOR for new APIs without removals, PATCH for fixes without API changes.

### Stability Annotations (JetBrains/IntelliJ standard)

```java
@ApiStatus.AvailableSince("1.1.0")                 // the contract version that added the member
@ApiStatus.Experimental                            // may change in a minor version, no deprecation notice
@ApiStatus.Internal                                // not for use outside Conduit, even when public
@Deprecated(since = "0.4.0", forRemoval = true)    // the artifact version that deprecated it; Javadoc names the replacement
```

Public API types carry `@ApiStatus.AvailableSince`, and so does each member added after the type. `@Experimental` APIs can be iterated on quickly without breaking the stability contract; in contract 1.1 they are `BankingEconomy`, the `Conduit` convenience methods and the `EconomyResult` helpers `committedBalance()`, `ifFailure`, `ifIndeterminate` and `describe()`.

### Provider API Version (normative)

Providers declare the contract version they require:

```java
public interface Economy extends Capable {
    default String requiredApiVersion() { return "1.0"; }
}
```

The core module refuses, with `IllegalArgumentException`, a registration whose provider requires a newer contract than the running one. A provider built against 1.1 returns `"1.1"` and follows the enable rule (section 7). Providers that declare `"1.0"` or `"1.0.0"` keep registering.

---

## 16. Roadmap

This document carries no roadmap. Planned work is tracked on the Conduit board in Plane, and the cross-project order of work for Conduit, Ledger and Taffy is in `REFACTOR_PLAN.md` of the Alazso ecosystem notes. `CHANGELOG.md` records what each release shipped.

Scope reminder: Conduit is a standalone economy abstraction under `so.alaz.conduit`. It is not a Vault fork and ships no Vault compatibility layer.

---

## Appendix A: Architecture Decisions

### Spine Invariant

**The abstraction layer holds no persistent state. Ever.**

It defines interfaces, registers providers, routes calls, and fires events. It stores nothing. Any feature that needs to persist data is either a provider (registered via `ProviderRegistry`) or a separate consuming plugin, never part of core. This is the test for every proposed core feature: if it persists data, it does not belong in core.

Implications:
- No default in-core `Economy` implementation. Core ships zero storage backends for balances, transaction history, or banks.
- Core delegates to whatever `Economy` provider is registered; it has no storage of its own
- `TransactionalEconomy` history methods are implemented by storage-owning providers (e.g. Ledger); the interface is not backed by core
- Conduit holds no idempotency store, no operation table and no event outbox. The veto lookup on a keyed resubmission reads the provider (`findOperation`) and adds no state. `IdempotencyStore` is an in-memory test helper in `conduit-test-fixtures`.

### Decision: Extension Interfaces over Separate Services (economy decomposition)

Banks, transaction history, multi-currency and leaderboards are extension interfaces (`BankingEconomy extends Economy`, `TransactionalEconomy extends Economy`, `MultiCurrencyEconomy extends Economy`, `LeaderboardEconomy extends Economy`) rather than separate registry services.

**Reason:** Separate services fail silently with money. If `registry.getProvider(Economy.class)` resolves to EssentialsX and `registry.getProvider(BankService.class)` resolves to a different plugin, a player's account balance and bank balance live in different backends with no coordination. A binding contract guaranteeing account-namespace sharing would be awkward to specify and runtime-checked. Subinterfaces make backend identity structural: a `BankingEconomy` IS an `Economy`, same object, same storage, no ambiguity.

The covariant hierarchy is bounded. Four extension interfaces, all extending `Economy`, no diamond problems. A provider can implement several at once. `registry.getProvider(BankingEconomy.class)` returns the active provider's handle when that provider implements banking, and returns empty when it doesn't; the registry's same-backend rule (section 4) guarantees it.

### Decision: Ledger's Economy is Conduit's Canonical API

Ledger (the planned first native provider) implements `Economy`, `MultiCurrencyEconomy`, `TransactionalEconomy` and `LeaderboardEconomy` as its canonical public interface; `BankingEconomy` is not committed. There is no `LedgerService` public API.

**Reason:** Parallel surfaces create the dual-surface technical debt this project was designed to eliminate. Ledger's distinctive properties are either already in the Conduit contract (`BigDecimal`, post-commit events, `TransactionalEconomy` history) or are implementation details behind that contract (append-only storage, idempotency enforcement). A keyed `execute` lets Ledger expose idempotency through the standard interface rather than inventing a separate one.

### Decision: One registration per backend; resolve the active backend first, discover extensions on it

A provider is registered once, with `register(Economy, Plugin, ServicePriority)`, and the extension interfaces it offers are derived from the instance. Lookup resolves the active backend first and returns its handle only when that backend implements the requested interface; `getProviders` is the only lookup that lists other backends. This decision supersedes "most-derived registration with hierarchy-walking resolution".

The superseded mechanism is withdrawn because resolving each service type by walking the registered types lets `Economy` and an extension resolve to different backends, and because it cannot serve a provider-defined composite interface: a handle declares only Conduit's interfaces.

**Reason:** The extension-interface decision in Appendix A (above) rests on backend identity: `getProvider(BankingEconomy.class)` and `getProvider(Economy.class)` must resolve to the same backend instance when the active provider implements both. Separate registrations would silently break this and reintroduce the dual-backend money corruption the economy decomposition was designed to prevent. This is the mechanism that makes the structural decomposition safe; specifying it is not optional.

### Decision: Post-commit observation events + synchronous interceptors

Economy events (`EconomyTransactionEvent`, `EconomyAccountEvent`) are post-commit and non-cancellable. They are asynchronous Bukkit events, published at most once, one `EconomyTransactionEvent` per provider-authored entry of a fresh `Success`, from the completion of the provider's future, on a thread the provider defines. Pre-authorisation is handled by a separate synchronous `EconomyTransactionInterceptor`, not by event cancellation. Conduit observes only mutations that enter through a handle: provider-native operations run no interceptor and emit no Conduit event (section 6, visibility limit).

**Reason:** Firing a cancellable Bukkit event from an async `CompletableFuture` chain is not safe: handlers assume the main thread and the only way to satisfy that assumption is to serialise every operation through main, destroying the async benefit. The pre-vs-post split puts each concern on the correct mechanism: cancellation belongs in a synchronous interceptor that runs before the provider is called; observation belongs in a post-commit event that runs after the provider reports the change committed. Listeners never observe a "maybe happened" state: the dispatch layer publishes only the provider-authored entries of a `Success`, never reconstructs an entry, and publishes nothing for `Indeterminate`. Pre-auth never sees a partially-applied change.

### Decision: One canonical mutation request

Every money mutation is one `MutationRequest`, and `Economy.execute` is its single entry point. The convenience methods, the currency overloads, the `*Idempotent` methods, the builder and the `Conduit` static methods build a request and take the same pipeline. The dispatch layer calls the provider synchronously on the submitting thread.

**Reason:** currency, reason, actor, metadata and an operation id compose in one request instead of in methods that each carry a subset, and one pipeline gives every route the same validation, interception and events. A separate provider SPI is not adopted: `execute` gives providers one entry point without a second type hierarchy.

### Decision: Outcome model

Every result is committed (`Success`), known with no effect (`InsufficientFunds`, `AccountNotFound`, `CurrencyNotSupported`, `Rejected`, `Unsupported`, `ProviderError`) or unknown (`Indeterminate`). `ProviderError` is definite. `Rejected` carries a machine-readable code. Amounts are normalised by removing trailing zeros only.

**Reason:** a consumer must be able to tell "nothing happened" from "something may have happened", and a result never claims more than its source knows.

### Decision: Atomic transfer is a flag

`ECONOMY_ATOMIC_TRANSFER` is a fine-grained capability on `transfer`, an existing method, not an extension interface.

**Reason:** atomicity describes how a provider performs an operation every provider already has; an extension interface would add no method a consumer can call.

### Decision: Idempotency scope and the veto lookup

Idempotency is offered only by a `TransactionalEconomy`, through a keyed `execute`. An operation id is unique per provider. A mismatch stays an exceptional completion (`IdempotencyMismatchException`). Refusals are not stored. When an interceptor vetoes a keyed resubmission, the dispatch layer reads `findOperation` and compares the fingerprint before it answers.

**Reason:** caller identity is cooperative and random per registration, so it cannot scope a durable key; the provider can. The veto lookup keeps a veto from reporting "no effect" for money that committed, without adding state to Conduit.

### Decision: Account lifecycle

`hasAccount` means the provider holds a record; an account with no record reads zero; creation on first credit (and on a first `set`) is allowed when documented; deletion needs every balance at zero; a tombstone prevents a second opening balance; a provider that cannot manage accounts answers `Unsupported`.

**Reason:** consumers need one meaning of "has an account" across providers that create accounts differently, and a no-op must never report `Success`.

### Decision: Contract version pair

The contract version (`Conduit.API_VERSION`, 1.1) and the artifact version (0.4.0) are separate and form a pair; `Conduit.runtimeApiVersion()` reports the running contract.

**Reason:** the constant is inlined into providers at compile time, so a provider needs a method to learn which contract it runs against, and a linkage guard to stay safe on an older runtime.

---

## Appendix B: Naming

**Selected: Conduit** | Author: Alazso | Domain: `alaz.so` | Package: `so.alaz.conduit` | GitHub: `alazso/conduit`

The name signals connection and routing (an abstraction layer pipes calls through to providers) without being economy-specific. Available, memorable, and distinct from all existing plugins, including Vault.

All public API lives under `so.alaz.conduit`. Conduit does not register services under `net.milkbowl.vault.*` and does not use Vault's package namespace for any purpose.

---

## Appendix C: Design Lineage (non-normative)

Several economy designs in Conduit come from the `vault2` economy API of VaultUnlocked:

| Item | In Conduit |
|------|------------|
| `BigDecimal` amounts | No `double` anywhere in the public API |
| `AccountPermission` values | `DEPOSIT`, `WITHDRAW`, `BALANCE`, `TRANSFER`, `OWNER`, `ALL` |
| Account relationship queries | `accountsWithOwnerOf`, `accountsWithMembershipTo`, `accountsWithAccessTo` on `Economy` |
| `renameAccount()` | `Economy.renameAccount(UUID, String)` |
| `canDeposit()` / `canWithdraw()` | Methods on `Economy`, gated by `Capability.ECONOMY_PREFLIGHT` |
| The goal of `accountSupportsCurrency()` | `MultiCurrencyEconomy` and `EconomyResult.CurrencyNotSupported` |
| The goal of caller attribution | `CallerToken` bound with a `ScopedValue` |

---

*This document is a living design specification. Contributions welcome.*
