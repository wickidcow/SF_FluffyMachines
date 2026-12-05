package io.ncbpfluffybear.fluffymachines.machines;

import com.xzavier0722.mc.plugin.slimefun4.storage.controller.ASlimefunDataContainer;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.core.attributes.Rechargeable;
import io.github.thebusybiscuit.slimefun4.core.handlers.BlockPlaceHandler;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import me.mrCookieSlime.Slimefun.Objects.SlimefunItem.abstractItems.AContainer;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.inventory.ItemStack;

import javax.annotation.Nonnull;

public class AdvancedChargingBench extends AContainer {

    public static final int CAPACITY = 128;
    public static final int ENERGY_CONSUMPTION = 10;
    public static final int CHARGE = 5;
    // Older cores have no location-aware capacity API. Keep their high-tier
    // refill bridge, but never consult it from the physical-location hooks.
    private int legacyTier = 0;

    public AdvancedChargingBench(ItemGroup category, SlimefunItemStack item, RecipeType recipeType, ItemStack[] recipe) {
        super(category, item, recipeType, recipe);
        addItemHandler(onPlace());
    }

    private BlockPlaceHandler onPlace() {
        return new BlockPlaceHandler(true) {
            @Override
            public void onPlayerPlace(@Nonnull BlockPlaceEvent e) {
                Block b = e.getBlockPlaced();
                StorageCacheUtils.setData(b.getLocation(), "tier", "0");
            }
        };
    }

    @Override
    protected void tick(Block b) {
        final Location location = b.getLocation();
        final int blockTier = readTier(StorageCacheUtils.getBlock(location));
        if (blockTier < 0) {
            return;
        }
        // Publish before admission only for the old no-argument API. Such cores
        // still cannot allocate independent capacities to mixed-tier benches.
        // Modern capacity, admission and payment use this block's own tier.
        legacyTier = blockTier;
        final long energyCost = (long) ENERGY_CONSUMPTION * (blockTier + 1);
        if (getChargeLong(location) < energyCost) {
            return;
        }

        BlockMenu inv = StorageCacheUtils.getMenu(location);
        if (inv == null) {
            return;
        }

        for (int slot : getInputSlots()) {
            ItemStack item = inv.getItemInSlot(slot);

            if (charge(b, inv, slot, item, blockTier, energyCost)) {
                return;
            }
        }
    }

    private static int readTier(ASlimefunDataContainer data) {
        if (data == null || !data.isDataLoaded() || data.isPendingRemove()) {
            return -1;
        }
        try {
            int blockTier = Integer.parseInt(data.getData("tier"));
            return blockTier >= 0 && blockTier <= 100 ? blockTier : -1;
        } catch (NumberFormatException unreadableTier) {
            // Refuse unavailable or invalid tiers without rewriting saved data.
            return -1;
        }
    }

    private boolean charge(Block b, BlockMenu inv, int slot, ItemStack item, int tier, long energyCost) {
        SlimefunItem sfItem = SlimefunItem.getByItem(item);

        if (sfItem instanceof Rechargeable) {
            float charge = CHARGE + CHARGE * tier;

            if (((Rechargeable) sfItem).addItemCharge(item, charge)) {
                removeCharge(b.getLocation(), energyCost);
            } else if (inv.fits(item, getOutputSlots())) {
                inv.pushItem(item, getOutputSlots());
                inv.replaceExistingItem(slot, null);
            }

            return true;
        } else if (sfItem != null && inv.fits(item, getOutputSlots())) {
            inv.pushItem(item, getOutputSlots());
            inv.replaceExistingItem(slot, null);
        }

        return false;
    }

    @Override
    public ItemStack getProgressBar() {
        return null;
    }

    @Override
    public int getCapacity() {
        return CAPACITY + CAPACITY * legacyTier;
    }

    /**
     * Capacity of this physical bench, independent of the last bench to tick.
     * The core supplies this location's loaded container; no secondary lookup
     * or shared compatibility tier participates in the result.
     *
     * <p>No Override annotation: the same addon source also compiles against
     * older cores, which continue to use the no-argument compatibility bridge.
     */
    public long getCapacityLong(@Nonnull Location location, @Nonnull ASlimefunDataContainer data) {
        int blockTier = readTier(data);
        return blockTier < 0 ? 0L : (long) CAPACITY * (blockTier + 1);
    }

    /**
     * Invalid, unloaded or removed benches cannot expose or accept stored charge
     * through the location-aware core API. Historical data remains untouched.
     */
    public boolean isChargeable(@Nonnull Location location, @Nonnull ASlimefunDataContainer data) {
        return getCapacityLong(location, data) > 0;
    }

    @Override
    public int getEnergyConsumption() {
        return ENERGY_CONSUMPTION + ENERGY_CONSUMPTION * legacyTier;
    }

    @Override
    public int getSpeed() {
        return 1;
    }

    @Nonnull
    @Override
    public String getMachineIdentifier() {
        return "ADVANCED_CHARGING_BENCH";
    }
}
