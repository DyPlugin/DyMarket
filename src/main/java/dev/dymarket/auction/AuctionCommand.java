package dev.dymarket.auction;

import dev.dymarket.DyMarket;
import dev.dymarket.auction.gui.AuctionGui;
import dev.dymarket.command.Commands;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyFormat;
import dev.dymarket.storage.ItemCodec;
import dev.dymarket.util.CommandWords;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;

/**
 * /ah: opens the auction window; sell, list, mine, collect, cancel, buy, search and info give every window action
 * as a command too (English or Turkish words). Runs on the sender's own thread; storage and payments go through
 * {@link AuctionService} and DyMarket-IO.
 */
public final class AuctionCommand implements CommandExecutor, TabCompleter {
    private static final int PAGE_SIZE = 10;
    private static final List<String> SUBCOMMANDS = List.of("sell", "list", "mine", "collect", "cancel", "buy", "search", "info", "prices", "relist");

    private final DyMarket plugin;
    private final AuctionModule module;
    /** The listing and price a player was last asked to confirm in chat, so a later price change is caught. */
    private final Map<java.util.UUID, Map.Entry<String, Long>> asked = new java.util.concurrent.ConcurrentHashMap<>();

    public AuctionCommand(DyMarket plugin, AuctionModule module) {
        this.plugin = plugin;
        this.module = module;
    }

