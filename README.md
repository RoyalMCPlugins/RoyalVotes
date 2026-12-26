# RoyalVotes

A vote receiver and a vote-reward plugin in one jar. RoyalVotes speaks the Votifier protocols
itself, so there is nothing else to install — and it holds votes for offline players until they
join, which a bare Votifier does not.

Requires **Paper 26.2 or newer** and Java 21+.

> **RoyalVotes replaces Votifier / NuVotifier — do not install them together.** Moving over? Copy
> the old plugin's `rsa` folder into `plugins/RoyalVotes/` and every vote site keeps working
> without touching its settings.

## What it does

- **Receives votes** over Votifier v1 (RSA) and v2 (token), and fires the standard
  `VotifierEvent`, so any plugin that listens for votes works with it.
- **Offline vote queue.** A vote for someone who is offline is stored and paid out when they next
  join — and the vote event is fired *then*, so plugins that ignore votes for offline players
  still count it.
- **Rewards** per vote, per vote site, and chance-based bonuses: console commands, messages and
  broadcasts, with PlaceholderAPI support.
- **Streaks and milestones**, each at exact counts (`7`) or repeating (`every-7`).
- **Vote parties** — a server-wide counter that rewards everyone online when it fills.
  They can count down first, wait for enough players, and pay voters who are offline.
- `/vote` with clickable links or a menu, and a timer per site that shows when it can be voted on
  again. Reminders on join, and repeated ones if you want them.
- **Weekly and monthly top voters**, with rewards that are paid by themselves.
- **Bedrock players** are found when they leave out the prefix Floodgate gives them.
- **Several servers, one set of votes**, if you want: keep them in MySQL or MariaDB instead of a file.
- Staff commands, placeholders, and events for other plugins.

## EcoBattlepass and the rest of the eco suite

libreforge ships a `register_vote` trigger and a `vote_service` filter, which is what
EcoBattlepass's `vote_server` task uses. libreforge only switches them on when a plugin *named*
"Votifier" is installed, so without one the task fails to load.

RoyalVotes switches that integration on itself at startup. You should see:

```
[RoyalVotes] Enabled libreforge's register_vote trigger — EcoBattlepass and other eco plugins can now react to votes.
```

`/royalvotes status` shows whether it worked. Nothing needs changing in your eco configs:

```yaml
# plugins/EcoBattlepass/tasks/vote_server.yml — as shipped
xp-gain-methods:
  - trigger: register_vote
```

Because queued votes are replayed on join, a player who votes from their phone before logging in
still gets battlepass progress — with plain Votifier that vote is silently lost.

## RoyalSkyblock

