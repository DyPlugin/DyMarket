# DyMarket 1.0.0

DyMarket 1.0.0 is the first stable release. It replaces 1.2.0-BETA. Data from 1.0.0-BETA, 1.1.0-BETA and 1.2.0-BETA upgrades in place. The release adds six features, supports Minecraft 1.20 to 26.4.1, and stores every purchase, rent and refund in one database step.

## Added

- **Payment requests.** `/pay request <player> <amount> [currency]` asks an online player for money. The player answers with `/pay accept` or `/pay deny`. Nothing is paid without the accept. A request runs out after 120 seconds. Settings: `pay.requests.enabled` (default `true`) and `pay.requests.expire-seconds` (default `120`). Permission: `dymarket.pay.request`.
- **Banknotes.** `/dymarket withdraw <amount> [currency]` turns money into a paper item. A right click pays it back in. Each note has a serial number that pays out once, so a copied note is worth nothing. Settings: `notes.enabled` (default `false`) and `notes.min-amount` (default `1.0`). Permission: `dymarket.notes`.
- **Put unsold items back on sale.** `/ah relist` lists every expired or cancelled item from your collection box again at its last price. Shift + click in the box does the same for one item. The listing fee and the listing limit apply again. Items that were in the box before this update have no stored price and can only be collected. Setting: `auction.relist.enabled` (default `true`).
- **Look inside containers.** A right click on a shulker box or bundle in the auction house shows what is inside. Setting: `auction.gui.preview-containers` (default `true`).
- **Blacklist inside containers.** `auction.check-containers` (default `false`) also refuses a shulker box, container or bundle with a blacklisted item inside.
- **Economy report.** `/dyma stats [days] [currency]` shows how much money exists, how much is in banknotes, and what came in, went out and moved between players. The default is 7 days, the most is 365. Setting: `economy-report.enabled` (default `true`). Permission: `dymarket.admin.economy`.
- **Staff alerts on Discord.** With DyDiscord 1.6.0 or newer, large transfers are also sent to its staff channel. Setting: `security.alert.discord` (default `true`). With an older DyDiscord the alerts stay in game and in the console, and one log line names the version that is needed.

## Changed

- **Minecraft 26.4 and 26.4.1.** The supported range is Minecraft 1.20 to 26.4.1. Folia support covers builds up to 26.3. The update check reads the version format of new Paper builds.
- **One database step per deal.** An auction sale, a listing fee, an estate purchase, a rent payment, a refund and an account merge are written together with the item or claim they pay for.
- **Estate deals survive a stop.** A purchase or lease that was cut off by a stop or crash is finished or refunded about a minute after the next start.
- **The auction house saves the player's inventory at once** when an item leaves the hand or is handed over.
- **Faster saving.** A save looks only at accounts that changed. It used to go through every account in memory.
- **More items in the right category.** Tipped arrows are under Potions. Spears, wind charges, and wolf and nautilus armor are under Combat. Saddles and harnesses are under Tools.
- **Update check.** A stable release counts as newer than every beta. A stable server is never offered a beta.
- The command in the `/pay toggle` message is yellow. Gold is kept for money.

## Fixed

- **Items that the server cannot read.** An item from a newer Minecraft version could be bought, or lost when it was handed over. It now stays stored, it cannot be bought, and its owner is told.
- **An item twice after a crash.** The player's file could still hold an item that was already on sale.
- **Half-finished deals.** A stop during an estate purchase or lease could leave the buyer charged with only some of the claims.
- **Unlisting during a purchase.** An owner could take an estate listing down while somebody was buying it.
- **Payments at shutdown.** A payment made after the last save was lost. DyMarket now refuses payments once the last save has started.
- **Rollbacks.** A crash at the wrong moment let staff undo one transaction twice. Undoing an auction sale created new money. The money now comes from the seller.
- **Web store deliveries.** A delivery could be reported as done before it was on disk. The order and its bonus are now stored first and together.
- **Refunds.** A refund could fail because of `max-balance` or another plugin that cancelled the change. Refunds now pass both checks, and one that cannot be stored is tried again.
- **Account merge.** A merge that failed halfway could move the money without the listings.
- **Messages for offline players** were deleted before they were shown.
- **Rate limits** started again when a player left and rejoined.
- **One damaged row** in the data file turned the whole auction house or estate module off. The row is now skipped and named in the log.
- **Backups after a crash** missed the newest changes.

## Upgrading

- **1.0.0 replaces 1.2.0-BETA although the number is lower.** The betas counted up to 1.2.0-BETA, and the stable versions start at 1.0.0.
- **Beta servers get no in-game notice.** The update check in 1.1.0-BETA and 1.2.0-BETA compares the numbers first. Stop the server and replace the old JAR with `DyMarket-1.0.0.jar` by hand. Keep only one DyMarket JAR in `plugins/`.
- Data from 1.0.0-BETA, 1.1.0-BETA and 1.2.0-BETA moves to schema 3 on the first start. No existing row is changed. A copy from before the upgrade stays in `plugins/DyMarket/backups/` as `data-schema-1.db` or `data-schema-2.db`.
- A beta cannot open the upgraded file. To go back, restore that copy as `data.db`.
- New settings are added to `config.yml` on start, and your values stay. Banknotes and the container check are off. Set the other new switches to `false` to keep the 1.2.0-BETA behaviour.
- Message texts you never edited are replaced with the new ones. Texts you edited are kept. New texts are added in all five languages.

Full changelog: https://dynastyplugins.com/dymarket/versions/1.0.0
