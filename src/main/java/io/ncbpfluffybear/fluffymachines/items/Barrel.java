package io.ncbpfluffybear.fluffymachines.items;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.ncbpfluffybear.fluffymachines.FluffyMachines;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.ItemHandler;
import io.github.thebusybiscuit.slimefun4.api.items.ItemSetting;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.items.settings.IntRangeSetting;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.core.handlers.BlockBreakHandler;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.implementation.SlimefunItems;
import io.github.thebusybiscuit.slimefun4.libraries.dough.items.CustomItemStack;
import io.github.thebusybiscuit.slimefun4.utils.ChestMenuUtils;
import io.ncbpfluffybear.fluffymachines.objects.DoubleHologramOwner;
import io.ncbpfluffybear.fluffymachines.objects.NonHopperableBlock;
import io.ncbpfluffybear.fluffymachines.utils.BarrelDisplayManager;
import io.ncbpfluffybear.fluffymachines.utils.Utils;
import me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ClickAction;
import me.mrCookieSlime.Slimefun.Objects.handlers.BlockTicker;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset;
import me.mrCookieSlime.Slimefun.api.inventory.DirtyChestMenu;
import me.mrCookieSlime.Slimefun.api.item_transport.ItemTransportFlow;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.meta.ItemMeta;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.util.Vector;
import javax.annotation.Nonnull;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * A Remake of Barrels by John000708
 *
 * @author NCBPFluffyBear
 */

public class Barrel extends NonHopperableBlock implements DoubleHologramOwner {

    private final String WIKI_PAGE = "barrels";
    private final int[] inputBorder = {9, 10, 11, 12, 18, 21, 27, 28, 29, 30};
    private final int[] outputBorder = {14, 15, 16, 17, 23, 26, 32, 33, 34, 35};
    private final int[] plainBorder = {0, 1, 2, 3, 4, 5, 6, 7, 8, 13, 36, 37, 38, 39, 40, 41, 42, 43, 44};

    protected final int[] INPUT_SLOTS = {19, 20};
    protected final int[] OUTPUT_SLOTS = {24, 25};
    private final int STATUS_SLOT = 22;
    private final int DISPLAY_SLOT = 31;
    private final int HOLOGRAM_TOGGLE_SLOT = 36;
    private final int TRASH_TOGGLE_SLOT = 37;

    private final int OVERFLOW_AMOUNT = 3240;
    private final Set<Location> activeDeliveries = ConcurrentHashMap.newKeySet();
    // Weak menu keys do not retain unloaded inventories or old block owners.
    private final Map<BlockMenu, Long> numericRefreshChecks = new WeakHashMap<>();
    public static final DecimalFormat STORAGE_INDICATOR_FORMAT = new DecimalFormat("###,###.####",
        DecimalFormatSymbols.getInstance(Locale.ROOT));
    private final ItemStack HOLOGRAM_OFF_ITEM = new CustomItemStack(Material.QUARTZ_SLAB, "&3Hologram &c(Disabled)");
    private final ItemStack HOLOGRAM_ON_ITEM = new CustomItemStack(Material.QUARTZ_SLAB, "&3Hologram &a(Enabled)");
    private final ItemStack TRASH_ON_ITEM = new CustomItemStack(SlimefunItems.TRASH_CAN, "&3Void excess input when full &a(Enabled)",
        "&7When enabled, items that cannot be stored are voided.");
    private final ItemStack TRASH_OFF_ITEM = new CustomItemStack(SlimefunItems.TRASH_CAN, "&3Void excess input when full &c(Disabled)",
        "&7When enabled, items that cannot be stored are voided."
    );
    private final ItemSetting<Boolean> showHologram = new ItemSetting<>(this, "show-hologram", true);
    private final ItemSetting<Boolean> breakOnlyWhenEmpty = new ItemSetting<>(this, "break-only-when-empty", false);

    protected final ItemSetting<Integer> barrelCapacity;

