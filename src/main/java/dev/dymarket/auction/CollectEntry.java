package dev.dymarket.auction;

import java.util.UUID;

/**
 * An item waiting in a player's collection box: expired, cancelled or removed listings and undelivered purchases.
 * {@code price} (minor units of {@code currency}) is what it was listed for, 0 when it was not the owner's listing.
 */
public record CollectEntry(long id, UUID owner, byte[] item, String reason, long timestamp, long price, String currency) {
    public CollectEntry(long id, UUID owner, byte[] item, String reason, long timestamp) {
        this(id, owner, item, reason, timestamp, 0, null);
    }

    /** True for an item the owner had on sale and can list again at the same price. */
    public boolean relistable() {
        return price > 0 && currency != null && (reason.equals(EXPIRED) || reason.equals(CANCELLED));
    }

    public static final String EXPIRED = "EXPIRED";
    public static final String CANCELLED = "CANCELLED";
    public static final String REMOVED = "REMOVED";
    public static final String FULL_INVENTORY = "FULL_INVENTORY";
    /** A purchase whose buyer left before the item could be handed over. */
    public static final String PURCHASE = "PURCHASE";
}
