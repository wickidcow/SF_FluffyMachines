package io.ncbpfluffybear.fluffymachines.multiblocks.components;

import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.ItemSetting;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.core.handlers.BlockBreakHandler;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.implementation.SlimefunItems;
import io.github.thebusybiscuit.slimefun4.libraries.dough.items.CustomItemStack;
import io.github.thebusybiscuit.slimefun4.libraries.dough.protection.Interaction;
import io.ncbpfluffybear.fluffymachines.multiblocks.Foundry;
import io.ncbpfluffybear.fluffymachines.objects.NonHopperableBlock;
import io.ncbpfluffybear.fluffymachines.utils.Constants;
import io.ncbpfluffybear.fluffymachines.utils.Utils;
import me.mrCookieSlime.Slimefun.Objects.handlers.BlockTicker;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset;
import me.mrCookieSlime.Slimefun.api.inventory.DirtyChestMenu;
import me.mrCookieSlime.Slimefun.api.item_transport.ItemTransportFlow;
import net.guizhanss.fluffymachines.utils.MetalUtils;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;

import javax.annotation.Nonnull;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Melts and stores dusts and ingots
 * and can be withdrawn in either form.
 * Component of {@link Foundry}
 *
 * @author NCBPFluffyBear
 */
public class SuperheatedFurnace extends NonHopperableBlock {

    private static final int[] inputBorder = {0, 2, 9, 11, 18, 19, 20};
    private static final int[] dustOutputBorder = {3, 5, 12, 14, 21, 22, 23};
    private static final int[] ingotOutputBorder = {6, 8, 15, 17, 24, 25, 26};
    private static final int INPUT_SLOT = 10;
    private static final int DUST_OUTPUT_SLOT = 13;
    private static final int INGOT_OUTPUT_SLOT = 16;
    private static final int INPUT_INDICATOR = 1;
    private static final int DUST_INDICATOR = 4;
    private static final int INGOT_INDICATOR = 7;

    private static final int MAX_STORAGE = 138240;
    private static final Material netherite = Material.NETHERITE_BLOCK;
    private final int MAX_STACK_SIZE = 64;

    private static final SlimefunItemStack[] dusts = new SlimefunItemStack[] {
        SlimefunItems.COPPER_DUST, SlimefunItems.GOLD_DUST, SlimefunItems.IRON_DUST,
        SlimefunItems.LEAD_DUST, SlimefunItems.ALUMINUM_DUST, SlimefunItems.ZINC_DUST,
        SlimefunItems.TIN_DUST, SlimefunItems.SILVER_DUST, SlimefunItems.MAGNESIUM_DUST};

    private static final SlimefunItemStack[] ingots = new SlimefunItemStack[] {
        SlimefunItems.COPPER_INGOT,
        SlimefunItems.LEAD_INGOT, SlimefunItems.ALUMINUM_INGOT, SlimefunItems.ZINC_INGOT,
        SlimefunItems.TIN_INGOT, SlimefunItems.SILVER_INGOT, SlimefunItems.MAGNESIUM_INGOT};

    private final int OVERFLOW_AMOUNT = 3240;
    private final Set<Location> reserveWithdrawals = ConcurrentHashMap.newKeySet();

    private final ItemSetting<Boolean> breakOnlyWhenEmpty = new ItemSetting<>(this, "break-only-when-empty", false);

