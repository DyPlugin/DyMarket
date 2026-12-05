package dev.dymarket.auction.gui;

import dev.dymarket.auction.AuctionModule;
import dev.dymarket.auction.AuctionService;
import dev.dymarket.auction.Category;
import dev.dymarket.auction.Listing;
import dev.dymarket.command.Commands;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyFormat;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.Map;

/**
 * Asks before a purchase: the item in the middle, confirm on the left, cancel (back to the list) on the right. The
 * confirm button shows the buyer's balance before and after; the purchase goes through only at the price shown.
 */
public final class ConfirmGui extends AuctionWindow {
    private static final int ITEM = 13, CONFIRM = 11, CANCEL = 15;

    private final Listing listing;
    private final long price;
    private final int page;
    private final String sort;
    private final String search;
    private final Category category;

    public ConfirmGui(AuctionModule module, Player viewer, Listing listing, long price, int page, String sort, String search, Category category) {
        super(module, viewer);
        this.listing = listing;
        this.price = price;
        this.page = page;
        this.sort = sort;
        this.search = search;
        this.category = category;
    }

    public void show() {
        open(27, text("auction-gui.title-confirm", Map.of()));
    }

    @Override
    protected void fill() {
        Currency currency = module.plugin().currencies().get(listing.currency());
        Map<String, String> values = listingValues(listing);
        long balance = currency == null ? -1 : module.plugin().economy().cachedBalance(viewer.getUniqueId(), currency);
        values.put("{balance}", balance < 0 ? null : CurrencyFormat.format(currency, balance));
        values.put("{after}", balance < 0 ? null : CurrencyFormat.format(currency, balance - price));
        boolean affordable = balance < 0 || balance >= price;
        inventory.setItem(ITEM, listingItem(listing, "auction-gui.confirm-item-lore"));
        inventory.setItem(CONFIRM, affordable
                ? button(Material.LIME_STAINED_GLASS_PANE, "auction-gui.confirm", "auction-gui.confirm-lore", values)
                : button(Material.ORANGE_STAINED_GLASS_PANE, "auction-gui.confirm-short", "auction-gui.confirm-short-lore", values));
        inventory.setItem(CANCEL, button(Material.RED_STAINED_GLASS_PANE, "auction-gui.deny", null, Map.of()));
        fillBottom(0);
    }

    @Override
    public void click(int slot, ClickType type) {
        if (slot == CONFIRM && claim()) {
            later(() -> {
                viewer.closeInventory();
                buy(module, viewer, listing, price);
            });
        } else if (slot == CANCEL && claim()) {
            later(() -> AuctionGui.open(module, viewer, page, sort, search, category));
        }
    }

    /**
     * Buys through the service (state check, payment and delivery happen there) at the price the player saw, and
     * tells the player.
     */
    public static void buy(AuctionModule module, Player player, Listing listing, long expectedPrice) {
        if (Commands.waiting(module.plugin(), player, "ah-buy")) return;
        boolean bypass = player.hasPermission("dymarket.bypass.ratelimit");
        module.service().buy(listing.id(), player.getUniqueId(), player.getName(), bypass, expectedPrice, outcome -> {
            if (outcome.result() == AuctionService.Result.OK) {
                Map<String, String> values = module.service().values(listing, module.plugin().currencies().get(listing.currency()));
                Commands.used(module.plugin(), player, "ah-buy");
                Commands.reply(module.plugin(), player, "auction.bought", values);
            } else {
                module.failure(player, outcome, Commands.values("{id}", listing.id()));
            }
        });
    }
}
