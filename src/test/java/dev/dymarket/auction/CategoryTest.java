package dev.dymarket.auction;

import dev.dymarket.economy.Currency;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/** The category filter of the auction window and the listing fee. */
class CategoryTest {
    static final Currency MONEY = new Currency("money", "Money", "Money", "$", false, 2, Locale.US, 0, 100_000_000, true, true, "internal");

    @Test void materialsFallIntoTheirGroups() {
        assertEquals(Category.COMBAT, Category.of("DIAMOND_SWORD", false, false));
        assertEquals(Category.COMBAT, Category.of("netherite_chestplate", false, false), "case does not matter");
        assertEquals(Category.COMBAT, Category.of("BOW", false, false));
        assertEquals(Category.TOOLS, Category.of("IRON_PICKAXE", false, false));
        assertEquals(Category.TOOLS, Category.of("WATER_BUCKET", false, false));
        assertEquals(Category.POTIONS, Category.of("SPLASH_POTION", false, false));
        assertEquals(Category.BOOKS, Category.of("ENCHANTED_BOOK", false, false));
        assertEquals(Category.REDSTONE, Category.of("STICKY_PISTON", true, false));
        assertEquals(Category.REDSTONE, Category.of("REDSTONE", false, false));
        assertEquals(Category.FOOD, Category.of("COOKED_BEEF", false, true));
        assertEquals(Category.BLOCKS, Category.of("STONE", true, false));
        assertEquals(Category.OTHER, Category.of("DIAMOND", false, false));
        assertEquals(Category.OTHER, Category.of(null, false, false));
    }

    @Test void filterCyclesAndParses() {
        assertTrue(Category.ALL.shows(Category.FOOD));
        assertTrue(Category.FOOD.shows(Category.FOOD));
        assertFalse(Category.FOOD.shows(Category.BLOCKS));
        assertEquals(Category.BLOCKS, Category.ALL.next());
        assertEquals(Category.ALL, Category.OTHER.next(), "wraps around");
        assertEquals(Category.OTHER, Category.ALL.previous());
        assertEquals("potions", Category.POTIONS.key());
        assertEquals(Category.POTIONS, Category.parse(" Potions "));
        assertEquals(Category.ALL, Category.parse("nonsense"));
        assertEquals(Category.ALL, Category.parse(null));
    }

    @Test void listingFeeAddsFlatAndPercent() {
        assertEquals(0, AuctionModule.fee(MONEY, 10_000, 0, 0), "off by default");
        assertEquals(250, AuctionModule.fee(MONEY, 10_000, 2.5, 0), "flat 2.50");
        assertEquals(500, AuctionModule.fee(MONEY, 10_000, 0, 5), "5% of 100.00");
        assertEquals(750, AuctionModule.fee(MONEY, 10_000, 2.5, 5));
        assertEquals(3, AuctionModule.fee(MONEY, 99, 0, 3.5), "rounded down");
        assertEquals(0, AuctionModule.fee(MONEY, 10_000, -1, -1), "negative values do nothing");
    }

    @Test void newerItemsHaveACategory() {
        assertEquals(Category.POTIONS, Category.of("TIPPED_ARROW", false, false));
        assertEquals(Category.COMBAT, Category.of("ARROW", false, false));
        assertEquals(Category.COMBAT, Category.of("IRON_SPEAR", false, false));
        assertEquals(Category.COMBAT, Category.of("COPPER_NAUTILUS_ARMOR", false, false));
        assertEquals(Category.COMBAT, Category.of("WOLF_ARMOR", false, false));
        assertEquals(Category.COMBAT, Category.of("WIND_CHARGE", false, false));
        assertEquals(Category.TOOLS, Category.of("WHITE_HARNESS", false, false));
        assertEquals(Category.TOOLS, Category.of("SADDLE", false, false));
    }
}
