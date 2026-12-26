package dev.dymarket.command;

import dev.dymarket.DyMarket;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyFormat;
import dev.dymarket.economy.PayRequests;
import dev.dymarket.economy.TransactionKind;
import dev.dymarket.economy.TransactionResult;
import dev.dymarket.util.CommandWords;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;

/** /pay &lt;player&gt; &lt;amount&gt; [currency] [confirm], /pay toggle and payment requests (/pay request, accept, deny). */
public final class PayCommand implements CommandExecutor, TabCompleter {
    private final DyMarket plugin;

    public PayCommand(DyMarket plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!plugin.getConfig().getBoolean("pay.enabled", true)) {
            plugin.messages().send(sender, "general.feature-disabled");
            return true;
        }
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "general.player-only");
            return true;
        }
        if (!sender.hasPermission("dymarket.pay")) {
            plugin.messages().send(sender, "general.no-permission");
            return true;
        }
        if (args.length == 1 && CommandWords.is(args[0], "toggle")) {
            toggle(player);
            return true;
        }
        if (args.length == 0) {
            plugin.messages().send(sender, "pay.usage");
            return true;
        }
        if (requests()) switch (CommandWords.canonical(args[0])) {
            // "/pay request 100" can still pay a player of that name; a request needs a player and an amount.
            case "request" -> { if (args.length != 2) return request(player, label, args); }
            case "accept" -> { if (args.length <= 2) return accept(player, args.length == 2 ? args[1] : null); }
            case "deny" -> { if (args.length <= 2) return deny(player, args.length == 2 ? args[1] : null); }
            default -> { }
        }
        if (args.length < 2) {
            plugin.messages().send(sender, "pay.usage");
            return true;
        }
        boolean confirmed = CommandWords.is(args[args.length - 1], "confirm");
        int extra = args.length - (confirmed ? 1 : 0);
        Currency currency = extra >= 3 ? plugin.currencies().get(args[2]) : plugin.currencies().primary();
        if (currency == null) {
            Commands.problem(plugin, sender, "general.unknown-currency", Commands.values("{currency}", extra >= 3 ? args[2] : "?",
                    "{currencies}", String.join(", ", plugin.currencies().ids())), "pay.usage");
            return true;
        }
        OptionalLong parsed = CurrencyFormat.parse(currency, args[1]);
        if (parsed.isEmpty() || parsed.getAsLong() <= 0) {
            Commands.problem(plugin, sender, "general.invalid-amount", Map.of("{amount}", args[1]), "pay.usage");
            return true;
        }
        long amount = parsed.getAsLong();
        if (!currency.transferable()) {
            plugin.messages().send(sender, "economy.not-transferable", Map.of("{currency}", currency.plural()));
            return true;
        }
        long minimum = currency.toMinor(plugin.getConfig().getDouble("pay.min-amount", 0.01));
        if (amount < minimum) {
            plugin.messages().send(sender, "pay.below-min", Map.of("{min}", CurrencyFormat.format(currency, minimum)));
            return true;
        }
        double confirmAbove = plugin.getConfig().getDouble("pay.confirm-above", 0);
        if (confirmAbove > 0 && !confirmed && amount >= currency.toMinor(confirmAbove)) {
            boolean turkish = Commands.turkish(plugin, sender);
            String again = "/" + label + " " + args[0] + " " + args[1] + " " + currency.id() + " " + CommandWords.display("confirm", turkish);
            Map<String, String> values = Commands.money(currency, amount);
            values.put("{player}", args[0]);
            values.put("{command}", again);
            plugin.messages().send(sender, "pay.confirm", values);
            return true;
        }
        if (Commands.waiting(plugin, player, "pay")) return true;
        if (!sender.hasPermission("dymarket.bypass.ratelimit")
                && !plugin.rateLimiter().tryAcquire(player.getUniqueId(), "pay", plugin.getConfig().getInt("security.rate-limit.pay-per-minute", 10))) {
            plugin.messages().send(sender, "general.rate-limited");
            return true;
        }
        String targetName = args[0];
        plugin.io().execute(() -> {
            Commands.Target target = Commands.resolve(plugin, targetName);
            if (target == null) {
                Commands.reply(plugin, sender, "general.player-not-found", Commands.values("{player}", targetName));
                return;
            }
            if (target.id().equals(player.getUniqueId())) {
                Commands.reply(plugin, sender, "pay.self");
                return;
            }
            if (Commands.refusesPayments(plugin, target.id())) {
                Commands.reply(plugin, sender, "pay.blocked", Commands.values("{player}", target.display()));
                return;
            }
            transfer(player, target, currency, amount);
        });
        return true;
    }

    /** Pays and tells both sides; false when the payment was refused. DyMarket-IO thread. */
    private boolean transfer(Player player, Commands.Target target, Currency currency, long amount) {
        TransactionResult result = plugin.economy().transfer(player.getUniqueId(), target.id(), currency, amount, TransactionKind.PAY, null);
        Map<String, String> values = Commands.money(currency, amount);
        values.put("{player}", target.display());
        if (!result.success()) {
            Commands.failure(plugin, player, result, currency, values);
            return false;
        }
        values.put("{balance}", CurrencyFormat.format(currency, result.balance()));
        Commands.used(plugin, player, "pay");
        Commands.reply(plugin, player, "pay.sent", values);
        Player receiver = Bukkit.getPlayer(target.id());
        if (receiver != null) {
            Map<String, String> received = Commands.money(currency, amount);
            received.put("{player}", player.getName());
            Commands.reply(plugin, receiver, "pay.received", received);
        }
        return true;
    }

    // ---- requests -----------------------------------------------------------------------------------------------

    private boolean requests() {
        return plugin.getConfig().getBoolean("pay.requests.enabled", true);
    }

    /** /pay request &lt;player&gt; &lt;amount&gt; [currency]: asks an online player for money. Nothing moves until they accept. */
    private boolean request(Player player, String label, String[] args) {
        if (!player.hasPermission("dymarket.pay.request")) {
            plugin.messages().send(player, "general.no-permission");
            return true;
        }
        if (args.length < 3) {
            plugin.messages().send(player, "pay.request-usage");
            return true;
        }
        Currency currency = args.length >= 4 ? plugin.currencies().get(args[3]) : plugin.currencies().primary();
        if (currency == null) {
            Commands.problem(plugin, player, "general.unknown-currency", Commands.values("{currency}", args.length >= 4 ? args[3] : "?",
                    "{currencies}", String.join(", ", plugin.currencies().ids())), "pay.request-usage");
            return true;
        }
        OptionalLong parsed = CurrencyFormat.parse(currency, args[2]);
        if (parsed.isEmpty() || parsed.getAsLong() <= 0) {
            Commands.problem(plugin, player, "general.invalid-amount", Map.of("{amount}", args[2]), "pay.request-usage");
            return true;
        }
        long amount = parsed.getAsLong();
        if (!currency.transferable()) {
            plugin.messages().send(player, "economy.not-transferable", Map.of("{currency}", currency.plural()));
            return true;
        }
        long minimum = currency.toMinor(plugin.getConfig().getDouble("pay.min-amount", 0.01));
        if (amount < minimum) {
            plugin.messages().send(player, "pay.below-min", Map.of("{min}", CurrencyFormat.format(currency, minimum)));
            return true;
        }
        Player target = Commands.online(args[1]);
        if (target == null || !player.canSee(target)) {
            plugin.messages().send(player, "pay.request-offline", Commands.values("{player}", args[1]));
            return true;
        }
        if (target.equals(player)) {
            plugin.messages().send(player, "pay.self");
            return true;
        }
        Map<String, String> values = Commands.money(currency, amount);
        values.put("{player}", target.getName());
        if (plugin.payBlocked().contains(target.getUniqueId()) || !target.hasPermission("dymarket.pay")) {
            plugin.messages().send(player, "pay.request-blocked", values);
            return true;
        }
        if (!player.hasPermission("dymarket.bypass.ratelimit") && !plugin.rateLimiter().tryAcquire(player.getUniqueId(), "pay-request",
                plugin.getConfig().getInt("security.rate-limit.pay-per-minute", 10))) {
            plugin.messages().send(player, "general.rate-limited");
            return true;
        }
        long lifetime = Math.max(10, plugin.getConfig().getInt("pay.requests.expire-seconds", 120)) * 1000L;
        if (!plugin.payRequests().open(player.getUniqueId(), player.getName(), target.getUniqueId(), currency.id(), amount, lifetime)) {
            plugin.messages().send(player, "pay.request-open", values);
            return true;
        }
        values.put("{time}", Commands.seconds(plugin, player, lifetime));
        plugin.messages().send(player, "pay.request-sent", values);
        boolean turkish = Commands.turkish(plugin, target);
        Map<String, String> asked = Commands.money(currency, amount);
        asked.put("{player}", player.getName());
        asked.put("{accept}", "/pay " + CommandWords.display("accept", turkish) + " " + player.getName());
        asked.put("{deny}", "/pay " + CommandWords.display("deny", turkish) + " " + player.getName());
        asked.put("{time}", Commands.seconds(plugin, target, lifetime));
        Commands.reply(plugin, target, "pay.request-received", asked);
        return true;
    }

    /** /pay accept [player]: pays the newest request, or the one of that player, like a normal /pay. */
    private boolean accept(Player player, String from) {
        PayRequests.Request request = plugin.payRequests().find(player.getUniqueId(), from);
        if (request == null) {
            plugin.messages().send(player, "pay.request-none");
            return true;
        }
        if (Commands.waiting(plugin, player, "pay")) return true;
        if (!player.hasPermission("dymarket.bypass.ratelimit")
                && !plugin.rateLimiter().tryAcquire(player.getUniqueId(), "pay", plugin.getConfig().getInt("security.rate-limit.pay-per-minute", 10))) {
            plugin.messages().send(player, "general.rate-limited");
            return true;
        }
        Currency currency = plugin.currencies().get(request.currency());
        // Taken out first: a second accept at the same moment finds nothing to pay.
        if (currency == null || !plugin.payRequests().take(request)) {
            plugin.messages().send(player, "pay.request-none");
            return true;
        }
        plugin.io().execute(() -> {
            if (!transfer(player, new Commands.Target(request.from(), request.fromName()), currency, request.amount())) plugin.payRequests().putBack(request);
        });
        return true;
    }

    private boolean deny(Player player, String from) {
        PayRequests.Request request = plugin.payRequests().find(player.getUniqueId(), from);
        if (request == null || !plugin.payRequests().take(request)) {
            plugin.messages().send(player, "pay.request-none");
            return true;
        }
        plugin.messages().send(player, "pay.request-denied", Commands.values("{player}", request.fromName()));
        Player asker = Bukkit.getPlayer(request.from());
        if (asker != null) Commands.reply(plugin, asker, "pay.request-refused", Commands.values("{player}", player.getName()));
        return true;
    }

    /** /pay toggle: turns payments from other players to this player off or back on (pay.allow-toggle). */
    private void toggle(Player player) {
        if (!plugin.getConfig().getBoolean("pay.allow-toggle", true)) {
            plugin.messages().send(player, "general.feature-disabled");
            return;
        }
        if (!player.hasPermission("dymarket.pay.toggle")) {
            plugin.messages().send(player, "general.no-permission");
            return;
        }
        UUID id = player.getUniqueId();
        boolean blocked = !plugin.payBlocked().contains(id);
        if (blocked) plugin.payBlocked().add(id);
        else plugin.payBlocked().remove(id);
        plugin.io().execute(() -> {
            try {
                plugin.store().setPayBlocked(id, blocked);
            } catch (Exception failure) {
                plugin.getLogger().warning("Could not save a payment setting: " + failure.getMessage());
            }
        });
        plugin.messages().send(player, blocked ? "pay.toggled-off" : "pay.toggled-on",
                Commands.values("{command}", "/" + "pay " + CommandWords.display("toggle", Commands.turkish(plugin, player))));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> options = new java.util.ArrayList<>(Commands.onlineNames(args[0]));
            if (plugin.getConfig().getBoolean("pay.allow-toggle", true) && sender.hasPermission("dymarket.pay.toggle"))
                options.addAll(Commands.complete(args[0], List.of(CommandWords.display("toggle", Commands.turkish(plugin, sender)))));
            if (requests() && sender instanceof Player player) {
                List<String> words = new java.util.ArrayList<>();
                if (sender.hasPermission("dymarket.pay.request")) words.add("request");
                if (!plugin.payRequests().waiting(player.getUniqueId()).isEmpty()) words.addAll(List.of("accept", "deny"));
                options.addAll(Commands.complete(args[0], CommandWords.choices(Commands.turkish(plugin, sender), words)));
            }
            return options;
        }
        String sub = requests() ? CommandWords.canonical(args[0]) : "";
        if (sub.equals("request")) {
            if (args.length == 2) return Commands.onlineNames(args[1]);
            if (args.length == 3) return Commands.amountHints(args[2]);
            if (args.length == 4) return transferable(args[3]);
            return List.of();
        }
        if (args.length == 2 && sender instanceof Player player && (sub.equals("accept") || sub.equals("deny")))
            return Commands.complete(args[1], plugin.payRequests().waiting(player.getUniqueId()).stream().map(PayRequests.Request::fromName).toList());
        if (args.length == 2) return Commands.amountHints(args[1]);
        if (args.length == 3) return transferable(args[2]);
        return List.of();
    }

    private List<String> transferable(String typed) {
        return Commands.complete(typed, plugin.currencies().all().stream().filter(Currency::transferable).map(Currency::id).toList());
    }
}
