package audit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.BlockDataController;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.api.SlimefunAddon;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.items.virtual.VirtualItemHandler;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.core.multiblocks.MultiBlockMachine;
import io.github.thebusybiscuit.slimefun4.utils.SlimefunUtils;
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
public final class AutoCrafterQuantityProbe extends JavaPlugin implements SlimefunAddon {
    private static final Gson JSON = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    private static final int[] INPUTS = {19, 20, 21, 28, 29, 30, 37, 38, 39};
    private static final int[] OUTPUTS = {33, 34};
    private static final List<Provider> PROVIDERS = List.of(
            new Provider("enhanced", "AUTO_ENHANCED_CRAFTING_TABLE", "AutoEnhancedCraftingTable", "EnhancedCraftingTable"),
            new Provider("armor", "AUTO_ARMOR_FORGE", "AutoArmorForge", "ArmorForge"),
            new Provider("magic", "AUTO_MAGIC_WORKBENCH", "AutoMagicWorkbench", "MagicWorkbench"));
    private static final List<RecipeSpec> RECIPES = List.of(
            new RecipeSpec("two", new int[] {2}, new Material[] {Material.LIGHT_BLUE_GLAZED_TERRACOTTA}, false),
            new RecipeSpec("one", new int[] {1}, new Material[] {Material.ORANGE_GLAZED_TERRACOTTA}, false),
            new RecipeSpec("mixed23", new int[] {2, 3}, new Material[] {Material.RED_GLAZED_TERRACOTTA, Material.YELLOW_GLAZED_TERRACOTTA}, false),
            new RecipeSpec("mixed12", new int[] {1, 2}, new Material[] {Material.BLUE_GLAZED_TERRACOTTA, Material.GREEN_GLAZED_TERRACOTTA}, false),
            new RecipeSpec("virtual2", new int[] {2}, new Material[] {Material.MAGENTA_GLAZED_TERRACOTTA}, true),
            new RecipeSpec("virtual23", new int[] {2, 3}, new Material[] {Material.MAGENTA_GLAZED_TERRACOTTA, Material.CYAN_GLAZED_TERRACOTTA}, true));
    private static final List<Scenario> SCENARIOS = List.of(
            scenario("two-below", "two", new int[] {1}, 128, 1, "empty", true, true),
            scenario("two-exact", "two", new int[] {2}, 128, 1, "empty", true, true),
            scenario("two-excess", "two", new int[] {3}, 128, 1, "empty", true, true),
            scenario("two-repeated", "two", new int[] {3}, 384, 3, "empty", true, true),
            scenario("one-control", "one", new int[] {1}, 128, 1, "empty", true, true),
            scenario("two-full-output", "two", new int[] {2}, 128, 1, "full", true, true),
            scenario("two-partial-incompatible", "two", new int[] {2}, 128, 1, "partial", true, true),
            scenario("two-insufficient-127", "two", new int[] {2}, 127, 1, "empty", true, true),
            scenario("two-disabled", "two", new int[] {2}, 128, 1, "empty", false, true),
            scenario("two-invalid", "two", new int[] {2}, 128, 1, "empty", true, false),
            scenario("mixed-below-first", "mixed23", new int[] {1, 3}, 128, 1, "empty", true, true),
            scenario("mixed-below-second", "mixed23", new int[] {2, 2}, 128, 1, "empty", true, true),
            scenario("mixed-exact", "mixed23", new int[] {2, 3}, 128, 1, "empty", true, true),
            scenario("mixed-excess", "mixed23", new int[] {3, 4}, 128, 1, "empty", true, true),
            scenario("mixed-repeated", "mixed23", new int[] {5, 7}, 384, 3, "empty", true, true),
            scenario("mixed-single-refused", "mixed12", new int[] {1, 2}, 128, 1, "empty", true, true),
            scenario("mixed-one-buffered", "mixed12", new int[] {2, 2}, 128, 1, "empty", true, true),
            new Scenario("one-refill-blocked", "one", new int[] {1}, 384, List.of("keep", "refill"), "empty", true, true),
            new Scenario("one-empty-rearm", "one", new int[] {1}, 384, List.of("keep", "refill", "empty", "refill"), "empty", true, true),
            scenario("virtual-two-exact", "virtual2", new int[] {2}, 128, 1, "empty", true, true),
            scenario("virtual-mixed-excess", "virtual23", new int[] {3, 4}, 128, 1, "empty", true, true));
    private final Map<String, ItemStack[]> registeredInputs = new LinkedHashMap<>();
    private final Map<String, ItemStack> registeredOutputs = new LinkedHashMap<>();
    private final Map<String, MultiBlockMachine> recipeMachines = new LinkedHashMap<>();
    private final Map<String, List<ItemStack[]>> registeredSnapshots = new LinkedHashMap<>();
    private final Map<String, ItemStack> virtualItems = new LinkedHashMap<>();
    private final List<Map<String, Object>> callbackReceipts = new ArrayList<>();
    private boolean recordingCallbacks;
    private final List<Map<String, Object>> results = new ArrayList<>();
    private final List<Map<String, Object>> fixtures = new ArrayList<>();
    private final List<Map<String, Object>> restartEncodings = new ArrayList<>();
    private Map<String, Object> environment;
    private BlockDataController blocks;
    private World world;
    private boolean running;

