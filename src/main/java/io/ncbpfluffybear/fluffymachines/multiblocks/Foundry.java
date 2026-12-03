package io.ncbpfluffybear.fluffymachines.multiblocks;

import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.core.multiblocks.MultiBlockMachine;
import io.github.thebusybiscuit.slimefun4.utils.SlimefunUtils;
import io.ncbpfluffybear.fluffymachines.FluffyMachines;
import io.ncbpfluffybear.fluffymachines.multiblocks.components.SuperheatedFurnace;
import io.ncbpfluffybear.fluffymachines.utils.FluffyItems;
import io.ncbpfluffybear.fluffymachines.utils.Utils;
import net.kyori.adventure.text.Component;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;

import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.libraries.dough.items.CustomItemStack;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Furnace;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

/**
 * The shell of the {@link SuperheatedFurnace}
 *
 * @author NCBPFluffyBear
 */
public class Foundry extends MultiBlockMachine {

    private static final short IGNITION_BURN_TIME = (short) 1000000;
    private final Set<Location> activeIgnitions = ConcurrentHashMap.newKeySet();

    public Foundry(ItemGroup category, SlimefunItemStack item) {
        super(category, item, new ItemStack[] {
            new ItemStack(Material.NETHERITE_BLOCK), FluffyItems.SUPERHEATED_FURNACE, new ItemStack(Material.NETHERITE_BLOCK),
            new ItemStack(Material.NETHERITE_BLOCK), new ItemStack(Material.GLASS), new ItemStack(Material.NETHERITE_BLOCK),
            new ItemStack(Material.NETHERITE_BLOCK), new ItemStack(Material.CAULDRON), new ItemStack(Material.NETHERITE_BLOCK)
        }, BlockFace.DOWN);
    }

    static Material materialAfterIgnition(Material current) {
        return current == Material.LAVA_BUCKET ? Material.BUCKET : current;
    }

    /** Prepare a detached, metadata-preserving result without spending fuel. */
    static ItemStack emptyBucket(ItemStack held) {
        return held == null || held.getType() != Material.LAVA_BUCKET
            ? null : held.withType(materialAfterIgnition(held.getType()));
    }

    @Override
    public void onInteract(Player p, Block b) {
        // Verify a vanilla blast furnace is not being used
        SlimefunBlockData blockData = StorageCacheUtils.getBlock(b.getLocation());
        if (blockData == null || !blockData.getSfId().equals("SUPERHEATED_FURNACE")) {
            return;
        }

        if (blockData.getData("accessible") == null) {
            blockData.setData("accessible", "true");
            Utils.send(p, "&eFoundry registered. Next, hold a lava bucket and right-click the Superheated Furnace to ignite it.");
        } else if (blockData.getData("ignited") == null) {
            Location location = b.getLocation();
            // Spawn callbacks can synchronously reenter with the still-unspent
            // bucket. The guard belongs to the furnace, including other players.
            if (!activeIgnitions.add(location)) {
                return;
            }
            try {
                ignite(p, b, blockData);
            } finally {
                activeIgnitions.remove(location);
            }
        } else if (b.getState() instanceof Furnace furnace) {
            // Reheat furnace (Cosmetic)
            furnace.setBurnTime(IGNITION_BURN_TIME);
            furnace.update(false, false);
        }
    }

