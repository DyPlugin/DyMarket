package dev.dymarket.auction.gui;

import dev.dymarket.auction.AuctionModule;
import dev.dymarket.auction.Listing;
import dev.dymarket.gui.GuiHolder;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** An auction window: {@link GuiHolder} plus messages, buttons and listing items from the auction module. */
abstract class AuctionWindow extends GuiHolder {
    protected final AuctionModule module;

    protected AuctionWindow(AuctionModule module, Player viewer) {
        super(viewer);
        this.module = module;
    }

    /** Runs on the viewer's thread on the next tick (opening a window from inside a click is not allowed). */
    protected void later(Runnable task) {
        module.plugin().scheduler().run(viewer, task);
    }

    protected String text(String key, Map<String, String> values) {
        return module.plugin().messages().get(viewer, key, values);
    }

    /**
     * A message list with placeholders filled in; the values are inserted after colouring, so they stay as typed.
     * A line with a placeholder whose value is null is left out (such as the price per item of a single item).
     */
    protected List<String> lines(String key, Map<String, String> values) {
        List<String> out = new ArrayList<>();
        lines:
        for (String line : module.plugin().messages().getList(viewer, key)) {
            String filled = line;
            for (Map.Entry<String, String> entry : values.entrySet()) {
                if (!filled.contains(entry.getKey())) continue;
                if (entry.getValue() == null) continue lines;
                filled = filled.replace(entry.getKey(), entry.getValue());
            }
            out.add(filled);
        }
        return out;
    }

    protected ItemStack button(Material material, String nameKey, String loreKey, Map<String, String> values) {
        ItemStack item = new ItemStack(material);
        return decorate(item, text(nameKey, values), loreKey == null ? List.of() : lines(loreKey, values), false);
    }

    /** The listing's item with the price, seller, time left and id below its own lore. */
    protected ItemStack listingItem(Listing listing, String loreKey) {
        ItemStack icon = module.icon(listing);
        if (icon == null) icon = new ItemStack(Material.BARRIER);
        return decorate(icon, null, lines(loreKey, listingValues(listing)), true);
    }

    /** The listing's placeholders plus {time} left and {each}, the price per item (null for a single item). */
    protected Map<String, String> listingValues(Listing listing) {
        dev.dymarket.economy.Currency currency = module.plugin().currencies().get(listing.currency());
        Map<String, String> values = module.service().values(listing, currency);
        values.put("{time}", module.remaining(viewer, listing.expires() - module.service().now()));
        values.put("{each}", listing.amount() > 1 && currency != null
                ? dev.dymarket.economy.CurrencyFormat.format(currency, listing.price() / listing.amount()) : null);
        return values;
    }
}