    private AuctionService service() {
        return module.service();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("dymarket.ah")) {
            plugin.messages().send(sender, "general.no-permission");
            return true;
        }
        if (args.length == 0) {
            if (sender instanceof Player player) AuctionGui.open(module, player, 0, module.defaultSort(), null);
            else plugin.messages().send(sender, "auction.usage");
            return true;
        }
        String sub = CommandWords.canonical(args[0]);
        switch (sub) {
            case "sell" -> sell(sender, label, args);
            case "list" -> list(sender, service().active(), args.length >= 2 ? Commands.page(args[1], 1) : 1, null);
            case "mine" -> mine(sender);
            case "collect" -> collect(sender);
            case "cancel" -> cancel(sender, args);
            case "buy" -> buy(sender, label, args);
            case "search" -> search(sender, args);
            case "info" -> info(sender, args);
            case "prices" -> prices(sender, args);
            case "relist" -> relist(sender);
            case "help" -> plugin.messages().send(sender, "auction.usage");
            default -> Commands.problem(plugin, sender, "general.unknown-subcommand", Commands.values("{word}", args[0]), "auction.usage");
        }
        return true;
    }

    // ---- sell ---------------------------------------------------------------------------------------------------

    private void sell(CommandSender sender, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "general.player-only");
            return;
        }
        if (!player.hasPermission("dymarket.ah.sell")) {
            plugin.messages().send(sender, "general.no-permission");
            return;
        }
        if (args.length < 2) {
            plugin.messages().send(sender, "auction.sell-usage");
            return;
        }
        AuctionService.Settings settings = service().settings();
        Currency currency = plugin.currencies().get(settings.defaultCurrency());
        int next = 2;
        if (args.length > next && !args[next].matches("\\d+")) {
            currency = plugin.currencies().get(args[next].toLowerCase(Locale.ROOT));
            if (currency == null) {
                Commands.problem(plugin, sender, "general.unknown-currency", Commands.values("{currency}", args[next],
                        "{currencies}", String.join(", ", settings.allowedCurrencies())), "auction.sell-usage");
                return;
            }
            next++;
        }
        if (currency == null) {
            plugin.messages().send(sender, "general.unknown-currency", Commands.values("{currency}", settings.defaultCurrency(),
                    "{currencies}", String.join(", ", settings.allowedCurrencies())));
            return;
        }
        OptionalLong price = CurrencyFormat.parse(currency, args[1]);
        if (price.isEmpty() || price.getAsLong() <= 0) {
            Commands.problem(plugin, sender, "general.invalid-amount", Map.of("{amount}", args[1]), "auction.sell-usage");
            return;
        }
        if (Commands.waiting(plugin, player, "ah-sell")) return;
        PlayerInventory inventory = player.getInventory();
        ItemStack hand = inventory.getItemInMainHand();
        boolean empty = hand == null || hand.getType() == Material.AIR || hand.getAmount() <= 0;
        int amount = empty ? 0 : hand.getAmount();
        if (args.length > next) {
            try {
                amount = Integer.parseInt(args[next]);
            } catch (NumberFormatException notNumber) {
                Commands.problem(plugin, sender, "general.invalid-amount", Map.of("{amount}", args[next]), "auction.sell-usage");
                return;
            }
        }
        ItemStack snapshot = empty ? null : hand.clone();
        int count = amount;
        int limit = module.limit(player);
        int tax = module.taxBasisPoints(player);
        ItemStack preview = null;
        if (snapshot != null) {
            preview = snapshot.clone();
            preview.setAmount(Math.max(1, Math.min(count, snapshot.getAmount())));
        }
        long fee = module.fee(player, currency, price.getAsLong());
        if (fee > 0 && !empty) {
            long balance = plugin.economy().cachedBalance(player.getUniqueId(), currency);
            if (balance >= 0 && balance < fee) {
                Map<String, String> values = Commands.money(currency, fee);
                values.put("{fee}", CurrencyFormat.format(currency, fee));
                values.put("{balance}", CurrencyFormat.format(currency, balance));
                plugin.messages().send(sender, "auction.fee-too-high", values);
                return;
            }
        }
        AuctionService.SellRequest request = new AuctionService.SellRequest(player.getUniqueId(), player.getName(), currency.id(),
                price.getAsLong(), count, empty ? 0 : hand.getAmount(), empty ? null : hand.getType().name(),
                empty ? List.of() : AuctionModule.lore(hand), limit, tax, preview, () -> take(player, snapshot, count), fee,
                empty ? List.of() : module.checkedContents(hand));
        Currency used = currency;
        service().list(request, outcome -> {
            Map<String, String> values = module.saleValues(used, limit, snapshot);
            if (outcome.result() == AuctionService.Result.INVALID_AMOUNT && snapshot != null)
                values.put("{max}", String.valueOf(snapshot.getAmount()));
            if (outcome.result() == AuctionService.Result.OK) {
                Map<String, String> listed = service().values(outcome.listing(), used);
                listed.put("{tax}", formatPercent(tax));
                listed.put("{fee}", CurrencyFormat.format(used, fee));
                Commands.used(plugin, player, "ah-sell");
                Commands.reply(plugin, sender, "auction.listed", listed);
                if (fee > 0) Commands.reply(plugin, sender, "auction.fee-paid", listed);
            } else if (outcome.result() == AuctionService.Result.FEE_FAILED) {
                Map<String, String> failed = Commands.money(used, fee);
                failed.put("{fee}", CurrencyFormat.format(used, fee));
                long balance = outcome.payment() == null ? 0 : outcome.payment().balance();
                failed.put("{balance}", CurrencyFormat.format(used, balance));
                Commands.reply(plugin, sender, "auction.fee-too-high", failed);
            } else if (outcome.result() == AuctionService.Result.STORAGE_ERROR) {
                Commands.reply(plugin, sender, "auction.list-failed");
            } else {
                module.failure(sender, outcome, values);
            }
        });
    }

    /** On the seller's thread: removes {@code count} items from the hand if it still holds the same item. */
    private byte[] take(Player player, ItemStack snapshot, int count) {
        PlayerInventory inventory = player.getInventory();
        ItemStack now = inventory.getItemInMainHand();
        if (snapshot == null || now == null || !now.isSimilar(snapshot) || now.getAmount() < count) return null;
        ItemStack part = now.clone();
        part.setAmount(count);
        byte[] bytes;
        try {
            bytes = ItemCodec.encode(part);
        } catch (Exception failure) {
            plugin.getLogger().warning("Could not save the item " + now.getType() + " for the auction house: " + failure.getMessage());
            return null;
        }
        if (now.getAmount() == count) {
            inventory.setItemInMainHand(null);
        } else {
            ItemStack rest = now.clone();
            rest.setAmount(now.getAmount() - count);
            inventory.setItemInMainHand(rest);
        }
        return bytes;
    }

    private static String formatPercent(int basisPoints) {
        if (basisPoints % 100 == 0) return String.valueOf(basisPoints / 100);
        return String.valueOf(basisPoints / 100.0);
    }

    // ---- browsing -----------------------------------------------------------------------------------------------

    private void list(CommandSender sender, List<Listing> source, int page, String search) {
        long now = service().now();
        String needle = search == null ? null : CommandWords.plain(search);
        List<Listing> shown = new ArrayList<>();
        for (Listing listing : source) {
            if (listing.expired(now)) continue;
            if (needle != null && !listing.search().contains(needle) && !CommandWords.plain(listing.sellerName()).contains(needle)) continue;
            shown.add(listing);
        }
        if (shown.isEmpty()) {
            if (search == null) plugin.messages().send(sender, "auction.list-empty");
            else plugin.messages().send(sender, "auction.search-empty", Commands.values("{text}", search));
            return;
        }
        shown.sort(Comparator.comparingLong(Listing::created).reversed());
        int pages = (shown.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        if (page > pages) {
            plugin.messages().send(sender, "general.invalid-page", Commands.values("{pages}", String.valueOf(pages)));
            return;
        }
        plugin.messages().send(sender, "auction.list-header", Commands.values("{page}", String.valueOf(page), "{pages}", String.valueOf(pages)));
        for (Listing listing : shown.subList((page - 1) * PAGE_SIZE, Math.min(shown.size(), page * PAGE_SIZE))) line(sender, listing);
    }

    private void line(CommandSender sender, Listing listing) {
        Map<String, String> values = service().values(listing, plugin.currencies().get(listing.currency()));
        values.put("{time}", module.remaining(sender, listing.expires() - service().now()));
        plugin.messages().send(sender, "auction.list-line", values);
    }

    private void mine(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "general.player-only");
            return;
        }
        List<Listing> mine = service().bySeller(player.getUniqueId());
        if (mine.isEmpty()) {
            plugin.messages().send(sender, "auction.mine-empty");
            return;
        }
        int limit = module.limit(player);
        plugin.messages().send(sender, "auction.mine-header", Commands.values("{count}", String.valueOf(mine.size()),
                "{limit}", limit < 0 ? "∞" : String.valueOf(limit)));
        mine.sort(Comparator.comparingLong(Listing::created).reversed());
        for (Listing listing : mine) line(sender, listing);
    }

    /** /ah relist: puts expired and cancelled items from the collection box back on sale at their last price. */
    private void relist(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "general.player-only");
            return;
        }
        if (!player.hasPermission("dymarket.ah.sell")) {
            plugin.messages().send(sender, "general.no-permission");
            return;
        }
        if (!module.relisting()) {
            plugin.messages().send(sender, "general.feature-disabled");
            return;
        }
        if (Commands.waiting(plugin, player, "ah-sell")) return;
        service().collectBox(player.getUniqueId(), entries -> {
            if (entries == null) {
                Commands.reply(plugin, sender, "general.storage-error");
                return;
            }
            entries.removeIf(entry -> !entry.relistable());
            if (entries.isEmpty()) {
                Commands.reply(plugin, sender, "auction.relist-empty");
                return;
            }
            plugin.scheduler().run(player, () -> module.relist(player, entries, () -> { }));
        });
    }

    private void search(CommandSender sender, String[] args) {
        if (args.length < 2) {
            if (!(sender instanceof Player player)) {
                plugin.messages().send(sender, "auction.search-usage");
                return;
            }
            plugin.messages().send(player, "auction.search-prompt");
            plugin.prompts().ask(player, 60, text -> {
                if (text.isEmpty() || CommandWords.is(text, "cancel")) plugin.messages().send(player, "auction.search-cancelled");
                else AuctionGui.open(module, player, 0, module.defaultSort(), text);
            });
            return;
        }
        String text = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        if (sender instanceof Player player) AuctionGui.open(module, player, 0, module.defaultSort(), text);
        else list(sender, service().active(), 1, text);
    }

    private void info(CommandSender sender, String[] args) {
        if (args.length < 2) {
            plugin.messages().send(sender, "auction.info-usage");
            return;
        }
        Listing listing = service().get(args[1]);
        if (listing == null) {
            plugin.messages().send(sender, "auction.not-found", Commands.values("{id}", args[1]));
            return;
        }
        Map<String, String> values = service().values(listing, plugin.currencies().get(listing.currency()));
        values.put("{time}", module.remaining(sender, listing.expires() - service().now()));
        values.put("{tax}", formatPercent(listing.taxBasisPoints()));
        for (String key : List.of("auction.info-header", "auction.info-item", "auction.info-price", "auction.info-seller", "auction.info-expires"))
            plugin.messages().send(sender, key, values);
    }

    // ---- actions ------------------------------------------------------------------------------------------------

    private void collect(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "general.player-only");
            return;
        }
        service().collectAll(player.getUniqueId(), outcome -> {
            if (outcome.result() == AuctionService.Result.OK)
                Commands.reply(plugin, sender, outcome.remaining() > 0 ? "auction.collect-partial" : "auction.collected",
                        Commands.values("{count}", String.valueOf(outcome.count()), "{remaining}", String.valueOf(outcome.remaining())));
            else module.failure(sender, outcome, Map.of());
        });
    }

    private void cancel(CommandSender sender, String[] args) {
        if (args.length < 2) {
            plugin.messages().send(sender, "auction.cancel-usage");
            return;
        }
        Player player = sender instanceof Player online ? online : null;
        boolean admin = sender.hasPermission("dymarket.admin.ah");
        String id = args[1];
        service().cancel(id, player == null ? null : player.getUniqueId(), admin, outcome -> {
            if (outcome.result() == AuctionService.Result.OK)
                Commands.reply(plugin, sender, "auction.cancelled", Commands.values("{id}", outcome.listing().id(),
                        "{item}", AuctionService.label(outcome.listing())));
            else module.failure(sender, outcome, Commands.values("{id}", id));
        });
    }

    private void buy(CommandSender sender, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "general.player-only");
            return;
        }
        if (args.length < 2) {
            plugin.messages().send(sender, "auction.buy-usage");
            return;
        }
        Listing listing = service().get(args[1]);
        if (listing == null) {
            plugin.messages().send(sender, "auction.not-found", Commands.values("{id}", args[1]));
            return;
        }
        boolean confirmed = args.length >= 3 && CommandWords.is(args[2], "confirm");
        if (service().settings().confirmPurchase() && !confirmed && !listing.seller().equals(player.getUniqueId())) {
            boolean turkish = Commands.turkish(plugin, sender);
            Map<String, String> values = service().values(listing, plugin.currencies().get(listing.currency()));
            values.put("{command}", "/" + label + " " + args[0] + " " + listing.id() + " " + CommandWords.display("confirm", turkish));
            asked.keySet().removeIf(id -> org.bukkit.Bukkit.getPlayer(id) == null);
            asked.put(player.getUniqueId(), Map.entry(listing.id(), listing.price()));
            plugin.messages().send(sender, "auction.confirm", values);
            return;
        }
        // The price the player agreed to: the one in the confirm question, or the one on sale now.
        Map.Entry<String, Long> question = asked.remove(player.getUniqueId());
        long expected = question != null && question.getKey().equals(listing.id()) ? question.getValue() : listing.price();
        dev.dymarket.auction.gui.ConfirmGui.buy(module, player, listing, expected);
    }

    // ---- price history ------------------------------------------------------------------------------------------

    /** /ah prices [currency]: recent sales of the item in the player's hand. */
    private void prices(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "general.player-only");
            return;
        }
        if (!plugin.getConfig().getBoolean("auction.price-history.enabled", true)) {
            plugin.messages().send(sender, "general.feature-disabled");
            return;
        }
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == Material.AIR) {
            plugin.messages().send(sender, "auction.prices-empty-hand");
            return;
        }
        AuctionService.Settings settings = service().settings();
        Currency currency = plugin.currencies().get(args.length >= 2 ? args[1] : settings.defaultCurrency());
        if (currency == null || !settings.allowedCurrencies().contains(currency.id())) {
            Commands.problem(plugin, sender, "general.unknown-currency", Commands.values("{currency}", args.length >= 2 ? args[1] : settings.defaultCurrency(),
                    "{currencies}", String.join(", ", settings.allowedCurrencies())), "auction.prices-usage");
            return;
        }
        int days = Math.max(1, plugin.getConfig().getInt("auction.price-history.days", 30));
        String item = AuctionModule.pretty(hand.getType().name());
        service().priceStats(hand.getType().name(), currency, days, stats -> {
            if (stats == null) {
                Commands.reply(plugin, sender, "general.storage-error");
                return;
            }
            Map<String, String> values = Commands.values("{item}", item, "{days}", String.valueOf(days), "{currency}", currency.plural());
            if (stats.sales() == 0) {
                Commands.reply(plugin, sender, "auction.prices-none", values);
                return;
            }
            values.put("{sales}", String.valueOf(stats.sales()));
            values.put("{count}", String.valueOf(stats.items()));
            values.put("{low}", CurrencyFormat.format(currency, stats.low()));
            values.put("{average}", CurrencyFormat.format(currency, stats.average()));
            values.put("{high}", CurrencyFormat.format(currency, stats.high()));
            List<String> lines = new ArrayList<>();
            for (String key : List.of("auction.prices-header", "auction.prices-sales", "auction.prices-average", "auction.prices-range"))
                lines.add(plugin.messages().get(sender, key, values));
            Commands.replyLines(plugin, sender, lines);
        });
    }

    // ---- TAB ----------------------------------------------------------------------------------------------------

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("dymarket.ah")) return List.of();
        boolean turkish = Commands.turkish(plugin, sender);
        if (args.length == 1) {
            List<String> options = new ArrayList<>();
            for (String word : SUBCOMMANDS) {
                if ((word.equals("sell") || word.equals("relist")) && !sender.hasPermission("dymarket.ah.sell")) continue;
                if (word.equals("relist") && !module.relisting()) continue;
                if (word.equals("prices") && !plugin.getConfig().getBoolean("auction.price-history.enabled", true)) continue;
                options.add(CommandWords.display(word, turkish));
            }
            return Commands.complete(args[0], options);
        }
        String sub = CommandWords.canonical(args[0]);
        switch (sub) {
            case "sell" -> {
                if (args.length == 2) return Commands.amountHints(args[1]);
                if (args.length == 3) return Commands.complete(args[2], service().settings().allowedCurrencies());
            }
            case "cancel" -> {
                if (args.length == 2) {
                    List<Listing> source = sender.hasPermission("dymarket.admin.ah") ? service().active()
                            : sender instanceof Player player ? service().bySeller(player.getUniqueId()) : List.of();
                    return ids(args[1], source);
                }
            }
            case "buy", "info" -> {
                if (args.length == 2) return ids(args[1], service().active());
                if (args.length == 3 && sub.equals("buy")) return Commands.complete(args[2], List.of(CommandWords.display("confirm", turkish)));
            }
            case "list" -> {
                if (args.length == 2) return Commands.complete(args[1], List.of("1", "2", "3"));
            }
            case "prices" -> {
                if (args.length == 2) return Commands.complete(args[1], service().settings().allowedCurrencies());
            }
            default -> { }
        }
        return List.of();
    }

    private static List<String> ids(String typed, List<Listing> source) {
        List<String> ids = new ArrayList<>();
        for (Listing listing : source) ids.add(listing.id());
        List<String> matches = Commands.complete(typed, ids);
        return matches.size() > 30 ? matches.subList(0, 30) : matches;
    }
}
