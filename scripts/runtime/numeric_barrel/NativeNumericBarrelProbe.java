package verification;

import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.core.services.stability.ResourcePackDoctorService;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.ncbpfluffybear.fluffymachines.items.Barrel;
import io.ncbpfluffybear.fluffymachines.utils.Utils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

/** Three clean boots of the actual registered Barrel owner, not a detached adapter simulation. */
public final class NativeNumericBarrelProbe extends JavaPlugin {
    private static final int[] SLOTS = {31, 19, 20, 24, 25};
    private static final String[] IDS = {"SMALL_FLUFFY_BARREL", "MINI_FLUFFY_BARREL",
            "MINI_FLUFFY_BARREL", "SMALL_FLUFFY_BARREL"};
    private static final NamespacedKey MARKER = new NamespacedKey("fluffymachines", "fluffykey");
    private static final NamespacedKey OWNER = new NamespacedKey("numericbarrel", "owner");
    private static final NamespacedKey DISPLAY = new NamespacedKey("fluffymachines", "barrel_item_display");
    private static final float TARGET = 2200080F;
    private static final int[] RESERVE = {128, 0, 64, 128};
    private final ItemStack foreign = new ItemStack(Material.DIRT, 7);
    private String phase;
    private boolean liveRequested;
    private boolean transferPerformed;
    private final SlimefunBlockData[] seedOwners = new SlimefunBlockData[IDS.length];
    private boolean seedCreated;

