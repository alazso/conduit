# Conduit bridges

A bridge registers an existing economy plugin as a Conduit provider. Each bridge is its own plugin jar and needs both Conduit and the plugin it bridges on the server.

| Module | Bridges | Currency |
| --- | --- | --- |
| `bridge-essentialsx` | EssentialsX (built against 2.21.2) | One currency, two fractional digits |
| `bridge-playerpoints` | PlayerPoints (built against 3.3.3) | One whole-number currency |
| `bridge-template` | Nothing. An in-memory starting point for your own bridge | One currency, two fractional digits |

## Folia

No bridge has been run on a Folia server. The `folia-supported` flag in each `paper-plugin.yml` states what the descriptor declares, not a tested result.

| Module | `folia-supported` | Why |
| --- | --- | --- |
| `bridge-essentialsx` | `false` | EssentialsX 2.21.2 does not declare Folia support, and the bridge requires it |
| `bridge-playerpoints` | `true` | PlayerPoints 3.3.3 declares Folia support. Untested |
| `bridge-template` | `true` | No host plugin. Untested |

The Conduit plugin itself (`conduit-core`) declares `folia-supported: true` and is also untested on Folia.

## What the bridges report

Both bridges answer with a result when the host refuses or fails a change, and the balance stays as it was. A balance read that the host fails with an exception fails the returned future.

### EssentialsX

- **Limits.** A deposit, a `set` or a transfer credit above `max-money` answers `ProviderError` with the limit in the message. A withdrawal or a transfer debit larger than the balance answers `InsufficientFunds`: the bridge never takes a balance below zero, whatever `min-money` is set to. Any other refusal by EssentialsX answers `ProviderError`. A transfer whose credit would go above `max-money` is refused before anything is written.
- **Pre-flight.** `canDeposit` answers `false` for an unknown account and for an amount that would take the balance above `max-money`. It also answers `false` when the deposit would leave the balance below zero, because EssentialsX refuses a negative balance below `min-money` or without the `essentials.eco.loan` permission. This is the cautious answer: EssentialsX would accept such a deposit for a player who holds that permission and stays above `min-money`.
- **Disabled economy.** With `disable-eco: true` in the EssentialsX config the bridge does not register at startup. If the setting is turned on later by an EssentialsX reload, a deposit or a `set` answers `ProviderError`, and every balance reads as zero.
- **Accounts.** EssentialsX creates an account when a player first joins. `createAccount` succeeds only for an account that already exists. `deleteAccount` and `renameAccount` answer `ProviderError` for an existing account and `AccountNotFound` for an unknown one. A balance read for an unknown account is zero.
- **Self-transfer.** A transfer from an account to itself throws `IllegalArgumentException`.

Known limits:

- The currency always reports two fractional digits, whatever the EssentialsX currency format is set to.
- A transfer is a debit followed by a credit. If the credit fails the bridge writes the old balance back, so a transfer is compensated, not atomic.

### PlayerPoints

- **Vetoes.** Any plugin can cancel a PlayerPoints change. A cancelled or failed change answers `ProviderError`.
- **Pre-flight.** Not declared, because a veto cannot be known ahead of time. `canDeposit` and `canWithdraw` through Conduit throw `CapabilityNotSupportedException`.
- **Accounts.** Every UUID has an account with PlayerPoints, so `hasAccount` is always `true` and `createAccount` always succeeds without changing anything. `deleteAccount` and `renameAccount` answer `ProviderError` and leave the points untouched.
- **Amounts.** Whole numbers up to 2147483647. A larger amount answers `ProviderError`.
- **Self-transfer.** A transfer from an account to itself throws `IllegalArgumentException`.

Known limits:

- PlayerPoints 3.3.3 logs a failed database read and answers 0 points instead of failing. The bridge cannot tell that from a real zero, so it reports a zero balance, and a withdrawal then answers `InsufficientFunds`.

## Writing your own

Start from `bridge-template` and run `AbstractEconomyConformanceTest` from `conduit-test-fixtures` against it until it passes. The suite calls the provider from several threads and includes a self-transfer case.
