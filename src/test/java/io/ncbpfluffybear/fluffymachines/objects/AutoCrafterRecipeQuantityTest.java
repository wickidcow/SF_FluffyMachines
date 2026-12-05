package io.ncbpfluffybear.fluffymachines.objects;

import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockbukkit.mockbukkit.MockBukkit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Exercises the production handoff from an already admitted cached recipe to
 * the existing BlockMenu consumption API. The menu double records quantities
 * and ordering; native ticker tests separately cover real matching, callbacks,
 * inventory persistence and metadata behavior on the server.
 */
class AutoCrafterRecipeQuantityTest {
    private static final int[] INPUT = {19, 20, 21, 28, 29, 30, 37, 38, 39};
    private static final int[] OUTPUT = {33, 34};
    private static final Location LOCATION = new Location(null, 17, 64, -29);

    @BeforeEach
    void startServer() {
        MockBukkit.mock();
    }

    @AfterEach
    void stopServer() {
        MockBukkit.unmock();
    }

    @Test
    void exactRequiredTwoConsumesBothItemsForOneOutputAndOneEnergyDebit() throws Exception {
        Fixture fixture = new Fixture();
        fixture.ingredient(0, Material.LIGHT_BLUE_GLAZED_TERRACOTTA, 2, 2);

        fixture.craft("BUFFERED", true);

        assertEquals(0, fixture.amount(19), "A registered amount-two recipe must consume two, not one");
        fixture.assertOneCraft();
        assertEquals(List.of("fits", "consume:19:2", "push", "state:false", "charge:128"), fixture.events);
        fixture.assertTemplatesUnchanged();
    }

    @Test
    void bufferedRequiredTwoLeavesExactlyTheUnconsumedAmount() throws Exception {
        Fixture fixture = new Fixture();
        fixture.ingredient(0, Material.LIGHT_BLUE_GLAZED_TERRACOTTA, 2, 5);
        ItemStack expected = fixture.items.get(19).clone();
        expected.setAmount(3);

        fixture.craft("BUFFERED", true);

        assertEquals(3, fixture.amount(19));
        assertArrayEquals(expected.serializeAsBytes(), fixture.items.get(19).serializeAsBytes());
        fixture.assertOneCraft();
        fixture.assertTemplatesUnchanged();
    }

    @Test
    void mixedRequirementsFollowRecipeSlotsAndKeepExistingConsumptionOrder() throws Exception {
        Fixture fixture = new Fixture();
        fixture.ingredient(0, Material.LIGHT_BLUE_GLAZED_TERRACOTTA, 2, 3);
        fixture.ingredient(4, Material.ORANGE_GLAZED_TERRACOTTA, 3, 4);
        fixture.ingredient(8, Material.DIAMOND_SWORD, 1, 1);

        fixture.craft("BUFFERED", true);

        assertEquals(1, fixture.amount(19));
        assertEquals(1, fixture.amount(29));
        assertEquals(0, fixture.amount(39));
        assertEquals(List.of("fits", "consume:19:2", "consume:29:3", "consume:39:1",
                "push", "state:false", "charge:128"), fixture.events);
        fixture.assertOneCraft();
        fixture.assertTemplatesUnchanged();
    }

    @Test
    void ordinarySingleItemRecipeRetainsItsOneShotBehavior() throws Exception {
        Fixture fixture = new Fixture();
        fixture.ingredient(0, Material.ORANGE_GLAZED_TERRACOTTA, 1, 1);

        fixture.craft("SINGLE", true);

        assertEquals(0, fixture.amount(19));
        fixture.assertOneCraft();
        assertEquals(List.of("fits", "consume:19:1", "push", "state:false", "charge:128"), fixture.events);
    }

    @Test
    void anUnarmedSingleAttemptDoesNotReachFitConsumptionOutputOrEnergy() throws Exception {
        Fixture fixture = new Fixture();
        fixture.ingredient(0, Material.ORANGE_GLAZED_TERRACOTTA, 1, 1);
        fixture.ready = false;
        byte[] original = fixture.items.get(19).serializeAsBytes();

        fixture.craft("SINGLE", false);

        assertArrayEquals(original, fixture.items.get(19).serializeAsBytes());
        assertFalse(fixture.ready);
        assertEquals(384, fixture.energy);
        assertTrue(fixture.outputs.isEmpty());
        assertTrue(fixture.events.isEmpty());
        fixture.assertTemplatesUnchanged();
    }

