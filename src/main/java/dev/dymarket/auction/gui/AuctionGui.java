package dev.dymarket.auction.gui;

import dev.dymarket.auction.AuctionModule;
import dev.dymarket.auction.Category;
import dev.dymarket.auction.Listing;
import dev.dymarket.command.Commands;
import dev.dymarket.economy.Currency;
import dev.dymarket.util.CommandWords;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The auction house window: listings on every row but the last, then previous page, category, sort, search (typed
 * in chat), a short guide, my listings, the collection box and next page. A click on a listing buys it, through
 * {@link ConfirmGui} when {@code auction.confirm-purchase} is on, and only at the price shown.
 */
public final class AuctionGui extends AuctionWindow {
    public static final List<String> SORTS = List.of("newest", "price-asc", "price-desc");
    /** Button icons for the category filter, in {@link Category} order. */
    private static final Material[] CATEGORY_ICONS = {Material.COMPASS, Material.GRASS_BLOCK, Material.IRON_PICKAXE, Material.IRON_SWORD,
            Material.BREAD, Material.POTION, Material.ENCHANTED_BOOK, Material.REDSTONE, Material.BUNDLE};

    private final int page;
    private final String sort;
    private final String search;
    private final Category category;
    private final int collectCount;
    private final Map<Integer, Listing> slots = new HashMap<>();
    /** The price each slot showed, so a purchase goes through only at that price. */
    private final Map<Integer, Long> prices = new HashMap<>();
    /** The filtered and sorted listings, worked out once per window. */
    private List<Listing> shown = List.of();
    private int pages = 1;
    private int base;

    public AuctionGui(AuctionModule module, Player viewer, int page, String sort, String search, int collectCount) {
        this(module, viewer, page, sort, search, Category.ALL, collectCount);
    }

    public AuctionGui(AuctionModule module, Player viewer, int page, String sort, String search, Category category, int collectCount) {
        super(module, viewer);
        this.page = page;
        this.sort = SORTS.contains(sort) ? sort : "newest";
        this.search = search == null || search.isBlank() ? null : search;
        this.category = category == null ? Category.ALL : category;
        this.collectCount = collectCount;
    }

    /** Reads the collection-box count on DyMarket-IO, then opens the window on the player's thread. */
    public static void open(AuctionModule module, Player player, int page, String sort, String search) {
        open(module, player, page, sort, search, Category.ALL);
    }

    public static void open(AuctionModule module, Player player, int page, String sort, String search, Category category) {
        module.service().collectCount(player.getUniqueId(), count ->
                module.plugin().scheduler().run(player, () -> new AuctionGui(module, player, page, sort, search, category, count).show()));
    }

    public void show() {
        int rows = module.rows();
        base = (rows - 1) * 9;
        shown = listings();
        pages = Math.max(1, (shown.size() + base - 1) / base);
        String title = search == null
                ? text("auction-gui.title", Commands.values("{page}", String.valueOf(Math.min(page, pages - 1) + 1), "{pages}", String.valueOf(pages)))
                : text("auction-gui.title-search", Commands.values("{text}", search));
        open(rows * 9, title);
    }

    /** Active, not expired listings matching the search and category, in the chosen order. */
    List<Listing> listings() {
        long now = module.service().now();
        String needle = search == null ? null : CommandWords.plain(search);
        List<Listing> list = new ArrayList<>();
        for (Listing listing : module.service().active()) {
            if (listing.expired(now) || !category.shows(listing.category())) continue;
            if (needle != null && !listing.search().contains(needle) && !CommandWords.plain(listing.sellerName()).contains(needle)) continue;
            list.add(listing);
        }
        sort(list);
        return list;
    }

