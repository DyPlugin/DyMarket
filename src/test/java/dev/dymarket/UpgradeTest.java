package dev.dymarket;

import dev.dymarket.auction.AuctionStore;
import dev.dymarket.auction.CollectEntry;
import dev.dymarket.economy.Transaction;
import dev.dymarket.estate.EstateListing;
import dev.dymarket.estate.EstateStore;
import dev.dymarket.estate.Lease;
import dev.dymarket.lang.Language;
import dev.dymarket.note.NoteService;
import dev.dymarket.note.NoteStore;
import dev.dymarket.storage.SqliteStore;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** From each release that shipped to 1.0.0. The files under schemas/ and config/ are taken from the release tags. */
class UpgradeTest {
    static final UUID ALICE = UUID.randomUUID(), BOB = UUID.randomUUID();
    static final Logger LOGGER = Logger.getLogger("upgrade-test");

    @TempDir File folder;

    private static YamlConfiguration yaml(String name) {
        InputStream stream = UpgradeTest.class.getClassLoader().getResourceAsStream(name);
        assertNotNull(stream, name);
        return YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
    }

    /** A data.db as the given release left it, with something in every table. */
    private File database(String version) throws Exception {
        File file = new File(folder, "data.db");
        String schema = new String(Objects.requireNonNull(getClass().getClassLoader().getResourceAsStream("schemas/" + version + ".sql"))
                .readAllBytes(), StandardCharsets.UTF_8);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath()); Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            for (String sql : schema.split(";\\n")) if (!sql.isBlank()) statement.execute(sql);
            statement.execute("INSERT INTO accounts VALUES('" + ALICE + "', 'Alice', 'money', 12345, 1), ('" + ALICE + "', 'Alice', 'credits', 7, 1)");
            statement.execute("INSERT INTO transactions VALUES('41', 1000, 'PAY', 'money', '" + ALICE + "', '" + BOB + "', 500, 12345, 500, NULL, 'order-1', NULL)");
            statement.execute("INSERT INTO auction_listings(id, seller, seller_name, item, amount, price, currency, created, expires, status, tax)"
                    + " VALUES('7', '" + ALICE + "', 'Alice', X'01020304', 3, 900, 'money', 1, 99, 'ACTIVE', 500)");
            statement.execute("INSERT INTO collect_box(owner, item, reason, ts) VALUES('" + BOB + "', X'0109', 'EXPIRED', 5)");
            statement.execute("INSERT INTO players(uuid, name, language, last_seen) VALUES('" + ALICE + "', 'Alice', 'tr', 1234)");
            statement.execute("INSERT INTO notices(player, message, args, ts) VALUES('" + ALICE + "', 'auction.expired', '', 5)");
            statement.execute("INSERT INTO estate_listings(id, owner, owner_name, world, chunks, type, price, currency, days, created, expires, status, tax)"
                    + " VALUES('3', '" + ALICE + "', 'Alice', 'world', '0,0;1,0', 'RENT', 700, 'money', 7, 1, 0, 'LEASED', 250)");
            statement.execute("INSERT INTO estate_leases(id, listing_id, owner, owner_name, tenant, tenant_name, world, chunks, price, currency, days, started,"
                    + " paid_until, autorenew, status, tax, evicted) VALUES('4', '3', '" + ALICE + "', 'Alice', '" + BOB + "', 'Bob', 'world', '0,0;1,0', 700,"
                    + " 'money', 7, 1, 5000, 1, 'ACTIVE', 250, 0)");
        }
        return file;
    }

    @ParameterizedTest @ValueSource(strings = {"1.0.0-BETA", "1.1.0-BETA", "1.2.0-BETA"})
    void dataOfEveryShippedVersionUpgradesInPlace(String version) throws Exception {
        File file = database(version);
        File backups = new File(folder, "backups");
        SqliteStore.backup(file, backups, LocalDate.of(2026, 12, 26), 7);
        String copy = version.equals("1.2.0-BETA") ? "data-schema-2.db" : "data-schema-1.db";
        assertTrue(new File(backups, copy).isFile(), "a copy from before the upgrade is kept");

        for (int start = 0; start < 2; start++) {
            SqliteStore store = new SqliteStore(file, LOGGER);
            store.open();
            try {
                assertEquals(3, store.schemaVersion());
                assertEquals(Map.of("money", 12_345L, "credits", 7L), store.loadAccount(ALICE).balances());
                Transaction paid = store.transaction("41");
                assertEquals(500, paid.amount());
                assertTrue(store.externalIdExists("order-1"), "a web store order is still known");
                assertEquals(41, store.maxTransactionId());
                assertEquals("tr", store.player(ALICE).language());
                assertFalse(store.player(ALICE).payBlocked());
                assertEquals(1, store.notices(ALICE).size());

                AuctionStore auction = new AuctionStore(store, LOGGER);
                auction.prepare();
                assertEquals(900, auction.loadActive().get(0).price());
                assertArrayEquals(new byte[] {1, 2, 3, 4}, auction.loadActive().get(0).item());
                CollectEntry box = auction.collectBox(BOB).get(0);
                assertArrayEquals(new byte[] {1, 9}, box.item());
                assertFalse(box.relistable(), "older entries have no price");

                EstateStore estate = new EstateStore(store, LOGGER);
                estate.prepare();
                assertEquals(EstateListing.Status.LEASED, estate.loadListings().get(0).status());
                Lease lease = estate.loadLeases().get(0);
                assertEquals(BOB, lease.tenant());
                assertEquals(5_000, lease.paidUntil());
                assertTrue(estate.deals().isEmpty());

                NoteStore notes = new NoteStore(store);
                if (start == 0) notes.insert(new NoteService.Note("abc", ALICE, "money", 5, 1, NoteService.Status.WAITING));
                assertEquals(5, notes.outstanding("money"));
            } finally {
                store.close();
            }
        }
    }

    /** What the plugin does with a message file on start: add new keys, then replace texts that are still an old stock text. */
    private static void upgrade(YamlConfiguration file, Language language) {
        YamlConfiguration defaults = yaml(language.fileName());
        DyMarket.copyMissing(defaults, file, null);
        for (String version : DyMarket.LEGACY_VERSIONS)
            DyMarket.copyMissing(defaults, file, yaml("legacy/" + language.fileName().replace(".yml", "-" + version + ".yml")));
    }

    @Test void uneditedMessageFilesOfEveryOldVersionBecomeTheNewOnes() {
        for (Language language : Language.values()) for (String version : List.of("1.0.0-BETA", "1.1.0-BETA", "1.2.0-BETA")) {
            YamlConfiguration file = yaml("legacy/" + language.fileName().replace(".yml", "-" + version + ".yml"));
            upgrade(file, language);
            YamlConfiguration defaults = yaml(language.fileName());
            for (String key : defaults.getKeys(true))
                if (!defaults.isConfigurationSection(key)) assertEquals(defaults.get(key), file.get(key), language + " " + version + " " + key);
        }
    }

    @Test void editedTextsStay() {
        YamlConfiguration file = yaml("legacy/messages_en-1.2.0-BETA.yml");
        file.set("pay.toggled-off", "&cMy own text {command}");
        upgrade(file, Language.values()[0]);
        assertEquals("&cMy own text {command}", file.getString("pay.toggled-off"));
        assertTrue(file.isString("pay.request-sent"), "new texts are added");
    }

    /** 1.0.0 is a lower number than 1.2.0-BETA. No step compares the two, so nothing is skipped as a downgrade. */
    @Test void theConfigOf120BetaGetsTheNewSettingsAndKeepsItsValues() {
        YamlConfiguration old = yaml("config/config-1.2.0-BETA.yml"), defaults = yaml("config.yml");
        old.set("auction.tax-percent", 12.5);
        old.set("currencies.gems.name", "Gem");
        Map<String, Object> before = old.getValues(true);
        assertTrue(DyMarket.copyMissing(defaults, old, null));
        before.forEach((key, value) -> {
            if (!old.isConfigurationSection(key)) assertEquals(value, old.get(key), key);
        });
        assertFalse(old.getBoolean("notes.enabled", true));
        assertFalse(old.getBoolean("auction.check-containers", true));
        assertTrue(old.getBoolean("pay.requests.enabled"));
        assertEquals(120, old.getInt("pay.requests.expire-seconds"));
        assertTrue(old.getBoolean("auction.relist.enabled"));
        assertTrue(old.getBoolean("auction.gui.preview-containers"));
        assertTrue(old.getBoolean("economy-report.enabled"));
        old.set("currencies.gems", null);
        assertDoesNotThrow(() -> ConfigValidator.validate(old));
    }
}
