<p align="center"><img src="docs/images/logo.png" alt="DyMarket logo" width="128"></p>

# DyMarket — Economy, Auctions and Estate Made Simple

**Keep every coin accounted for. Trade items in one auction house. Rent and sell your land.**

DyMarket is one light economy plugin for survival, SMP, Towny/Earth and Skyblock servers. It keeps balances in several currencies, delivers web-store credits safely, runs an auction house and lets players sell or rent their DyClaim land, with one SQLite file, no database server and one JAR for every server build.

DyMarket combines a multi-currency economy with a Vault provider, a transaction log with rollback, an idempotent credits bridge for webstores and RCON, a buy-it-now auction house with a chest GUI and a full command path, and estate sale and rent on top of DyClaim. **Version 1.0.0** is the first stable release. It adds payment requests, banknotes, relisting of unsold items, a look inside shulker boxes, an economy report and staff alerts on Discord. It supports Minecraft 1.20 to 26.4.1, and Folia support covers builds up to 26.3. DyMarket backs up its data file automatically on every start.

---

## New in 1.0.0

- **Payment requests.** `/pay request <player> <amount>` asks an online player for money; `/pay accept` pays and `/pay deny` refuses.
- **Banknotes.** `/dymarket withdraw <amount>` turns money into a paper item that a right click pays back in. Each serial number pays out once, so copies are worth nothing (off by default).
- **Unsold items back on sale.** `/ah relist` lists expired and cancelled items again at their last price; Shift + click in the collection box does it for one item.
- **A look inside.** A right click on a shulker box or bundle in the auction house shows its contents. `auction.check-containers` also looks for blacklisted items inside (off by default).
- **Economy report.** `/dyma stats` shows how much money exists and what came in, went out and moved in the last days.
- **Staff alerts on Discord.** DyDiscord 1.6.0 or newer sends large transfers to its staff channel.
- **Deals that finish or never happen.** Every purchase, rent and refund is stored in one database step. An estate deal cut off by a crash is finished or refunded after the next start.
- **Minecraft 26.4 and 26.4.1.** The same JAR runs on Minecraft 1.20 to 26.4.1.

Coming from a beta? 1.0.0 replaces 1.2.0-BETA although the number is lower, and beta servers get no in-game notice about it. Replace the JAR by hand; data from all three betas upgrades in place. See the [changelog](CHANGELOG.md).

---

## Why DyMarket?

**Several currencies, one plugin.** `money` and `credits` come ready, and more can be added in `config.yml`. Each currency has its own name, symbol, decimals, number format, starting balance, maximum balance and transfer switch. One currency is served to other plugins through Vault, so DyHomes, DyRTP and any Vault plugin charge their prices in it.

**Money that cannot go missing.** No operation can create a negative balance or go over `max-balance`; such an operation fails as a whole. Transfers between two players lock both accounts, and a purchase is stored together with the item or claim it pays for. Every change is written to an append-only transaction log that `/dyma log` shows and `/dyma rollback` reverses.

**Credits from your webstore.** Tebex, RCON scripts and web panels deliver credits with one console command that carries the store's transaction ID. The same ID is never paid twice: a repeat returns "already applied", changes nothing and exits without error, so scripts do not retry. Players send credits to each other, exchange them for money and can get a top-up bonus.

**An auction house that does not duplicate items.** `/ah` opens a chest GUI; every action also has a command. The item leaves the seller's hand before the listing is saved, a listing can only be bought once, and if a sale cannot be stored nobody is charged. Expired, cancelled and undeliverable items wait in a collection box, and unsold ones go back on sale with one command.

**Land that earns rent.** With DyClaim 1.3.1 or later, `/estate` sells or rents the connected claims you stand in. A sale transfers every claim to the buyer; rent gives the tenant timed DyClaim trust, renews automatically (on by default) and ends after a grace period when the rent is not paid.

**Safe against abuse.** Adjustable cooldowns and rate limits on payments, credit transfers and auction and estate trades, confirmations for large payments and purchases, and an alert to staff in game, in the console and on Discord for transfers at or above `security.alert.transfer-above`.

**Easy switch.** `/dyma import essentials` copies EssentialsX balances, and `/dyma import vault` copies balances from the economy currently registered in Vault. Nothing that is already non-zero in DyMarket is overwritten.