    public SuperheatedFurnace(ItemGroup category, SlimefunItemStack item, RecipeType recipeType, ItemStack[] recipe) {
        super(category, item, recipeType, recipe);

        addItemHandler(onBreak());
        addItemSetting(breakOnlyWhenEmpty);

        new BlockMenuPreset(getId(), "&cFoundry") {

            @Override
            public void init() {
                constructMenu(this);
            }

            @Override
            public void newInstance(@Nonnull BlockMenu menu, @Nonnull Block b) {
                if (StorageCacheUtils.getData(b.getLocation(), "stored") == null) {

                    menu.replaceExistingItem(4, new CustomItemStack(Material.GUNPOWDER, "&6Available dust: &e0", "&a> &eLeft-click &ato withdraw one", "&a> &eRight-click &ato withdraw one stack"));
                    menu.replaceExistingItem(7, new CustomItemStack(Material.IRON_INGOT, "&6Available ingots: &e0", "&a> &eLeft-click &ato withdraw one", "&a> &eRight-click &ato withdraw one stack"));
                    menu.replaceExistingItem(1, new CustomItemStack(Material.CHEST, "&6Stored dust: &e0 &7(0%)", "&bType: None", "&7Stacks: 0"));

                    StorageCacheUtils.setData(b.getLocation(), "stored", "0");
                }

                menu.addMenuClickHandler(1, (p, slot, item, action) -> false);

                menu.addMenuClickHandler(4, (p, slot, item, action) -> {
                    retrieveDust(menu, b, action.isRightClicked());
                    return false;
                });

                menu.addMenuClickHandler(7, (p, slot, item, action) -> {
                    retrieveIngot(menu, b, action.isRightClicked());
                    return false;
                });
            }

            @Override
            public boolean canOpen(@Nonnull Block b, @Nonnull Player p) {
                return (p.hasPermission("slimefun.inventory.bypass")
                    || Slimefun.getProtectionManager().hasPermission(
                    p, b.getLocation(), Interaction.INTERACT_BLOCK))
                    && StorageCacheUtils.getData(b.getLocation(), "accessible") != null
                    && StorageCacheUtils.getData(b.getLocation(), "ignited") != null && checkStructure(b);
            }

            @Override
            public int[] getSlotsAccessedByItemTransport(ItemTransportFlow itemTransportFlow) {
                return new int[0];
            }

            @Override
            public int[] getSlotsAccessedByItemTransport(DirtyChestMenu menu, ItemTransportFlow flow, ItemStack item) {
                if (flow == ItemTransportFlow.INSERT) {
                    return new int[] {INPUT_SLOT};
                } else if (flow == ItemTransportFlow.WITHDRAW) {
                    return new int[] {DUST_OUTPUT_SLOT, INGOT_OUTPUT_SLOT};
                } else {
                    return new int[0];
                }
            }
        };

    }

    private BlockBreakHandler onBreak() {
        return new BlockBreakHandler(false, false) {
            @Override
            public void onPlayerBreak(@Nonnull BlockBreakEvent e, @Nonnull ItemStack item, @Nonnull List<ItemStack> drops) {
                Block b = e.getBlock();
                if (reserveWithdrawals.contains(b.getLocation())) {
                    e.setCancelled(true);
                    return;
                }
                Player p = e.getPlayer();
                BlockMenu inv = StorageCacheUtils.getMenu(b.getLocation());

                if (inv != null) {

                    int itemCount = 0;

                    int stored = Integer.parseInt(StorageCacheUtils.getData(b.getLocation(), "stored"));
                    String type = StorageCacheUtils.getData(b.getLocation(), "type");

                    if (breakOnlyWhenEmpty.getValue() && stored != 0) {
                        Utils.send(p, "&cEmpty the Foundry before breaking it!");
                        e.setCancelled(true);
                        return;
                    }

                    for (Entity en : p.getNearbyEntities(5, 5, 5)) {
                        if (en instanceof Item) {
                            itemCount++;
                        }
                    }

                    if (itemCount > 5) {
                        Utils.send(p, "&cYou should empty this Superheated Furnace before breaking it!");
                        e.setCancelled(true);
                        return;
                    }

                    if (stored > 0) {
                        // Never let the core remove the record until every reserved unit is delivered.
                        e.setCancelled(true);
                        Location location = b.getLocation();
                        if (!reserveWithdrawals.add(location)) {
                            return;
                        }
                        try {
                            SlimefunItem registered = type == null ? null : SlimefunItem.getById(type + "_DUST");
                            if (registered == null) {
                                Utils.send(p, "&cThe Foundry's saved metal type could not be resolved.");
                                return;
                            }
                            if (stored > OVERFLOW_AMOUNT) {
                                Utils.send(p, "&eThe Foundry contains more than " + OVERFLOW_AMOUNT + " items! "
                                    + "Only dropping up to " + OVERFLOW_AMOUNT + " items!");
                            }
                            int remaining = withdrawReserve(b, registered.getItem(), stored,
                                    (stack, capture) -> b.getWorld().dropItemNaturally(
                                            b.getLocation().add(0.5, 0.5, 0.5), stack, capture),
                                    failure -> Bukkit.getLogger().log(Level.WARNING,
                                            "Foundry dust spawn interrupted at " + b.getLocation(), failure));
                            if (remaining != 0) {
                                // Keep the retained machine's physical slots untouched as well.
                                return;
                            }
                        } finally {
                            reserveWithdrawals.remove(location);
                        }
                        e.setCancelled(false);
                    }

                    inv.dropItems(b.getLocation(), INPUT_SLOT);
                    inv.dropItems(b.getLocation(), DUST_OUTPUT_SLOT);
                    inv.dropItems(b.getLocation(), INGOT_OUTPUT_SLOT);

                    String stand = StorageCacheUtils.getData(b.getLocation(), "stand");
                    if (stand != null) {
                        Entity en = Bukkit.getEntity(UUID.fromString(stand));
                        if (en != null) {
                            en.remove();
                        }
                    }
                }
            }
        };
    }