    @Override
    public void onEnable() {
        registerVirtualItems();
        getLogger().info("Disposable quantity witness: public recipes, three actual registered AutoCrafter tickers and cooperative virtual consumption, no private craft invocation.");
    }

    @Override
    public void onDisable() {
        for (World loaded : Bukkit.getWorlds()) loaded.removePluginChunkTickets(this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (running || args.length != 1 || !(args[0].equals("run") || args[0].equals("read"))) {
            sender.sendMessage("Usage: fluffyautocrafterprobe run|read");
            return true;
        }
        running = true;
        CompletableFuture<Void> phase;
        try {
            environment = inspectEnvironment();
            blocks = Slimefun.getDatabaseManager().getBlockDataController();
            world = Bukkit.getWorlds().getFirst();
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

    @Override public JavaPlugin getJavaPlugin() { return this; }
    @Override public String getBugTrackerURL() { return null; }

    private void registerVirtualItems() {
        ItemGroup group = new ItemGroup(new NamespacedKey(this, "virtual_ingredients"), new ItemStack(Material.BOOK));
        Material[] materials = {Material.MAGENTA_GLAZED_TERRACOTTA, Material.CYAN_GLAZED_TERRACOTTA};
        for (int position = 0; position < materials.length; position++) {
            String id = "AUTOCRAFTER_QUANTITY_PROBE_" + position;
            require(SlimefunItem.getById(id) == null, "Virtual fixture ID is already registered");
            SlimefunItemStack stack = new SlimefunItemStack(id, materials[position], "Quantity callback fixture " + position);
            SlimefunItem item = new SlimefunItem(group, stack, RecipeType.NULL, new ItemStack[9]);
            item.addItemHandler(new VirtualItemHandler() {
                @Override public boolean isVirtualItem(ItemStack value) {
                    return value != null && SlimefunItem.getByItem(value) == item;
                }
                @Override public ItemResult consume(ItemStack value, int amount, boolean replaceConsumables, ConsumeContext context) {
                    require(recordingCallbacks && Bukkit.isPrimaryThread(), "Unexpected or foreign-thread virtual consumption");
                    int remaining = value.getAmount() - amount;
                    require(amount > 0 && remaining >= 0, "Virtual input was overconsumed");
                    ItemStack replacement = remaining == 0 ? null : value.clone();
                    if (replacement != null) replacement.setAmount(remaining);
                    callbackReceipts.add(callback(id, amount, value.getAmount(), remaining, replaceConsumables,
                            context.name(), Bukkit.isPrimaryThread()));
                    return ItemResult.handled(replacement);
                }
            });
            item.register(this);
            require(SlimefunItem.getById(id) == item, "Public virtual item registration failed");
            virtualItems.put(id, nativeCopy(stack));
        }
    }

    private Map<String, Object> inspectEnvironment() {
        require(Bukkit.isPrimaryThread(), "The diagnostic command must run on the owner thread");
        Plugin fluffy = Bukkit.getPluginManager().getPlugin("FluffyMachines");
        Plugin core = Bukkit.getPluginManager().getPlugin("Slimefun");
        require(fluffy != null && fluffy.isEnabled() && core != null && core.isEnabled(),
                "Unmodified production plugins must be enabled");
        require(registeredInputs.isEmpty(), "A diagnostic command cannot append its public recipes twice");
        List<Map<String, Object>> providers = new ArrayList<>();
        for (Provider provider : PROVIDERS) {
            SlimefunItem crafter = SlimefunItem.getById(provider.id);
            require(crafter != null && crafter.getClass().getName().equals(
                    "io.ncbpfluffybear.fluffymachines.machines." + provider.className)
                    && crafter instanceof EnergyNetComponent && crafter.getBlockTicker() != null,
                    "Actual registered AutoCrafter subclass and ticker are required: " + provider.id);
            require(!crafter.getBlockTicker().isSynchronized(), "Recorded production ticker declaration changed");
            Slimefun.getTickerTask().pauseItemTicker(provider.id);
            // RecipeType initialization needs the enabled Slimefun plugin singleton.
            // Resolving these registries during helper class loading is too early.
            RecipeType type = switch (provider.name) {
                case "enhanced" -> RecipeType.ENHANCED_CRAFTING_TABLE;
                case "armor" -> RecipeType.ARMOR_FORGE;
                case "magic" -> RecipeType.MAGIC_WORKBENCH;
                default -> throw new IllegalStateException("Unknown provider");
            };
            MultiBlockMachine registry = (MultiBlockMachine) type.getMachine();
            require(registry != null && registry.getClass().getSimpleName().equals(provider.registryClass), "Actual recipe registry differs");
            recipeMachines.put(provider.name, registry);
            int originalSize = registry.getRecipes().size();
            List<ItemStack[]> originalRecipes = registry.getRecipes().stream().map(AutoCrafterQuantityProbe::copy).toList();
            List<Map<String, Object>> recipes = new ArrayList<>();
            for (RecipeSpec spec : RECIPES) {
                ItemStack[] input = new ItemStack[9];
                for (int slot = 0; slot < spec.required.length; slot++) {
                    input[slot] = spec.virtual ? virtualItems.get("AUTOCRAFTER_QUANTITY_PROBE_" + slot).clone()
                            : new ItemStack(spec.materials[slot]);
                    input[slot].setAmount(spec.required[slot]);
                    require(input[slot].getMaxStackSize() > 7
                            && (SlimefunItem.getByItem(input[slot]) != null) == spec.virtual,
                            "Public witness ingredient identity differs");
                }
                ItemStack output = nativeCopy(rich(Material.PAPER, 1, provider.name + "-" + spec.name));
                for (int index = 0; index + 1 < registry.getRecipes().size(); index += 2) {
                    ItemStack[] existing = registry.getRecipes().get(index);
                    if (existing == null || existing.length != 9) continue;
                    boolean collision = true;
                    for (int slot = 0; slot < 9; slot++)
                        collision &= SlimefunUtils.isItemSimilar(input[slot], existing[slot], true, false);
                    require(!collision, "Constructed public recipe collides with an existing amount-independent template");
                }
                registry.addRecipe(input, output);
                String key = provider.name + "/" + spec.name;
                registeredInputs.put(key, input);
                registeredOutputs.put(key, output);
                recipes.add(Map.of("name", spec.name, "required", spec.required, "virtual", spec.virtual,
                        "input", encode(input), "output", encode(new ItemStack[] {output})));
            }
            require(registry.getRecipes().size() == originalSize + RECIPES.size() * 2, "Public registration did not append exactly six recipe pairs");
            for (int index = 0; index < originalSize; index++)
                require(Arrays.equals(originalRecipes.get(index), registry.getRecipes().get(index)), "Diagnostic registration changed an original recipe");
            registeredSnapshots.put(provider.name, registry.getRecipes().stream().map(AutoCrafterQuantityProbe::copy).toList());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", provider.name); row.put("id", provider.id);
            row.put("registered_autocrafter_class", crafter.getClass().getName());
            row.put("registered_ticker_synchronized", crafter.getBlockTicker().isSynchronized());
            row.put("recipe_registry_class", registry.getClass().getName());
            row.put("recipe_storage_before", originalSize); row.put("recipe_storage_after", registry.getRecipes().size());
            row.put("constructed_recipes", recipes); providers.add(row);
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("core_version", core.getDescription().getVersion());
        row.put("fluffy_version", fluffy.getDescription().getVersion());
        row.put("paper_version", Bukkit.getVersion()); row.put("providers", providers);
        row.put("public_recipe_registration", "MultiBlockMachine.addRecipe");
        row.put("public_virtual_registration", "SlimefunItem.register/VirtualItemHandler");
        row.put("scope", "Constructed public recipes; three actual registered tickers invoked on Paper owner thread; cooperative virtual replacement amounts/order. No private craft, reentrant/exception rollback, natural async scheduling, connected-player or Folia proof");
        return row;
    }

    private CompletableFuture<Void> seed() {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        int index = 0;
        for (Provider provider : PROVIDERS) for (Scenario scenario : SCENARIOS) {
            Location location = new Location(world, 12296 + 64 * index++, 64, 12296);
            chain = chain.thenCompose(v -> owner(() -> hold(location)))
                    .thenCompose(chunk -> waitUntil(() -> blocks.getChunkData(chunk).isDataLoaded(), 100))
                    .thenCompose(v -> owner(() -> create(provider, location)))
                    .thenCompose(machine -> afterPresetCallbacks().thenCompose(v -> owner(() -> {
                        exercise(provider, scenario, machine);
                        return (Void) null;
                    })));
        }
        return chain.thenCompose(v -> owner(() -> {
            write(getDataFolder().toPath().resolve("fixtures.json"), fixtures);
            // Persistence is performed only by the normal server shutdown.
            return null;
        }));
    }

    private Machine create(Provider provider, Location location) {
        SlimefunItem item = SlimefunItem.getById(provider.id);
        require(location.getBlock().getType().isAir() && StorageCacheUtils.getBlock(location) == null,
                "AutoCrafter fixture location is not fresh");
        location.getBlock().setType(item.getItem().getType(), false);
        SlimefunBlockData data = blocks.createBlock(location, item.getId());
        require(data.isDataLoaded() && data.getBlockMenu() != null, "Fresh native AutoCrafter menu unavailable");
        Block sentinelBlock = location.getBlock().getRelative(2, 0, 2);
        require(sentinelBlock.getType().isAir(), "Sentinel chest location is occupied");
        sentinelBlock.setType(Material.CHEST, false);
        Chest chest = (Chest) sentinelBlock.getState();
        chest.getBlockInventory().setItem(11, rich(Material.DIAMOND, 37, "unrelated-owner"));
        chest.getBlockInventory().setItem(23, rich(Material.EMERALD, 5, "unrelated-typed"));
        location.getBlock().getRelative(-2, 0, -2).setType(Material.GOLD_BLOCK, false);
        return new Machine(item, (EnergyNetComponent) item, location, data, data.getBlockMenu(), sentinelBlock);
    }

    private void exercise(Provider provider, Scenario scenario, Machine machine) {
        String name = provider.name + "/" + scenario.name;
        RecipeSpec spec = RECIPES.stream().filter(r -> r.name.equals(scenario.recipe)).findFirst().orElseThrow();
        BlockMenu menu = machine.menu;
        require(menu.getContents().length == 54 && !menu.locked(), "Expected native unlocked 54-slot AutoCrafter menu");
        machine.data.setData("enabled", String.valueOf(scenario.enabled));
        machine.data.setData("single-craft-ready", "true");
        menu.getPreset().newInstance(menu, machine.location.getBlock());
        ItemStack[] recipe = registeredInputs.get(provider.name + "/" + scenario.recipe);
        ItemStack output = nativeCopy(registeredOutputs.get(provider.name + "/" + scenario.recipe));
        ItemStack[] inputs = new ItemStack[9];
        for (int position = 0; position < scenario.initial.length; position++) {
            inputs[position] = recipe[position].clone(); inputs[position].setAmount(scenario.initial[position]);
            if (!scenario.valid) inputs[position] = new ItemStack(Material.GRANITE, scenario.initial[position]);
        }
        for (int position = 0; position < INPUTS.length; position++) menu.replaceExistingItem(INPUTS[position], inputs[position]);
        menu.replaceExistingItem(OUTPUTS[0], null);
        menu.replaceExistingItem(OUTPUTS[1], rich(Material.EMERALD, 13, "unrelated-output-owner"));
        if (scenario.layout.equals("full")) {
            menu.replaceExistingItem(OUTPUTS[0], rich(Material.DIRT, 64, "blocked-owner-a"));
            menu.replaceExistingItem(OUTPUTS[1], rich(Material.EMERALD, 64, "unrelated-output-owner"));
        } else if (scenario.layout.equals("partial")) {
            menu.replaceExistingItem(OUTPUTS[0], rich(Material.DIRT, 63, "blocked-owner-a"));
        }
        machine.energy.setCharge(machine.location, (long) scenario.energy);
        require(machine.energy.getChargeLong(machine.location) == scenario.energy, "Initial public charge differs");
        require(menu.fits(output, OUTPUTS) == scenario.layout.equals("empty"), "Actual native output fit differs");
        for (int position = 0; position < spec.required.length; position++)
            require(SlimefunUtils.isItemSimilar(menu.getItemInSlot(INPUTS[position]), recipe[position], true)
                    == (scenario.valid && scenario.initial[position] >= spec.required[position]), "Public amount-aware match premise differs");
        ItemStack[] before = allItems(machine);
        ItemStack[] expected = copy(before), onePerSlotOracle = copy(before);
        long expectedEnergy = scenario.energy, onePerSlotEnergy = scenario.energy;
        boolean expectedReady = true, oneReady = true;
        int expectedCrafts = 0;
        List<Map<String, Object>> expectedCallbacks = new ArrayList<>(), oneCallbacks = new ArrayList<>();
        callbackReceipts.clear(); recordingCallbacks = true;
        Map<String, String> worldBefore = blockState(machine.location);
        List<Map<String, Object>> steps = new ArrayList<>();
        try {
            for (int tick = 1; tick <= scenario.actions.size(); tick++) {
                String action = scenario.actions.get(tick - 1);
                if (!action.equals("keep")) {
                    for (int position = 0; position < INPUTS.length; position++) {
                        ItemStack replacement = action.equals("refill") ? inputs[position] : null;
                        menu.replaceExistingItem(INPUTS[position], replacement == null ? null : replacement.clone());
                        expected[INPUTS[position]] = replacement == null ? null : replacement.clone();
                        onePerSlotOracle[INPUTS[position]] = replacement == null ? null : replacement.clone();
                    }
                }
                Step wanted = oracle(scenario, spec, expected, expectedEnergy, expectedReady, output, false);
                Step one = oracle(scenario, spec, onePerSlotOracle, onePerSlotEnergy, oneReady, output, true);
                expectedEnergy = wanted.energy; expectedReady = wanted.ready; expectedCrafts += wanted.crafted ? 1 : 0;
                onePerSlotEnergy = one.energy; oneReady = one.ready;
                expectedCallbacks.addAll(wanted.callbacks); oneCallbacks.addAll(one.callbacks);
                int callbackStart = callbackReceipts.size();
                require(Bukkit.isPrimaryThread() && StorageCacheUtils.getMenu(machine.location) == menu
                                && StorageCacheUtils.getBlock(machine.location) == machine.data && !menu.locked(),
                        "Actual registered ticker must use the authoritative native menu");
                machine.item.getBlockTicker().tick(machine.location.getBlock(), machine.item, machine.data);
                ItemStack[] actualStep = allItems(machine);
                Map<String, Object> step = new LinkedHashMap<>();
                step.put("tick", tick); step.put("action", action);
                step.put("expected_energy", expectedEnergy); step.put("actual_energy", machine.energy.getChargeLong(machine.location));
                step.put("one_per_slot_energy", onePerSlotEnergy);
                step.put("expected_ready", expectedReady); step.put("one_per_slot_ready", oneReady);
                step.put("actual_ready", machine.data.getData("single-craft-ready"));
                step.put("expected_input", counts(expected, INPUTS)); step.put("actual_input", counts(actualStep, INPUTS));
                step.put("one_per_slot_input", counts(onePerSlotOracle, INPUTS));
                step.put("expected_output", outputCount(expected, output)); step.put("actual_output", outputCount(actualStep, output));
                step.put("one_per_slot_output", outputCount(onePerSlotOracle, output));
                step.put("expected_callbacks", wanted.callbacks); step.put("one_per_slot_callbacks", one.callbacks);
                step.put("actual_callbacks", new ArrayList<>(callbackReceipts.subList(callbackStart, callbackReceipts.size())));
                step.put("menu_expected", encode(expected)); step.put("menu_after", encode(actualStep));
                step.put("one_per_slot_oracle", encode(onePerSlotOracle)); steps.add(step);
            }
        } finally { recordingCallbacks = false; }
        ItemStack[] actual = allItems(machine);
        long actualEnergy = machine.energy.getChargeLong(machine.location);
        Check check = new Check();
        check.that("energy_budget", actualEnergy == expectedEnergy, "Only admitted complete recipes debit 128 J each");
        check.that("menu_transaction", Arrays.equals(expected, actual), "All 81 native slots match the complete-quantity recipe oracle");
        check.that("input_quantity", Arrays.equals(counts(expected, INPUTS), counts(actual, INPUTS)), "Each craft consumes the registered per-slot amount");
        check.that("output_quantity", outputCount(actual, output) == expectedCrafts, "Output count equals fully funded complete input recipes");
        check.that("callback_quantities", callbackReceipts.equals(expectedCallbacks), "Cooperative public virtual consume callbacks have exact amounts, order, context and replacement");
        check.that("unrelated_inventory", unrelatedEqual(before, actual) && Objects.equals(before[OUTPUTS[1]], actual[OUTPUTS[1]]), "All unrelated menu/chest items and the typed output sentinel remain exact");
        check.that("world_state", worldBefore.equals(blockState(machine.location)), "Every surrounding block's native data remains exact");
        check.that("authoritative_menu", StorageCacheUtils.getMenu(machine.location) == menu && !menu.locked()
                && StorageCacheUtils.getBlock(machine.location) == machine.data, "The current native menu and record remain authoritative");
        check.that("persistent_settings", String.valueOf(scenario.enabled).equals(machine.data.getData("enabled"))
                && String.valueOf(expectedReady).equals(machine.data.getData("single-craft-ready")), "Enabled and one-shot markers reflect admitted, refused and empty-grid attempts");
        boolean recipesExact = true;
        for (Provider current : PROVIDERS) {
            List<ItemStack[]> snapshot = registeredSnapshots.get(current.name), registry = recipeMachines.get(current.name).getRecipes();
            recipesExact &= snapshot.size() == registry.size();
            for (int index = 0; recipesExact && index < snapshot.size(); index++) recipesExact = Arrays.equals(snapshot.get(index), registry.get(index));
        }
        check.that("recipe_templates", recipesExact, "Every original and constructed recipe in all three registries remains unchanged");
        check.that("owner_thread", Bukkit.isPrimaryThread(), "Actual registered ticker executes on the native owner thread");
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("provider", provider.name); observation.put("machine_id", provider.id);
        observation.put("recipe", scenario.recipe); observation.put("required_amounts", spec.required);
        observation.put("initial_amounts", scenario.initial); observation.put("actions", scenario.actions);
        observation.put("ticks", scenario.actions.size()); observation.put("layout", scenario.layout);
        observation.put("enabled", scenario.enabled); observation.put("valid", scenario.valid); observation.put("virtual", spec.virtual);
        observation.put("recipe_input", encode(recipe)); observation.put("recipe_output", encode(new ItemStack[] {output}).getFirst());
        observation.put("initial_energy", scenario.energy); observation.put("expected_energy_after", expectedEnergy);
        observation.put("actual_energy_after", actualEnergy); observation.put("expected_ready_after", expectedReady);
        observation.put("actual_state_after", storedState(machine));
        observation.put("expected_callbacks", expectedCallbacks); observation.put("one_per_slot_callbacks", oneCallbacks);
        observation.put("actual_callbacks", new ArrayList<>(callbackReceipts));
        observation.put("menu_before", encode(before)); observation.put("menu_expected", encode(expected));
        observation.put("menu_after", encode(actual)); observation.put("one_per_slot_oracle", encode(onePerSlotOracle));
        observation.put("steps", steps); observation.put("world_before", worldBefore); observation.put("world_after", blockState(machine.location));
        record(name, check, observation);
        Map<String, Object> fixture = new LinkedHashMap<>();
        fixture.put("name", name); fixture.put("x", machine.location.getBlockX()); fixture.put("y", machine.location.getBlockY()); fixture.put("z", machine.location.getBlockZ());
        fixture.put("seed_pid", ProcessHandle.current().pid()); fixture.put("state", storedState(machine));
        fixture.put("menu", encode(actual)); fixture.put("inventory_lengths", List.of(54, 27)); fixture.put("world", blockState(machine.location));
        fixtures.add(fixture);
    }

    private static Step oracle(Scenario scenario, RecipeSpec spec, ItemStack[] inventory, long energy,
                               boolean ready, ItemStack output, boolean onePerSlot) {
        if (!scenario.enabled) return new Step(energy, ready, false, List.of());
        if (Arrays.stream(INPUTS).allMatch(slot -> empty(inventory[slot]))) return new Step(energy, true, false, List.of());
        boolean single = false, buffered = false, enough = true;
        for (int position = 0; position < spec.required.length; position++) {
            int count = empty(inventory[INPUTS[position]]) ? 0 : inventory[INPUTS[position]].getAmount();
            enough &= count >= spec.required[position]; single |= count == 1; buffered |= count > 1;
        }
        if (!scenario.valid || !scenario.layout.equals("empty") || energy < 128 || !enough
                || single && buffered || single && !ready) return new Step(energy, ready, false, List.of());
        List<Map<String, Object>> calls = new ArrayList<>();
        for (int position = 0; position < spec.required.length; position++) {
            int consumed = onePerSlot ? 1 : spec.required[position];
            int before = inventory[INPUTS[position]].getAmount(), remaining = before - consumed;
            if (spec.virtual) calls.add(callback("AUTOCRAFTER_QUANTITY_PROBE_" + position, consumed, before, remaining, false, "MENU_CONSUME", true));
            if (remaining == 0) inventory[INPUTS[position]] = null; else inventory[INPUTS[position]].setAmount(remaining);
        }
        if (empty(inventory[OUTPUTS[0]])) inventory[OUTPUTS[0]] = output.clone();
        else inventory[OUTPUTS[0]].setAmount(inventory[OUTPUTS[0]].getAmount() + output.getAmount());
        return new Step(energy - 128, false, true, calls);
    }

    private static Map<String, Object> callback(String id, int amount, int before, int after,
                                                 boolean replace, String context, boolean ownerThread) {
        return Map.of("id", id, "amount", amount, "before", before, "after", after,
                "replace_consumables", replace, "context", context, "owner_thread", ownerThread);
    }

    private CompletableFuture<Void> restart() throws Exception {
        List<Map<String, Object>> saved = JSON.fromJson(Files.readString(getDataFolder().toPath().resolve("fixtures.json")),
                new TypeToken<List<Map<String, Object>>>() {}.getType());
        require(saved != null && saved.size() == SCENARIOS.size() * PROVIDERS.size(), "Complete independent seed evidence required");
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Map<String, Object> row : saved) {
            chain = chain.thenCompose(unused -> owner(() -> {
                Location location = new Location(world, ((Number) row.get("x")).intValue(),
                        ((Number) row.get("y")).intValue(), ((Number) row.get("z")).intValue());
                hold(location);
                SlimefunBlockData data = blocks.getBlockData(location);
                require(data != null, "Persisted native AutoCrafter record is missing");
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
            // Persistence is performed only by the normal server shutdown.
            return null;
        }));
    }

    private Map<String, Object> storedState(Machine machine) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("id", machine.data.getSfId());
        for (String key : List.of("energy-charge", "enabled", "single-craft-ready"))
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
        getLogger().info("FLUFFY_AUTOCRAFTER_CASE " + name + " " + row.get("passed"));
    }

    private void finish(String phase, Throwable failure) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("phase", phase); report.put("at", Instant.now().toString());
        report.put("pid", ProcessHandle.current().pid()); report.put("environment", environment);
        report.put("cases", results);
        report.put("passed", failure == null && results.size() == SCENARIOS.size() * PROVIDERS.size()
                && results.stream().allMatch(row -> Boolean.TRUE.equals(row.get("passed"))));
        if (failure != null) { report.put("fatal", failure.toString()); failure.printStackTrace(); }
        write(getDataFolder().toPath().resolve(phase + "-result.json"), report);
        getLogger().info("FLUFFY_AUTOCRAFTER_PHASE " + phase + " " + report.get("passed")); running = false;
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
    private static Scenario scenario(String name, String recipe, int[] initial, int energy, int ticks, String layout, boolean enabled, boolean valid) {
        return new Scenario(name, recipe, initial, energy, java.util.Collections.nCopies(ticks, "keep"), layout, enabled, valid);
    }
    private record Provider(String name, String id, String className, String registryClass) {}
    private record RecipeSpec(String name, int[] required, Material[] materials, boolean virtual) {}
    private record Scenario(String name, String recipe, int[] initial, int energy, List<String> actions, String layout, boolean enabled, boolean valid) {}
    private record Step(long energy, boolean ready, boolean crafted, List<Map<String, Object>> callbacks) {}
    private record Machine(SlimefunItem item, EnergyNetComponent energy, Location location,
                           SlimefunBlockData data, BlockMenu menu, Block sentinel) {}
    private static final class Check {
        private final List<Map<String, Object>> rows = new ArrayList<>();
        void that(String id, boolean passed, String detail) { rows.add(Map.of("id", id, "passed", passed, "detail", detail)); }
    }
}

