package dev.dymarket.hook;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** The staff alert of DyDiscord 1.6.0, stood in for by small classes with the same method. */
class DyDiscordHookTest {
    static final List<String> SENT = new ArrayList<>();

    public static final class Present {
        public static boolean sendStaffAlert(String source, String text) {
            SENT.add(source + ": " + text);
            return true;
        }
    }

    public static final class Refusing {
        public static boolean sendStaffAlert(String source, String text) { return false; }
    }

    public static final class Throwing {
        public static boolean sendStaffAlert(String source, String text) { throw new IllegalStateException("bot offline"); }
    }

    public static final class Failing {
        public static boolean sendStaffAlert(String source, String text) { throw new NoClassDefFoundError("net/dv8tion/jda"); }
    }

    /** DyDiscord 1.5.0: the class is there, the method is not. */
    public static final class Older { }

    final List<String> log = new ArrayList<>();
    DyDiscordHook hook;

    @BeforeEach void setUp() {
        SENT.clear();
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord line) { log.add(line.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        hook = new DyDiscordHook(logger);
    }

    private void connect(Class<?> api, String version) {
        hook.connect(getClass().getClassLoader(), api.getName(), version);
    }

    @Test void theNamesMatchDyDiscord() {
        assertEquals("dev.dydiscord.api.DyDiscordAPI", DyDiscordHook.API);
        assertEquals("DyMarket", DyDiscordHook.SOURCE);
    }

    @Test void presentSendsWithTheSourceName() {
        connect(Present.class, "1.6.0");
        assertTrue(hook.available());
        assertTrue(hook.staffAlert("Alice sent $200,000.00 to Bob"));
        assertEquals(List.of("DyMarket: Alice sent $200,000.00 to Bob"), SENT);
    }

    @Test void missingKeepsTheOtherAlertsAndNamesTheVersion() {
        connect(Older.class, "1.5.0");
        assertFalse(hook.available());
        assertFalse(hook.staffAlert("text"));
        assertTrue(log.get(0).contains("DyDiscord 1.5.0") && log.get(0).contains("DyDiscord 1.6.0 or newer"), log.toString());
        hook.connect(getClass().getClassLoader(), "dev.dydiscord.api.NotThere", "1.0.0");
        assertFalse(hook.available(), "the class is missing too");
        hook.start(null, true);
        assertFalse(hook.available(), "DyDiscord is not installed");
    }

    @Test void falseIsReportedOnce() {
        connect(Refusing.class, "1.6.0");
        assertFalse(hook.staffAlert("one"));
        assertFalse(hook.staffAlert("two"));
        assertEquals(2, log.size(), "one line for the start, one for the refusal: " + log);
    }

    @Test void anExceptionNeverComesOut() {
        connect(Throwing.class, "1.6.0");
        assertFalse(assertDoesNotThrow(() -> hook.staffAlert("text")));
        connect(Failing.class, "1.6.0");
        assertFalse(assertDoesNotThrow(() -> hook.staffAlert("text")));
        assertTrue(log.stream().anyMatch(line -> line.contains("bot offline")), log.toString());
    }
}
