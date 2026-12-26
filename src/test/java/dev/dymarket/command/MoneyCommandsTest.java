package dev.dymarket.command;

import dev.dymarket.DyMarket;
import dev.dymarket.TestMoney;
import dev.dymarket.economy.Cooldowns;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyRegistry;
import dev.dymarket.economy.EconomyService;
import dev.dymarket.economy.PayRequests;
import dev.dymarket.economy.RateLimiter;
import dev.dymarket.economy.VaultProvider;
import dev.dymarket.lang.MessageService;
import dev.dymarket.scheduler.Scheduler;
import dev.dymarket.storage.IoThread;
import dev.dymarket.storage.SqliteStore;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** /pay, /pay request, /pay accept and the Vault calls of other plugins, with the real economy behind them. */
class MoneyCommandsTest {
    static final Currency MONEY = new Currency("money", "Money", "Money", "$", false, 2, Locale.US, 0, 100_000, true, true, "internal");
    static final Logger LOGGER = Logger.getLogger("money-commands-test");

    @TempDir File folder;
    SqliteStore store;
    IoThread io;
    EconomyService economy;
    Object previousServer;
    final Server server = mock(Server.class);
    final DyMarket plugin = mock(DyMarket.class);
    final MessageService messages = mock(MessageService.class);
    final PayRequests requests = new PayRequests();
    final YamlConfiguration config = new YamlConfiguration();
    final Player alice = player("Alice"), bob = player("Bob");
    final PayCommand pay = new PayCommand(plugin);

    @BeforeEach void open() throws Exception {
        LOGGER.setLevel(Level.OFF);
        store = new SqliteStore(new File(folder, "data.db"), LOGGER);
        store.open();
        io = new IoThread(LOGGER);
        CurrencyRegistry currencies = new CurrencyRegistry(List.of(MONEY));
        economy = new EconomyService(store, io, currencies, LOGGER);
        Scheduler scheduler = mock(Scheduler.class);
        when(scheduler.run(any(Entity.class), any(Runnable.class))).thenAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        });
        Set<UUID> blocked = ConcurrentHashMap.newKeySet();
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(LOGGER);
        when(plugin.messages()).thenReturn(messages);
        when(plugin.currencies()).thenReturn(currencies);
        when(plugin.economy()).thenReturn(economy);
        when(plugin.store()).thenReturn(store);
        when(plugin.io()).thenReturn(io);
        when(plugin.scheduler()).thenReturn(scheduler);
        when(plugin.payRequests()).thenReturn(requests);
        when(plugin.payBlocked()).thenReturn(blocked);
        when(plugin.rateLimiter()).thenReturn(new RateLimiter());
        when(plugin.cooldowns()).thenReturn(new Cooldowns());
        doReturn(List.of(alice, bob)).when(server).getOnlinePlayers();
        for (Player player : List.of(alice, bob)) {
            String name = player.getName();
            UUID id = player.getUniqueId();
            when(server.getPlayerExact(name)).thenReturn(player);
            when(server.getPlayer(id)).thenReturn(player);
        }
        previousServer = server(server);
        economy.set(alice.getUniqueId(), MONEY, 10_000, null);
        economy.set(bob.getUniqueId(), MONEY, 500, null);
        assertTrue(economy.flush());
    }

    @AfterEach void close() throws Exception {
        io.shutdown(() -> { economy.close(); store.close(); });
        server(previousServer);
    }

    private static Object server(Object replacement) throws Exception {
        Field field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        Object before = field.get(null);
        field.set(null, replacement);
        return before;
    }

    private static Player player(String name) {
        Player player = mock(Player.class);
        when(player.getName()).thenReturn(name);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.isOnline()).thenReturn(true);
        when(player.canSee(any(Player.class))).thenReturn(true);
        when(player.hasPermission(anyString())).thenAnswer(call -> !call.<String>getArgument(0).startsWith("dymarket.bypass"));
        return player;
    }

    private void pay(Player player, String... args) throws Exception {
        pay.onCommand(player, null, "pay", args);
        io.call(() -> null);
    }

    private long balance(Player player) { return economy.balance(player.getUniqueId(), MONEY); }

    private void told(Player player, String key) { verify(messages, atLeastOnce()).send(eq(player), eq(key), any()); }

    @Test void payMovesTheMoneyAndRefusesWhatIsNotThere() throws Exception {
        pay(alice, "Bob", "25");
        assertEquals(7_500, balance(alice));
        assertEquals(3_000, balance(bob));
        told(alice, "pay.sent");
        told(bob, "pay.received");
        pay(alice, "Bob", "75.01");
        assertEquals(7_500, balance(alice));
        assertEquals(3_000, balance(bob));
        told(alice, "economy.insufficient-funds");
        pay(alice, "Alice", "1");
        pay(alice, "Bob", "-5");
        pay(alice, "Bob", "NaN");
        assertEquals(7_500, balance(alice));
    }

    @Test void aRequestPaysOnlyAfterTheAcceptAndOnlyOnce() throws Exception {
        pay(bob, "request", "Alice", "40");
        told(alice, "pay.request-received");
        assertEquals(10_000, balance(alice), "asking moves nothing");
        pay(alice, "accept", "Bob");
        assertEquals(6_000, balance(alice));
        assertEquals(4_500, balance(bob));
        pay(alice, "accept", "Bob");
        assertEquals(6_000, balance(alice), "answered once");
        verify(messages).send(alice, "pay.request-none");
    }

    @Test void anAcceptThatCannotBePaidKeepsTheRequest() throws Exception {
        pay(bob, "request", "Alice", "150");
        pay(alice, "accept");
        assertEquals(10_000, balance(alice));
        assertEquals(500, balance(bob));
        told(alice, "economy.insufficient-funds");
        economy.deposit(alice.getUniqueId(), MONEY, 10_000, dev.dymarket.economy.TransactionKind.GIVE, null);
        pay(alice, "accept");
        assertEquals(5_000, balance(alice));
        assertEquals(15_500, balance(bob));
    }

    @Test void aDeniedOrBlockedRequestMovesNothing() throws Exception {
        pay(bob, "request", "Alice", "40");
        pay(alice, "deny");
        told(bob, "pay.request-refused");
        pay(alice, "accept");
        assertEquals(10_000, balance(alice));
        plugin.payBlocked().add(alice.getUniqueId());
        pay(bob, "request", "Alice", "40");
        told(bob, "pay.request-blocked");
        assertTrue(requests.waiting(alice.getUniqueId()).isEmpty());
    }

    @Test void otherPluginsPayThroughVaultExactly() throws Exception {
        VaultProvider vault = new VaultProvider(plugin);
        OfflinePlayer player = alice;
        assertTrue(vault.withdrawPlayer(player, 30.25).transactionSuccess());
        assertEquals(6_975, balance(alice));
        assertTrue(vault.depositPlayer(player, 0.25).transactionSuccess());
        assertEquals(70.0, vault.getBalance(player));
        for (EconomyResponse refused : List.of(vault.withdrawPlayer(player, 70.01), vault.depositPlayer(player, 5_000), vault.withdrawPlayer(player, -1),
                vault.depositPlayer(player, Double.NaN), vault.depositPlayer(player, Double.POSITIVE_INFINITY), vault.depositPlayer(player, 1e300)))
            assertFalse(refused.transactionSuccess(), refused.errorMessage);
        assertEquals(7_000, balance(alice), "a refused call changes nothing");
        assertTrue(economy.flush());
        assertEquals(7_500, TestMoney.accounts(folder, "money"), "Alice 70.00 and Bob 5.00 on disk");
    }
}
