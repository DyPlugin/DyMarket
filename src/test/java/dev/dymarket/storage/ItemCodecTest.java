package dev.dymarket.storage;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Whatever cannot be read must end in an IOException, because callers keep the stored bytes then. */
class ItemCodecTest {
    private static ItemStack stack(Material material, int amount) {
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(material);
        when(stack.getAmount()).thenReturn(amount);
        return stack;
    }

    @Test void damagedBytesAndUnknownFormatsAreErrors() {
        assertThrows(IOException.class, () -> ItemCodec.decode(null));
        assertThrows(IOException.class, () -> ItemCodec.decode(new byte[] {ItemCodec.PAPER}));
        assertThrows(IOException.class, () -> ItemCodec.decode(new byte[] {9, 1, 2, 3}), "a format of a later version");
        assertThrows(IOException.class, () -> ItemCodec.decode(new byte[] {ItemCodec.PAPER, 1, 2, 3}));
        assertThrows(IOException.class, () -> ItemCodec.decode(new byte[] {ItemCodec.BUKKIT, 1, 2, 3}));
    }

    @Test void anItemTheServerNoLongerKnowsIsAnErrorAndNotAnEmptyItem() throws IOException {
        assertThrows(IOException.class, () -> ItemCodec.checked(null));
        assertThrows(IOException.class, () -> ItemCodec.checked("text"));
        ItemStack air = stack(Material.AIR, 1), empty = stack(Material.DIAMOND, 0), real = stack(Material.DIAMOND, 3);
        assertThrows(IOException.class, () -> ItemCodec.checked(air));
        assertThrows(IOException.class, () -> ItemCodec.checked(empty));
        assertSame(real, ItemCodec.checked(real));
    }
}
