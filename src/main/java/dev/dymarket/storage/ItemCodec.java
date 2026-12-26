package dev.dymarket.storage;

import org.bukkit.inventory.ItemStack;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;

/**
 * Turns items into bytes for the database and back. Paper's {@code serializeAsBytes} is used when the server has
 * it: the bytes carry Minecraft's data version, and a newer server converts them when they are read. Other servers
 * use Bukkit object streams. The first byte names the format, so a database moved between server types still reads.
 *
 * <p>An item that cannot be read always ends in an {@link IOException}. Callers keep the stored bytes then, because
 * a later server version may read them again.
 */
public final class ItemCodec {
    public static final byte PAPER = 1;
    public static final byte BUKKIT = 2;

    private static final MethodHandle SERIALIZE;
    private static final MethodHandle DESERIALIZE;

    static {
        MethodHandle serialize = null, deserialize = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            serialize = lookup.findVirtual(ItemStack.class, "serializeAsBytes", MethodType.methodType(byte[].class));
            deserialize = lookup.findStatic(ItemStack.class, "deserializeBytes", MethodType.methodType(ItemStack.class, byte[].class));
        } catch (ReflectiveOperationException | LinkageError missing) {
            // Spigot: Bukkit object streams only.
        }
        SERIALIZE = serialize;
        DESERIALIZE = deserialize;
    }

    /** Bukkit's object streams, in their own class so a server that drops them only loses this format. */
    private static final class Streams {
        static byte[] write(ItemStack item) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (BukkitObjectOutputStream output = new BukkitObjectOutputStream(bytes)) {
                output.writeObject(item);
            }
            return bytes.toByteArray();
        }

        static Object read(byte[] body) throws IOException, ClassNotFoundException {
            try (BukkitObjectInputStream input = new BukkitObjectInputStream(new ByteArrayInputStream(body))) {
                return input.readObject();
            }
        }
    }

    private ItemCodec() {
    }

    public static boolean paperFormat() {
        return SERIALIZE != null && DESERIALIZE != null;
    }

    public static byte[] encode(ItemStack item) throws IOException {
        byte[] body;
        byte format = paperFormat() ? PAPER : BUKKIT;
        try {
            body = format == PAPER ? (byte[]) SERIALIZE.invoke(item) : Streams.write(item);
        } catch (Throwable failure) {
            throw new IOException("Could not serialize " + item.getType(), failure);
        }
        byte[] out = new byte[body.length + 1];
        out[0] = format;
        System.arraycopy(body, 0, out, 1, body.length);
        return out;
    }

    public static ItemStack decode(byte[] data) throws IOException {
        if (data == null || data.length < 2) throw new IOException("Empty item data");
        if (data[0] != PAPER && data[0] != BUKKIT) throw new IOException("Unknown item format " + data[0]);
        if (data[0] == PAPER && DESERIALIZE == null)
            throw new IOException("This item was saved on Paper and needs a Paper-based server to load");
        byte[] body = Arrays.copyOfRange(data, 1, data.length);
        Object item;
        try {
            item = data[0] == PAPER ? (ItemStack) DESERIALIZE.invoke(body) : Streams.read(body);
        } catch (Throwable failure) {
            throw new IOException("Could not read a stored item: " + failure.getMessage(), failure);
        }
        return checked(item);
    }

    /**
     * A server that does not know an item any more may answer with nothing, air or an empty stack instead of an
     * error. Handing that out and deleting the stored bytes would lose the item, so it counts as unreadable.
     */
    static ItemStack checked(Object item) throws IOException {
        if (!(item instanceof ItemStack stack)) throw new IOException("The stored item is empty on this server version");
        String type = stack.getType() == null ? "AIR" : stack.getType().name();
        if (type.equals("AIR") || type.equals("CAVE_AIR") || type.equals("VOID_AIR") || stack.getAmount() <= 0)
            throw new IOException("The stored item is unknown to this server version");
        return stack;
    }
}