With [RoyalSkyblock](https://github.com/RoyalMCPlugins/RoyalSkyblock) installed there is nothing to set up, and without it
nothing changes. Vote sites only know a player's name, so votes, streaks, totals and the vote party belong to the player.
**The rewards go to the profile the player is on when they are paid.** While no profile is loaded (joining, or changing
servers) they wait, and are paid a moment later.

Vote rewards are allowed on every gamemode, Ironman included. To block them on one, add `votes` to its file in
`plugins/RoyalSkyblock/gamemodes/`:

```yaml
# ironman.yml
blocked-features:
  - trade
  - auctions
  - bazaar
  - votes
```

Rewards of votes, vote parties and leaderboards are then kept until the player switches to a profile that allows them, and
the player is told so. As for a player who is offline, a waiting vote counts towards the player's total, streak and site
timers once it is paid. The limits for offline players apply to them too: `offline.max-per-player` and
`offline.expire-days`.

If RoyalSkyblock is missing or does not start on a server that used it, rewards wait instead of going to the wrong place.
If you removed it for good, run `/royalvotes skyblock-removed confirm` and restart.

## EconGuard

[EconGuard](https://github.com/RoyalMCPlugins/EconGuard) is optional. When it and a Vault economy are installed, the
coins a player's vote rewards pay are reported to it as income: `votes/reward` for votes (bonus, streak and
milestone rewards included) and `votes/party-reward` for vote parties. The amount is what the player's Vault
balance gained while the reward commands ran, so nothing has to be configured. Items, other currencies,
commands that pay later and `party.global-commands` are not reported. With RoyalSkyblock the report names the profile
that was paid, if your EconGuard version can store it. Without EconGuard nothing changes.

## Setup

1. Drop the jar in `plugins/`, start the server once.
2. Open the listener port (`8192` by default) in your firewall or host panel.
3. On each vote site enter your server IP, the port, and either
   - the contents of `plugins/RoyalVotes/rsa/public.key` (most sites — Votifier v1), or
   - the token from `listener.tokens.default` in `config.yml` (sites offering "NuVotifier v2 / token").
4. Put your real links under `links.sites` and your rewards under `rewards`.
5. Test without a vote site: `/royalvotes fakevote <player>`. It takes the same path as a real
   vote — queue, rewards, vote event and all.
6. `/royalvotes test` sends a vote to the listener from this server. If that arrives and a vote site's
   does not, the port is not open. `/royalvotes key` and `/royalvotes token` show what to enter on a site.

If a site's test vote does not arrive, set `settings.debug: true`; every rejected connection is
logged with the reason (wrong key, wrong token, unknown service).

## Site timers, the menu and reminders

Give a site in `links.sites` the `service` name it sends with its votes, and RoyalVotes knows when each
player can vote there again:

```yaml
links:
  sites:
    - name: "Planet Minecraft"
      url: "https://www.planetminecraft.com/server/yours/vote/"
      service: "PlanetMinecraft.com"
      cooldown: 24h                       # 24h when left out
    - name: "A site that resets at midnight"
      url: "https://example.com/vote"
      service: "Example.com"
      resets-at: "00:00 America/New_York"
```

To see the name a site sends, turn on `settings.debug` and vote once. Sites without a `service` are still
listed, without a timer.

- `%status%` in `links.line` shows the timer in the chat list. A `config.yml` from an older version does not
  have it there yet.
- `links.menu.enabled: true` opens a menu for `/vote` instead of the list.
- `reminder.repeat-minutes` reminds online players again whenever a site is ready.

## Weekly and monthly top voters

`/votetop week` and `/votetop month` are counted from the first vote after installing this version. Weeks start
on Monday, and both follow `settings.timezone`. Add rewards by place, and the winners get them when the week or
month ends, or when they next join:

```yaml
leaderboards:
  week:
    rewards:
      1:
        commands:
          - "give %player% diamond_block 3"
        messages:
          - "&aYou were the top voter of the week with %votes% votes!"
    broadcast:
      - "&aTop voter of the week: %player_1% with %votes_1% votes!"
```

Players with equally many votes are ranked by who got there first. A vote counts when it is paid out, so one
that waited for its player counts in the week they join. If the server is off when a week ends, the rewards
follow at the next start.

## Bedrock players

A Bedrock player types `Steve` on a vote site, while Floodgate calls them `.Steve` on your server.
`settings.bedrock-prefix: auto` takes the prefix from Floodgate and gives the vote to `.Steve`. If Floodgate runs
only on your proxy, set the prefix yourself: `bedrock-prefix: "."`. A name that a Java player on your server has
always goes to the Java player, so a Bedrock player who shares it has to vote with the prefix.

## Securing the listener

The vote port is reachable by anyone who can reach your server, so:

- **Only expose it if you need it.** `listener.host: 0.0.0.0` (the default) listens on every
  interface, which internet vote sites need. If votes only reach you from the same machine (a proxy,
  a local test), set `listener.host: 127.0.0.1`. Otherwise let your firewall pass only this port, and
  close it again, or set `listener.enabled: false`, if you stop using vote sites.
- **Give each v2 site its own token.** Add a line per site under `listener.tokens`, keyed by the
  service name the site sends. Then a token leaked by one site cannot be used to fake votes from the
  others, and you can replace it without touching them. Keep `config.yml` and `rsa/private.key` out
  of anything you share (the key is created readable by the server's user only).
- **Slow or idle connections cannot block votes.** Each connection has `listener.connection-timeout-ms`
  (5000) in total to send its vote, one address may hold `listener.max-connections-per-ip` at once,
  and once `listener.max-connections` are busy new ones are closed instead of queued. Vote sites
  send the whole vote at once, so the defaults do not affect them. New installs start at 64
  connections and 4 per address; a `config.yml` from an older version keeps its 16 and 6, and 64 and 4
  are worth copying over, since with 16 and 6 three addresses can hold every slot.
- **Floods are limited.** One address may open `listener.max-connections-per-ip-per-minute` (60)
  connections a minute; more are closed before any work is done for them. v1 votes have to be
  decrypted before the plugin can tell a real one from junk, so `listener.max-v1-decrypts-per-second`
  (50) caps that for everyone together. Past the cap a v1 vote waits its turn, and is only lost if
  the flood lasts longer than its connection timeout; the log says so. An address is one IPv4
  address or one IPv6 /64.
- **Behind a tunnel or TCP proxy** (playit.gg, ngrok, Docker NAT) every connection comes from one
  address: set `max-connections-per-ip` and `max-connections-per-ip-per-minute` to 0.
- **If you know where your vote sites send from,** list those addresses or ranges in
  `listener.allowed-addresses` and nothing else can connect.
- **Replayed votes are ignored.** A vote with the same site, player and timestamp as one received
  within the window, `listener.replay-window-minutes` (2880, i.e. 48 hours), is dropped, so a
  captured v1 packet cannot be sent again for a second reward, and a site resending a vote does not
  pay twice. A v1 vote whose own timestamp is older than the window is refused, and what was received
  is remembered across restarts (`replay-guard.txt`), so waiting or restarting does not make an old
  packet work again. A v1 vote with no readable timestamp counts once per site and player per
  `listener.replay-no-timestamp-cooldown-minutes` (60 on new installs; a `config.yml` without the
  line keeps counting every such vote). v2 votes are bound to a one-time challenge per connection.
- **Turn off what you do not use.** If every site of yours supports v2 tokens, set
  `listener.v1-enabled: false`: anyone who has your v1 public key can send votes. With a token per
  site, `listener.require-site-token: true` also switches off the shared `default` token.

## Sharing votes between servers

By default everything is kept in `data.yml`, for one server. With `storage.type: MYSQL` (or `MARIADB`)
all servers that use the same database share the votes, streaks, queue, party counter and
leaderboards. A vote is paid once, on the server its player is on, or on the first one they join.

1. Create an empty database, and a user who may create tables in it.
2. Put RoyalVotes on every server, with the same `rewards`, `streaks`, `milestones`, `party`,
   `leaderboards` and `settings` in each `config.yml`, and fill in `storage`.
3. Point your vote sites at one server. Set `listener.enabled: false` on the others.
4. On a lobby, or anywhere rewards should not be handed out, set `storage.pay-here: false`.
5. Restart the servers. `storage` is only read at startup.
6. To keep the votes you already have, run `/royalvotes import` on each server that has a `data.yml`.
   Totals are added together, the longest best streak wins, and the file is renamed so that it
   cannot be added twice. The party counter is not taken over. With thousands of players this can
   take a minute, so do it at a quiet time.

A vote party starts on all servers at once and pays each player once; `party.min-online` counts the
players of all servers. Players on a server with `pay-here: false` get the reward when they go to
another one. The `global-commands` of a party run on every server, so leave them out of all but one
if they do something for the whole network.

If the database cannot be reached at startup, the plugin disables itself with a message. If it goes
away later, new votes are kept in `unsent-votes.yml` and stored when it is back; nothing is paid in
the meantime. The servers' clocks should be right, as they decide which day a vote belongs to.

## Your files are not overwritten

- New settings are added to `config.yml` at startup after an update, with their comments. Your own lines are not
  changed, no rewards are added, and the file from before is kept as
  `config.yml.bak-<date>`. Settings that would change how votes are handled are not added:
  `listener.replay-no-timestamp-cooldown-minutes`, `listener.max-connections-per-ip-per-minute`,
  `party.announce-message` and `party.broadcast`.
- A syntax error in `config.yml` (a tab, a bad indent) never costs you the file. `/royalvotes reload`
  reports the line and keeps running on the settings it had; at startup the plugin stops with a
  message instead of starting on empty settings. Fix the line, then reload (or restart, if the
  plugin had stopped at startup).
- `data.yml` is written through a temp file, and the file each save replaces is kept as
  `data.yml.bak`. If `data.yml` cannot be read at startup it is kept as `data.yml.broken-<time>` and
  the backup is loaded; if there is no usable backup the plugin disables itself and leaves the file
  alone. A save that fails (disk full) is retried every few seconds and at shutdown.

## Commands

| Command | Permission | |
| --- | --- | --- |
| `/vote [links]` | — | The vote menu if it is on, or the links. |
| `/votetop [all\|month\|week] [page]` | — | Most votes. |
| `/royalvotes reload` | `royalvotes.admin` | Reload config and restart the listener. |
| `/royalvotes status` | `royalvotes.admin` | Listener, libreforge hook and party state. |
| `/royalvotes fakevote <player> [service]` | `royalvotes.admin` | Send a test vote. |
| `/royalvotes stats <player>` | `royalvotes.admin` | A player's totals and queued votes. |
| `/royalvotes party <start\|set <n>>` | `royalvotes.admin` | Start a party or set the counter. |
| `/royalvotes <set\|add\|remove> <player> <what> <number>` | `royalvotes.admin` | Change `total`, `streak`, `best-streak`, `week` or `month`. Pays no rewards; to replace a lost vote, use `fakevote`. |
| `/royalvotes queue <player> [clear]` | `royalvotes.admin` | Show or drop the votes waiting for a player. |
| `/royalvotes key`, `/royalvotes token` | `royalvotes.admin` | What to enter on a vote site. Click to copy. |
| `/royalvotes import` | `royalvotes.admin` | Add this server's `data.yml` to the shared database. |
| `/royalvotes test` | `royalvotes.admin` | Send a test vote to the listener. It is not counted. |
| `/royalvotes skyblock-removed confirm` | `royalvotes.admin` | After removing RoyalSkyblock for good: pay rewards without profiles again. Counts for all Royal plugins on the server. |

All command output, including the admin commands, is under `messages:` in `config.yml`. A message
missing from your `config.yml` uses the plugin's built-in default; set one to `""` to silence it.

## Placeholders

`%royalvotes_total%` · `%royalvotes_streak%` · `%royalvotes_best_streak%` ·
`%royalvotes_voted_today%` · `%royalvotes_pending%` · `%royalvotes_party_current%` ·
`%royalvotes_party_required%` · `%royalvotes_party_remaining%` · `%royalvotes_top_name_<n>%` ·
`%royalvotes_top_votes_<n>%` · `%royalvotes_party_waiting%`

This week and this month: `%royalvotes_week%` · `%royalvotes_month%` · `%royalvotes_top_week_name_<n>%` ·
`%royalvotes_top_week_votes_<n>%` · `%royalvotes_top_month_name_<n>%` · `%royalvotes_top_month_votes_<n>%`

Sites with a `service`: `%royalvotes_can_vote%` · `%royalvotes_sites_ready%` · `%royalvotes_sites_total%` ·
`%royalvotes_next%` (time until the first site is ready, or "now") · `%royalvotes_next_<site>%`, where `<site>` is
its service name or its position in the list, from 1

## For developers

Listen for `com.vexsoftware.votifier.model.VotifierEvent` exactly as you would with Votifier. It
is fired on the main thread and only while the voter is online. The `com.vexsoftware` classes in
this jar are an independent implementation of that public surface, provided for compatibility.

RoyalVotes has events of its own in `com.mystipixel.royalvotes.api.event`, all on the main thread:

- `RoyalVoteEvent`: a vote was counted and is about to be rewarded. Has the service, total and streak. Cancel it
  to withhold the rewards, or change how often the vote reward is given:

  ```java
  @EventHandler
  public void onVote(RoyalVoteEvent event) {
      event.setRewardMultiplier(event.getRewardMultiplier() * 2);
  }
  ```
- `VoteStreakEvent`: the first vote of a player's day moved their streak.
- `VotePartyEvent`: a vote party starts.

Add `RoyalVotes` to your plugin's `softdepend` and only register the listener when it is installed.

## Building

```bash
mvn -B package
```

The jar is `target/RoyalVotes.jar`.