    public Barrel(ItemGroup category, SlimefunItemStack item, RecipeType recipeType, ItemStack[] recipe,
                  int MAX_STORAGE) {
        super(category, item, recipeType, recipe);
        this.barrelCapacity = new IntRangeSetting(this, "capacity", 0, MAX_STORAGE, Integer.MAX_VALUE);

        addItemSetting(barrelCapacity);

        new BlockMenuPreset(getId(), getItemName()) {

            @Override
            public void init() {
                constructMenu(this);
            }

            @Override
            public void newInstance(@Nonnull BlockMenu menu, @Nonnull Block b) {
                buildMenu(menu, b);
            }
            @Override
            public boolean canOpen(@Nonnull Block b, @Nonnull Player p) {
                if (Utils.canOpen(b, p) && !activeDeliveries.contains(b.getLocation())) {
                    BlockMenu menu = StorageCacheUtils.getMenu(b.getLocation());
                    if (menu == null || menu.locked()) return false;
                    updateMenu(b, menu, true, getCapacity(b));
                    return true;
                }

                return false;
            }

            @Override
            public int[] getSlotsAccessedByItemTransport(ItemTransportFlow itemTransportFlow) {
                return new int[0];
            }
            @Override
            public int[] getSlotsAccessedByItemTransport(DirtyChestMenu menu, ItemTransportFlow flow, ItemStack item) {
                if (menu.locked() || (menu instanceof BlockMenu live
                        && activeDeliveries.contains(live.getLocation()))) return new int[0];
                if (flow == ItemTransportFlow.INSERT) {
                    return INPUT_SLOTS;
                } else if (flow == ItemTransportFlow.WITHDRAW) {
                    return OUTPUT_SLOTS;
                } else {
                    return new int[0];
                }
            }
        };
        addItemHandler(onBreak());
        addItemSetting(showHologram, breakOnlyWhenEmpty);

    }
    private ItemHandler onBreak() {
        return new BlockBreakHandler(false, false) {
            @Override
            public void onPlayerBreak(@Nonnull BlockBreakEvent e, @Nonnull ItemStack item, @Nonnull List<ItemStack> drops) {
                Block b = e.getBlock();
                Location location = b.getLocation();
                if (e.isCancelled() || !activeDeliveries.add(location)) {
                    e.setCancelled(true);
                    return;
                }
                try {
                    Player p = e.getPlayer();
                    BlockMenu inv = StorageCacheUtils.getMenu(location);
                    int capacity = getCapacity(b);
                    int stored = getStored(b);
                    BarrelContents<ItemStack> checked = inv == null || inv.locked() ? null : inspectContents(inv, b);
                    if (checked == null || !checked.safe()) {
                        e.setCancelled(true);
                        Utils.send(p, "&cThis barrel's storage could not be verified. Do not break it; ask an administrator.");
                        return;
                    }
                    if (breakOnlyWhenEmpty.getValue() && checked.amount() != 0) {
                        e.setCancelled(true);
                        Utils.send(p, "&cPlease empty this barrel before breaking it!");
                        return;
                    }
                    int itemCount = 0;
                    for (Entity en : p.getNearbyEntities(5, 5, 5)) {
                        if (en instanceof Item) itemCount++;
                    }
                    if (itemCount > 5) {
                        e.setCancelled(true);
                        Utils.send(p, "&cYou should empty this barrel before breaking it!");
                        return;
                    }

                    // Exact center avoids position jitter into a neighbouring chunk.
                    Location destination = location.clone().add(0.5, 0.5, 0.5);
                    for (int slot : INPUT_SLOTS) {
                        if (!dropBreakSlot(inv, slot, destination)) {
                            retainIncompleteBreak(e, b, inv, capacity);
                            return;
                        }
                    }
                    for (int slot : OUTPUT_SLOTS) {
                        if (!dropBreakSlot(inv, slot, destination)) {
                            retainIncompleteBreak(e, b, inv, capacity);
                            return;
                        }
                    }
                    if (stored > 0) {
                        ItemStack unKeyed = getStoredItem(b);
                        if (!isRegisteredItem(unKeyed) || unKeyed.getMaxStackSize() <= 0) {
                            retainIncompleteBreak(e, b, inv, capacity);
                            return;
                        }
                        int budget = Math.min(stored, OVERFLOW_AMOUNT);
                        if (stored > OVERFLOW_AMOUNT) {
                            Utils.send(p, "&eThis Fluffy Barrel contains more than " + OVERFLOW_AMOUNT + " items! " +
                                "Only dropping " + OVERFLOW_AMOUNT + " items!");
                        }
                        while (budget > 0) {
                            int quantity = Math.min(budget, unKeyed.getMaxStackSize());
                            ItemStack expected = unKeyed.clone();
                            expected.setAmount(quantity);
                            if (!deliverDrop(destination, expected, false)) {
                                retainIncompleteBreak(e, b, inv, capacity);
                                return;
                            }
                            // Debit this confirmed stack, never the requested total.
                            stored -= quantity;
                            budget -= quantity;
                            setStored(b, stored);
                        }
                    }
                    if (stored > 0) {
                        e.setCancelled(true);
                        updateMenu(b, inv, true, capacity);
                        return;
                    }
                    updateMenu(b, inv, true, capacity);
                    if (!e.isCancelled()) {
                        removeHologram(b);
                        BarrelDisplayManager.remove(b);
                    }
                } catch (RuntimeException failure) {
                    e.setCancelled(true);
                    Bukkit.getLogger().log(Level.WARNING, "Barrel break interrupted at " + location, failure);
                } finally {
                    activeDeliveries.remove(location);
                }
            }
        };
    }

    private boolean dropBreakSlot(BlockMenu menu, int slot, Location destination) {
        ItemStack source = menu.getItemInSlot(slot);
        if (!isRealItem(source)) return true;
        if (!deliverDrop(destination, source.clone(), false)) return false;
        menu.replaceExistingItem(slot, null);
        return true;
    }

    private void retainIncompleteBreak(BlockBreakEvent event, Block b, BlockMenu menu, int capacity) {
        event.setCancelled(true);
        if (getStored(b) > 0 || isRealItem(menu.getItemInSlot(OUTPUT_SLOTS[0]))
                || isRealItem(menu.getItemInSlot(OUTPUT_SLOTS[1]))) {
            updateMenu(b, menu, true, capacity);
        } else {
            refreshStatus(menu, getStored(b), capacity);
        }
        Utils.send(event.getPlayer(), "&cSome barrel items could not be dropped. The remaining items are retained.");
    }

    private void constructMenu(BlockMenuPreset preset) {
        Utils.createBorder(preset, ChestMenuUtils.getOutputSlotTexture(), outputBorder);
        Utils.createBorder(preset, ChestMenuUtils.getInputSlotTexture(), inputBorder);
        ChestMenuUtils.drawBackground(preset, plainBorder);
    }