    // Private production operation: the caller owns the location and the withdrawal guard.
    // The explicit spawn operation also permits isolated native fault injection without
    // replacing the delivery accounting, introducing a global hook or modifying the JAR.
    private int withdrawReserve(Block block, ItemStack template, int stored,
            BiConsumer<ItemStack, Consumer<Item>> spawn, Consumer<RuntimeException> reportFailure) {
        int remaining = stored;
        int budget = Math.min(stored, OVERFLOW_AMOUNT);
        while (budget > 0) {
            int attempted = Math.min(budget, Constants.MAX_STACK_SIZE);
            Delivery delivery = deliverDust(block, template, attempted, spawn, reportFailure);
            if (delivery.accepted() > 0) {
                remaining -= delivery.accepted();
                // Commit each observed delivery before attempting the next spawn.
                StorageCacheUtils.setData(block.getLocation(), "stored", String.valueOf(remaining));
            }
            budget -= attempted;
            if (delivery.stop() || delivery.accepted() != attempted) {
                break;
            }
        }
        updateIndicator(block);
        return remaining;
    }

    private record Delivery(int accepted, boolean stop) {
    }

    /**
     * The spawn callback captures only this newly created entity, before any
     * synchronous ItemSpawnEvent listeners run. Never debit a rejected spawn.
     * A same-identity reduction is accounted for at its actual amount; a
     * transformed or oversized spawned entity is rolled back, not counted.
     */
    private Delivery deliverDust(Block block, ItemStack template, int attempted,
            BiConsumer<ItemStack, Consumer<Item>> spawn, Consumer<RuntimeException> reportFailure) {
        // A chunk can have block data before its entities are loaded. Do not
        // start a delivery while the destination cannot confirm entity admission.
        if (!block.getChunk().isEntitiesLoaded()) {
            return new Delivery(0, true);
        }
        ItemStack expected = template.clone();
        expected.setAmount(attempted);
        Item[] created = new Item[1];
        boolean interrupted = false;
        try {
            spawn.accept(expected.clone(), entity -> created[0] = entity);
        } catch (RuntimeException failure) {
            interrupted = true;
            reportFailure.accept(failure);
        }
        Item entity = created[0];
        if (entity == null) {
            return new Delivery(0, true);
        }
        if (!entity.isValid() || entity.isDead()) {
            // Invalid immediately after drop does not establish that the spawn
            // was cancelled: Paper can admit it later. Discard this attempt's
            // captured entity even when it is not yet valid, before retaining
            // the reserve. Never leave an ambiguous pending spawn unaccounted.
            entity.remove();
            return new Delivery(0, true);
        }
        ItemStack actual = entity.getItemStack();
        if (!expected.isSimilar(actual) || actual.getAmount() <= 0 || actual.getAmount() > attempted) {
            // Only the entity created for this specific attempt is eligible for rollback.
            entity.remove();
            return new Delivery(0, true);
        }
        return new Delivery(actual.getAmount(), interrupted || actual.getAmount() != attempted);
    }

    protected void constructMenu(BlockMenuPreset preset) {
        for (int i : dustOutputBorder) {
            preset.addItem(i, new CustomItemStack(new ItemStack(Material.ORANGE_STAINED_GLASS_PANE), " "), (p, slot, item, action) -> false);
        }

        for (int i : inputBorder) {
            preset.addItem(i, new CustomItemStack(new ItemStack(Material.CYAN_STAINED_GLASS_PANE), " "), (p, slot, item, action) -> false);
        }

        for (int i : ingotOutputBorder) {
            preset.addItem(i, new CustomItemStack(new ItemStack(Material.RED_STAINED_GLASS_PANE), " "), (p, slot, item, action) -> false);
        }


    }

    @Override
    public void preRegister() {
        addItemHandler(new BlockTicker() {

            @Override
            public void tick(Block b, SlimefunItem sf, SlimefunBlockData data) {
                SuperheatedFurnace.this.tick(b);
            }

            @Override
            public boolean isSynchronized() {
                // Reserve and inventory changes must serialize with GUI and break callbacks.
                return true;
            }
        });
    }