    @Override public void onEnable() {
        if (!"disposable".equals(System.getProperty("fluffy.numeric.probe"))) {
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        phase = System.getProperty("fluffy.numeric.phase", "");
        if (!List.of("seed", "apply", "verify").contains(phase)) {
            fail(new IllegalStateException("Unknown numeric Barrel phase"));
            return;
        }
        new BukkitRunnable() {
            int attempts;
            @Override public void run() {
                try {
                    require(++attempts < 480, "Native Barrel phase timed out");
                    if (!Slimefun.getRegistryRuntimeService().getSnapshot().isInitialRegistrationFinalized()) return;
                    require(Bukkit.isPrimaryThread(), "Barrel probe requires Paper main thread");
                    if (phase.equals("seed")) {
                        if (!seedCreated) {
                            createSeedOwners();
                            seedCreated = true;
                            return; // Yield to the actual scheduled newInstance callbacks.
                        }
                        if (!seedOwnersReady()) return;
                        cancel();
                        seed();
                        return;
                    }
                    var doctor = doctor();
                    // A checkpoint is not authorization for deferred owner repair.
                    if (doctor.isSweepActive() || !doctor.status().contains("refresh: checkpoint ready")) return;
                    if (!liveRequested) require(!doctor.isNumericStorageRefreshActive(),
                            "Restart unexpectedly enabled live repair");
                    for (int index = 0; index < IDS.length; index++) {
                        var data = load(index);
                        if (data == null || !data.isDataLoaded() || data.getBlockMenu() == null) return;
                    }
                    if (phase.equals("apply") && !liveRequested) {
                        for (int index = 0; index < IDS.length; index++) tick(index, load(index));
                        verifyUnits(false, false);
                        require(doctor.enableLiveRefresh().accepted() && doctor.isNumericStorageRefreshActive(),
                                "Explicit deferred owner authorization failed");
                        liveRequested = true;
                    }
                    for (int index = 0; index < IDS.length; index++) tick(index, load(index));
                    for (int index = 0; index < 3; index++) {
                        if (!expected(index, 0, true).equals(load(index).getBlockMenu().getItemInSlot(SLOTS[0]))) return;
                    }
                    if (phase.equals("apply") && !transferPerformed) {
                        verifyUnits(true, false);
                        transfer();
                        transferPerformed = true;
                    }
                    verifyUnits(true, true);
                    // The existing display manager has its own recheck cadence.
                    // Wait for its real ItemDisplay, not just the private menu.
                    for (int index = 0; index < IDS.length; index++) {
                        if (!displayMatches(index)) return;
                    }
                    cancel();
                    verifyJournal();
                    if (phase.equals("apply"))
                        require(doctor.disableLiveRefresh().accepted(), "Could not end live upgrade window");
                    verifyDisabledOwnerRepair();
                    for (int index = 0; index < IDS.length; index++) save(load(index));
                    finish();
                } catch (Throwable failure) {
                    cancel();
                    fail(failure);
                }
            }
        }.runTaskTimer(this, 40L, 5L);
    }

    private ResourcePackDoctorService doctor() {
        return Slimefun.getItemDoctorService().getResourcePackDoctor();
    }

    private Location location(int index) {
        return new Location(Bukkit.getWorlds().getFirst(), 128 + index * 4, 100, 128);
    }

    private Barrel barrel(int index) {
        var definition = SlimefunItem.getById(IDS[index]);
        require(definition instanceof Barrel, "Registered Barrel type unavailable: " + IDS[index]);
        return (Barrel) definition;
    }

    private SlimefunBlockData load(int index) {
        var loc = location(index);
        loc.getChunk().addPluginChunkTicket(this);
        var blocks = Slimefun.getDatabaseManager().getBlockDataController();
        blocks.getChunkData(loc.getChunk());
        var data = blocks.getBlockDataFromCache(loc);
        if (data != null && !data.isDataLoaded()) blocks.loadBlockData(data);
        return data;
    }

    private void tick(int index, SlimefunBlockData data) throws Exception {
        Barrel barrel = barrel(index);
        barrel.getBlockTicker().tick(data.getLocation().getBlock(), barrel, data);
    }

    private void save(SlimefunBlockData data) throws Exception {
        Slimefun.getDatabaseManager().getBlockDataController().saveCurrentBlockInventoryAsync(data)
                .get(10, TimeUnit.SECONDS);
    }

    private ItemStack original(int index, int amount) {
        var registered = SlimefunItem.getById("STEEL_INGOT");
        require(registered != null, "Registered Steel Ingot missing");
        var item = new ItemStack(registered.getItem().getType(), amount);
        var meta = registered.getItem().getItemMeta();
        var model = meta.getCustomModelDataComponent();
        model.setFloats(index == 3 ? List.of(99123F, 7F) : List.of());
        model.setFlags(List.of(true));
        model.setStrings(List.of("preserve-model-lane"));
        model.setColors(List.of(Color.fromRGB(0x126789)));
        meta.setCustomModelDataComponent(model);
        meta.getPersistentDataContainer().set(OWNER, PersistentDataType.INTEGER, index + 100);
        require(item.setItemMeta(meta) && item.getMaxStackSize() == 64, "Historical item metadata/size");
        return item;
    }

    private ItemStack updated(ItemStack source) {
        var item = source.clone();
        var meta = item.getItemMeta();
        var model = meta.getCustomModelDataComponent();
        var floats = new ArrayList<>(model.getFloats());
        if (floats.isEmpty()) floats.add(TARGET);
        else floats.set(0, TARGET);
        model.setFloats(floats);
        meta.setCustomModelDataComponent(model);
        require(item.setItemMeta(meta), "Expected numeric metadata rejected");
        return item;
    }

    private Path snapshot(int index, int slotIndex) {
        return getDataFolder().toPath().resolve(index + "-" + slotIndex + ".bin");
    }

    private ItemStack expected(int index, int slotIndex, boolean refreshed) throws Exception {
        Path path = snapshot(index, slotIndex);
        if (!Files.exists(path)) return null;
        var item = ItemStack.deserializeBytes(Files.readAllBytes(path));
        if (refreshed && index != 3 && (slotIndex == 0 || slotIndex >= 3 || index == 2 && slotIndex == 1)) {
            return updated(item);
        }
        return item;
    }

    private void createSeedOwners() throws Exception {
        require(Slimefun.getItemTextureService().getModelData("STEEL_INGOT") == 0,
                "Probe must begin with disabled texture mapping");
        var blocks = Slimefun.getDatabaseManager().getBlockDataController();
        Files.createDirectories(getDataFolder().toPath());
        for (int index = 0; index < IDS.length; index++) {
            var loc = location(index);
            loc.getChunk().addPluginChunkTicket(this);
            blocks.getChunkData(loc.getChunk());
            require(blocks.getBlockDataFromCache(loc) == null, "Refusing existing Barrel fixture");
            var barrel = barrel(index);
            loc.getBlock().setType(barrel.getItem().getType());
            var data = blocks.createBlock(loc, barrel.getId());
            require(data != null, "Could not create Barrel owner " + index);
            seedOwners[index] = data;
            if (!data.isDataLoaded()) blocks.loadBlockData(data);
            Slimefun.getTickerTask().disableTicker(loc);
        }
    }

    private boolean seedOwnersReady() {
        var blocks = Slimefun.getDatabaseManager().getBlockDataController();
        for (int index = 0; index < IDS.length; index++) {
            var loc = location(index);
            var data = blocks.getBlockDataFromCache(loc);
            require(data == seedOwners[index], "Seed owner changed before initialization: " + index);
            if (!data.isDataLoaded() || data.getBlockMenu() == null || data.getData("stored") == null) return false;
            Slimefun.getTickerTask().disableTicker(loc);
            var menu = data.getBlockMenu();
            require(!menu.locked(), "Seed owner menu locked: " + index);
            require("0".equals(data.getData("stored")) && barrel(index).getStored(loc.getBlock()) == 0,
                    "New Barrel reserve must be initialized to zero: " + index);
            ItemStack display = menu.getItemInSlot(SLOTS[0]);
            ItemStack status = menu.getItemInSlot(22);
            if (display == null || display.getType() != Material.BARRIER
                    || status == null || status.getType() != Material.LIME_STAINED_GLASS_PANE) return false;
            for (int i = 1; i < SLOTS.length; i++) {
                require(empty(menu.getItemInSlot(SLOTS[i])), "New Barrel contains unexpected physical items");
            }
        }
        return true;
    }

    private void seed() throws Exception {
        require(seedOwnersReady(), "Actual scheduled Barrel initialization incomplete");
        for (int index = 0; index < IDS.length; index++) {
            var loc = location(index);
            var barrel = barrel(index);
            var data = seedOwners[index];
            var menu = data.getBlockMenu();
            data.setData("trash", "false");
            data.setData("holo", "false");
            if (index == 2) data.setData("max-size", "64");
            // Build real occupied output using the production ticker and
            // separately conserved saved reserve; no synthetic ledger credit.
            if (index == 2) {
                for (int batch = 0; batch < 3; batch++) {
                    menu.replaceExistingItem(SLOTS[1], original(index, 64));
                    tick(index, data);
                    require(empty(menu.getItemInSlot(SLOTS[1])), "Full Mini Barrel seed debit failed");
                }
            } else {
                for (int batch = 0; batch < (index == 1 ? 1 : 2); batch++) {
                    menu.replaceExistingItem(SLOTS[1], original(index, 64));
                    menu.replaceExistingItem(SLOTS[2], original(index, 64));
                    tick(index, data);
                    require(empty(menu.getItemInSlot(SLOTS[1])) && empty(menu.getItemInSlot(SLOTS[2])),
                            "Barrel seed debit failed");
                }
            }
            require(barrel.getStored(loc.getBlock()) == RESERVE[index], "Unexpected seeded reserve");
            for (int slot : new int[] {SLOTS[3], SLOTS[4]}) {
                require(!empty(menu.getItemInSlot(slot)) && menu.getItemInSlot(slot).getAmount() == 64,
                        "Both already-debited output buffers must be full");
            }
            require(menu.getItemInSlot(SLOTS[0]).getItemMeta().getPersistentDataContainer()
                    .get(MARKER, PersistentDataType.INTEGER) == 1, "Private marker missing");
            if (index == 1) {
                // Reproduce an earlier partial model-only sweep with zero reserve.
                menu.replaceExistingItem(SLOTS[4], updated(menu.getItemInSlot(SLOTS[4])));
            }
            menu.replaceExistingItem(SLOTS[1], index == 2 ? original(index, 3) : foreign.clone());
            if (index == 2) menu.replaceExistingItem(SLOTS[2], foreign.clone());
            for (int i = 0; i < SLOTS.length; i++) {
                ItemStack item = menu.getItemInSlot(SLOTS[i]);
                if (!empty(item)) Files.write(snapshot(index, i), item.serializeAsBytes());
            }
            Files.writeString(getDataFolder().toPath().resolve("capacity-" + index + ".txt"),
                    Integer.toString(barrel.getCapacity(loc.getBlock())));
            save(data);
        }
        verifyUnits(false, false);
        var doctor = doctor();
        require(doctor.scan("refresh", result -> {
            try {
                verifyUnits(false, false);
                require(!Files.exists(Slimefun.instance().getDataFolder().toPath().resolve("resource-pack-doctor.yml")),
                        "Read-only preview saved authorization");
                require(doctor.begin("refresh", ignored -> {}).accepted(), "Explicit refresh confirmation failed");
                require(doctor.status().contains("awaiting-restart"), "Missing restart barrier");
                require(!doctor.isNumericStorageRefreshActive(), "Confirmation bypassed restart barrier");
                verifyUnits(false, false);
                finish();
            } catch (Throwable failure) { fail(failure); }
        }), "Numeric scan did not start");
    }

    private void verifyUnits(boolean refreshed, boolean transferred) throws Exception {
        for (int index = 0; index < IDS.length; index++) {
            var data = load(index);
            var barrel = barrel(index);
            var menu = data.getBlockMenu();
            require(data != null && menu != null && !menu.locked(), "Barrel owner unavailable or quarantined");
            int reserve = RESERVE[index] + (transferred && index == 0 ? 2 : 0);
            require(Integer.toString(reserve).equals(data.getData("stored"))
                    && barrel.getStored(data.getLocation().getBlock()) == reserve, "Reserve changed at " + index);
            require("false".equals(data.getData("trash")) && "false".equals(data.getData("holo"))
                    && Integer.parseInt(Files.readString(getDataFolder().toPath().resolve("capacity-" + index + ".txt")))
                            == barrel.getCapacity(data.getLocation().getBlock()), "Capacity or flags changed");
            for (int i = 0; i < SLOTS.length; i++) {
                var want = transferred && index == 0 && i == 1 ? null : expected(index, i, refreshed);
                var actual = menu.getItemInSlot(SLOTS[i]);
                require(want == null ? empty(actual) : want.equals(actual), "Exact slot mismatch: " + index + "/" + i);
            }
            if (refreshed || index != 1) {
                var contents = barrel.visibleContents(data.getLocation().getBlock());
                require(contents.safe() && contents.amount() == reserve + 128L, "Physical output total changed");
            }
        }
    }

    private void transfer() throws Exception {
        require(Slimefun.getItemTextureService().getModelData("STEEL_INGOT") == (int) TARGET,
                "Registered numeric mapping not active");
        var data = load(0);
        var menu = data.getBlockMenu();
        // Deliberate fixture withdrawal of one item, then real output refill.
        var partial = menu.getItemInSlot(SLOTS[3]).clone();
        partial.setAmount(63);
        menu.replaceExistingItem(SLOTS[3], partial);
        tick(0, data);
        require(barrel(0).getStored(data.getLocation().getBlock()) == RESERVE[0] - 1
                && expected(0, 3, true).equals(menu.getItemInSlot(SLOTS[3])), "Real output refill miscounted");
        // Remove the unrelated test input, then deposit three canonical items.
        var incoming = Utils.unKeyItem(expected(0, 0, true));
        incoming.setAmount(3);
        menu.replaceExistingItem(SLOTS[1], incoming);
        tick(0, data);
        require(empty(menu.getItemInSlot(SLOTS[1]))
                && barrel(0).getStored(data.getLocation().getBlock()) == RESERVE[0] + 2,
                "Real post-migration input credit miscounted");
        save(data);
    }

    private boolean displayMatches(int index) throws Exception {
        var loc = location(index);
        var key = loc.getWorld().getUID() + ":" + loc.getBlockX() + ":" + loc.getBlockY() + ":" + loc.getBlockZ();
        var expected = Utils.unKeyItem(expected(index, 0, true));
        expected.setAmount(1);
        for (var entity : loc.getWorld().getNearbyEntities(loc.clone().add(.5, .5, .5), 1.25, 1.25, 1.25)) {
            if (entity instanceof ItemDisplay display
                    && key.equals(display.getPersistentDataContainer().get(DISPLAY, PersistentDataType.STRING))
                    && expected.equals(display.getItemStack())) return true;
        }
        return false;
    }

    private void verifyJournal() throws Exception {
        var journal = doctor().backupPath().resolve("items.tsv");
        var identities = Files.readAllLines(journal).stream()
                .map(line -> new String(Base64.getDecoder().decode(line.split("\\t", 2)[0]), StandardCharsets.UTF_8))
                .toList();
        for (int index = 0; index < IDS.length; index++) {
            String prefix = "BLOCK_INVENTORY:" + load(index).getKey() + ":";
            for (int i = 0; i < SLOTS.length; i++) {
                boolean changed = !Objects.equals(expected(index, i, false), expected(index, i, true));
                require(identities.contains(prefix + SLOTS[i]) == changed, "Missing or unwanted before-image");
            }
        }
    }

    /** Real registered ticker must not change an eligible old output while live is OFF. */
    private void verifyDisabledOwnerRepair() throws Exception {
        var doctor = doctor();
        require(!doctor.isNumericStorageRefreshActive() && !doctor.isSweepActive(),
                "Numeric owner repair remained authorized outside the explicit window");
        var journal = doctor.backupPath().resolve("items.tsv");
        byte[] evidence = Files.readAllBytes(journal);
        var data = load(0);
        var menu = data.getBlockMenu();
        int slot = SLOTS[3];
        var canonical = menu.getItemInSlot(slot).clone();
        var historical = expected(0, 3, false);
        require(!canonical.equals(historical), "OFF control must exercise a real historical model");
        menu.replaceExistingItem(slot, historical.clone());
        byte[][] before = new byte[SLOTS.length][];
        for (int i = 0; i < SLOTS.length; i++) {
            var item = menu.getItemInSlot(SLOTS[i]);
            before[i] = empty(item) ? null : item.serializeAsBytes();
        }
        tick(0, data);
        for (int i = 0; i < SLOTS.length; i++) {
            var item = menu.getItemInSlot(SLOTS[i]);
            require(java.util.Arrays.equals(before[i], empty(item) ? null : item.serializeAsBytes()),
                    "OFF ticker changed a physical or private slot: " + SLOTS[i]);
        }
        require(barrel(0).getStored(data.getLocation().getBlock()) == RESERVE[0] + 2
                && Integer.toString(RESERVE[0] + 2).equals(data.getData("stored"))
                && !menu.locked(), "OFF ticker changed reserve or menu custody");
        require(java.util.Arrays.equals(evidence, Files.readAllBytes(journal)),
                "OFF ticker appended migration evidence");
        // Restore only the fixture's deliberate injection; no production rollback.
        menu.replaceExistingItem(slot, canonical);
        verifyUnits(true, true);
        save(data);
    }

    private static boolean empty(ItemStack item) { return item == null || item.getType().isAir(); }
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    private void finish() throws Exception {
        Files.createDirectories(getDataFolder().toPath());
        Files.writeString(getDataFolder().toPath().resolve("results-" + phase + ".txt"),
                "PASS " + phase + ": native Barrel/MiniBarrel private group, occupied outputs, zero reserve, full reserve, custom metadata, display and restart\nfailures: 0\n");
        Bukkit.shutdown();
    }

    private void fail(Throwable failure) {
        getLogger().log(java.util.logging.Level.SEVERE, "Native numeric Barrel probe failed", failure);
        try {
            Files.createDirectories(getDataFolder().toPath());
            Files.writeString(getDataFolder().toPath().resolve("results-" + phase + ".txt"),
                    "FAIL " + phase + ": " + failure + "\nfailures: 1\n");
        } catch (Exception ignored) {}
        Bukkit.shutdown();
    }
}