**One JAR for every server.** Bukkit, Spigot, Paper, Purpur and Folia. On Folia, items are taken and delivered on each player's own thread, and all disk work runs on one background thread, never on the main or a region thread.

**Five languages.** English, Turkish, German, Spanish and Russian, picked from the player's Minecraft language or their own choice. Turkish players also get Turkish command and sub-command words. Messages accept `&` colour codes everywhere and MiniMessage tags on Paper, Purpur and Folia; names and text typed by players are never read as tags.

Planned for later releases: Bedrock forms, bidding auctions and buy orders, MySQL and cross-server support. Until Bedrock forms arrive, Bedrock players use the command path, which covers every GUI action.

---

## Choose your server build

| Server | JAR |
| --- | --- |
| Bukkit, Spigot, Paper, Purpur, Folia | `DyMarket-1.0.0.jar` |

Java 17 bytecode; use the Java runtime your server needs. Supported: Minecraft 1.20 to 26.4.1; Folia support covers builds up to 26.3. Optional: Vault (to serve or use a Vault economy), DyClaim 1.3.1 or later (estate), PlaceholderAPI and DyDiscord 1.6.0 or later (staff alerts). The SQLite driver comes with the server; DyMarket bundles no libraries.

[Downloads](https://github.com/DyPlugin/DyMarket/releases/tag/1.0.0) · [Changelog](CHANGELOG.md)

## Commands

| Command | Purpose |
|---|---|
| `/balance [player] [currency]` | Show your balance, or another player's |
| `/pay <player> <amount> [currency] [confirm]` | Send money to a player |
| `/pay toggle` | Stop or allow payments to you (`pay.allow-toggle`) |
| `/pay request <player> <amount> [currency]` | Ask an online player for money (`pay.requests.enabled`) |
| `/pay accept [player]` | Pay the newest request, or the one of that player |
| `/pay deny [player]` | Refuse it |
| `/baltop [currency] [page]` | Top balances |
| `/credits` | Show your credits |
| `/credits send <player> <amount>` | Send credits to a player |
| `/credits exchange <amount>` | Exchange credits for money |
| `/ah` | Open the auction house |
| `/ah sell <price> [currency] [amount]` | List the item in your main hand |
| `/ah list [page]` | Browse the active listings |
| `/ah search <text>` | Search the listings |
| `/ah info <id>` | Show one listing |
| `/ah buy <id> [confirm]` | Buy a listing |
| `/ah mine` | Your listings; cancel from here |
| `/ah cancel <id>` | Cancel one of your listings |
| `/ah collect` | Open your collection box |
| `/ah relist` | Put your expired and cancelled items back on sale (`auction.relist.enabled`) |
| `/ah prices` | Recent sale prices of the item in your hand |
| `/estate sell <price> [currency] [here]` | Put the connected claims you stand in up for sale |
| `/estate rent <price> <days> [currency] [here]` | Offer them for rent, priced per period of `<days>` |
| `/estate unlist [id]` | Take your listing down |
| `/estate list [page]` | Browse estate listings |
| `/estate info [id]` | Show a listing, or the one you stand in |
| `/estate buy [id] [confirm]` | Buy a sale listing |
| `/estate lease [id] [confirm]` | Rent a rent listing |
| `/estate autorenew [id]` | Turn automatic renewal of your lease on or off |
| `/estate leave [id] [confirm]` | End your lease now, without a refund |
| `/estate evict [id]` | End your tenant's lease when the paid period ends |
| `/estate mine` | Your listings and leases |
| `/dymarket help [page]` | Show the commands you may use, a page at a time |
| `/dymarket history [page]` | Your own transactions |
| `/dymarket withdraw <amount> [currency]` | Turn money into a banknote (`notes.enabled`) |
| `/dymarket language <auto/en/tr/de/es/ru>` | Save your language; from the console, set the server language |
| `/dymarket admin [page]` | The staff help; `/dyma` is its shortcut |
| `/dyma give <player> <amount> [currency] [txid]` | Add to a balance; with a `txid`, at most once |
| `/dyma take <player> <amount> [currency]` | Take from a balance |
| `/dyma set <player> <amount> [currency]` | Set a balance |
| `/dyma reset <player> [currency]` | Put a balance back to the starting amount (every currency when none is named) |
| `/dyma log <player> [page]` | Show a player's transactions |
| `/dyma rollback <id> [force]` | Reverse a transaction |
| `/dyma merge <from> <to>` | Merge two accounts |
| `/dyma stats [days] [currency]` | The economy report: money in accounts and banknotes, and what came in, went out and moved (`economy-report.enabled`) |
| `/dyma import <essentials/vault>` | Copy balances from EssentialsX or the current Vault economy |
| `/dyma ah remove <id>` | Remove any auction listing |
| `/dyma ah price <id> <price>` | Change the price of any auction listing |
| `/dyma ah purge <player>` | Remove every auction listing of a player |
| `/dyma estate unlist <id>` | Take down any estate listing |
| `/dyma language <auto/en/tr/de/es/ru>` | Set the language for everyone |
| `/dyma reload` | Validate and reload settings and messages |
| `/economy <give/take/set/reset/log/rollback/merge/import/stats> ...` | The same money commands without the rest of the admin menu, for staff with `dymarket.admin.economy`; `/eco` is its shortcut |

`/bal` and `/money` also open `/balance`, `/balancetop` is `/baltop`, `/credit` is `/credits`, `/auction` and `/auctionhouse` are `/ah`, `/realestate` is `/estate`, and `/market` and `/dym` are the same as `/dymarket`. `/dymarket` alone shows the help, and `/dyma <command>` is the same as `/dymarket admin <command>`. Admin commands typed straight after `/dymarket` (such as `/dymarket give`, used by webstores) keep working. Amounts accept `1k` and `2.5m`, and the currency's number format, such as `1,250.50` under `en-US` or `1.250,50` under `tr-TR`.

- `/pay` asks for `confirm` at or above `pay.confirm-above` (`/pay accept` does not ask again), and `/ah buy` asks for it when `auction.confirm-purchase` is on. `/estate buy`, `/estate lease` and `/estate leave` always ask first. Each prints the exact command to repeat with `confirm`; in the GUIs a confirmation window does the same.
- In the auction house, **Search** asks you to type the search in chat (`cancel` stops it); `/ah search` without text does the same.
- `/estate sell` and `/estate rent` take `here` to list only the chunk you stand in. Without an `id`, `/estate unlist`, `info`, `buy` and `lease` use the listing you stand in; `autorenew`, `leave` and `evict` use the lease you stand in, or your only lease.
- `/dyma rollback` takes the transaction number shown by `/dyma log`. It refuses when the reversal would make a balance negative; `force` stops at zero instead. The withdrawal of a banknote cannot be undone, because the note still pays out.
- `/ah relist` stops at your listing limit; what is left stays in the collection box. A click on an item in the box takes it, Shift + click puts it back on sale.
- A banknote is paid in with a right click in the main hand. On a chest, door or button, sneak and right-click. Notes stay valid when `notes.enabled` is switched off again.

## Permissions

| Permission | Default | Purpose |
|---|---|---|
| `dymarket.player` | true | Every player permission below that defaults to true |
| `dymarket.balance` | true | `/balance` |
| `dymarket.balance.others` | op | Other players' balances |
| `dymarket.pay` | true | `/pay` |
| `dymarket.pay.toggle` | true | `/pay toggle` |
| `dymarket.pay.request` | true | `/pay request`; accepting and refusing need `dymarket.pay` |
| `dymarket.notes` | true | `/dymarket withdraw`; paying a banknote in needs no permission |
| `dymarket.history` | true | `/dymarket history` |
| `dymarket.baltop` | true | `/baltop` |
| `dymarket.baltop.hidden` | false | Leave this player out of `/baltop` |
| `dymarket.credits` | true | `/credits` |
| `dymarket.credits.send` | true | `/credits send` |
| `dymarket.credits.exchange` | true | `/credits exchange` |
| `dymarket.ah` | true | Browse and buy in the auction house, manage your listings |
| `dymarket.ah.sell` | true | `/ah sell` and `/ah relist` |
| `dymarket.estate` | true | Browse, buy and rent estate |
| `dymarket.estate.sell` | true | `/estate sell` |
| `dymarket.estate.rent` | true | `/estate rent` |
| `dymarket.admin` | op | `/dyma`, `/dyma reload` and `/dyma language` (the language for everyone) |
| `dymarket.admin.economy` | op | `give`, `take`, `set`, `reset`, `log`, `rollback`, `merge`, `import`, `stats` |
| `dymarket.admin.ah` | op | Cancel, remove or reprice any listing (also with Shift-clicks in `/ah`), purge a player's listings |
| `dymarket.admin.estate` | op | Take down any estate listing |
| `dymarket.admin.alerts` | op | Suspicious-transfer alerts and update notices |
| `dymarket.ah.limit.<n>` | not set | Active auction listings; the highest wins over `auction.max-listings` |
| `dymarket.ah.limit.unlimited` | op | No auction listing limit |
| `dymarket.estate.limit.<n>` | not set | Active estate listings; the highest wins. Without one there is no estate limit |
| `dymarket.estate.limit.unlimited` | op | No estate listing limit |
| `dymarket.ah.tax.<percent>` | not set | Auction tax; the lowest wins over `auction.tax-percent` |
| `dymarket.bypass.ratelimit` | op | Skip the rate limits on `/pay`, `/credits send` and auction purchases |
| `dymarket.bypass.cooldown` | op | Skip every wait set under `cooldowns` |
| `dymarket.bypass.tax` | false | No auction or estate tax on what this player lists |
| `dymarket.bypass.fee` | false | No auction listing fee |

`baltop.exclude-permission` names the permission that hides players from `/baltop` (`dymarket.baltop.hidden` by default).

## Placeholders

With PlaceholderAPI:

| Placeholder | Shows |
|---|---|
| `%dymarket_balance%` | Balance in the Vault currency, as a plain number |
| `%dymarket_balance_formatted%` | The same, formatted with the currency symbol |
| `%dymarket_balance_<currency>%` | Balance in any currency, as a plain number |
| `%dymarket_balance_<currency>_formatted%` | The same, formatted |
| `%dymarket_credits%` | Credits, formatted |
| `%dymarket_baltop_<n>_name%` | Name at rank `<n>` of the Vault currency's top list |
| `%dymarket_baltop_<n>_amount%` | Formatted balance at that rank |
| `%dymarket_baltop_<currency>_<n>_name%` | Name at rank `<n>` of another currency's top list |
| `%dymarket_baltop_<currency>_<n>_amount%` | Formatted balance at that rank |
| `%dymarket_ah_listings%` | Active auction listings |
| `%dymarket_ah_mine%` | The player's active auction listings |
| `%dymarket_estate_listings%` | Estate listings open for sale or rent |

Placeholders are answered from memory: balances of players whose account is loaded, and the top list as of its last refresh (`baltop.refresh-seconds`). The market counts are `0` while their module is off.

## Configuration highlights

Every feature has its own switch in `config.yml`. Missing settings are added on start and reload; an invalid value rejects the reload and keeps the running settings.

**Currencies.** Each entry under `currencies` is one currency. `vault: true` marks the one currency served through Vault (exactly one may have it). `provider: internal` keeps the balances in DyMarket; `provider: vault` uses another plugin's Vault economy for that currency instead, and DyMarket then does not register its own.

```yaml
currencies:
  money:
    enabled: true
    name: Money
    plural: Money
    symbol: "$"
    symbol-after: false
    decimals: 2
    format-locale: en-US   # tr-TR gives 1.250,50
    starting-balance: 100.0
    max-balance: 1000000000.0
    transferable: true
    vault: true
    provider: internal
```

**Credits bridge.** Let your webstore or panel run this console command when a purchase completes. It works over RCON and with Tebex, LeaderOS and any store that runs a command with placeholders:

```text
dymarket give {player} {amount} credits {transaction_id}
```

The transaction ID makes the delivery idempotent: if the store sends the same purchase again, DyMarket answers that it was already applied and changes nothing. `credits.topup-bonus-percent` adds extra credits to each delivery with an ID, and `credits.announce-topups` announces them. `credits.exchange.rate` sets how much money one credit buys (1000 by default), `credits.exchange.min` the smallest exchange.

**Cooldowns.** Seconds a player waits between two uses of an action, each set on its own; 0 means no wait and decimals work. A running wait is kept when the player leaves and rejoins, and `dymarket.bypass.cooldown` skips them all.

```yaml
cooldowns:
  pay: 3
  credits-send: 5
  credits-exchange: 3
  ah-sell: 3
  ah-buy: 1
  estate-list: 10
  estate-buy: 5
```

**Payments and security.** `pay.min-amount`, and `pay.confirm-above` asks for a confirmation at or above an amount (0 never asks). `pay.allow-toggle` lets players use `/pay toggle`, `pay.requests.enabled` lets them ask for money and `pay.requests.expire-seconds` (120) ends an open request, `history.enabled` turns `/dymarket history` on and `baltop.show-total` adds the server total and your place to `/baltop`. `security.rate-limit.pay-per-minute` (10, shared by `/pay` and `/credits send`) and `security.rate-limit.ah-buy-per-minute` (20); 0 turns a limit off. Payments, Vault payments, auction sales and estate sales and rent at or above `security.alert.transfer-above` are shown in the console and to online players with `security.alert.notify-permission`. `security.alert.discord` also sends them to the staff channel of DyDiscord 1.6.0 or newer; with an older DyDiscord they stay in game and in the console.

**Banknotes.** `notes.enabled` (off) lets players turn money into paper items with `/dymarket withdraw`, from `notes.min-amount` (1.0) up. The money leaves the account and is stored under a random serial number; the item carries only that number. The first right click on a serial pays it out, whoever holds it. Crafting with a note is blocked. A note that never reached the player, for example because the server stopped, is paid back on the next join. A note destroyed in lava or lost in another way is gone, like any item.

**Economy report.** `economy-report.enabled` turns `/dyma stats` on. It reads the transaction log on the background thread, for 7 days unless a number up to 365 is given.

**Auction.** `auction.duration-hours` (48), `auction.tax-percent` (5.0; tax leaves the economy), `auction.min-price` and `auction.max-price`, `auction.max-listings` (7; 0 means no limit; `dymarket.ah.limit.<n>` overrides it), `auction.currency` and `auction.allowed-currencies`, `auction.confirm-purchase`, `auction.broadcast-sales`, an item `auction.blacklist`, `auction.check-containers` (off; looks for blacklisted items inside shulker boxes, containers and bundles), `auction.block-items-with-lore-containing`, `auction.relist.enabled`, `auction.gui.rows`, `auction.gui.sort` (`newest`, `price-asc` or `price-desc`) `auction.gui.categories` (the category button) and `auction.gui.preview-containers` (a right click shows the contents). `auction.listing-fee.flat` and `auction.listing-fee.percent` (both 0) set a fee that is taken when an item is listed; it leaves the economy and `dymarket.bypass.fee` skips it. `auction.price-history.enabled` and `auction.price-history.days` (30) control `/ah prices`. The tax is fixed when the item is listed, from `auction.tax-percent` or the seller's lowest `dymarket.ah.tax.<n>`, so a later change does not touch running listings. The collection box keeps items with a reason: `EXPIRED`, `CANCELLED`, `REMOVED` (by staff), `FULL_INVENTORY` (the buyer's inventory was full) or `PURCHASE` (the buyer left before delivery). An item that this server version cannot read stays stored: it cannot be bought and is never deleted.

