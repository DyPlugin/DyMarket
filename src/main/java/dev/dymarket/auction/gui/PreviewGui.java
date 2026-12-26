package dev.dymarket.auction.gui;

import dev.dymarket.auction.AuctionModule;
import dev.dymarket.auction.Listing;
import dev.dymarket.command.Commands;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.Map;

/** Shows what is inside a listed shulker box or bundle. Copies only: nothing can be taken out. */
public final class PreviewGui extends AuctionWindow {
    private static final int ROOM = 45;

    private final Listing listing;
    private final Runnable back;

    public PreviewGui(AuctionModule module, Player viewer, Listing listing, Runnable back) {
        super(module, viewer);
        this.listing = listing;
        this.back = back;
    }

    public void show() {
        open(ROOM + 9, text("auction-gui.title-preview", Commands.values("{item}", listing.itemName())));
    }

    @Override
    protected void fill() {
        ItemStack box = module.icon(listing);
        List<ItemStack> inside = box == null ? List.of() : AuctionModule.contents(box);
        for (int i = 0; i < Math.min(ROOM, inside.size()); i++) inventory.setItem(i, inside.get(i).clone());
        inventory.setItem(ROOM + 4, button(Material.OAK_DOOR, "auction-gui.back", null, Map.of()));
        fillBottom(ROOM);
    }

    @Override
    public void click(int slot, ClickType type) {
        if (slot == ROOM + 4 && claim()) later(back);
    }
}