    protected void tick(Block b) {
        if (reserveWithdrawals.contains(b.getLocation())) {
            return;
        }
        BlockMenu inv = StorageCacheUtils.getMenu(b.getLocation());

        ItemStack inputItem = inv.getItemInSlot(INPUT_SLOT);

        if (inputItem != null) {

            int amount = inputItem.getAmount();
            String type = StorageCacheUtils.getData(b.getLocation(), "type");
            SlimefunItem sfItem = SlimefunItem.getByItem(inputItem);
            int stored = Integer.parseInt(StorageCacheUtils.getData(b.getLocation(), "stored"));

            if (!SuperheatedFurnaceCapacity.canAccept(stored, amount, MAX_STORAGE)) {
                return;
            }

            if (type == null) {

                if (sfItem != null) {
                    if (sfItem.getId().endsWith("_DUST")) {
                        for (SlimefunItemStack dust : dusts) {
                            if (sfItem == dust.getItem()) {

                                inv.consumeItem(INPUT_SLOT, amount);

                                registerDust(b, dust.getItemId().replace("_DUST", ""), amount);
                                break;

                            }
                        }
                    } else if (sfItem.getId().endsWith("_INGOT")) {
                        for (SlimefunItemStack ingot : ingots) {
                            if (sfItem == ingot.getItem()) {

                                inv.consumeItem(INPUT_SLOT, amount);

                                registerDust(b, ingot.getItemId().replace("_INGOT", ""), amount);
                                break;
                            }
                        }
                    } else if (sfItem.getId().equals(SlimefunItems.GOLD_4K.getItemId())) {
                        inv.consumeItem(INPUT_SLOT, amount);

                        registerDust(b, "GOLD", amount);
                    }
                } else if (inputItem.getType() == Material.IRON_INGOT
                    && inputItem.getItemMeta().equals(new ItemStack(Material.IRON_INGOT).getItemMeta())
                ) {
                    inv.consumeItem(INPUT_SLOT, amount);

                    registerDust(b, "IRON", amount);
                }

            } else {
                if (sfItem != null && ((sfItem.getId().equals(type + "_DUST") || sfItem.getId().equals(type + "_INGOT"))
                    || (type.equals("GOLD") && sfItem.getId().equals(SlimefunItems.GOLD_4K.getItemId())))
                    || (type.equals("IRON") && inputItem.getType() == Material.IRON_INGOT
                    && inputItem.getItemMeta().equals(new ItemStack(Material.IRON_INGOT).getItemMeta()))) {
                    inv.consumeItem(INPUT_SLOT, amount);
                    addDust(b, amount);
                }
            }
        }
    }


    private void registerDust(Block b, String type, int amount) {
        int stored = Integer.parseInt(StorageCacheUtils.getData(b.getLocation(), "stored"));
        StorageCacheUtils.setData(b.getLocation(), "stored", String.valueOf(stored + amount));
        StorageCacheUtils.setData(b.getLocation(), "type", type);
        updateIndicator(b);
    }

    private void addDust(Block b, int amount) {
        int stored = Integer.parseInt(StorageCacheUtils.getData(b.getLocation(), "stored"));
        StorageCacheUtils.setData(b.getLocation(), "stored", String.valueOf(stored + amount));
        updateIndicator(b);
    }

    private void updateIndicator(Block b) {
        BlockMenu inv = StorageCacheUtils.getMenu(b.getLocation());
        String stored = StorageCacheUtils.getData(b.getLocation(), "stored");
        String type = MetalUtils.getMetalName(StorageCacheUtils.getData(b.getLocation(), "type"));

        if (stored.equals("0")) {
            StorageCacheUtils.removeData(b.getLocation(), "type");
            inv.replaceExistingItem(INPUT_INDICATOR, new CustomItemStack(new ItemStack(Material.CHEST), "&6Available dust: &e0 &7(0%)", "&bType: None", "&7Stacks: 0"));
        } else {
            inv.replaceExistingItem(INPUT_INDICATOR, new CustomItemStack(new ItemStack(Material.CHEST), "&6Available ingots: &e" + stored + " &7(" + Double.parseDouble(stored) / MAX_STORAGE * 100 + "%)", "&bType: " + type, "&7Stacks: " + Double.parseDouble(stored) / 64));

        }
        inv.replaceExistingItem(DUST_INDICATOR, new CustomItemStack(new ItemStack(Material.GUNPOWDER), "&6Available dust: &e" + stored, "&a> &eLeft-click &ato withdraw one", "&a> &eRight-click &ato withdraw one stack"));
        inv.replaceExistingItem(INGOT_INDICATOR, new CustomItemStack(new ItemStack(Material.IRON_INGOT), "&6Available ingots: &e" + stored, "&a> &eLeft-click &ato withdraw one", "&a> &eRight-click &ato withdraw one stack"));


    }

