package audit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.ASlimefunDataContainer;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.BlockDataController;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.core.attributes.EnergyNetComponent;
import io.github.thebusybiscuit.slimefun4.core.attributes.Rechargeable;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.ncbpfluffybear.fluffymachines.FluffyMachines;
import io.ncbpfluffybear.fluffymachines.machines.AutoCraftingTable;
import io.ncbpfluffybear.fluffymachines.machines.AdvancedChargingBench;
import io.ncbpfluffybear.fluffymachines.machines.WaterSprinkler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/** Disposable witness only: invokes actual registered production tickers. */
public final class EnergyConservationProbe extends JavaPlugin {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private final List<Map<String, Object>> results = new ArrayList<>();
    private final List<Map<String, Object>> fixtures = new ArrayList<>();
    private final List<Map<String, Object>> restartEncodings = new ArrayList<>();
    private final List<Map<String, Object>> activeRestartEncodings = new ArrayList<>();
    private BlockDataController blocks;
    private World world;
    private boolean running;
    private int fixtureNumber;

    @Override
    public void onEnable() {
        getLogger().info("Energy witness ready; no production behavior is replaced.");
    }

    @Override
    public void onDisable() {
        for (World loaded : Bukkit.getWorlds()) loaded.removePluginChunkTickets(this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (running || args.length != 1 || !(args[0].equals("run") || args[0].equals("run-fixed") || args[0].equals("read"))) {
            sender.sendMessage("Usage: fluffyenergyprobe run|run-fixed|read");
            return true;
        }
        running = true;
        blocks = Slimefun.getDatabaseManager().getBlockDataController();
        world = Bukkit.getWorlds().getFirst();
        // Fixtures are outside spawn. Pause before loading them on either boot.
        Slimefun.getTickerTask().pauseItemTicker("WATER_SPRINKLER");
        Slimefun.getTickerTask().pauseItemTicker("ADVANCED_CHARGING_BENCH");
        Slimefun.getTickerTask().pauseItemTicker("AUTO_TABLE_SAW");
        Slimefun.getTickerTask().pauseItemTicker("AUTO_CRAFTING_TABLE");
        CompletableFuture<Void> phase;
        try {
            if (!args[0].equals("read")) {
                require(world.setGameRule(GameRule.RANDOM_TICK_SPEED, 0), "Random tick rule could not be set");
                world.setTime(6000);
                phase = seed(args[0].equals("run-fixed"));
            } else {
                require(Integer.valueOf(0).equals(world.getGameRuleValue(GameRule.RANDOM_TICK_SPEED)),
                        "Random tick rule did not persist");
                phase = restart();
            }
        } catch (Throwable failure) {
            phase = CompletableFuture.failedFuture(failure);
        }
        phase.whenComplete((unused, failure) -> owner(() -> {
            finish(args[0], failure);
            return null;
        }));
        return true;
    }

    private CompletableFuture<Void> seed(boolean includeRefusalControls) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int crops : new int[] {2, 3}) {
            for (int energy : new int[] {15, 16, 32}) {
                chain = chain.thenCompose(v -> owner(() -> {
                    sprinkler(crops, energy);
                    return (Void) null;
                }));
            }
        }
        chain = chain.thenCompose(v -> owner(() -> {
            // One registered item instance serves all physical bench locations.
            // These real ticks establish the prior tier; no private field writes.
            bench("bench-high-funded", 1, 20, 10, 0);
            bench("bench-low-after-high", 0, 10, 5, 0);
            bench("bench-low-funded", 0, 20, 5, 10);
            bench("bench-high-after-low", 1, 10, 0, 10);
            if (includeRefusalControls) {
                invalidBenchTier("bench-tier-missing", null);
                invalidBenchTier("bench-tier-malformed", "unreadable");
                invalidBenchTier("bench-tier-negative", "-1");
                invalidBenchTier("bench-tier-above-max", "101");
                for (int tier : new int[] {12, 100}) {
                    highTierBench(tier, 0);
                    highTierBench(tier, 128);
                }
                for (String kind : List.of("saw", "crafting")) {
                    for (String mode : List.of("insufficient", "exact", "repeat-one-budget",
                            "repeat-two-budgets", "blocked", "disabled", "invalid")) {
                        crafting(kind, mode);
                    }
                }
            }
            write(getDataFolder().toPath().resolve("fixtures.json"), fixtures);
            world.save();
            return (Void) null;
        }));
        return chain;
    }

    private void sprinkler(int crops, int initialEnergy) {
        String name = "sprinkler-" + crops + "-crops-" + initialEnergy + "j";
        Machine m = create("WATER_SPRINKLER");
        require(m.item instanceof WaterSprinkler, "Registered sprinkler implementation differs");
        WaterSprinkler sprinkler = (WaterSprinkler) m.item;
        require(m.item.getBlockTicker().isSynchronized(), "Sprinkler ticker is not synchronized");
        m.block.getRelative(0, -1, 0).setType(Material.WATER, false);
        int[][] offsets = {{-2, -2}, {-2, -1}, {-1, -2}};
        List<Block> planted = new ArrayList<>();
        for (int i = 0; i < crops; i++) {
            Block crop = m.block.getRelative(offsets[i][0], 0, offsets[i][1]);
            crop.getRelative(0, -1, 0).setType(Material.FARMLAND, false);
            crop.setType(Material.WHEAT, false);
            Ageable data = (Ageable) crop.getBlockData();
            data.setAge(0);
            crop.setBlockData(data, false);
            planted.add(crop);
        }
        // A noncrop state inside the scanned area must remain exact too.
        m.block.getRelative(2, 0, 2).setType(Material.DIAMOND_BLOCK, false);
        m.energy.setCharge(m.location, (long) initialEnergy);
        require(m.energy.getChargeLong(m.location) == initialEnergy, "Sprinkler fixture charge differs");
        Map<String, String> beforeBlocks = blockSnapshot(m.location);
        List<String> beforeMenu = encode(m.menu.getContents());
        Double previousChance = sprinkler.successChance.getValue();
        try {
            sprinkler.successChance.update(1.0);
            require(sprinkler.successChance.getValue() == 1.0, "Deterministic success setting rejected");
            tick(m);
        } finally {
            sprinkler.successChance.update(previousChance);
        }
        int allowed = Math.min(crops, initialEnergy / WaterSprinkler.ENERGY_CONSUMPTION);
        Map<String, String> expected = new LinkedHashMap<>(beforeBlocks);
        List<Integer> ages = new ArrayList<>();
        for (int i = 0; i < crops; i++) {
            Block crop = planted.get(i);
            ages.add(((Ageable) crop.getBlockData()).getAge());
            Ageable expectedData = (Ageable) Bukkit.createBlockData(beforeBlocks.get(key(crop)));
            expectedData.setAge(i < allowed ? 1 : 0);
            expected.put(key(crop), expectedData.getAsString());
        }
        Map<String, String> afterBlocks = blockSnapshot(m.location);
        Check check = new Check();
        check.that(expected.equals(afterBlocks), "Only funded crops grow once; every unrelated block stays exact");
        check.that(m.energy.getChargeLong(m.location) == initialEnergy - allowed * 16L,
                "Debited energy equals the funded operation count");
        check.that(beforeMenu.equals(encode(m.menu.getContents())), "Every native machine-menu byte stays exact");
        check.that(StorageCacheUtils.getMenu(m.location) == m.menu && !m.menu.locked(),
                "Production tick retains the authoritative unlocked menu");
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("crop_ages", ages);
        observation.put("initial_energy", initialEnergy);
        observation.put("actual_energy_after", m.energy.getChargeLong(m.location));
        observation.put("funded_crop_count", allowed);
        observation.put("blocks_before", beforeBlocks);
        observation.put("blocks_after", afterBlocks);
        observation.put("menu_before", beforeMenu);
        observation.put("menu_after", encode(m.menu.getContents()));
        record(name, check, observation);
        retain(name, m, afterBlocks);
    }

    private void bench(String name, int tier, int initialEnergy, float expectedItemCharge, long expectedEnergy) {
        Machine m = create("ADVANCED_CHARGING_BENCH");
        require(m.item instanceof AdvancedChargingBench, "Registered bench implementation differs");
        AdvancedChargingBench bench = (AdvancedChargingBench) m.item;
        m.data.setData("tier", Integer.toString(tier));
        int capacityBefore = bench.getCapacity();
        int consumptionBefore = bench.getEnergyConsumption();
        m.energy.setCharge(m.location, (long) initialEnergy);
        require(m.energy.getChargeLong(m.location) == initialEnergy, "Bench fixture charge differs");
        SlimefunItem jetpack = SlimefunItem.getById("DURALUMIN_JETPACK");
        require(jetpack instanceof Rechargeable, "Actual registered rechargeable item unavailable");
        Rechargeable rechargeable = (Rechargeable) jetpack;
        ItemStack input = nativeCopy(jetpack.getItem());
        input.editMeta(meta -> {
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "owner"), PersistentDataType.STRING, name);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "ledger"), PersistentDataType.LONG, 9_007_199_254_741_111L);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "payload"), PersistentDataType.BYTE_ARRAY, new byte[] {-1, 0, 42});
        });
        rechargeable.setItemCharge(input, 0);
        int[] slots = bench.getInputSlots();
        require(slots.length >= 2, "Bench fixture requires two input slots");
        m.menu.replaceExistingItem(slots[0], input.clone());
        ItemStack sentinel = new ItemStack(Material.DIRT, 13);
        sentinel.editMeta(meta -> meta.getPersistentDataContainer().set(new NamespacedKey(this, "sentinel"),
                PersistentDataType.STRING, name + "-unrelated"));
        m.menu.replaceExistingItem(slots[1], sentinel);
        ItemStack[] before = copy(m.menu.getContents());
        Map<String, String> beforeBlocks = blockSnapshot(m.location);
        ItemStack[] expected = copy(before);
        if (expectedItemCharge > 0) rechargeable.setItemCharge(expected[slots[0]], expectedItemCharge);
        tick(m);
        ItemStack charged = m.menu.getItemInSlot(slots[0]);
        Check check = new Check();
        check.that(rechargeable.getItemCharge(charged) == expectedItemCharge,
                "Charge uses this physical bench's tier and its own sufficient budget");
        check.that(m.energy.getChargeLong(m.location) == expectedEnergy,
                "Per-location tier determines energy debit without a previous machine's allowance");
        check.that(Arrays.equals(expected, m.menu.getContents()),
                "Whole native menu matches the expected charge change; unrelated slots/metadata/counts stay exact");
        check.that(beforeBlocks.equals(blockSnapshot(m.location)), "Charging leaves all world block states exact");
        check.that(Integer.toString(tier).equals(m.data.getData("tier")), "Saved per-block upgrade tier remains exact");
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("tier", tier);
        observation.put("initial_energy", initialEnergy);
        observation.put("energy_after", m.energy.getChargeLong(m.location));
        observation.put("item_charge_after", rechargeable.getItemCharge(charged));
        observation.put("expected_item_charge", expectedItemCharge);
        observation.put("shared_capacity_before", capacityBefore);
        observation.put("shared_capacity_after", bench.getCapacity());
        observation.put("shared_consumption_before", consumptionBefore);
        observation.put("shared_consumption_after", bench.getEnergyConsumption());
        observation.put("menu_before", encode(before));
        observation.put("menu_expected", encode(expected));
        observation.put("menu_after", encode(m.menu.getContents()));
        record(name, check, observation);
        retain(name, m, blockSnapshot(m.location));
    }

    private void invalidBenchTier(String name, String rawTier) {
        Machine m = create("ADVANCED_CHARGING_BENCH");
        require(m.item instanceof AdvancedChargingBench, "Registered bench implementation differs");
        AdvancedChargingBench bench = (AdvancedChargingBench) m.item;
        if (rawTier == null) m.data.removeData("tier"); else m.data.setData("tier", rawTier);
        // Stage a historical persisted charge directly, using the public data
        // container. This exceeds tier 101's cost so insufficient funds cannot
        // accidentally make that refusal pass. It is not a network allocation.
        m.data.setData("energy-charge", "2000");
        boolean localAdmission = hasLocationAwareAdmission();
        long expectedReadableCharge = localAdmission ? 0 : 2000;
        long readableBefore = m.energy.getChargeLong(m.location);
        require("2000".equals(m.data.getData("energy-charge")) && readableBefore == expectedReadableCharge,
                "Historical fixture storage or explicit core read-admission contract differs");
        SlimefunItem jetpack = SlimefunItem.getById("DURALUMIN_JETPACK");
        require(jetpack instanceof Rechargeable, "Actual registered rechargeable item unavailable");
        Rechargeable rechargeable = (Rechargeable) jetpack;
        ItemStack input = nativeCopy(jetpack.getItem());
        input.editMeta(meta -> {
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "owner"), PersistentDataType.STRING, name);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "ledger"), PersistentDataType.LONG, 9_007_199_254_741_111L);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "payload"), PersistentDataType.BYTE_ARRAY, new byte[] {-1, 0, 42});
        });
        rechargeable.setItemCharge(input, 0);
        int[] slots = bench.getInputSlots();
        require(slots.length >= 2, "Bench fixture requires two input slots");
        m.menu.replaceExistingItem(slots[0], input);
        ItemStack sentinel = new ItemStack(Material.DIRT, 13);
        sentinel.editMeta(meta -> meta.getPersistentDataContainer().set(new NamespacedKey(this, "sentinel"),
                PersistentDataType.STRING, name + "-unrelated"));
        m.menu.replaceExistingItem(slots[1], sentinel);
        List<String> beforeMenu = encode(m.menu.getContents());
        Map<String, String> beforeBlocks = blockSnapshot(m.location);
        int capacityBefore = bench.getCapacity();
        int consumptionBefore = bench.getEnergyConsumption();
        tick(m);
        Check check = new Check();
        check.that(m.energy.getChargeLong(m.location) == expectedReadableCharge
                && "2000".equals(m.data.getData("energy-charge")),
                "Invalid-tier refusal preserves exact historical stored energy without clamping");
        check.that(java.util.Objects.equals(rawTier, m.data.getData("tier")),
                "Absent or invalid tier is preserved without inventing or rewriting it");
        check.that(beforeMenu.equals(encode(m.menu.getContents())),
                "Refusal preserves every native menu byte, item charge, typed PDC, amount and slot");
        check.that(beforeBlocks.equals(blockSnapshot(m.location)), "Refusal preserves all world block states");
        check.that(capacityBefore == bench.getCapacity() && consumptionBefore == bench.getEnergyConsumption(),
                "Refusal does not alter the existing shared compatibility bridge");
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("raw_tier", rawTier);
        observation.put("historical_stored_energy", 2000);
        observation.put("energy_after", m.energy.getChargeLong(m.location));
        observation.put("location_aware_admission", localAdmission);
        observation.put("readable_energy_before", readableBefore);
        observation.put("raw_energy_before", "2000");
        observation.put("raw_energy_after", m.data.getData("energy-charge"));
        observation.put("item_charge_after", rechargeable.getItemCharge(m.menu.getItemInSlot(slots[0])));
        observation.put("menu_before", beforeMenu);
        observation.put("menu_after", encode(m.menu.getContents()));
        record(name, check, observation);
        retain(name, m, beforeBlocks);
    }

    private static boolean hasLocationAwareAdmission() {
        try {
            return EnergyNetComponent.class.getMethod("isChargeable", Location.class, ASlimefunDataContainer.class)
                    .getReturnType() == boolean.class;
        } catch (NoSuchMethodException olderCore) {
            return false;
        }
    }

    private void highTierBench(int tier, int initialEnergy) {
        String name = "bench-startup-tier-" + tier + "-" + initialEnergy + "j";
        Machine m = create("ADVANCED_CHARGING_BENCH");
        m.data.setData("tier", Integer.toString(tier));
        m.energy.setCharge(m.location, (long) initialEnergy);
        require(m.energy.getChargeLong(m.location) == initialEnergy, "High-tier fixture energy differs");
        SlimefunItem device = SlimefunItem.getById("BIG_PORTABLE_CHARGER");
        require(device instanceof Rechargeable, "Registered high-capacity rechargeable unavailable");
        Rechargeable rechargeable = (Rechargeable) device;
        ItemStack input = nativeCopy(device.getItem());
        require(rechargeable.getMaxItemCharge(input) >= 1010, "Rechargeable cannot hold both tier-100 operations");
        input.editMeta(meta -> {
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "owner"), PersistentDataType.STRING, name);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "ledger"), PersistentDataType.LONG, 9_007_199_254_741_111L);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "payload"), PersistentDataType.BYTE_ARRAY, new byte[] {-1, 0, 42});
        });
        rechargeable.setItemCharge(input, 0);
        AdvancedChargingBench bench = (AdvancedChargingBench) m.item;
        int[] slots = bench.getInputSlots();
        require(slots.length >= 2, "High-tier fixture requires two input slots");
        m.menu.replaceExistingItem(slots[0], input);
        ItemStack sentinel = new ItemStack(Material.DIRT, 13);
        sentinel.editMeta(meta -> meta.getPersistentDataContainer().set(new NamespacedKey(this, "sentinel"),
                PersistentDataType.STRING, name + "-unrelated"));
        m.menu.replaceExistingItem(slots[1], sentinel);
        exerciseHighTier(name, m, tier, false);
        retain(name, m, blockSnapshot(m.location));
        fixtures.getLast().put("refill_after_restart", initialEnergy == 0);
    }

    private void warmLowTierBridge() {
        // A real valid low-tier machine establishes the same bridge value as
        // startup, without touching private implementation fields.
        Machine low = create("ADVANCED_CHARGING_BENCH");
        low.data.setData("tier", "0");
        low.energy.setCharge(low.location, 10L);
        List<String> menu = encode(low.menu.getContents());
        tick(low);
        AdvancedChargingBench bench = (AdvancedChargingBench) low.item;
        require(bench.getCapacity() == 128 && bench.getEnergyConsumption() == 10,
                "Public low-tier tick did not establish the default bridge");
        require(low.energy.getChargeLong(low.location) == 10 && menu.equals(encode(low.menu.getContents())),
                "Empty low-tier warmup unexpectedly consumed energy or changed items");
    }

    private void exerciseHighTier(String name, Machine m, int tier, boolean afterRestart) {
        require(m.item instanceof AdvancedChargingBench, "High-tier implementation differs");
        AdvancedChargingBench bench = (AdvancedChargingBench) m.item;
        int inputSlot = bench.getInputSlots()[0];
        ItemStack item = m.menu.getItemInSlot(inputSlot);
        SlimefunItem sfItem = SlimefunItem.getByItem(item);
        require(sfItem instanceof Rechargeable, "High-tier rechargeable identity was lost");
        Rechargeable rechargeable = (Rechargeable) sfItem;
        float itemBefore = rechargeable.getItemCharge(item);
        float increment = 5F * (tier + 1);
        long cost = 10L * (tier + 1);
        require(rechargeable.getMaxItemCharge(item) >= itemBefore + increment, "Refill oracle would saturate the item");
        long energyBefore = m.energy.getChargeLong(m.location);
        require(energyBefore < cost, "High-tier startup must begin below its real cost");
        ItemStack[] menuBefore = copy(m.menu.getContents());
        List<String> menuBytesBefore = encode(menuBefore);
        Map<String, String> worldBefore = blockSnapshot(m.location);
        warmLowTierBridge();
        tick(m);
        int advertisedAfterFirstTick = bench.getCapacity();
        long energyAfterFirstTick = m.energy.getChargeLong(m.location);
        List<String> menuAfterFirstTick = encode(m.menu.getContents());
        // This is the actual core public refill path. Do not stage raw charge
        // or raise a shared capacity from the helper to make it succeed.
        m.energy.addCharge(m.location, cost - energyAfterFirstTick);
        long energyAfterRefill = m.energy.getChargeLong(m.location);
        ItemStack[] expected = copy(menuBefore);
        rechargeable.setItemCharge(expected[inputSlot], itemBefore + increment);
        tick(m);
        Check check = new Check();
        check.that(energyAfterFirstTick == energyBefore && menuBytesBefore.equals(menuAfterFirstTick),
                "Unfunded high-tier startup preserves energy and every native item byte");
        check.that(advertisedAfterFirstTick == 128 * (tier + 1),
                "Valid high-tier startup advertises capacity before funded admission");
        check.that(energyAfterRefill == cost, "Public refill can reach this high-tier machine's actual cost");
        check.that(m.energy.getChargeLong(m.location) == 0,
                "Exactly one funded high-tier operation debits the complete local cost");
        check.that(rechargeable.getItemCharge(m.menu.getItemInSlot(inputSlot)) == itemBefore + increment,
                "High-tier operation adds the exact charge increment without saturation");
        check.that(Arrays.equals(expected, m.menu.getContents()),
                "Whole native menu equals the charge oracle; unrelated items, amounts and typed PDC stay exact");
        check.that(worldBefore.equals(blockSnapshot(m.location)) && Integer.toString(tier).equals(m.data.getData("tier")),
                "Startup and refill preserve world state and the physical upgrade tier");
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("tier", tier);
        observation.put("energy_before", energyBefore);
        observation.put("energy_after_first_tick", energyAfterFirstTick);
        observation.put("capacity_after_first_tick", advertisedAfterFirstTick);
        observation.put("public_refill_requested", cost - energyAfterFirstTick);
        observation.put("energy_after_refill", energyAfterRefill);
        observation.put("energy_after", m.energy.getChargeLong(m.location));
        observation.put("item_charge_before", itemBefore);
        observation.put("item_charge_after", rechargeable.getItemCharge(m.menu.getItemInSlot(inputSlot)));
        observation.put("expected_charge_increment", increment);
        observation.put("expected_energy_cost", cost);
        observation.put("menu_before", menuBytesBefore);
        observation.put("menu_expected", encode(expected));
        observation.put("menu_after", encode(m.menu.getContents()));
        record(name, check, observation);
        if (afterRestart) {
            activeRestartEncodings.add(Map.of("name", name, "before", menuBytesBefore,
                    "expected", encode(expected), "actual", encode(m.menu.getContents())));
        }
    }

    private void crafting(String kind, String mode) {
        String name = kind + "-" + mode;
        Machine m = create(kind.equals("saw") ? "AUTO_TABLE_SAW" : "AUTO_CRAFTING_TABLE");
        require(!m.item.getBlockTicker().isSynchronized(), "Fixture records the actual existing ticker registration");
        require(m.menu.getContents().length == 54, "Crafting fixture requires the complete 54-slot native menu");
        final int inputSlot = kind.equals("saw") ? 29 : 19;
        final int[] outputSlots = kind.equals("saw") ? new int[] {33, 34} : new int[] {42, 43};
        final int outputPerCraft = kind.equals("saw") ? 8 : 4;
        final int initialEnergy = mode.equals("insufficient") ? 127 : mode.equals("repeat-two-budgets") ? 256 : 128;
        final int ticks = mode.equals("repeat-one-budget") ? 2 : mode.equals("repeat-two-budgets") ? 3 : 1;
        final boolean canCraft = !List.of("insufficient", "blocked", "disabled", "invalid").contains(mode);
        final int fundedOperations = canCraft ? Math.min(ticks, initialEnergy / 128) : 0;
        m.data.setData("enabled", Boolean.toString(!mode.equals("disabled")));
        for (int slot : outputSlots) m.menu.replaceExistingItem(slot, null, false);
        ItemStack logs = new ItemStack(mode.equals("invalid") ? Material.DIRT : Material.OAK_LOG, 6);
        // Use the actual vanilla recipe input. The saw intentionally requires
        // its plain-item recipe metadata to match; rich unrelated sentinel
        // items below prove no incidental typed-data writes.
        m.menu.replaceExistingItem(inputSlot, logs, false);
        if (kind.equals("crafting")) {
            ItemStack key = new ItemStack(Material.OAK_PLANKS);
            require(FluffyMachines.shapedVanillaRecipes.containsKey(key)
                    || FluffyMachines.shapelessVanillaRecipes.containsKey(key), "Actual vanilla plank recipe was not captured");
            m.menu.replaceExistingItem(AutoCraftingTable.KEY_SLOT, AutoCraftingTable.createKeyItem(Material.OAK_PLANKS), false);
        }
        if (mode.equals("blocked")) for (int slot : outputSlots) m.menu.replaceExistingItem(slot, new ItemStack(Material.BEDROCK, 64), false);
        ItemStack sentinel = new ItemStack(Material.EMERALD, 13);
        sentinel.editMeta(meta -> {
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "foreign_owner"), PersistentDataType.STRING, name + "-unrelated");
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "foreign_ledger"), PersistentDataType.LONG, 9_007_199_254_741_113L);
        });
        // Initialize the actual preset lifecycle after the persisted enabled
        // setting and canonical recipe key, exactly as the native reopen path.
        m.menu.getPreset().newInstance(m.menu, m.block);
        // This is a real transferable output slot, not a regenerated GUI border.
        m.menu.replaceExistingItem(outputSlots[1], sentinel, false);
        m.energy.setCharge(m.location, (long) initialEnergy);
        require(m.energy.getChargeLong(m.location) == initialEnergy, "Fixture charge differs before production execution");
        ItemStack[] before = copy(m.menu.getContents());
        ItemStack[] expected = copy(before);
        if (fundedOperations > 0) {
            expected[inputSlot].setAmount(expected[inputSlot].getAmount() - fundedOperations);
            expected[outputSlots[0]] = new ItemStack(Material.OAK_PLANKS, fundedOperations * outputPerCraft);
        }
        Map<String, String> beforeBlocks = blockSnapshot(m.location);
        List<Map<String, Object>> steps = new ArrayList<>();
        Check check = new Check();
        for (int i = 0; i < ticks; i++) {
            tick(m);
            Map<String, Object> step = new LinkedHashMap<>();
            step.put("tick", i + 1);
            step.put("energy", m.energy.getChargeLong(m.location));
            step.put("input_amount", m.menu.getItemInSlot(inputSlot) == null ? 0 : m.menu.getItemInSlot(inputSlot).getAmount());
            step.put("planks", outputCount(m.menu, outputSlots));
            step.put("menu", encode(m.menu.getContents()));
            steps.add(step);
            int completed = canCraft ? Math.min(i + 1, initialEnergy / 128) : 0;
            ItemStack[] expectedStep = copy(before);
            if (completed > 0) {
                expectedStep[inputSlot].setAmount(expectedStep[inputSlot].getAmount() - completed);
                expectedStep[outputSlots[0]] = new ItemStack(Material.OAK_PLANKS, completed * outputPerCraft);
            }
            check.that(m.energy.getChargeLong(m.location) == initialEnergy - completed * 128L,
                    "Tick " + (i + 1) + " reserves exactly one operation cost before successful work");
            check.that(encode(expectedStep).equals(encode(m.menu.getContents())),
                    "Tick " + (i + 1) + " produces only funded output and keeps every other native slot byte exact");
        }
        check.that(m.energy.getChargeLong(m.location) == initialEnergy - fundedOperations * 128L,
                "Each completed registered recipe debits exactly its funded 128J; refused work spends nothing");
        check.that(encode(expected).equals(encode(m.menu.getContents())),
                "Whole native menu equals exact funded input/output change; all remaining typed items and slot order stay exact");
        check.that(beforeBlocks.equals(blockSnapshot(m.location)), "Crafting does not change world block states");
        check.that(Boolean.toString(!mode.equals("disabled")).equals(m.data.getData("enabled")), "Saved enable state stays exact");
        check.that(StorageCacheUtils.getMenu(m.location) == m.menu && !m.menu.locked(), "Actual authoritative menu is retained");
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("machine", m.item.getId()); observation.put("mode", mode);
        observation.put("initial_energy", initialEnergy); observation.put("expected_operations", fundedOperations);
        observation.put("energy_after", m.energy.getChargeLong(m.location));
        observation.put("expected_energy_after", initialEnergy - fundedOperations * 128L);
        observation.put("input_slot", inputSlot); observation.put("output_slots", outputSlots);
        observation.put("menu_before", encode(before)); observation.put("menu_expected", encode(expected));
        observation.put("menu_after", encode(m.menu.getContents())); observation.put("steps", steps);
        record(name, check, observation);
        retain(name, m, beforeBlocks);
    }

    private int outputCount(BlockMenu menu, int[] slots) {
        int result = 0;
        for (int slot : slots) {
            ItemStack item = menu.getItemInSlot(slot);
            if (item != null && item.getType() == Material.OAK_PLANKS) result += item.getAmount();
        }
        return result;
    }

    private Machine create(String id) {
        int index = ++fixtureNumber;
        Location location = new Location(world, 1544 + index * 32, 64, 1544);
        Chunk chunk = hold(location);
        require(blocks.getChunkData(chunk).isDataLoaded(), "Native Slimefun chunk data was not fully loaded");
        SlimefunItem item = SlimefunItem.getById(id);
        require(item instanceof EnergyNetComponent && item.getBlockTicker() != null,
                "Actual registered energy machine/ticker unavailable: " + id);
        Block block = location.getBlock();
        require(block.getType().isAir() && StorageCacheUtils.getBlock(location) == null, "Fixture location is not fresh");
        block.setType(item.getItem().getType(), false);
        SlimefunBlockData data = blocks.createBlock(location, id);
        BlockMenu menu = data.getBlockMenu();
        require(data.isDataLoaded() && menu != null && !menu.locked(), "Created real machine menu unavailable");
        return new Machine(item, (EnergyNetComponent) item, block, location, data, menu);
    }

    private void tick(Machine machine) {
        require(Bukkit.isPrimaryThread(), "Fixture must invoke actual ticker on the owner thread");
        require(StorageCacheUtils.getBlock(machine.location) == machine.data
                && StorageCacheUtils.getMenu(machine.location) == machine.menu,
                "Captured machine is no longer authoritative");
        machine.item.getBlockTicker().tick(machine.block, machine.item, machine.data);
        machine.menu.markDirty();
    }

    private void retain(String name, Machine m, Map<String, String> worldState) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", name);
        f.put("x", m.location.getBlockX()); f.put("y", m.location.getBlockY()); f.put("z", m.location.getBlockZ());
        f.put("machine_id", m.item.getId());
        f.put("energy", m.energy.getChargeLong(m.location));
        f.put("raw_energy", m.data.getData("energy-charge"));
        f.put("tier", m.data.getData("tier"));
        if (m.item.getId().equals("AUTO_TABLE_SAW") || m.item.getId().equals("AUTO_CRAFTING_TABLE")) {
            f.put("enabled", m.data.getData("enabled"));
        }
        f.put("blocks", worldState);
        f.put("menu", encode(m.menu.getContents()));
        f.put("seed_pid", ProcessHandle.current().pid());
        fixtures.add(f);
        m.menu.markDirty();
    }

    private CompletableFuture<Void> restart() throws Exception {
        List<Map<String, Object>> saved = JSON.fromJson(Files.readString(getDataFolder().toPath().resolve("fixtures.json")),
                new TypeToken<List<Map<String, Object>>>() {}.getType());
        require(saved != null && (saved.size() == 10 || saved.size() == 32), "Complete independent seed fixtures are required");
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Map<String, Object> f : saved) {
            chain = chain.thenCompose(v -> owner(() -> {
                Location l = new Location(world, ((Number) f.get("x")).intValue(),
                        ((Number) f.get("y")).intValue(), ((Number) f.get("z")).intValue());
                hold(l);
                SlimefunBlockData data = blocks.getBlockData(l);
                require(data != null, "Saved machine is missing");
                if (!data.isDataLoaded()) blocks.loadBlockData(data);
                return new Saved(l, data, f);
            })).thenCompose(s -> waitUntil(() -> s.data.isDataLoaded() && s.data.getBlockMenu() != null, 100)
                    .thenCompose(v -> afterPresetCallbacks())
                    .thenCompose(v -> owner(() -> {
                        Check check = new Check();
                        String name = (String) s.fixture.get("name");
                        SlimefunItem item = SlimefunItem.getById(s.data.getSfId());
                        require(item instanceof EnergyNetComponent, "Reloaded machine has no energy component");
                        BlockMenu menu = s.data.getBlockMenu();
                        List<String> seedMenu = strings(s.fixture.get("menu"));
                        List<String> actualMenu = encode(menu.getContents());
                        check.that(((Number) s.fixture.get("seed_pid")).longValue() != ProcessHandle.current().pid(),
                                "Restart uses an independent native JVM");
                        check.that(s.fixture.get("machine_id").equals(s.data.getSfId()), "Registered machine ID persists");
                        check.that(((EnergyNetComponent) item).getChargeLong(s.location)
                                == ((Number) s.fixture.get("energy")).longValue(), "Exact machine energy persists");
                        check.that(java.util.Objects.equals(s.fixture.get("raw_energy"), s.data.getData("energy-charge")),
                                "Exact raw stored energy persists independently of read admission");
                        check.that(java.util.Objects.equals(s.fixture.get("tier"), s.data.getData("tier")),
                                "Per-block upgrade tier persists");
                        if (s.fixture.containsKey("enabled")) {
                            check.that(java.util.Objects.equals(s.fixture.get("enabled"), s.data.getData("enabled")),
                                    "Saved crafting enable state persists exactly");
                        }
                        check.that(s.fixture.get("blocks").equals(blockSnapshot(s.location)),
                                "All exact crop, water, support and unrelated block states persist");
                        check.that(Arrays.equals(decode(seedMenu), menu.getContents()),
                                "Full native menu item metadata, amounts and slot order persist");
                        restartEncodings.add(Map.of("name", name, "seed", seedMenu, "restart", actualMenu));
                        Map<String, Object> observation = new LinkedHashMap<>(Map.of(
                                "energy", ((EnergyNetComponent) item).getChargeLong(s.location),
                                "seed_pid", s.fixture.get("seed_pid"), "verify_pid", ProcessHandle.current().pid()));
                        observation.put("raw_energy", s.data.getData("energy-charge"));
                        record("restart-" + name, check, observation);
                        return (Void) null;
                    })));
        }
        return chain.thenCompose(v -> owner(() -> {
            write(getDataFolder().toPath().resolve("restart-encodings.json"), restartEncodings);
            // All saved state is verified before these explicit new operations.
            // New low-tier warmups occupy a separate untouched fixture range.
            fixtureNumber = 1000;
            for (Map<String, Object> f : saved) {
                if (!Boolean.TRUE.equals(f.get("refill_after_restart"))) continue;
                Location l = new Location(world, ((Number) f.get("x")).intValue(),
                        ((Number) f.get("y")).intValue(), ((Number) f.get("z")).intValue());
                SlimefunBlockData data = blocks.getBlockData(l);
                SlimefunItem item = SlimefunItem.getById(data.getSfId());
                Machine m = new Machine(item, (EnergyNetComponent) item, l.getBlock(), l, data, data.getBlockMenu());
                exerciseHighTier("restart-refill-" + f.get("name"), m, Integer.parseInt(data.getData("tier")), true);
            }
            write(getDataFolder().toPath().resolve("restart-active-encodings.json"), activeRestartEncodings);
            world.save();
            return (Void) null;
        }));
    }

    private Map<String, String> blockSnapshot(Location origin) {
        Map<String, String> state = new LinkedHashMap<>();
        for (int x = -2; x <= 2; x++) for (int y = -1; y <= 1; y++) for (int z = -2; z <= 2; z++) {
            Block b = origin.getBlock().getRelative(x, y, z);
            state.put(key(b), b.getBlockData().getAsString());
        }
        return state;
    }

    private Chunk hold(Location l) {
        Chunk chunk = world.getChunkAt(l.getBlockX() >> 4, l.getBlockZ() >> 4);
        chunk.addPluginChunkTicket(this);
        require(chunk.getPluginChunkTickets().contains(this), "Fixture chunk ticket unavailable");
        blocks.getChunkData(chunk);
        return chunk;
    }

    private void record(String name, Check check, Map<String, Object> observation) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name); row.put("passed", check.rows.stream().allMatch(r -> Boolean.TRUE.equals(r.get("passed"))));
        row.put("assertions", check.rows); row.put("observation", observation);
        results.add(row);
        getLogger().info("FLUFFY_ENERGY_CASE " + name + " " + row.get("passed"));
    }

    private void finish(String phase, Throwable failure) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("phase", phase); report.put("at", Instant.now().toString()); report.put("pid", ProcessHandle.current().pid());
        report.put("cases", results);
        report.put("registered_synchronized_tickers", Map.of("WATER_SPRINKLER", SlimefunItem.getById("WATER_SPRINKLER").getBlockTicker().isSynchronized(),
                "ADVANCED_CHARGING_BENCH", SlimefunItem.getById("ADVANCED_CHARGING_BENCH").getBlockTicker().isSynchronized(),
                "AUTO_TABLE_SAW", SlimefunItem.getById("AUTO_TABLE_SAW").getBlockTicker().isSynchronized(),
                "AUTO_CRAFTING_TABLE", SlimefunItem.getById("AUTO_CRAFTING_TABLE").getBlockTicker().isSynchronized()));
        report.put("passed", failure == null && !results.isEmpty()
                && results.stream().allMatch(r -> Boolean.TRUE.equals(r.get("passed"))));
        if (failure != null) {
            report.put("fatal", failure.toString());
            failure.printStackTrace();
        }
        write(getDataFolder().toPath().resolve(phase + "-result.json"), report);
        getLogger().info("FLUFFY_ENERGY_PHASE " + phase + " " + report.get("passed"));
        running = false;
    }

    private CompletableFuture<Void> afterPresetCallbacks() {
        // Native BlockMenu loading publishes its menu before the location-owned
        // preset callback has necessarily run. Yield behind those already queued
        // callbacks; do not rewrite a slot or wait for a desired item value.
        require(Bukkit.isPrimaryThread(), "Preset fence must start on the owner thread");
        int queuedAt = Bukkit.getCurrentTick();
        CompletableFuture<Void> complete = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!Bukkit.isPrimaryThread() || Bukkit.getCurrentTick() - queuedAt < 2) {
                complete.completeExceptionally(new IllegalStateException("Native preset callback fence did not advance"));
            } else {
                complete.complete(null);
            }
        }, 2L);
        return complete;
    }

    private CompletableFuture<Void> waitUntil(BooleanSupplier condition, int remaining) {
        return owner(condition::getAsBoolean).thenCompose(done -> {
            if (done) return CompletableFuture.completedFuture(null);
            if (remaining <= 0) return CompletableFuture.failedFuture(new IllegalStateException("Native load timed out"));
            CompletableFuture<Void> delay = new CompletableFuture<>();
            Bukkit.getScheduler().runTaskLater(this, () -> delay.complete(null), 1);
            return delay.thenCompose(v -> waitUntil(condition, remaining - 1));
        });
    }

    private <T> CompletableFuture<T> owner(Supplier<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Runnable work = () -> { try { result.complete(task.get()); } catch (Throwable f) { result.completeExceptionally(f); } };
        if (Bukkit.isPrimaryThread()) work.run(); else Bukkit.getScheduler().runTask(this, work);
        return result;
    }

    private static String key(Block b) { return b.getX() + "," + b.getY() + "," + b.getZ(); }
    private static ItemStack nativeCopy(ItemStack item) { return ItemStack.deserializeBytes(item.serializeAsBytes()); }
    private static ItemStack[] copy(ItemStack[] items) { return Arrays.stream(items).map(i -> i == null ? null : i.clone()).toArray(ItemStack[]::new); }
    private static boolean empty(ItemStack i) { return i == null || i.getType().isAir() || i.getAmount() == 0; }
    private static List<String> encode(ItemStack[] items) {
        return Arrays.stream(items).map(i -> empty(i) ? "" : Base64.getEncoder().encodeToString(i.serializeAsBytes())).toList();
    }
    private static List<String> strings(Object list) { return ((List<?>) list).stream().map(v -> (String) v).toList(); }
    private static ItemStack[] decode(List<String> encoded) {
        return encoded.stream().map(v -> v.isEmpty() ? null : ItemStack.deserializeBytes(Base64.getDecoder().decode(v))).toArray(ItemStack[]::new);
    }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
    private static void write(Path p, Object object) {
        try {
            Files.createDirectories(p.getParent()); Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
            Files.writeString(tmp, JSON.toJson(object) + "\n"); Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception failure) { throw new IllegalStateException("Evidence write failed", failure); }
    }
    private record Machine(SlimefunItem item, EnergyNetComponent energy, Block block, Location location,
                           SlimefunBlockData data, BlockMenu menu) {}
    private record Saved(Location location, SlimefunBlockData data, Map<String, Object> fixture) {}
    private static final class Check {
        private final List<Map<String, Object>> rows = new ArrayList<>();
        void that(boolean value, String description) { rows.add(Map.of("passed", value, "detail", description)); }
    }
}