**Estate.** Needs DyClaim 1.3.1 or later; with an older DyClaim or none, the estate module turns itself off with one console line and the rest of DyMarket keeps working. A listing covers the connected group of your claims around the chunk you stand in, up to `estate.max-chunks-per-listing` (64) chunks. There is no estate listing limit unless a player has `dymarket.estate.limit.<n>`. The estate tax comes from `estate.tax-percent` (only `dymarket.bypass.tax` changes it) and is fixed when the claims are listed.

```yaml
estate:
  enabled: true
  currency: money
  allowed-currencies: [money, credits]
  max-chunks-per-listing: 64
  tax-percent: 5.0
  sale:
    enabled: true
    min-price: 1.0
    max-price: 1000000000.0
  rent:
    enabled: true
    min-days: 1
    max-days: 90
    rights: [build, containers, doors, trapdoors, redstone, entities, teleport]
    grace-hours: 24
    refund-on-owner-cancel-percent: 100
    check-interval-minutes: 10
  listing-expires-days: 30   # 0 = never
```

Renting a listing closes it to other players for as long as the lease runs. A new lease starts with automatic renewal on; `/estate autorenew` turns it off and on. When a lease is due and renewal is on, the next period is charged; if that fails, or renewal is off, the lease enters a grace period of `grace-hours`, after which the trust is removed and the lease ends. Both sides are told, now or on their next join. When the owner takes a rented listing down, or a claim in it is removed or transferred in DyClaim, the lease ends and the owner pays the tenant `refund-on-owner-cancel-percent` of the unused time; an owner who cannot pay that refund cannot unlist, and a staff removal pays what the owner has. DyClaim's own market can stay on next to DyMarket; they are independent, and DyMarket is the richer option.

