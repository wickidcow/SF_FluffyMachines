package audit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.BlockDataController;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.implementation.SlimefunItems;
import io.ncbpfluffybear.fluffymachines.multiblocks.components.SuperheatedFurnace;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.inventory.ItemStack;
import org.bukkit.NamespacedKey;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import io.github.thebusybiscuit.slimefun4.core.handlers.BlockBreakHandler;
import java.lang.reflect.Proxy;
import java.util.UUID;

/** Real registered production ticks and SQLite restart; no replacement furnace implementation. */
public final class SuperheatedFurnaceCapacityProbe extends JavaPlugin {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();
    private static final int MAX = 138240;
    private final List<Map<String, Object>> results = new ArrayList<>();
    private final List<Map<String, Object>> fixtures = new ArrayList<>();
    private final List<Map<String, Object>> withdrawals = new ArrayList<>();
    private final List<SlimefunBlockData> created = new ArrayList<>();
    private BlockDataController blocks;
    private World world;
    private SlimefunItem furnace;
    private Map<String, Object> loadedBinaries;
    private String token;
    private boolean running;

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (running || args.length != 1 || !(args[0].equals("run") || args[0].equals("read"))) return false;
        running = true;
        try {
            token = Files.readString(getDataFolder().toPath().resolve("run-token.txt")).trim();
            if (token.length() != 36) throw new IllegalStateException("Missing fresh run token");
            furnace = SlimefunItem.getById("SUPERHEATED_FURNACE");
            if (!(furnace instanceof SuperheatedFurnace) || furnace.getBlockTicker() == null)
                throw new IllegalStateException("Registered production furnace ticker missing");
            loadedBinaries = Map.of("core", loadedSource(Slimefun.class),
                    "addon", loadedSource(furnace.getClass()));
            Slimefun.getTickerTask().pauseItemTicker(furnace.getId());
            blocks = Slimefun.getDatabaseManager().getBlockDataController();
            world = Bukkit.getWorlds().getFirst();
            Chunk chunk = world.getChunkAt(256, 256);
            chunk.addPluginChunkTicket(this);
            if (!chunk.getPluginChunkTickets().contains(this)) throw new IllegalStateException("Chunk ticket missing");
            blocks.getChunkDataAsync(chunk).thenCompose(ignored -> ownerCompose(() ->
                    args[0].equals("run") ? runChecks() : readChecks()))
                    .whenComplete((ignored, failure) -> owner(() -> { finish(args[0], failure); return null; }));
        } catch (Throwable failure) {
            finish(args[0], failure);
        }
        return true;
    }

    private CompletableFuture<Void> runChecks() {
        List<Spec> specs = List.of(
                new Spec("initial-copper-dust", null, 0, "COPPER_DUST", 37, true),
                new Spec("normal-copper-dust", "COPPER", 128, "COPPER_DUST", 37, true),
                new Spec("normal-copper-ingot", "COPPER", 128, "COPPER_INGOT", 37, true),
                new Spec("normal-gold4k", "GOLD", 128, "GOLD4K", 37, true),
                new Spec("normal-vanilla-iron", "IRON", 128, "VANILLA_IRON", 37, true),
                new Spec("below-boundary-copper-dust", "COPPER", MAX - 2, "COPPER_DUST", 1, true),
                new Spec("exact-boundary-copper-dust", "COPPER", MAX - 1, "COPPER_DUST", 1, false),
                new Spec("exact-boundary-vanilla-iron", "IRON", MAX - 1, "VANILLA_IRON", 1, false),
                new Spec("full-copper-dust", "COPPER", MAX, "COPPER_DUST", 37, false),
                new Spec("full-copper-ingot", "COPPER", MAX, "COPPER_INGOT", 37, false),
                new Spec("full-gold4k", "GOLD", MAX, "GOLD4K", 37, false),
                new Spec("full-vanilla-iron", "IRON", MAX, "VANILLA_IRON", 37, false),
                new Spec("overfull-copper-dust", "COPPER", MAX + 7, "COPPER_DUST", 37, false),
                new Spec("overflow-copper-dust", "COPPER", Integer.MAX_VALUE - 2, "COPPER_DUST", 37, false),
                new Spec("overflow-vanilla-iron", "IRON", Integer.MAX_VALUE - 2, "VANILLA_IRON", 37, false),
                new Spec("different-metal", "IRON", 128, "COPPER_DUST", 37, false),
                new Spec("custom-vanilla-iron", "IRON", 128, "CUSTOM_IRON", 37, false));
        Map<String, String> templates = new LinkedHashMap<>();
        for (String id : List.of("COPPER_DUST", "COPPER_INGOT", SlimefunItems.GOLD_4K.getItemId()))
            templates.put(id, encode(SlimefunItem.getById(id).getItem()));
        for (int index = 0; index < specs.size(); index++) {
            Spec spec = specs.get(index);
            Location location = new Location(world, 4096 + index % 8, 64, 4096 + index / 8);
            location.getBlock().setType(furnace.getItem().getType(), false);
            SlimefunBlockData data = blocks.createBlock(location, furnace.getId());
            BlockMenu menu = data.getBlockMenu();
            if (!data.isDataLoaded() || menu == null) throw new IllegalStateException("Native menu creation incomplete");
            created.add(data);
            StorageCacheUtils.setData(location, "stored", Integer.toString(spec.stored));
            if (spec.type == null) StorageCacheUtils.removeData(location, "type");
            else StorageCacheUtils.setData(location, "type", spec.type);
            ItemStack input = input(spec.input, spec.amount, spec.name);
            menu.replaceExistingItem(10, input);
            ItemStack outputA = rich(new ItemStack(Material.DIAMOND, 13), spec.name + "-dust-slot");
            ItemStack outputB = rich(new ItemStack(Material.EMERALD, 19), spec.name + "-ingot-slot");
            menu.replaceExistingItem(13, outputA);
            menu.replaceExistingItem(16, outputB);
            String beforeInput = encode(menu.getItemInSlot(10));
            String beforeOutputA = encode(menu.getItemInSlot(13));
            String beforeOutputB = encode(menu.getItemInSlot(16));
            furnace.getBlockTicker().tick(location.getBlock(), furnace, data);
            String actualStored = StorageCacheUtils.getData(location, "stored");
            String afterInput = encode(menu.getItemInSlot(10));
            String expectedStored = Long.toString((long) spec.stored + (spec.consume ? spec.amount : 0));
            String expectedType = spec.type == null ? "COPPER" : spec.type;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", spec.name);
            row.put("stored_before", Integer.toString(spec.stored));
            row.put("stored_after", actualStored);
            row.put("expected_stored", expectedStored);
            row.put("input_before", beforeInput);
            row.put("input_after", afterInput);
            row.put("output_a_before", beforeOutputA);
            row.put("output_a_after", encode(menu.getItemInSlot(13)));
            row.put("output_b_before", beforeOutputB);
            row.put("output_b_after", encode(menu.getItemInSlot(16)));
            row.put("expected_consumed", spec.consume);
            row.put("counter_correct", expectedStored.equals(actualStored));
            row.put("input_correct", spec.consume ? afterInput == null : beforeInput.equals(afterInput));
            row.put("type_retained", expectedType.equals(StorageCacheUtils.getData(location, "type")));
            row.put("outputs_retained", beforeOutputA.equals(row.get("output_a_after"))
                    && beforeOutputB.equals(row.get("output_b_after")));
            row.put("passed", List.of("counter_correct", "input_correct", "type_retained", "outputs_retained")
                    .stream().allMatch(key -> Boolean.TRUE.equals(row.get(key))));
            results.add(row);
            Map<String, Object> fixture = new LinkedHashMap<>();
            fixture.put("name", spec.name);
            fixture.put("x", location.getBlockX()); fixture.put("y", location.getBlockY()); fixture.put("z", location.getBlockZ());
            fixture.put("stored", actualStored); fixture.put("type", StorageCacheUtils.getData(location, "type"));
            fixture.put("input", afterInput); fixture.put("output_a", encode(menu.getItemInSlot(13)));
            fixture.put("output_b", encode(menu.getItemInSlot(16)));
            fixtures.add(fixture);
        }
        for (var entry : templates.entrySet()) {
            if (!entry.getValue().equals(encode(SlimefunItem.getById(entry.getKey()).getItem())))
                throw new IllegalStateException("Registered input template changed: " + entry.getKey());
        }
        write("restart-fixtures.json", fixtures);
        return CompletableFuture.allOf(created.stream().map(blocks::saveBlockInventoryAsync).toArray(CompletableFuture[]::new))
                .thenCompose(ignored -> ownerCompose(this::runWithdrawalChecks));
    }

    private CompletableFuture<Void> runWithdrawalChecks() {
        if (!Files.exists(getDataFolder().toPath().resolve("withdrawal-checks.txt"))) {
            return CompletableFuture.completedFuture(null);
        }
        List<WithdrawalSpec> specs = List.of(
                new WithdrawalSpec("overflow-ordinary", 4000, "ordinary", 3240, true),
                new WithdrawalSpec("overflow-cancelled", 4000, "cancel", 0, true),
                new WithdrawalSpec("overflow-partial", 4000, "second-cancel", 64, true),
                new WithdrawalSpec("overflow-reduced", 4000, "reduce", 32, true),
                new WithdrawalSpec("overflow-transformed", 4000, "transform", 0, true),
                new WithdrawalSpec("overflow-oversized", 4000, "oversize", 0, true),
                new WithdrawalSpec("overflow-removed", 4000, "remove", 0, true),
                new WithdrawalSpec("small-ordinary", 37, "ordinary", 37, false),
                new WithdrawalSpec("small-cancelled", 37, "cancel", 0, true),
                new WithdrawalSpec("overflow-opposite-corner", 4000, "ordinary", 3240, true),
                new WithdrawalSpec("throw-before-first", 4000, "throw-before-first", 0, true),
                new WithdrawalSpec("throw-after-first", 4000, "throw-after-first", 64, true),
                new WithdrawalSpec("throw-before-second", 4000, "throw-before-second", 64, true),
                new WithdrawalSpec("throw-after-second", 4000, "throw-after-second", 128, true));
        // A real player breaking a block has an entity-loaded destination.
        // A chunk ticket alone is not an entity-load barrier in this no-client fixture.
        Chunk destination = world.getChunkAt(256, 256);
        CompletableFuture<Void> chain = waitUntil(destination::isEntitiesLoaded, 200);
        for (int index = 0; index < specs.size(); index++) {
            final int x = index;
            WithdrawalSpec spec = specs.get(index);
            chain = chain.thenCompose(ignored -> ownerCompose(() -> withdrawalCase(spec, x)));
        }
        return chain;
    }

    private CompletableFuture<Void> withdrawalCase(WithdrawalSpec spec, int index) {
        // Exercise both corners of the same entity-loaded chunk.
        Location location = index == 9 ? new Location(world, 4111, 68, 4111)
                : new Location(world, 4096 + index, 68, 4104);
        location.getBlock().setType(furnace.getItem().getType(), false);
        SlimefunBlockData data = blocks.createBlock(location, furnace.getId());
        BlockMenu menu = data.getBlockMenu();
        if (!data.isDataLoaded() || menu == null) throw new IllegalStateException("Withdrawal menu missing");
        StorageCacheUtils.setData(location, "stored", Integer.toString(spec.stored()));
        StorageCacheUtils.setData(location, "type", "COPPER");
        if (spec.cancelled()) {
            menu.replaceExistingItem(10, rich(new ItemStack(Material.DIAMOND, 3), spec.name()));
            menu.replaceExistingItem(13, rich(new ItemStack(Material.EMERALD, 5), spec.name()));
        }
        String inputBefore = encode(menu.getItemInSlot(10));
        String outputBefore = encode(menu.getItemInSlot(13));
        String ingotBefore = encode(menu.getItemInSlot(16));
        ItemStack dust = SlimefunItem.getById("COPPER_DUST").getItem().clone();
        String templateBefore = encode(dust);
        List<Item> attempted = new ArrayList<>();
        Listener listener = new Listener() {
            @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
            public void onSpawn(ItemSpawnEvent event) {
                Item entity = event.getEntity();
                if (entity.getWorld() != world || entity.getLocation().distanceSquared(location) > 9
                        || !dust.isSimilar(entity.getItemStack())) return;
                attempted.add(entity);
                switch (spec.mode()) {
                    case "cancel" -> event.setCancelled(true);
                    case "second-cancel" -> { if (attempted.size() == 2) event.setCancelled(true); }
                    case "reduce" -> { ItemStack changed = entity.getItemStack().clone(); changed.setAmount(32); entity.setItemStack(changed); }
                    case "transform" -> entity.setItemStack(new ItemStack(Material.STICK, 1));
                    case "oversize" -> { ItemStack changed = entity.getItemStack().clone(); changed.setAmount(65); entity.setItemStack(changed); }
                    case "remove" -> entity.remove();
                    default -> { }
                }
            }
        };
        Bukkit.getPluginManager().registerEvents(listener, this);
        UUID playerId = UUID.randomUUID();
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getNearbyEntities" -> new ArrayList<>(world.getNearbyEntities(location, 5, 5, 5));
                    case "sendMessage" -> null;
                    case "getName" -> "FurnaceProbe";
                    case "getUniqueId" -> playerId;
                    case "getWorld" -> world;
                    case "getLocation" -> location.clone();
                    case "getGameMode" -> org.bukkit.GameMode.SURVIVAL;
                    case "toString" -> "FurnaceProbe";
                    default -> throw new UnsupportedOperationException("Unexpected synthetic player call: " + method.getName());
                });
        BlockBreakEvent event = new BlockBreakEvent(location.getBlock(), player);
        boolean injected = spec.mode().startsWith("throw-");
        int[] spawnCalls = {0};
        int[] faultReports = {0};
        int[] returnedReserve = {-1};
        try {
            if (injected) {
                // Invoke the exact private production reserve operation with an explicit
                // faulting spawn boundary. No synthetic fault is installed in production,
                // and these four cases are not represented as registered break-handler tests.
                event.setCancelled(true);
                RuntimeException fault = new IllegalStateException("isolated native spawn fault");
                int failOn = spec.mode().endsWith("second") ? 2 : 1;
                boolean before = spec.mode().startsWith("throw-before");
                BiConsumer<ItemStack, Consumer<Item>> spawn = (stack, capture) -> {
                    int call = ++spawnCalls[0];
                    if (call == failOn && before) throw fault;
                    world.dropItemNaturally(location.clone().add(0.5, 0.5, 0.5), stack, capture);
                    if (call == failOn) throw fault;
                };
                Consumer<RuntimeException> report = failure -> {
                    if (failure != fault) throw new IllegalStateException("Unexpected spawn exception", failure);
                    faultReports[0]++;
                };
                try {
                    var operation = SuperheatedFurnace.class.getDeclaredMethod("withdrawReserve",
                            org.bukkit.block.Block.class, ItemStack.class, int.class, BiConsumer.class, Consumer.class);
                    operation.setAccessible(true);
                    returnedReserve[0] = (Integer) operation.invoke(furnace, location.getBlock(), dust,
                            spec.stored(), spawn, report);
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException("Production reserve operation fault probe failed", failure);
                }
            } else if (!furnace.callItemHandler(BlockBreakHandler.class,
                    handler -> handler.onPlayerBreak(event, new ItemStack(Material.AIR), new ArrayList<>()))) {
                throw new IllegalStateException("Registered break handler missing");
            }
        } finally {
            HandlerList.unregisterAll(listener);
        }
        List<Map<String, Object>> immediate = attempted.stream()
                .map(entity -> Map.<String, Object>of("uuid", entity.getUniqueId().toString(),
                        "valid", entity.isValid(), "dead", entity.isDead(),
                        "amount", entity.getItemStack().getAmount(),
                        "x", entity.getLocation().getX(), "z", entity.getLocation().getZ())).toList();
        CompletableFuture<Void> delayed = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskLater(this, () -> delayed.complete(null), 5);
        return delayed.thenCompose(ignored -> ownerCompose(() -> {
            List<Item> live = world.getNearbyEntities(location, 3, 3, 3).stream()
                    .filter(Item.class::isInstance).map(Item.class::cast).filter(Item::isValid).toList();
            int amount = live.stream().filter(entity -> dust.isSimilar(entity.getItemStack()))
                    .mapToInt(entity -> entity.getItemStack().getAmount()).sum();
            long foreign = live.stream().filter(entity -> !dust.isSimilar(entity.getItemStack())).count();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", spec.name()); row.put("initial", spec.stored());
            row.put("stored_after", StorageCacheUtils.getData(location, "stored"));
            row.put("live_dust", amount); row.put("foreign_entities", foreign);
            row.put("attempts", attempted.size()); row.put("cancelled", event.isCancelled());
            row.put("registered_handler", !injected);
            row.put("spawn_calls", injected ? spawnCalls[0] : attempted.size());
            row.put("fault_reports", faultReports[0]);
            row.put("return_matches_record", !injected || Integer.toString(returnedReserve[0]).equals(row.get("stored_after")));
            row.put("immediate_attempts", immediate);
            row.put("quantity_conserved", spec.stored() == Integer.parseInt((String) row.get("stored_after")) + amount);
            row.put("slots_retained", java.util.Objects.equals(inputBefore, encode(menu.getItemInSlot(10)))
                    && java.util.Objects.equals(outputBefore, encode(menu.getItemInSlot(13)))
                    && java.util.Objects.equals(ingotBefore, encode(menu.getItemInSlot(16))));
            row.put("template_retained", templateBefore.equals(encode(SlimefunItem.getById("COPPER_DUST").getItem())));
            row.put("record_retained", blocks.getBlockData(location) == data);
            row.put("x", location.getBlockX()); row.put("y", location.getBlockY()); row.put("z", location.getBlockZ());
            row.put("input", encode(menu.getItemInSlot(10))); row.put("output_a", encode(menu.getItemInSlot(13)));
            row.put("output_b", encode(menu.getItemInSlot(16)));
            row.put("type", StorageCacheUtils.getData(location, "type"));
            row.put("passed", Integer.toString(spec.stored() - spec.delivered()).equals(row.get("stored_after"))
                    && amount == spec.delivered() && foreign == 0 && event.isCancelled() == spec.cancelled()
                    && Boolean.TRUE.equals(row.get("quantity_conserved"))
                    && Boolean.TRUE.equals(row.get("slots_retained")) && Boolean.TRUE.equals(row.get("template_retained"))
                    && Boolean.TRUE.equals(row.get("record_retained"))
                    && Boolean.TRUE.equals(row.get("return_matches_record"))
                    && (injected ? faultReports[0] == 1 : !attempted.isEmpty()));
            withdrawals.add(row);
            live.forEach(Item::remove);
            return blocks.saveBlockInventoryAsync(data).thenRun(() -> {
                write("withdrawal-fixtures.json", withdrawals);
            });
        }));
    }

    private CompletableFuture<Void> readWithdrawalChecks() {
        if (!Files.exists(getDataFolder().toPath().resolve("withdrawal-checks.txt"))) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            List<Map<String, Object>> saved = JSON.fromJson(Files.readString(getDataFolder().toPath()
                    .resolve("withdrawal-fixtures.json")), new TypeToken<List<Map<String, Object>>>() {}.getType());
            if (saved == null || saved.size() != 14) throw new IllegalStateException("Withdrawal restart fixtures missing");
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (Map<String, Object> fixture : saved) {
                if (!Boolean.TRUE.equals(fixture.get("cancelled"))) continue;
                chain = chain.thenCompose(ignored -> ownerCompose(() -> {
                    Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                            ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                    SlimefunBlockData data = blocks.getBlockData(location);
                    if (data == null) throw new IllegalStateException("Retained withdrawal record missing");
                    if (!data.isDataLoaded()) blocks.loadBlockData(data);
                    return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                            .thenCompose(ready -> owner(() -> {
                                BlockMenu menu = data.getBlockMenu();
                                boolean retained = furnace.getId().equals(data.getSfId())
                                        && java.util.Objects.equals(fixture.get("stored_after"), StorageCacheUtils.getData(location, "stored"))
                                        && java.util.Objects.equals(fixture.get("type"), StorageCacheUtils.getData(location, "type"))
                                        && java.util.Objects.equals(fixture.get("input"), encode(menu.getItemInSlot(10)))
                                        && java.util.Objects.equals(fixture.get("output_a"), encode(menu.getItemInSlot(13)))
                                        && java.util.Objects.equals(fixture.get("output_b"), encode(menu.getItemInSlot(16)));
                                withdrawals.add(Map.of("name", fixture.get("name"), "passed", retained));
                                return (Void) null;
                            }));
                }));
            }
            return chain;
        } catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
    }

    private record WithdrawalSpec(String name, int stored, String mode, int delivered, boolean cancelled) {}

    private CompletableFuture<Void> readChecks() {
        try {
            List<Map<String, Object>> saved = JSON.fromJson(Files.readString(getDataFolder().toPath()
                    .resolve("restart-fixtures.json")), new TypeToken<List<Map<String, Object>>>() {}.getType());
            if (saved == null || saved.size() != 17) throw new IllegalStateException("Missing restart fixtures");
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (Map<String, Object> fixture : saved) {
                chain = chain.thenCompose(ignored -> ownerCompose(() -> {
                    Location location = new Location(world, ((Number) fixture.get("x")).intValue(),
                            ((Number) fixture.get("y")).intValue(), ((Number) fixture.get("z")).intValue());
                    SlimefunBlockData data = blocks.getBlockData(location);
                    if (data == null) throw new IllegalStateException("Persisted furnace missing");
                    if (!data.isDataLoaded()) blocks.loadBlockData(data);
                    return waitUntil(() -> data.isDataLoaded() && data.getBlockMenu() != null, 100)
                            .thenCompose(ready -> owner(() -> {
                                boolean before = matches(fixture, location, data);
                                furnace.getBlockTicker().tick(location.getBlock(), furnace, data);
                                boolean after = matches(fixture, location, data);
                                results.add(Map.of("name", "restart-" + fixture.get("name"), "before_tick_retained", before,
                                        "after_tick_retained", after, "passed", before && after));
                                return (Void) null;
                            }));
                }));
            }
            return chain.thenCompose(ignored -> ownerCompose(this::readWithdrawalChecks));
        } catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
    }

    private boolean matches(Map<String, Object> fixture, Location location, SlimefunBlockData data) {
        BlockMenu menu = data.getBlockMenu();
        return furnace.getId().equals(data.getSfId())
                && fixture.get("stored").equals(StorageCacheUtils.getData(location, "stored"))
                && fixture.get("type").equals(StorageCacheUtils.getData(location, "type"))
                && java.util.Objects.equals(fixture.get("input"), encode(menu.getItemInSlot(10)))
                && java.util.Objects.equals(fixture.get("output_a"), encode(menu.getItemInSlot(13)))
                && java.util.Objects.equals(fixture.get("output_b"), encode(menu.getItemInSlot(16)));
    }

    private ItemStack input(String kind, int amount, String marker) {
        if (kind.equals("VANILLA_IRON")) return new ItemStack(Material.IRON_INGOT, amount);
        if (kind.equals("CUSTOM_IRON")) return rich(new ItemStack(Material.IRON_INGOT, amount), marker);
        SlimefunItem registered = SlimefunItem.getById(kind.equals("GOLD4K") ? SlimefunItems.GOLD_4K.getItemId() : kind);
        if (registered == null) throw new IllegalStateException("Native input registration missing: " + kind);
        ItemStack item = registered.getItem().clone(); item.setAmount(amount);
        item = rich(item, marker);
        if (SlimefunItem.getByItem(item) != registered) throw new IllegalStateException("Rich input lost its original identity");
        return item;
    }

    private ItemStack rich(ItemStack item, String marker) {
        var meta = item.getItemMeta();
        meta.lore(List.of(Component.text("Preserve native capacity fixture " + marker).insertion("native-insertion")));
        meta.getPersistentDataContainer().set(new NamespacedKey(this, "owner"), PersistentDataType.LONG, 9_007_199_254_741_111L);
        meta.getPersistentDataContainer().set(new NamespacedKey(this, "payload"), PersistentDataType.BYTE_ARRAY, new byte[] {0, 127, -1, 42});
        item.setItemMeta(meta); return item;
    }

    private static String encode(ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() == 0 ? null
                : Base64.getEncoder().encodeToString(item.serializeAsBytes());
    }

    private void finish(String phase, Throwable failure) {
        while (failure != null && failure.getCause() != null) failure = failure.getCause();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schema", 1); report.put("phase", phase); report.put("run_token", token);
        report.put("pid", ProcessHandle.current().pid()); report.put("server", Bukkit.getVersion());
        report.put("core_version", Slimefun.instance().getPluginMeta().getVersion());
        report.put("addon_version", Bukkit.getPluginManager().getPlugin("FluffyMachines").getPluginMeta().getVersion());
        report.put("loaded_binaries", loadedBinaries);
        report.put("registered_ticker_present", furnace != null && furnace.getBlockTicker() != null);
        report.put("ticker_is_synchronized", furnace != null && furnace.getBlockTicker().isSynchronized());
        report.put("cases", results); report.put("withdrawals", withdrawals); report.put("fatal", failure == null ? null : failure.toString());
        report.put("passed", failure == null && results.size() == 17
                && results.stream().allMatch(row -> Boolean.TRUE.equals(row.get("passed"))));
        write(phase + "-result.json", report);
        getLogger().info("FLUFFY_FURNACE_PHASE " + phase + " " + report.get("passed"));
        if (failure != null) failure.printStackTrace();
    }

    private void write(String name, Object value) {
        try { Files.createDirectories(getDataFolder().toPath()); Files.writeString(getDataFolder().toPath().resolve(name), JSON.toJson(value)); }
        catch (Exception failure) { throw new IllegalStateException("Cannot retain native evidence", failure); }
    }

    private static Map<String, Object> loadedSource(Class<?> type) throws Exception {
        Path path = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!Files.isRegularFile(path)) throw new IllegalStateException("Loaded plugin source is not a JAR");
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        String jarHash = java.util.HexFormat.of().formatHex(digest.digest(Files.readAllBytes(path)));
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        String classHash;
        try (var input = type.getResourceAsStream(resource)) {
            if (input == null) throw new IllegalStateException("Loaded class resource missing");
            classHash = java.util.HexFormat.of().formatHex(digest.digest(input.readAllBytes()));
        }
        return Map.of("path", path.toString(), "sha256", jarHash, "size", Files.size(path),
                "class_name", type.getName(), "class_sha256", classHash);
    }

    private <T> CompletableFuture<T> owner(Supplier<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Runnable run = () -> { try { result.complete(action.get()); } catch (Throwable failure) { result.completeExceptionally(failure); } };
        if (Bukkit.isPrimaryThread()) run.run(); else Bukkit.getScheduler().runTask(this, run);
        return result;
    }

    private <T> CompletableFuture<T> ownerCompose(Supplier<CompletableFuture<T>> action) { return owner(action).thenCompose(value -> value); }

    private CompletableFuture<Void> waitUntil(BooleanSupplier condition, int ticks) {
        return owner(condition::getAsBoolean).thenCompose(ready -> {
            if (ready) return CompletableFuture.completedFuture(null);
            if (ticks <= 0) return CompletableFuture.failedFuture(new IllegalStateException("Native data load timed out"));
            CompletableFuture<Void> wait = new CompletableFuture<>();
            Bukkit.getScheduler().runTaskLater(this, () -> wait.complete(null), 1);
            return wait.thenCompose(ignored -> waitUntil(condition, ticks - 1));
        });
    }

    @Override public void onDisable() { for (World loaded : Bukkit.getWorlds()) loaded.removePluginChunkTickets(this); }
    private record Spec(String name, String type, int stored, String input, int amount, boolean consume) {}
}
