package dev.dymarket.hook;

import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.logging.Logger;

/**
 * Staff alerts through DyDiscord 1.6.0 and newer: {@code DyDiscordAPI.sendStaffAlert(String source, String text)}.
 * The method is looked up through DyDiscord's class loader, so DyMarket runs without DyDiscord and with older ones;
 * alerts then stay in game and in the console, and this hook says so once at start. Nothing DyDiscord does or throws
 * reaches the caller, because alerts are sent right after a payment.
 */
public final class DyDiscordHook {
    static final String API = "dev.dydiscord.api.DyDiscordAPI";
    static final String SOURCE = "DyMarket";

    private final Logger logger;
    private volatile Method sender;
    /** One log line per start when DyDiscord refuses or fails, so a broken bot does not fill the log. */
    private volatile boolean reported;

    public DyDiscordHook(Logger logger) {
        this.logger = logger;
    }

    /** Looks for the staff-alert method when alerts to Discord are switched on. */
    public void start(Plugin dyDiscord, boolean wanted) {
        sender = null;
        reported = false;
        if (!wanted || dyDiscord == null || !dyDiscord.isEnabled()) return;
        connect(dyDiscord.getClass().getClassLoader(), API, dyDiscord.getDescription().getVersion());
    }

    void connect(ClassLoader loader, String className, String version) {
        try {
            Method found = Class.forName(className, true, loader).getMethod("sendStaffAlert", String.class, String.class);
            if (!Modifier.isStatic(found.getModifiers()) || found.getReturnType() != boolean.class) throw new NoSuchMethodException("sendStaffAlert");
            sender = found;
            logger.info("Staff alerts are also sent to Discord through DyDiscord " + version + ".");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException missing) {
            sender = null;
            logger.info("DyDiscord " + version + " has no staff alerts for other plugins; that needs DyDiscord 1.6.0 or newer."
                    + " DyMarket alerts are shown in game and in the console only.");
        }
    }

    public boolean available() {
        return sender != null;
    }

    /** Sends an alert to the staff channel; true when DyDiscord accepted it. Never throws. */
    public boolean staffAlert(String text) {
        Method target = sender;
        if (target == null) return false;
        try {
            if (Boolean.TRUE.equals(target.invoke(null, SOURCE, text))) return true;
            report("DyDiscord did not accept a staff alert; check its staff channel setting.");
        } catch (Throwable failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            report("DyDiscord could not send a staff alert: " + cause);
        }
        return false;
    }

    private void report(String text) {
        if (reported) return;
        reported = true;
        logger.warning(text);
    }
}