## For developers

`dev.dymarket.api.DyMarketAPI` reads and changes balances in major units (`BigDecimal`). `getBalance(UUID, currency)` returns the balance. `deposit`, `withdraw` and `transfer` run on DyMarket's IO thread and return a `CompletableFuture<TransactionResult>`; `depositSync`, `withdrawSync` and `transferSync` (also named `trySyncDeposit`, `trySyncWithdraw` and `trySyncTransfer`) answer on the calling thread. Each change takes a note for the transaction log. `getCurrencies()`, `getAuctionListings()`, `getEstateListings()` and `getLeases(UUID)` return snapshots from memory, safe on any thread.

Events: `BalanceChangeEvent` (cancellable, fired before a change on the thread that asked for it), `AuctionListEvent`, `AuctionPurchaseEvent` and `AuctionCancelEvent` (cancellable), `AuctionExpireEvent` (after the fact, on the IO thread), `EstateListEvent`, `EstateSaleEvent` and `EstateLeaseStartEvent` (cancellable) and `EstateLeaseEndEvent` (after the fact, with the reason). Add `softdepend: [DyMarket]` and check `DyMarketAPI.isAvailable()` first. Other plugins can also use DyMarket through the Vault economy API.

A synchronous call or a Vault call for an offline player whose account is not in memory waits for the IO thread to load it, at most 10 seconds. This is rare, because online players and recently used accounts (up to 10,000) stay in memory.