    /** Sorts with each listing's price worked out once instead of on every comparison. */
    private void sort(List<Listing> list) {
        Comparator<Listing> newest = Comparator.comparingLong(Listing::created).reversed();
        if (sort.equals("newest")) {
            list.sort(newest);
            return;
        }
        Map<Listing, Double> major = new HashMap<>(list.size() * 2);
        for (Listing listing : list) major.put(listing, majorPrice(listing));
        Comparator<Listing> price = Comparator.comparingDouble(major::get);
        list.sort(sort.equals("price-desc") ? price.reversed().thenComparing(newest) : price.thenComparing(newest));
    }

    private double majorPrice(Listing listing) {
        Currency currency = module.plugin().currencies().get(listing.currency());
        return currency == null ? listing.price() : currency.toDouble(listing.price());
    }

    @Override
    protected void fill() {
        int current = Math.min(page, pages - 1);
        int from = current * base;
        boolean staff = staff();
        List<String> adminLore = staff ? lines("auction-gui.admin-lore", Map.of()) : List.of();
        for (int i = 0; i < base && from + i < shown.size(); i++) {
            Listing listing = shown.get(from + i);
            boolean own = listing.seller().equals(viewer.getUniqueId());
            ItemStack item = listingItem(listing, own ? "auction-gui.item-lore-own" : "auction-gui.item-lore");
            if (previewable(listing)) item = decorate(item, null, lines("auction-gui.preview-lore", Map.of()), true);
            if (staff) item = decorate(item, null, adminLore, true);
            inventory.setItem(i, item);
            slots.put(i, listing);
            prices.put(i, listing.price());
        }
        if (shown.isEmpty()) inventory.setItem((base / 9 / 2) * 9 + 4,
                button(Material.PAPER, search == null ? "auction-gui.empty" : "auction-gui.search-empty", search == null ? "auction-gui.empty-lore" : null,
                        Commands.values("{text}", search == null ? "" : search)));
        if (current > 0) inventory.setItem(base, button(Material.ARROW, "auction-gui.previous", "auction-gui.page-lore",
                Commands.values("{page}", String.valueOf(current), "{pages}", String.valueOf(pages))));
        if (module.categories()) inventory.setItem(base + 1, button(CATEGORY_ICONS[category.ordinal()], "auction-gui.category",
                "auction-gui.category-lore", Commands.values("{category}", text("auction-gui.category-" + category.key(), Map.of()))));
        inventory.setItem(base + 2, button(Material.HOPPER, "auction-gui.sort", "auction-gui.sort-lore",
                Commands.values("{sort}", text("auction-gui.sort-" + sort, Map.of()))));
        inventory.setItem(base + 3, search == null
                ? button(Material.OAK_SIGN, "auction-gui.search", "auction-gui.search-lore", Map.of())
                : button(Material.NAME_TAG, "auction-gui.search-active", "auction-gui.search-active-lore", Commands.values("{text}", search)));
        inventory.setItem(base + 4, button(Material.BOOK, "auction-gui.guide", "auction-gui.guide-lore",
                Commands.values("{count}", String.valueOf(shown.size()))));
        inventory.setItem(base + 5, button(Material.CHEST, "auction-gui.mine", "auction-gui.mine-lore",
                Commands.values("{count}", String.valueOf(module.service().bySeller(viewer.getUniqueId()).size()))));
        inventory.setItem(base + 6, button(collectCount > 0 ? Material.ENDER_CHEST : Material.BARREL, "auction-gui.collect", "auction-gui.collect-lore",
                Commands.values("{count}", String.valueOf(collectCount))));
        if (current + 1 < pages) inventory.setItem(base + 8, button(Material.ARROW, "auction-gui.next", "auction-gui.page-lore",
                Commands.values("{page}", String.valueOf(current + 2), "{pages}", String.valueOf(pages))));
        fillBottom(base);
    }

