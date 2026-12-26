package dev.dymarket.auction;

import java.util.Locale;

/**
 * Groups for the category filter of the auction window ({@code auction.gui.categories}). Worked out once per
 * listing from the item's material, so filtering a page is only a comparison.
 */
public enum Category {
    ALL, BLOCKS, TOOLS, COMBAT, FOOD, POTIONS, BOOKS, REDSTONE, OTHER;

    /** The categories a player can pick, in button order. */
    public static final Category[] CHOICES = values();

    /** True when a listing of category {@code of} is shown while this filter is picked. */
    public boolean shows(Category of) {
        return this == ALL || this == of;
    }

    public Category next() {
        return CHOICES[(ordinal() + 1) % CHOICES.length];
    }

    public Category previous() {
        return CHOICES[(ordinal() + CHOICES.length - 1) % CHOICES.length];
    }

    /** "potions" for the message keys and the config. */
    public String key() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Category parse(String text) {
        if (text == null) return ALL;
        try {
            return valueOf(text.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            return ALL;
        }
    }

    /** The category of a material by its name; {@code block} and {@code edible} come from the server's Material. */
    public static Category of(String material, boolean block, boolean edible) {
        String name = material == null ? "" : material.toUpperCase(Locale.ROOT);
        // Before the arrows: a tipped arrow carries a potion.
        if (name.equals("TIPPED_ARROW")) return POTIONS;
        if (name.endsWith("SWORD") || name.endsWith("_SPEAR") || name.endsWith("_NAUTILUS_ARMOR") || name.equals("WOLF_ARMOR") || name.equals("WIND_CHARGE") || name.endsWith("_HELMET") || name.endsWith("_CHESTPLATE") || name.endsWith("_LEGGINGS")
                || name.endsWith("_BOOTS") || name.equals("BOW") || name.equals("CROSSBOW") || name.equals("TRIDENT") || name.equals("SHIELD")
                || name.equals("MACE") || name.endsWith("ARROW") || name.equals("TURTLE_HELMET") || name.endsWith("_HORSE_ARMOR")
                || name.equals("TOTEM_OF_UNDYING") || name.equals("ELYTRA"))
            return COMBAT;
        if (name.endsWith("_PICKAXE") || name.endsWith("_AXE") || name.endsWith("_SHOVEL") || name.endsWith("_HOE") || name.equals("SHEARS")
                || name.equals("FISHING_ROD") || name.equals("FLINT_AND_STEEL") || name.equals("BRUSH") || name.equals("SPYGLASS")
                || name.equals("COMPASS") || name.equals("RECOVERY_COMPASS") || name.equals("CLOCK") || name.endsWith("_ON_A_STICK")
                || name.equals("LEAD") || name.endsWith("_HARNESS") || name.equals("SADDLE") || name.equals("NAME_TAG") || name.endsWith("BUCKET"))
            return TOOLS;
        if (name.contains("POTION") || name.equals("BREWING_STAND") || name.equals("BLAZE_POWDER")
                || name.equals("NETHER_WART") || name.equals("GLASS_BOTTLE") || name.equals("DRAGON_BREATH") || name.equals("FERMENTED_SPIDER_EYE"))
            return POTIONS;
        if (name.equals("ENCHANTED_BOOK") || name.equals("BOOK") || name.equals("WRITABLE_BOOK") || name.equals("WRITTEN_BOOK")
                || name.equals("EXPERIENCE_BOTTLE") || name.equals("LAPIS_LAZULI") || name.equals("BOOKSHELF") || name.equals("ENCHANTING_TABLE"))
            return BOOKS;
        if (name.contains("REDSTONE") || name.equals("REPEATER") || name.equals("COMPARATOR") || name.contains("PISTON") || name.equals("OBSERVER")
                || name.equals("HOPPER") || name.equals("DROPPER") || name.equals("DISPENSER") || name.equals("LEVER") || name.endsWith("_BUTTON")
                || name.endsWith("_PRESSURE_PLATE") || name.equals("DAYLIGHT_DETECTOR") || name.equals("TRIPWIRE_HOOK") || name.endsWith("RAIL")
                || name.equals("TARGET") || name.equals("SCULK_SENSOR") || name.equals("CALIBRATED_SCULK_SENSOR") || name.equals("CRAFTER"))
            return REDSTONE;
        if (edible) return FOOD;
        if (block) return BLOCKS;
        return OTHER;
    }
}