    private void retrieveDust(BlockMenu menu, Block b, boolean isRightClicked) {
        if (reserveWithdrawals.contains(b.getLocation())) {
            return;
        }

        if (StorageCacheUtils.getData(b.getLocation(), "stored") == null)
            return;

        int stored = Integer.parseInt(StorageCacheUtils.getData(b.getLocation(), "stored"));

        if (stored > 0 && (menu.getItemInSlot(DUST_OUTPUT_SLOT) == null
            || menu.getItemInSlot(DUST_OUTPUT_SLOT).getAmount() < 64)) {

            String type = StorageCacheUtils.getData(b.getLocation(), "type");
            int amount;

            if (!isRightClicked) {
                amount = 1;
            } else if (stored < MAX_STACK_SIZE) {
                amount = stored;
            } else if (menu.getItemInSlot(DUST_OUTPUT_SLOT) == null) {
                amount = MAX_STACK_SIZE;
            } else {
                amount = MAX_STACK_SIZE - menu.getItemInSlot(DUST_OUTPUT_SLOT).getAmount();
            }

            ItemStack dustItem = new CustomItemStack(SlimefunItem.getById(type + "_DUST").getItem().clone(), amount);
            if (menu.fits(dustItem, DUST_OUTPUT_SLOT)) {
                StorageCacheUtils.setData(b.getLocation(), "stored", String.valueOf(stored - amount));
                menu.pushItem(dustItem, DUST_OUTPUT_SLOT);
            }

            updateIndicator(b);
        }
    }

    private void retrieveIngot(BlockMenu menu, Block b, boolean isRightClicked) {
        if (reserveWithdrawals.contains(b.getLocation())) {
            return;
        }

        if (StorageCacheUtils.getData(b.getLocation(), "stored") == null)
            return;

        int stored = Integer.parseInt(StorageCacheUtils.getData(b.getLocation(), "stored"));

        if (stored > 0 && (menu.getItemInSlot(INGOT_OUTPUT_SLOT) == null
            || menu.getItemInSlot(INGOT_OUTPUT_SLOT).getAmount() < 64)) {

            String type = StorageCacheUtils.getData(b.getLocation(), "type");

            int amount;

            if (!isRightClicked) {
                amount = 1;
            } else if (stored < MAX_STACK_SIZE) {
                amount = stored;
            } else if (menu.getItemInSlot(INGOT_OUTPUT_SLOT) == null) {
                amount = MAX_STACK_SIZE;
            } else {
                amount = MAX_STACK_SIZE - menu.getItemInSlot(INGOT_OUTPUT_SLOT).getAmount();
            }

            ItemStack ingotItem;
            if (type.equals("GOLD")) {
                ingotItem = new CustomItemStack(SlimefunItems.GOLD_4K.getItem().getItem().clone(), amount);
            } else if (type.equals("IRON")) {
                ingotItem = new ItemStack(Material.IRON_INGOT, amount);
            } else {
                ingotItem = new CustomItemStack(SlimefunItem.getById(type + "_INGOT").getItem().clone(), amount);
            }

            if (menu.fits(ingotItem, INGOT_OUTPUT_SLOT)) {
                StorageCacheUtils.setData(b.getLocation(), "stored", String.valueOf(stored - amount));
                menu.pushItem(ingotItem, INGOT_OUTPUT_SLOT);
            }

            updateIndicator(b);
        }
    }

    private boolean checkStructure(Block b) {
        BlockFace face;
        Block relative;

        if (b.getRelative(BlockFace.NORTH).getType() == netherite) {
            face = BlockFace.NORTH;
            relative = b.getRelative(face);
        } else if (b.getRelative(BlockFace.EAST).getType() == netherite) {
            face = BlockFace.EAST;
            relative = b.getRelative(face);
        } else {
            return false;
        }

        // Checks multiblock structure

        return b.getRelative(face).getType() == netherite
            && checkRite(relative.getRelative(0, -1, 0))
            && checkRite(relative.getRelative(0, -2, 0))
            && checkRite(b.getRelative(face.getOppositeFace()).getRelative(0, -1, 0))
            && checkRite(b.getRelative(face.getOppositeFace()).getRelative(0, -2, 0))
            && b.getRelative(0, -1, 0).getType() == Material.GLASS
            && b.getRelative(0, -2, 0).getType() == Material.CAULDRON;
    }

    private boolean checkRite(Block b) {
        return (b.getType() == netherite);
    }
}
