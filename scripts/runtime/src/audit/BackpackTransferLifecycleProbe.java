package audit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.BlockDataController;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.ProfileDataController;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.LocationUtils;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.items.virtual.VirtualItemHandler;
import io.github.thebusybiscuit.slimefun4.api.items.virtual.VirtualItemHandler.ItemResult;
import io.github.thebusybiscuit.slimefun4.api.items.virtual.VirtualItemHandler.ConsumeContext;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerBackpack;
import io.github.thebusybiscuit.slimefun4.core.attributes.EnergyNetComponent;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.core.networks.cargo.CargoNet;
import io.github.thebusybiscuit.slimefun4.utils.itemstack.ItemStackWrapper;
import io.ncbpfluffybear.fluffymachines.items.Barrel;
import io.ncbpfluffybear.fluffymachines.diagnostics.FluffyDoctor;
import io.ncbpfluffybear.fluffymachines.diagnostics.FluffyDoctorReport;
import io.ncbpfluffybear.fluffymachines.items.tools.WateringCan;
import io.ncbpfluffybear.fluffymachines.utils.BarrelDisplayManager;
import io.ncbpfluffybear.fluffymachines.utils.Utils;
import io.ncbpfluffybear.fluffymachines.machines.BackpackLoader;
import io.ncbpfluffybear.fluffymachines.machines.BackpackUnloader;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import java.lang.reflect.Method;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.item_transport.ItemTransportFlow;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

/** Exercises the supplied production addon; it contains no replacement transfer implementation. */
public final class BackpackTransferLifecycleProbe extends JavaPlugin {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int[] LOADER_INPUTS = {10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 23, 24, 25};
    private static final int[] UNLOADER_OUTPUTS = {28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43};
    private final List<Map<String, Object>> results = new ArrayList<>();
    private final List<Map<String, Object>> restartFixtures = new ArrayList<>();
    private final List<Gate> gates = new ArrayList<>();
    private final Set<String> firstTickLocations = new HashSet<>();
    private BlockDataController blocks;
    private ProfileDataController profiles;
    private World world;
    private int fixtureNumber;
    private boolean running;

    @Override
    public void onEnable() {
        getLogger().info("Native helper ready; no checks run until its console command is issued.");
    }

    @Override
    public void onDisable() {
        for (Gate gate : gates) gate.release.complete(null);
        for (World loadedWorld : Bukkit.getWorlds()) loadedWorld.removePluginChunkTickets(this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1 || running || !(args[0].equals("run") || args[0].equals("read"))) {
            sender.sendMessage("Usage: fluffybackpackprobe run|read (one active phase)");
            return true;
        }
        running = true;
        blocks = Slimefun.getDatabaseManager().getBlockDataController();
        profiles = Slimefun.getDatabaseManager().getProfileDataController();
        world = Bukkit.getWorlds().getFirst();
        // The helper schedules each real production tick explicitly; ambient ticks
        // must not consume additional items while the callback queue is controlled.
        Slimefun.getTickerTask().pauseItemTicker("BACKPACK_LOADER");
        Slimefun.getTickerTask().pauseItemTicker("BACKPACK_UNLOADER");
        // Native barrel visuals are ticked manually too; ambient ticks would invalidate
        // the exact 20-tick deadline observations below.
        Slimefun.getTickerTask().pauseItemTicker("SMALL_FLUFFY_BARREL");
        Slimefun.getTickerTask().pauseItemTicker("SUPERHEATED_FURNACE");
        CompletableFuture<Void> phase = args[0].equals("run") ? runChecks() : readChecks();
        phase.whenComplete((ignored, failure) -> owner(() -> {
            for (Gate gate : gates) gate.release.complete(null);
            finish(args[0], failure);
            return null;
        }));
        return true;
    }