    protected void buildMenu(BlockMenu menu, Block b) {
        int capacity = getCapacity(b);

        // Initialize an empty barrel
        if (StorageCacheUtils.getData(b.getLocation(), "stored") == null) {
            menu.replaceExistingItem(STATUS_SLOT, new CustomItemStack(
                    Material.LIME_STAINED_GLASS_PANE, "&6Stored items: &e0" + " / " + capacity, "&70%"));
            menu.replaceExistingItem(DISPLAY_SLOT, new CustomItemStack(Material.BARRIER, "&cNo item"));

            setStored(b, 0);

            if (showHologram.getValue() && isHologramEnabled(b)) {
                updateHologram(b, null, "&cNo item");
            }
            // Change hologram settings
        }

        // Remove any existing hologram when the global setting or per-barrel setting is disabled.
        // This also cleans up holograms on legacy barrels that had no saved "holo" value.
        if (!showHologram.getValue() || !isHologramEnabled(b)) {
            removeHologram(b);
        }

        // Every time setup
        menu.addMenuClickHandler(STATUS_SLOT, ChestMenuUtils.getEmptyClickHandler());
        menu.addMenuClickHandler(DISPLAY_SLOT, ChestMenuUtils.getEmptyClickHandler());
        // Toggle hologram (Dynamic button)
        if (isHologramEnabled(b)) {
            menu.replaceExistingItem(HOLOGRAM_TOGGLE_SLOT, HOLOGRAM_ON_ITEM);
        } else {
            menu.replaceExistingItem(HOLOGRAM_TOGGLE_SLOT, HOLOGRAM_OFF_ITEM);
        }
        menu.addMenuClickHandler(HOLOGRAM_TOGGLE_SLOT, (pl, slot, item, action) -> {
            toggleHolo(b, capacity);
            return false;
        });
        // Toggle trash (Dynamic button)
        if (isTrashEnabled(b)) {
            menu.replaceExistingItem(TRASH_TOGGLE_SLOT, TRASH_ON_ITEM);
        } else {
            menu.replaceExistingItem(TRASH_TOGGLE_SLOT, TRASH_OFF_ITEM);
        }
        menu.addMenuClickHandler(TRASH_TOGGLE_SLOT, (pl, slot, item, action) -> {
            toggleTrash(b);
            return false;
        });
        // Insert all
        int INSERT_ALL_SLOT = 43;
        menu.replaceExistingItem(INSERT_ALL_SLOT,
                new CustomItemStack(Material.LIME_STAINED_GLASS_PANE, "&bQuick deposit",
                        "&7> Click to move every matching item in your inventory", "&7into this Fluffy Barrel"));
        menu.addMenuClickHandler(INSERT_ALL_SLOT, (pl, slot, item, action) -> {
            insertAll(pl, menu, b);
            return false;
        });
        // Extract all
        int EXTRACT_SLOT = 44;
        menu.replaceExistingItem(EXTRACT_SLOT,
                new CustomItemStack(Material.RED_STAINED_GLASS_PANE, "&6Quick withdraw",
                        "&7> Left-click to fill your inventory",
                        "&7> Right-click to withdraw one item"
                ));
        menu.addMenuClickHandler(EXTRACT_SLOT, (pl, slot, item, action) -> {
            extract(pl, menu, b, action);
            return false;
        });

        // BlockMenu inventories persist their decorative items across server restarts.
        // Rebuild the status from the authoritative saved count, not from a stale
        // pane left by an older plugin version or a previous interaction.
        refreshStatus(menu, getStored(b), capacity);
    }
    @Override
    public void preRegister() {
        addItemHandler(new BlockTicker() {

            @Override
            public void tick(Block b, SlimefunItem sf, SlimefunBlockData data) {
                Barrel.this.tick(b);
                BarrelDisplayManager.update(b, Barrel.this);
            }

            @Override
            public boolean isSynchronized() {
                return true;
            }
        });
    }

    @Override
    public void postRegister() {
        addWikiPage(WIKI_PAGE);
        BarrelDisplayManager.initialize();
    }
    protected void tick(Block b) {
        if (activeDeliveries.contains(b.getLocation())) return;
        BlockMenu inv = StorageCacheUtils.getMenu(b.getLocation());
        int capacity = getCapacity(b);
        if (inv == null || inv.locked()) return;
        // A mixed old/new texture group may fail strict matching until the
        // complete owner transaction succeeds. Prepare before syncRegistration.
        if (!refreshNumericTextures(b, inv, capacity)) return;
        if (!syncRegistration(inv, b, capacity)) {
            if (inv.hasViewer()) refreshStatus(inv, getStored(b), capacity);
            return;
        }

        for (int slot : INPUT_SLOTS) {
            acceptInput(inv, b, slot, capacity);
        }

        for (int ignored : OUTPUT_SLOTS) {
            pushOutput(inv, b, capacity);
        }
        // A player or Cargo may have removed buffered output since the last tick.
        // Refresh live viewers without rewriting identical status panes.
        if (inv.hasViewer()) refreshStatus(inv, getStored(b), capacity);
    }

    private boolean numericRefreshDue(BlockMenu menu) {
        long now = System.nanoTime();
        synchronized (numericRefreshChecks) {
            Long last = numericRefreshChecks.get(menu);
            if (last != null && now - last < 2_000_000_000L) return false;
            numericRefreshChecks.put(menu, now);
            return true;
        }
    }

