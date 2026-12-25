## 2026.52.1 - 2026-12-25

### Before you update
- Back up `plugins/RoyalVotes/` first.
- New settings are now added to your `config.yml` at startup, with their comments. Your own lines are not changed, and the old file is kept as `config.yml.bak-<date>`. Rewards are never added.
- Four settings are not added when they are missing, because they would change how your server works: `listener.replay-no-timestamp-cooldown-minutes`, `listener.max-connections-per-ip-per-minute`, `party.announce-message` and `party.broadcast`. Copy them from the default file if you want them.
- If your `config.yml` has no `listener.max-connections-per-ip` line, it is added with 4. Without the line the limit was 6. Behind a tunnel or proxy, set it to 0.
- Your vote sites need a `service` name under `links.sites` before they have a timer. To show the timer in the `/vote` list, add `%status%` to `links.line` by hand.
- If Floodgate is on the same server, votes for Bedrock names without the prefix now find their player (`settings.bedrock-prefix: auto`). Leave the setting blank to turn this off.
- Going back to 2026.52.0 keeps totals, streaks and waiting votes in `data.yml`, but loses site timers, weekly and monthly counts and rewards that still wait for a player. Votes kept in MySQL are not in that file.

### Features
- A timer per vote site, with `cooldown` (24 hours if left out) or `resets-at` for sites that open at a fixed time.
- A menu for `/vote` (`links.menu.enabled`). Off by default. `/vote links` still shows the list.
- Repeated reminders for online players who can vote (`reminder.repeat-minutes`). Off by default.
- Weekly and monthly top voters: `/votetop week` and `/votetop month`. Counting starts with the first vote after the update.
- Rewards and a broadcast for the top places under `leaderboards`. Empty by default. Winners who are offline get their reward when they next join.
- Vote party options, all off by default: a countdown (`party.countdown-seconds`), a minimum number of players (`party.min-online`) and rewards for voters who are offline (`party.reward-offline-voters`), who get it when they next join, within `offline.expire-days`.
- Several servers can share votes, streaks, the party and the leaderboards through MySQL (`storage.type: MYSQL`). The default is still `FILE`. Changing it needs a restart.
- To share votes, put 2026.52.1 on every server with the same settings, and set `listener.enabled: false` on all but one. `/royalvotes import` adds a server's `data.yml` to the database, but not its party counter. `storage.pay-here: false` holds rewards back on a lobby.
- `global-commands` of a shared vote party run on every server. Keep them on one server if they do something for the whole network.
- Staff commands: `/royalvotes set`, `add`, `remove`, `queue`, `key`, `token` and `test`. They need `royalvotes.admin`.
- Placeholders for the week, the month and the site timers, and events for other plugins.

### Fixes
- A reward command that fails no longer stops the rewards after it.
- Players who are still joining when a vote party starts get its reward once they are ready.

### Not tested
- A real Floodgate server. The names were tested with the prefix set by hand.
- MariaDB. Sharing was tested on MySQL 8.4.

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

