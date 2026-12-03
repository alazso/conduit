# Changelog

All notable changes to Conduit are listed in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow [Semantic Versioning](https://semver.org/spec/v2.0.0.html). Releases before 0.3.5 are listed on the [releases page](https://github.com/alazso/Conduit/releases).

## [Unreleased]

## [0.3.5] - 2026-12-03

### Added

- A release now carries the two bridge plugin jars, `conduit-bridge-essentialsx-<version>.jar` and `conduit-bridge-playerpoints-<version>.jar`, next to `conduit-<version>.jar`. A bridge jar does not bundle the Conduit API classes.
- `so.alaz.conduit:conduit-test-fixtures` is published to `https://repo.alaz.so/releases` together with `so.alaz.conduit:conduit-api`, so a bridge can depend on the conformance suites from Maven.
- `AbstractEconomyConformanceTest` has a self-transfer case: `transfer(account, account, ...)`, with and without a reason, must throw `IllegalArgumentException` or resolve to a non-success result, and must leave the balance unchanged.
- `AbstractEconomyConformanceTest` has two concurrency cases that call the provider from 8 threads at once: concurrent withdrawals must never overdraw an account, and concurrent opposite transfers must conserve the total supply.
- `AbstractEconomyConformanceTest` has a model case that runs 3000 seeded deposit, withdraw, transfer, `set` and self-transfer operations over six accounts and compares every balance with a reference model after each step.
- `AbstractMultiCurrencyEconomyConformanceTest` has a self-transfer case for the per-currency `transfer`.
- `AbstractTransactionalEconomyConformanceTest` has a self-transfer case for `transferIdempotent`, which must be refused on the first call and on a replay with the same operation id.
- `EssentialsEconomyBackend` (EssentialsX bridge) has `maxBalance()`, and the bridge has `EssentialsMaxMoneyException` and `EssentialsMinMoneyException` as subclasses of `EssentialsBackendException`.
- `README.md` has an "Installing" section that lists the plugin jars of a release and what each one needs.
- `bridges/README.md` documents what each bridge reports, its known limits and its `folia-supported` value.

### Changed

- The default `config.yml` has `metrics.enabled: true` (it was `false`). A server with an existing `config.yml` keeps its setting. Set `metrics.enabled: false` to turn the anonymous FastStats metrics off.
- The `Economy`, `MultiCurrencyEconomy` and `TransactionalEconomy` Javadoc states the transfer contract for providers: `from` and `to` must be different accounts, and a self-transfer throws `IllegalArgumentException` or resolves to a non-success result without changing a balance.
- A provider that passes the base conformance suite must now refuse a self-transfer and be safe for concurrent callers. A bridge that extends `AbstractEconomyConformanceTest` and fails either requirement fails its build after the upgrade to `conduit-test-fixtures` 0.3.5.
- `/conduit economy pay <from> <to> <amount>` answers "Cannot pay an account to itself." when both names resolve to the same account, and does not call the provider.
- `MockEconomy` in `conduit-test-fixtures` is safe for concurrent callers and throws `IllegalArgumentException` for a self-transfer in every `transfer` overload and in `transferIdempotent`.
- `TemplateEconomy` in `bridges/bridge-template` is safe for concurrent callers and throws `IllegalArgumentException` for a self-transfer. The example providers `InMemoryEconomy` and `InMemoryPointsEconomy` throw the same exception for a self-transfer.
- EssentialsX and PlayerPoints bridges: `EssentialsXEconomy` and `PlayerPointsEconomy` throw `IllegalArgumentException` for a self-transfer, also when a caller uses the provider without Conduit.
- EssentialsX bridge: `paper-plugin.yml` declares `folia-supported: false`.
- EssentialsX bridge: the bridge does not register and disables itself at startup when the EssentialsX config has `disable-eco: true`. If the setting is turned on later by an EssentialsX reload, a deposit or a `set` answers `ProviderError` and the balance stays as it was.
- EssentialsX bridge: a write that EssentialsX refuses or fails resolves to a result and no longer fails the returned future. A deposit, a `set` or a transfer credit above `max-money` answers `ProviderError` with the limit in the message. A withdrawal or a transfer debit that EssentialsX refuses for its minimum balance answers `InsufficientFunds`.
- EssentialsX bridge: a transfer whose credit would take the recipient above `max-money` is refused before any balance is written.
- EssentialsX bridge: `canDeposit` answers `false` for an unknown account, for an amount that would take the balance above `max-money`, and when the resulting balance would still be below zero. It answered `true` for every call before.
- EssentialsX bridge: `createAccount` succeeds only for an account that already exists and answers `ProviderError` for an unknown UUID. `deleteAccount` and `renameAccount` answer `ProviderError` for an existing account and `AccountNotFound` for an unknown one. All three reported success before without changing anything.
- EssentialsX bridge: `EssentialsEconomyBackend` replaces `ensureAccount` and `removeAccount` with `createAccount`, `deleteAccount` and `renameAccount`, each returning `boolean`. `EssentialsBackendException` is no longer `final`.
- PlayerPoints bridge: the provider no longer declares `ECONOMY_PREFLIGHT`, because any plugin can cancel a PlayerPoints change. `canDeposit` and `canWithdraw` through Conduit throw `CapabilityNotSupportedException`.
- PlayerPoints bridge: `deleteAccount` and `renameAccount` answer `ProviderError` and leave the points untouched. `deleteAccount` reset the balance to zero before, and both reported success.
- PlayerPoints bridge: an exception thrown by PlayerPoints during a deposit, a withdrawal or a `set` resolves to `ProviderError` and no longer fails the returned future.
- PlayerPoints bridge: `PlayerPointsBackend` replaces `ensureAccount` and `removeAccount` with `createAccount`, `deleteAccount` and `renameAccount`, each returning `boolean`.

### Fixed

- Conduit publishes the `EconomyAccountEvent` of type `CREATED` only when `createAccount` succeeds for an account that did not exist before the call. A `createAccount` call for an existing account no longer publishes the event. Conduit calls the provider's `hasAccount` before `createAccount` to decide this, and a failed `hasAccount` future fails the `createAccount` call.
- A transfer through Conduit from an account to itself throws `IllegalArgumentException`. It no longer reaches the provider, the interceptors or the transaction events, so it cannot change a balance or be recorded as a transfer. This covers `transfer` with and without a reason, the per-currency `transfer` and `transferIdempotent`.
- The `conduit-api` dependency line in `README.md` names the current version (it named `0.2.3`). `./gradlew check` now runs `verifyReadmeVersion`, which fails when a `so.alaz.conduit` coordinate in `README.md` differs from the version in `gradle.properties`.

[Unreleased]: https://github.com/alazso/Conduit/compare/v0.3.5...HEAD
[0.3.5]: https://github.com/alazso/Conduit/compare/v0.3.4...v0.3.5