    private void ignite(Player player, Block block, SlimefunBlockData data) {
        PlayerInventory inventory = player.getInventory();
        int slot = inventory.getHeldItemSlot();
        ItemStack original = inventory.getItem(slot);
        ItemStack bucket = emptyBucket(original);
        if (bucket == null) {
            Utils.send(player, "&cThis Foundry needs lava to ignite!");
            return;
        }
        original = original.clone();
        if (!(block.getState() instanceof Furnace initial)) {
            return;
        }

        var expectedBlock = block.getBlockData().clone();
        String accessible = data.getData("accessible");
        String previousStand = data.getData("stand");
        short previousBurn = initial.getBurnTime();
        ArmorStand[] attempted = new ArmorStand[1];
        boolean burnWritten = false;
        boolean dataWritten = false;
        boolean handWritten = false;
        boolean committed = false;
        String standId = null;
        try {
            // Capture the exact attempted entity before synchronous spawn
            // listeners run, so a failed attempt cannot leave our decoration.
            ArmorStand stand = block.getWorld().spawn(block.getLocation().add(0.5, -3, 0.5),
                ArmorStand.class, pending -> {
                    attempted[0] = pending;
                    pending.getEquipment().setHelmet(new CustomItemStack(
                        SlimefunUtils.getCustomHead("b6965e6a58684c277d18717cec959f2833a72dfa95661019dbcdf3dbf66b048")));
                    pending.setCanPickupItems(false);
                    pending.setGravity(false);
                    pending.setVisible(false);
                    pending.customName(Component.text("hehexdfluff"));
                    pending.setCustomNameVisible(false);
                });
            if (stand != attempted[0] || !sameRecord(block, data)
                || !expectedBlock.equals(block.getBlockData())
                || !Objects.equals(accessible, data.getData("accessible"))
                || data.getData("ignited") != null
                || !Objects.equals(previousStand, data.getData("stand"))
                || inventory.getHeldItemSlot() != slot
                || !original.equals(inventory.getItem(slot))
                || !(block.getState() instanceof Furnace furnace)
                || furnace.getBurnTime() != previousBurn) {
                return;
            }

            // Only the decoration is optional: preserve the historical working
            // furnace behavior when a listener cancels its cosmetic spawn.
            standId = stand.getUniqueId().toString();
            burnWritten = true;
            furnace.setBurnTime(IGNITION_BURN_TIME);
            if (!furnace.update(false, false)) {
                return;
            }
            dataWritten = true;
            data.setData("stand", standId);
            data.setData("ignited", "true");
            // No recipe/virtual consumer or event callback runs in this commit.
            // Write the captured numeric slot, never whichever hand is selected later.
            handWritten = true;
            inventory.setItem(slot, bucket);
            if (!bucket.equals(inventory.getItem(slot))) {
                throw new IllegalStateException("Foundry fuel result was not retained");
            }
            committed = true;
        } catch (RuntimeException failure) {
            FluffyMachines.getInstance().getLogger().warning(
                "Foundry ignition could not complete at " + block.getLocation() + ": " + failure.getMessage());
        } finally {
            if (!committed) {
                // Recover only this attempt's exact after-images. Never restore
                // a whole inventory or overwrite callback-owned block/item changes.
                try {
                    if (handWritten && bucket.equals(inventory.getItem(slot))) {
                        inventory.setItem(slot, original);
                    }
                    if (sameRecord(block, data)) {
                        if (dataWritten) {
                            restoreData(data, "ignited", "true", null);
                            restoreData(data, "stand", standId, previousStand);
                        }
                        if (burnWritten && expectedBlock.getMaterial() == block.getType()
                            && block.getState() instanceof Furnace furnace
                            && furnace.getBurnTime() == IGNITION_BURN_TIME) {
                            furnace.setBurnTime(previousBurn);
                            furnace.update(false, false);
                        }
                    }
                } finally {
                    if (attempted[0] != null && attempted[0].isValid()) {
                        attempted[0].remove();
                    }
                }
            }
        }
    }

    private static boolean sameRecord(Block block, SlimefunBlockData data) {
        return !data.isPendingRemove() && StorageCacheUtils.getBlock(block.getLocation()) == data;
    }

    private static void restoreData(SlimefunBlockData data, String key, String written, String previous) {
        if (Objects.equals(written, data.getData(key))) {
            if (previous == null) {
                data.removeData(key);
            } else {
                data.setData(key, previous);
            }
        }
    }
}