    @Test
    void failedOutputFitLeavesEveryInputAndStateUntouched() throws Exception {
        Fixture fixture = new Fixture();
        fixture.ingredient(0, Material.LIGHT_BLUE_GLAZED_TERRACOTTA, 2, 3);
        fixture.ingredient(4, Material.ORANGE_GLAZED_TERRACOTTA, 3, 4);
        fixture.fits = false;
        byte[] first = fixture.items.get(19).serializeAsBytes();
        byte[] second = fixture.items.get(29).serializeAsBytes();

        fixture.craft("BUFFERED", true);

        assertArrayEquals(first, fixture.items.get(19).serializeAsBytes());
        assertArrayEquals(second, fixture.items.get(29).serializeAsBytes());
        assertTrue(fixture.ready);
        assertEquals(384, fixture.energy);
        assertTrue(fixture.outputs.isEmpty());
        assertEquals(List.of("fits"), fixture.events);
        fixture.assertTemplatesUnchanged();
    }

    @Test
    void anEarlierConsumptionCallbackCannotChangeALaterRequiredAmount() throws Exception {
        Fixture fixture = new Fixture();
        fixture.ingredient(0, Material.LIGHT_BLUE_GLAZED_TERRACOTTA, 2, 3);
        fixture.ingredient(4, Material.ORANGE_GLAZED_TERRACOTTA, 3, 4);
        fixture.afterConsume = (slot, amount) -> {
            if (slot == 19) fixture.recipe[4] = null;
        };

        fixture.craft("BUFFERED", true);

        assertNull(fixture.recipe[4], "The control must actually replace the shared later requirement");
        assertEquals(1, fixture.amount(19));
        assertEquals(1, fixture.amount(29));
        assertEquals(List.of("fits", "consume:19:2", "consume:29:3", "push", "state:false", "charge:128"), fixture.events);
        fixture.assertOneCraft();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aNonpositiveOccupiedRequirementRefusesBeforeAnyInputWrite(int requiredAmount) throws Exception {
        Fixture fixture = new Fixture();
        fixture.ingredient(0, Material.LIGHT_BLUE_GLAZED_TERRACOTTA, 2, 3);
        fixture.ingredient(4, Material.ORANGE_GLAZED_TERRACOTTA, 3, 4);
        // An explicit malformed provider value; real item/metadata cases use
        // native fixtures, rather than inferring native empty-stack behavior.
        ItemStack malformed = mock(ItemStack.class);
        when(malformed.getType()).thenReturn(Material.ORANGE_GLAZED_TERRACOTTA);
        when(malformed.getAmount()).thenReturn(requiredAmount);
        fixture.recipe[4] = malformed;
        byte[] first = fixture.items.get(19).serializeAsBytes();
        byte[] second = fixture.items.get(29).serializeAsBytes();

        fixture.craft("BUFFERED", true);

        assertArrayEquals(first, fixture.items.get(19).serializeAsBytes());
        assertArrayEquals(second, fixture.items.get(29).serializeAsBytes());
        assertTrue(fixture.ready);
        assertEquals(384, fixture.energy);
        assertTrue(fixture.outputs.isEmpty());
        assertTrue(fixture.events.isEmpty(), "All requirements must be captured before the first write");
    }

    private static final class Fixture {
        private final AutoCrafter crafter = mock(AutoCrafter.class, CALLS_REAL_METHODS);
        private final BlockMenu menu = mock(BlockMenu.class);
        private final SlimefunBlockData data = mock(SlimefunBlockData.class);
        private final ItemStack[] recipe = new ItemStack[9];
        private final Map<Integer, ItemStack> items = new HashMap<>();
        private final List<ItemStack> outputs = new ArrayList<>();
        private final List<String> events = new ArrayList<>();
        private final ItemStack output = tagged(Material.PAPER, 1, "result");
        private final byte[] originalOutput = output.serializeAsBytes();
        private byte[][] originalRecipe;
        private int energy = 384;
        private boolean ready = true;
        private boolean fits = true;
        private BiConsumer<Integer, Integer> afterConsume = (slot, amount) -> {};

        private Fixture() throws Exception {
            field("inputSlots").set(crafter, INPUT.clone());
            field("outputSlots").set(crafter, OUTPUT.clone());
            when(menu.getItemInSlot(anyInt())).thenAnswer(call -> items.get(call.getArgument(0)));
            when(menu.fits(any(ItemStack.class), any(int[].class))).thenAnswer(call -> {
                events.add("fits");
                assertArrayEquals(OUTPUT, (int[]) call.getRawArguments()[1]);
                return fits;
            });
            doAnswer(call -> {
                consume(call.getArgument(0), 1);
                return null;
            }).when(menu).consumeItem(anyInt());
            doAnswer(call -> {
                consume(call.getArgument(0), call.getArgument(1));
                return null;
            }).when(menu).consumeItem(anyInt(), anyInt());
            when(menu.pushItem(any(ItemStack.class), any(int[].class))).thenAnswer(call -> {
                events.add("push");
                assertArrayEquals(OUTPUT, (int[]) call.getRawArguments()[1]);
                outputs.add(((ItemStack) call.getArgument(0)).clone());
                return null;
            });
            doAnswer(call -> {
                ready = Boolean.parseBoolean(call.getArgument(1));
                events.add("state:" + ready);
                return null;
            }).when(data).setData(eq("single-craft-ready"), anyString());
            doAnswer(call -> {
                int amount = call.getArgument(1);
                energy -= amount;
                events.add("charge:" + amount);
                return null;
            }).when(crafter).removeCharge(eq(LOCATION), anyInt());
        }

        private void ingredient(int index, Material material, int required, int available) {
            recipe[index] = tagged(material, required, "slot-" + index);
            ItemStack item = recipe[index].clone();
            item.setAmount(available);
            items.put(INPUT[index], item);
        }

        private void consume(int slot, int amount) {
            events.add("consume:" + slot + ":" + amount);
            ItemStack item = items.get(slot);
            assertNotNull(item, "Empty recipe positions must never be consumed");
            assertTrue(amount > 0 && amount <= item.getAmount(), "The admitted requirement must be a whole available quantity");
            item.setAmount(item.getAmount() - amount);
            if (item.getAmount() == 0) items.remove(slot);
            afterConsume.accept(slot, amount);
        }

        private void craft(String match, boolean singleReady) throws Exception {
            originalRecipe = Arrays.stream(recipe).map(item -> item == null ? null : item.serializeAsBytes()).toArray(byte[][]::new);
            Class<?> cachedType = Class.forName(AutoCrafter.class.getName() + "$CachedRecipe");
            Class<?> matchType = Class.forName(AutoCrafter.class.getName() + "$RecipeMatch");
            Constructor<?> constructor = cachedType.getDeclaredConstructor(AutoCrafter.class,
                    ItemStack[].class, ItemStack[].class, ItemStack.class);
            constructor.setAccessible(true);
            Object cached = constructor.newInstance(crafter, recipe, recipe, output);
            Object matched = Arrays.stream(matchType.getEnumConstants()).filter(value -> value.toString().equals(match)).findFirst().orElseThrow();
            Method method = AutoCrafter.class.getDeclaredMethod("craftCachedRecipe", SlimefunBlockData.class,
                    BlockMenu.class, Location.class, cachedType, matchType, boolean.class);
            method.setAccessible(true);
            try {
                method.invoke(crafter, data, menu, LOCATION, cached, matched, singleReady);
            } catch (InvocationTargetException failure) {
                throw new AssertionError("Production cached-recipe handoff failed", failure.getCause());
            }
        }

        private int amount(int slot) {
            ItemStack item = items.get(slot);
            return item == null ? 0 : item.getAmount();
        }

        private void assertOneCraft() {
            assertEquals(1, outputs.size());
            assertArrayEquals(originalOutput, outputs.get(0).serializeAsBytes());
            assertEquals(256, energy);
            assertFalse(ready);
        }

        private void assertTemplatesUnchanged() {
            assertArrayEquals(originalOutput, output.serializeAsBytes());
            for (int i = 0; i < recipe.length; i++) {
                assertArrayEquals(originalRecipe[i], recipe[i] == null ? null : recipe[i].serializeAsBytes(),
                        "Shared recipe template changed at index " + i);
            }
        }
    }

    private static Field field(String name) throws Exception {
        Field field = AutoCrafter.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static ItemStack tagged(Material material, int amount, String owner) {
        ItemStack item = new ItemStack(material, amount);
        item.editMeta(meta -> {
            meta.displayName(Component.text("Quantity handoff " + owner));
            meta.getPersistentDataContainer().set(new NamespacedKey("quantity_test", "owner"), PersistentDataType.STRING, owner);
            meta.getPersistentDataContainer().set(new NamespacedKey("quantity_test", "ledger"), PersistentDataType.LONG, 9007199254741111L);
            meta.getPersistentDataContainer().set(new NamespacedKey("quantity_test", "bytes"), PersistentDataType.BYTE_ARRAY, new byte[] {0, -1, 3, 7});
        });
        return item;
    }
}
