package audit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerBackpack;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerProfile;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.libraries.dough.protection.Interaction;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Chest;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/** Disposable public-input/observation fixture; no Dolly helper or persistence write is invoked. */
public final class DollyConnectedProbe extends JavaPlugin implements Listener {
    private static final Gson JSON = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    private static final Gson LINE = new GsonBuilder().serializeNulls().create();
    private static final LegacyComponentSerializer AMP = LegacyComponentSerializer.legacyAmpersand();
    private static final LegacyComponentSerializer SECTION = LegacyComponentSerializer.legacySection();
    private final String phase = System.getProperty("dolly.phase", "invalid");
    private final Map<String, Active> active = new LinkedHashMap<>();
    private final List<Map<String, Object>> events = new ArrayList<>();
    private final List<Map<String, Object>> loadedEvents = new ArrayList<>();
    private final java.util.Set<String> terrainReady = new java.util.HashSet<>();
    private World world;
    private SlimefunItem dolly;

    private record Scenario(String id, String player, int x, boolean doubled, boolean offhand, Material material) {
        int slot() { return offhand ? 40 : 3; }
        String lock() { return doubled ? "Dolly equal legacy lock" : ""; }
        String title() { return "Dolly " + id + " chest"; }
    }
    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario("single", "DollySingle", 64, false, false, Material.CHEST),
            new Scenario("double", "DollyDouble", 80, true, false, Material.CHEST),
            new Scenario("offhand", "DollyOffhand", 96, false, true, Material.TRAPPED_CHEST));
    private static final class Active {
        Scenario scenario; Player player; Map<String, Object> fixture, before;
        ItemStack captured; Object originalNative; int events, monitorTick = -1;
        boolean pendingAtMonitor, resolving; BukkitTask poll, arming;
        ReadBarrier readBarrier;
        Map<String, Object> eventObservation = new LinkedHashMap<>();
    }

    /** Occupies the existing readers without replacing an executor, cache, future or stored value. */
    private static final class ReadBarrier {
        final ThreadPoolExecutor executor;
        final int workers;
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger entered = new AtomicInteger(), exited = new AtomicInteger();
        final AtomicBoolean timedOut = new AtomicBoolean(), interrupted = new AtomicBoolean();
        final java.util.Set<String> threads = ConcurrentHashMap.newKeySet();
        final long startedNanos = System.nanoTime();
        long armedNanos, monitorNanos, releasedNanos;
        int armedTick = -1, monitorTick = -1, releaseTick = -1, queuedBefore = -1, queuedAtMonitor = -1;
        boolean releasedNormally;

        ReadBarrier(ThreadPoolExecutor executor) {
            this.executor = executor;
            workers = executor.getMaximumPoolSize();
            require(workers > 0 && workers <= 16 && executor.getCorePoolSize() == workers,
                    "Known bounded fixed native read pool required");
        }

        void arm() {
            try {
                for (int i = 0; i < workers; i++) executor.execute(() -> {
                    threads.add(Thread.currentThread().getName()); entered.incrementAndGet();
                    try {
                        if (!release.await(30, TimeUnit.SECONDS)) timedOut.set(true);
                    } catch (InterruptedException failure) {
                        interrupted.set(true); Thread.currentThread().interrupt();
                    } finally { exited.incrementAndGet(); }
                });
            } catch (RuntimeException failure) { release.countDown(); throw failure; }
        }

        void requireHealthy() {
            require(!timedOut.get() && !interrupted.get()
                    && System.nanoTime() - startedNanos < TimeUnit.SECONDS.toNanos(20),
                    "Read barrier timed out or was interrupted");
        }

        void requireHeld() {
            requireHealthy();
            require(entered.get() == workers && exited.get() == 0 && release.getCount() == 1,
                    "Every actual read worker must still be held");
        }

        Map<String, Object> receipt() {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("executor_class", executor.getClass().getName()); r.put("workers", workers);
            r.put("entered", entered.get()); r.put("exited", exited.get());
            r.put("threads", threads.stream().sorted().toList());
            r.put("armed_tick", armedTick); r.put("monitor_tick", monitorTick); r.put("release_tick", releaseTick);
            r.put("armed_nanos", armedNanos); r.put("monitor_nanos", monitorNanos); r.put("released_nanos", releasedNanos);
            r.put("queued_before", queuedBefore); r.put("queued_at_monitor", queuedAtMonitor);
            r.put("released_normally", releasedNormally); r.put("timed_out", timedOut.get()); r.put("interrupted", interrupted.get());
            return r;
        }
    }

    @Override public void onEnable() {
        try {
            require(List.of("seed", "place", "empty", "reuse", "replace", "verify").contains(phase), "Explicit known phase required");
            Files.createDirectories(getDataFolder().toPath());
            world = Bukkit.getWorlds().getFirst();
            dolly = SlimefunItem.getById("DOLLY");
            require(dolly != null && dolly.getClass().getName().equals("io.ncbpfluffybear.fluffymachines.items.tools.Dolly"), "Actual registered Dolly required");
            Bukkit.getPluginManager().registerEvents(this, this);
            Map<String, Object> env = new LinkedHashMap<>();
            env.put("phase", phase); env.put("pid", ProcessHandle.current().pid());
            env.put("core", Slimefun.instance().getDescription().getVersion());
            env.put("addon", Bukkit.getPluginManager().getPlugin("FluffyMachines").getDescription().getVersion());
            env.put("server", Bukkit.getVersion()); env.put("dolly_class", dolly.getClass().getName());
            write(phase + "-environment.json", env);
            getLogger().info("DOLLY_CONNECTED_PROBE_READY " + phase);
        } catch (Throwable failure) { fail(failure); }
    }
    @Override public void onDisable() {
        releaseBarriers();
        for (World w : Bukkit.getWorlds()) w.removePluginChunkTickets(this);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void joined(PlayerJoinEvent event) {
        lifecycle("join", event.getPlayer());
        Player p = event.getPlayer();
        if (SCENARIOS.stream().noneMatch(s -> s.player.equals(p.getName()))) return;
        new org.bukkit.scheduler.BukkitRunnable() {
            int ticks;
            @Override public void run() {
                try {
                    require(++ticks < 240 && p.isOnline() && p.isConnected(), "Normal connected join/profile readiness");
                    if (terrainReady.contains(p.getName()) && PlayerProfile.find(p).isPresent() && dolly.canUse(p, false)) {
                        write(phase + "-joined-" + p.getName() + ".json", Map.of("player", p.getName(), "uuid", p.getUniqueId().toString(), "profile_loaded", true, "eligible", true, "client_loaded_without_timeout", true));
                        cancel();
                    }
                } catch (Throwable failure) { cancel(); fail(failure); }
            }
        }.runTaskTimer(this, 1L, 1L);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) { lifecycle("quit", event.getPlayer()); }
    @EventHandler(priority = EventPriority.MONITOR)
    public void clientLoaded(io.papermc.paper.event.player.PlayerClientLoadedWorldEvent event) {
        Player p = event.getPlayer();
        if (SCENARIOS.stream().noneMatch(s -> s.player.equals(p.getName()))) return;
        try {
            loadedEvents.add(Map.of("phase", phase, "player", p.getName(), "uuid", p.getUniqueId().toString(),
                    "timeout", event.isTimeout(), "tick", Bukkit.getCurrentTick()));
            write(phase + "-world-loaded.json", loadedEvents);
            if (!event.isTimeout()) terrainReady.add(p.getName());
        } catch (Throwable failure) { fail(failure); }
    }
    private void lifecycle(String kind, Player player) {
        if (SCENARIOS.stream().noneMatch(s -> s.player.equals(player.getName()))) return;
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("event", kind); row.put("player", player.getName()); row.put("uuid", player.getUniqueId().toString());
            row.put("phase", phase); row.put("tick", Bukkit.getCurrentTick()); row.put("online", player.isOnline());
            row.put("connected", player.isConnected()); row.put("inventory", encode(player.getInventory()));
            row.put("ender", encode(player.getEnderChest())); row.put("selected_slot", player.getInventory().getHeldItemSlot());
            events.add(row); write(phase + "-lifecycle.json", events);
        } catch (Throwable failure) { fail(failure); }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender) || args.length != 1) return false;
        try {
            Scenario s = SCENARIOS.stream().filter(v -> v.id.equals(args[0])).findFirst().orElseThrow();
            require(!active.containsKey(s.player), "Duplicate fixture command");
            Player player = Bukkit.getPlayerExact(s.player);
            require(player != null && player.isOnline() && player.isConnected(), "Real connected player required");
            require(PlayerProfile.find(player).isPresent(), "Normal join/profile callback must finish first");
            require(dolly.canUse(player, false), "Configured item/world/research/permission eligibility required");
            Active a = new Active(); a.scenario = s; a.player = player; active.put(s.player, a);
            for (int x = s.x - 1; x <= s.x + 5; x += 3) for (int z = 63; z <= 71; z += 3)
                world.getChunkAt(x >> 4, z >> 4).addPluginChunkTicket(this);
            if (phase.equals("seed")) setup(a); else restore(a);
        } catch (Throwable failure) { fail(failure); }
        return true;
    }

    private void setup(Active a) throws Exception {
        Scenario s = a.scenario; Player p = a.player;
        p.setGameMode(GameMode.SURVIVAL); p.setInvulnerable(true); p.setFoodLevel(20);
        // Public fixture setup occurs only before the original interaction.
        for (int x = s.x - 1; x <= s.x + 5; x++) for (int z = 63; z <= 71; z++) {
            world.getBlockAt(x, 3, z).setType(Material.STONE, false);
            for (int y = 4; y <= 6; y++) world.getBlockAt(x, y, z).setType(Material.AIR, false);
        }
        chest(source(s), s.material, s.doubled ? org.bukkit.block.data.type.Chest.Type.RIGHT : org.bukkit.block.data.type.Chest.Type.SINGLE, s);
        if (s.doubled) chest(source(s).getRelative(BlockFace.EAST), s.material, org.bukkit.block.data.type.Chest.Type.LEFT, s);
        Inventory storage = ((Chest) source(s).getState()).getInventory();
        require(storage.getSize() == (s.doubled ? 54 : 27), "Actual connected native chest layout required");
        storage.clear(); storage.setItem(0, rich(Material.DIAMOND, 17, s.id + "-source0"));
        storage.setItem(13, rich(Material.GOLD_INGOT, 64, s.id + "-source13"));
        storage.setItem(26, rich(Material.NETHERITE_INGOT, 3, s.id + "-source26"));
        if (s.doubled) { storage.setItem(27, rich(Material.EMERALD, 11, s.id + "-source27")); storage.setItem(53, rich(Material.BOOK, 7, s.id + "-source53")); }
        Block sentinel = sentinel(s); sentinel.setType(Material.CHEST, false);
        Inventory sentinelInv = ((Chest) sentinel.getState()).getBlockInventory(); sentinelInv.clear();
        sentinelInv.setItem(2, rich(Material.LAPIS_LAZULI, 23, s.id + "-sentinel"));
        p.getInventory().clear(); p.getEnderChest().clear();
        require(p.getInventory().getSize() == 43, "Full 43-slot native inventory required");
        for (int slot : new int[] {0, 1, 9, 17, 26, 35}) p.getInventory().setItem(slot, rich(Material.IRON_INGOT, slot + 1, s.id + "-player" + slot));
        p.getInventory().setItem(39, rich(Material.LEATHER_HELMET, 1, s.id + "-helmet"));
        p.getInventory().setItem(3, rich(Material.STICK, 2, s.id + "-inert-main-sentinel"));
        p.getInventory().setItem(40, rich(Material.STICK, 5, s.id + "-off-sentinel"));
        p.getEnderChest().setItem(0, rich(Material.REDSTONE, 19, s.id + "-ender0"));
        p.getEnderChest().setItem(26, rich(Material.QUARTZ, 37, s.id + "-ender26"));
        ItemStack item = dolly.getItem().clone(); var meta = item.getItemMeta();
        richPdc(meta.getPersistentDataContainer(), s.id + "-dolly");
        var lore = new ArrayList<>(meta.lore()); lore.add(Component.text("Unrelated rich Dolly line", NamedTextColor.GOLD)); meta.lore(lore);
        var model = meta.getCustomModelDataComponent(); model.setFloats(List.of(8140301F)); meta.setCustomModelDataComponent(model);
        item.setItemMeta(meta); p.getInventory().setItem(s.slot(), item); p.getInventory().setHeldItemSlot(3);
        p.updateInventory();
        require(Slimefun.getProtectionManager().hasPermission(p, source(s).getLocation(), Interaction.BREAK_BLOCK), "Actual configured pickup protection must allow fixture");
        a.fixture = new LinkedHashMap<>(); a.fixture.put("case", s.id); a.fixture.put("player", s.player); a.fixture.put("uuid", p.getUniqueId().toString());
        a.fixture.put("dolly_slot", s.slot()); a.fixture.put("source_items", encode(storage)); a.fixture.put("source_halves", halves(source(s), s));
        a.fixture.put("original_dolly", enc(p.getInventory().getItem(s.slot())));
        a.fixture.put("registered_usable", dolly.canUse(p, false)); a.fixture.put("has_research", dolly.hasResearch());
        a.fixture.put("initial_profile_backpack_num", PlayerProfile.find(p).orElseThrow().getBackpackCount());
        ready(a, source(s), BlockFace.SOUTH);
    }

    private void restore(Active a) throws Exception {
        Scenario s = a.scenario; Player p = a.player;
        a.fixture = read("seed-" + s.id + ".json");
        require(p.getUniqueId().toString().equals(a.fixture.get("uuid")), "Original real player UUID retained");
        String previousPhase = switch (phase) {
            case "place" -> "seed";
            case "empty" -> "place";
            case "reuse" -> "empty";
            case "replace" -> "reuse";
            case "verify" -> "replace";
            default -> throw new IllegalStateException("Unexpected restore phase");
        };
        Map<String, Object> previous = map(read(previousPhase + "-" + s.id + ".json").get("after"));
        Map<String, Object> current = snapshot(a);
        Map<String, Object> passive = new LinkedHashMap<>(); passive.put("expected", previous); passive.put("actual", current);
        a.fixture.put("passive_" + phase, passive);
        require(equalItems(list(previous.get("player")), list(current.get("player"))), "Player inventory passive restart parity");
        require(equalItems(list(previous.get("ender")), list(current.get("ender"))), "Ender inventory passive restart parity");
        require(equalItems(list(previous.get("sentinel")), list(current.get("sentinel"))), "Sentinel inventory passive restart parity");
        require(previous.get("world").equals(current.get("world")), "Full bounded world passive restart parity");
        require(number(previous.get("selected")) == p.getInventory().getHeldItemSlot(), "Selected slot passive restart parity");
        String uuid = PlayerBackpack.getBackpackUUID(p.getInventory().getItem(s.slot()).getItemMeta()).orElseThrow();
        require(uuid.equals(a.fixture.get("backpack_uuid")), "Original backpack binding survives reconnect");
        a.fixture.put("backpack_cached_before_" + phase, cached(uuid));
        require(!cached(uuid), "No pre-placement/pre-verification warming of cold backpack");
        if (phase.equals("verify")) {
            a.before = current;
            resolveAndComplete(a);
        } else if (phase.equals("reuse")) {
            require(Slimefun.getProtectionManager().hasPermission(p, target(s).getLocation(), Interaction.BREAK_BLOCK), "Configured reused pickup protection must allow fixture");
            ready(a, target(s), BlockFace.SOUTH);
        } else {
            Block destination = phase.equals("place") ? target(s) : source(s);
            require(Slimefun.getProtectionManager().hasPermission(p, destination.getLocation(), Interaction.PLACE_BLOCK), "Configured place protection must allow fixture");
            ready(a, destination.getRelative(BlockFace.DOWN), BlockFace.UP);
        }
    }

    private void ready(Active a, Block clicked, BlockFace face) throws Exception {
        Player p = a.player; Scenario s = a.scenario;
        int z = clicked.getZ();
        require(p.teleport(new Location(world, s.x + 0.5, 4, z + 2.5, 180, 25)), "Public player teleport to reachable fixture succeeded");
        a.before = snapshot(a); a.originalNative = nativeHandle(p.getInventory().getItem(s.slot()));
        Map<String, Object> ready = new LinkedHashMap<>();
        ready.put("case", s.id); ready.put("phase", phase); ready.put("player", s.player); ready.put("slot", s.slot());
        ready.put("hand", s.offhand ? 1 : 0); ready.put("location", List.of(clicked.getX(), clicked.getY(), clicked.getZ()));
        ready.put("direction", face == BlockFace.UP ? 1 : 3); ready.put("pid", ProcessHandle.current().pid());
        ready.put("cursor", face == BlockFace.UP ? List.of(0.5, 1.0, 0.5) : List.of(0.5, 0.5, 1.0));
        ready.put("before", a.before); ready.put("usable", dolly.canUse(p, false));
        if (List.of("place", "reuse", "replace").contains(phase)) {
            var controller = Slimefun.getDatabaseManager().getProfileDataController();
            Field field = controller.getClass().getSuperclass().getDeclaredField("readExecutor"); field.setAccessible(true);
            require(field.get(controller) instanceof ThreadPoolExecutor, "Actual native read executor required");
            a.readBarrier = new ReadBarrier((ThreadPoolExecutor) field.get(controller));
            a.readBarrier.arm();
            a.arming = Bukkit.getScheduler().runTaskTimer(this, () -> {
                try {
                    ReadBarrier b = a.readBarrier; b.requireHealthy();
                    if (b.armedTick >= 0) return;
                    if (b.entered.get() != b.workers) return;
                    b.requireHeld(); require(b.executor.getQueue().isEmpty(), "Native reader queue must be idle before the click");
                    b.armedTick = Bukkit.getCurrentTick(); b.armedNanos = System.nanoTime();
                    // The client receives readiness only once every real reader is occupied.
                    write(phase + "-ready-" + s.id + ".json", ready);
                } catch (Throwable failure) { fail(failure); }
            }, 1L, 1L);
        } else write(phase + "-ready-" + s.id + ".json", ready);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void beforeInteraction(PlayerInteractEvent e) {
        Active a = active.get(e.getPlayer().getName());
        if (a == null || phase.equals("verify") || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        try {
            require(e.getHand() == (a.scenario.offhand ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND), "Actual packet used expected hand");
            require(++a.events == 1, "One actual interaction admitted per fixture stage");
            if (a.readBarrier != null) {
                a.readBarrier.requireHeld();
                require(a.readBarrier.armedTick >= 0, "Read barrier armed before actual interaction");
                a.readBarrier.queuedBefore = a.readBarrier.executor.getQueue().size();
                require(a.readBarrier.queuedBefore == 0, "No unrelated queued reader before connected click");
                require(!cached((String) a.fixture.get("backpack_uuid")), "Backpack remains cold at connected click");
            }
            a.captured = e.getItem(); Object handle = nativeHandle(a.captured);
            a.eventObservation.put("event_item_class", a.captured.getClass().getName());
            a.eventObservation.put("event_native_is_original", handle == a.originalNative);
            a.eventObservation.put("event_native_is_current_hand", handle == nativeHandle(e.getPlayer().getInventory().getItem(a.scenario.slot())));
            a.eventObservation.put("wrapper_identity", System.identityHashCode(a.captured));
            a.eventObservation.put("native_identity", System.identityHashCode(handle));
            a.eventObservation.put("online", e.getPlayer().isOnline()); a.eventObservation.put("connected", e.getPlayer().isConnected());
            a.eventObservation.put("hand", e.getHand().name()); a.eventObservation.put("tick_before", Bukkit.getCurrentTick());
            a.eventObservation.put("nanos_before", System.nanoTime());
            a.eventObservation.put("item_before", enc(a.captured));
        } catch (Throwable failure) { fail(failure); }
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void afterInteraction(PlayerInteractEvent e) {
        Active a = active.get(e.getPlayer().getName());
        if (a == null || a.captured == null || phase.equals("verify") || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        try {
            a.monitorTick = Bukkit.getCurrentTick(); a.pendingAtMonitor = !effectComplete(a);
            a.eventObservation.put("use_item", e.useItemInHand().name()); a.eventObservation.put("use_block", e.useInteractedBlock().name());
            a.eventObservation.put("operation_pending_at_monitor", operationPending(a.player));
            a.eventObservation.put("pending_at_monitor", a.pendingAtMonitor); a.eventObservation.put("monitor_snapshot", snapshot(a));
            if (a.readBarrier != null) {
                ReadBarrier b = a.readBarrier; b.requireHeld(); b.monitorTick = a.monitorTick; b.monitorNanos = System.nanoTime();
                b.queuedAtMonitor = b.executor.getQueue().size();
                a.eventObservation.put("read_barrier_held_at_monitor", true);
                a.eventObservation.put("backpack_cold_at_monitor", !cached((String) a.fixture.get("backpack_uuid")));
                require(b.queuedAtMonitor > b.queuedBefore && a.pendingAtMonitor && operationPending(a.player)
                        && Boolean.TRUE.equals(a.eventObservation.get("backpack_cold_at_monitor")),
                        "Actual cold Dolly read must be pending behind the causal barrier");
                // Packet dispatch can precede this tick's scheduler heartbeat; a zero-delay task
                // may still observe the event tick. Two scheduler ticks preserve a strict boundary.
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    try {
                        b.requireHeld(); require(Bukkit.getCurrentTick() > b.monitorTick
                                && !effectComplete(a) && operationPending(a.player), "Release follows genuine pending interaction");
                        b.releaseTick = Bukkit.getCurrentTick(); b.releasedNanos = System.nanoTime(); b.releasedNormally = true;
                        b.release.countDown(); a.arming.cancel();
                    } catch (Throwable failure) { fail(failure); }
                }, 2L);
            }
            a.poll = Bukkit.getScheduler().runTaskTimer(this, () -> {
                try {
                    require(Bukkit.getCurrentTick() - a.monitorTick < 240, "Dolly completion within bounded native wait");
                    if (a.readBarrier != null) {
                        require(!a.readBarrier.timedOut.get() && !a.readBarrier.interrupted.get(), "Barrier completed normally");
                        if (a.readBarrier.exited.get() != a.readBarrier.workers) return;
                    }
                    if (!a.resolving && effectComplete(a)) {
                        String id = PlayerBackpack.getBackpackUUID(a.player.getInventory().getItem(a.scenario.slot()).getItemMeta()).orElseThrow();
                        if (!savePending(id)) { a.resolving = true; a.poll.cancel(); resolveAndComplete(a); }
                    }
                } catch (Throwable failure) { a.poll.cancel(); fail(failure); }
            }, 1L, 1L);
        } catch (Throwable failure) { fail(failure); }
    }
    private boolean effectComplete(Active a) throws Exception {
        ItemStack item = a.player.getInventory().getItem(a.scenario.slot());
        return switch (phase) {
            case "seed" -> source(a.scenario).getType().isAir() && item.getType() == Material.CHEST_MINECART;
            case "reuse" -> target(a.scenario).getType().isAir() && item.getType() == Material.CHEST_MINECART;
            case "place" -> target(a.scenario).getType() == a.scenario.material && item.getType() == Material.MINECART;
            case "replace" -> source(a.scenario).getType() == a.scenario.material && item.getType() == Material.MINECART;
            case "empty" -> !operationPending(a.player) && source(a.scenario).getType().isAir()
                    && target(a.scenario).getType() == a.scenario.material && item.getType() == Material.MINECART;
            default -> throw new IllegalStateException("No completion polling in passive phase");
        };
    }
    private void resolveAndComplete(Active a) {
        PlayerBackpack.getAsync(a.player.getInventory().getItem(a.scenario.slot())).whenComplete((bp, failure) ->
            Bukkit.getScheduler().runTask(this, () -> {
                try { if (failure != null) throw new IllegalStateException("Public backpack observation failed", failure);
                    require(bp != null, "Actual saved/resolved backpack exists"); complete(a, bp);
                } catch (Throwable problem) { fail(problem); }
            }));
    }

    private void complete(Active a, PlayerBackpack bp) throws Exception {
        Scenario s = a.scenario; Player p = a.player;
        Map<String, Object> after = snapshot(a); List<String> backpack = encode(bp.getInventory());
        List<String> expectedBackpack = new ArrayList<>(java.util.Collections.nCopies(54, ""));
        boolean carrying = phase.equals("seed") || phase.equals("reuse");
        if (carrying) {
            List<String> source = list(a.fixture.get("source_items")); for (int i = 0; i < source.size(); i++) expectedBackpack.set(i, source.get(i));
            if (!s.doubled) expectedBackpack.set(27, enc(emptyMarker()));
        } else expectedBackpack.set(0, enc(emptyMarker()));
        ItemStack original = dec((String) a.fixture.get("original_dolly"));
        ItemStack expectedDolly = expectedDolly(original, bp, s, carrying);
        List<String> expectedPlayer = new ArrayList<>(list(a.before.get("player"))); expectedPlayer.set(s.slot(), enc(expectedDolly));
        Map<String, Object> expectedWorld = new LinkedHashMap<>(map(a.before.get("world")));
        if (!phase.equals("verify") && !phase.equals("empty")) {
            if (carrying) {
                Block origin = phase.equals("seed") ? source(s) : target(s);
                for (int n = 0; n < (s.doubled ? 2 : 1); n++) expectedWorld.put(key(origin.getRelative(n, 0, 0)), "minecraft:air");
            }
            else {
                List<?> halves = (List<?>) a.fixture.get("source_halves");
                Block destination = phase.equals("place") ? target(s) : source(s);
                for (int n = 0; n < (s.doubled ? 2 : 1); n++) expectedWorld.put(key(destination.getRelative(n, 0, 0)), map(halves.get(n)).get("block_data"));
            }
        }
        Map<String, Object> checks = new LinkedHashMap<>();
        checks.put("connected_real_player", p.isOnline() && p.isConnected() && Bukkit.getPlayer(p.getUniqueId()) == p);
        checks.put("owner_thread", Bukkit.isPrimaryThread()); checks.put("full_player_inventory", equalItems(expectedPlayer, list(after.get("player"))));
        checks.put("ender_unchanged", equalItems(list(a.before.get("ender")), list(after.get("ender"))));
        checks.put("sentinel_unchanged", equalItems(list(a.before.get("sentinel")), list(after.get("sentinel"))));
        checks.put("full_backpack", bp.getSize() == 54 && equalItems(expectedBackpack, backpack));
        checks.put("world_exact", expectedWorld.equals(after.get("world"))); checks.put("no_item_drops", number(after.get("dropped_items")) == 0);
        checks.put("selected_slot_retained", p.getInventory().getHeldItemSlot() == 3);
        checks.put("owner_binding", bp.getOwner().getUniqueId().equals(p.getUniqueId()) && PlayerBackpack.getOwnerUUID(p.getInventory().getItem(s.slot()).getItemMeta()).orElse("").equals(p.getUniqueId().toString()));
        checks.put("profile_storage_count", PlayerProfile.find(p).orElseThrow().getBackpackCount()
                == (phase.equals("seed") ? number(a.fixture.get("initial_profile_backpack_num")) + 1 : number(a.fixture.get("profile_backpack_num"))));
        if (!phase.equals("verify")) {
            checks.put("actual_event_path", a.events == 1 && Boolean.TRUE.equals(a.eventObservation.get("event_native_is_original")) && Boolean.TRUE.equals(a.eventObservation.get("event_native_is_current_hand")) && "DENY".equals(a.eventObservation.get("use_item")) && "DENY".equals(a.eventObservation.get("use_block")));
            a.eventObservation.put("native_hand_object_retained_after", nativeHandle(a.captured) == nativeHandle(p.getInventory().getItem(s.slot())) && nativeHandle(a.captured) == a.originalNative);
        }
        if (!carrying) {
            Block destination = List.of("place", "empty").contains(phase) ? target(s) : source(s);
            Inventory placed = ((Chest) destination.getState()).getInventory();
            checks.put("placed_full_contents", equalItems(list(a.fixture.get("source_items")), encode(placed)));
            checks.put("placed_halves", sameHalves((List<?>) a.fixture.get("source_halves"), halves(destination, s)));
        }
        if (!phase.equals("seed")) checks.put("same_storage_identity", bp.getUniqueId().toString().equals(a.fixture.get("backpack_uuid")));
        if (phase.equals("empty")) checks.put("empty_refusal_completed_without_mutation", !operationPending(p)
                && equalItems(list(a.before.get("player")), list(after.get("player")))
                && a.before.get("world").equals(after.get("world")));
        Map<String, Object> report = new LinkedHashMap<>(a.fixture);
        report.put("case", s.id); report.put("phase", phase); report.put("pid", ProcessHandle.current().pid());
        report.put("before", a.before); report.put("after", after); report.put("checks", checks);
        report.put("event", a.eventObservation); report.put("complete_tick", Bukkit.getCurrentTick());
        report.put("complete_nanos", System.nanoTime());
        report.put("read_barrier", a.readBarrier == null ? null : a.readBarrier.receipt());
        report.put("expected_player", expectedPlayer); report.put("backpack", backpack); report.put("expected_backpack", expectedBackpack);
        report.put("backpack_uuid", bp.getUniqueId().toString()); report.put("backpack_owner", bp.getOwner().getUniqueId().toString());
        report.put("profile_backpack_num", PlayerProfile.find(p).orElseThrow().getBackpackCount());
        report.put("passed", checks.values().stream().allMatch(Boolean.TRUE::equals));
        write(phase + "-" + s.id + ".json", report);
        getLogger().info("DOLLY_CONNECTED_CASE " + phase + " " + s.id + " " + report.get("passed"));
    }

    private ItemStack expectedDolly(ItemStack original, PlayerBackpack bp, Scenario s, boolean loaded) {
        ItemStack expected = original.withType(loaded ? Material.CHEST_MINECART : Material.MINECART);
        PlayerBackpack.setItemPdc(expected, bp.getUniqueId().toString(), bp.getOwner().getUniqueId().toString());
        var meta = expected.getItemMeta(); var lore = new ArrayList<>(meta.lore());
        int owner = -1; for (int i = 0; i < lore.size(); i++) if (net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(lore.get(i)).startsWith("Owner: ")) owner = i;
        require(owner >= 0, "Original Dolly template owner placeholder present");
        lore.set(owner, AMP.deserialize("&7Owner: " + s.player)); meta.lore(lore); meta.displayName(AMP.deserialize("&bDolly"));
        if (loaded) {
            var pdc = meta.getPersistentDataContainer(); pdc.set(addonKey("dolly_chest_type"), PersistentDataType.STRING, s.material.name());
            if (s.doubled) pdc.set(addonKey("dolly_second_chest_type"), PersistentDataType.STRING, s.material.name());
            if (!s.lock().isEmpty()) pdc.set(addonKey("dolly_chest_lock"), PersistentDataType.STRING, s.lock());
            pdc.set(addonKey("dolly_chest_name"), PersistentDataType.STRING, s.title());
        }
        expected.setItemMeta(meta); return expected;
    }
    private ItemStack emptyMarker() { return io.ncbpfluffybear.fluffymachines.utils.Utils.buildNonInteractable(Material.DIRT, "&4&lError", "&cThis Dolly is empty."); }
    private NamespacedKey addonKey(String key) { return new NamespacedKey(Bukkit.getPluginManager().getPlugin("FluffyMachines"), key); }
    private void chest(Block block, Material material, org.bukkit.block.data.type.Chest.Type type, Scenario s) {
        block.setType(material, false); var data = (org.bukkit.block.data.type.Chest) block.getBlockData();
        data.setFacing(BlockFace.SOUTH); data.setType(type); block.setBlockData(data, false);
        Chest state = (Chest) block.getState(); state.setLock(s.lock().isEmpty() ? null : s.lock()); state.customName(Component.text(s.title())); state.update(true, false);
    }
    private Map<String, Object> snapshot(Active a) {
        Map<String, Object> m = new LinkedHashMap<>(); Player p = a.player; Scenario s = a.scenario;
        m.put("player", encode(p.getInventory())); m.put("ender", encode(p.getEnderChest()));
        m.put("sentinel", encode(((Chest) sentinel(s).getState()).getBlockInventory()));
        m.put("selected", p.getInventory().getHeldItemSlot()); Map<String, Object> blocks = new LinkedHashMap<>();
        for (int x = s.x - 1; x <= s.x + 5; x++) for (int z = 63; z <= 71; z++) for (int y = 3; y <= 6; y++) {
            Block b = world.getBlockAt(x, y, z); blocks.put(key(b), b.getBlockData().getAsString());
        }
        m.put("world", blocks); m.put("source_halves", halves(source(s), s)); m.put("target_halves", halves(target(s), s));
        m.put("dropped_items", world.getEntitiesByClass(Item.class).stream().filter(e -> Math.abs(e.getLocation().getX() - s.x) < 8 && Math.abs(e.getLocation().getZ() - 67) < 8).count());
        return m;
    }
    private List<Map<String, Object>> halves(Block first, Scenario s) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int n = 0; n < (s.doubled ? 2 : 1); n++) {
            Block b = first.getRelative(n, 0, 0); Map<String, Object> row = new LinkedHashMap<>(); row.put("material", b.getType().name()); row.put("block_data", b.getBlockData().getAsString());
            if (b.getState() instanceof Chest chest) {
                row.put("lock", chest.getLock()); row.put("custom_name", chest.customName() == null ? null : SECTION.serialize(chest.customName()));
                row.put("items", encode(chest.getBlockInventory()));
                ItemStack carrier = new ItemStack(b.getType()); BlockStateMeta meta = (BlockStateMeta) carrier.getItemMeta(); meta.setBlockState(chest.copy()); carrier.setItemMeta(meta); row.put("full_state_item", enc(carrier));
            }
            out.add(row);
        }
        return out;
    }
    private boolean sameHalves(List<?> expected, List<Map<String, Object>> actual) {
        if (expected.size() != actual.size()) return false;
        for (int i = 0; i < expected.size(); i++) {
            Map<String, Object> a = map(expected.get(i)), b = actual.get(i);
            for (String key : List.of("material", "block_data", "lock", "custom_name")) if (!java.util.Objects.equals(a.get(key), b.get(key))) return false;
            if (!equalItems(list(a.get("items")), list(b.get("items")))) return false;
            if (!dec((String) a.get("full_state_item")).equals(dec((String) b.get("full_state_item")))) return false;
        }
        return true;
    }
    private ItemStack rich(Material material, int amount, String id) {
        ItemStack item = new ItemStack(material, amount); var meta = item.getItemMeta();
        meta.displayName(Component.text(id, NamedTextColor.AQUA)); meta.lore(List.of(Component.text("Native exact payload", NamedTextColor.GOLD)));
        richPdc(meta.getPersistentDataContainer(), id); item.setItemMeta(meta); return item;
    }
    private void richPdc(org.bukkit.persistence.PersistentDataContainer pdc, String id) {
        pdc.set(new NamespacedKey(this, "fixture"), PersistentDataType.STRING, id);
        pdc.set(new NamespacedKey(this, "counter"), PersistentDataType.LONG, 9_007_199_254_741_111L);
        pdc.set(new NamespacedKey(this, "bytes"), PersistentDataType.BYTE_ARRAY, new byte[] {0, 1, -1, 7});
        pdc.set(new NamespacedKey(this, "ints"), PersistentDataType.INTEGER_ARRAY, new int[] {7, -4, Integer.MAX_VALUE});
    }
    private boolean cached(String uuid) throws Exception {
        var controller = Slimefun.getDatabaseManager().getProfileDataController(); Field f = controller.getClass().getDeclaredField("backpackCache"); f.setAccessible(true);
        Object cache = f.get(controller); var method = cache.getClass().getDeclaredMethod("peek", String.class); method.setAccessible(true);
        return method.invoke(cache, uuid) != null; // read-only observation, no cache insertion/eviction
    }
    private boolean savePending(String uuid) throws Exception {
        var controller = Slimefun.getDatabaseManager().getProfileDataController(); Field f = controller.getClass().getDeclaredField("backpackSaveChains"); f.setAccessible(true);
        Map<?, ?> chains = (Map<?, ?>) f.get(controller);
        synchronized (chains) { Object future = chains.get(uuid); return future instanceof CompletableFuture<?> value && !value.isDone(); }
    }
    private boolean operationPending(Player player) throws Exception {
        Field field = dolly.getClass().getDeclaredField("activeOperations"); field.setAccessible(true);
        return ((java.util.Set<?>) field.get(dolly)).contains(player.getUniqueId()); // read-only completion observation
    }
    private static Object nativeHandle(ItemStack item) throws Exception {
        require(item != null && item.getClass().getName().equals("org.bukkit.craftbukkit.inventory.CraftItemStack"), "Native CraftItemStack mirror required");
        Field f = item.getClass().getDeclaredField("handle"); f.setAccessible(true); return f.get(item);
    }
    private Block source(Scenario s) { return world.getBlockAt(s.x, 4, 64); }
    private Block target(Scenario s) { return world.getBlockAt(s.x, 4, 68); }
    private Block sentinel(Scenario s) { return world.getBlockAt(s.x + 4, 4, 70); }
    private static String key(Block b) { return b.getX() + "," + b.getY() + "," + b.getZ(); }
    private static String enc(ItemStack item) { return item == null || item.getType().isAir() ? "" : Base64.getEncoder().encodeToString(item.serializeAsBytes()); }
    private static ItemStack dec(String encoded) { return encoded == null || encoded.isEmpty() ? null : ItemStack.deserializeBytes(Base64.getDecoder().decode(encoded)); }
    private static List<String> encode(Inventory inv) { List<String> out = new ArrayList<>(); for (int i = 0; i < inv.getSize(); i++) out.add(enc(inv.getItem(i))); return out; }
    private static boolean equalItems(List<String> a, List<String> b) { if (a.size() != b.size()) return false; for (int i = 0; i < a.size(); i++) if (!java.util.Objects.equals(dec(a.get(i)), dec(b.get(i)))) return false; return true; }
    private static int number(Object value) { return ((Number) value).intValue(); }
    private static Map<String, Object> map(Object value) { return JSON.fromJson(JSON.toJson(value), new TypeToken<LinkedHashMap<String, Object>>() {}.getType()); }
    private static List<String> list(Object value) { return JSON.fromJson(JSON.toJson(value), new TypeToken<ArrayList<String>>() {}.getType()); }
    private Map<String, Object> read(String name) throws Exception { return JSON.fromJson(Files.readString(getDataFolder().toPath().resolve(name)), new TypeToken<LinkedHashMap<String, Object>>() {}.getType()); }
    private void write(String name, Object value) throws Exception {
        Path path = getDataFolder().toPath().resolve(name), temporary = path.resolveSibling(name + ".tmp");
        Files.writeString(temporary, JSON.toJson(value) + "\n");
        Files.move(temporary, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
    private void releaseBarriers() {
        for (Active a : active.values()) {
            if (a.readBarrier != null) a.readBarrier.release.countDown();
            if (a.arming != null) a.arming.cancel();
            if (a.poll != null) a.poll.cancel();
        }
    }
    private void fail(Throwable failure) {
        releaseBarriers();
        getLogger().log(java.util.logging.Level.SEVERE, "Dolly fixture failed", failure);
        try { Files.writeString(getDataFolder().toPath().resolve("failure.txt"), phase + ": " + failure + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND); } catch (Exception ignored) { getLogger().severe("Could not retain failure receipt"); }
    }
}