    /**
     * The addon is the actual owner of the reserve identity and both buffers.
     * Do not touch a raw persisted row, loosen matchMeta or credit/debit stock.
     */
    private boolean refreshNumericTextures(Block b, BlockMenu menu, int capacity) {
        if (!BarrelNumericRefresh.isActive() || !numericRefreshDue(menu)) return true;
        Location location = b.getLocation();
        if (!Bukkit.isOwnedByCurrentRegion(location) || !activeDeliveries.add(location)) return false;
        try {
            var controller = Slimefun.getDatabaseManager().getBlockDataController();
            var data = controller.getBlockDataFromCache(location);
            if (data == null || !data.isDataLoaded() || data.isPendingRemove()
                    || data.getBlockMenu() != menu || controller.isInventoryMutationBlocked(location)
                    || SlimefunItem.getById(data.getSfId()) != this || menu.locked()) return false;
            String reserve = data.getData("stored");
            int stored = BarrelTransferMath.parseStored(reserve);
            if (stored < 0 || capacity <= 0 || stored > capacity) return true;
            String trash = data.getData("trash");
            String holo = data.getData("holo");
            String limit = data.getData("max-size");
            int[] slots = {DISPLAY_SLOT, INPUT_SLOTS[0], INPUT_SLOTS[1], OUTPUT_SLOTS[0], OUTPUT_SLOTS[1]};
            var owns = new BarrelTextureSlots.Custody(() -> Bukkit.isOwnedByCurrentRegion(location)
                    && location.getWorld() != null
                    && location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)
                    && activeDeliveries.contains(location)
                    && controller.getBlockDataFromCache(location) == data
                    && data.getBlockMenu() == menu && data.isDataLoaded() && !data.isPendingRemove()
                    && !menu.locked() && !controller.isInventoryMutationBlocked(location)
                    && SlimefunItem.getById(data.getSfId()) == this
                    && Objects.equals(reserve, data.getData("stored"))
                    && Objects.equals(trash, data.getData("trash"))
                    && Objects.equals(holo, data.getData("holo"))
                    && Objects.equals(limit, data.getData("max-size")));
            if (!owns.getAsBoolean()) return false;
            ItemStack[] before = new ItemStack[slots.length];
            for (int i = 0; i < slots.length; i++) {
                if (!owns.getAsBoolean()) return false;
                before[i] = BarrelNumericRefresh.snapshot(BarrelNumericRefresh.read(menu, slots[i]));
                if (!owns.getAsBoolean()) return false;
            }
            if (!isRegisteredItem(before[0]) || before[0].getAmount() != 1
                    || !BarrelNumericRefresh.isPrivateTemplate(before[0])
                    || (stored == 0 && before[3] == null && before[4] == null)) return true;
            if (!owns.getAsBoolean()) return false;
            ItemStack[] after = BarrelNumericRefresh.prepare(location, before, stored);
            if (!owns.getAsBoolean()) return false;
            if (after == null) return true;
            if (!BarrelNumericRefresh.isPrivateTemplate(after[0])) return false;
            var preparedContents = BarrelContents.inspect(stored, Utils.unKeyItem(after[0]), after[3], after[4],
                    this::matchMeta, ItemStack::getAmount);
            long physicalTotal = (long) stored
                    + (before[3] == null ? 0 : before[3].getAmount())
                    + (before[4] == null ? 0 : before[4].getAmount());
            if (!preparedContents.safe() || preparedContents.amount() != physicalTotal) return false;
            try {
                if (!BarrelTextureSlots.publish(before, after, index -> BarrelNumericRefresh.read(menu, slots[index]),
                        (index, value) -> menu.replaceExistingItem(slots[index], value, false),
                        BarrelNumericRefresh::snapshot, owns, BarrelNumericRefresh::isActive, menu::markDirty)) {
                    return false;
                }
            } catch (BarrelTextureSlots.Failure failure) {
                // A fully restored owner can be retried. An ambiguous group
                // must not participate in transfers until inspected. Never
                // lock an unrelated replacement owner.
                if (!failure.restored() && owns.getAsBoolean()) {
                    menu.lock();
                }
                FluffyMachines.getInstance().getLogger().log(Level.SEVERE,
                        "Barrel numeric texture transaction stopped; review its Doctor backup.", failure);
                return false;
            }
            // Normal ticker display/status reconciliation now sees the new
            // private identity. The normal dirty-save path persists the group.
            // No balance or configuration is written by this migration.
            return owns.getAsBoolean();
        } catch (RuntimeException | LinkageError failure) {
            FluffyMachines.getInstance().getLogger().log(Level.WARNING,
                    "Barrel numeric texture refresh deferred; no balance correction attempted.", failure);
            return false;
        } finally {
            activeDeliveries.remove(location);
        }
    }

    void acceptInput(BlockMenu inv, Block b, int slot, int capacity) {
        ItemStack item = inv.getItemInSlot(slot);
        if (!isRealItem(item)) return;
        int stored = getStored(b);
        if (stored < 0) return;
        ItemStack display = inv.getItemInSlot(DISPLAY_SLOT);
        if (!isRegisteredItem(display)) {
            if (stored == 0 && capacity > 0) registerItem(b, inv, slot, item, capacity, stored);
            return;
        }
        if (!matchMeta(Utils.unKeyItem(display), item)) return;
        if (stored < capacity) {
            // Only credit the amount actually removed from the physical input.
            // Storage moves physical stacks. Recipe/virtual consumption may
            // change their identity or leave the original quantity untouched.
            storeItem(b, inv, slot, item, capacity, stored,
                    Math.min(item.getAmount(), capacity - stored));
        } else if (isTrashEnabled(b)) {
            inv.replaceExistingItem(slot, null);
        }
    }
    void pushOutput(BlockMenu inv, Block b, int capacity) {
        ItemStack displayItem = inv.getItemInSlot(DISPLAY_SLOT);
        if (displayItem != null && displayItem.getType() != Material.BARRIER) {

            int stored = getStored(b);

            // Output stack
            if (stored > displayItem.getMaxStackSize()) {

                ItemStack clone = new CustomItemStack(Utils.unKeyItem(displayItem), displayItem.getMaxStackSize());

                transferOutput(inv, b, capacity, stored, clone);

            } else if (stored > 0) {   // Output remaining

                ItemStack clone = new CustomItemStack(Utils.unKeyItem(displayItem), stored);
                transferOutput(inv, b, capacity, stored, clone);
            }
        }
    }

    /** Move output first, then subtract only the amount confirmed accepted by the menu. */
    private void transferOutput(BlockMenu inv, Block b, int capacity, int stored, ItemStack offered) {
        ItemStack remainder = inv.pushItem(offered, OUTPUT_SLOTS);
        int notInserted = remainder == null ? 0 : remainder.getAmount();
        int accepted = BarrelTransferMath.accepted(offered.getAmount(), notInserted);
        if (accepted > 0) {
            setStored(b, stored - accepted);
            updateMenu(b, inv, false, capacity);
        }
    }

    private void registerItem(Block b, BlockMenu inv, int slot, ItemStack item, int capacity, int stored) {
        // Capture the exact original identity before the physical debit.
        // An unconsumed input must never register an empty barrel.
        ItemStack registered = new CustomItemStack(Utils.keyItem(item), 1);
        int credited = debitPhysicalSlot(inv, slot, item, Math.min(item.getAmount(), capacity));
        if (credited <= 0) return;
        inv.replaceExistingItem(DISPLAY_SLOT, registered);
        setStored(b, stored + credited);
        updateMenu(b, inv, false, capacity);
    }

    private void storeItem(Block b, BlockMenu inv, int slot, ItemStack item, int capacity,
                           int stored, int requested) {
        int credited = debitPhysicalSlot(inv, slot, item, requested);
        if (credited <= 0) return;
        setStored(b, stored + credited);
        updateMenu(b, inv, false, capacity);
    }

    /**
     * Move a physical quantity without invoking recipe/virtual consumers or
     * preset replacement callbacks. Those APIs can transform a remainder or
     * report a handled no-op and are not physical transfer receipts. Retain the
     * exact original metadata, reject a locked/stale slot before writing, then
     * verify its physical delta before crediting reserve. Never restore a
     * snapshot over an unexpected foreign replacement.
     */
    private int debitPhysicalSlot(BlockMenu inv, int slot, ItemStack expected, int requested) {
        if (inv.locked()) return -1;
        ItemStack physical = inv.getItemInSlot(slot);
        if (!isRealItem(physical) || requested <= 0 || requested > physical.getAmount()
                || !physical.equals(expected)) return -1;
        ItemStack before = physical.clone();
        ItemStack remainder = before.clone();
        remainder.setAmount(before.getAmount() - requested);
        inv.replaceExistingItem(slot, remainder.getAmount() > 0 ? remainder : null, false);
        ItemStack after = inv.getItemInSlot(slot);
        boolean remains = isRealItem(after);
        int remaining = remains ? after.getAmount() : 0;
        return BarrelInputAccounting.consumed(before.getAmount(), remaining, requested,
                !remains || before.isSimilar(after));
    }
    private static boolean isRealItem(ItemStack item) {
        return item != null && !item.getType().isAir() && item.getAmount() > 0;
    }

    private static boolean isRegisteredItem(ItemStack item) {
        return isRealItem(item) && item.getType() != Material.BARRIER;
    }

    /** Includes the two real output stacks; never changes their metadata. */
    public BarrelContents<ItemStack> visibleContents(Block b) {
        BlockMenu menu = StorageCacheUtils.getMenu(b.getLocation());
        if (menu == null) return BarrelContents.inspect(-1, null, null, null, this::matchMeta, ItemStack::getAmount);
        return inspectContents(menu, b);
    }

    private BarrelContents<ItemStack> inspectContents(BlockMenu menu, Block b) {
        return inspectContents(menu, getStored(b));
    }

    private BarrelContents<ItemStack> inspectContents(BlockMenu menu, int stored) {
        ItemStack display = menu.getItemInSlot(DISPLAY_SLOT);
        ItemStack first = menu.getItemInSlot(OUTPUT_SLOTS[0]);
        ItemStack second = menu.getItemInSlot(OUTPUT_SLOTS[1]);
        return BarrelContents.inspect(stored,
                isRegisteredItem(display) ? Utils.unKeyItem(display) : null,
                isRealItem(first) ? first : null, isRealItem(second) ? second : null,
                this::matchMeta, ItemStack::getAmount);
    }

    /**
     * Read-only inspection of the same loaded menu, saved reserve and strict
     * identity predicate that the normal Barrel display uses. Doctor must not
     * infer that a zero saved reserve means that physical outputs are empty.
     * This method does not edit, consume or canonicalize any item.
     */
    public BarrelContents<ItemStack> inspectForDoctor(BlockMenu menu, int stored) {
        return inspectContents(menu, stored);
    }

    /**
     * Only classify real Cargo input items that production acceptance already
     * rejects under the exact existing Slimefun ID/PDC/presentation rules.
     * A missing registered template is not permission to compare by ID alone.
     */
    public long incompatiblePendingInputCountForDoctor(BlockMenu menu) {
        return incompatiblePendingInputCount(menu, menu.getItemInSlot(DISPLAY_SLOT));
    }

    private boolean syncRegistration(BlockMenu menu, Block b, int capacity) {
        BarrelContents<ItemStack> contents = inspectContents(menu, b);
        if (!contents.safe()) return false;
        ItemStack current = menu.getItemInSlot(DISPLAY_SLOT);
        if (contents.item() != null && !isRegisteredItem(current)) {
            menu.replaceExistingItem(DISPLAY_SLOT, new CustomItemStack(Utils.keyItem(contents.item()), 1));
            updateMenu(b, menu, false, capacity);
        } else if (contents.item() == null && isRegisteredItem(current)) {
            updateMenu(b, menu, false, capacity);
        } else if (contents.item() != null && restoreCanonicalPresentation(menu)) {
            // Cosmetic source-template repair only. Keep every persisted reserve
            // count and physical output stack untouched; regenerated outputs use
            // the canonical current addon formatting on subsequent tick passes.
            updateMenu(b, menu, false, capacity);
        }
        return true;
    }

    /**
     * Re-encode the private display template only when the current registered
     * Slimefun item has the exact same ID, visible text and non-cosmetic meta.
     * Never rewrite player inventories or physically buffered output items.
     */
    private boolean restoreCanonicalPresentation(BlockMenu menu) {
        ItemStack keyed = menu.getItemInSlot(DISPLAY_SLOT);
        if (!isRegisteredItem(keyed)) return false;
        ItemStack storedTemplate = Utils.unKeyItem(keyed);
        String itemId = Slimefun.getItemDataService()
                .getItemData(storedTemplate.getItemMeta()).orElse(null);
        if (itemId == null) return false;
        SlimefunItem currentItem = SlimefunItem.getById(itemId);
        if (currentItem == null) return false;
        ItemStack canonical = currentItem.getItem().clone();
        canonical.setAmount(1);
        if (storedTemplate.isSimilar(canonical) || !matchMeta(storedTemplate, canonical)) {
            return false;
        }
        menu.replaceExistingItem(DISPLAY_SLOT, Utils.keyItem(canonical));
        return true;
    }

    /**
     * This method checks if two items have the same metadata
     *
     * @param item1 is the first item to compare
     * @param item2 is the second item to compare
     * @return if the items have the same meta
     */
    private boolean matchMeta(ItemStack item1, ItemStack item2) {
        // Type checks are cheaper and avoid unnecessary metadata comparisons.
        if (!item1.getType().equals(item2.getType())) {
            return false;
        }
        if (!item1.hasItemMeta() && !item2.hasItemMeta()) {
            return true;
        }
        if (item1.hasItemMeta() != item2.hasItemMeta()) {
            return false;
        }
        ItemMeta first = item1.getItemMeta();
        ItemMeta second = item2.getItemMeta();
        // Check Slimefun identity before even considering ItemMeta equality. This also
        // prevents unusual or custom ItemMeta equality implementations from treating
        // physically identical-looking items with different registered IDs as equal.
        String firstId = Slimefun.getItemDataService().getItemData(first).orElse(null);
        String secondId = Slimefun.getItemDataService().getItemData(second).orElse(null);
        if (!java.util.Objects.equals(firstId, secondId)) return false;
        if (first.equals(second)) return item1.isSimilar(item2);

        // Only provably harmless legacy Adventure wrappers and redundant FALSE
        // root decorations are cosmetic. Visible-text equality alone is NOT
        // identity: colors, hover/click events, insertion and italic lore matter.
        // Compare only for a confirmed, identical Slimefun PDC item ID;
        // preserve every other metadata field (model, custom data, enchantments,
        // attributes, nested PDC, etc.). Unknown/vanilla items remain strict.
        if (firstId == null) return false;
        return presentationOnlyDifference(item1, item2);
    }
    static boolean presentationOnlyDifference(ItemStack one, ItemStack two) {
        ItemStack firstItem = one.clone();
        ItemStack secondItem = two.clone();
        ItemMeta first = firstItem.getItemMeta();
        ItemMeta second = secondItem.getItemMeta();
        Component firstName = first.displayName();
        Component secondName = second.displayName();
        if (firstName == null ? secondName != null
                : !samePlainDisplayName(firstName, secondName)) return false;
        if (!samePlainLore(first.lore(), second.lore())) return false;

        // Strip only the presentation components FROM INDEPENDENT STACK CLONES.
        // ItemStack.isSimilar retains stricter comparison of additional data
        // components not represented by ItemMeta.equals. Real stacks, lore and
        // PDC remain untouched.
        first.displayName(null);
        second.displayName(null);
        first.lore(null);
        second.lore(null);
        firstItem.setItemMeta(first);
        secondItem.setItemMeta(second);
        return firstItem.isSimilar(secondItem);
    }
    /**
     * Keep the existing package-local name for compatibility with the baseline
     * tests, but compare semantic Adventure components rather than plain text.
     * PlainText serialization drops color, events, insertion and decoration.
     *
     * A truly empty, unstyled one-child root is a harmless legacy JSON wrapper.
     * Only explicitly FALSE root decorations whose vanilla defaults are already
     * false may be removed. In particular, ITALIC false is meaningful for
     * Minecraft item names/lore and must never be erased.
     */
    static boolean samePlainDisplayName(Component first, Component second) {
        if (first == null || second == null) return false;
        return normalizedItemRoot(first).equals(normalizedItemRoot(second));
    }

    private static Component normalizedItemRoot(Component input) {
        Component root = input;
        // Normalize one root at a time: clearing redundant FALSE decorations
        // may turn an otherwise empty legacy wrapper into an unstyled one.
        // Only then is it safe to unwrap its sole child. Never discard
        // ITALIC, color, events, insertion, or sibling components.
        while (true) {
            Style rootStyle = root.style();
            Style.Builder normalized = rootStyle.toBuilder();
            for (TextDecoration decoration : new TextDecoration[] {
                    TextDecoration.BOLD, TextDecoration.UNDERLINED,
                    TextDecoration.STRIKETHROUGH, TextDecoration.OBFUSCATED }) {
                if (rootStyle.decoration(decoration) == TextDecoration.State.FALSE) {
                    normalized.decoration(decoration, TextDecoration.State.NOT_SET);
                }
            }
            root = root.style(normalized.build());

            if (root instanceof TextComponent text
                    && text.content().isEmpty()
                    && text.style().equals(Style.empty())
                    && text.children().size() == 1) {
                root = text.children().get(0);
            } else {
                return root;
            }
        }
    }

    static boolean samePlainLore(List<Component> first, List<Component> second) {
        if (first == null || second == null) return first == second;
        if (first.size() != second.size()) return false;
        for (int i = 0; i < first.size(); i++) {
            if (!samePlainDisplayName(first.get(i), second.get(i))) return false;
        }
        return true;
    }

    /**
     * This method updates the barrel's menu and hologram displays
     *
     * @param b   is the barrel block
     * @param inv is the barrel's inventory
     */
    public void updateMenu(Block b, BlockMenu inv, boolean force, int capacity) {
        int stored = getStored(b);
        String itemName = "";
        ItemStack item = inv.getItemInSlot(DISPLAY_SLOT);
        if (item == null) {
            return;
        }
        String storedPercent = doubleRoundAndFade((double) stored / (double) capacity * 100);
        String storedStacks =
            doubleRoundAndFade((double) stored / (double) inv.getItemInSlot(DISPLAY_SLOT).getMaxStackSize());
        // A barrel has two physical output slots in addition to its saved count.
        // Include these in the displayed total; never rewrite the saved counter.
        refreshStatus(inv, stored, capacity);
        if (inv.getItemInSlot(DISPLAY_SLOT) != null) {
            itemName = Utils.getViewableName(inv.getItemInSlot(DISPLAY_SLOT));
        }

        if (showHologram.getValue() && isHologramEnabled(b)) {
            BarrelContents<ItemStack> contents = inspectContents(inv, stored);
            if (contents.safe()) {
                long visible = contents.amount();
                String visiblePercent = capacity > 0
                        ? doubleRoundAndFade((double) visible / capacity * 100) : "0";
                updateHologram(b, itemName, " &9x" + visible + " &7(" + visiblePercent + "&7%)");
            } else {
                updateHologram(b, itemName, "&cStorage needs review");
            }
        }
        if (stored == 0 && !isRealItem(inv.getItemInSlot(OUTPUT_SLOTS[0]))
                && !isRealItem(inv.getItemInSlot(OUTPUT_SLOTS[1]))) {
            inv.replaceExistingItem(DISPLAY_SLOT, new CustomItemStack(Material.BARRIER, "&cNo item"));
            if (showHologram.getValue() && isHologramEnabled(b)) {
                updateHologram(b, null, "&cNo item");
            }
        }
    }
    private void refreshStatus(BlockMenu menu, int stored, int capacity) {
        BarrelContents<ItemStack> contents = inspectContents(menu, stored);
        ItemStack expected;
        if (!contents.safe()) {
            // Never claim a misleading zero or combine mismatched physical stacks.
            expected = new CustomItemStack(Material.RED_STAINED_GLASS_PANE,
                    "&cStorage needs review", "&7" + contents.rejection().explanation(),
                    "&cDo not break this barrel; ask an administrator");
        } else {
            long total = contents.amount();
            ItemStack display = menu.getItemInSlot(DISPLAY_SLOT);
            long rejected = incompatiblePendingInputCount(menu, display);
            if (rejected > 0) {
                // Cargo can deliver into input slots while the barrel correctly refuses
                // to combine different owner/PDC/Adventure identities. The saved reserve
                // may legitimately be zero because the output buffers hold all stock.
                // Make the pending items visible without consuming or normalizing them.
                expected = new CustomItemStack(Material.ORANGE_STAINED_GLASS_PANE,
                        "&6Cargo input identity mismatch",
                        "&7Stored items: &e" + total + " / " + capacity,
                        "&e" + rejected + " item(s) remain in Cargo input slots",
                        "&cItem metadata differs from registered contents",
                        "&7Nothing was consumed or repaired");
            } else {
                int stackSize = display == null ? 64 : Math.max(1, display.getMaxStackSize());
                String percent = capacity > 0 ? doubleRoundAndFade((double) total / capacity * 100) : "0";
                String stacks = doubleRoundAndFade((double) total / stackSize);
                expected = new CustomItemStack(Material.LIME_STAINED_GLASS_PANE,
                        "&6Stored items: &e" + total + " / " + capacity,
                        "&b" + stacks + " stacks &8| &7" + percent + "&7%",
                        "&7Includes both output slots");
            }
        }
        if (!expected.equals(menu.getItemInSlot(STATUS_SLOT))) {
            menu.replaceExistingItem(STATUS_SLOT, expected);
        }
    }

    /**
     * Diagnostic only: this never admits or rewrites pending Cargo items.
     * Reuse the same strict owner/PDC/presentation match that guards acceptance.
     */
    private long incompatiblePendingInputCount(BlockMenu menu, ItemStack display) {
        if (!isRegisteredItem(display)) return 0L;
        ItemStack template = Utils.unKeyItem(display);
        long rejected = 0L;
        for (int slot : INPUT_SLOTS) {
            ItemStack candidate = menu.getItemInSlot(slot);
            if (isRealItem(candidate) && !matchMeta(template, candidate)) {
                rejected += candidate.getAmount();
            }
        }
        return rejected;
    }

    /**
     * This method toggles if a hologram is present above the barrel.
     *
     * @param b is the block the hologram is linked to
     */
    private void toggleHolo(Block b, int capacity) {
        if (isHologramEnabled(b)) {
            putBlockData(b, HOLOGRAM_TOGGLE_SLOT, "holo", HOLOGRAM_OFF_ITEM, false);
            removeHologram(b);
        } else {
            putBlockData(b, HOLOGRAM_TOGGLE_SLOT, "holo", HOLOGRAM_ON_ITEM, true);
            updateMenu(b, StorageCacheUtils.getMenu(b.getLocation()), false, capacity);
        }
    }
    /**
     * Toggle auto dispose status of barrel
     */
    private void toggleTrash(Block b) {
        if (isTrashEnabled(b)) {
            putBlockData(b, TRASH_TOGGLE_SLOT, "trash", TRASH_OFF_ITEM, false);
        } else {
            putBlockData(b, TRASH_TOGGLE_SLOT, "trash", TRASH_ON_ITEM, true);
        }
    }

    /**
     * Holograms default to disabled when no per-barrel value has been saved.
     */
    private boolean isHologramEnabled(Block b) {
        return "true".equals(StorageCacheUtils.getData(b.getLocation(), "holo"));
    }

    /**
     * Excess-input voiding defaults to enabled when no per-barrel value has been saved.
     */
    private boolean isTrashEnabled(Block b) {
        String value = StorageCacheUtils.getData(b.getLocation(), "trash");
        return value == null || "true".equals(value);
    }

    /**
     * Sets a key in BlockStorage and replaces an item
     */
    private void putBlockData(Block b, int slot, String key, ItemStack displayItem, boolean data) {
        StorageCacheUtils.setData(b.getLocation(), key, String.valueOf(data));
        StorageCacheUtils.getMenu(b.getLocation()).replaceExistingItem(slot, displayItem);
    }
    public void insertAll(Player p, BlockMenu menu, Block b) {
        if (menu.locked() || activeDeliveries.contains(b.getLocation())) return;
        if (!syncRegistration(menu, b, getCapacity(b))) return;
        ItemStack storedItem = Utils.unKeyItem(menu.getItemInSlot(DISPLAY_SLOT));
        PlayerInventory inv = p.getInventory();
        int capacity = getCapacity(b);

        int stored = getStored(b);
        for (int i = 0; i < inv.getContents().length; i++) {
            ItemStack item = inv.getItem(i);
            if (item == null) {
                continue;
            }
            int amount = item.getAmount();
            if (matchMeta(item, storedItem) && stored >= 0 && stored <= capacity && amount <= capacity - stored) {
                inv.setItem(i, null);
                stored += amount;
            }
        }
        StorageCacheUtils.setData(b.getLocation(), "stored", String.valueOf(stored));
        updateMenu(b, menu, false, capacity);
    }

    public void extract(Player p, BlockMenu menu, Block b, ClickAction action) {
        Location location = b.getLocation();
        if (menu.locked() || activeDeliveries.contains(location)) return;
        if (!syncRegistration(menu, b, getCapacity(b))) return;
        ItemStack storedItem = getStoredItem(b);
        int capacity = getCapacity(b);

        PlayerInventory inv = p.getInventory();
        int stored = getStored(b);
        // Extract single
        if (action.isRightClicked()) {
            if (!activeDeliveries.add(location)) return;
            try {
                if (stored > 0) {
                    if (deliverSingle(p, storedItem)) {
                        setStored(b, stored - 1);
                        updateMenu(b, menu, false, capacity);
                    }
                    return;
                }
                for (int slot : OUTPUT_SLOTS) {
                    ItemStack buffered = menu.getItemInSlot(slot);
                    if (isRealItem(buffered)) {
                        ItemStack expected = buffered.clone();
                        if (deliverSingle(p, expected)
                                && debitPhysicalSlot(menu, slot, expected, 1) == 1) {
                            updateMenu(b, menu, false, capacity);
                        }
                        return;
                    }
                }
                Utils.send(p, "&cThis Fluffy Barrel is empty!");
            } finally {
                activeDeliveries.remove(location);
            }
            return;
        }
        if (storedItem.getType() == Material.BARRIER) {
            Utils.send(p, "&cThis Fluffy Barrel is empty!");
            return;
        }

        // Extract all
        ItemStack[] contents = inv.getStorageContents().clone();
        int maxStackSize = storedItem.getMaxStackSize();
        int outI = 0;

        for (int i = 0; i < contents.length; i++) {
            if (contents[i] == null) {
                if (stored >= maxStackSize) {
                    inv.setItem(i, new CustomItemStack(storedItem, maxStackSize));
                    stored -= maxStackSize;
                } else if (stored > 0) {
                    inv.setItem(i, new CustomItemStack(storedItem, stored));
                    stored = 0;
                } else {
                    // Cargo can remove the first output while the second still holds
                    // matching items. Skip empty *barrel* slots without skipping every
                    // remaining free player slot or indexing beyond the two outputs.
                    while (outI < OUTPUT_SLOTS.length
                            && !isRealItem(menu.getItemInSlot(OUTPUT_SLOTS[outI]))) {
                        outI++;
                    }
                    if (outI >= OUTPUT_SLOTS.length) {
                        break;
                    }
                    ItemStack item = menu.getItemInSlot(OUTPUT_SLOTS[outI]);

                    inv.setItem(i, item.clone());
                    menu.replaceExistingItem(OUTPUT_SLOTS[outI], null);

                    outI++;
                }
            }
        }

        setStored(b, stored);
        updateMenu(b, menu, false, capacity);
    }
    /**
     * For a single item, a native inventory acceptance or a live, exact spawn
     * is the delivery receipt. Keep the source untouched on a rejected drop.
     * Capture before listeners run, so an interrupted or deferred spawn cannot
     * leave an unaccounted attempt-owned entity behind.
     */
    private boolean deliverSingle(Player player, ItemStack source) {
        ItemStack expected = source.clone();
        expected.setAmount(1);
        var leftovers = player.getInventory().addItem(expected.clone());
        if (leftovers.isEmpty()) return true;

        return deliverDrop(player.getLocation(), expected, true);
    }

    /** Capture the attempt-owned entity before native spawn listeners run. */
    private boolean deliverDrop(Location destination, ItemStack expected, boolean natural) {
        if (!destination.getChunk().isEntitiesLoaded()) return false;
        Item[] created = new Item[1];
        try {
            if (natural) {
                destination.getWorld().dropItemNaturally(destination, expected.clone(), entity -> created[0] = entity);
            } else {
                destination.getWorld().dropItem(destination, expected.clone(), entity -> created[0] = entity);
            }
        } catch (RuntimeException failure) {
            Bukkit.getLogger().log(Level.WARNING, "Barrel item spawn interrupted at " + destination, failure);
        }
        Item entity = created[0];
        if (entity == null) return false;
        if (!entity.isValid() || entity.isDead()) {
            entity.remove();
            return false;
        }
        ItemStack actual = entity.getItemStack();
        if (actual.getAmount() != expected.getAmount() || !expected.isSimilar(actual)) {
            entity.remove();
            return false;
        }
        return true;
    }

    public static String doubleRoundAndFade(double num) {
        // Using same format that is used on lore power
        String formattedString = STORAGE_INDICATOR_FORMAT.format(num);
        if (formattedString.indexOf('.') != -1) {
            return formattedString.substring(0, formattedString.indexOf('.')) + Utils.color("&8")
                + formattedString.substring(formattedString.indexOf('.')) + Utils.color("&7");
        } else {
            return formattedString;
        }
    }
    public int getStored(Block b) {
        return BarrelTransferMath.parseStored(StorageCacheUtils.getData(b.getLocation(), "stored"));
    }

    public void setStored(Block b, int amount) {
        StorageCacheUtils.setData(b.getLocation(), "stored", String.valueOf(amount));
    }

    public ItemStack getStoredItem(Block b) {
        return Utils.unKeyItem(StorageCacheUtils.getMenu(b.getLocation()).getItemInSlot(DISPLAY_SLOT));
    }
    /**
     * Gets capacity of barrel
     * Includes Block parameter for MiniBarrel
     */
    public int getCapacity(Block b) {
        return barrelCapacity.getValue();
    }

    public static int getDisplayCapacity(Barrel.BarrelType barrel) {
        int capacity = Slimefun.getItemCfg().getInt(barrel.getKey() + ".capacity");
        if (capacity == 0) {
            capacity = barrel.getDefaultSize();
        }

        return capacity;
    }
    @Nonnull
    @Override
    public Vector getHologramOffset(@Nonnull Block b) {
        return new Vector(0.5, 0.9, 0.5);
    }

    public enum BarrelType {
        SMALL(17280000, "&eFluffy Barrel I", Material.BEEHIVE, SlimefunItems.REINFORCED_PLATE, new ItemStack(Material.OAK_LOG)),
        MEDIUM(34560000, "&6Fluffy Barrel II", Material.BARREL, SlimefunItems.REINFORCED_PLATE, new ItemStack(Material.SMOOTH_STONE)),
        BIG(69120000, "&bFluffy Barrel III", Material.SMOKER, SlimefunItems.REINFORCED_PLATE, new ItemStack(Material.BRICKS)),
        LARGE(138240000, "&aFluffy Barrel IV", Material.LODESTONE, SlimefunItems.REINFORCED_PLATE, new ItemStack(Material.IRON_BLOCK)),
        MASSIVE(276480000, "&5Fluffy Barrel V", Material.CRYING_OBSIDIAN, SlimefunItems.REINFORCED_PLATE, new ItemStack(Material.OBSIDIAN)),
        BOTTOMLESS(1728000000, "&cFluffy Barrel VI", Material.RESPAWN_ANCHOR, SlimefunItems.BLISTERING_INGOT_3, SlimefunItems.REINFORCED_PLATE);
        private final int defaultSize;
        private final String displayName;
        private final Material itemMaterial;
        private final ItemStack reinforcement;
        private final ItemStack border;
        BarrelType(int defaultSize, String displayName, Material itemMaterial, ItemStack reinforcement, ItemStack border) {
            this.defaultSize = defaultSize;
            this.displayName = displayName;
            this.itemMaterial = itemMaterial;
            this.reinforcement = reinforcement;
            this.border = border;
        }

        public int getDefaultSize() {
            return defaultSize;
        }
        public String getDisplayName() {
            return displayName;
        }

        public Material getType() {
            return itemMaterial;
        }

        public String getKey() {
            return this.name().toUpperCase() + "_FLUFFY_BARREL";
        }

        public ItemStack getReinforcement() {
            return reinforcement;
        }

        public ItemStack getBorder() {
            return border;
        }
    }

}