    private CompletableFuture<Void> runChecks() {
        List<Scenario> scenarios = List.of(
                new Scenario("dolly-native-locked-chest-state", this::dollyNativeLockedChestState),
                new Scenario("foundry-native-bucket-metadata", this::foundryNativeBucketMetadata),
                new Scenario("paxel-native-item-metadata", this::paxelNativeItemMetadata),
                new Scenario("barrel-display-and-quantities", this::barrelDisplayLifecycle),
                new Scenario("barrel-native-input-consumption", this::barrelNativeInputConsumption),
                new Scenario("barrel-native-virtual-replacement", this::barrelNativeVirtualReplacement),
                new Scenario("barrel-quick-withdraw-two-outputs", this::barrelQuickWithdrawTwoOutputs),
                new Scenario("barrel-break-drop-conservation", this::barrelBreakDropConservation),
                new Scenario("barrel-native-unsafe-state-reason", this::barrelNativeUnsafeStateReason),
                new Scenario("barrel-doctor-invalid-count-preserved", this::barrelDoctorInvalidCountPreserved),
                new Scenario("watering-can-native-charge-parity", this::wateringCanNativeChargeParity),
                new Scenario("watering-can-real-paper-sapling", this::wateringCanRealPaperSapling),
                new Scenario("barrel-slimefun-cargo-metadata", this::barrelSlimefunCargoMetadata),
                new Scenario("barrel-canonical-presentation-self-heal", this::barrelCanonicalPresentationSelfHeal),
                new Scenario("barrel-historical-item-nonmerge", this::barrelHistoricalItemNonmerge),
                new Scenario("barrel-cargo-restart-write", this::barrelRestartWrite),
                new Scenario("barrel-actual-cargo-network", this::barrelActualCargoNetwork),
                new Scenario("normal-loader", () -> normal(true)),
                new Scenario("normal-unloader", () -> normal(false)),
                new Scenario("legacy-lore-loader", () -> normal(true, true)),
                new Scenario("legacy-lore-unloader", () -> normal(false, true)),
                new Scenario("loader-bound-backpack-routing", () -> routing(true, "bound")),
                new Scenario("loader-unbound-backpack-routing", () -> routing(true, "unbound")),
                new Scenario("loader-full-backpack-routing", () -> routing(true, "full")),
                new Scenario("unloader-unbound-backpack-routing", () -> routing(false, "unbound")),
                new Scenario("unloader-empty-backpack-routing", () -> routing(false, "empty")),
                new Scenario("loader-backpack-swap", () -> backpackSwap(true)),
                new Scenario("unloader-backpack-swap", () -> backpackSwap(false)),
                new Scenario("loader-input-shulker-swap", () -> forbiddenInput(false)),
                new Scenario("loader-input-backpack-swap", () -> forbiddenInput(true)),
                new Scenario("unloader-energy-budget", this::energyBudget),
                new Scenario("unloader-empty-output-filled", () -> outputFilled(true)),
                new Scenario("unloader-nonempty-output-filled", () -> outputFilled(false)),
                new Scenario("invalidated-backpack", this::invalidatedBackpack),
                new Scenario("removed-machine", this::removedMachine),
                new Scenario("loader-cache-eviction", () -> evictedMachine(true)),
                new Scenario("unloader-cache-eviction", () -> evictedMachine(false)),
                new Scenario("loader-menu-replacement", () -> evictedMachine(true, true)),
                new Scenario("unloader-menu-replacement", () -> evictedMachine(false, true)));
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Scenario scenario : scenarios) {
            chain = chain.thenCompose(ignored -> ownerCompose(scenario.body))
                    .thenCompose(check -> owner(() -> {
                        Map<String, Object> row = check.result(scenario.name);
                        results.add(row);
                        getLogger().info("FLUFFY_NATIVE_CASE " + scenario.name + " " + row.get("passed"));
                        return (Void) null;
                    }));
        }
        return chain.thenCompose(ignored -> owner(() -> {
            writeJson(getDataFolder().toPath().resolve("restart-fixtures.json"), restartFixtures);
            return (Void) null;
        }));
    }

    /**
     * Native, non-player Dolly state boundary: the existing production PDC writer
     * must carry a real locked chest's lock and custom name into the Dolly item;
     * the existing production restorer must then apply the exact lock and name
     * to a native chest. This deliberately does NOT impersonate a player's
     * Dolly pickup/place handler or move a historical owner's inventory.
     * A second Paper server process checks vanilla block-state persistence.
     */
    private CompletableFuture<Check> dollyNativeLockedChestState() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem registered = SlimefunItem.getById("DOLLY");
            if (registered == null) {
                throw new IllegalStateException("Registered production Dolly is missing");
            }
            try {
                Class<?> dollyClass = Class.forName(
                        "io.ncbpfluffybear.fluffymachines.items.tools.Dolly");
                check.that(dollyClass.isInstance(registered),
                        "Native registered DOLLY uses the production Dolly implementation");
                var save = dollyClass.getDeclaredMethod("setStoredChestData",
                        ItemStack.class, Material.class, Material.class, String.class, String.class);
                var restore = dollyClass.getDeclaredMethod("applyStoredChestData",
                        ItemStack.class, Block.class, Block.class);
                save.setAccessible(true);
                restore.setAccessible(true);

                fixtureNumber++;
                Location sourceLocation = new Location(world, 2176 + fixtureNumber * 128, 64, 2048);
                Location restoredLocation = sourceLocation.clone().add(3, 0, 0);
                holdChunk(sourceLocation);
                Block source = sourceLocation.getBlock();
                source.setType(Material.TRAPPED_CHEST, false);
                org.bukkit.block.Chest sourceState = (org.bukkit.block.Chest) source.getState();
                String lock = "dolly-native-owner-lock";
                String name = "Native Dolly Locked Chest";
                writeNativeChestLock(sourceState, lock);
                sourceState.customName(Component.text(name, NamedTextColor.AQUA));
                check.that(sourceState.update(true, false), "Native source chest lock/name committed");
                ItemStack originalContent = rich(Material.DIAMOND, 19, "dolly-lock-content");
                ((org.bukkit.block.Chest) source.getState()).getBlockInventory()
                        .setItem(0, originalContent.clone());

                ItemStack dolly = registered.getItem().clone();
                var savedSource = (org.bukkit.block.Chest) source.getState();
                String originalLock = readNativeChestLock(savedSource);
                check.that(lock.equals(originalLock) && savedSource.isLocked(),
                        "Native Paper source chest retains the exact lock");
                save.invoke(registered, dolly, source.getType(), null, originalLock,
                        Utils.legacyString(savedSource.customName()));
                var pdc = dolly.getItemMeta().getPersistentDataContainer();
                var addon = Bukkit.getPluginManager().getPlugin("FluffyMachines");
                if (addon == null) throw new IllegalStateException("Production FluffyMachines unavailable");
                check.that(lock.equals(pdc.get(new NamespacedKey(addon, "dolly_chest_lock"),
                                PersistentDataType.STRING))
                        && Material.TRAPPED_CHEST.name().equals(pdc.get(
                                new NamespacedKey(addon, "dolly_chest_type"), PersistentDataType.STRING))
                        && pdc.get(new NamespacedKey(addon, "dolly_chest_name"),
                                PersistentDataType.STRING) != null,
                        "Actual Dolly state writer preserves typed chest type, lock and custom name PDC");
                check.item(dolly, nativeCopy(dolly),
                        "Dolly lock and owner-independent metadata survive native item serialization");
                check.item(originalContent, ((org.bukkit.block.Chest) source.getState())
                        .getBlockInventory().getItem(0),
                        "Reading chest and writing Dolly PDC does not consume the source payload");

                Block restored = restoredLocation.getBlock();
                restored.setType(Material.TRAPPED_CHEST, false);
                ItemStack dollySnapshot = nativeCopy(dolly);
                restore.invoke(registered, dolly, restored, null);
                var restoredState = (org.bukkit.block.Chest) restored.getState();
                check.that(lock.equals(readNativeChestLock(restoredState))
                        && restoredState.isLocked(),
                        "Actual Dolly state restorer applies exact lock to native Paper chest");
                check.that(restoredState.customName() != null
                        && name.equals(PlainTextComponentSerializer.plainText()
                                .serialize(restoredState.customName())),
                        "Actual Dolly state restorer applies original plain custom chest name");
                check.item(dollySnapshot, dolly,
                        "Dolly state restore leaves serialized PDC and item identity untouched");

                // The production storage transaction is not tested here. Seed a
                // separate native chest with an independent cloned fixture
                // solely to prove that its contents and lock survive restart.
                restoredState.getBlockInventory().setItem(0, originalContent.clone());
                check.item(originalContent, ((org.bukkit.block.Chest) restored.getState())
                        .getBlockInventory().getItem(0), "Native restored chest stores 19 items exactly");
                Map<String, Object> fixture = new LinkedHashMap<>();
                fixture.put("x", restored.getX());
                fixture.put("y", restored.getY());
                fixture.put("z", restored.getZ());
                fixture.put("type", restored.getType().name());
                fixture.put("lock", lock);
                fixture.put("name", name);
                fixture.put("dolly", Base64.getEncoder().encodeToString(dolly.serializeAsBytes()));
                fixture.put("contents", encodeItems(
                        ((org.bukkit.block.Chest) restored.getState()).getBlockInventory()
                                .getStorageContents()));
                writeJson(getDataFolder().toPath().resolve("dolly-lock-restart-fixture.json"), fixture);
                check.note("Production Dolly lock/name PDC writer + restorer on real chest; "
                        + "not a player-triggered pickup/place or crash-atomic inventory transfer.");
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException("Production Dolly chest state bridge unavailable", ex);
            }
            return check;
        }).thenCompose(check -> dollyLockPreservation().thenApply(guard -> {
            check.assertions.addAll(guard.assertions);
            check.notes.addAll(guard.notes);
            return check;
        }));
    }

    /** Read-only native predicate observation for the isolated lock regression. */
    private static Object dollyNativeLock(org.bukkit.block.Chest chest) throws ReflectiveOperationException {
        Method reader = null;
        for (Class<?> type = chest.getClass(); type != null && reader == null; type = type.getSuperclass()) {
            try { reader = type.getDeclaredMethod("getSnapshot"); }
            catch (NoSuchMethodException absent) { /* protected inherited fixture accessor */ }
        }
        if (reader == null) throw new NoSuchMethodException("Native chest snapshot accessor");
        reader.setAccessible(true);
        Object snapshot = reader.invoke(chest);
        return snapshot.getClass().getField("lockKey").get(snapshot);
    }

    private static Map<String, Boolean> dollyLockTruth(org.bukkit.block.Chest chest, Map<String, ItemStack> keys)
            throws ReflectiveOperationException {
        Object lock = dollyNativeLock(chest);
        Method copy = Class.forName("org.bukkit.craftbukkit.inventory.CraftItemStack")
                .getMethod("asNMSCopy", ItemStack.class);
        Method unlocks = lock.getClass().getMethod("unlocksWith", copy.getReturnType());
        Map<String, Boolean> truth = new LinkedHashMap<>();
        for (var key : keys.entrySet())
            truth.put(key.getKey(), (Boolean) unlocks.invoke(lock, copy.invoke(null, key.getValue())));
        return truth;
    }

    private static String dollyChestBytes(org.bukkit.block.Chest chest) {
        ItemStack carrier = new ItemStack(chest.getType());
        var meta = (org.bukkit.inventory.meta.BlockStateMeta) carrier.getItemMeta();
        meta.setBlockState(chest);
        carrier.setItemMeta(meta);
        return Base64.getEncoder().encodeToString(carrier.serializeAsBytes());
    }

    private static ItemStack dollyLegacyKey(String name) {
        ItemStack key = new ItemStack(Material.DIAMOND);
        var meta = key.getItemMeta();
        // Exact legacy name construction is intentional: an Adventure literal
        // can have a different native component shape from setLock(String).
        meta.setDisplayName(name);
        key.setItemMeta(meta);
        return key;
    }

    private List<Block> dollyFixtureBlocks(Location location, boolean pair) {
        holdChunk(location);
        List<Block> parts = new ArrayList<>();
        for (int index = 0; index < (pair ? 2 : 1); index++) {
            Block block = location.clone().add(index, 0, 0).getBlock();
            block.setType(Material.TRAPPED_CHEST, false);
            var data = (org.bukkit.block.data.type.Chest) block.getBlockData();
            data.setFacing(BlockFace.NORTH);
            data.setType(pair ? (index == 0 ? org.bukkit.block.data.type.Chest.Type.LEFT
                    : org.bukkit.block.data.type.Chest.Type.RIGHT) : org.bukkit.block.data.type.Chest.Type.SINGLE);
            block.setBlockData(data, false);
            parts.add(block);
        }
        return parts;
    }

    /** Real admission checks, including the primary-lock rule for both halves. */
    private CompletableFuture<Check> dollyLockPreservation() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem dolly = SlimefunItem.getById("DOLLY");
            if (dolly == null) throw new IllegalStateException("Registered Dolly missing");
            List<Map<String, Object>> fixtures = new ArrayList<>();
            try {
                Method guard = dolly.getClass().getDeclaredMethod("canPreserveLock", org.bukkit.block.Chest.class, String.class);
                Method pickup = dolly.getClass().getDeclaredMethod("canPickupChest", Block.class, org.bukkit.entity.Player.class);
                Method save = dolly.getClass().getDeclaredMethod("setStoredChestData", ItemStack.class,
                        Material.class, Material.class, String.class, String.class);
                Method restore = dolly.getClass().getDeclaredMethod("applyStoredChestData", ItemStack.class, Block.class, Block.class);
                for (Method method : List.of(guard, pickup, save, restore)) method.setAccessible(true);
                for (String mode : List.of("unlocked", "legacy_name", "item_material", "item_unnamed_pdc", "item_named_pdc",
                        "pair_equal_legacy", "pair_equal_unlocked", "pair_different_legacy", "pair_locked_unlocked", "pair_unlocked_locked")) {
                    boolean pair = mode.startsWith("pair_");
                    boolean allowed = List.of("unlocked", "legacy_name", "pair_equal_legacy", "pair_equal_unlocked").contains(mode);
                    fixtureNumber++;
                    Location location = new Location(world, 16384 + fixtureNumber * 128, 64, 12288);
                    List<Block> parts = dollyFixtureBlocks(location, pair);
                    ItemStack exactKey = mode.equals("legacy_name") || pair ? dollyLegacyKey("Dolly native lock key") : new ItemStack(Material.DIAMOND);
                    if (mode.contains("_pdc")) {
                        var meta = exactKey.getItemMeta();
                        if (mode.equals("item_named_pdc")) meta.displayName(Component.text("Dolly native lock key"));
                        meta.lore(List.of(Component.text("Private lock owner")));
                        meta.getPersistentDataContainer().set(new NamespacedKey(this, "lock_owner"), PersistentDataType.STRING, "original-owner");
                        meta.getPersistentDataContainer().set(new NamespacedKey(this, "lock_wide"), PersistentDataType.LONG, 9007199254741111L);
                        exactKey.setItemMeta(meta);
                    }
                    for (int index = 0; index < parts.size(); index++) {
                        var state = (org.bukkit.block.Chest) parts.get(index).getState();
                        if (mode.startsWith("item_")) state.setLockItem(exactKey);
                        else {
                            String name = switch (mode) {
                                case "legacy_name", "pair_equal_legacy" -> "Dolly native lock key";
                                case "pair_different_legacy" -> index == 0 ? "Dolly native lock key" : "Other half key";
                                case "pair_locked_unlocked" -> index == 0 ? "Dolly native lock key" : null;
                                case "pair_unlocked_locked" -> index == 0 ? null : "Dolly native lock key";
                                default -> null;
                            };
                            writeNativeChestLock(state, name);
                        }
                        state.customName(Component.text("Native Dolly guard " + mode));
                        check.that(state.update(true, false), mode + ": source half " + index + " state committed");
                        var inventory = ((org.bukkit.block.Chest) parts.get(index).getState()).getBlockInventory();
                        inventory.setItem(0, rich(Material.DIAMOND, 19 + index, "dolly-guard-content-" + mode + "-" + index));
                        inventory.setItem(8, rich(Material.EMERALD, 7 + index, "dolly-guard-unrelated-" + mode + "-" + index));
                    }
                    check.that(((org.bukkit.block.Chest) parts.getFirst().getState()).getInventory().getSize() == (pair ? 54 : 27),
                            mode + ": actual native single/double chest topology is present");
                    Map<String, ItemStack> keys = new LinkedHashMap<>();
                    keys.put("exact", exactKey.clone());
                    keys.put("wrong_material_same_components", exactKey.withType(Material.DIRT));
                    ItemStack otherOwner = exactKey.clone();
                    var ownerMeta = otherOwner.getItemMeta();
                    ownerMeta.getPersistentDataContainer().set(new NamespacedKey(this, "lock_owner"), PersistentDataType.STRING, "foreign-owner");
                    otherOwner.setItemMeta(ownerMeta); keys.put("different_owner", otherOwner);
                    keys.put("legacy_named_diamond", dollyLegacyKey("Dolly native lock key"));
                    keys.put("legacy_named_dirt", dollyLegacyKey("Dolly native lock key").withType(Material.DIRT));
                    keys.put("other_half_key", dollyLegacyKey("Other half key"));
                    keys.put("plain_diamond", new ItemStack(Material.DIAMOND));
                    keys.put("unrelated_dirt", new ItemStack(Material.DIRT));
                    keys.put("empty_hand", new ItemStack(Material.AIR));
                    List<Map<String, Object>> before = new ArrayList<>();
                    for (Block part : parts) before.add(dollyLockPart(part, keys));
                    if (mode.startsWith("item_")) {
                        Map<?, ?> sourceTruth = (Map<?, ?>) before.getFirst().get("truth");
                        check.that(Boolean.TRUE.equals(before.getFirst().get("locked"))
                                        && Boolean.TRUE.equals(sourceTruth.get("exact"))
                                        && Boolean.FALSE.equals(sourceTruth.get("wrong_material_same_components"))
                                        && Boolean.FALSE.equals(sourceTruth.get("unrelated_dirt"))
                                        && Boolean.FALSE.equals(sourceTruth.get("empty_hand")),
                                mode + ": valid native item lock accepts its exact key and refuses wrong material, unrelated dirt and empty hand");
                        if (mode.contains("_pdc")) check.that(Boolean.FALSE.equals(sourceTruth.get("different_owner")),
                                mode + ": valid native rich lock refuses the same item with a different typed owner");
                    }
                    List<String> messages = new ArrayList<>();
                    java.util.UUID fixturePlayer = java.util.UUID.randomUUID();
                    org.bukkit.entity.Player player = (org.bukkit.entity.Player) java.lang.reflect.Proxy.newProxyInstance(
                            org.bukkit.entity.Player.class.getClassLoader(), new Class<?>[] {org.bukkit.entity.Player.class},
                            (proxy, method, args) -> switch (method.getName()) {
                                case "getUniqueId" -> fixturePlayer;
                                case "getName" -> "DollyLockFixture";
                                case "getWorld" -> world;
                                case "getLocation" -> location.clone();
                                case "isOnline", "isValid", "isOp", "hasPermission" -> true;
                                case "sendMessage" -> { messages.add(Arrays.toString(args)); yield null; }
                                case "hashCode" -> fixturePlayer.hashCode();
                                case "equals" -> proxy == args[0];
                                case "toString" -> "DollyLockFixture";
                                default -> throw new UnsupportedOperationException("Unexpected Dolly fixture Player call " + method.getName());
                            });
                    String restoredLock = readNativeChestLock((org.bukkit.block.Chest) parts.getFirst().getState());
                    boolean allRepresentable = true;
                    for (Block part : parts) allRepresentable &= Boolean.TRUE.equals(guard.invoke(null,
                            (org.bukkit.block.Chest) part.getState(), restoredLock));
                    check.that(allRepresentable == allowed, mode + ": actual primary-string snapshot guard returns the expected result");
                    for (Block clicked : parts) {
                        check.that(Boolean.TRUE.equals(pickup.invoke(dolly, clicked, player)) == allowed,
                                mode + ": actual pickup preflight from each clicked half accepts only a lossless restore");
                    }
                    if (!allowed) check.that(!messages.isEmpty(), mode + ": refused pickup provides a player-visible explanation");
                    List<Map<String, Object>> after = new ArrayList<>();
                    for (Block part : parts) after.add(dollyLockPart(part, keys));
                    check.that(before.equals(after), mode + ": admission check preserves every source half, exact contents and native lock predicate");

                    org.bukkit.inventory.Inventory nativeDolly = Bukkit.createInventory(null, 9);
                    nativeDolly.setItem(0, nativeCopy(dolly.getItem()));
                    ItemStack carried = nativeDolly.getItem(0);
                    var carriedMeta = carried.getItemMeta();
                    carriedMeta.getPersistentDataContainer().set(new NamespacedKey(this, "dolly_guard_owner"), PersistentDataType.STRING, "guard-owner");
                    carriedMeta.getPersistentDataContainer().set(new NamespacedKey(this, "dolly_guard_wide"), PersistentDataType.LONG, 9007199254741111L);
                    carriedMeta.getPersistentDataContainer().set(new NamespacedKey(this, "dolly_guard_bytes"), PersistentDataType.BYTE_ARRAY, new byte[] {0, 1, -1, 7});
                    carried.setItemMeta(carriedMeta);
                    String beforeDolly = Base64.getEncoder().encodeToString(carried.serializeAsBytes());
                    List<Map<String, Object>> restoredParts = new ArrayList<>();
                    if (allowed) {
                        List<Block> targets = dollyFixtureBlocks(location.clone().add(0, 0, 5), pair);
                        save.invoke(dolly, carried, Material.TRAPPED_CHEST, pair ? Material.TRAPPED_CHEST : null,
                                restoredLock, "Native Dolly guard " + mode);
                        String storedDolly = Base64.getEncoder().encodeToString(carried.serializeAsBytes());
                        restore.invoke(dolly, carried, targets.getFirst(), pair ? targets.get(1) : null);
                        check.that(storedDolly.equals(Base64.getEncoder().encodeToString(carried.serializeAsBytes())),
                                mode + ": allowed legacy restorer does not mutate the carried Dolly bytes");
                        for (int index = 0; index < targets.size(); index++) {
                            var target = (org.bukkit.block.Chest) targets.get(index).getState();
                            target.getBlockInventory().setContents(decodeItems(before.get(index).get("contents")));
                            Map<String, Object> restoredPart = dollyLockPart(targets.get(index), keys);
                            restoredParts.add(restoredPart);
                            check.that(before.get(index).get("truth").equals(restoredPart.get("truth")),
                                    mode + ": allowed legacy restoration preserves each half's actual key acceptance rules");
                            check.that(before.get(index).get("contents").equals(restoredPart.get("contents")),
                                    mode + ": independent restored content fixture retains exact amounts and typed metadata");
                        }
                    } else {
                        check.that(beforeDolly.equals(Base64.getEncoder().encodeToString(carried.serializeAsBytes())),
                                mode + ": refused fixture leaves the Dolly item exact and never invokes its writer/restorer");
                        check.that(location.clone().add(0, 0, 5).getBlock().getType().isAir(),
                                mode + ": refused fixture creates no destination chest");
                    }
                    checkDollyOwner(check, carried, mode);
                    Map<String, Object> fixture = new LinkedHashMap<>();
                    fixture.put("mode", mode); fixture.put("allowed", allowed); fixture.put("source_parts", before);
                    fixture.put("restored_parts", restoredParts);
                    Map<String, String> keyBytes = new LinkedHashMap<>();
                    for (var entry : keys.entrySet()) keyBytes.put(entry.getKey(), entry.getValue().getType().isAir() ? ""
                            : Base64.getEncoder().encodeToString(entry.getValue().serializeAsBytes()));
                    fixture.put("keys", keyBytes);
                    fixture.put("dolly", Base64.getEncoder().encodeToString(carried.serializeAsBytes()));
                    ItemStack imported = nativeCopy(carried);
                    fixture.put("dolly_imported", Base64.getEncoder().encodeToString(imported.serializeAsBytes()));
                    fixture.put("dolly_import_equals", carried.equals(imported));
                    fixture.put("messages", messages);
                    fixtures.add(fixture);
                }
                writeJson(getDataFolder().toPath().resolve("dolly-lock-guard-fixtures.json"), fixtures);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Native Dolly lock guard fixture unavailable", failure);
            }
            check.note("Actual private admission and representability checks; synthetic Player has no external protection modules. Positive destination contents are independent cloned fixtures, not a connected-player transfer. Reflection observes predicates only; production uses public snapshots. Scope is lock preservation, not complete arbitrary TileState movement.");
            return check;
        });
    }

    private Map<String, Object> dollyLockPart(Block block, Map<String, ItemStack> keys) throws ReflectiveOperationException {
        var state = (org.bukkit.block.Chest) block.getState();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("x", block.getX()); result.put("y", block.getY()); result.put("z", block.getZ());
        result.put("material", block.getType().name()); result.put("block_data", block.getBlockData().getAsString());
        result.put("locked", state.isLocked()); result.put("legacy_lock", readNativeChestLock(state));
        result.put("truth", dollyLockTruth(state, keys)); result.put("chest_bytes", dollyChestBytes(state));
        result.put("contents", encodeItems(state.getBlockInventory().getContents()));
        return result;
    }

    private void checkDollyOwner(Check check, ItemStack item, String mode) {
        var pdc = item.getItemMeta().getPersistentDataContainer();
        check.that(item.getType() == Material.MINECART && item.getAmount() == 1
                        && "guard-owner".equals(pdc.get(new NamespacedKey(this, "dolly_guard_owner"), PersistentDataType.STRING))
                        && Long.valueOf(9007199254741111L).equals(pdc.get(new NamespacedKey(this, "dolly_guard_wide"), PersistentDataType.LONG))
                        && Arrays.equals(new byte[] {0, 1, -1, 7}, pdc.get(new NamespacedKey(this, "dolly_guard_bytes"), PersistentDataType.BYTE_ARRAY))
                        && "DOLLY".equals(Slimefun.getItemDataService().getItemData(item.getItemMeta()).orElse(null)),
                mode + ": Dolly identity, quantity and STRING/LONG/BYTE_ARRAY owner data remain exact");
    }

    private CompletableFuture<Void> readDollyLockPreservation() {
        return owner(() -> {
            try {
                Type type = new TypeToken<List<Map<String, Object>>>() {}.getType();
                List<Map<String, Object>> fixtures = JSON.fromJson(Files.readString(getDataFolder().toPath()
                        .resolve("dolly-lock-guard-fixtures.json")), type);
                if (fixtures == null || fixtures.size() != 10) throw new IllegalStateException("Expected all ten Dolly lock guard fixtures");
                for (Map<String, Object> fixture : fixtures) {
                    Check check = new Check();
                    String mode = (String) fixture.get("mode");
                    Map<String, ItemStack> keys = new LinkedHashMap<>();
                    for (var entry : ((Map<?, ?>) fixture.get("keys")).entrySet()) keys.put((String) entry.getKey(),
                            ((String) entry.getValue()).isEmpty() ? new ItemStack(Material.AIR)
                                    : ItemStack.deserializeBytes(Base64.getDecoder().decode((String) entry.getValue())));
                    for (String collection : List.of("source_parts", "restored_parts")) {
                        for (Object part : (List<?>) fixture.get(collection)) {
                            var expected = (Map<?, ?>) part;
                            Location location = new Location(world, ((Number) expected.get("x")).intValue(),
                                    ((Number) expected.get("y")).intValue(), ((Number) expected.get("z")).intValue());
                            holdChunk(location);
                            Map<String, Object> actual = dollyLockPart(location.getBlock(), keys);
                            for (String field : List.of("material", "block_data", "locked", "legacy_lock", "truth", "chest_bytes", "contents"))
                                check.that(java.util.Objects.equals(expected.get(field), actual.get(field)),
                                        mode + ": " + collection + " exact " + field + " survives separate-JVM restart");
                        }
                    }
                    ItemStack carried = ItemStack.deserializeBytes(Base64.getDecoder().decode((String) fixture.get("dolly")));
                    checkDollyOwner(check, carried, mode + " restart");
                    // Preserve and report both encodings without claiming that a
                    // native import guarantees byte-order-stable NBT serialization.
                    check.that(Boolean.TRUE.equals(fixture.get("dolly_import_equals")),
                            mode + ": native Dolly import preserves all item metadata equality");
                    check.note("Opaque saved Dolly bytes are retained in the receipt; decoded typed owner/identity fields are checked separately from NBT encoding order.");
                    results.add(check.result("restart-dolly-lock-guard-" + mode));
                }
                return (Void) null;
            } catch (ReflectiveOperationException | java.io.IOException failure) {
                throw new IllegalStateException("Native Dolly guard restart unavailable", failure);
            }
        });
    }

    /** Reflect legacy Paper lock methods without adding compiler deprecation debt. */
    private static void writeNativeChestLock(org.bukkit.block.Chest chest, String lock) {
        try {
            org.bukkit.block.Lockable.class.getMethod("setLock", String.class).invoke(chest, lock);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Paper chest lock write API unavailable", ex);
        }
    }

    private static String readNativeChestLock(org.bukkit.block.Chest chest) {
        try {
            return (String) org.bukkit.block.Lockable.class.getMethod("getLock").invoke(chest);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Paper chest lock read API unavailable", ex);
        }
    }

    /**
     * Exercises the real registered Fluffy Barrel ticker and Bukkit ItemDisplay entities.
     * Inputs and output slots remain physical inventories; only the presentation cache is delayed.
     */
    /**
     * Native Cargo-facing insertion of two different registered Slimefun items.
     * Cosmetic Adventure component layouts may vary; lore and Slimefun identity may not.
     */
    /**
     * Paper's documented replacement for deprecated ItemStack.setType is
     * withType + setting the returned stack in its destination inventory.
     * Exercise the detached production helper, its exact historical native
     * metadata oracle, and actual ignition with native physical hand storage.
     */
    /** Actual registered ignition with supported synchronous spawn callbacks and native physical hand storage. */
    private CompletableFuture<Check> foundryNativeIgnitionTransaction() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem registered = SlimefunItem.getById("FOUNDRY");
            if (!(registered instanceof io.ncbpfluffybear.fluffymachines.multiblocks.Foundry foundry))
                throw new IllegalStateException("Registered production Foundry missing");
            SlimefunItem furnaceItem = SlimefunItem.getById("SUPERHEATED_FURNACE");
            if (furnaceItem == null) throw new IllegalStateException("Superheated Furnace missing");
            List<Map<String, Object>> observations = new ArrayList<>();
            for (String mode : List.of("accepted", "cancelled", "replace_furnace", "replace_hand", "reentrant")) {
                fixtureNumber++;
                Location location = new Location(world, 4096 + fixtureNumber * 128, 64, 4096);
                Chunk chunk = holdChunk(location);
                blocks.getChunkData(chunk);
                Block block = location.getBlock();
                block.setType(Material.BLAST_FURNACE, false);
                for (int direction : new int[] {-1, 1}) for (int y = 0; y >= -2; y--)
                    block.getRelative(direction, y, 0).setType(Material.NETHERITE_BLOCK, false);
                block.getRelative(0, -1, 0).setType(Material.GLASS, false);
                block.getRelative(0, -2, 0).setType(Material.CAULDRON, false);
                SlimefunBlockData data = blocks.createBlock(location, furnaceItem.getId());
                BlockMenu menu = data.getBlockMenu();
                if (!data.isDataLoaded() || menu == null) throw new IllegalStateException("Native Foundry menu missing");
                data.setData("accessible", "true");
                data.setData("stored", "0");
                org.bukkit.block.Furnace beforeFurnace = (org.bukkit.block.Furnace) block.getState();
                beforeFurnace.setBurnTime((short) 0);
                beforeFurnace.update(true, false);
                ItemStack original = rich(Material.LAVA_BUCKET, 1, "foundry-ignition-" + mode);
                NamespacedKey ownerKey = new NamespacedKey(this, "foundry_owner");
                var originalMeta = original.getItemMeta();
                originalMeta.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, "original-owner");
                original.setItemMeta(originalMeta);
                Slimefun.getItemDataService().setItemData(original, "REINFORCED_PLATE");
                ItemStack unrelated = rich(Material.EMERALD, 7, "foundry-unselected-" + mode);
                org.bukkit.inventory.Inventory handStorage = Bukkit.createInventory(null, 54);
                handStorage.setItem(0, original.clone());
                handStorage.setItem(8, unrelated.clone());
                List<String> inventoryBefore = encodeItems(handStorage.getContents());
                List<String> menuBefore = encodeItems(menu.getContents());
                List<String> messages = new ArrayList<>();
                org.bukkit.inventory.PlayerInventory inventory =
                    (org.bukkit.inventory.PlayerInventory) java.lang.reflect.Proxy.newProxyInstance(
                        org.bukkit.inventory.PlayerInventory.class.getClassLoader(),
                        new Class<?>[] {org.bukkit.inventory.PlayerInventory.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "getItemInMainHand" -> handStorage.getItem(0);
                            case "setItemInMainHand" -> { handStorage.setItem(0, (ItemStack) args[0]); yield null; }
                            case "getItemInOffHand" -> handStorage.getItem(40);
                            case "setItemInOffHand" -> { handStorage.setItem(40, (ItemStack) args[0]); yield null; }
                            case "getHeldItemSlot" -> 0;
                            case "getItem" -> handStorage.getItem((Integer) args[0]);
                            case "setItem" -> { handStorage.setItem((Integer) args[0], (ItemStack) args[1]); yield null; }
                            case "getContents" -> handStorage.getContents();
                            case "getStorageContents" -> Arrays.copyOf(handStorage.getContents(), 36);
                            default -> throw new UnsupportedOperationException("Unexpected native hand bridge method: " + method.getName());
                        });
                org.bukkit.entity.Player player = (org.bukkit.entity.Player)
                    java.lang.reflect.Proxy.newProxyInstance(org.bukkit.entity.Player.class.getClassLoader(),
                        new Class<?>[] {org.bukkit.entity.Player.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "getInventory" -> inventory;
                            case "getWorld" -> world;
                            case "getLocation" -> location.clone().add(0.5, 0, 1.5);
                            case "getName" -> "FoundryNativeFixture";
                            case "sendMessage" -> { messages.add(Arrays.toString(args)); yield null; }
                            default -> throw new UnsupportedOperationException("Unexpected native player bridge method: " + method.getName());
                        });
                // This live foreign entity is never part of the attempted ignition.
                org.bukkit.entity.ArmorStand foreign = world.spawn(location.clone().add(2, 0, 0),
                        org.bukkit.entity.ArmorStand.class, stand -> {
                            stand.setGravity(false);
                            stand.customName(Component.text("foundry-foreign-sentinel"));
                        });
                List<org.bukkit.entity.ArmorStand> attempts = new ArrayList<>();
                Set<java.util.UUID> seen = new java.util.HashSet<>();
                Map<String, Integer> eventTypes = new LinkedHashMap<>();
                var entered = new java.util.concurrent.atomic.AtomicBoolean();
                var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
                var afterCallback = new java.util.concurrent.atomic.AtomicReference<List<String>>();
                org.bukkit.event.Listener listener = new org.bukkit.event.Listener() {};
                org.bukkit.plugin.EventExecutor executor = (ignored, event) -> {
                    if (!(event instanceof org.bukkit.event.entity.EntitySpawnEvent spawn)
                            || !(spawn.getEntity() instanceof org.bukkit.entity.ArmorStand stand)
                            || stand.getWorld() != world || stand.getLocation().distanceSquared(location) > 16) return;
                    eventTypes.merge(event.getClass().getSimpleName(), 1, Integer::sum);
                    if (!seen.add(stand.getUniqueId())) return;
                    attempts.add(stand);
                    switch (mode) {
                        case "cancelled" -> { spawn.setCancelled(true); cancelled.set(true); }
                        case "replace_furnace" -> block.setType(Material.STONE, false);
                        case "replace_hand" -> {
                            handStorage.setItem(40, handStorage.getItem(0));
                            handStorage.setItem(0, rich(Material.DIAMOND, 3, "foreign-hand-owner"));
                            afterCallback.set(encodeItems(handStorage.getContents()));
                        }
                        case "reentrant" -> { if (entered.compareAndSet(false, true)) foundry.onInteract(player, block); }
                        default -> { }
                    }
                };
                getServer().getPluginManager().registerEvent(org.bukkit.event.entity.EntitySpawnEvent.class,
                        listener, org.bukkit.event.EventPriority.HIGHEST, executor, this, false);
                getServer().getPluginManager().registerEvent(org.bukkit.event.entity.CreatureSpawnEvent.class,
                        listener, org.bukkit.event.EventPriority.HIGHEST, executor, this, false);
                Throwable failure = null;
                try {
                    foundry.onInteract(player, block);
                } catch (Throwable problem) {
                    failure = problem;
                } finally {
                    org.bukkit.event.HandlerList.unregisterAll(listener);
                }
                ItemStack hand = handStorage.getItem(0);
                String ignited = data.getData("ignited");
                String standId = data.getData("stand");
                org.bukkit.entity.Entity recorded = standId == null ? null : Bukkit.getEntity(java.util.UUID.fromString(standId));
                int burn = block.getState() instanceof org.bukkit.block.Furnace furnace ? furnace.getBurnTime() : -1;
                boolean functional = "true".equals(ignited) && block.getType() == Material.BLAST_FURNACE && burn > 0;
                long live = attempts.stream().filter(entity -> entity.isValid() && !entity.isDead()).count();
                boolean expectedSuccess = mode.equals("accepted") || mode.equals("cancelled") || mode.equals("reentrant");
                check.that(failure == null, mode + ": production invocation completes without an exception");
                check.that(attempts.size() == 1, mode + ": exactly one actual native ArmorStand spawn attempt");
                check.that(foreign.isValid() && !foreign.isDead()
                                && Component.text("foundry-foreign-sentinel").equals(foreign.customName()),
                        mode + ": nearby foreign entity is preserved exactly");
                check.that(Arrays.equals(unrelated.serializeAsBytes(), handStorage.getItem(8).serializeAsBytes()),
                        mode + ": unrelated native inventory slot remains byte-exact");
                check.that(menuBefore.equals(encodeItems(menu.getContents())), mode + ": physical Foundry machine menu unchanged");
                List<String> expectedInventory = new ArrayList<>(inventoryBefore);
                if (expectedSuccess) {
                    expectedInventory.set(0, Base64.getEncoder().encodeToString(original.withType(Material.BUCKET).serializeAsBytes()));
                    check.that(functional && burn == (short) 1000000,
                            mode + ": functional furnace is ignited with the historical burn time");
                    check.that(expectedInventory.equals(encodeItems(handStorage.getContents())),
                            mode + ": exactly one metadata-exact fuel conversion; every other native slot is byte-exact");
                    if (mode.equals("cancelled")) {
                        check.that(cancelled.get() && live == 0 && (recorded == null || !recorded.isValid()),
                                "cancelled: optional cosmetic rejection preserves functional ignition without a live decoration");
                    } else {
                        check.that(live == 1 && recorded == attempts.getFirst() && recorded.isValid(),
                                mode + ": exactly the attempted live stand is recorded by the working furnace");
                    }
                } else {
                    if (mode.equals("replace_hand")) {
                        expectedInventory = afterCallback.get();
                        check.that(expectedInventory != null && expectedInventory.equals(encodeItems(handStorage.getContents())),
                                "changed hand: exact post-listener inventory is untouched, including original lava now in offhand");
                        check.that(Arrays.equals(original.serializeAsBytes(), handStorage.getItem(40).serializeAsBytes())
                                        && handStorage.getItem(0).getType() == Material.DIAMOND && handStorage.getItem(0).getAmount() == 3,
                                "changed hand: original owned lava and foreign replacement both survive byte-exact");
                        check.that(block.getType() == Material.BLAST_FURNACE && burn == 0,
                                "changed hand: original furnace remains unignited with no fuel spent");
                    } else {
                        check.that(block.getType() == Material.STONE && inventoryBefore.equals(encodeItems(handStorage.getContents())),
                                "changed furnace: foreign block and complete original hand inventory are preserved");
                    }
                    check.that(!functional && live == 0 && standId == null && ignited == null,
                            mode + ": aborted ignition has no false record and no attempt-owned orphan");
                }
                if (mode.equals("reentrant")) {
                    check.that(entered.get() && attempts.size() == 1 && live == 1,
                            "reentrant: actual nested onInteract cannot create a second stand or consume fuel twice");
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("mode", mode); row.put("failure", failure == null ? null : failure.toString());
                row.put("x", location.getBlockX()); row.put("y", location.getBlockY()); row.put("z", location.getBlockZ());
                row.put("expected_success", expectedSuccess); row.put("expected_inventory", expectedInventory);
                row.put("foreign_id", foreign.getUniqueId().toString());
                row.put("attempt_ids", attempts.stream().map(entity -> entity.getUniqueId().toString()).toList());
                row.put("functional_ignition", functional); row.put("hand_type", hand == null ? null : hand.getType().name());
                row.put("hand_amount", hand == null ? 0 : hand.getAmount());
                row.put("inventory_before", inventoryBefore); row.put("inventory_after", encodeItems(handStorage.getContents()));
                row.put("original", Base64.getEncoder().encodeToString(original.serializeAsBytes()));
                row.put("expected_bucket", Base64.getEncoder().encodeToString(original.withType(Material.BUCKET).serializeAsBytes()));
                row.put("ignited", ignited); row.put("stand_id", standId); row.put("recorded_stand_live", recorded != null && recorded.isValid() && !recorded.isDead());
                row.put("attempts", attempts.size()); row.put("live_stands", live); row.put("events", eventTypes);
                row.put("cancelled", cancelled.get()); row.put("burn_time", burn); row.put("furnace_type", block.getType().name()); row.put("messages", messages);
                observations.add(row);
                check.note(mode + " functional=" + functional + " hand=" + (hand == null ? "empty" : hand.getType() + "x" + hand.getAmount())
                        + " burn=" + burn + " ignited=" + ignited + " stand=" + standId + " attempts=" + attempts.size()
                        + " live=" + live + " cancelled=" + cancelled.get() + " failure=" + failure + " events=" + eventTypes);
                // Keep real world/Slimefun state for the separate-JVM read phase.
                // The synthetic native inventory is recorded as exact bytes only;
                // it is not represented as a connected player's saved inventory.
            }
            writeJson(getDataFolder().toPath().resolve("foundry-ignition-restart-fixtures.json"), observations);
            check.note("Actual production onInteract uses native CraftInventory-backed hand storage via a synthetic Player bridge. Separate-JVM checks cover world/data/entity persistence; no connected-player, permission-routing, or Folia claim.");
            return check;
        });
    }

    private CompletableFuture<Check> foundryNativeBucketMetadata() {
        return owner(() -> {
            Check check = new Check();
            ItemStack held = rich(Material.LAVA_BUCKET, 1, "foundry-lava");
            var meta = held.getItemMeta();
            meta.displayName(Component.text("Foundry lava", NamedTextColor.GRAY)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(Component.text("Private owner metadata", NamedTextColor.AQUA)
                    .decoration(TextDecoration.ITALIC, false)));
            var ownerKey = new NamespacedKey(this, "foundry_owner");
            var markerKey = new NamespacedKey(this, "marker");
            var wideKey = new NamespacedKey(this, "wide");
            meta.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, "owner-A");
            held.setItemMeta(meta);
            Slimefun.getItemDataService().setItemData(held, "REINFORCED_PLATE");
            ItemStack before = nativeCopy(held);
            ItemStack candidate = held.withType(Material.BUCKET);
            check.that(candidate != held,
                    "Paper withType returns a new stack; no in-place aliasing");
            check.that(candidate.getType() == Material.BUCKET && candidate.getAmount() == 1,
                    "Modern bucket transition retains type and original amount");
            check.item(before, held, "Modern withType leaves the source lava bucket untouched");
            var originalMeta = held.getItemMeta();
            var candidateMeta = candidate.getItemMeta();
            check.that(java.util.Objects.equals(originalMeta.displayName(), candidateMeta.displayName())
                    && java.util.Objects.equals(originalMeta.lore(), candidateMeta.lore()),
                    "Modern bucket conversion retains exact rich Adventure name and ordered lore");
            check.that("owner-A".equals(candidateMeta.getPersistentDataContainer()
                    .get(ownerKey, PersistentDataType.STRING))
                    && "foundry-lava".equals(candidateMeta.getPersistentDataContainer()
                    .get(markerKey, PersistentDataType.STRING))
                    && Long.valueOf(9_007_199_254_741_111L).equals(candidateMeta
                    .getPersistentDataContainer().get(wideKey, PersistentDataType.LONG)),
                    "Modern bucket conversion retains typed owner, string and long PDC");
            check.that("REINFORCED_PLATE".equals(Slimefun.getItemDataService()
                    .getItemData(candidateMeta).orElse(null)),
                    "Modern bucket conversion retains the exact registered Slimefun PDC ID");
            check.item(candidate, nativeCopy(candidate),
                    "Converted item metadata survives real native byte serialization");
            try {
                Class<?> foundry = Class.forName(
                    "io.ncbpfluffybear.fluffymachines.multiblocks.Foundry");
                Method convert = foundry.getDeclaredMethod("emptyBucket", ItemStack.class);
                convert.setAccessible(true);
                ItemStack source = nativeCopy(before);
                ItemStack actual = (ItemStack) convert.invoke(null, source);
                check.that(actual != source && actual.getType() == Material.BUCKET && actual.getAmount() == 1,
                        "Registered Foundry prepares a detached bucket with the exact original amount");
                check.that(Arrays.equals(before.serializeAsBytes(), source.serializeAsBytes()),
                        "Production preparation leaves every native source byte unchanged");
                check.that(Arrays.equals(candidate.serializeAsBytes(), actual.serializeAsBytes()),
                        "Production bucket retains exact Adventure components and all typed owner/Slimefun PDC");
                check.that(convert.invoke(null, actual) == null && convert.invoke(null, (Object) null) == null,
                        "Production preparation refuses non-lava and missing fuel without mutation");
                ItemStack oldMutationOracle = nativeCopy(before);
                oldMutationOracle.setType(Material.BUCKET);
                check.that(Arrays.equals(oldMutationOracle.serializeAsBytes(), actual.serializeAsBytes()),
                        "Detached production result is byte-identical to the historical native mutation oracle");
                check.item(actual, nativeCopy(actual),
                        "Production bucket metadata survives native serialization");
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException("Production Foundry bucket helper unavailable", ex);
            }
            return check;
        }).thenCompose(check -> foundryNativeIgnitionTransaction().thenApply(ignition -> {
            check.assertions.addAll(ignition.assertions);
            check.notes.addAll(ignition.notes);
            return check;
        }));
    }

    /**
     * Baseline the exact production Paxel in-place tool mutation against
     * Paper's detached withType candidate on both supported tool tiers.
     * The fixture never changes a real player's inventory.
     */
    private CompletableFuture<Check> paxelNativeItemMetadata() {
        return owner(() -> {
            Check check = new Check();
            try {
                Class<?> paxel = Class.forName(
                        "io.ncbpfluffybear.fluffymachines.items.tools.Paxel");
                Method mine = paxel.getDeclaredMethod(
                        "materialForBlock", Material.class, boolean.class, boolean.class);
                Method hit = paxel.getDeclaredMethod("materialForHit", Material.class);
                Method change = paxel.getDeclaredMethod(
                        "changeToolTypeInPlace", ItemStack.class, Material.class);
                mine.setAccessible(true);
                hit.setAccessible(true);
                change.setAccessible(true);

                for (Material original : new Material[] {
                        Material.DIAMOND_PICKAXE, Material.NETHERITE_PICKAXE
                }) {
                    for (boolean combat : new boolean[] {false, true}) {
                        String label = original + (combat ? " hit" : " mine");
                        ItemStack held = rich(original, 1, "paxel-" + label);
                        var meta = held.getItemMeta();
                        meta.displayName(Component.text("Paxel " + label, NamedTextColor.AQUA)
                                .decoration(TextDecoration.ITALIC, false));
                        meta.lore(List.of(Component.text("Preserve owner data", NamedTextColor.GRAY)
                                .decoration(TextDecoration.ITALIC, false)));
                        var ownerKey = new NamespacedKey(this, "paxel_owner");
                        var markerKey = new NamespacedKey(this, "marker");
                        var wideKey = new NamespacedKey(this, "wide");
                        meta.getPersistentDataContainer().set(
                                ownerKey, PersistentDataType.STRING, "player-owned");
                        if (meta instanceof org.bukkit.inventory.meta.Damageable damageable) {
                            damageable.setDamage(17);
                        }
                        held.setItemMeta(meta);
                        held.addUnsafeEnchantment(
                                org.bukkit.enchantments.Enchantment.EFFICIENCY, 2);
                        Slimefun.getItemDataService().setItemData(held, "PAXEL");
                        ItemStack before = nativeCopy(held);
                        Material target = combat
                                ? (Material) hit.invoke(null, original)
                                : (Material) mine.invoke(null, original, false, true);

                        // A modern replacement returns a detached object; it
                        // cannot silently be substituted for the existing alias.
                        ItemStack candidate = held.withType(target);
                        check.that(candidate != held, label + ": withType is detached");
                        check.item(before, held, label + ": candidate leaves original untouched");

                        ItemStack actual = nativeCopy(before);
                        ItemStack originalAlias = actual;
                        change.invoke(null, actual, target);
                        check.that(actual == originalAlias,
                                label + ": production mutation keeps original reference");
                        check.that(actual.getType() == target && actual.getAmount() == 1,
                                label + ": production mutation preserves quantity and tool selection");
                        var actualMeta = actual.getItemMeta();
                        var beforeMeta = before.getItemMeta();
                        check.that(java.util.Objects.equals(
                                    beforeMeta.displayName(), actualMeta.displayName())
                                && java.util.Objects.equals(beforeMeta.lore(), actualMeta.lore()),
                                label + ": production mutation retains Adventure name/lore");
                        check.that(actualMeta.getPersistentDataContainer()
                                    .get(ownerKey, PersistentDataType.STRING).equals("player-owned")
                                && ("paxel-" + label).equals(actualMeta.getPersistentDataContainer()
                                    .get(markerKey, PersistentDataType.STRING))
                                && Long.valueOf(9_007_199_254_741_111L).equals(
                                    actualMeta.getPersistentDataContainer()
                                            .get(wideKey, PersistentDataType.LONG)),
                                label + ": production mutation retains typed PDC");
                        check.that("PAXEL".equals(Slimefun.getItemDataService()
                                .getItemData(actualMeta).orElse(null)),
                                label + ": production mutation retains Slimefun ID");
                        check.that(actual.getEnchantments().equals(before.getEnchantments())
                                && actualMeta instanceof org.bukkit.inventory.meta.Damageable
                                && ((org.bukkit.inventory.meta.Damageable) actualMeta).getDamage() == 17,
                                label + ": production mutation retains enchants and damage");
                        check.item(actual, nativeCopy(actual),
                                label + ": production metadata survives native item serialization");
                        check.that(candidate.getType() == actual.getType()
                                && candidate.getAmount() == actual.getAmount(),
                                label + ": detached candidate preserves tool type and amount");
                        check.that(java.util.Objects.equals(candidate.getItemMeta().displayName(),
                                    actualMeta.displayName())
                                && java.util.Objects.equals(candidate.getItemMeta().lore(),
                                    actualMeta.lore())
                                && candidate.getItemMeta().getPersistentDataContainer()
                                    .equals(actualMeta.getPersistentDataContainer()),
                                label + ": detached candidate retains same Adventure and PDC");
                    }
                }
                check.note("Detached item parity and current in-place behavior only; "
                        + "not a PlayerInventory replacement or live item upgrade.");
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException("Production Paxel conversion unavailable", ex);
            }
            return check;
        }).thenCompose(check -> paxelRegisteredInteractions().thenApply(registered -> {
            check.assertions.addAll(registered.assertions);
            check.notes.addAll(registered.notes);
            return check;
        }));
    }


    /**
     * Execute registered Paxel event executors against a real native
     * CraftPlayer/PlayerInventory. Fixture-only reflection constructs detached
     * server players; all inventory reads/writes and player data persistence use
     * the actual public APIs. No connection, login or whole-event-bus claim.
     */
    private CompletableFuture<Check> paxelRegisteredInteractions() {
        return owner(() -> {
            Check check = new Check();
            try {
            SlimefunItem registered = SlimefunItem.getById("PAXEL");
            if (!(registered instanceof io.ncbpfluffybear.fluffymachines.items.tools.Paxel))
                throw new IllegalStateException("Registered production Paxel missing");
            List<Map<String, Object>> fixtures = new ArrayList<>();
            Location origin = new Location(world, 6144, 64, 6144);
            holdChunk(origin);
            holdChunk(origin.clone().add(0, 0, -3));
            org.bukkit.entity.ArmorStand victim = world.spawn(origin.clone().add(0, 0, -3),
                    org.bukkit.entity.ArmorStand.class, stand -> {
                        stand.setGravity(false);
                        stand.setInvulnerable(true);
                        stand.customName(Component.text("Paxel registered-handler fixture"));
                    });
            double victimHealth = victim.getHealth();
            List<String> modes = List.of("mine_shovel", "mine_axe", "mine_pickaxe", "combat",
                    "cancelled_mine", "cancelled_hit", "other_item_mine", "other_item_hit", "replaced_before_mine");
            int rowIndex = 0;
            for (String tier : List.of("DIAMOND", "NETHERITE")) for (int amount : new int[] {1, 3}) {
                for (String mode : modes) {
                    final String label = tier.toLowerCase(java.util.Locale.ROOT) + "-" + amount + "-" + mode;
                    final boolean hit = mode.equals("combat") || mode.endsWith("_hit");
                    final boolean cancelled = mode.startsWith("cancelled_");
                    final boolean foreign = mode.startsWith("other_item_");
                    final boolean replaced = mode.equals("replaced_before_mine");
                    final boolean changes = !cancelled && !foreign && !replaced;
                    final Material initial = Material.valueOf(tier + (mode.equals("mine_pickaxe") ? "_AXE"
                            : mode.equals("mine_axe") || hit ? "_SHOVEL" : "_PICKAXE"));
                    final Material target = Material.valueOf(tier + (mode.equals("mine_shovel") ? "_SHOVEL"
                            : mode.equals("mine_pickaxe") ? "_PICKAXE" : "_AXE"));
                    Location location = origin.clone().add((rowIndex % 4) * 4, 0, (rowIndex / 4) * 3);
                    rowIndex++;
                    holdChunk(location);
                    final int heldSlot = 5;
                    UUID playerId = UUID.nameUUIDFromBytes(("PaxelNative:" + label).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    String playerName = "PaxelNative" + rowIndex;
                    org.bukkit.entity.Player player = nativePaxelPlayer(playerId, playerName, heldSlot);
                    org.bukkit.inventory.PlayerInventory storage = player.getInventory();
                    check.that(storage.getSize() == 43 && storage.getClass().getName().equals("org.bukkit.craftbukkit.inventory.CraftInventoryPlayer")
                                    && storage.getHolder() == player && !player.isOnline(),
                            label + ": real detached native player has the complete 43-slot PlayerInventory");
                    ItemStack tool = rich(initial, amount, "paxel-registered-" + label);
                    var meta = tool.getItemMeta();
                    meta.displayName(Component.text("Historical-rich Paxel " + tier, NamedTextColor.AQUA)
                            .decoration(TextDecoration.ITALIC, false));
                    meta.lore(List.of(Component.text("Original owner presentation", NamedTextColor.GRAY),
                            Component.text("All three tool modes", NamedTextColor.DARK_GREEN)));
                    meta.setUnbreakable(true);
                    ((org.bukkit.inventory.meta.Damageable) meta).setDamage(17);
                    var model = meta.getCustomModelDataComponent();
                    model.setFloats(List.of(2201302F));
                    meta.setCustomModelDataComponent(model);
                    var pdc = meta.getPersistentDataContainer();
                    pdc.set(new NamespacedKey(this, "paxel_owner"), PersistentDataType.STRING, "player-owned");
                    pdc.set(new NamespacedKey(this, "paxel_bytes"), PersistentDataType.BYTE_ARRAY, new byte[] {0, 1, -1, 7});
                    pdc.set(new NamespacedKey(this, "paxel_ints"), PersistentDataType.INTEGER_ARRAY, new int[] {7, -4, Integer.MAX_VALUE});
                    var nested = pdc.getAdapterContext().newPersistentDataContainer();
                    nested.set(new NamespacedKey(this, "nested_owner"), PersistentDataType.STRING, "original-owner");
                    nested.set(new NamespacedKey(this, "nested_counter"), PersistentDataType.LONG, 9_007_199_254_741_111L);
                    pdc.set(new NamespacedKey(this, "paxel_nested"), PersistentDataType.TAG_CONTAINER, nested);
                    tool.setItemMeta(meta);
                    tool.addUnsafeEnchantment(org.bukkit.enchantments.Enchantment.EFFICIENCY, 2);
                    tool.addUnsafeEnchantment(org.bukkit.enchantments.Enchantment.UNBREAKING, 3);
                    Slimefun.getItemDataService().setItemData(tool, foreign ? "REINFORCED_PLATE" : "PAXEL");
                    storage.setItem(heldSlot, tool);
                    for (int slot : new int[] {0, 8, 17, 35, 36, 37, 38, 39, 40, 41, 42})
                        storage.setItem(slot, rich(Material.EMERALD, 7 + slot % 11, "paxel-other-" + label + "-" + slot));
                    ItemStack original = storage.getItem(heldSlot).clone();
                    List<String> before = encodeItems(storage.getContents());
                    ItemStack detached = original.withType(target);
                    check.that(Arrays.equals(original.serializeAsBytes(), storage.getItem(heldSlot).serializeAsBytes()),
                            label + ": detached withType leaves the original physical held stack byte-exact");
                    check.that(storage.getItemInMainHand().getAmount() == amount && storage.getHeldItemSlot() == heldSlot,
                            label + ": exact source quantity and nonzero selected slot are present before production runs");
                    Block mining = location.clone().add(2, 0, 0).getBlock();
                    mining.setType(mode.equals("mine_shovel") ? Material.DIRT : mode.equals("mine_pickaxe") ? Material.STONE : Material.OAK_LOG, false);
                    ItemStack eventHand = storage.getItem(heldSlot);
                    org.bukkit.event.Event event = hit
                            ? org.bukkit.event.entity.EntityDamageByEntityEvent.class.getConstructor(
                                org.bukkit.entity.Entity.class, org.bukkit.entity.Entity.class,
                                org.bukkit.event.entity.EntityDamageEvent.DamageCause.class,
                                org.bukkit.damage.DamageSource.class, double.class).newInstance(player, victim,
                                org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_ATTACK,
                                org.bukkit.damage.DamageSource.builder(org.bukkit.damage.DamageType.PLAYER_ATTACK).build(), 4.0)
                            : new org.bukkit.event.block.BlockDamageEvent(player, mining, BlockFace.UP, eventHand, false);
                    ((org.bukkit.event.Cancellable) event).setCancelled(cancelled);
                    List<org.bukkit.plugin.RegisteredListener> production = Arrays.stream(event.getHandlers().getRegisteredListeners())
                            .filter(listener -> listener.getListener() == registered).toList();
                    check.that(production.size() == 1 && production.getFirst().isIgnoringCancelled()
                                    && production.getFirst().getPlugin().isEnabled(),
                            label + ": exactly one enabled production event registration retains ignoreCancelled");
                    if (production.size() != 1) throw new IllegalStateException("Actual Paxel event registration missing or duplicated");
                    List<String> expected = new ArrayList<>(before);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("group", tier.toLowerCase(java.util.Locale.ROOT) + "-" + amount);
                    row.put("mode", mode); row.put("label", label);
                    row.put("x", location.getBlockX()); row.put("y", location.getBlockY()); row.put("z", location.getBlockZ());
                    row.put("held_slot", heldSlot); row.put("original", before.get(heldSlot));
                    row.put("detached_candidate", Base64.getEncoder().encodeToString(detached.serializeAsBytes()));
                    row.put("before", before); row.put("registered_priority", production.getFirst().getPriority().name());
                    row.put("registered_plugin", production.getFirst().getPlugin().getName());
                    org.bukkit.event.Listener earlier = new org.bukkit.event.Listener() {};
                    try {
                        if (replaced) {
                            // A previous listener may replace the hand before Paxel runs.
                            // This models that supported event ordering, not a fabricated
                            // callback inside the synchronous conversion itself.
                            org.bukkit.plugin.EventExecutor replace = (ignored, dispatched) -> {
                                storage.setItem(16, storage.getItem(heldSlot));
                                storage.setItem(heldSlot, rich(Material.GOLD_INGOT, 7, "foreign-before-paxel-" + label));
                            };
                            getServer().getPluginManager().registerEvent(org.bukkit.event.block.BlockDamageEvent.class,
                                    earlier, org.bukkit.event.EventPriority.LOWEST, replace, this, false);
                            List<org.bukkit.plugin.RegisteredListener> ordered = Arrays.stream(event.getHandlers().getRegisteredListeners())
                                    .filter(listener -> listener.getListener() == earlier || listener.getListener() == registered).toList();
                            check.that(ordered.size() == 2 && ordered.getFirst().getListener() == earlier,
                                    label + ": registered earlier replacement precedes production Paxel handler");
                            for (org.bukkit.plugin.RegisteredListener listener : ordered) {
                                listener.callEvent(event);
                                if (listener.getListener() == earlier) expected = encodeItems(storage.getContents());
                            }
                            check.that(Arrays.equals(original.serializeAsBytes(), eventHand.serializeAsBytes())
                                            && Arrays.equals(original.serializeAsBytes(), storage.getItem(16).serializeAsBytes()),
                                    label + ": stale event item and explicitly moved original stay byte-exact");
                        } else {
                            production.getFirst().callEvent(event);
                            if (changes) expected.set(heldSlot, Base64.getEncoder().encodeToString(detached.serializeAsBytes()));
                        }
                    } finally {
                        org.bukkit.event.HandlerList.unregisterAll(earlier);
                    }
                    ItemStack actual = storage.getItem(heldSlot);
                    List<String> after = encodeItems(storage.getContents());
                    check.that(expected.equals(after), label + ": complete physical native inventory equals exact expected after-image");
                    check.that(((org.bukkit.event.Cancellable) event).isCancelled() == cancelled,
                            label + ": production retains original event cancellation state");
                    check.that(hit ? ((org.bukkit.event.entity.EntityDamageByEntityEvent) event).getDamage() == 4.0
                                    : !((org.bukkit.event.block.BlockDamageEvent) event).getInstaBreak(),
                            label + ": event damage or block break flag is unchanged");
                    if (changes) {
                        check.that(actual.getType() == target && actual.getAmount() == amount,
                                label + ": correct mode reaches the selected physical slot with exact quantity");
                        check.item(detached, actual, label + ": native held result matches full detached withType metadata and components");
                        check.that(Arrays.equals(detached.serializeAsBytes(), actual.serializeAsBytes()),
                                label + ": detached and production output are byte-exact native item encodings");
                        check.that(actual.getEnchantments().equals(original.getEnchantments())
                                        && ((org.bukkit.inventory.meta.Damageable) actual.getItemMeta()).getDamage() == 17
                                        && actual.getItemMeta().isUnbreakable()
                                        && original.getItemMeta().getPersistentDataContainer().equals(actual.getItemMeta().getPersistentDataContainer())
                                        && "PAXEL".equals(Slimefun.getItemDataService().getItemData(actual).orElse(null)),
                                label + ": enchantments, durability, full typed PDC and exact Slimefun identity survive");
                    }
                    row.put("expected", expected); row.put("after", after); row.put("actual", after.get(heldSlot));
                    row.put("physical_type", actual.getType().name()); row.put("physical_amount", actual.getAmount());
                    row.put("inventory_class", storage.getClass().getName()); row.put("native_slots", storage.getSize());
                    row.put("event_class", event.getClass().getName());
                    row.put("player_id", playerId.toString()); row.put("player_name", playerName);
                    player.saveData();
                    Path playerFile = nativePaxelPlayerFile(playerId);
                    check.that(Files.isRegularFile(playerFile), label + ": native public saveData writes the actual player data file");
                    row.put("player_file", playerFile.toString());
                    row.put("player_file_sha256", nativePaxelFileHash(playerFile));
                    fixtures.add(row);
                }
            }
            check.that(victim.isValid() && victim.getHealth() == victimHealth,
                    "Registered conversion handler has no unintended target health mutation");
            victim.remove();
            check.that(fixtures.size() == 36, "All two-tier, two-quantity native transition/control groups are recorded");
            writeJson(getDataFolder().toPath().resolve("paxel-registered-restart-fixtures.json"), fixtures);
            check.note("Actual registered BlockDamageEvent and EntityDamageByEntityEvent executors with real CraftPlayer/43-slot PlayerInventory and native saveData. Server players are detached fixture actors, never connected or added to the online list; no login, complete event-bus, client visual or Folia claim.");
            } catch (ReflectiveOperationException | org.bukkit.event.EventException failure) {
                throw new IllegalStateException("Registered production Paxel event execution failed", failure);
            }
            return check;
        });
    }

    /** Fixture-only construction; production source and player-data format are untouched. */
    private org.bukkit.entity.Player nativePaxelPlayer(UUID id, String name, int selected)
            throws ReflectiveOperationException {
        Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
        Object level = world.getClass().getMethod("getHandle").invoke(world);
        Class<?> profileClass = Class.forName("com.mojang.authlib.GameProfile");
        Object profile = profileClass.getConstructor(UUID.class, String.class).newInstance(id, name);
        Class<?> information = Class.forName("net.minecraft.server.level.ClientInformation");
        Object defaults = information.getMethod("createDefault").invoke(null);
        Object handle = Class.forName("net.minecraft.server.level.ServerPlayer").getConstructor(
                Class.forName("net.minecraft.server.MinecraftServer"), Class.forName("net.minecraft.server.level.ServerLevel"),
                profileClass, information).newInstance(server, level, profile, defaults);
        org.bukkit.entity.Player player = (org.bukkit.entity.Player) handle.getClass().getMethod("getBukkitEntity").invoke(handle);
        Object nativeInventory = handle.getClass().getMethod("getInventory").invoke(handle);
        // The public selected-slot setter sends a packet; this actor deliberately
        // has no connection. Only fixture selection uses the native setter.
        nativeInventory.getClass().getMethod("setSelectedSlot", int.class).invoke(nativeInventory, selected);
        return player;
    }

    private Path nativePaxelPlayerFile(UUID id) throws ReflectiveOperationException {
        Object players = Bukkit.getServer().getClass().getMethod("getHandle").invoke(Bukkit.getServer());
        Object storage = players.getClass().getField("playerIo").get(players);
        java.io.File directory = (java.io.File) storage.getClass().getMethod("getPlayerDir").invoke(storage);
        return directory.toPath().resolve(id + ".dat");
    }

    private static String nativePaxelFileHash(Path path) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Cannot retain exact native player-data file hash", failure);
        }
    }

    private CompletableFuture<Void> readPaxelRegisteredInteractions() {
        final List<Map<String, Object>> fixtures;
        try {
            Type type = new TypeToken<List<Map<String, Object>>>() {}.getType();
            fixtures = JSON.fromJson(Files.readString(getDataFolder().toPath()
                    .resolve("paxel-registered-restart-fixtures.json")), type);
        } catch (Exception failure) {
            return CompletableFuture.failedFuture(new IllegalStateException("Missing Paxel native interaction receipts", failure));
        }
        if (fixtures == null || fixtures.size() != 36)
            return CompletableFuture.failedFuture(new IllegalStateException("Expected every Paxel native interaction group"));
        return owner(() -> {
            List<Map<String, Object>> reloaded = new ArrayList<>();
            try {
                for (String tier : List.of("diamond", "netherite")) for (int amount : new int[] {1, 3}) {
                    String group = tier + "-" + amount;
                    Check check = new Check();
                    List<Map<String, Object>> rows = fixtures.stream().filter(row -> group.equals(row.get("group"))).toList();
                    check.that(rows.size() == 9, group + ": all three mining modes, combat, cancellation, foreign and earlier-replacement controls are present");
                    for (Map<String, Object> row : rows) {
                        UUID id = UUID.fromString((String) row.get("player_id"));
                        Path path = nativePaxelPlayerFile(id);
                        check.that(Files.isRegularFile(path) && nativePaxelFileHash(path).equals(row.get("player_file_sha256")),
                                row.get("label") + ": exact saved native player-data file survives separate-JVM restart");
                        org.bukkit.entity.Player player = nativePaxelPlayer(id, (String) row.get("player_name"), 0);
                        var inventory = player.getInventory();
                        check.that(inventory.isEmpty() && inventory.getHeldItemSlot() == 0 && !player.isOnline(),
                                row.get("label") + ": fresh detached native player starts empty before the real loadData call");
                        player.loadData();
                        List<String> reopened = encodeItems(inventory.getContents());
                        int slot = ((Number) row.get("held_slot")).intValue();
                        check.that(inventory.getSize() == 43 && inventory.getHeldItemSlot() == slot,
                                row.get("label") + ": complete native PlayerInventory and selected slot are restored");
                        check.items(decodeItems(row.get("expected")), inventory.getContents(),
                                row.get("label") + ": every native storage/equipment item survives public player-data save/load");
                        ItemStack held = inventory.getItemInMainHand();
                        check.that(held != null && held.getType().name().equals(row.get("physical_type"))
                                        && held.getAmount() == ((Number) row.get("physical_amount")).intValue(),
                                row.get("label") + ": actual selected player-slot type and quantity survive native persistence");
                        Map<String, Object> receipt = new LinkedHashMap<>();
                        receipt.put("label", row.get("label")); receipt.put("group", group);
                        receipt.put("before", row.get("after")); receipt.put("after", reopened);
                        receipt.put("native_slots", inventory.getSize()); receipt.put("inventory_class", inventory.getClass().getName());
                        receipt.put("player_id", id.toString()); receipt.put("online", player.isOnline());
                        reloaded.add(receipt);
                    }
                    check.note("Actual native PlayerDataStorage files and real CraftPlayer/PlayerInventory are reopened in a separate JVM. Actors are detached fixture players, never connected; strict full typed-NBT receipt validation runs independently in Python.");
                    results.add(check.result("restart-paxel-native-" + group));
                }
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Native player inventory persistence fixture unavailable", failure);
            }
            writeJson(getDataFolder().toPath().resolve("paxel-registered-native-reload.json"), reloaded);
            return (Void) null;
        });
    }

    /** Run the actual production CargoNetworkTask with real wall-head nodes and a chest source. */
    private void runNativeCargoNetwork(CargoNet network, Location input, Location output, boolean withOutput) {
        try {
            Class<?> task = Class.forName("io.github.thebusybiscuit.slimefun4.core.networks.cargo.CargoNetworkTask");
            var constructor = task.getDeclaredConstructor(CargoNet.class, Map.class, Map.class);
            constructor.setAccessible(true);
            Map<Integer, List<Location>> destinations = withOutput ? Map.of(0, List.of(output)) : Map.of();
            Runnable work = (Runnable) constructor.newInstance(network, Map.of(input, 0), destinations);
            work.run();
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Native production Cargo network task could not execute", failure);
        }
    }

    private Block nativeCargoNode(Location location, String id, BlockFace facing) {
        SlimefunItem node = SlimefunItem.getById(id);
        if (node == null) throw new IllegalStateException("Missing registered node " + id);
        Block block = location.getBlock();
        block.setType(Material.PLAYER_WALL_HEAD, false);
        Directional data = (Directional) block.getBlockData();
        data.setFacing(facing);
        block.setBlockData(data, false);
        SlimefunBlockData sfData = blocks.createBlock(location, node.getId());
        if (!sfData.isDataLoaded() || sfData.getBlockMenu() == null)
            throw new IllegalStateException("Cargo node is not initialized " + id);
        StorageCacheUtils.setData(location, "frequency", "0");
        return block;
    }

    /** Prove one input node does not deliver into a barrel; a network output node does. */
    private CompletableFuture<Check> barrelActualCargoNetwork() {
        return owner(() -> {
            Check check = new Check();
            fixtureNumber++;
            Location base = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
            Chunk chunk = holdChunk(base);
            blocks.getChunkData(chunk);
            SlimefunItem barrelItem = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem materialItem = SlimefunItem.getById("REINFORCED_PLATE");
            SlimefunItem managerItem = SlimefunItem.getById("CARGO_MANAGER");
            if (!(barrelItem instanceof Barrel barrel) || materialItem == null || managerItem == null)
                throw new IllegalStateException("Native Cargo network registration is incomplete");
            Block destination = base.getBlock();
            destination.setType(barrelItem.getItem().getType(), false);
            SlimefunBlockData barrelData = blocks.createBlock(base, barrelItem.getId());
            BlockMenu menu = barrelData.getBlockMenu();
            if (menu == null || !barrelData.isDataLoaded())
                throw new IllegalStateException("Native Cargo destination barrel menu missing");
            barrel.setStored(destination, 0);

            Location chestLocation = base.clone().add(2, 0, 0);
            Block source = chestLocation.getBlock();
            source.setType(Material.CHEST, false);
            org.bukkit.block.Chest chest = (org.bukkit.block.Chest) source.getState(false);
            var inventory = chest.getBlockInventory();
            ItemStack cargo = new ItemStack(materialItem.getItem().getType(), 64);
            cargo.setItemMeta(materialItem.getItem().getItemMeta());
            inventory.setItem(0, cargo.clone());

            Location inputLocation = base.clone().add(1, 0, 0);
            nativeCargoNode(inputLocation, "CARGO_NODE_INPUT", BlockFace.WEST);
            Location outputLocation = base.clone().add(0, 0, 1);
            nativeCargoNode(outputLocation, "CARGO_NODE_OUTPUT", BlockFace.SOUTH);
            Location managerLocation = base.clone().add(1, 0, 1);
            Block regulator = managerLocation.getBlock();
            regulator.setType(managerItem.getItem().getType(), false);
            blocks.createBlock(managerLocation, managerItem.getId());
            CargoNet cargoNet = CargoNet.getNetworkFromLocationOrCreate(managerLocation);

            runNativeCargoNetwork(cargoNet, inputLocation, outputLocation, false);
            check.that(inventory.getItem(0) != null && inventory.getItem(0).getAmount() == 64,
                    "a Cargo INPUT node without any output destination returns items to its source");
            check.that(barrel.visibleContents(destination).safe()
                    && barrel.visibleContents(destination).amount() == 0L,
                    "source-only Cargo node cannot magically deposit into the barrel");

            runNativeCargoNetwork(cargoNet, inputLocation, outputLocation, true);
            check.that(inventory.getItem(0) == null,
                    "production CargoNetworkTask withdraws 64 items from source chest");
            check.that(menu.getItemInSlot(19) != null && menu.getItemInSlot(19).getAmount() == 64,
                    "registered Cargo OUTPUT node physically deposits into barrel input slot");
            barrelItem.getBlockTicker().tick(destination, barrelItem, barrelData);
            check.that(barrel.visibleContents(destination).safe()
                    && barrel.visibleContents(destination).amount() == 64L,
                    "barrel stores all 64 routed Slimefun items without loss or duplication");

            ItemStack another = cargo.clone();
            another.setAmount(31);
            inventory.setItem(0, another);
            runNativeCargoNetwork(cargoNet, inputLocation, outputLocation, true);
            barrelItem.getBlockTicker().tick(destination, barrelItem, barrelData);
            check.that(inventory.getItem(0) == null && barrel.visibleContents(destination).safe()
                    && barrel.visibleContents(destination).amount() == 95L,
                    "second real Cargo network route preserves all 95 cumulative items");
            check.that("REINFORCED_PLATE".equals(Slimefun.getItemDataService()
                    .getItemData(menu.getItemInSlot(24)).orElse(null)),
                    "routed Slimefun item identity survives actual network handling");
            ItemStack status = menu.getItemInSlot(22);
            check.that(status != null && status.getType() == Material.LIME_STAINED_GLASS_PANE
                    && status.hasItemMeta()
                    && PlainTextComponentSerializer.plainText()
                            .serialize(status.getItemMeta().displayName()).contains("95 /"),
                    "barrel GUI accurately reports 95 compatible Cargo items without a false mismatch");
            check.that(barrel.getStored(destination) == 0
                            && menu.getItemInSlot(24) != null && menu.getItemInSlot(24).getAmount() == 64
                            && menu.getItemInSlot(25) != null && menu.getItemInSlot(25).getAmount() == 31,
                    "real Cargo delivery leaves 95 buffered items and a legitimate zero saved reserve");
            check.that(menu.getItemInSlot(19) == null && menu.getItemInSlot(20) == null,
                    "production barrel ticker absorbs both incoming Cargo deliveries");
            byte[] firstCargoBytes = menu.getItemInSlot(24).serializeAsBytes();
            byte[] secondCargoBytes = menu.getItemInSlot(25).serializeAsBytes();
            FluffyDoctorReport readOnlyDoctor = FluffyDoctor.run(false);
            check.that(readOnlyDoctor.getDetails().stream().anyMatch(detail ->
                    detail.startsWith("Output-only Fluffy Barrels:")),
                    "Read-only Fluffy Doctor distinguishes zero saved reserve from buffered Cargo stock");
            check.that(barrel.getStored(destination) == 0
                    && Arrays.equals(firstCargoBytes, menu.getItemInSlot(24).serializeAsBytes())
                    && Arrays.equals(secondCargoBytes, menu.getItemInSlot(25).serializeAsBytes()),
                    "Doctor output-only receipt never changes actual saved quantity or output bytes");
            writeJson(getDataFolder().toPath().resolve("barrel-real-cargo-restart-fixture.json"),
                    Map.of("x", base.getBlockX(), "y", base.getBlockY(), "z", base.getBlockZ(),
                            "id", barrelItem.getId(), "item", materialItem.getId(), "total", 95));
            return check;
        });
    }

    /** Create a real Slimefun barrel persisted across a full Paper process restart. */
    private CompletableFuture<Check> barrelRestartWrite() {
        return owner(() -> {
            Check check = new Check();
            fixtureNumber++;
            Location loc = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
            Chunk chunk = holdChunk(loc);
            blocks.getChunkData(chunk);
            SlimefunItem sfBarrel = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem sfMaterial = SlimefunItem.getById("REINFORCED_PLATE");
            if (!(sfBarrel instanceof Barrel barrel) || sfMaterial == null)
                throw new IllegalStateException("Native restart barrel or Slimefun input is missing");
            Block block = loc.getBlock();
            block.setType(sfBarrel.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(loc, sfBarrel.getId());
            BlockMenu menu = data.getBlockMenu();
            if (menu == null || !data.isDataLoaded())
                throw new IllegalStateException("Native restart barrel menu is unavailable");
            barrel.setStored(block, 0);
            ItemStack cargo = sfMaterial.getItem().clone();
            cargo.setAmount(17);
            int[] inputs = menu.getPreset().getSlotsAccessedByItemTransport(menu, ItemTransportFlow.INSERT, cargo);
            check.that(menu.pushItem(cargo.clone(), inputs) == null, "first 17 Slimefun cargo items inserted");
            sfBarrel.getBlockTicker().tick(block, sfBarrel, data);
            cargo.setAmount(120);
            check.that(menu.pushItem(cargo, inputs) == null, "second 120 Slimefun cargo items inserted");
            sfBarrel.getBlockTicker().tick(block, sfBarrel, data);
            check.that(barrel.getStored(block) == 9, "saved reserve is 9 before restart");
            check.that(barrel.visibleContents(block).safe() && barrel.visibleContents(block).amount() == 137L,
                    "137 total Slimefun items are intact before restart");
            check.that(menu.getItemInSlot(24) != null && menu.getItemInSlot(24).getAmount() == 64
                    && menu.getItemInSlot(25) != null && menu.getItemInSlot(25).getAmount() == 64,
                    "both native output slots are full before restart");
            writeJson(getDataFolder().toPath().resolve("barrel-restart-fixture.json"),
                    Map.of("x", loc.getBlockX(), "y", loc.getBlockY(), "z", loc.getBlockZ(),
                            "id", sfBarrel.getId(), "item", sfMaterial.getId(), "stored", 9, "total", 137));
            return check;
        });
    }

    /** Invoke the actual CargoNetworkTask -> CargoUtils.insert path on a real registered output node. */
    private ItemStack insertViaCoreCargo(CargoNet network, Block outputNode, Block target, ItemStack stack) {
        try {
            Class<?> util = Class.forName("io.github.thebusybiscuit.slimefun4.core.networks.cargo.CargoUtils");
            Class<?> networkBase = Class.forName("io.github.thebusybiscuit.slimefun4.core.networks.cargo.AbstractItemNetwork");
            Method insert = util.getDeclaredMethod("insert", networkBase, Map.class, Block.class, Block.class,
                    boolean.class, ItemStack.class, ItemStackWrapper.class);
            insert.setAccessible(true);
            return (ItemStack) insert.invoke(null, network, new java.util.HashMap<Location, org.bukkit.inventory.Inventory>(),
                    outputNode, target, false, stack, ItemStackWrapper.wrap(stack));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Production CargoUtils.insert could not run in native fixture", failure);
        }
    }

    private CompletableFuture<Check> barrelSlimefunCargoMetadata() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem barrelItem = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            if (!(barrelItem instanceof Barrel barrel)) {
                throw new IllegalStateException("Registered Fluffy Barrel missing");
            }
            for (String id : List.of("REINFORCED_PLATE", "STEEL_INGOT")) {
                SlimefunItem payloadItem = SlimefunItem.getById(id);
                if (payloadItem == null) throw new IllegalStateException("Native Slimefun item missing: " + id);
                fixtureNumber++;
                Location location = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
                Chunk chunk = holdChunk(location);
                blocks.getChunkData(chunk);
                Block block = location.getBlock();
                block.setType(barrelItem.getItem().getType(), false);
                SlimefunBlockData data = blocks.createBlock(location, barrelItem.getId());
                BlockMenu menu = data.getBlockMenu();
                if (menu == null || !data.isDataLoaded()) {
                    throw new IllegalStateException("Native Cargo barrel menu is unavailable: " + id);
                }
                barrel.setStored(block, 0);

                // This is the physical Cargo OUTPUT node: it inserts into the attached barrel.
                // Cargo INPUT nodes in Slimefun terminology withdraw from source inventories.
                SlimefunItem outputItem = SlimefunItem.getById("CARGO_NODE_OUTPUT");
                if (outputItem == null) throw new IllegalStateException("Cargo output node not registered");
                Location outputLocation = location.clone().add(0, 0, 1);
                Block outputNode = outputLocation.getBlock();
                outputNode.setType(Material.PLAYER_WALL_HEAD, false);
                Directional skullFacing = (Directional) outputNode.getBlockData();
                skullFacing.setFacing(BlockFace.SOUTH);
                outputNode.setBlockData(skullFacing, false);
                SlimefunBlockData outputData = blocks.createBlock(outputLocation, outputItem.getId());
                if (outputData.getBlockMenu() == null || !outputData.isDataLoaded())
                    throw new IllegalStateException("Native Cargo output node menu not loaded");
                CargoNet cargoNet = CargoNet.getNetworkFromLocationOrCreate(outputLocation.clone().add(0, 0, 2));

                ItemStack original = payloadItem.getItem().clone();
                original.setAmount(15);
                var meta = original.getItemMeta();
                meta.displayName(Component.text("Cargo regression " + id));
                meta.lore(List.of(Component.text("Original: " + id),
                        Component.text("Stored component version", NamedTextColor.GRAY)));
                original.setItemMeta(meta);
                Slimefun.getItemDataService().setItemData(original, id);
                ItemStack reencoded = original.clone();
                reencoded.setAmount(21);
                var reencodedMeta = reencoded.getItemMeta();
                reencodedMeta.displayName(Component.text("").append(Component.text("Cargo regression " + id)));
                reencodedMeta.lore(List.of(
                        Component.text("").append(Component.text("Original: " + id)),
                        Component.text("").append(Component.text("Stored component version", NamedTextColor.GRAY))));
                reencoded.setItemMeta(reencodedMeta);
                check.that(!original.getItemMeta().equals(reencoded.getItemMeta()),
                        id + " genuinely has differently structured Adventure names and lore");

                int[] slots = menu.getPreset().getSlotsAccessedByItemTransport(
                        menu, ItemTransportFlow.INSERT, original);
                check.that(Arrays.equals(slots, new int[] {19, 20}), id + " cargo slots are input-only");
                check.that(insertViaCoreCargo(cargoNet, outputNode, block, original.clone()) == null, id + " initial item admitted by Cargo API");
                barrelItem.getBlockTicker().tick(block, barrelItem, data);
                check.that(barrel.visibleContents(block).safe()
                        && barrel.visibleContents(block).amount() == 15L, id + " first cargo delivery counted");
                check.that(insertViaCoreCargo(cargoNet, outputNode, block, reencoded.clone()) == null,
                        id + " cosmetically reencoded item admitted by Cargo API");
                barrelItem.getBlockTicker().tick(block, barrelItem, data);
                check.that(barrel.visibleContents(block).safe()
                        && barrel.visibleContents(block).amount() == 36L,
                        id + " equivalent legacy lore formatting merges without losing stock");
                check.that(barrel.getStored(block) >= 0,
                        id + " persisted reserve remains nonnegative after formatting merge");

                ItemStack differentLore = reencoded.clone();
                differentLore.setAmount(3);
                var differentLoreMeta = differentLore.getItemMeta();
                differentLoreMeta.lore(List.of(Component.text("A meaningful metadata difference")));
                differentLore.setItemMeta(differentLoreMeta);
                insertViaCoreCargo(cargoNet, outputNode, block, differentLore);
                barrelItem.getBlockTicker().tick(block, barrelItem, data);
                check.that(barrel.visibleContents(block).safe()
                        && barrel.visibleContents(block).amount() == 36L,
                        id + " different lore is never folded into saved storage");
                check.that(menu.getItemInSlot(19) != null && menu.getItemInSlot(19).getAmount() == 3,
                        id + " rejected lore item remains physically in Cargo input slot");
                menu.replaceExistingItem(19, null);

                // Use a plain Bukkit ItemStack, not SlimefunItemStack.clone(): the latter
                // may reapply the registered subclass ID while the core stages a Cargo item.
                ItemStack differentIdentity = new ItemStack(reencoded.getType(), 5);
                differentIdentity.setItemMeta(reencoded.getItemMeta());
                Slimefun.getItemDataService().setItemData(differentIdentity, id + "_SPOOF");
                check.that((id + "_SPOOF").equals(
                        Slimefun.getItemDataService().getItemData(differentIdentity).orElse(null)),
                        id + " spoof fixture has an actually distinct PDC ID");
                ItemStack offeredRemainder = insertViaCoreCargo(cargoNet, outputNode, block, differentIdentity);
                ItemStack staged = menu.getItemInSlot(19);
                check.that((id + "_SPOOF").equals(
                        Slimefun.getItemDataService().getItemData(staged).orElse(null)),
                        id + " physically staged Cargo item retains its distinct PDC identity");
                check.note(id + " before tick: source-ID="
                        + Slimefun.getItemDataService().getItemData(differentIdentity).orElse("<missing>")
                        + " staged-ID=" + Slimefun.getItemDataService().getItemData(staged).orElse("<missing>")
                        + " staged=" + (staged == null ? 0 : staged.getAmount())
                        + " offer-remainder=" + (offeredRemainder == null ? 0 : offeredRemainder.getAmount())
                        + " stored=" + barrel.getStored(block) + " visible=" + barrel.visibleContents(block).amount());
                barrelItem.getBlockTicker().tick(block, barrelItem, data);
                ItemStack after = menu.getItemInSlot(19);
                check.note(id + " after tick: staged-ID="
                        + Slimefun.getItemDataService().getItemData(after).orElse("<missing>")
                        + " staged=" + (after == null ? 0 : after.getAmount())
                        + " stored=" + barrel.getStored(block)
                        + " visibleSafe=" + barrel.visibleContents(block).safe()
                        + " visible=" + barrel.visibleContents(block).amount());
                check.that(barrel.visibleContents(block).safe()
                        && barrel.visibleContents(block).amount() == 36L,
                        id + " different Slimefun ID is never merged into saved storage");
                check.that(menu.getItemInSlot(19) != null && menu.getItemInSlot(19).getAmount() == 5,
                        id + " rejected Slimefun ID remains physically in Cargo input slot");
            }
            return check;
        });
    }


    /**
     * Preserve two same-ID Slimefun stacks when the older item has genuinely
     * different Adventure bold formatting. Unlike a harmless empty wrapper,
     * the changed decoration is not permission to rewrite historical items.
     * This covers the real barrel ticker and physical Cargo-facing slots.
     */
    /**
     * Native Paper BlockMenu diagnostic regression. Two different registered
     * items occupy the physical outputs, while saved reserve remains zero and
     * display is empty. Refresh only the status; never infer a new item, move
     * physical output, or rewrite the saved reserve.
     */
    private CompletableFuture<Check> barrelNativeUnsafeStateReason() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem barrelItem = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem firstItem = SlimefunItem.getById("REINFORCED_PLATE");
            SlimefunItem secondItem = SlimefunItem.getById("CARBON");
            if (!(barrelItem instanceof Barrel barrel) || firstItem == null || secondItem == null) {
                throw new IllegalStateException("Missing registered native barrel diagnostic fixtures");
            }
            fixtureNumber++;
            Location location = new Location(world, 2048 + fixtureNumber * 128, 64, 1816);
            holdChunk(location);
            blocks.getChunkData(location.getChunk());
            Block block = location.getBlock();
            block.setType(barrelItem.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(location, barrelItem.getId());
            BlockMenu menu = data.getBlockMenu();
            if (menu == null || !data.isDataLoaded()) {
                throw new IllegalStateException("Native barrel has no loaded BlockMenu");
            }
            barrel.setStored(block, 0);
            // In the disposable data controller, createBlock does not open the
            // menu or call the preset's newInstance. A real opened barrel always
            // has a display placeholder; without it updateMenu intentionally
            // returns before writing any status pane.
            menu.replaceExistingItem(31, new ItemStack(Material.BARRIER));
            ItemStack first = firstItem.getItem().clone();
            ItemStack second = secondItem.getItem().clone();
            first.setAmount(37);
            second.setAmount(12);
            check.that(!first.isSimilar(second), "Two registered real Paper items have distinct identities");
            menu.replaceExistingItem(24, first.clone());
            menu.replaceExistingItem(25, second.clone());
            check.that(!barrel.visibleContents(block).safe()
                    && barrel.visibleContents(block).rejection()
                        == io.ncbpfluffybear.fluffymachines.items.BarrelContents.Rejection.OUTPUT_IDENTITY_MISMATCH,
                    "Native physical output mismatch has the exact read-only rejection classification");
            ItemStack beforeFirst = nativeCopy(menu.getItemInSlot(24));
            ItemStack beforeSecond = nativeCopy(menu.getItemInSlot(25));
            barrel.updateMenu(block, menu, false, barrel.getCapacity(block));
            ItemStack status = menu.getItemInSlot(22);
            List<Component> lore = status == null || !status.hasItemMeta()
                    ? null : status.getItemMeta().lore();
            check.that(status != null && status.getType() == Material.RED_STAINED_GLASS_PANE
                    && lore != null && lore.stream().anyMatch(line ->
                        PlainTextComponentSerializer.plainText().serialize(line)
                                .contains("Output item identity/metadata mismatch")),
                    "Actual red status pane explains why two unsafe real output stacks cannot merge");
            barrelItem.getBlockTicker().tick(block, barrelItem, data);
            check.that(barrel.getStored(block) == 0
                    && beforeFirst.equals(menu.getItemInSlot(24))
                    && beforeSecond.equals(menu.getItemInSlot(25)),
                    "Reading/rejecting the unsafe state never creates a saved reserve or touches output items");
            check.note("Real Paper registered BlockMenu and error status; synthetic mismatched "
                    + "registered items only. Does not establish identity of historical AlbionMC stock.");
            return check;
        });
    }

    /**
     * Native fail-closed Doctor regression: a cosmetic empty display cannot
     * prove an unreadable historical reserve is empty. Invoke the actual
     * production Doctor repair on a real loaded Paper barrel and preserve its
     * typed PDC-bearing physical output before an independent JVM restart.
     */
    private CompletableFuture<Check> barrelDoctorInvalidCountPreserved() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem sfBarrel = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem sfMaterial = SlimefunItem.getById("REINFORCED_PLATE");
            if (!(sfBarrel instanceof Barrel barrel) || sfMaterial == null)
                throw new IllegalStateException("Native Doctor barrel fixtures are missing");
            fixtureNumber++;
            Location location = new Location(world, 2048 + fixtureNumber * 128, 64, 1424);
            holdChunk(location);
            blocks.getChunkData(location.getChunk());
            Block block = location.getBlock();
            block.setType(sfBarrel.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(location, sfBarrel.getId());
            BlockMenu menu = data.getBlockMenu();
            if (menu == null || !data.isDataLoaded())
                throw new IllegalStateException("Native Doctor barrel has no loaded menu");

            ItemStack physical = sfMaterial.getItem().clone();
            physical.setAmount(19);
            var meta = physical.getItemMeta();
            var ownerKey = new NamespacedKey(this, "doctor_historical_owner");
            meta.getPersistentDataContainer().set(
                    ownerKey, PersistentDataType.STRING, "original-typed-owner");
            physical.setItemMeta(meta);
            menu.replaceExistingItem(31, new ItemStack(Material.BARRIER));
            menu.replaceExistingItem(24, physical.clone());
            final String invalidSavedCount = "invalid-unverified-history";
            data.setData("stored", invalidSavedCount);
            ItemStack physicalBefore = nativeCopy(menu.getItemInSlot(24));

            FluffyDoctorReport report = FluffyDoctor.run(true);
            check.that(report.getScannedEntries() > 0 && report.getIssuesFound() > 0,
                    "Actual Fluffy Doctor repair detects the unverified native saved counter");
            check.that(invalidSavedCount.equals(data.getData("stored"))
                            && barrel.getStored(block) < 0,
                    "Explicit Doctor repair does not convert unknown historical reserve to zero");
            check.item(physicalBefore, menu.getItemInSlot(24),
                    "Doctor leaves physical output quantity and all ItemMeta/PDC unchanged");
            check.that(menu.getItemInSlot(31) != null
                            && menu.getItemInSlot(31).getType() == Material.BARRIER,
                    "Doctor does not replace empty cosmetic display with fabricated identity");
            writeJson(getDataFolder().toPath().resolve("barrel-doctor-unverified-restart-fixture.json"),
                    Map.of("x", location.getBlockX(), "y", location.getBlockY(),
                            "z", location.getBlockZ(), "stored", invalidSavedCount,
                            "original", Base64.getEncoder().encodeToString(
                                    physicalBefore.serializeAsBytes())));
            check.note("Paper native explicit Doctor repair on synthetic malformed count; "
                    + "no historical AlbionMC reserve has been reconstructed or migrated.");
            return check;
        });
    }

    private CompletableFuture<Check> barrelHistoricalItemNonmerge() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem barrelItem = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem resource = SlimefunItem.getById("REINFORCED_PLATE");
            if (!(barrelItem instanceof Barrel barrel) || resource == null)
                throw new IllegalStateException("Registered historical identity fixtures missing");
            fixtureNumber++;
            Location location = new Location(world, 2048 + fixtureNumber * 128, 64, 1664);
            holdChunk(location);
            blocks.getChunkData(location.getChunk());
            Block block = location.getBlock();
            block.setType(barrelItem.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(location, barrelItem.getId());
            BlockMenu menu = data.getBlockMenu();
            if (menu == null || !data.isDataLoaded())
                throw new IllegalStateException("Native historical barrel menu unavailable");
            barrel.setStored(block, 0);

            ItemStack current = resource.getItem().clone();
            current.setAmount(12);
            ItemStack historical = resource.getItem().clone();
            historical.setAmount(37);
            // An owner's typed metadata is part of the immutable source fixture,
            // not something a visually identical Adventure name may override.
            NamespacedKey ownerKey = new NamespacedKey(this, "historical_barrel_owner");
            NamespacedKey privateQuantityKey = new NamespacedKey(this, "historical_barrel_private_quantity");
            for (ItemStack source : List.of(current, historical)) {
                var sourceMeta = source.getItemMeta();
                sourceMeta.getPersistentDataContainer().set(
                        ownerKey, PersistentDataType.STRING, "unchanged-owner");
                sourceMeta.getPersistentDataContainer().set(
                        privateQuantityKey, PersistentDataType.LONG, 9876543210123L);
                source.setItemMeta(sourceMeta);
            }
            var historicalMeta = historical.getItemMeta();
            Component originalName = historicalMeta.displayName();
            if (originalName == null)
                throw new IllegalStateException("Historical Slimefun fixture has no Adventure name");
            TextDecoration.State oldBold = originalName.decoration(TextDecoration.BOLD);
            TextDecoration.State historicalBold = oldBold == TextDecoration.State.TRUE
                    ? TextDecoration.State.FALSE : TextDecoration.State.TRUE;
            historicalMeta.displayName(Component.text("").append(
                    originalName.decoration(TextDecoration.BOLD, historicalBold)));
            historical.setItemMeta(historicalMeta);
            check.that(!historical.isSimilar(current),
                    "Real Paper detects distinct historical bold metadata at matching Slimefun ID");
            check.that(PlainTextComponentSerializer.plainText().serialize(
                        historical.getItemMeta().displayName()).equals(
                        PlainTextComponentSerializer.plainText().serialize(
                                current.getItemMeta().displayName())),
                    "Different historical Adventure structure keeps identical visible item name");
            check.that(historical.getItemMeta().getPersistentDataContainer()
                        .equals(current.getItemMeta().getPersistentDataContainer())
                    && resource.getId().equals(Slimefun.getItemDataService()
                            .getItemData(historical.getItemMeta()).orElse(null)),
                    "Historical and new templates retain the same registered typed Slimefun PDC");
            ItemStack historicalBefore = nativeCopy(historical);
            ItemStack currentBefore = nativeCopy(current);

            int[] inputs = menu.getPreset().getSlotsAccessedByItemTransport(
                    menu, ItemTransportFlow.INSERT, historical);
            check.that(menu.pushItem(historical.clone(), inputs) == null,
                    "Physical barrel input accepts the historical stack of 37");
            barrelItem.getBlockTicker().tick(block, barrelItem, data);
            check.that(barrel.visibleContents(block).safe()
                        && barrel.visibleContents(block).amount() == 37L,
                    "Registered barrel preserves all 37 old items in its real output/reserve");
            check.that(menu.pushItem(current.clone(), inputs) == null,
                    "New registered 12-item input reaches the Cargo-facing barrel slots");
            barrelItem.getBlockTicker().tick(block, barrelItem, data);
            ItemStack buffered = menu.getItemInSlot(24);
            ItemStack pending = menu.getItemInSlot(19);
            check.that(buffered != null && buffered.getAmount() == 37
                        && buffered.isSimilar(historical),
                    "Physical barrel output keeps 37 original historical items and exact metadata");
            check.that(pending != null && pending.getAmount() == 12
                        && pending.isSimilar(current),
                    "Real barrel ticker rejects identity-changing fresh input without consuming it");
            check.that(barrel.visibleContents(block).safe()
                        && barrel.visibleContents(block).amount() == 37L
                        && barrel.getStored(block) == 0,
                    "Historical barrel ledger remains 37, while 12 incompatible items stay pending");
            check.that(barrel.getStoredItem(block).isSimilar(historical)
                        && !barrel.getStoredItem(block).isSimilar(current),
                    "Barrel does not silently rewrite a noncosmetic historical display template");
            // Show a truthful warning at the exact GUI source, not a misleading
            // "0 stored" success pane while incompatible Cargo input is pending.
            byte[] pendingBeforeWarning = menu.getItemInSlot(19).serializeAsBytes();
            byte[] outputBeforeWarning = menu.getItemInSlot(24).serializeAsBytes();
            barrel.updateMenu(block, menu, true, barrel.getCapacity(block));
            ItemStack warning = menu.getItemInSlot(22);
            List<Component> warningLore = warning == null || !warning.hasItemMeta()
                    ? null : warning.getItemMeta().lore();
            check.that(warning != null && warning.getType() == Material.ORANGE_STAINED_GLASS_PANE
                            && warningLore != null && warningLore.stream().anyMatch(line ->
                                PlainTextComponentSerializer.plainText().serialize(line)
                                        .contains("12 item(s) remain in Cargo input slots")),
                    "Native GUI warns about 12 pending incompatible items without claiming they were stored");
            check.that(menu.getItemInSlot(19) != null
                            && menu.getItemInSlot(19).getAmount() == 12
                            && menu.getItemInSlot(19).isSimilar(current)
                            && barrel.visibleContents(block).amount() == 37L
                            && barrel.getStored(block) == 0,
                    "Rendering mismatch warning never consumes Cargo input or changes real stored units");
            check.that(Arrays.equals(pendingBeforeWarning, menu.getItemInSlot(19).serializeAsBytes())
                            && Arrays.equals(outputBeforeWarning, menu.getItemInSlot(24).serializeAsBytes())
                            && "unchanged-owner".equals(menu.getItemInSlot(19).getItemMeta()
                                .getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING))
                            && Long.valueOf(9876543210123L).equals(menu.getItemInSlot(24).getItemMeta()
                                .getPersistentDataContainer().get(privateQuantityKey, PersistentDataType.LONG)),
                    "Native serialized old/new bytes, typed owner, and quantity PDC survive warning unchanged");
            FluffyDoctorReport rejectedDoctor = FluffyDoctor.run(false);
            check.that(rejectedDoctor.getDetails().stream().anyMatch(detail ->
                    detail.contains("12 Cargo input item(s) have a different strict item identity")),
                    "Read-only Fluffy Doctor reports actual unmerged historical/new Cargo units");
            check.that(Arrays.equals(pendingBeforeWarning, menu.getItemInSlot(19).serializeAsBytes())
                    && Arrays.equals(outputBeforeWarning, menu.getItemInSlot(24).serializeAsBytes())
                    && barrel.getStored(block) == 0,
                    "Doctor mismatch receipt leaves both old/new item bytes and reserve untouched");
            check.item(historicalBefore, historical,
                    "Original historical source stack survives all native barrel operations");
            check.item(currentBefore, current,
                    "Registered source stack remains unchanged after failed historical merge");

            Map<String, Object> fixture = new LinkedHashMap<>();
            fixture.put("x", location.getBlockX());
            fixture.put("y", location.getBlockY());
            fixture.put("z", location.getBlockZ());
            fixture.put("historical", Base64.getEncoder().encodeToString(historical.serializeAsBytes()));
            fixture.put("current", Base64.getEncoder().encodeToString(current.serializeAsBytes()));
            writeJson(getDataFolder().toPath().resolve("barrel-historical-nonmerge-fixture.json"), fixture);
            check.note("Noncosmetic historical identity and exact counts retained; "
                    + "no legacy item rewrite, no claim that owner worlds match this fixture.");
            return check;
        });
    }

    /**
     * Start with a filled barrel and a historically encoded template, without a
     * fresh input to trigger a change. A production tick must refresh only its
     * display template to the current registered Slimefun item without changing
     * the 37 stored items or their owner/data PDC.
     */
    private CompletableFuture<Check> barrelCanonicalPresentationSelfHeal() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem barrelItem = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem payload = SlimefunItem.getById("REINFORCED_PLATE");
            if (!(barrelItem instanceof Barrel barrel) || payload == null)
                throw new IllegalStateException("Canonical barrel or metadata payload not registered");
            fixtureNumber++;
            Location location = new Location(world, 1792 + fixtureNumber * 128, 64, 1664);
            Chunk chunk = holdChunk(location);
            blocks.getChunkData(chunk);
            Block block = location.getBlock();
            block.setType(barrelItem.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(location, barrelItem.getId());
            BlockMenu menu = data.getBlockMenu();
            if (menu == null || !data.isDataLoaded())
                throw new IllegalStateException("Native formatting repair barrel did not load");
            barrel.setStored(block, 37);

            ItemStack canonical = payload.getItem().clone();
            canonical.setAmount(1);
            ItemStack legacy = canonical.clone();
            var legacyMeta = legacy.getItemMeta();
            Component originalName = legacyMeta.displayName();
            List<Component> originalLore = legacyMeta.lore();
            if (originalName != null)
                legacyMeta.displayName(Component.text("").append(originalName));
            if (originalLore != null)
                legacyMeta.lore(originalLore.stream().map(line -> Component.text("").append(line)).toList());
            legacy.setItemMeta(legacyMeta);
            check.that(!legacy.isSimilar(canonical),
                    "Historical display template has structurally different but visibly identical components");
            ItemStack keyed = Utils.keyItem(legacy);
            menu.replaceExistingItem(31, keyed);
            check.that(barrel.visibleContents(block).safe() && barrel.visibleContents(block).amount() == 37L,
                    "Before repair the exact 37-item stored ledger remains readable");

            barrelItem.getBlockTicker().tick(block, barrelItem, data);
            ItemStack repaired = menu.getItemInSlot(31);
            check.that(repaired != null && repaired.getType() == canonical.getType(),
                    "Restored presentation keeps the historical material");
            ItemStack restored = Utils.unKeyItem(repaired);
            check.that(restored.isSimilar(canonical),
                    "Saved template automatically adopts the registered, exact canonical presentation");
            check.that(barrel.visibleContents(block).safe() && barrel.visibleContents(block).amount() == 37L,
                    "Canonical formatting repair preserves 37 items through reserve/output refill");
            check.that(payload.getId().equals(
                    Slimefun.getItemDataService().getItemData(restored.getItemMeta()).orElse(null)),
                    "Self-healed template keeps the same registered Slimefun identity");

            return check;
        });
    }


    /**
     * Execute the production Quick Withdraw path on a real Paper barrel menu.
     * The player and player inventory are minimal API test doubles because
     * the disposable server has no connected human player.
     * Two buffered outputs plus further empty slots previously read OUTPUT_SLOTS[2].
     */
    /**
     * Exercise production watering-can charge serialization on real Paper ItemMeta.
     * A controlled Player API double observes sounds/messages; this does not
     * impersonate a connected player's protection or sapling-growth events.
     */
    private CompletableFuture<Check> wateringCanNativeChargeParity() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem registered = SlimefunItem.getById("WATERING_CAN");
            if (!(registered instanceof WateringCan can)) {
                throw new IllegalStateException("Registered production WATERING_CAN is unavailable");
            }
            ItemStack held = can.getItem().clone();
            held.setAmount(1);
            org.bukkit.inventory.meta.ItemMeta original = held.getItemMeta();
            if (original == null) {
                throw new IllegalStateException("Watering Can has no native item metadata");
            }
            NamespacedKey marker = new NamespacedKey(this, "native_water_test_owner");
            original.getPersistentDataContainer().set(
                    marker, PersistentDataType.STRING, "owner-private-marker");
            held.setItemMeta(original);
            ItemStack untouched = held.clone();

            org.bukkit.entity.Player controlledPlayer = (org.bukkit.entity.Player)
                    java.lang.reflect.Proxy.newProxyInstance(
                            org.bukkit.entity.Player.class.getClassLoader(),
                            new Class<?>[] {org.bukkit.entity.Player.class},
                            (proxy, method, args) -> {
                                return switch (method.getName()) {
                                    case "getLocation" -> world.getSpawnLocation();
                                    case "playSound", "sendMessage" -> null;
                                    default -> throw new UnsupportedOperationException(
                                            "Unexpected controlled player API: " + method.getName());
                                };
                            });

            check.that(!WateringCan.updateUses(can, controlledPlayer, held, 1),
                    "unfilled watering can refuses a consumption");
            check.that(held.isSimilar(untouched) && held.getAmount() == 1,
                    "refused consumption leaves all native item metadata unchanged");

            int maximum = can.getUses().getValue();
            check.that(maximum > 0, "registered watering can has positive usage capacity");
            check.that(WateringCan.updateUses(can, controlledPlayer, held, 2),
                    "production refill accepts source water");
            NamespacedKey uses = new NamespacedKey(
                    io.ncbpfluffybear.fluffymachines.FluffyMachines.getInstance(),
                    "watering_can_usage");
            Integer refilled = held.getItemMeta().getPersistentDataContainer()
                    .get(uses, PersistentDataType.INTEGER);
            check.that(refilled != null && refilled == maximum,
                    "refill writes maximum charge to typed native PDC");
            check.that(WateringCan.updateUses(can, controlledPlayer, held, 1),
                    "production use consumes one charge");
            Integer remaining = held.getItemMeta().getPersistentDataContainer()
                    .get(uses, PersistentDataType.INTEGER);
            check.that(remaining != null && remaining == maximum - 1,
                    "exactly one charge is consumed");
            check.that(held.getAmount() == 1
                    && "owner-private-marker".equals(held.getItemMeta()
                            .getPersistentDataContainer().get(marker, PersistentDataType.STRING)),
                    "refill and use preserve item quantity and unrelated owner PDC");
            ItemStack corruptedCharge = held.clone();
            corruptedCharge.editMeta(meta -> meta.getPersistentDataContainer()
                    .set(uses, PersistentDataType.INTEGER, -1));
            ItemStack unchangedCorruption = corruptedCharge.clone();
            check.that(!WateringCan.updateUses(can, controlledPlayer, corruptedCharge, 1)
                    && corruptedCharge.equals(unchangedCorruption),
                    "negative typed PDC charge cannot be consumed or silently rewritten");
            check.that(!WateringCan.updateUses(can, controlledPlayer, corruptedCharge, 3)
                    && corruptedCharge.equals(unchangedCorruption),
                    "negative typed PDC charge cannot trigger discharge or silent repair");
            check.that(WateringCan.updateUses(can, controlledPlayer, corruptedCharge, 2)
                    && maximum == corruptedCharge.getItemMeta().getPersistentDataContainer()
                            .get(uses, PersistentDataType.INTEGER)
                    && corruptedCharge.getAmount() == 1
                    && "owner-private-marker".equals(corruptedCharge.getItemMeta()
                            .getPersistentDataContainer().get(marker, PersistentDataType.STRING)),
                    "explicit refill restores invalid charge without losing owner metadata or quantity");
            writeJson(getDataFolder().toPath().resolve("watering-can-charge-restart-fixture.json"),
                    Map.of("serialized_item", Base64.getEncoder().encodeToString(held.serializeAsBytes()),
                            "expected_uses", maximum - 1));
            check.note("Real registered production WateringCan and Paper ItemMeta/PDC; "
                    + "player API double only, no claim of protected live sapling behavior.");
            return check;
        });
    }

    /**
     * Use the real production bonemeal helper on a real Paper OAK_SAPLING,
     * not a proxy block; the tree outcome is random and deliberately not
     * assumed. Permission checks in the player handler still need owner-world
     * protected-region acceptance and are not simulated here.
     */
    private CompletableFuture<Check> wateringCanRealPaperSapling() {
        return owner(() -> {
            Check check = new Check();
            if (!(SlimefunItem.getById("WATERING_CAN") instanceof WateringCan)) {
                throw new IllegalStateException("Production WATERING_CAN is not registered");
            }
            fixtureNumber++;
            Location loc = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
            holdChunk(loc);
            Block soil = loc.clone().subtract(0, 1, 0).getBlock();
            soil.setType(Material.GRASS_BLOCK, false);
            Block sapling = loc.getBlock();
            sapling.setType(Material.OAK_SAPLING, false);
            check.that(sapling.getType() == Material.OAK_SAPLING,
                    "native disposable Paper world contains a real planted oak sapling");

            try {
                Class<?> helper = Class.forName(
                        "io.ncbpfluffybear.fluffymachines.items.tools.SaplingGrowth");
                Method apply = helper.getDeclaredMethod(
                        "applyModernBoneMeal", Block.class, BlockFace.class);
                apply.setAccessible(true);
                apply.invoke(null, sapling, BlockFace.UP);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException(
                        "Production Watering Can bonemeal helper failed on real Paper block", failure);
            }
            check.that(sapling.getType() == Material.OAK_SAPLING
                            || sapling.getType() == Material.OAK_LOG,
                    "single native bonemeal attempt never leaves a missing sapling/tree base");
            check.note("Actual production SaplingGrowth.applyModernBoneMeal on Paper OAK_SAPLING. "
                    + "This checks non-destructive native execution, not guaranteed random growth, "
                    + "connected-player protection, or ExoticGarden hooks.");
            return check;
        });
    }

    /**
     * Invoke the real addon break handler on native Paper without removing the block
     * through the core listener. A cancelled spawn must not debit the physical slot
     * or saved reserve; a partially delivered break must leave the block intact.
     */
    private CompletableFuture<Check> barrelBreakDropConservation() {
        return owner(() -> {
            Check check = new Check();
            SlimefunItem sfBarrel = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem sfMaterial = SlimefunItem.getById("REINFORCED_PLATE");
            if (!(sfBarrel instanceof Barrel barrel) || sfMaterial == null)
                throw new IllegalStateException("Production barrel break fixture unavailable");
            io.github.thebusybiscuit.slimefun4.core.handlers.BlockBreakHandler handler;
            try {
                Method factory = Barrel.class.getDeclaredMethod("onBreak");
                factory.setAccessible(true);
                handler = (io.github.thebusybiscuit.slimefun4.core.handlers.BlockBreakHandler)
                        factory.invoke(barrel);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Cannot invoke production barrel break handler", failure);
            }
            ItemStack template = sfMaterial.getItem().clone();
            template.setAmount(1);
            for (String source : List.of("reserve", "output", "input", "partial-reserve", "mixed", "overflow")) {
                for (String mode : List.of("accepted", "rejected", "transformed", "oversized", "reentrant")) {
                    boolean mixed = source.equals("mixed");
                    boolean overflow = source.equals("overflow");
                    if (mixed && !mode.equals("rejected")) continue;
                    if (overflow && !List.of("accepted", "rejected").contains(mode)) continue;
                    boolean reject = mode.equals("rejected") || mode.equals("transformed") || mode.equals("oversized");
                    String label = source + " " + mode;
                    fixtureNumber++;
                    Location loc = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
                    Chunk chunk = holdChunk(loc);
                    blocks.getChunkData(chunk);
                    Block block = loc.getBlock();
                    block.setType(sfBarrel.getItem().getType(), false);
                    SlimefunBlockData data = blocks.createBlock(loc, sfBarrel.getId());
                    BlockMenu menu = data.getBlockMenu();
                    if (menu == null || !data.isDataLoaded())
                        throw new IllegalStateException("Native break menu unavailable");
                    int total = mixed ? 148 : overflow ? 3247 : source.equals("partial-reserve") ? 70 : 13;
                    int slot = source.equals("output") ? 25 : source.equals("input") ? 20 : -1;
                    barrel.setStored(block, mixed ? 13 : slot < 0 ? total : 0);
                    menu.replaceExistingItem(31, Utils.keyItem(template));
                    if (slot >= 0) {
                        ItemStack stack = template.clone();
                        stack.setAmount(total);
                        menu.replaceExistingItem(slot, stack);
                    }
                    if (mixed) {
                        ItemStack input = template.clone();
                        input.setAmount(7);
                        ItemStack full = template.clone();
                        full.setAmount(64);
                        menu.replaceExistingItem(20, input);
                        menu.replaceExistingItem(24, full.clone());
                        menu.replaceExistingItem(25, full.clone());
                    }
                    check.that(barrel.visibleContents(block).safe(), label + ": initial barrel is safe");
                    org.bukkit.entity.Player player = (org.bukkit.entity.Player)
                            java.lang.reflect.Proxy.newProxyInstance(
                                    org.bukkit.entity.Player.class.getClassLoader(),
                                    new Class<?>[] {org.bukkit.entity.Player.class},
                                    (proxy, method, arguments) -> switch (method.getName()) {
                                        case "getNearbyEntities" -> new ArrayList<>(world.getNearbyEntities(
                                                loc, 5, 5, 5));
                                        case "getWorld" -> world;
                                        case "getLocation" -> loc.clone();
                                        case "sendMessage" -> null;
                                        default -> throw new UnsupportedOperationException(
                                                "Unexpected break fixture player method: " + method.getName());
                                    });
                    List<org.bukkit.entity.Item> attempts = new ArrayList<>();
                    List<Boolean> nestedBreakCancelled = new ArrayList<>();
                    boolean[] retrying = {false};
                    org.bukkit.event.Listener listener = new org.bukkit.event.Listener() {};
                    getServer().getPluginManager().registerEvent(
                            org.bukkit.event.entity.ItemSpawnEvent.class, listener,
                            org.bukkit.event.EventPriority.HIGHEST, (ignored, event) -> {
                                var spawn = (org.bukkit.event.entity.ItemSpawnEvent) event;
                                Location at = spawn.getLocation();
                                if (at.getWorld() != world || at.distanceSquared(loc) > 16
                                        || !template.isSimilar(spawn.getEntity().getItemStack())) return;
                                attempts.add(spawn.getEntity());
                                if (!retrying[0] && mode.equals("rejected")
                                        && (!(source.equals("partial-reserve") || mixed) || attempts.size() > 1)) {
                                    spawn.setCancelled(true);
                                } else if (mode.equals("transformed")) {
                                    spawn.getEntity().setItemStack(new ItemStack(Material.DIRT));
                                } else if (mode.equals("oversized")) {
                                    ItemStack changed = spawn.getEntity().getItemStack().clone();
                                    changed.setAmount(changed.getAmount() + 1);
                                    spawn.getEntity().setItemStack(changed);
                                } else if (mode.equals("reentrant") && attempts.size() == 1) {
                                    var nested = new org.bukkit.event.block.BlockBreakEvent(block, player);
                                    handler.onPlayerBreak(nested, sfBarrel.getItem().clone(), new ArrayList<>());
                                    nestedBreakCancelled.add(nested.isCancelled());
                                }
                            }, this, false);
                    try {
                        var event = new org.bukkit.event.block.BlockBreakEvent(block, player);
                        handler.onPlayerBreak(event, sfBarrel.getItem().clone(), new ArrayList<>());
                        long live = attempts.stream().filter(e -> e.isValid() && !e.isDead())
                                .mapToLong(e -> e.getItemStack().getAmount()).sum();
                        ItemStack remaining = slot < 0 ? null : menu.getItemInSlot(slot);
                        int retained = mixed ? Math.toIntExact(barrel.visibleContents(block).amount())
                                : slot < 0 ? barrel.getStored(block)
                                : remaining == null || remaining.getType().isAir() ? 0 : remaining.getAmount();
                        int expectedLive = mixed ? 7 : reject
                                ? (source.equals("partial-reserve") && mode.equals("rejected") ? 64 : 0)
                                : overflow ? 3240 : total;
                        if (mode.equals("reentrant")) {
                            check.that(nestedBreakCancelled.equals(List.of(true)),
                                    label + ": direct nested break cancelled exactly once");
                        }
                        check.that(!attempts.isEmpty(), label + ": actual native spawn attempted");
                        check.that(live == expectedLive, label + ": exact live delivery");
                        check.that(retained == total - expectedLive, label + ": exact retained quantity");
                        check.that(live + retained == total, label + ": conservation");
                        check.that(event.isCancelled() == (reject || overflow), label + ": retain block only on incomplete delivery");
                        for (org.bukkit.entity.Item entity : attempts) {
                            if (entity.isValid() && !entity.isDead()) {
                                ItemStack expected = template.clone();
                                expected.setAmount(entity.getItemStack().getAmount());
                                check.that(Arrays.equals(expected.serializeAsBytes(),
                                        entity.getItemStack().serializeAsBytes()), label + ": exact live item bytes");
                            }
                        }
                        if (remaining != null && retained > 0) {
                            ItemStack expected = template.clone();
                            expected.setAmount(retained);
                            check.that(Arrays.equals(expected.serializeAsBytes(), remaining.serializeAsBytes()),
                                    label + ": exact retained physical bytes");
                        }
                        if (mixed) {
                            ItemStack full = template.clone();
                            full.setAmount(64);
                            byte[] bytes = full.serializeAsBytes();
                            check.that(menu.getItemInSlot(20) == null && barrel.getStored(block) == 13,
                                    label + ": delivered input cleared, untouched reserve exact");
                            check.that(menu.getItemInSlot(24) != null && Arrays.equals(bytes,
                                    menu.getItemInSlot(24).serializeAsBytes())
                                    && menu.getItemInSlot(25) != null && Arrays.equals(bytes,
                                    menu.getItemInSlot(25).serializeAsBytes()),
                                    label + ": rejected and unattempted outputs remain exact");
                            writeJson(getDataFolder().toPath().resolve("barrel-single-mixed-break-restart.json"),
                                    Map.of("x", loc.getBlockX(), "y", loc.getBlockY(), "z", loc.getBlockZ(),
                                            "stored", 13, "total", 141,
                                            "template", Base64.getEncoder().encodeToString(template.serializeAsBytes()),
                                            "output", Base64.getEncoder().encodeToString(bytes)));
                        }
                        if ((source.equals("partial-reserve") && mode.equals("rejected"))
                                || (overflow && mode.equals("accepted"))) {
                            // Model collection of the confirmed first delivery before the player retries.
                            for (org.bukkit.entity.Item entity : attempts) if (entity.isValid()) entity.remove();
                            attempts.clear();
                            retrying[0] = true;
                            var retry = new org.bukkit.event.block.BlockBreakEvent(block, player);
                            handler.onPlayerBreak(retry, sfBarrel.getItem().clone(), new ArrayList<>());
                            long deliveredAgain = attempts.stream().filter(e -> e.isValid() && !e.isDead())
                                    .mapToLong(e -> e.getItemStack().getAmount()).sum();
                            check.that(!retry.isCancelled() && deliveredAgain == total - expectedLive,
                                    label + ": retry delivers exactly the previously retained remainder");
                            check.that(barrel.getStored(block) == 0 && barrel.visibleContents(block).amount() == 0,
                                    label + ": retry leaves no duplicate reserve");
                            for (org.bukkit.entity.Item entity : attempts) {
                                if (entity.isValid() && !entity.isDead()) {
                                    ItemStack exact = template.clone();
                                    exact.setAmount(entity.getItemStack().getAmount());
                                    check.that(Arrays.equals(exact.serializeAsBytes(),
                                            entity.getItemStack().serializeAsBytes()), label + ": retry item bytes exact");
                                }
                            }
                        }
                    } finally {
                        org.bukkit.event.HandlerList.unregisterAll(listener);
                        for (org.bukkit.entity.Item entity : attempts) {
                            if (entity.isValid()) entity.remove();
                        }
                    }
                }
            }
            check.note("Direct production break handler with synthetic Player; native spawn events, "
                    + "real persistent BlockMenu, not connected-player or core block removal proof.");
            return check;
        });
    }

    private CompletableFuture<Check> barrelQuickWithdrawTwoOutputs() {
        return owner(() -> {
            Check check = new Check();
            fixtureNumber++;
            Location loc = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
            Chunk chunk = holdChunk(loc);
            blocks.getChunkData(chunk);
            SlimefunItem sfBarrel = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem sfMaterial = SlimefunItem.getById("REINFORCED_PLATE");
            if (!(sfBarrel instanceof Barrel barrel) || sfMaterial == null)
                throw new IllegalStateException("Production barrel or item unavailable for Quick Withdraw");

            Block block = loc.getBlock();
            block.setType(sfBarrel.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(loc, sfBarrel.getId());
            BlockMenu menu = data.getBlockMenu();
            if (menu == null || !data.isDataLoaded())
                throw new IllegalStateException("Native Quick Withdraw barrel menu unavailable");
            barrel.setStored(block, 0);

            ItemStack template = sfMaterial.getItem().clone();
            template.setAmount(1);
            ItemStack first = template.clone();
            first.setAmount(64);
            ItemStack second = template.clone();
            second.setAmount(13);
            menu.replaceExistingItem(31, Utils.keyItem(template));
            menu.replaceExistingItem(24, first.clone());
            menu.replaceExistingItem(25, second.clone());
            check.that(barrel.visibleContents(block).safe()
                    && barrel.visibleContents(block).amount() == 77L,
                    "initial 64 + 13 buffered items are registered without saved reserve");

            ItemStack[] held = new ItemStack[36];
            org.bukkit.inventory.PlayerInventory playerInventory =
                (org.bukkit.inventory.PlayerInventory) java.lang.reflect.Proxy.newProxyInstance(
                    org.bukkit.inventory.PlayerInventory.class.getClassLoader(),
                    new Class<?>[] {org.bukkit.inventory.PlayerInventory.class},
                    (proxy, method, arguments) -> {
                        return switch (method.getName()) {
                            case "getStorageContents", "getContents" -> held.clone();
                            case "getItem" -> held[(Integer) arguments[0]];
                            case "setItem" -> {
                                held[(Integer) arguments[0]] =
                                    arguments[1] == null ? null : ((ItemStack) arguments[1]).clone();
                                yield null;
                            }
                            default -> throw new UnsupportedOperationException(
                                    "Unexpected test inventory method: " + method.getName());
                        };
                    });
            org.bukkit.entity.Player testPlayer = (org.bukkit.entity.Player)
                java.lang.reflect.Proxy.newProxyInstance(
                    org.bukkit.entity.Player.class.getClassLoader(),
                    new Class<?>[] {org.bukkit.entity.Player.class},
                    (proxy, method, arguments) -> {
                        if ("getInventory".equals(method.getName())) return playerInventory;
                        throw new UnsupportedOperationException(
                                "Unexpected test player method: " + method.getName());
                    });

            barrel.extract(testPlayer, menu, block,
                    new me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ClickAction(false, false));

            check.that(held[0] != null && held[0].getAmount() == 64
                    && first.isSimilar(held[0]), "first output transfers intact");
            check.that(held[1] != null && held[1].getAmount() == 13
                    && second.isSimilar(held[1]), "second output transfers intact");
            check.that(held[2] == null && held[3] == null && held[4] == null,
                    "additional empty player slots do not access a nonexistent third barrel output");
            check.that(menu.getItemInSlot(24) == null && menu.getItemInSlot(25) == null
                    && barrel.getStored(block) == 0,
                    "both physical outputs are emptied and saved reserve stays at zero");
            check.that(barrel.visibleContents(block).safe()
                    && barrel.visibleContents(block).amount() == 0L,
                    "barrel content classifier reports a safe empty state");
            long playerTotal = Arrays.stream(held).filter(java.util.Objects::nonNull)
                    .mapToLong(ItemStack::getAmount).sum();
            check.that(playerTotal == 77L, "all 77 items conserved across Quick Withdraw");

            // A Cargo withdrawal may leave output 24 empty while output 25
            // remains occupied. The previous extraction loop repeatedly checked
            // 24 and skipped every free player slot, stranding output 25.
            Arrays.fill(held, null);
            menu.replaceExistingItem(24, null);
            menu.replaceExistingItem(25, second.clone());
            check.that(barrel.visibleContents(block).safe()
                    && barrel.visibleContents(block).amount() == 13L,
                    "only the second output remains, with exactly 13 physical items");
            barrel.extract(testPlayer, menu, block,
                    new me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ClickAction(false, false));
            check.that(held[0] != null && held[0].getAmount() == 13
                    && second.isSimilar(held[0]),
                    "Quick Withdraw reaches the occupied second output when the first is empty");
            check.that(held[1] == null && held[2] == null && held[3] == null,
                    "an empty first barrel output causes no phantom player transfers");
            check.that(menu.getItemInSlot(24) == null && menu.getItemInSlot(25) == null
                    && barrel.getStored(block) == 0 && barrel.visibleContents(block).safe()
                    && barrel.visibleContents(block).amount() == 0L,
                    "second-only Quick Withdraw empties the physical buffer without altering reserve");
            check.that(Arrays.stream(held).filter(java.util.Objects::nonNull)
                    .mapToLong(ItemStack::getAmount).sum() == 13L,
                    "all 13 second-only buffered items are conserved");
            // Exercise the actual single-item withdrawal with a full inventory.
            // The listener is restricted to this disposable fixture and removed
            // in finally; it does not affect any other test or server operation.
            org.bukkit.inventory.PlayerInventory fullInventory =
                (org.bukkit.inventory.PlayerInventory) java.lang.reflect.Proxy.newProxyInstance(
                    org.bukkit.inventory.PlayerInventory.class.getClassLoader(),
                    new Class<?>[] {org.bukkit.inventory.PlayerInventory.class},
                    (proxy, method, arguments) -> {
                        if ("addItem".equals(method.getName())) {
                            ItemStack[] offered = (ItemStack[]) arguments[0];
                            java.util.HashMap<Integer, ItemStack> refused = new java.util.HashMap<>();
                            for (int i = 0; i < offered.length; i++) refused.put(i, offered[i].clone());
                            return refused;
                        }
                        throw new UnsupportedOperationException("Unexpected full inventory method: " + method.getName());
                    });
            org.bukkit.entity.Player fullPlayer = (org.bukkit.entity.Player)
                java.lang.reflect.Proxy.newProxyInstance(
                    org.bukkit.entity.Player.class.getClassLoader(),
                    new Class<?>[] {org.bukkit.entity.Player.class},
                    (proxy, method, arguments) -> switch (method.getName()) {
                        case "getInventory" -> fullInventory;
                        case "getWorld" -> world;
                        case "getLocation" -> loc.clone().add(0.5, 1, 0.5);
                        case "sendMessage" -> null;
                        default -> throw new UnsupportedOperationException(
                                "Unexpected full player method: " + method.getName());
                    });
            var single = new me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ClickAction(true, false);
            for (boolean reserve : new boolean[] {true, false}) {
                for (String mode : List.of("accepted", "cancelled", "transformed", "oversized", "reentrant")) {
                    boolean delivered = mode.equals("accepted") || mode.equals("reentrant");
                    barrel.setStored(block, reserve ? 13 : 0);
                    menu.replaceExistingItem(31, Utils.keyItem(template));
                    menu.replaceExistingItem(24, null);
                    menu.replaceExistingItem(25, reserve ? null : second.clone());
                    List<org.bukkit.entity.Item> spawned = new ArrayList<>();
                    org.bukkit.event.Listener listener = new org.bukkit.event.Listener() {};
                    getServer().getPluginManager().registerEvent(
                            org.bukkit.event.entity.ItemSpawnEvent.class, listener,
                            org.bukkit.event.EventPriority.HIGHEST, (ignored, event) -> {
                                var spawn = (org.bukkit.event.entity.ItemSpawnEvent) event;
                                Location at = spawn.getLocation();
                                if (at.getWorld() != world || at.distanceSquared(loc) > 16) return;
                                if (!template.isSimilar(spawn.getEntity().getItemStack())) return;
                                spawned.add(spawn.getEntity());
                                switch (mode) {
                                    case "cancelled" -> spawn.setCancelled(true);
                                    case "transformed" -> spawn.getEntity().setItemStack(new ItemStack(Material.DIRT));
                                    case "oversized" -> {
                                        ItemStack enlarged = template.clone();
                                        enlarged.setAmount(2);
                                        spawn.getEntity().setItemStack(enlarged);
                                    }
                                    case "reentrant" -> {
                                        if (spawned.size() == 1) barrel.extract(fullPlayer, menu, block, single);
                                    }
                                    default -> { }
                                }
                            }, this, false);
                    String label = (reserve ? "reserve " : "buffer ") + mode;
                    try {
                        barrel.extract(fullPlayer, menu, block, single);
                        long live = spawned.stream().filter(e -> e.isValid() && !e.isDead())
                                .mapToLong(e -> e.getItemStack().getAmount()).sum();
                        int retained = reserve ? barrel.getStored(block)
                                : menu.getItemInSlot(25) == null ? 0 : menu.getItemInSlot(25).getAmount();
                        check.that(spawned.size() == 1, label + ": exactly one real spawn attempt");
                        check.that(live == (delivered ? 1 : 0), label + ": only an accepted item is live");
                        check.that(retained == (delivered ? 12 : 13), label + ": exact retained quantity");
                        check.that(retained + live == 13, label + ": no loss or duplication");
                        if (delivered && spawned.size() == 1) {
                            check.that(Arrays.equals(template.serializeAsBytes(),
                                    spawned.get(0).getItemStack().serializeAsBytes()),
                                    label + ": delivered item retains exact native bytes");
                        }
                        check.that(barrel.visibleContents(block).safe()
                                && barrel.visibleContents(block).amount() == retained,
                                label + ": authoritative visible count matches retained quantity");
                        if (!reserve && retained > 0) {
                            ItemStack expected = second.clone();
                            expected.setAmount(retained);
                            check.that(Arrays.equals(expected.serializeAsBytes(),
                                    menu.getItemInSlot(25).serializeAsBytes()),
                                    label + ": remaining physical output keeps exact native bytes");
                        }
                    } finally {
                        org.bukkit.event.HandlerList.unregisterAll(listener);
                        for (org.bukkit.entity.Item entity : spawned) {
                            if (entity.isValid()) entity.remove();
                        }
                    }
                }
            }
            for (boolean reserve : new boolean[] {true, false}) {
                singleWithdrawalRestartWrite(check, barrel, sfBarrel, template, reserve);
            }
            check.note("Real production Barrel.extract and BlockMenu on native Paper; "
                    + "player inventory is a minimal API test double, not a connected-player interaction.");
            return check;
        });
    }

    /** Native inventory insertion and cancelled drops on dedicated persistent barrels. */
    private void singleWithdrawalRestartWrite(Check check, Barrel barrel, SlimefunItem sfBarrel,
            ItemStack template, boolean reserve) {
        fixtureNumber++;
        Location loc = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
        Chunk chunk = holdChunk(loc);
        blocks.getChunkData(chunk);
        Block block = loc.getBlock();
        block.setType(sfBarrel.getItem().getType(), false);
        SlimefunBlockData data = blocks.createBlock(loc, sfBarrel.getId());
        BlockMenu menu = data.getBlockMenu();
        if (menu == null || !data.isDataLoaded()) throw new IllegalStateException("Missing withdrawal fixture");
        ItemStack full = template.clone();
        full.setAmount(template.getMaxStackSize());
        ItemStack buffered = template.clone();
        buffered.setAmount(14);
        barrel.setStored(block, reserve ? 14 : 0);
        menu.replaceExistingItem(31, Utils.keyItem(template));
        menu.replaceExistingItem(24, reserve ? full.clone() : null);
        menu.replaceExistingItem(25, reserve ? full.clone() : buffered);
        var nativeInventory = Bukkit.createInventory(null, 36);
        org.bukkit.inventory.PlayerInventory inventory = (org.bukkit.inventory.PlayerInventory)
                java.lang.reflect.Proxy.newProxyInstance(org.bukkit.inventory.PlayerInventory.class.getClassLoader(),
                        new Class<?>[] {org.bukkit.inventory.PlayerInventory.class}, (proxy, method, args) -> {
                            if ("addItem".equals(method.getName())) return nativeInventory.addItem((ItemStack[]) args[0]);
                            throw new UnsupportedOperationException(method.getName());
                        });
        org.bukkit.entity.Player player = (org.bukkit.entity.Player)
                java.lang.reflect.Proxy.newProxyInstance(org.bukkit.entity.Player.class.getClassLoader(),
                        new Class<?>[] {org.bukkit.entity.Player.class}, (proxy, method, args) -> switch (method.getName()) {
                            case "getInventory" -> inventory;
                            case "getWorld" -> world;
                            case "getLocation" -> loc.clone().add(0.5, 1, 0.5);
                            case "sendMessage" -> null;
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
        var action = new me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ClickAction(true, false);
        String label = reserve ? "reserve" : "buffer";
        long total = 13L + (reserve ? 2L * full.getAmount() : 0L);
        List<org.bukkit.entity.Item> spawned = new ArrayList<>();
        org.bukkit.event.Listener listener = new org.bukkit.event.Listener() {};
        getServer().getPluginManager().registerEvent(org.bukkit.event.entity.ItemSpawnEvent.class,
                listener, org.bukkit.event.EventPriority.HIGHEST, (ignored, event) -> {
                    var spawn = (org.bukkit.event.entity.ItemSpawnEvent) event;
                    if (spawn.getLocation().getWorld() == world
                            && spawn.getLocation().distanceSquared(loc) <= 16
                            && template.isSimilar(spawn.getEntity().getItemStack())) {
                        spawned.add(spawn.getEntity());
                        spawn.setCancelled(true);
                    }
                }, this, false);
        try {
            barrel.extract(player, menu, block, action);
            check.that(spawned.isEmpty(), label + ": native inventory acceptance does not spawn an item");
            check.that(nativeInventory.getItem(0) != null && Arrays.equals(template.serializeAsBytes(),
                    nativeInventory.getItem(0).serializeAsBytes()), label + ": native inventory receives exact one item");
            check.that(barrel.visibleContents(block).safe() && barrel.visibleContents(block).amount() == total,
                    label + ": accepted inventory insertion debits exactly one");
            // Dispose of the accounted-for test item and fill the synthetic inventory with incompatible items.
            for (int i = 0; i < nativeInventory.getSize(); i++) {
                nativeInventory.setItem(i, new ItemStack(Material.STONE, 64));
            }
            barrel.extract(player, menu, block, action);
            check.that(spawned.size() == 1 && spawned.stream().noneMatch(e -> e.isValid() && !e.isDead()),
                    label + ": full native inventory causes exactly one cancelled spawn");
            check.that(barrel.visibleContents(block).safe() && barrel.visibleContents(block).amount() == total,
                    label + ": cancelled withdrawal retains all remaining items");
            check.that(barrel.getStored(block) == (reserve ? 13 : 0), label + ": retained reserve exact");
            check.that(Arrays.equals(template.serializeAsBytes(), barrel.getStoredItem(block).serializeAsBytes()),
                    label + ": registered template exact");
            ItemStack output = reserve ? full.clone() : template.clone();
            if (!reserve) output.setAmount(13);
            check.that(menu.getItemInSlot(25) != null && Arrays.equals(output.serializeAsBytes(),
                    menu.getItemInSlot(25).serializeAsBytes()), label + ": retained second output exact");
            check.that(reserve ? menu.getItemInSlot(24) != null && Arrays.equals(full.serializeAsBytes(),
                    menu.getItemInSlot(24).serializeAsBytes()) : menu.getItemInSlot(24) == null,
                    label + ": first output unchanged");
            writeJson(getDataFolder().toPath().resolve("barrel-single-" + label + "-restart.json"),
                    Map.of("x", loc.getBlockX(), "y", loc.getBlockY(), "z", loc.getBlockZ(),
                            "stored", reserve ? 13 : 0, "total", total,
                            "template", Base64.getEncoder().encodeToString(template.serializeAsBytes()),
                            "output", Base64.getEncoder().encodeToString(output.serializeAsBytes())));
        } finally {
            org.bukkit.event.HandlerList.unregisterAll(listener);
            for (org.bukkit.entity.Item entity : spawned) if (entity.isValid()) entity.remove();
        }
    }

    /**
     * On a real Paper server, exercise the exact void-returning BlockMenu.consumeItem
     * used by the production Barrel. Do not infer credits from requested amounts:
     * compare the persisted slot, typed PDC and total remaining physical stock.
     * This is a contract probe, not a migration or barrel accounting rewrite.
     */
    private CompletableFuture<Check> barrelNativeInputConsumption() {
        return owner(() -> {
            Check check = new Check();
            fixtureNumber++;
            Location location = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
            Chunk chunk = holdChunk(location);
            blocks.getChunkData(chunk);
            SlimefunItem sfBarrel = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            SlimefunItem sfMaterial = SlimefunItem.getById("REINFORCED_PLATE");
            if (!(sfBarrel instanceof Barrel barrel) || sfMaterial == null) {
                throw new IllegalStateException("Native barrel input consumption fixture missing");
            }
            Block block = location.getBlock();
            block.setType(sfBarrel.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(location, sfBarrel.getId());
            BlockMenu menu = data.getBlockMenu();
            if (menu == null || !data.isDataLoaded()) {
                throw new IllegalStateException("Native barrel input menu is unavailable");
            }
            barrel.setStored(block, 0);
            ItemStack incoming = sfMaterial.getItem().clone();
            incoming.setAmount(13);
            NamespacedKey ownerKey = new NamespacedKey(this, "barrel_input_owner_fixture");
            var meta = incoming.getItemMeta();
            meta.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, "original-owner");
            incoming.setItemMeta(meta);
            Slimefun.getItemDataService().setItemData(incoming, sfMaterial.getId());
            byte[] historicalSnapshot = incoming.serializeAsBytes();

            // The physical slot, not a detached Java reference, is authoritative.
            menu.replaceExistingItem(19, incoming.clone());
            ItemStack before = menu.getItemInSlot(19).clone();
            long beforeChange = menu.captureChangeSequence();
            menu.consumeItem(19, 5);
            ItemStack after = menu.getItemInSlot(19);
            ItemStack physical = menu.toInventory().getItem(19);
            check.that(after != null && physical != null
                            && after.getAmount() == 8 && physical.getAmount() == 8,
                    "native void consumeItem removes five items from the physical input slot");
            check.that(after != null && before.isSimilar(after),
                    "partial consumption preserves exact component and typed PDC identity");
            check.that(after != null && "original-owner".equals(after.getItemMeta()
                            .getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING)),
                    "native consumption preserves typed owner PDC without rewriting it");
            check.that(after != null && sfMaterial.getId().equals(
                            Slimefun.getItemDataService().getItemData(after).orElse(null)),
                    "native consumption preserves original Slimefun ID");
            check.that(Arrays.equals(historicalSnapshot, incoming.serializeAsBytes()),
                    "observations never mutate the original serialized snapshot");
            check.that(menu.captureChangeSequence() > beforeChange,
                    "partial consumption is marked for persistence");
            check.that(before.getAmount() == 13 && after != null
                            && before.getAmount() == 5 + after.getAmount(),
                    "observed five consumed and eight remaining conserve original thirteen");
            check.that(barrel.getStored(block) == 0,
                    "raw BlockMenu consumption cannot manufacture barrel reserve credits");

            // An invalid empty-slot request must not create credits or mark dirty.
            long beforeEmpty = menu.captureChangeSequence();
            boolean emptySlotThrew = false;
            try {
                menu.consumeItem(20, 7);
            } catch (NullPointerException legacyEmptySlotFailure) {
                // Pinned Slimefun Legacy 4.1.71 delegates an empty slot to
                // Dough ItemUtils.consumeItem, which dereferences a null item.
                // Record the API hazard without weakening the conservation gate.
                emptySlotThrew = true;
            }
            check.that(menu.getItemInSlot(20) == null
                            && menu.captureChangeSequence() == beforeEmpty
                            && barrel.getStored(block) == 0,
                    "empty-slot consume cannot create items or barrel reserve credits");
            check.note("Pinned core empty-slot consumeItem threw NullPointerException: " + emptySlotThrew
                    + "; callers must guard empty slots before invoking the void API.");

            // Actual production ticker absorbs the eight remaining items.
            sfBarrel.getBlockTicker().tick(block, sfBarrel, data);
            check.that(menu.getItemInSlot(19) == null
                            && barrel.visibleContents(block).safe()
                            && barrel.visibleContents(block).amount() == 8L,
                    "production barrel absorbs exactly the eight remaining physical items");
            ItemStack output = menu.getItemInSlot(24);
            check.that(output != null && output.getAmount() == 8 && before.isSimilar(output),
                    "production barrel output preserves original rich item identity");
            check.that(output != null && "original-owner".equals(output.getItemMeta()
                            .getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING)),
                    "barrel output retains typed owner PDC after real input consumption");
            return check;
        });
    }

    /**
     * Virtual consume hooks describe consumption, not physical storage movement.
     * Prove the hook still operates through the real core menu, then require
     * first registration, partial deposits and single buffered withdrawals to
     * preserve exact physical item metadata without invoking that hook.
     */
    private CompletableFuture<Check> barrelNativeVirtualReplacement() {
        return owner(() -> {
            Check check = new Check();
            List<Map<String, Object>> fixtures = new ArrayList<>();
            SlimefunItem sfBarrel = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            if (!(sfBarrel instanceof Barrel barrel)) {
                throw new IllegalStateException("Native virtual transfer barrel missing");
            }
            for (String variant : List.of("same_owner_noop", "different_owner_noop",
                    "same_owner_consume", "different_owner_consume")) {
                VirtualBarrelHandler handler = registerVirtualBarrelHandler(variant);
                ItemStack incoming = rich(Material.DIAMOND, 9, "virtual-barrel-" + variant);
                Slimefun.getItemDataService().setItemData(incoming, handler.id());
                var meta = incoming.getItemMeta();
                meta.getPersistentDataContainer().set(
                        handler.ownerKey(), PersistentDataType.STRING, "original-owner");
                incoming.setItemMeta(meta);
                ItemStack template = incoming.clone();
                template.setAmount(1);
                byte[] originalBytes = incoming.serializeAsBytes();
                check.that(Slimefun.getItemStackService().isVirtualItem(incoming),
                        variant + ": native core resolves the registered virtual handler");

                VirtualBarrelMenu registration = virtualBarrelMenu(sfBarrel);
                barrel.setStored(registration.block(), 0);
                registration.menu().replaceExistingItem(19, incoming.clone());
                registration.menu().consumeItem(19, 5);
                ItemStack control = incoming.clone();
                if (variant.endsWith("consume")) control.setAmount(4);
                if (variant.startsWith("different")) {
                    var controlMeta = control.getItemMeta();
                    controlMeta.getPersistentDataContainer().set(
                            handler.ownerKey(), PersistentDataType.STRING, "different-owner");
                    control.setItemMeta(controlMeta);
                }
                check.that(handler.calls().get() == 1 && handler.requested().get() == 5,
                        variant + ": direct native BlockMenu consumption invokes the real handler once");
                check.that(Arrays.equals(control.serializeAsBytes(),
                                registration.menu().getItemInSlot(19).serializeAsBytes()),
                        variant + ": direct core control keeps its precise virtual replacement semantics");
                handler.calls().set(0);
                handler.requested().set(0);
                registration.menu().replaceExistingItem(19, incoming.clone());
                sfBarrel.getBlockTicker().tick(registration.block(), sfBarrel, registration.data());
                ItemStack[] registrationExpected = {null, null, incoming.clone(), null, Utils.keyItem(template)};
                check.that(handler.calls().get() == 0,
                        variant + ": first barrel registration never invokes the virtual consumer");
                checkBarrelPhysicalSlots(check, registrationExpected, registration.menu(),
                        variant + " registration");
                check.that(barrel.getStored(registration.block()) == 0
                                && barrel.visibleContents(registration.block()).safe()
                                && barrel.visibleContents(registration.block()).amount() == 9,
                        variant + ": all nine registered original items become exact physical output");
                rememberVirtualBarrel(fixtures, registration, variant, "registration", 0,
                        registrationExpected, incoming, null);

                VirtualBarrelMenu deposit = virtualBarrelMenu(sfBarrel);
                // This fixture measures storage conservation, not the existing
                // configured per-barrel overflow disposal policy. Persist the
                // explicit setting so the first restarted tick retains input.
                StorageCacheUtils.setData(deposit.block().getLocation(), "trash", "false");
                ItemStack full = incoming.clone();
                full.setAmount(64);
                deposit.menu().replaceExistingItem(31, Utils.keyItem(template));
                deposit.menu().replaceExistingItem(24, full.clone());
                deposit.menu().replaceExistingItem(25, full.clone());
                int capacity = barrel.getCapacity(deposit.block());
                barrel.setStored(deposit.block(), capacity - 5);
                deposit.menu().replaceExistingItem(19, incoming.clone());
                handler.calls().set(0);
                handler.requested().set(0);
                List<String> lockedDepositBefore = encodeItems(deposit.menu().getContents());
                deposit.menu().lock();
                try {
                    sfBarrel.getBlockTicker().tick(deposit.block(), sfBarrel, deposit.data());
                    check.that(lockedDepositBefore.equals(encodeItems(deposit.menu().getContents()))
                                    && barrel.getStored(deposit.block()) == capacity - 5
                                    && handler.calls().get() == 0,
                            variant + ": locked native ticker leaves every slot, count and virtual handler untouched");
                    checkVirtualBarrelDebitRefusal(check, barrel, deposit.menu(), incoming.clone(), 5,
                            variant + " locked debit");
                } finally {
                    deposit.menu().unlock();
                }
                ItemStack staleAmount = incoming.clone(); staleAmount.setAmount(8);
                checkVirtualBarrelDebitRefusal(check, barrel, deposit.menu(), staleAmount, 5,
                        variant + " stale quantity debit");
                ItemStack staleOwner = incoming.clone();
                var staleMeta = staleOwner.getItemMeta();
                staleMeta.getPersistentDataContainer().set(
                        handler.ownerKey(), PersistentDataType.STRING, "foreign-owner");
                staleOwner.setItemMeta(staleMeta);
                checkVirtualBarrelDebitRefusal(check, barrel, deposit.menu(), staleOwner, 5,
                        variant + " stale typed-owner debit");
                checkVirtualBarrelDebitRefusal(check, barrel, deposit.menu(), incoming.clone(), 0,
                        variant + " nonpositive debit");
                checkVirtualBarrelDebitRefusal(check, barrel, deposit.menu(), incoming.clone(), 10,
                        variant + " excessive debit");
                check.that(handler.calls().get() == 0 && barrel.getStored(deposit.block()) == capacity - 5,
                        variant + ": every refused physical debit leaves consumer and reserve untouched");
                sfBarrel.getBlockTicker().tick(deposit.block(), sfBarrel, deposit.data());
                ItemStack remainingFour = incoming.clone();
                remainingFour.setAmount(4);
                ItemStack[] depositExpected = {remainingFour, null, full.clone(), full.clone(), Utils.keyItem(template)};
                check.that(handler.calls().get() == 0,
                        variant + ": partial barrel deposit never invokes the virtual consumer");
                checkBarrelPhysicalSlots(check, depositExpected, deposit.menu(), variant + " partial deposit");
                check.that(barrel.getStored(deposit.block()) == capacity
                                && barrel.visibleContents(deposit.block()).safe()
                                && barrel.visibleContents(deposit.block()).amount() + countSlots(deposit.menu(), new int[] {19, 20})
                                        == (long) capacity + 132,
                        variant + ": exactly five physical items credit reserve and four remain, total conserved");
                rememberVirtualBarrel(fixtures, deposit, variant, "deposit", capacity,
                        depositExpected, incoming, null);

                VirtualBarrelMenu withdrawal = virtualBarrelMenu(sfBarrel);
                withdrawal.menu().replaceExistingItem(31, Utils.keyItem(template));
                withdrawal.menu().replaceExistingItem(25, incoming.clone());
                barrel.setStored(withdrawal.block(), 0);
                handler.calls().set(0);
                handler.requested().set(0);
                // Delegate to an actual native Bukkit inventory; only the Player
                // interface is represented by a fixture, not a connected client.
                org.bukkit.inventory.Inventory received = Bukkit.createInventory(null, 36);
                org.bukkit.inventory.PlayerInventory receivingInventory =
                    (org.bukkit.inventory.PlayerInventory) java.lang.reflect.Proxy.newProxyInstance(
                        org.bukkit.inventory.PlayerInventory.class.getClassLoader(),
                        new Class<?>[] {org.bukkit.inventory.PlayerInventory.class},
                        (proxy, method, arguments) -> {
                            if ("addItem".equals(method.getName())) {
                                return received.addItem((ItemStack[]) arguments[0]);
                            }
                            throw new UnsupportedOperationException(
                                    "Unexpected receiving inventory method: " + method.getName());
                        });
                org.bukkit.entity.Player receiver = (org.bukkit.entity.Player)
                    java.lang.reflect.Proxy.newProxyInstance(
                        org.bukkit.entity.Player.class.getClassLoader(),
                        new Class<?>[] {org.bukkit.entity.Player.class},
                        (proxy, method, arguments) -> {
                            if ("getInventory".equals(method.getName())) return receivingInventory;
                            throw new UnsupportedOperationException(
                                    "Unexpected receiver method: " + method.getName());
                        });
                List<String> lockedWithdrawalBefore = encodeItems(withdrawal.menu().getContents());
                withdrawal.menu().lock();
                try {
                    barrel.extract(receiver, withdrawal.menu(), withdrawal.block(),
                            new me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ClickAction(true, false));
                    check.that(lockedWithdrawalBefore.equals(encodeItems(withdrawal.menu().getContents()))
                                    && inventoryCount(received.getContents()) == 0
                                    && handler.calls().get() == 0 && barrel.getStored(withdrawal.block()) == 0,
                            variant + ": locked native withdrawal delivers nothing and leaves every source byte unchanged");
                } finally {
                    withdrawal.menu().unlock();
                }
                barrel.extract(receiver, withdrawal.menu(), withdrawal.block(),
                        new me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ClickAction(true, false));
                ItemStack remainingEight = incoming.clone();
                remainingEight.setAmount(8);
                ItemStack[] withdrawalExpected = {null, null, null, remainingEight, Utils.keyItem(template)};
                long delivered = Arrays.stream(received.getContents()).filter(java.util.Objects::nonNull)
                        .mapToLong(ItemStack::getAmount).sum();
                check.that(handler.calls().get() == 0,
                        variant + ": buffered withdrawal never invokes the virtual consumer");
                checkBarrelPhysicalSlots(check, withdrawalExpected, withdrawal.menu(), variant + " withdrawal");
                check.that(delivered == 1 && received.getItem(0) != null
                                && Arrays.equals(template.serializeAsBytes(), received.getItem(0).serializeAsBytes()),
                        variant + ": native destination receives exactly one original byte-exact item");
                check.that(barrel.getStored(withdrawal.block()) == 0
                                && countSlots(withdrawal.menu(), new int[] {19, 20, 24, 25}) + delivered == 9,
                        variant + ": eight buffered originals plus one delivered original conserve nine");
                check.that(Arrays.equals(originalBytes, incoming.serializeAsBytes()),
                        variant + ": all storage operations preserve the original source snapshot");
                rememberVirtualBarrel(fixtures, withdrawal, variant, "withdrawal", 0,
                        withdrawalExpected, incoming, received.getItem(0));
            }
            writeJson(getDataFolder().toPath().resolve("barrel-virtual-physical-restart-fixtures.json"), fixtures);
            return check;
        });
    }

    private static void checkVirtualBarrelDebitRefusal(Check check, Barrel barrel, BlockMenu menu,
                                                       ItemStack expected, int requested, String label) {
        List<String> before = encodeItems(menu.getContents());
        byte[] expectedBefore = expected.serializeAsBytes();
        try {
            Method debit = Barrel.class.getDeclaredMethod(
                    "debitPhysicalSlot", BlockMenu.class, int.class, ItemStack.class, int.class);
            debit.setAccessible(true);
            int result = (Integer) debit.invoke(barrel, menu, 19, expected, requested);
            check.that(result == -1 && before.equals(encodeItems(menu.getContents()))
                            && Arrays.equals(expectedBefore, expected.serializeAsBytes()),
                    label + ": rejects before mutation and preserves every native slot and caller snapshot");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Production physical debit refusal fixture unavailable", failure);
        }
    }

    private VirtualBarrelHandler registerVirtualBarrelHandler(String variant) {
        String id = "TEST_FLUFFY_BARREL_VIRTUAL_" + variant.toUpperCase(java.util.Locale.ROOT);
        NamespacedKey ownerKey = new NamespacedKey(this, "barrel_virtual_owner_fixture");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var requested = new java.util.concurrent.atomic.AtomicInteger();
        SlimefunItem virtualItem = new SlimefunItem(
                new ItemGroup(new NamespacedKey(this, "barrel_virtual_" + variant), new ItemStack(Material.BOOK)),
                new SlimefunItemStack(id, Material.DIAMOND, "Virtual owner fixture"),
                RecipeType.ENHANCED_CRAFTING_TABLE, new ItemStack[9]);
        virtualItem.addItemHandler(new VirtualItemHandler() {
            @Override
            public boolean isVirtualItem(ItemStack stack) {
                return stack != null && stack.getType() == Material.DIAMOND
                        && id.equals(Slimefun.getItemDataService().getItemData(stack).orElse(null));
            }
            @Override
            public ItemResult consume(ItemStack stack, int amount, boolean replaceConsumables, ConsumeContext context) {
                calls.incrementAndGet();
                requested.set(amount);
                ItemStack changed = stack.clone();
                if (variant.endsWith("consume")) changed.setAmount(stack.getAmount() - amount);
                if (variant.startsWith("different")) {
                    var meta = changed.getItemMeta();
                    meta.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, "different-owner");
                    changed.setItemMeta(meta);
                }
                return ItemResult.handled(changed);
            }
        });
        Slimefun.getRegistry().getSlimefunItemIds().put(id, virtualItem);
        return new VirtualBarrelHandler(id, ownerKey, calls, requested);
    }

    private VirtualBarrelMenu virtualBarrelMenu(SlimefunItem sfBarrel) {
        fixtureNumber++;
        Location location = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
        Chunk chunk = holdChunk(location);
        blocks.getChunkData(chunk);
        Block block = location.getBlock();
        block.setType(sfBarrel.getItem().getType(), false);
        SlimefunBlockData data = blocks.createBlock(location, sfBarrel.getId());
        BlockMenu menu = data.getBlockMenu();
        if (menu == null || !data.isDataLoaded()) throw new IllegalStateException("Native virtual barrel menu missing");
        return new VirtualBarrelMenu(block, data, menu);
    }

    private static void checkBarrelPhysicalSlots(Check check, ItemStack[] expected, BlockMenu menu, String label) {
        int[] slots = {19, 20, 24, 25, 31};
        for (int i = 0; i < slots.length; i++) {
            ItemStack actual = menu.getItemInSlot(slots[i]);
            check.that(empty(expected[i]) && empty(actual)
                            || expected[i] != null && actual != null
                                && Arrays.equals(expected[i].serializeAsBytes(), actual.serializeAsBytes()),
                    label + ": slot " + slots[i] + " has exact expected native bytes");
        }
    }

    private static void rememberVirtualBarrel(List<Map<String, Object>> fixtures, VirtualBarrelMenu barrel,
                                              String variant, String kind, int stored, ItemStack[] expected,
                                              ItemStack original, ItemStack delivered) {
        Map<String, Object> fixture = new LinkedHashMap<>();
        Location location = barrel.block().getLocation();
        fixture.put("x", location.getBlockX()); fixture.put("y", location.getBlockY()); fixture.put("z", location.getBlockZ());
        fixture.put("variant", variant); fixture.put("kind", kind); fixture.put("stored", stored);
        fixture.put("expected_slots", encodeItems(expected));
        fixture.put("observed_slots", encodeItems(new ItemStack[] {
                barrel.menu().getItemInSlot(19), barrel.menu().getItemInSlot(20), barrel.menu().getItemInSlot(24),
                barrel.menu().getItemInSlot(25), barrel.menu().getItemInSlot(31)}));
        fixture.put("original", Base64.getEncoder().encodeToString(original.serializeAsBytes()));
        fixture.put("delivered", delivered == null ? "" : Base64.getEncoder().encodeToString(delivered.serializeAsBytes()));
        fixtures.add(fixture);
    }

    private CompletableFuture<Void> readVirtualBarrelPhysicalTransfers() {
        final List<Map<String, Object>> fixtures;
        try {
            Type type = new TypeToken<List<Map<String, Object>>>() {}.getType();
            fixtures = JSON.fromJson(Files.readString(getDataFolder().toPath()
                    .resolve("barrel-virtual-physical-restart-fixtures.json")), type);
        } catch (IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        if (fixtures == null || fixtures.size() != 12)
            return CompletableFuture.failedFuture(new IllegalStateException("Missing virtual physical transfer restart fixtures"));
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Map<String, Object> fixture : fixtures) {
            chain = chain.thenCompose(v -> ownerCompose(() -> {
                String variant = (String) fixture.get("variant");
                String kind = (String) fixture.get("kind");
                VirtualBarrelHandler handler = registerVirtualBarrelHandler(variant);
                Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                        ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                holdChunk(location);
                SlimefunBlockData data = blocks.getBlockData(location);
                if (data == null) throw new IllegalStateException("Virtual physical barrel absent after restart");
                if (!data.isDataLoaded()) blocks.loadBlockData(data);
                return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                        .thenCompose(ready -> owner(() -> {
                            SlimefunItem sfBarrel = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
                            if (!(sfBarrel instanceof Barrel barrel))
                                throw new IllegalStateException("Restart virtual physical barrel unavailable");
                            BlockMenu menu = data.getBlockMenu();
                            Block block = location.getBlock();
                            ItemStack original = ItemStack.deserializeBytes(Base64.getDecoder().decode((String) fixture.get("original")));
                            ItemStack[] expected = decodeItems(fixture.get("expected_slots"));
                            int stored = ((Number) fixture.get("stored")).intValue();
                            Check check = new Check();
                            check.that(Slimefun.getItemStackService().isVirtualItem(original),
                                    "Restart fixture still resolves its registered virtual handler");
                            check.that("SMALL_FLUFFY_BARREL".equals(data.getSfId())
                                            && barrel.getStored(block) == stored,
                                    "Physical transfer registration and exact reserve survive separate JVM");
                            if (kind.equals("deposit")) {
                                check.that("false".equals(StorageCacheUtils.getData(location, "trash")),
                                        "Conservation fixture explicitly retains disabled overflow disposal after restart");
                            }
                            checkBarrelPhysicalSlots(check, expected, menu, "restart " + kind + " " + variant);
                            sfBarrel.getBlockTicker().tick(block, sfBarrel, data);
                            check.that(handler.calls().get() == 0 && barrel.getStored(block) == stored,
                                    "First restarted ticker never consumes virtual contents or changes saved reserve");
                            checkBarrelPhysicalSlots(check, expected, menu, "restart tick " + kind + " " + variant);
                            if (kind.equals("withdrawal")) {
                                // This is the serialized receipt from the native receiving
                                // inventory, not proof of a connected player's persistence.
                                ItemStack delivered = ItemStack.deserializeBytes(Base64.getDecoder().decode((String) fixture.get("delivered")));
                                ItemStack one = original.clone(); one.setAmount(1);
                                check.that(Arrays.equals(one.serializeAsBytes(), delivered.serializeAsBytes())
                                                && countSlots(menu, new int[] {19, 20, 24, 25}) + delivered.getAmount() == 9,
                                        "Eight persisted source items plus exact prior delivery receipt conserve nine");
                            }
                            results.add(check.result("restart-barrel-virtual-" + kind + "-" + variant));
                            return (Void) null;
                        }));
            }));
        }
        return chain;
    }

    private record VirtualBarrelHandler(String id, NamespacedKey ownerKey,
            java.util.concurrent.atomic.AtomicInteger calls, java.util.concurrent.atomic.AtomicInteger requested) {}
    private record VirtualBarrelMenu(Block block, SlimefunBlockData data, BlockMenu menu) {}

    private CompletableFuture<Check> barrelDisplayLifecycle() {
        return ownerCompose(() -> {
            Check check = new Check();
            fixtureNumber++;
            Location location = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
            Chunk chunk = holdChunk(location);
            blocks.getChunkData(chunk);
            SlimefunItem item = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
            if (!(item instanceof Barrel barrel) || !item.getBlockTicker().isSynchronized()) {
                throw new IllegalStateException("Real synchronized Fluffy Barrel ticker is unavailable");
            }

            Block block = location.getBlock();
            block.setType(item.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(location, item.getId());
            BlockMenu menu = data.getBlockMenu();
            if (menu == null || !data.isDataLoaded()) {
                throw new IllegalStateException("Registered barrel inventory was not loaded");
            }
            // Direct core createBlock() bypasses the normal player placement/menu initialization
            // callback. Reproduce the persisted "stored=0" that an ordinary empty barrel starts with.
            // Without it Barrel#getStored intentionally rejects the malformed fixture record.
            barrel.setStored(block, 0);

            item.getBlockTicker().tick(block, item, data);
            check.that(barrelDisplays(location).isEmpty(), "empty barrel has no native item display");
            check.that(barrel.getStored(block) == 0, "empty barrel reserve starts at zero");

            ItemStack diamonds = rich(Material.DIAMOND, 17, "barrel-first-item");
            int[] cargoInputs = menu.getPreset().getSlotsAccessedByItemTransport(
                    menu, ItemTransportFlow.INSERT, diamonds);
            check.that(Arrays.equals(cargoInputs, new int[] {19, 20}),
                    "native Cargo insertion exposes only the two input slots");
            check.that(menu.pushItem(diamonds.clone(), cargoInputs) == null,
                    "Cargo-facing insertion accepts the initial diamond payload");
            item.getBlockTicker().tick(block, item, data);
            check.that(barrelQuantity(barrel, block, menu) == 17L,
                "storage still conserves 17 diamonds while visual refresh is delayed");
            check.that(barrelDisplays(location).isEmpty(),
                "cosmetic display inspection stays deferred before the deadline");

            return delay(25).thenCompose(ignored -> ownerCompose(() -> {
                item.getBlockTicker().tick(block, item, data);
                List<ItemDisplay> displays = barrelDisplays(location);
                check.that(displays.size() == 1, "one native ItemDisplay is created after deadline");
                check.that(displays.size() == 1
                    && displays.getFirst().getItemStack().getType() == Material.DIAMOND,
                    "display represents the registered diamonds");
                check.that(barrelQuantity(barrel, block, menu) == 17L,
                    "display refresh does not create or consume storage items");
                ItemStack output = menu.getItemInSlot(24);
                check.that(output != null && output.getAmount() == 17
                    && diamonds.isSimilar(output), "physical output preserves rich item metadata");

                // Cargo input only: both output slots fill even with no output Cargo node.
                // The last 9 items MUST remain in the saved reserve (137 - 128).
                ItemStack extra = diamonds.clone();
                extra.setAmount(120);
                check.that(menu.pushItem(extra, cargoInputs) == null,
                        "Cargo-facing input accepts 120 additional items through both input slots");
                item.getBlockTicker().tick(block, item, data);
                check.that(barrelQuantity(barrel, block, menu) == 137L,
                        "input-only Cargo transfer preserves all 137 diamonds");
                check.that(barrel.getStored(block) == 9,
                        "full output buffers leave exactly 9 diamonds in the saved reserve");
                check.that(menu.getItemInSlot(24) != null && menu.getItemInSlot(24).getAmount() == 64
                        && menu.getItemInSlot(25) != null && menu.getItemInSlot(25).getAmount() == 64,
                        "both physical output buffers contain their full 64-item stacks");
                ItemStack status = menu.getItemInSlot(22);
                check.that(status != null && status.hasItemMeta()
                        && PlainTextComponentSerializer.plainText()
                                .serialize(status.getItemMeta().displayName()).contains("137 /"),
                        "GUI status shows saved reserve PLUS both buffered output stacks");

                // Removing physical output stacks must not delete the saved remainder.
                for (int slot : new int[] {24, 25}) menu.replaceExistingItem(slot, null);
                menu.markDirty();
                item.getBlockTicker().tick(block, item, data);
                check.that(barrelQuantity(barrel, block, menu) == 9L,
                        "draining both physical outputs preserves the 9 saved diamonds");
                check.that(menu.getItemInSlot(24) != null && menu.getItemInSlot(24).getAmount() == 9,
                        "remaining 9 diamonds can flow into the first output buffer");
                for (int slot : new int[] {24, 25}) menu.replaceExistingItem(slot, null);
                menu.markDirty();
                item.getBlockTicker().tick(block, item, data);
                check.that(barrelQuantity(barrel, block, menu) == 0L,
                        "draining output and remaining reserve empties the barrel without loss");

                return delay(25).thenCompose(done -> ownerCompose(() -> {
                    item.getBlockTicker().tick(block, item, data);
                    check.that(barrelDisplays(location).isEmpty(),
                        "empty barrel removes stale cosmetic ItemDisplay after deadline");

                    ItemStack emeralds = rich(Material.EMERALD, 9, "barrel-new-item");
                    menu.replaceExistingItem(19, emeralds.clone());
                    item.getBlockTicker().tick(block, item, data);
                    check.that(barrelQuantity(barrel, block, menu) == 9L,
                        "new item registration conserves nine physical emeralds");

                    return delay(25).thenCompose(finish -> ownerCompose(() -> {
                        item.getBlockTicker().tick(block, item, data);
                        List<ItemDisplay> updatedDisplays = barrelDisplays(location);
                        check.that(updatedDisplays.size() == 1
                            && updatedDisplays.getFirst().getItemStack().getType() == Material.EMERALD,
                            "reassigned barrel display updates to the new item");
                        check.that(barrelQuantity(barrel, block, menu) == 9L,
                            "second visual refresh never changes real storage quantities");

                        // Simulate an external plugin removing the cosmetic entity, not the
                        // barrel's real inventory or persistent registered item identity.
                        if (updatedDisplays.size() == 1) {
                            updatedDisplays.getFirst().remove();
                        }
                        check.that(barrelDisplays(location).isEmpty(),
                            "external display deletion removes only the cosmetic entity");
                        item.getBlockTicker().tick(block, item, data);
                        check.that(barrelDisplays(location).isEmpty(),
                            "missing display is not recreated before its next cosmetic deadline");

                        return delay(25).thenCompose(recheck -> owner(() -> {
                            item.getBlockTicker().tick(block, item, data);
                            List<ItemDisplay> repaired = barrelDisplays(location);
                            check.that(repaired.size() == 1
                                && repaired.getFirst().getItemStack().getType() == Material.EMERALD,
                                "externally removed display self-heals at the next refresh deadline");
                            check.that(barrelQuantity(barrel, block, menu) == 9L,
                                "icon self-healing does not alter stored item quantities");

                            // A corrupted saved counter must never turn into a
                            // fresh empty barrel or consume incoming Cargo items.
                            ItemStack blocked = emeralds.clone();
                            blocked.setAmount(4);
                            barrel.setStored(block, -1);
                            check.that(menu.pushItem(blocked.clone(),
                                    menu.getPreset().getSlotsAccessedByItemTransport(
                                            menu, ItemTransportFlow.INSERT, blocked)) == null,
                                    "Cargo can physically stage an item despite corrupt saved data");
                            item.getBlockTicker().tick(block, item, data);
                            check.that(barrel.getStored(block) == -1,
                                    "invalid saved counter is never reset by the ticker");
                            check.that(menu.getItemInSlot(19) != null
                                    && menu.getItemInSlot(19).getAmount() == 4,
                                    "ticker does not consume Cargo input when saved counter is corrupt");
                            check.that(!barrel.visibleContents(block).safe(),
                                    "corrupt saved counter is visibly classified unsafe");
                            menu.replaceExistingItem(19, null);
                            barrel.setStored(block, 0);
                            BarrelDisplayManager.remove(block);
                            check.that(barrelDisplays(location).isEmpty(),
                                "explicit display removal leaves no orphaned icon");
                            return check;
                        }));
                    }));
                }));
            }));
        });
    }

    private List<ItemDisplay> barrelDisplays(Location location) {
        return world.getNearbyEntities(location.clone().add(0.5, 0.5, 0.5), 1.25, 1.25, 1.25)
            .stream().filter(ItemDisplay.class::isInstance).map(ItemDisplay.class::cast).toList();
    }

    private static long barrelQuantity(Barrel barrel, Block block, BlockMenu menu) {
        long stored = barrel.getStored(block);
        for (int slot : new int[] {19, 20, 24, 25}) {
            ItemStack stack = menu.getItemInSlot(slot);
            if (!empty(stack)) stored += stack.getAmount();
        }
        return stored;
    }

    private CompletableFuture<Check> normal(boolean loader) {
        return normal(loader, false);
    }

    private CompletableFuture<Check> normal(boolean loader, boolean legacy) {
        ItemStack payload = rich(Material.DIAMOND, 17, loader ? "loader-control" : "unloader-control");
        ItemStack occupied = rich(Material.GOLD_INGOT, 3, "occupied-prefix");
        ItemStack spare = rich(Material.IRON_INGOT, 5, "unchosen-stack");
        ItemStack excluded = rich(Material.SHULKER_BOX, 1, "ordinary-excluded-input");
        return bag(loader ? new ItemStack[] {occupied} : new ItemStack[] {null, payload, spare}, legacy).thenCompose(a -> ownerCompose(() -> {
            Machine m = machine(loader);
            m.menu.replaceExistingItem(loader ? 45 : 0, a.item.clone());
            if (loader) {
                m.menu.replaceExistingItem(10, excluded.clone());
                m.menu.replaceExistingItem(11, payload.clone());
                m.menu.replaceExistingItem(12, spare.clone());
            }
            m.energy.setCharge(m.location, 32L);
            return gated(m, 1, () -> CompletableFuture.completedFuture(null)).thenCompose(ignored -> ownerCompose(() -> {
                Check check = new Check();
                if (loader) {
                    check.item(excluded, m.menu.getItemInSlot(10), "earlier prohibited input is retained");
                    check.that(empty(m.menu.getItemInSlot(11)), "first eligible input cleared after valid Loader transfer");
                    check.item(spare, m.menu.getItemInSlot(12), "second eligible stack waits for another tick");
                    check.item(occupied, a.backpack.getInventory().getItem(0), "already occupied backpack slot retained");
                    check.item(payload, a.backpack.getInventory().getItem(1), "exact payload enters first empty backpack slot");
                } else {
                    check.that(empty(a.backpack.getInventory().getItem(0)), "earlier empty backpack slot retained");
                    check.that(empty(a.backpack.getInventory().getItem(1)), "first occupied backpack source cleared after valid Unloader transfer");
                    check.item(spare, a.backpack.getInventory().getItem(2), "second occupied stack waits for another tick");
                    check.item(payload, m.menu.getItemInSlot(UNLOADER_OUTPUTS[0]), "exact payload in first output");
                    check.that(outputCount(m) == payload.getAmount(), "one stack is transferred per tick");
                }
                check.that(m.energy.getChargeLong(m.location) == 16, "one valid transfer consumes exactly16 energy");
                check.item(a.item, m.menu.getItemInSlot(loader ? 45 : 0), "physical backpack identity retained");
                return waitUntil(() -> profiles.getPendingBackpackSaveChainCount() == 0, 120)
                        .thenCompose(v -> blocks.saveBlockInventoryAsync(m.data))
                        .thenCompose(v -> owner(() -> {
                            check.that(profiles.getUncertainBackpackBaselineCount() == 0, "production backpack save completed without uncertainty");
                            remember(m, a, legacy);
                            return check;
                        }));
            }));
        }));
    }

    private CompletableFuture<Check> routing(boolean loader, String kind) {
        ItemStack[] contents = new ItemStack[kind.equals("full") ? 9 : 0];
        for (int i = 0; i < contents.length; i++) contents[i] = new ItemStack(Material.STONE, 64);
        return bag(contents).thenCompose(a -> ownerCompose(() -> {
            Machine m = machine(loader);
            ItemStack physical = kind.equals("unbound")
                    ? nativeCopy(SlimefunItem.getById("SMALL_BACKPACK").getItem()) : a.item.clone();
            boolean full = kind.equals("full");
            ItemStack payload = rich(Material.COPPER_INGOT, 7, "routing-input");
            int source = loader ? (full ? 45 : 10) : 0;
            int target = loader ? (kind.equals("bound") ? 45 : 53) : UNLOADER_OUTPUTS[0];
            m.menu.replaceExistingItem(source, physical.clone());
            if (full) m.menu.replaceExistingItem(10, payload.clone());
            return gated(m, 1, () -> CompletableFuture.completedFuture(null), kind.equals("full") || kind.equals("empty")).thenCompose(v -> owner(() -> {
                Check check = new Check();
                check.that(empty(m.menu.getItemInSlot(source)), "routed backpack leaves source slot");
                check.item(physical, m.menu.getItemInSlot(target), "physical backpack identity and metadata survive routing");
                check.items(copy(contents.length == 0 ? new ItemStack[9] : contents), a.backpack.getInventory().getContents(), "routing does not mutate backing inventory");
                if (full) check.item(payload, m.menu.getItemInSlot(10), "full backpack leaves Loader payload in source");
                check.that(m.energy.getChargeLong(m.location) == 16, "routing consumes no transfer energy");
                return check;
            }));
        }));
    }

    private CompletableFuture<Check> backpackSwap(boolean loader) {
        ItemStack payload = rich(Material.EMERALD, 13, "swap-" + loader);
        ItemStack recovery = rich(Material.QUARTZ, 7, "swap-recovery");
        return bag(loader ? new ItemStack[0] : new ItemStack[] {payload}).thenCompose(a ->
                bag(loader ? new ItemStack[0] : new ItemStack[] {recovery}).thenCompose(b -> ownerCompose(() -> {
                    Machine m = machine(loader);
                    m.menu.replaceExistingItem(loader ? 45 : 0, a.item.clone());
                    if (loader) m.menu.replaceExistingItem(10, payload.clone());
                    ItemStack[] aBefore = copy(a.backpack.getInventory().getContents());
                    ItemStack[] bBefore = copy(b.backpack.getInventory().getContents());
                    Object aSavedBefore = a.backpack.getSnapshot();
                    Object bSavedBefore = b.backpack.getSnapshot();
                    return gated(m, 1, () -> {
                        m.menu.replaceExistingItem(loader ? 45 : 0, b.item.clone());
                        return CompletableFuture.completedFuture(null);
                    }).thenCompose(v -> ownerCompose(() -> {
                        Check check = new Check();
                        check.items(aBefore, a.backpack.getInventory().getContents(), "removed backpack A is unchanged");
                        check.items(bBefore, b.backpack.getInventory().getContents(), "replacement backpack B is unchanged");
                        check.that(aSavedBefore == a.backpack.getSnapshot() && bSavedBefore == b.backpack.getSnapshot(), "cancelled callback acknowledges no backpack save");
                        check.item(b.item, m.menu.getItemInSlot(loader ? 45 : 0), "replacement backpack remains installed");
                        if (loader) check.item(payload, m.menu.getItemInSlot(10), "Loader input retained");
                        else check.that(outputCount(m) == 0, "Unloader output retained");
                        check.that(m.energy.getChargeLong(m.location) == 16, "stale callback consumes no energy");
                        return gated(m, 1, () -> CompletableFuture.completedFuture(null)).thenCompose(done -> owner(() -> {
                            if (loader) {
                                check.item(payload, b.backpack.getInventory().getItem(0), "next valid tick transfers into replacement backpack B");
                                check.that(empty(m.menu.getItemInSlot(10)), "next valid Loader tick clears input");
                            } else {
                                check.item(recovery, m.menu.getItemInSlot(UNLOADER_OUTPUTS[0]), "next valid tick transfers from replacement backpack B");
                                check.that(empty(b.backpack.getInventory().getItem(0)), "next valid Unloader tick clears B source");
                            }
                            check.items(aBefore, a.backpack.getInventory().getContents(), "removed backpack A remains unchanged after recovery");
                            check.that(m.energy.getChargeLong(m.location) == 0, "recovery uses the retained energy allowance");
                            return check;
                        }));
                    }));
                })));
    }

    private CompletableFuture<Check> forbiddenInput(boolean backpackInput) {
        return bag(new ItemStack[0]).thenCompose(a -> bag(new ItemStack[0]).thenCompose(b -> ownerCompose(() -> {
            Machine m = machine(true);
            m.menu.replaceExistingItem(45, a.item.clone());
            m.menu.replaceExistingItem(10, new ItemStack(Material.COBBLESTONE, 5));
            ItemStack forbidden = backpackInput ? b.item.clone() : rich(Material.SHULKER_BOX, 1, "forbidden-shulker");
            Object savedBefore = a.backpack.getSnapshot();
            return gated(m, 1, () -> {
                m.menu.replaceExistingItem(10, forbidden.clone());
                return CompletableFuture.completedFuture(null);
            }).thenCompose(v -> ownerCompose(() -> {
                Check check = new Check();
                check.item(forbidden, m.menu.getItemInSlot(10), "changed prohibited input remains in machine");
                check.that(inventoryCount(a.backpack.getInventory().getContents()) == 0, "prohibited input was not nested");
                check.that(savedBefore == a.backpack.getSnapshot(), "prohibited-input callback acknowledges no backpack save");
                check.that(m.energy.getChargeLong(m.location) == 16, "rejected input consumes no energy");
                ItemStack recovery = rich(Material.COPPER_INGOT, 5, "input-recovery");
                m.menu.replaceExistingItem(10, recovery.clone());
                return gated(m, 1, () -> CompletableFuture.completedFuture(null)).thenCompose(done -> owner(() -> {
                    check.item(recovery, a.backpack.getInventory().getItem(0), "next valid tick accepts ordinary replacement input");
                    check.that(empty(m.menu.getItemInSlot(10)), "recovery input leaves machine");
                    check.that(m.energy.getChargeLong(m.location) == 0, "valid recovery consumes the retained16 energy");
                    return check;
                }));
            }));
        })));
    }

    private CompletableFuture<Check> energyBudget() {
        ItemStack first = rich(Material.DIAMOND, 11, "budget-first");
        ItemStack second = rich(Material.GOLD_INGOT, 19, "budget-second");
        return bag(new ItemStack[] {first, second}).thenCompose(a -> ownerCompose(() -> {
            Machine m = machine(false);
            m.menu.replaceExistingItem(0, a.item.clone());
            return gated(m, 2, () -> CompletableFuture.completedFuture(null)).thenCompose(v -> owner(() -> {
                Check check = new Check();
                check.item(first, m.menu.getItemInSlot(UNLOADER_OUTPUTS[0]), "first stack transferred");
                check.item(second, a.backpack.getInventory().getItem(1), "second stack remains without another energy allowance");
                check.that(outputCount(m) == first.getAmount(), "only one stack transferred");
                check.that(m.energy.getChargeLong(m.location) == 0, "exact16-energy allowance consumed");
                return check;
            }));
        }));
    }

    private CompletableFuture<Check> outputFilled(boolean emptyBackpack) {
        ItemStack payload = rich(Material.IRON_INGOT, 9, "blocked-output");
        return bag(emptyBackpack ? new ItemStack[0] : new ItemStack[] {payload}).thenCompose(a -> ownerCompose(() -> {
            Machine m = machine(false);
            m.menu.replaceExistingItem(0, a.item.clone());
            ItemStack[] before = copy(a.backpack.getInventory().getContents());
            Object savedBefore = a.backpack.getSnapshot();
            return gated(m, 1, () -> {
                for (int slot : UNLOADER_OUTPUTS) m.menu.replaceExistingItem(slot, new ItemStack(Material.STONE, 64));
                return CompletableFuture.completedFuture(null);
            }).thenCompose(v -> owner(() -> {
                Check check = new Check();
                check.item(a.item, m.menu.getItemInSlot(0), "input backpack retained when all output slots become full");
                check.items(before, a.backpack.getInventory().getContents(), "backpack contents retained");
                check.that(savedBefore == a.backpack.getSnapshot(), "blocked output acknowledges no backpack save");
                check.that(outputCount(m) == UNLOADER_OUTPUTS.length * 64, "full output inventory retained");
                check.that(m.energy.getChargeLong(m.location) == 16, "blocked output consumes no energy");
                return check;
            }));
        }));
    }

    private CompletableFuture<Check> invalidatedBackpack() {
        ItemStack payload = rich(Material.LAPIS_LAZULI, 23, "invalidated-instance");
        return bag(new ItemStack[] {payload}).thenCompose(a -> ownerCompose(() -> {
            Machine m = machine(false);
            m.menu.replaceExistingItem(0, a.item.clone());
            Object savedBefore = a.backpack.getSnapshot();
            return gated(m, 1, () -> {
                // Fixture writes have finished. This is the real core disconnect/cache
                // path, not a hand-set invalid flag or a fabricated backpack class.
                profiles.invalidateCacheAfterBackpackPersistence(a.backpack.getOwner().getUniqueId().toString());
                if (!a.backpack.isInvalid()) throw new IllegalStateException("Fixture cache invalidation did not complete");
                return CompletableFuture.completedFuture(null);
            }).thenCompose(v -> ownerCompose(() -> {
                Check check = new Check();
                check.item(payload, a.backpack.getInventory().getItem(0), "invalidated instance is not mutated");
                check.that(savedBefore == a.backpack.getSnapshot(), "invalidated callback acknowledges no backpack save");
                check.that(outputCount(m) == 0, "invalidated callback creates no output");
                check.that(m.energy.getChargeLong(m.location) == 16, "invalidated callback consumes no energy");
                return waitUntil(() -> profiles.getPendingBackpackSaveChainCount() == 0, 120)
                        .thenCompose(done -> profiles.getBackpackAsync(a.backpack.getUniqueId().toString()))
                        .thenCompose(authoritative -> ownerCompose(() -> {
                            if (authoritative == null || authoritative.isInvalid() || authoritative == a.backpack)
                                throw new IllegalStateException("Invalidated backpack did not reload authoritatively");
                            check.item(payload, authoritative.getInventory().getItem(0), "authoritative reload preserves saved payload");
                            return gated(m, 1, () -> CompletableFuture.completedFuture(null)).thenCompose(done -> owner(() -> {
                                check.that(empty(authoritative.getInventory().getItem(0)), "next valid tick clears authoritative source");
                                check.item(payload, m.menu.getItemInSlot(UNLOADER_OUTPUTS[0]), "next valid tick uses reloaded backpack");
                                check.that(m.energy.getChargeLong(m.location) == 0, "authoritative transfer consumes retained energy");
                                check.item(payload, a.backpack.getInventory().getItem(0), "detached invalid instance remains untouched");
                                return check;
                            }));
                        }));
            }));
        }));
    }

    private CompletableFuture<Check> removedMachine() {
        ItemStack payload = rich(Material.REDSTONE, 29, "removed-machine");
        return bag(new ItemStack[] {payload}).thenCompose(a -> ownerCompose(() -> {
            Machine m = machine(false);
            m.menu.replaceExistingItem(0, a.item.clone());
            return gated(m, 1, () -> {
                blocks.removeBlock(m.location);
                m.block.setType(Material.AIR, false);
                if (!m.menu.locked()) throw new IllegalStateException("Core removal did not lock old menu");
                return CompletableFuture.completedFuture(null);
            }).thenCompose(v -> owner(() -> {
                Check check = new Check();
                check.item(payload, a.backpack.getInventory().getItem(0), "removal retains source backpack contents");
                check.that(outputCount(m) == 0, "removed menu has no new output");
                check.that(StorageCacheUtils.getBlock(m.location) == null, "removed block data stays absent");
                check.note("Uses actual core removal/locking, not a connected-player BlockBreakEvent; runner checks task exceptions.");
                return check;
            }));
        }));
    }

    private CompletableFuture<Check> evictedMachine(boolean loader) {
        return evictedMachine(loader, false);
    }

    private CompletableFuture<Check> evictedMachine(boolean loader, boolean reloadBeforeRelease) {
        ItemStack payload = rich(Material.AMETHYST_SHARD, 31, "eviction-" + loader);
        return bag(loader ? new ItemStack[0] : new ItemStack[] {payload}).thenCompose(a -> ownerCompose(() -> {
            Machine m = machine(loader);
            m.menu.replaceExistingItem(loader ? 45 : 0, a.item.clone());
            if (loader) m.menu.replaceExistingItem(10, payload.clone());
            ItemStack[] before = copy(a.backpack.getInventory().getContents());
            Object savedBefore = a.backpack.getSnapshot();
            return blocks.saveBlockInventoryAsync(m.data).thenCompose(v -> ownerCompose(() -> gated(m, 1, () -> {
                int cx = m.location.getBlockX() >> 4;
                int cz = m.location.getBlockZ() >> 4;
                String chunkKey = LocationUtils.getChunkKey(m.location);
                if (blocks.getAllLoadedChunkData().stream().noneMatch(c -> c.getKey().equals(chunkKey)))
                    throw new IllegalStateException("Fixture chunk cache was absent before unload: " + chunkKey);
                world.removePluginChunkTicket(cx, cz, this);
                if (world.getPluginChunkTickets(cx, cz).contains(this))
                    throw new IllegalStateException("Fixture chunk ticket was not removed");
                world.unloadChunkRequest(cx, cz);
                return waitUntil(() -> !world.isChunkLoaded(cx, cz)
                        && blocks.getAllLoadedChunkData().stream().noneMatch(c -> c.getKey().equals(chunkKey)), 160)
                        .thenCompose(done -> reloadBeforeRelease ? ownerCompose(() -> reloadMenu(m)
                                .thenCompose(loaded -> owner(() -> {
                                    if (blocks.getBlockData(m.location).getBlockMenu() == m.menu)
                                        throw new IllegalStateException("Fixture reload did not replace the authoritative menu");
                                    return (Void) null;
                                }))) : CompletableFuture.completedFuture(null));
            }))).thenCompose(v -> ownerCompose(() -> {
                Check check = new Check();
                check.items(before, a.backpack.getInventory().getContents(), "callback after confirmed eviction leaves backpack unchanged");
                check.that(savedBefore == a.backpack.getSnapshot(), "evicted callback acknowledges no backpack save");
                return reloadMenu(m).thenCompose(ignored -> owner(() -> {
                    BlockMenu reloaded = blocks.getBlockData(m.location).getBlockMenu();
                    check.that(reloaded != m.menu, "reload exposes a distinct authoritative menu");
                    if (loader) check.item(payload, reloaded.getItemInSlot(10), "authoritative Loader source retained");
                    else check.that(countSlots(reloaded, UNLOADER_OUTPUTS) == 0, "authoritative Unloader output retained");
                    check.item(a.item, reloaded.getItemInSlot(loader ? 45 : 0), "backpack item identity survived eviction/reload");
                    check.that(m.energy.getChargeLong(m.location) == 16, "authoritative machine energy survives the cancelled callback");
                    check.note("Both actual world unload and controller-cache eviction were observed before callback release.");
                    if (reloadBeforeRelease) check.note("A distinct live menu at the same location was loaded before the stale callback was released.");
                    return check;
                }));
            }));
        }));
    }

    private CompletableFuture<Void> reloadMenu(Machine m) {
        holdChunk(m.location);
        return waitUntil(() -> {
            SlimefunBlockData live = blocks.getBlockData(m.location);
            if (live == null) return false;
            if (!live.isDataLoaded()) blocks.loadBlockData(live);
            return live.getBlockMenu() != null;
        }, 120);
    }

    private CompletableFuture<Void> gated(Machine machine, int ticks, Supplier<CompletableFuture<Void>> mutation) {
        return gated(machine, ticks, mutation, true);
    }

    private CompletableFuture<Void> gated(Machine machine, int ticks, Supplier<CompletableFuture<Void>> mutation,
            boolean expectsCallback) {
        boolean firstTick = firstTickLocations.add(machine.data.getKey());
        Gate gate = new Gate();
        gates.add(gate);
        profiles.getCallbackExecutor().execute(() -> {
            gate.entered.complete(null);
            gate.release.orTimeout(30, TimeUnit.SECONDS).join();
        });
        return gate.entered.thenCompose(v -> ownerCompose(() -> {
            if (firstTick && (!world.isChunkLoaded(machine.location.getBlockX() >> 4, machine.location.getBlockZ() >> 4)
                    || !machine.data.isDataLoaded() || machine.data.isPendingRemove()
                    || StorageCacheUtils.getMenu(machine.location) != machine.menu
                    || machine.energy.getChargeLong(machine.location) < 16))
                throw new IllegalStateException("Initial machine fixture is not a live, loaded, charged authoritative menu");
            if (!(profiles.getCallbackExecutor() instanceof ThreadPoolExecutor callbackExecutor))
                throw new IllegalStateException("Cannot observe the actual core callback executor queue");
            int queuedBefore = callbackExecutor.getQueue().size();
            for (int i = 0; i < ticks; i++) machine.item.getBlockTicker().tick(machine.block, machine.item, machine.data);
            // A first operation that depends on a backpack must demonstrably reach
            // getAsync before we alter its input or lifecycle. Recovery ticks in
            // the negative control may legitimately be out of energy already.
            return (firstTick && expectsCallback
                    ? waitUntil(() -> callbackExecutor.getQueue().size() >= queuedBefore + ticks, 100)
                    : CompletableFuture.<Void>completedFuture(null)).thenCompose(done -> ownerCompose(mutation));
        })).whenComplete((v, failure) -> gate.release.complete(null))
                .thenCompose(v -> gate.release)
                .thenCompose(v -> {
                    CompletableFuture<Void> drained = new CompletableFuture<>();
                    profiles.getCallbackExecutor().execute(() -> drained.complete(null));
                    return drained;
                }).thenCompose(v -> delay(4))
                .thenCompose(v -> waitUntil(() -> profiles.getPendingBackpackSaveChainCount() == 0, 120));
    }

    private CompletableFuture<Bag> bag(ItemStack[] contents) {
        return bag(contents, false);
    }

    private CompletableFuture<Bag> bag(ItemStack[] contents, boolean legacy) {
        // This offline disposable server needs a named native OfflinePlayer: an
        // arbitrary UUID has no name and cannot satisfy the real profile schema.
        OfflinePlayer owner = Bukkit.getOfflinePlayer("Fluffy_" + UUID.randomUUID().toString().substring(0, 8));
        return profiles.getOrCreateProfileAsync(owner).thenCompose(profile -> ownerCompose(() -> {
            PlayerBackpack created = profiles.createBackpack(owner, "native-fixture", 1, 9);
            for (int i = 0; i < contents.length; i++) created.getInventory().setItem(i, contents[i] == null ? null : contents[i].clone());
            ItemStack item = nativeCopy(SlimefunItem.getById("SMALL_BACKPACK").getItem());
            PlayerBackpack.bindItem(item, created);
            ItemStack bound = nativeCopy(item);
            return profiles.saveBackpackInventoryAsync(created)
                    .thenCompose(v -> waitUntil(() -> profiles.getPendingWriteTaskCount() == 0, 120))
                    .thenCompose(v -> profiles.getBackpackAsync(created.getUniqueId().toString()))
                    .thenCompose(canonical -> owner(() -> {
                        if (canonical == null || canonical.isInvalid()) throw new IllegalStateException("Backpack fixture did not load");
                        if (!Arrays.equals(created.getInventory().getContents(), canonical.getInventory().getContents()))
                            throw new IllegalStateException("Fixture seed did not persist exactly");
                        if (!legacy) return new Bag(canonical, bound);
                        ItemStack legacyItem = nativeCopy(SlimefunItem.getById("SMALL_BACKPACK").getItem());
                        var meta = legacyItem.getItemMeta();
                        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
                        lore.add(LegacyComponentSerializer.legacySection().deserialize("\u00a77ID: " + owner.getUniqueId() + "#1"));
                        meta.lore(lore);
                        legacyItem.setItemMeta(meta);
                        if (PlayerBackpack.getBackpackUUID(meta).isPresent()
                                || !PlayerBackpack.getLegacyBackpackIdentity(meta).isPresent())
                            throw new IllegalStateException("Legacy lore fixture is not lore-only");
                        return new Bag(canonical, nativeCopy(legacyItem));
                    }));
        }));
    }

    private Machine machine(boolean loader) {
        fixtureNumber++;
        // Leave eight chunks between fixtures so another fixture's real plugin
        // region ticket cannot keep an eviction target loaded through its neighbors.
        Location location = new Location(world, 1536 + fixtureNumber * 128, 64, 1536);
        Chunk chunk = holdChunk(location);
        blocks.getChunkData(chunk);
        SlimefunItem item = SlimefunItem.getById(loader ? "BACKPACK_LOADER" : "BACKPACK_UNLOADER");
        if (loader && !(item instanceof BackpackLoader) || !loader && !(item instanceof BackpackUnloader))
            throw new IllegalStateException("Actual production machine registration unavailable");
        Block block = location.getBlock();
        block.setType(item.getItem().getType(), false);
        SlimefunBlockData data = blocks.createBlock(location, item.getId());
        BlockMenu menu = data.getBlockMenu();
        if (menu == null || !data.isDataLoaded()) throw new IllegalStateException("Machine fixture menu unavailable");
        EnergyNetComponent energy = (EnergyNetComponent) item;
        energy.setCharge(location, 16L);
        if (energy.getChargeLong(location) != 16)
            throw new IllegalStateException("Fixture energy did not initialize to16");
        return new Machine(item, energy, block, location, data, menu, loader);
    }

    private Chunk holdChunk(Location location) {
        Chunk chunk = world.getChunkAt(location.getBlockX() >> 4, location.getBlockZ() >> 4);
        chunk.addPluginChunkTicket(this);
        if (!chunk.getPluginChunkTickets().contains(this))
            throw new IllegalStateException("Could not hold the native fixture chunk loaded");
        return chunk;
    }

    /** Independently reopen the actual furnace blocks, Slimefun records and decoration UUIDs. */
    private CompletableFuture<Void> readFoundryIgnition() {
        final List<Map<String, Object>> fixtures;
        try {
            Type type = new TypeToken<List<Map<String, Object>>>() {}.getType();
            fixtures = JSON.fromJson(Files.readString(getDataFolder().toPath()
                    .resolve("foundry-ignition-restart-fixtures.json")), type);
        } catch (Exception failure) {
            return CompletableFuture.failedFuture(new IllegalStateException("Missing Foundry ignition restart fixtures", failure));
        }
        if (fixtures == null || fixtures.size() != 5) {
            return CompletableFuture.failedFuture(new IllegalStateException("Expected all five Foundry ignition controls"));
        }
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Map<String, Object> fixture : fixtures) {
            chain = chain.thenCompose(v -> ownerCompose(() -> {
                Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                        ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                Chunk chunk = holdChunk(location);
                blocks.getChunkData(chunk);
                SlimefunBlockData data = blocks.getBlockData(location);
                if (data == null) throw new IllegalStateException("Foundry Slimefun record missing after restart");
                return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 200).thenCompose(w -> owner(() -> {
                    Check check = new Check();
                    String mode = (String) fixture.get("mode");
                    boolean expectedSuccess = Boolean.TRUE.equals(fixture.get("expected_success"));
                    Block block = location.getBlock();
                    String standId = data.getData("stand");
                    check.that("SUPERHEATED_FURNACE".equals(data.getSfId()) && "true".equals(data.getData("accessible")),
                            mode + ": original registered furnace identity and access state survive restart");
                    check.that(block.getType().name().equals(fixture.get("furnace_type")),
                            mode + ": exact successful or callback-owned block type survives restart");
                    check.that(java.util.Objects.equals(fixture.get("stand_id"), standId)
                                    && java.util.Objects.equals(fixture.get("ignited"), data.getData("ignited")),
                            mode + ": ignition state and exact saved decoration identifier survive restart");
                    org.bukkit.entity.Entity foreign = Bukkit.getEntity(java.util.UUID.fromString((String) fixture.get("foreign_id")));
                    check.that(foreign instanceof org.bukkit.entity.ArmorStand && foreign.isValid()
                                    && Component.text("foundry-foreign-sentinel").equals(foreign.customName()),
                            mode + ": unrelated native entity survives save and restart");
                    for (Object id : (List<?>) fixture.get("attempt_ids")) {
                        org.bukkit.entity.Entity attempt = Bukkit.getEntity(java.util.UUID.fromString((String) id));
                        boolean shouldExist = expectedSuccess && !mode.equals("cancelled");
                        check.that(shouldExist ? attempt instanceof org.bukkit.entity.ArmorStand && attempt.isValid()
                                        && id.equals(standId) : attempt == null || !attempt.isValid(),
                                mode + ": only successful attempt-owned decoration persists; aborted/cancelled attempts never resurrect");
                    }
                    if (expectedSuccess) {
                        check.that("true".equals(data.getData("ignited")) && block.getState() instanceof org.bukkit.block.Furnace furnace
                                        && furnace.getBurnTime() > 0 && furnace.getBurnTime() <= (short) 1000000,
                                mode + ": functional ignition and positive remaining burn persist across a fresh JVM");
                    } else {
                        check.that(data.getData("ignited") == null && standId == null,
                                mode + ": failed attempt never becomes an ignited furnace on restart");
                        if (block.getState() instanceof org.bukkit.block.Furnace furnace)
                            check.that(furnace.getBurnTime() == 0, mode + ": aborted furnace retains zero burn");
                    }
                    check.that(fixture.get("expected_inventory").equals(fixture.get("inventory_after")),
                            mode + ": retained native byte receipt matches the exact seed hand conservation contract");
                    check.note("Inventory receipt is a synthetic native-storage fixture, not persisted connected-player inventory.");
                    results.add(check.result("restart-foundry-ignition-" + mode));
                    return (Void) null;
                }));
            }));
        }
        return chain;
    }

    private CompletableFuture<Void> readChecks() {
        Type type = new TypeToken<List<Map<String, Object>>>() {}.getType();
        final List<Map<String, Object>> fixtures;
        try {
            fixtures = JSON.fromJson(Files.readString(getDataFolder().toPath().resolve("restart-fixtures.json")), type);
        } catch (IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        if (fixtures == null || fixtures.size() != 4)
            return CompletableFuture.failedFuture(new IllegalStateException("Missing ordinary-transfer restart controls"));
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Map<String, Object> fixture : fixtures) {
            chain = chain.thenCompose(v -> profiles.getBackpackAsync((String) fixture.get("backpack_uuid")))
                    .thenCompose(backpack -> ownerCompose(() -> {
                        if (backpack == null) throw new IllegalStateException("Restart backpack is missing");
                        Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                                ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                        holdChunk(location);
                        SlimefunBlockData data = blocks.getBlockData(location);
                        if (data == null) throw new IllegalStateException("Restart machine is missing");
                        if (!data.isDataLoaded()) blocks.loadBlockData(data);
                        // On the published 4.1.71 core the async loader marks data loaded
                        // before attaching the menu. A read in that brief window is not
                        // evidence of a missing saved inventory. Wait at most five seconds;
                        // a missing menu still fails the phase and all four fixtures remain required.
                        return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                                .thenCompose(v -> owner(() -> {
                                    BlockMenu menu = data.getBlockMenu();
                                    if (!data.isDataLoaded() || menu == null) {
                                        throw new IllegalStateException("Restart machine menu invalidated before inventory comparison");
                                    }
                                    Check check = new Check();
                                    check.items(decodeItems(fixture.get("backpack_contents")), backpack.getInventory().getContents(), "backpack contents survive a separate process");
                                    check.items(decodeItems(fixture.get("machine_contents")), menu.getContents(), "machine contents survive a separate process");
                                    check.that(fixture.get("machine_id").equals(data.getSfId()), "machine identity retained");
                                    EnergyNetComponent energy = (EnergyNetComponent) SlimefunItem.getById(data.getSfId());
                                    check.that(energy.getChargeLong(location) == ((Number) fixture.get("charge")).longValue(), "remaining machine energy survives restart");
                                    results.add(check.result("restart-" + fixture.get("identity") + "-" + fixture.get("machine_id")));
                                    return (Void) null;
                                }));
                    }));
        }
        chain = chain.thenCompose(v -> readVirtualBarrelPhysicalTransfers());
        chain = chain.thenCompose(v -> readFoundryIgnition());
        chain = chain.thenCompose(v -> readDollyLockPreservation());
        chain = chain.thenCompose(v -> readPaxelRegisteredInteractions());
        // Require the synthetic invalid-reserve Doctor fixture to remain intact
        // in a newly started Paper JVM, then repeat the real repair operation.
        // Neither an empty display nor a successful restart proves a zero reserve.
        chain = chain.thenCompose(v -> {
            final Map<String, Object> fixture;
            try {
                Type fixtureType = new TypeToken<Map<String, Object>>() {}.getType();
                fixture = JSON.fromJson(Files.readString(getDataFolder().toPath()
                        .resolve("barrel-doctor-unverified-restart-fixture.json")), fixtureType);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Missing invalid-reserve Doctor restart fixture", failure));
            }
            if (fixture == null || !(fixture.get("stored") instanceof String)) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Invalid historical-count Doctor restart fixture"));
            }
            return ownerCompose(() -> {
                Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                        ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                holdChunk(location);
                SlimefunBlockData data = blocks.getBlockData(location);
                if (data == null) throw new IllegalStateException("Doctor barrel absent after Paper restart");
                if (!data.isDataLoaded()) blocks.loadBlockData(data);
                return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                        .thenCompose(ready -> owner(() -> {
                            BlockMenu menu = data.getBlockMenu();
                            ItemStack original = ItemStack.deserializeBytes(
                                    Base64.getDecoder().decode((String) fixture.get("original")));
                            Check check = new Check();
                            check.that(fixture.get("stored").equals(data.getData("stored")),
                                    "Unverified historical saved count survives separate Paper JVM unchanged");
                            check.item(original, menu.getItemInSlot(24),
                                    "All 19 physical output items and typed owner PDC survive restart");
                            FluffyDoctorReport report = FluffyDoctor.run(true);
                            check.that(report.getScannedEntries() > 0 && report.getIssuesFound() > 0,
                                    "Native Doctor again reports unverified reserve after restart");
                            check.that(fixture.get("stored").equals(data.getData("stored")),
                                    "Second explicit Doctor repair still never zeros historical reserve");
                            check.item(original, menu.getItemInSlot(24),
                                    "Second Doctor repair never consumes or rewrites buffered item PDC");
                            results.add(check.result("restart-barrel-doctor-invalid-count-preserved"));
                            return (Void) null;
                        }));
            });
        });

        // Serialize the native watering-can item across the process boundary;
        // Paper must reconstruct its own charge PDC and unrelated owner field.
        chain = chain.thenCompose(v -> owner(() -> {
            final Map<String, Object> fixture;
            try {
                Type fixtureType = new TypeToken<Map<String, Object>>() {}.getType();
                fixture = JSON.fromJson(Files.readString(getDataFolder().toPath()
                        .resolve("watering-can-charge-restart-fixture.json")), fixtureType);
            } catch (IOException failure) {
                throw new IllegalStateException("Missing native watering-can restart fixture", failure);
            }
            if (fixture == null || !(fixture.get("serialized_item") instanceof String encoded)) {
                throw new IllegalStateException("Invalid watering-can restart fixture");
            }
            ItemStack restored = ItemStack.deserializeBytes(Base64.getDecoder().decode(encoded));
            NamespacedKey ownerMarker = new NamespacedKey(this, "native_water_test_owner");
            NamespacedKey usage = new NamespacedKey(
                    io.ncbpfluffybear.fluffymachines.FluffyMachines.getInstance(),
                    "watering_can_usage");
            Integer count = restored.getItemMeta().getPersistentDataContainer()
                    .get(usage, PersistentDataType.INTEGER);
            String marker = restored.getItemMeta().getPersistentDataContainer()
                    .get(ownerMarker, PersistentDataType.STRING);
            Check check = new Check();
            check.that(restored.getAmount() == 1
                    && SlimefunItem.getById("WATERING_CAN") != null
                    && restored.getType() == SlimefunItem.getById("WATERING_CAN").getItem().getType(),
                    "same registered Watering Can item and quantity survive a clean Paper restart");
            check.that(count != null && count == ((Number) fixture.get("expected_uses")).intValue(),
                    "typed watering charge PDC survives a separate native Paper process");
            check.that("owner-private-marker".equals(marker),
                    "unrelated owner PDC survives native item serialization and restart");
            results.add(check.result("restart-watering-can-charge-parity"));
            return (Void) null;
        }));
        // Mandatory reload of cancelled withdrawals and the partially delivered mixed-slot break.
        for (String label : List.of("reserve", "buffer", "mixed-break")) {
            chain = chain.thenCompose(v -> {
                final Map<String, Object> fixture;
                try {
                    Type mapType = new TypeToken<Map<String, Object>>() {}.getType();
                    fixture = JSON.fromJson(Files.readString(getDataFolder().toPath()
                            .resolve("barrel-single-" + label + "-restart.json")), mapType);
                } catch (IOException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
                if (fixture == null) return CompletableFuture.failedFuture(
                        new IllegalStateException("Missing cancelled withdrawal fixture: " + label));
                return ownerCompose(() -> {
                    Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                            ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                    holdChunk(location);
                    SlimefunBlockData data = blocks.getBlockData(location);
                    if (data == null) throw new IllegalStateException("Cancelled withdrawal barrel absent after restart");
                    if (!data.isDataLoaded()) blocks.loadBlockData(data);
                    return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                            .thenCompose(ready -> owner(() -> {
                                BlockMenu menu = data.getBlockMenu();
                                SlimefunItem sf = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
                                if (!(sf instanceof Barrel barrel) || menu == null)
                                    throw new IllegalStateException("Missing cancelled withdrawal barrel");
                                Block block = location.getBlock();
                                Check check = new Check();
                                byte[] template = Base64.getDecoder().decode((String) fixture.get("template"));
                                byte[] output = Base64.getDecoder().decode((String) fixture.get("output"));
                                long total = ((Number) fixture.get("total")).longValue();
                                int stored = ((Number) fixture.get("stored")).intValue();
                                check.that("SMALL_FLUFFY_BARREL".equals(data.getSfId())
                                        && barrel.getStored(block) == stored,
                                        "Cancelled withdrawal reserve and registration survive separate JVM");
                                check.that(barrel.visibleContents(block).safe()
                                        && barrel.visibleContents(block).amount() == total,
                                        "Cancelled withdrawal total survives separate JVM");
                                check.that(Arrays.equals(template, barrel.getStoredItem(block).serializeAsBytes()),
                                        "Cancelled withdrawal registered template exact after restart");
                                check.that(menu.getItemInSlot(25) != null && Arrays.equals(output,
                                        menu.getItemInSlot(25).serializeAsBytes()), "Second output exact after restart");
                                check.that(stored > 0 ? menu.getItemInSlot(24) != null && Arrays.equals(output,
                                        menu.getItemInSlot(24).serializeAsBytes()) : menu.getItemInSlot(24) == null,
                                        "First output exact after restart");
                                sf.getBlockTicker().tick(block, sf, data);
                                check.that(barrel.visibleContents(block).safe()
                                        && barrel.visibleContents(block).amount() == total,
                                        "First actual ticker conserves cancelled withdrawal total");
                                if (label.equals("mixed-break")) {
                                    check.that(menu.getItemInSlot(20) == null && menu.getItemInSlot(19) == null,
                                            "Previously delivered physical input does not resurrect after restart");
                                    check.that(barrel.getStored(block) == stored,
                                            "Full output buffers leave exact reserve after first ticker");
                                }
                                results.add(check.result(label.equals("mixed-break")
                                        ? "restart-barrel-mixed-break" : "restart-barrel-single-" + label));
                                return (Void) null;
                            }));
                });
            });
        }
        // A separate process must reload both output buffers and the durable reserve.
        return chain.thenCompose(v -> {
            final Map<String, Object> fixture;
            try {
                Type mapType = new TypeToken<Map<String, Object>>() {}.getType();
                fixture = JSON.fromJson(Files.readString(
                        getDataFolder().toPath().resolve("barrel-restart-fixture.json")), mapType);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(failure);
            }
            if (fixture == null) return CompletableFuture.failedFuture(
                    new IllegalStateException("Missing barrel restart fixture"));
            return ownerCompose(() -> {
                Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                        ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                holdChunk(location);
                SlimefunBlockData data = blocks.getBlockData(location);
                if (data == null) throw new IllegalStateException("Barrel block data missing after Paper restart");
                if (!data.isDataLoaded()) blocks.loadBlockData(data);
                return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                        .thenCompose(v2 -> owner(() -> {
                            BlockMenu menu = data.getBlockMenu();
                            SlimefunItem sf = SlimefunItem.getById((String) fixture.get("id"));
                            if (!(sf instanceof Barrel barrel) || menu == null)
                                throw new IllegalStateException("Missing barrel menu after restart");
                            Block block = location.getBlock();
                            Check check = new Check();
                            check.that(fixture.get("id").equals(data.getSfId()),
                                    "barrel registration survives a separate Paper process");
                            check.that(barrel.getStored(block) == ((Number) fixture.get("stored")).intValue(),
                                    "saved Slimefun barrel reserve survives restart unchanged");
                            check.that(barrel.visibleContents(block).safe()
                                    && barrel.visibleContents(block).amount() == ((Number) fixture.get("total")).longValue(),
                                    "both buffered outputs and reserve total survive restart");
                            ItemStack outputA = menu.getItemInSlot(24), outputB = menu.getItemInSlot(25);
                            check.that(outputA != null && outputA.getAmount() == 64
                                    && outputB != null && outputB.getAmount() == 64,
                                    "two physical output buffers survive Paper restart");
                            // Missing slots must produce an assertion failure, not an NPE
                            // that hides the preceding restart/conservation evidence.
                            String outputAId = outputA == null ? null : Slimefun.getItemDataService()
                                    .getItemData(outputA).orElse(null);
                            String outputBId = outputB == null ? null : Slimefun.getItemDataService()
                                    .getItemData(outputB).orElse(null);
                            check.that(fixture.get("item").equals(outputAId)
                                    && fixture.get("item").equals(outputBId),
                                    "Slimefun item identities persist in both output slots");
                            sf.getBlockTicker().tick(block, sf, data);
                            check.that(barrel.visibleContents(block).safe()
                                    && barrel.visibleContents(block).amount() == 137L,
                                    "first post-restart machine tick conserves all items");
                            results.add(check.result("restart-barrel-cargo-contents"));
                            return (Void) null;
                        }));
            });
        }).thenCompose(v -> {
            // This is stock routed by the real CargoNetworkTask, not the separate
            // direct BlockMenu insertion fixture. The persisted reserve is zero
            // because all 95 items were placed into the two physical outputs.
            final Map<String, Object> fixture;
            try {
                Type mapType = new TypeToken<Map<String, Object>>() {}.getType();
                fixture = JSON.fromJson(Files.readString(getDataFolder().toPath()
                        .resolve("barrel-real-cargo-restart-fixture.json")), mapType);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(failure);
            }
            if (fixture == null) return CompletableFuture.failedFuture(
                    new IllegalStateException("Missing actual Cargo network restart fixture"));
            return ownerCompose(() -> {
                Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                        ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                holdChunk(location);
                SlimefunBlockData data = blocks.getBlockData(location);
                if (data == null) throw new IllegalStateException(
                        "Actual Cargo network barrel data missing after Paper restart");
                if (!data.isDataLoaded()) blocks.loadBlockData(data);
                return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                        .thenCompose(v2 -> owner(() -> {
                            BlockMenu menu = data.getBlockMenu();
                            SlimefunItem sf = SlimefunItem.getById((String) fixture.get("id"));
                            if (!(sf instanceof Barrel barrel) || menu == null)
                                throw new IllegalStateException("Missing network-routed barrel after restart");
                            Block block = location.getBlock();
                            Check check = new Check();
                            check.that(fixture.get("id").equals(data.getSfId()),
                                    "network-routed barrel registration survives separate Paper process");
                            // A restart cannot resurrect the source chest's exported
                            // 95 items while retaining the barrel outputs: check both
                            // sides of the real Cargo transfer ledger.
                            Block source = location.clone().add(2, 0, 0).getBlock();
                            if (!(source.getState() instanceof org.bukkit.block.Chest chest))
                                throw new IllegalStateException("Cargo source chest missing after restart");
                            int sourceStock = Arrays.stream(chest.getBlockInventory().getStorageContents())
                                    .filter(java.util.Objects::nonNull)
                                    .mapToInt(ItemStack::getAmount).sum();
                            check.that(sourceStock == 0,
                                    "original Cargo source chest stays empty after restart (no source-side duplication)");
                            check.that(barrel.getStored(block) == 0,
                                    "zero saved reserve remains zero without losing buffered Cargo stock");
                            check.that(menu.getItemInSlot(19) == null && menu.getItemInSlot(20) == null,
                                    "Cargo-facing input buffers remain empty after network delivery/restart");
                            ItemStack outputA = menu.getItemInSlot(24), outputB = menu.getItemInSlot(25);
                            check.that(outputA != null && outputA.getAmount() == 64
                                            && outputB != null && outputB.getAmount() == 31,
                                    "real Cargo network outputs 64 + 31 survive Paper restart exactly");
                            String firstId = outputA == null ? null
                                    : Slimefun.getItemDataService().getItemData(outputA).orElse(null);
                            String secondId = outputB == null ? null
                                    : Slimefun.getItemDataService().getItemData(outputB).orElse(null);
                            check.that(fixture.get("item").equals(firstId)
                                            && fixture.get("item").equals(secondId),
                                    "real Cargo network Slimefun item identities survive restart");
                            check.that(barrel.visibleContents(block).safe()
                                            && barrel.visibleContents(block).amount()
                                            == ((Number) fixture.get("total")).longValue(),
                                    "zero saved reserve plus two physical outputs conserves all 95 items");
                            sf.getBlockTicker().tick(block, sf, data);
                            check.that(barrel.getStored(block) == 0
                                            && barrel.visibleContents(block).safe()
                                            && barrel.visibleContents(block).amount() == 95L,
                                    "first post-restart barrel ticker neither loses nor duplicates Cargo items");
                            ItemStack status = menu.getItemInSlot(22);
                            check.that(status != null && status.hasItemMeta()
                                            && PlainTextComponentSerializer.plainText()
                                            .serialize(status.getItemMeta().displayName()).contains("95 /"),
                                    "post-restart GUI counts both physical outputs despite zero saved reserve");
                            results.add(check.result("restart-barrel-real-cargo-network"));
                            return (Void) null;
                        }));
            });
        }).thenCompose(v -> owner(() -> {
            // Strictly require the Dolly chest fixture made by the seed phase.
            // Never interpret a missing chest/lock/contents as a clean empty state.
            final Map<String, Object> fixture;
            try {
                Type mapType = new TypeToken<Map<String, Object>>() {}.getType();
                fixture = JSON.fromJson(Files.readString(getDataFolder().toPath()
                        .resolve("dolly-lock-restart-fixture.json")), mapType);
            } catch (IOException failure) {
                throw new IllegalStateException("Missing native Dolly lock restart evidence", failure);
            }
            if (fixture == null) throw new IllegalStateException("Missing Dolly lock fixture");
            Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                    ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
            holdChunk(location);
            Block block = location.getBlock();
            Check check = new Check();
            check.that(block.getType().name().equals(fixture.get("type")),
                    "Original restored Dolly chest material survives Paper restart");
            if (!(block.getState() instanceof org.bukkit.block.Chest chest))
                throw new IllegalStateException("Native restored Dolly chest missing after restart");
            String lock = (String) fixture.get("lock");
            check.that(chest.isLocked() && lock.equals(readNativeChestLock(chest)),
                    "Production Dolly-restored chest lock survives separate Paper process");
            check.that(chest.customName() != null && fixture.get("name").equals(
                    PlainTextComponentSerializer.plainText().serialize(chest.customName())),
                    "Production Dolly-restored chest custom name survives Paper restart");
            check.items(decodeItems(fixture.get("contents")),
                    chest.getBlockInventory().getStorageContents(),
                    "Exact native Dolly chest contents survive Paper restart with no loss");
            ItemStack saved = ItemStack.deserializeBytes(
                    Base64.getDecoder().decode((String) fixture.get("dolly")));
            var addon = Bukkit.getPluginManager().getPlugin("FluffyMachines");
            if (addon == null) throw new IllegalStateException("FluffyMachines plugin missing");
            check.that(lock.equals(saved.getItemMeta().getPersistentDataContainer().get(
                    new NamespacedKey(addon, "dolly_chest_lock"), PersistentDataType.STRING)),
                    "Dolly PDC lock persisted through native ItemStack bytes roundtrip");
            results.add(check.result("restart-dolly-locked-chest-state"));
            return (Void) null;
        })).thenCompose(v -> {
            final Map<String, Object> fixture;
            try {
                Type mapType = new TypeToken<Map<String, Object>>() {}.getType();
                fixture = JSON.fromJson(Files.readString(getDataFolder().toPath()
                        .resolve("barrel-historical-nonmerge-fixture.json")), mapType);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "Missing historical barrel nonmerge fixture", failure));
            }
            if (fixture == null)
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "Native historical barrel fixture missing after restart"));
            return ownerCompose(() -> {
                Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                        ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                holdChunk(location);
                SlimefunBlockData data = blocks.getBlockData(location);
                if (data == null)
                    throw new IllegalStateException("Historical barrel not persisted across Paper restart");
                if (!data.isDataLoaded()) blocks.loadBlockData(data);
                return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                        .thenCompose(ready -> owner(() -> {
                            BlockMenu menu = data.getBlockMenu();
                            SlimefunItem sf = SlimefunItem.getById("SMALL_FLUFFY_BARREL");
                            if (!(sf instanceof Barrel barrel) || menu == null)
                                throw new IllegalStateException("Native historical barrel not registered");
                            Block block = location.getBlock();
                            ItemStack historical = ItemStack.deserializeBytes(Base64.getDecoder().decode(
                                    (String) fixture.get("historical")));
                            ItemStack current = ItemStack.deserializeBytes(Base64.getDecoder().decode(
                                    (String) fixture.get("current")));
                            Check check = new Check();
                            ItemStack buffered = menu.getItemInSlot(24);
                            ItemStack pending = menu.getItemInSlot(19);
                            check.that(buffered != null && buffered.getAmount() == 37
                                        && buffered.isSimilar(historical),
                                    "37 historical items remain physically buffered after restart");
                            check.that(pending != null && pending.getAmount() == 12
                                        && pending.isSimilar(current),
                                    "12 different-format new Slimefun items remain in input after restart");
                            check.that(barrel.visibleContents(block).safe()
                                        && barrel.visibleContents(block).amount() == 37L
                                        && barrel.getStored(block) == 0,
                                    "Saved historical reserve+output total is 37 with no invented merging");
                            sf.getBlockTicker().tick(block, sf, data);
                            check.that(menu.getItemInSlot(19) != null
                                        && menu.getItemInSlot(19).isSimilar(current)
                                        && menu.getItemInSlot(19).getAmount() == 12
                                        && menu.getItemInSlot(24) != null
                                        && menu.getItemInSlot(24).isSimilar(historical)
                                        && menu.getItemInSlot(24).getAmount() == 37,
                                    "Actual first restarted barrel tick conserves both distinct item populations");
                            results.add(check.result("restart-barrel-historical-item-nonmerge"));
                            return (Void) null;
                        }));
            });
        });
    }

    private void remember(Machine m, Bag a, boolean legacy) {
        Map<String, Object> fixture = new LinkedHashMap<>();
        fixture.put("identity", legacy ? "legacy" : "pdc");
        fixture.put("machine_id", m.item.getId());
        fixture.put("x", m.location.getBlockX()); fixture.put("y", m.location.getBlockY()); fixture.put("z", m.location.getBlockZ());
        fixture.put("backpack_uuid", a.backpack.getUniqueId().toString());
        fixture.put("backpack_contents", encodeItems(a.backpack.getInventory().getContents()));
        fixture.put("machine_contents", encodeItems(m.menu.getContents()));
        fixture.put("charge", m.energy.getChargeLong(m.location));
        restartFixtures.add(fixture);
    }

    private void finish(String phase, Throwable failure) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("phase", phase);
        report.put("at", Instant.now().toString());
        report.put("server", Bukkit.getVersion());
        report.put("core", Bukkit.getPluginManager().getPlugin("Slimefun").getPluginMeta().getVersion());
        report.put("addon", Bukkit.getPluginManager().getPlugin("FluffyMachines").getPluginMeta().getVersion());
        report.put("registered_synchronized_tickers", Map.of(
                "BACKPACK_LOADER", SlimefunItem.getById("BACKPACK_LOADER").getBlockTicker().isSynchronized(),
                "BACKPACK_UNLOADER", SlimefunItem.getById("BACKPACK_UNLOADER").getBlockTicker().isSynchronized()));
        report.put("cases", results);
        report.put("fatal", failure == null ? null : unwrap(failure).toString());
        report.put("passed", failure == null && !results.isEmpty() && results.stream().allMatch(r -> Boolean.TRUE.equals(r.get("passed"))));
        writeJson(getDataFolder().toPath().resolve(phase + "-result.json"), report);
        getLogger().info("FLUFFY_NATIVE_PHASE " + phase + " " + report.get("passed"));
        if (failure != null) unwrap(failure).printStackTrace();
        running = false;
    }

    private CompletableFuture<Void> delay(long ticks) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskLater(this, () -> future.complete(null), ticks);
        return future;
    }

    private CompletableFuture<Void> waitUntil(BooleanSupplier condition, int remainingTicks) {
        return owner(condition::getAsBoolean).thenCompose(done -> {
            if (done) return CompletableFuture.completedFuture(null);
            if (remainingTicks <= 0) return CompletableFuture.failedFuture(new IllegalStateException("Native fixture condition timed out"));
            return delay(1).thenCompose(v -> waitUntil(condition, remainingTicks - 1));
        });
    }

    private <T> CompletableFuture<T> owner(Supplier<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Runnable run = () -> {
            try { result.complete(action.get()); }
            catch (Throwable failure) { result.completeExceptionally(failure); }
        };
        if (Bukkit.isPrimaryThread()) run.run(); else Bukkit.getScheduler().runTask(this, run);
        return result;
    }

    private <T> CompletableFuture<T> ownerCompose(Supplier<CompletableFuture<T>> action) {
        return owner(action).thenCompose(value -> value);
    }

    private ItemStack rich(Material material, int amount, String marker) {
        ItemStack item = new ItemStack(material, amount);
        var meta = item.getItemMeta();
        meta.displayName(Component.text("Native fixture " + marker));
        meta.lore(List.of(Component.text("Preserve this exact test payload")));
        meta.getPersistentDataContainer().set(new NamespacedKey(this, "marker"), PersistentDataType.STRING, marker);
        meta.getPersistentDataContainer().set(new NamespacedKey(this, "wide"), PersistentDataType.LONG, 9_007_199_254_741_111L);
        item.setItemMeta(meta);
        return item;
    }

    private static ItemStack nativeCopy(ItemStack item) { return ItemStack.deserializeBytes(item.serializeAsBytes()); }
    private static ItemStack[] copy(ItemStack[] items) { return Arrays.stream(items).map(i -> i == null ? null : i.clone()).toArray(ItemStack[]::new); }
    private static boolean empty(ItemStack item) { return item == null || item.getType().isAir() || item.getAmount() == 0; }
    private static int inventoryCount(ItemStack[] items) { return Arrays.stream(items).filter(i -> !empty(i)).mapToInt(ItemStack::getAmount).sum(); }
    private static int countSlots(BlockMenu menu, int[] slots) { return Arrays.stream(slots).map(s -> { ItemStack i = menu.getItemInSlot(s); return empty(i) ? 0 : i.getAmount(); }).sum(); }
    private static int outputCount(Machine m) { return countSlots(m.menu, UNLOADER_OUTPUTS); }
    private static List<String> encodeItems(ItemStack[] items) { return Arrays.stream(items).map(i -> empty(i) ? "" : Base64.getEncoder().encodeToString(i.serializeAsBytes())).toList(); }
    private static ItemStack[] decodeItems(Object value) { return ((List<?>) value).stream().map(v -> ((String) v).isEmpty() ? null : ItemStack.deserializeBytes(Base64.getDecoder().decode((String) v))).toArray(ItemStack[]::new); }
    private static Throwable unwrap(Throwable failure) { while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause(); return failure; }
    private static void writeJson(Path target, Object value) {
        try {
            Files.createDirectories(target.getParent());
            Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(temporary, JSON.toJson(value) + "\n");
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) { throw new IllegalStateException("Cannot write native evidence", failure); }
    }

    private record Bag(PlayerBackpack backpack, ItemStack item) {}
    private record Machine(SlimefunItem item, EnergyNetComponent energy, Block block, Location location, SlimefunBlockData data, BlockMenu menu, boolean loader) {}
    private record Scenario(String name, Supplier<CompletableFuture<Check>> body) {}
    private static final class Gate { final CompletableFuture<Void> entered = new CompletableFuture<>(); final CompletableFuture<Void> release = new CompletableFuture<>(); }
    private static final class Check {
        final List<Map<String, Object>> assertions = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        void that(boolean pass, String detail) { assertions.add(Map.of("passed", pass, "detail", detail)); }
        void item(ItemStack expected, ItemStack actual, String detail) { that(empty(expected) && empty(actual) || expected != null && expected.equals(actual), detail); }
        void items(ItemStack[] expected, ItemStack[] actual, String detail) { that(Arrays.equals(expected, actual), detail); }
        void note(String value) { notes.add(value); }
        Map<String, Object> result(String name) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("name", name); result.put("passed", !assertions.isEmpty() && assertions.stream().allMatch(a -> Boolean.TRUE.equals(a.get("passed"))));
            result.put("assertions", assertions); result.put("notes", notes); return result;
        }
    }
}
