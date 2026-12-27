# RoyalVotes

Receives votes from vote sites itself and pays the rewards. It replaces Votifier and NuVotifier, so don't install them together.

- Votifier v1 and v2 votes, passed on to other plugins that listen for Votifier.
- Votes for offline players wait until they join.
- Rewards per vote and per site, bonuses, streaks, milestones and vote parties.
- `/vote` with links or a menu, site timers, and weekly and monthly top voters.
- Can share votes between servers with MySQL or MariaDB.

## Requirements

Paper 26.2 or newer, Java 25, and a port that vote sites can reach.

## Documentation

https://royalmcplugins.github.io/plugins/royalvotes/

Setup, rewards, vote sites, the vote port, commands and placeholders.

For developers: [events](https://royalmcplugins.github.io/plugins/royalvotes/#for-developers) and [all plugin APIs](https://royalmcplugins.github.io/developers/).

## Download

https://github.com/RoyalMCPlugins/RoyalVotes/releases

## Building

Needs JDK 25 and Maven.

```bash
mvn clean package
```

The jar is `target/RoyalVotes.jar`.

The `com.vexsoftware` classes are an independent implementation of Votifier's public API, included for compatibility.

## License

MIT, see [LICENSE](LICENSE).