    @Override
    public void click(int slot, ClickType type) {
        int current = Math.min(page, pages - 1);
        if (slot < base) {
            Listing listing = slots.get(slot);
            if (listing == null) return;
            if (staff() && (type == ClickType.SHIFT_RIGHT || type == ClickType.SHIFT_LEFT)) {
                if (!claim()) return;
                if (type == ClickType.SHIFT_RIGHT) module.staffRemove(viewer, listing.id(), () -> later(() -> open(module, viewer, current, sort, search, category)));
                else later(() -> askPrice(listing, current));
                return;
            }
            if (type == ClickType.RIGHT && previewable(listing)) {
                if (claim()) later(() -> new PreviewGui(module, viewer, listing, () -> open(module, viewer, current, sort, search, category)).show());
                return;
            }
            if (listing.seller().equals(viewer.getUniqueId()) || !claim()) return;
            long seen = prices.getOrDefault(slot, listing.price());
            if (module.service().settings().confirmPurchase())
                later(() -> new ConfirmGui(module, viewer, listing, seen, current, sort, search, category).show());
            else later(() -> {
                viewer.closeInventory();
                ConfirmGui.buy(module, viewer, listing, seen);
            });
            return;
        }
        int button = slot - base;
        switch (button) {
            case 0 -> { if (current > 0 && claim()) later(() -> open(module, viewer, current - 1, sort, search, category)); }
            case 1 -> {
                if (!module.categories() || !claim()) return;
                Category picked = type.isRightClick() ? category.previous() : category.next();
                later(() -> open(module, viewer, 0, sort, search, picked));
            }
            case 2 -> { if (claim()) later(() -> open(module, viewer, 0, SORTS.get((SORTS.indexOf(sort) + 1) % SORTS.size()), search, category)); }
            case 3 -> {
                if (!claim()) return;
                if (search != null && type.isRightClick()) later(() -> open(module, viewer, 0, sort, null, category));
                else later(this::askSearch);
            }
            case 5 -> { if (claim()) later(() -> new MyListingsGui(module, viewer, 0).show()); }
            case 6 -> { if (claim()) CollectGui.open(module, viewer, 0); }
            case 8 -> { if (current + 1 < pages && claim()) later(() -> open(module, viewer, current + 1, sort, search, category)); }
            default -> { }
        }
    }

    /** A shulker box or bundle with something in it, when previews are on. */
    private boolean previewable(Listing listing) {
        if (!module.previews() || !(listing.material().endsWith("SHULKER_BOX") || listing.material().endsWith("BUNDLE"))) return false;
        ItemStack icon = module.icon(listing);
        return icon != null && !AuctionModule.contents(icon).isEmpty();
    }

    /** Staff with dymarket.admin.ah can remove listings and change prices from the window. */
    private boolean staff() {
        return viewer.hasPermission("dymarket.admin.ah");
    }

    /** Staff price change: closes the window and takes the next chat line as the new price. */
    private void askPrice(Listing listing, int current) {
        viewer.closeInventory();
        module.plugin().messages().send(viewer, "auction.admin-price-prompt", Commands.values("{id}", listing.id(),
                "{item}", dev.dymarket.auction.AuctionService.label(listing)));
        String keptSort = sort, keptSearch = search;
        Category keptCategory = category;
        module.plugin().prompts().ask(viewer, 60, text -> {
            if (text.isEmpty() || CommandWords.is(text, "cancel")) {
                module.plugin().messages().send(viewer, "auction.admin-price-cancelled");
                open(module, viewer, current, keptSort, keptSearch, keptCategory);
                return;
            }
            module.staffPrice(viewer, listing.id(), text, () -> later(() -> open(module, viewer, current, keptSort, keptSearch, keptCategory)));
        });
    }

    /** Closes the window and takes the next chat line as the search; "cancel" goes back without one. */
    private void askSearch() {
        viewer.closeInventory();
        module.plugin().messages().send(viewer, "auction.search-prompt");
        String keptSort = sort;
        Category keptCategory = category;
        module.plugin().prompts().ask(viewer, 60, text -> {
            if (text.isEmpty() || CommandWords.is(text, "cancel")) {
                module.plugin().messages().send(viewer, "auction.search-cancelled");
                open(module, viewer, 0, keptSort, null, keptCategory);
                return;
            }
            open(module, viewer, 0, keptSort, text, keptCategory);
        });
    }
}
