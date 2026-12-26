package dev.dymarket.note;

import dev.dymarket.DyMarket;
import dev.dymarket.command.Commands;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyFormat;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The server side of banknotes: the paper item, /dymarket withdraw and the right click that redeems a note. Notes stay
 * redeemable while {@code notes.enabled} is false; the switch only stops new ones.
 */
public final class NoteModule implements Listener {
    private final DyMarket plugin;
    private final NoteService service;
    private final NamespacedKey key;
    /** Serials being redeemed now, so a double click asks storage once. */
    private final Set<String> redeeming = ConcurrentHashMap.newKeySet();
    /** True once notes may be around, so servers that never use them skip the crafter check. */
    private volatile boolean around;

    public NoteModule(DyMarket plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "note");
        this.service = new NoteService(new NoteStore(plugin.store()), plugin.economy(), plugin::currencies, System::currentTimeMillis, plugin.getLogger());
    }

    /** Registers the events and looks for notes from earlier runs. */
    public void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        try {
            // Minecraft 1.21 and newer: the crafter block does not go through PrepareItemCraftEvent.
            Class<? extends Event> crafter = Class.forName("org.bukkit.event.block.CrafterCraftEvent").asSubclass(Event.class);
            plugin.getServer().getPluginManager().registerEvent(crafter, this, EventPriority.HIGHEST, (listener, event) -> onCrafter(event), plugin, true);
        } catch (ClassNotFoundException olderServer) {
            // No crafter block on this version.
        }
        plugin.io().execute(() -> around |= service.anyUnused());
    }

    public NoteService service() {
        return service;
    }

    public boolean enabled() {
        return plugin.getConfig().getBoolean("notes.enabled", false);
    }

    // ---- withdraw -----------------------------------------------------------------------------------------------

    /** Turns money into a note. Runs on the player's thread; the amount was checked by the command. */
    public void withdraw(Player player, Currency currency, long amount) {
        if (player.getInventory().firstEmpty() < 0) {
            plugin.messages().send(player, "notes.no-room");
            return;
        }
        UUID id = player.getUniqueId();
        around = true;
        plugin.io().execute(() -> {
            NoteService.Outcome outcome = service.withdraw(id, currency, amount);
            if (!outcome.ok()) {
                if (outcome.payment() == null) Commands.reply(plugin, player, "general.storage-error");
                else Commands.failure(plugin, player, outcome.payment(), currency, Commands.money(currency, amount));
                return;
            }
            NoteService.Note note = outcome.note();
            Runnable back = () -> plugin.io().execute(() -> {
                if (service.refund(note)) Commands.reply(plugin, player, "notes.returned", Commands.money(currency, amount));
            });
            try {
                plugin.scheduler().run(player, () -> {
                    PlayerInventory inventory = player.getInventory();
                    if (!player.isOnline() || inventory.firstEmpty() < 0) {
                        back.run();
                        return;
                    }
                    inventory.addItem(item(player, note, currency));
                    // On disk before the note counts as handed over: a crash in between pays the money back instead.
                    Commands.savePlayer(plugin, player);
                    plugin.io().execute(() -> service.handed(note));
                    Map<String, String> values = Commands.money(currency, amount);
                    values.put("{balance}", CurrencyFormat.format(currency, outcome.payment().balance()));
                    plugin.messages().send(player, "notes.withdrawn", values);
                }, back);
            } catch (RuntimeException schedulerGone) {
                // The server is stopping: the note stays WAITING and is paid back when the player joins.
                plugin.getLogger().info("Banknote " + note.id() + " could not be handed over; it is paid back on the next join.");
            }
        });
    }

    @SuppressWarnings("deprecation")
    private ItemStack item(Player player, NoteService.Note note, Currency currency) {
        ItemStack paper = new ItemStack(Material.PAPER);
        ItemMeta meta = paper.getItemMeta();
        Map<String, String> values = Commands.money(currency, note.amount());
        values.put("{player}", player.getName());
        meta.setDisplayName(plugin.messages().get(player, "notes.item-name", values));
        List<String> lore = new ArrayList<>();
        for (String line : plugin.messages().getList(player, "notes.item-lore")) {
            for (Map.Entry<String, String> value : values.entrySet()) line = line.replace(value.getKey(), value.getValue());
            lore.add(line);
        }
        meta.setLore(lore);
        meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, note.id());
        paper.setItemMeta(meta);
        return paper;
    }

    /** The serial on a note item, or null for every other item. */
    private String serial(ItemStack item) {
        if (item == null || item.getType() != Material.PAPER || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    // ---- redeem -------------------------------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH)
    public void onUse(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND || event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        String serial = serial(event.getItem());
        if (serial == null) return;
        // A chest, door or button still opens with a note in the hand; sneaking pays it in there too.
        if (event.getAction() == Action.RIGHT_CLICK_BLOCK && !event.getPlayer().isSneaking() && event.getClickedBlock() != null
                && event.getClickedBlock().getType().isInteractable()) return;
        event.setCancelled(true);
        Player player = event.getPlayer();
        if (!redeeming.add(serial)) return;
        plugin.io().execute(() -> {
            NoteService.Outcome outcome;
            try {
                outcome = service.redeem(serial, player.getUniqueId());
            } finally {
                redeeming.remove(serial);
            }
            // Paid first, removed second: a note left over after a crash is worth nothing, because its serial is used.
            if (outcome.ok() || outcome.result() == NoteService.Result.USED) plugin.scheduler().run(player, () -> remove(player, serial));
            answer(player, outcome);
        });
    }

    private void answer(Player player, NoteService.Outcome outcome) {
        Currency currency = outcome.note() == null ? null : plugin.currencies().get(outcome.note().currency());
        switch (outcome.result()) {
            case OK -> {
                Map<String, String> values = Commands.money(currency, outcome.note().amount());
                values.put("{balance}", CurrencyFormat.format(currency, outcome.payment().balance()));
                Commands.reply(plugin, player, "notes.redeemed", values);
            }
            case USED -> Commands.reply(plugin, player, "notes.used");
            case UNKNOWN -> Commands.reply(plugin, player, "notes.unknown");
            case REFUSED -> Commands.failure(plugin, player, outcome.payment(), currency, Commands.money(currency, outcome.note().amount()));
            case UNKNOWN_CURRENCY -> Commands.reply(plugin, player, "general.unknown-currency", Commands.values("{currency}", outcome.note().currency(),
                    "{currencies}", String.join(", ", plugin.currencies().ids())));
            default -> Commands.reply(plugin, player, "general.storage-error");
        }
    }

    private void remove(Player player, String serial) {
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            ItemStack item = inventory.getItem(slot);
            if (serial.equals(serial(item))) inventory.setItem(slot, null);
        }
    }

    /** A note is paper; crafting with it would destroy the money. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCraft(PrepareItemCraftEvent event) {
        for (ItemStack item : event.getInventory().getMatrix()) {
            if (serial(item) == null) continue;
            event.getInventory().setResult(null);
            return;
        }
    }

    private void onCrafter(Event event) {
        if (!around || !(event instanceof BlockEvent block) || !(event instanceof Cancellable crafting)) return;
        if (!(block.getBlock().getState() instanceof InventoryHolder crafter)) return;
        for (ItemStack item : crafter.getInventory().getContents()) if (serial(item) != null) crafting.setCancelled(true);
    }

    /** Pays back notes that a stop or crash kept from the player. Runs on DyMarket-IO after a join. */
    public void joined(UUID id) {
        for (NoteService.Note note : service.refundWaiting(id)) {
            Currency currency = plugin.currencies().get(note.currency());
            Player player = Bukkit.getPlayer(id);
            if (player != null && currency != null) Commands.reply(plugin, player, "notes.returned", Commands.money(currency, note.amount()));
        }
    }
}
