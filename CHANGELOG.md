## 2026.52.0 - 2026-12-24

### Before you update
- Back up `plugins/RoyalVotes/` first.
- An existing `config.yml` is not changed. New installs use `listener.max-connections: 64` and `listener.max-connections-per-ip: 4`, which are worth copying over.
- One address can now open 60 connections a minute, also with an existing `config.yml`. Behind a tunnel or proxy, set `listener.max-connections-per-ip` and `listener.max-connections-per-ip-per-minute` to 0.
- v1 votes with a timestamp further off than `replay-window-minutes` are refused.
- New installs count a v1 vote without a timestamp once per player and site every 60 minutes. An existing `config.yml` keeps counting every such vote until you add `listener.replay-no-timestamp-cooldown-minutes: 60`.
- A YAML error in `config.yml`, or an unreadable `data.yml` without a usable backup, now stops the plugin at startup.

### Features
- An allow list for the addresses your vote sites send from (`listener.allowed-addresses`). Empty by default.
- `listener.require-site-token` accepts v2 votes only from sites with their own token. Off by default.
- Coins paid by vote rewards are reported to EconGuard when it is installed.

### Fixes
- A YAML error in `config.yml` never wipes the file, and an unreadable `data.yml` is never replaced with an empty one.
- Votes and rewards are saved right after each payout, so a crash is far less likely to affect them.
- The vote listener holds up better against connection floods and replayed votes.
- The join reminder works, and votes that arrive during the join delay are kept.

## 2026.50.0 - 2026-12-10

### Fixes
- save the emptied vote queue before paying it out (#15) (`65bff51`)
- make vote placeholders safe to resolve off the main thread (`a14115f`)
- save data.yml on a short timer and build the YAML off the main thread (`ad0a7bb`)

### Other
- Harden the vote listener (#14) (`c3ef944`)

## 2026.41.2 - 2026-10-11

### Fixes
- keep libreforge's register_vote trigger counting after a reload (`47643d1`)

## 2026.41.1 - 2026-10-11

### Fixes
- let RoyalVotes survive a PlugManX reload (`b5bc4c0`)

## 2026.41.0 - 2026-10-10

### Fixes
- use the ISO week-year for release versions (`422d91b`)

### Refactors
- read all player-facing text from config (`5f577af`)

### Documentation
- add AGENTS.md with the suite's development standards (`ba56f9e`)
- add MIT license (`a93cd13`)

### Other
- Save votes right after a payout (`b10d4d0`)

## 2026.39.0 — 2026-09-23

### ✨ Features
- report anonymous usage to bStats (`2e35aeb`)
- receive votes and pay vote rewards without a separate Votifier (`3828b5d`)

### 🐛 Fixes
- keep vote rejection messages ascii (`e2112d5`)

### 🔧 Other
- paper-api 26.2.build.121-stable -> 26.2.build.123-stable (`0e4c278`)

