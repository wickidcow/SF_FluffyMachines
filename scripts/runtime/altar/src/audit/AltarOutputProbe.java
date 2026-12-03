package audit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.BlockDataController;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.core.attributes.EnergyNetComponent;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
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
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Disposable native witness. Production JARs, flags, items and tickers are never replaced. */
public final class AltarOutputProbe extends JavaPlugin implements Listener {
    private static final Gson JSON = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    private static final int[] INPUTS = {19, 20, 21, 28, 29, 30, 37, 38, 39};
    private static final int[] OUTPUTS = {33, 34};
    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario("jar-incompatible-partial", true, "partial", 128, true, false),
            new Scenario("jar-full", true, "full", 128, true, false),
            new Scenario("jar-empty", true, "empty", 128, true, true),
            new Scenario("jar-insufficient-127", true, "empty", 127, true, false),
            new Scenario("jar-compatible-partial", true, "compatible", 128, true, true),
            new Scenario("ordinary-incompatible-partial", false, "partial", 128, true, false),
            new Scenario("ordinary-empty", false, "empty", 128, true, true),
            new Scenario("jar-invalid-recipe", true, "empty", 128, false, false));
    private final List<Map<String, Object>> results = new ArrayList<>();
    private final List<Map<String, Object>> fixtures = new ArrayList<>();
    private final List<Map<String, Object>> restartEncodings = new ArrayList<>();
    private final List<String> observedEnableEvents = new ArrayList<>();
    private final Map<String, Object> loadObservation = new LinkedHashMap<>();
    private Map<String, Object> environment;
    private BlockDataController blocks;
    private World world;
    private boolean running;

    @Override
    public void onEnable() {
        loadObservation.put("SoulJars", Bukkit.getPluginManager().isPluginEnabled("SoulJars"));
        loadObservation.put("FluffyMachines", Bukkit.getPluginManager().isPluginEnabled("FluffyMachines"));
        loadObservation.put("Slimefun", Bukkit.getPluginManager().isPluginEnabled("Slimefun"));
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("Diagnostic-only dependency ordering: SoulJars -> FluffyAltarProbe -> FluffyMachines; "
                + loadObservation + ". All tests are deferred until a command after full startup.");
    }

    @EventHandler
    public void enabled(PluginEnableEvent event) {
        observedEnableEvents.add(event.getPlugin().getName());
    }

    @Override
    public void onDisable() {
        for (World loaded : Bukkit.getWorlds()) loaded.removePluginChunkTickets(this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (running || args.length != 1 || !(args[0].equals("run") || args[0].equals("read"))) {
            sender.sendMessage("Usage: fluffyaltarprobe run|read");
            return true;
        }
        running = true;
        CompletableFuture<Void> phase;
        try {
            environment = inspectEnvironment();
            blocks = Slimefun.getDatabaseManager().getBlockDataController();
            world = Bukkit.getWorlds().getFirst();
            Slimefun.getTickerTask().pauseItemTicker("AUTO_ANCIENT_ALTAR");
            phase = args[0].equals("run") ? seed() : restart();
        } catch (Throwable failure) {
            phase = CompletableFuture.failedFuture(failure);
        }
        phase.whenComplete((unused, failure) -> owner(() -> {
            finish(args[0], failure);
            return null;
        }));
        return true;
    }

    private Map<String, Object> inspectEnvironment() throws Exception {
        require(Bukkit.isPrimaryThread(), "The diagnostic command is not on the owner thread");
        Plugin souls = Bukkit.getPluginManager().getPlugin("SoulJars");
        Plugin fluffy = Bukkit.getPluginManager().getPlugin("FluffyMachines");
        require(souls != null && souls.isEnabled() && fluffy != null && fluffy.isEnabled(),
                "Actual SoulJars and FluffyMachines must both be enabled");
        require(Boolean.TRUE.equals(loadObservation.get("SoulJars"))
                && Boolean.TRUE.equals(loadObservation.get("Slimefun"))
                && Boolean.FALSE.equals(loadObservation.get("FluffyMachines"))
                && observedEnableEvents.contains("FluffyMachines"),
                "Diagnostic's declared production dependency order was not honored");
        // Read the actual production flag; never set it or rewrite a production descriptor.
        Class<?> constants = Class.forName("io.ncbpfluffybear.fluffymachines.utils.Constants",
                true, fluffy.getClass().getClassLoader());
        boolean enabledFlag = constants.getField("isSoulJarsInstalled").getBoolean(null);
        require(enabledFlag, "Production SoulJars recipe branch is not enabled in this recorded load order");
        SlimefunItem altar = SlimefunItem.getById("AUTO_ANCIENT_ALTAR");
        SlimefunItem filled = SlimefunItem.getById("FILLED_ZOMBIE_SOUL_JAR");
        SlimefunItem recipe = SlimefunItem.getById("ZOMBIE_BROKEN_SPAWNER");
        SlimefunItem ordinary = SlimefunItem.getById("SOUL_JAR");
        require(altar != null && altar.getClass().getName().equals(
                "io.ncbpfluffybear.fluffymachines.machines.AutoAncientAltar")
                && altar instanceof EnergyNetComponent && altar.getBlockTicker() != null,
                "Actual registered Auto Ancient Altar/ticker is missing");
        require(!altar.getBlockTicker().isSynchronized(), "Registered altar ticker contract changed");
        for (SlimefunItem item : List.of(filled, recipe, ordinary)) {
            require(item != null && item.getAddon().getJavaPlugin() == souls,
                    "Real maintained SoulJars registration is required");
        }
        require(recipe.getRecipe().length == 9 && ordinary.getRecipe().length == 9,
                "Real registered altar recipes have an unexpected layout");
        require(SlimefunItem.getByItem(recipe.getRecipe()[4]) == filled,
                "Spawner recipe catalyst is not the actual registered filled Zombie Soul Jar");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("load_at_probe_enable", new LinkedHashMap<>(loadObservation));
        row.put("FluffyMachines_enable_seen_after_probe", observedEnableEvents.contains("FluffyMachines"));
        row.put("production_souljars_flag", enabledFlag);
        row.put("souljars_version", souls.getDescription().getVersion());
        row.put("fluffy_version", fluffy.getDescription().getVersion());
        row.put("core_version", Bukkit.getPluginManager().getPlugin("Slimefun").getDescription().getVersion());
        row.put("paper_version", Bukkit.getVersion());
        row.put("registered_altar_class", altar.getClass().getName());
        row.put("registered_ticker_synchronized", altar.getBlockTicker().isSynchronized());
        row.put("filled_jar_id", filled.getId());
        row.put("spawner_recipe_id", recipe.getId());
        row.put("ordinary_recipe_id", ordinary.getId());
        row.put("scope", "Explicit diagnostic plugin dependency ordering with unchanged production JARs; "
                + "not a claim about natural unspecified addon enable order");
        return row;
    }

    private CompletableFuture<Void> seed() {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int i = 0; i < SCENARIOS.size(); i++) {
            Scenario scenario = SCENARIOS.get(i);
            Location location = new Location(world, 4104 + 64 * i, 64, 4104);
            chain = chain.thenCompose(v -> owner(() -> hold(location)))
                    .thenCompose(chunk -> waitUntil(() -> blocks.getChunkData(chunk).isDataLoaded(), 100))
                    .thenCompose(v -> owner(() -> create(location)))
                    .thenCompose(machine -> afterPresetCallbacks().thenCompose(v -> owner(() -> {
                        exercise(scenario, machine);
                        return (Void) null;
                    })));
        }
        return chain.thenCompose(v -> owner(() -> {
            write(getDataFolder().toPath().resolve("fixtures.json"), fixtures);
            world.save();
            return null;
        }));
    }

    private Machine create(Location location) {
        SlimefunItem item = SlimefunItem.getById("AUTO_ANCIENT_ALTAR");
        require(location.getBlock().getType().isAir() && StorageCacheUtils.getBlock(location) == null,
                "Altar fixture location is not fresh");
        location.getBlock().setType(item.getItem().getType(), false);
        SlimefunBlockData data = blocks.createBlock(location, item.getId());
        require(data.isDataLoaded() && data.getBlockMenu() != null, "Fresh native altar menu unavailable");
        Block sentinelBlock = location.getBlock().getRelative(2, 0, 2);
        require(sentinelBlock.getType().isAir(), "Sentinel chest location is occupied");
        sentinelBlock.setType(Material.CHEST, false);
        Chest chest = (Chest) sentinelBlock.getState();
        chest.getBlockInventory().setItem(11, rich(Material.DIAMOND, 37, "unrelated-owner"));
        chest.getBlockInventory().setItem(23, rich(Material.EMERALD, 5, "unrelated-typed"));
        location.getBlock().getRelative(-2, 0, -2).setType(Material.GOLD_BLOCK, false);
        return new Machine(item, (EnergyNetComponent) item, location, data, data.getBlockMenu(), sentinelBlock);
    }

    private void exercise(Scenario scenario, Machine machine) {
        BlockMenu menu = machine.menu;
        require(menu.getContents().length == 54 && !menu.locked(), "Expected native 54-slot altar menu");
        machine.data.setData("enabled", "true");
        machine.data.setData("craftOnce", "false");
        // Use the real preset lifecycle for its own UI, never a synthetic GUI afterimage.
        menu.getPreset().newInstance(menu, machine.location.getBlock());
        SlimefunItem recipe = SlimefunItem.getById(scenario.soul ? "ZOMBIE_BROKEN_SPAWNER" : "SOUL_JAR");
        ItemStack[] registeredBefore = copy(recipe.getRecipe());
        ItemStack outputBefore = recipe.getRecipeOutput().clone();
        for (int i = 0; i < INPUTS.length; i++) {
            ItemStack ingredient = recipe.getRecipe()[i].clone();
            require(ingredient.getAmount() == 1 && ingredient.getMaxStackSize() > 1,
                    "This bounded fixture requires the actual stackable one-item recipe");
            ingredient.setAmount(2);
            menu.replaceExistingItem(INPUTS[i], ingredient);
        }
        if (!scenario.valid) menu.replaceExistingItem(INPUTS[0], rich(Material.GRANITE, 2, "invalid-recipe"));
        for (int slot : OUTPUTS) menu.replaceExistingItem(slot, null);
        ItemStack output = nativeCopy(recipe.getRecipeOutput());
        switch (scenario.layout) {
            case "partial" -> {
                menu.replaceExistingItem(OUTPUTS[0], rich(Material.DIRT, 1, "output-owner-a"));
                menu.replaceExistingItem(OUTPUTS[1], rich(Material.COBBLESTONE, 3, "output-owner-b"));
            }
            case "full" -> {
                menu.replaceExistingItem(OUTPUTS[0], rich(Material.DIRT, 64, "output-owner-a"));
                menu.replaceExistingItem(OUTPUTS[1], rich(Material.COBBLESTONE, 64, "output-owner-b"));
            }
            case "compatible" -> {
                ItemStack old = output.clone();
                old.setAmount(1);
                require(old.getMaxStackSize() > 2, "Actual spawner output cannot form the intended partial stack");
                menu.replaceExistingItem(OUTPUTS[0], old);
                menu.replaceExistingItem(OUTPUTS[1], rich(Material.COBBLESTONE, 3, "output-owner-b"));
            }
            case "empty" -> { }
            default -> throw new IllegalStateException("Unknown output fixture");
        }
        machine.energy.setCharge(machine.location, (long) scenario.energy);
        require(machine.energy.getChargeLong(machine.location) == scenario.energy,
                "Initial public component charge differs");
        require("true".equals(machine.data.getData("enabled")) && "false".equals(machine.data.getData("craftOnce")),
                "Preset initialization did not preserve the intended enabled configuration");
        boolean fits = menu.fits(output, OUTPUTS);
        require(fits == (scenario.layout.equals("empty") || scenario.layout.equals("compatible")),
                "Actual output admission differs from the bounded fixture premise");
        ItemStack[] before = allItems(machine);
        Map<String, String> worldBefore = blockState(machine.location);
        ItemStack[] expected = copy(before);
        if (scenario.accepted) {
            consumeOne(expected);
            if (empty(expected[OUTPUTS[0]])) expected[OUTPUTS[0]] = output.clone();
            else expected[OUTPUTS[0]].setAmount(expected[OUTPUTS[0]].getAmount() + output.getAmount());
        }
        ItemStack[] lossOracle = copy(before);
        consumeOne(lossOracle);
        require(Bukkit.isPrimaryThread() && StorageCacheUtils.getMenu(machine.location) == menu
                && StorageCacheUtils.getBlock(machine.location) == machine.data && !menu.locked(),
                "Actual registered ticker must use the current authoritative owner menu");
        machine.item.getBlockTicker().tick(machine.location.getBlock(), machine.item, machine.data);
        menu.markDirty();
        ItemStack[] actual = allItems(machine);
        long actualEnergy = machine.energy.getChargeLong(machine.location);
        long expectedEnergy = scenario.energy - (scenario.accepted ? 128 : 0);
        Check check = new Check();
        check.that("energy_budget", actualEnergy == expectedEnergy,
                "Only a fitting, funded, valid recipe consumes exactly 128 J");
        check.that("menu_transaction", Arrays.equals(expected, actual),
                "Every native menu/chest item matches the exact accepted/refused transaction oracle");
        check.that("input_quantity", Arrays.equals(counts(expected, INPUTS), counts(actual, INPUTS)),
                "Input quantities debit once only after exact output admission");
        check.that("output_quantity", outputCount(actual, output) - outputCount(before, output)
                        == (scenario.accepted ? output.getAmount() : 0),
                "Actual matching output count equals the admitted recipe output");
        check.that("unrelated_inventory", unrelatedEqual(before, actual),
                "Every other GUI slot and the entire unrelated native chest remain exact");
        check.that("world_state", worldBefore.equals(blockState(machine.location)),
                "All neighboring block materials/data remain exact");
        check.that("authoritative_menu", StorageCacheUtils.getMenu(machine.location) == menu && !menu.locked()
                        && StorageCacheUtils.getBlock(machine.location) == machine.data,
                "Registered ticker retains the current unlocked physical menu and block record");
        check.that("persistent_settings", "true".equals(machine.data.getData("enabled"))
                        && "false".equals(machine.data.getData("craftOnce")),
                "Enabled and one-shot settings are not rewritten");
        check.that("recipe_templates", Arrays.equals(registeredBefore, recipe.getRecipe())
                        && outputBefore.equals(recipe.getRecipeOutput()),
                "Registered SoulJars recipe templates and output remain unmodified");
        check.that("owner_thread", Bukkit.isPrimaryThread(), "Native ticker executes on its owner thread");
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("recipe_id", recipe.getId());
        observation.put("recipe_output", encode(new ItemStack[] {output}).getFirst());
        observation.put("soul_branch", scenario.soul);
        observation.put("initial_energy", scenario.energy);
        observation.put("actual_energy_after", actualEnergy);
        observation.put("expected_energy_after", expectedEnergy);
        observation.put("output_fits_before", fits);
        observation.put("input_before_counts", counts(before, INPUTS));
        observation.put("input_after_counts", counts(actual, INPUTS));
        observation.put("matching_outputs_before", outputCount(before, output));
        observation.put("matching_outputs_after", outputCount(actual, output));
        observation.put("menu_before", encode(before));
        observation.put("menu_expected", encode(expected));
        observation.put("menu_after", encode(actual));
        observation.put("loss_oracle_menu", encode(lossOracle));
        observation.put("world_before", worldBefore);
        observation.put("world_after", blockState(machine.location));
        record(scenario.name, check, observation);
        Map<String, Object> fixture = new LinkedHashMap<>();
        fixture.put("name", scenario.name); fixture.put("x", machine.location.getBlockX());
        fixture.put("y", machine.location.getBlockY()); fixture.put("z", machine.location.getBlockZ());
        fixture.put("seed_pid", ProcessHandle.current().pid());
        fixture.put("state", storedState(machine)); fixture.put("menu", encode(actual));
        fixture.put("inventory_lengths", List.of(54, 27)); fixture.put("world", blockState(machine.location));
        fixtures.add(fixture);
    }

    private CompletableFuture<Void> restart() throws Exception {
        List<Map<String, Object>> saved = JSON.fromJson(Files.readString(getDataFolder().toPath().resolve("fixtures.json")),
                new TypeToken<List<Map<String, Object>>>() {}.getType());
        require(saved != null && saved.size() == SCENARIOS.size(), "Complete independent seed evidence required");
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Map<String, Object> row : saved) {
            chain = chain.thenCompose(unused -> owner(() -> {
                Location location = new Location(world, ((Number) row.get("x")).intValue(),
                        ((Number) row.get("y")).intValue(), ((Number) row.get("z")).intValue());
                hold(location);
                SlimefunBlockData data = blocks.getBlockData(location);
                require(data != null, "Persisted native altar record is missing");
                if (!data.isDataLoaded()) blocks.loadBlockData(data);
                return data;
            })).thenCompose(data -> waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                    .thenCompose(unused -> afterPresetCallbacks())
                    .thenCompose(unused -> owner(() -> {
                        SlimefunItem item = SlimefunItem.getById(data.getSfId());
                        Location location = data.getLocation();
                        Machine machine = new Machine(item, (EnergyNetComponent) item, location, data,
                                data.getBlockMenu(), location.getBlock().getRelative(2, 0, 2));
                        Check check = new Check();
                        check.that("fresh_jvm", ((Number) row.get("seed_pid")).longValue() != ProcessHandle.current().pid(),
                                "Full persistence uses a distinct native JVM");
                        check.that("stored_state", Objects.equals(row.get("state"), storedState(machine)),
                                "Machine ID and exact charge/enable/one-shot strings persist");
                        check.that("world_state", Objects.equals(row.get("world"), blockState(location)),
                                "All exact native surrounding block data persist");
                        check.that("inventory_layout", machine.menu.getContents().length == 54
                                        && ((Chest) machine.sentinel.getState()).getBlockInventory().getSize() == 27,
                                "Native 54-slot menu and 27-slot unrelated chest retain their boundaries");
                        List<String> before = strings(row.get("menu"));
                        List<String> after = encode(allItems(machine));
                        check.that("native_inventory", Arrays.equals(decode(before), allItems(machine)),
                                "Every native item amount, complete component and typed PDC survives restart");
                        restartEncodings.add(Map.of("name", row.get("name"), "seed", before, "restart", after));
                        record("restart-" + row.get("name"), check, Map.of(
                                "seed_pid", row.get("seed_pid"), "verify_pid", ProcessHandle.current().pid(),
                                "state", storedState(machine)));
                        return (Void) null;
                    })));
        }
        return chain.thenCompose(unused -> owner(() -> {
            write(getDataFolder().toPath().resolve("restart-encodings.json"), restartEncodings);
            world.save();
            return null;
        }));
    }

    private Map<String, Object> storedState(Machine machine) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("id", machine.data.getSfId());
        for (String key : List.of("energy-charge", "enabled", "craftOnce"))
            state.put(key, machine.data.getData(key));
        return state;
    }

    private ItemStack rich(Material material, int count, String owner) {
        ItemStack item = new ItemStack(material, count);
        item.editMeta(meta -> {
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "owner"), PersistentDataType.STRING, owner);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "wide"), PersistentDataType.LONG, 9_007_199_254_741_111L);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "payload"), PersistentDataType.BYTE_ARRAY, new byte[] {-1, 0, 42});
        });
        return item;
    }

    private ItemStack nativeCopy(ItemStack item) {
        var inventory = Bukkit.createInventory(null, 9);
        inventory.setItem(0, item.clone());
        return inventory.getItem(0).clone();
    }

    private static void consumeOne(ItemStack[] items) {
        for (int slot : INPUTS) {
            require(!empty(items[slot]) && items[slot].getAmount() >= 1, "Expected nonempty actual ingredient");
            if (items[slot].getAmount() == 1) items[slot] = null;
            else items[slot].setAmount(items[slot].getAmount() - 1);
        }
    }

    private static int[] counts(ItemStack[] items, int[] slots) {
        return Arrays.stream(slots).map(slot -> empty(items[slot]) ? 0 : items[slot].getAmount()).toArray();
    }

    private static int outputCount(ItemStack[] items, ItemStack output) {
        return Arrays.stream(OUTPUTS).map(slot -> !empty(items[slot]) && items[slot].isSimilar(output)
                ? items[slot].getAmount() : 0).sum();
    }

    private static boolean unrelatedEqual(ItemStack[] before, ItemStack[] after) {
        if (before.length != after.length) return false;
        for (int slot = 0; slot < before.length; slot++) {
            final int position = slot;
            if (Arrays.stream(INPUTS).anyMatch(i -> i == position) || Arrays.stream(OUTPUTS).anyMatch(i -> i == position)) continue;
            if (!Objects.equals(before[slot], after[slot])) return false;
        }
        return true;
    }

    private ItemStack[] allItems(Machine machine) {
        ItemStack[] menu = machine.menu.getContents();
        ItemStack[] chest = ((Chest) machine.sentinel.getState()).getBlockInventory().getContents();
        ItemStack[] joined = new ItemStack[menu.length + chest.length];
        System.arraycopy(menu, 0, joined, 0, menu.length);
        System.arraycopy(chest, 0, joined, menu.length, chest.length);
        return copy(joined);
    }

    private Map<String, String> blockState(Location origin) {
        Map<String, String> state = new LinkedHashMap<>();
        for (int x = -2; x <= 2; x++) for (int y = -1; y <= 1; y++) for (int z = -2; z <= 2; z++) {
            Block block = origin.getBlock().getRelative(x, y, z);
            state.put(block.getX() + "," + block.getY() + "," + block.getZ(), block.getBlockData().getAsString());
        }
        return state;
    }

    private Chunk hold(Location location) {
        Chunk chunk = world.getChunkAt(location.getBlockX() >> 4, location.getBlockZ() >> 4);
        chunk.addPluginChunkTicket(this);
        require(chunk.getPluginChunkTickets().contains(this), "Fixture chunk ticket unavailable");
        blocks.getChunkData(chunk);
        return chunk;
    }

    private CompletableFuture<Void> afterPresetCallbacks() {
        require(Bukkit.isPrimaryThread(), "Preset fence must start on the owner thread");
        int queuedAt = Bukkit.getCurrentTick();
        CompletableFuture<Void> result = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!Bukkit.isPrimaryThread() || Bukkit.getCurrentTick() - queuedAt < 2)
                result.completeExceptionally(new IllegalStateException("Preset callback fence did not advance"));
            else result.complete(null);
        }, 2L);
        return result;
    }

    private CompletableFuture<Void> waitUntil(BooleanSupplier condition, int remaining) {
        return owner(condition::getAsBoolean).thenCompose(done -> {
            if (done) return CompletableFuture.completedFuture(null);
            if (remaining <= 0) return CompletableFuture.failedFuture(new IllegalStateException("Native load timed out"));
            CompletableFuture<Void> delay = new CompletableFuture<>();
            Bukkit.getScheduler().runTaskLater(this, () -> delay.complete(null), 1L);
            return delay.thenCompose(v -> waitUntil(condition, remaining - 1));
        });
    }

    private <T> CompletableFuture<T> owner(Supplier<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Runnable work = () -> { try { result.complete(task.get()); } catch (Throwable failure) { result.completeExceptionally(failure); } };
        if (Bukkit.isPrimaryThread()) work.run(); else Bukkit.getScheduler().runTask(this, work);
        return result;
    }

    private void record(String name, Check check, Map<String, Object> observation) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name); row.put("passed", check.rows.stream().allMatch(r -> Boolean.TRUE.equals(r.get("passed"))));
        row.put("assertions", check.rows); row.put("observation", observation); results.add(row);
        getLogger().info("FLUFFY_ALTAR_CASE " + name + " " + row.get("passed"));
    }

    private void finish(String phase, Throwable failure) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("phase", phase); report.put("at", Instant.now().toString());
        report.put("pid", ProcessHandle.current().pid()); report.put("environment", environment);
        report.put("cases", results);
        report.put("passed", failure == null && results.size() == SCENARIOS.size()
                && results.stream().allMatch(row -> Boolean.TRUE.equals(row.get("passed"))));
        if (failure != null) { report.put("fatal", failure.toString()); failure.printStackTrace(); }
        write(getDataFolder().toPath().resolve(phase + "-result.json"), report);
        getLogger().info("FLUFFY_ALTAR_PHASE " + phase + " " + report.get("passed")); running = false;
    }

    private static ItemStack[] copy(ItemStack[] items) { return Arrays.stream(items).map(i -> i == null ? null : i.clone()).toArray(ItemStack[]::new); }
    private static boolean empty(ItemStack item) { return item == null || item.getType().isAir() || item.getAmount() == 0; }
    private static List<String> encode(ItemStack[] items) { return Arrays.stream(items).map(i -> empty(i) ? "" : Base64.getEncoder().encodeToString(i.serializeAsBytes())).toList(); }
    private static List<String> strings(Object value) { return ((List<?>) value).stream().map(v -> (String) v).toList(); }
    private static ItemStack[] decode(List<String> encoded) { return encoded.stream().map(v -> v.isEmpty() ? null : ItemStack.deserializeBytes(Base64.getDecoder().decode(v))).toArray(ItemStack[]::new); }
    private static void require(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    private static void write(Path path, Object value) {
        try {
            Files.createDirectories(path.getParent());
            Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(temporary, JSON.toJson(value) + "\n");
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception failure) { throw new IllegalStateException("Evidence write failed", failure); }
    }
    private record Scenario(String name, boolean soul, String layout, int energy, boolean valid, boolean accepted) {}
    private record Machine(SlimefunItem item, EnergyNetComponent energy, Location location,
                           SlimefunBlockData data, BlockMenu menu, Block sentinel) {}
    private static final class Check {
        private final List<Map<String, Object>> rows = new ArrayList<>();
        void that(String id, boolean passed, String detail) { rows.add(Map.of("id", id, "passed", passed, "detail", detail)); }
    }
}

