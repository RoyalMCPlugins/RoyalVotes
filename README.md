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
- `/vote` with clickable links, `/votetop`, a join reminder, and placeholders.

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

## EconGuard

[EconGuard](https://github.com/RoyalMCPlugins/EconGuard) is optional. When it and a Vault economy are installed, the
coins a player's vote rewards pay are reported to it as income: `votes/reward` for votes (bonus, streak and
milestone rewards included) and `votes/party-reward` for vote parties. The amount is what the player's Vault
balance gained while the reward commands ran, so nothing has to be configured. Items, other currencies,
commands that pay later and `party.global-commands` are not reported. Without EconGuard nothing changes.

## Setup

1. Drop the jar in `plugins/`, start the server once.
2. Open the listener port (`8192` by default) in your firewall or host panel.
3. On each vote site enter your server IP, the port, and either
   - the contents of `plugins/RoyalVotes/rsa/public.key` (most sites — Votifier v1), or
   - the token from `listener.tokens.default` in `config.yml` (sites offering "NuVotifier v2 / token").
4. Put your real links under `links.sites` and your rewards under `rewards`.
5. Test without a vote site: `/royalvotes fakevote <player>`. It takes the same path as a real
   vote — queue, rewards, vote event and all.

If a site's test vote does not arrive, set `settings.debug: true`; every rejected connection is
logged with the reason (wrong key, wrong token, unknown service).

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

## Your files are not overwritten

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
| `/vote` | — | Vote links. |
| `/votetop [page]` | — | Most votes. |
| `/royalvotes reload` | `royalvotes.admin` | Reload config and restart the listener. |
| `/royalvotes status` | `royalvotes.admin` | Listener, libreforge hook and party state. |
| `/royalvotes fakevote <player> [service]` | `royalvotes.admin` | Send a test vote. |
| `/royalvotes stats <player>` | `royalvotes.admin` | A player's totals and queued votes. |
| `/royalvotes party <start\|set <n>>` | `royalvotes.admin` | Start a party or set the counter. |

All command output, including the admin commands, is under `messages:` in `config.yml`. A message
missing from your `config.yml` uses the plugin's built-in default; set one to `""` to silence it.

## Placeholders

`%royalvotes_total%` · `%royalvotes_streak%` · `%royalvotes_best_streak%` ·
`%royalvotes_voted_today%` · `%royalvotes_pending%` · `%royalvotes_party_current%` ·
`%royalvotes_party_required%` · `%royalvotes_party_remaining%` · `%royalvotes_top_name_<n>%` ·
`%royalvotes_top_votes_<n>%`

## For developers

Listen for `com.vexsoftware.votifier.model.VotifierEvent` exactly as you would with Votifier. It
is fired on the main thread and only while the voter is online. The `com.vexsoftware` classes in
this jar are an independent implementation of that public surface, provided for compatibility.

## Building

```bash
mvn -B package
```

The jar is `target/RoyalVotes.jar`.