## Data and upgrades

Everything is stored in one SQLite file, `plugins/DyMarket/data.db` (`storage.file`), with these tables: `accounts`, `transactions`, `auction_listings`, `collect_box`, `estate_listings`, `estate_leases`, `estate_deals` (purchases and leases in progress), `notes` (banknotes), `players` (names and language choices), `notices` (messages waiting for offline players) and `meta` (the schema version). On every start, before the file is opened, DyMarket copies it to `plugins/DyMarket/backups/data-<date>.db` and keeps the last seven copies. Balances are kept in memory and written in the background every `storage.flush-interval-ticks`; purchases, rent, banknotes and web store deliveries are written at once, and everything still waiting is written when the server stops. Disk work never runs on the main or a region thread. If the server has no SQLite driver, or the file cannot be opened, DyMarket says so in one console line and turns itself off.

The current file is schema 3. 1.0.0 adds the last price of items in the collection box, banknotes, estate deals in progress and one index for the economy report. Files from 1.0.0-BETA and 1.1.0-BETA (schema 1) and from 1.2.0-BETA (schema 2) are upgraded in place on start, and a copy from before the upgrade is kept as `backups/data-schema-<n>.db`. A file written by a newer DyMarket is refused and stays unchanged.

Missing settings and message keys are added on start and reload without touching your edits. DyMarket checks Modrinth every six hours for a newer stable release and tells players with `dymarket.admin.alerts`; `updates.check: false` turns this off. Anonymous [bStats](https://bstats.org/plugin/bukkit/DyMarket/35262) statistics can be turned off with `metrics.enabled: false`.

## Build

```text
gradle clean build
```

Gradle 9.1 with Java 21 or 25. The JAR is `build/libs/DyMarket-1.0.0.jar`. The 216 tests use JUnit and Mockito and are not part of the JAR. The estate module compiles against `libs/DyClaim-1.3.1.jar`, built from the DyClaim project.

## License

DyMarket Source-Available License 1.0, the same terms as DyClaim, DyRTP, DyHomes and DyDiscord: free to use and modify on any server, no paid distribution, and distributed versions must share their source. It is a custom source-available license, not an OSI-approved open-source license. See [LICENSE](LICENSE).

## Get started

1. Put `DyMarket-1.0.0.jar` in `plugins/` (with Vault, and DyClaim 1.3.1 or later for estate) and start the server.
2. Coming from EssentialsX or another Vault economy? Run `/dyma import essentials` or `/dyma import vault` once.
3. Point your webstore's delivery command at `dymarket give {player} {amount} credits {transaction_id}`.
4. Adjust `config.yml` (currencies, auction tax, estate rent) and run `/dyma reload`.

## Source and support

[Documentation](https://github.com/DyPlugin/DyMarket#readme) · [Report an issue](https://github.com/DyPlugin/DyMarket/issues) · [License](https://github.com/DyPlugin/DyMarket/blob/main/LICENSE)

**By Claww / DyPlugin.**
