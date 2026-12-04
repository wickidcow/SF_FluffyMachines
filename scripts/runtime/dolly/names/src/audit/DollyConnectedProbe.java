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

/** Actual loopback refusal input and read-only observation; no transfer or persistence helper calls. */
public final class DollyConnectedProbe extends JavaPlugin implements Listener {
    private static final Gson JSON = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    private static final LegacyComponentSerializer SECTION = LegacyComponentSerializer.legacySection();
    private final String phase = System.getProperty("dolly.phase", "invalid");
    private final Map<String, Active> active = new LinkedHashMap<>();
    private final List<Map<String, Object>> events = new ArrayList<>();
    private final List<Map<String, Object>> loadedEvents = new ArrayList<>();
    private final java.util.Set<String> terrainReady = new java.util.HashSet<>();
    private World world;
    private SlimefunItem dolly;
    private record Scenario(String id, String player, int x, boolean doubled, boolean offhand, int clickedOffset) {
        int slot() { return offhand ? 40 : 3; }
        String lock() { return doubled ? "Dolly equal legacy lock" : ""; }
        String title() { return "Dolly " + id + " chest"; }
        Material material() { return Material.CHEST; }
    }
    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario("primary", "DollyPrimary", 64, true, false, 0),
            new Scenario("secondary", "DollySecondary", 80, true, false, 1),
            new Scenario("rich", "DollyRich", 96, false, true, 0));
    private static final class Active {
        Scenario scenario; Player player; Map<String, Object> fixture, before;
        ItemStack captured; Object originalNative; int events, monitorTick = -1;
        BukkitTask poll;
        Map<String, Object> eventObservation = new LinkedHashMap<>();
    }
    @Override public void onEnable() {
        try {
            require(List.of("seed", "verify").contains(phase), "Explicit known phase required");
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
    @Override public void onDisable() { for (World w : Bukkit.getWorlds()) w.removePluginChunkTickets(this); }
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
            Player p = Bukkit.getPlayerExact(s.player);
            require(p != null && p.isOnline() && p.isConnected(), "Real connected player required");
            require(PlayerProfile.find(p).isPresent() && dolly.canUse(p, false), "Normal eligible joined player required");
            Active a = new Active(); a.scenario = s; a.player = p; active.put(s.player, a);
            for (int x = s.x - 1; x <= s.x + 5; x += 3) for (int z = 63; z <= 71; z += 3)
                world.getChunkAt(x >> 4, z >> 4).addPluginChunkTicket(this);
            if (phase.equals("seed")) setup(a); else restore(a);
            require(Slimefun.getProtectionManager().hasPermission(p, source(s).getLocation(), Interaction.BREAK_BLOCK), "Fixture primary pickup permission is allowed");
            if (s.doubled) require(Slimefun.getProtectionManager().hasPermission(p, source(s).getRelative(BlockFace.EAST).getLocation(), Interaction.BREAK_BLOCK), "Fixture secondary pickup permission is allowed");
            require(PlayerProfile.find(p).orElseThrow().getBackpackCount() == 0, "No initial backpack allocation");
            require(!PlayerBackpack.hasBackpackIdentity(p.getInventory().getItem(s.slot()).getItemMeta()), "Actual Dolly is unbound");
            ready(a);
        } catch (Throwable failure) { fail(failure); }
        return true;
    }

    private void setup(Active a) throws Exception {
        Scenario s = a.scenario; Player p = a.player;
        p.setGameMode(GameMode.SURVIVAL); p.setInvulnerable(true); p.setFoodLevel(20);
        for (int x = s.x - 1; x <= s.x + 5; x++) for (int z = 63; z <= 71; z++) {
            world.getBlockAt(x, 3, z).setType(Material.STONE, false);
            for (int y = 4; y <= 6; y++) world.getBlockAt(x, y, z).setType(Material.AIR, false);
        }
        chest(source(s), s.material(), s.doubled ? org.bukkit.block.data.type.Chest.Type.RIGHT : org.bukkit.block.data.type.Chest.Type.SINGLE, s);
        if (s.doubled) {
            chest(source(s).getRelative(BlockFace.EAST), s.material(), org.bukkit.block.data.type.Chest.Type.LEFT, s);
            Chest second = (Chest) source(s).getRelative(BlockFace.EAST).getState();
            second.customName(Component.text(s.title() + " secondary"));
            require(second.update(true, false), "Distinct plain secondary name setup persisted");
        } else {
            Chest rich = (Chest) source(s).getState();
            rich.customName(Component.text(s.title(), NamedTextColor.AQUA)
                    .hoverEvent(Component.text("Retain the complete native hover"))
                    .insertion("Retain the complete native insertion"));
            require(rich.update(true, false), "Public rich-name setup persisted");
        }
        Inventory storage = ((Chest) source(s).getState()).getInventory();
        require(storage.getSize() == (s.doubled ? 54 : 27), "Real connected chest layout required");
        storage.clear(); storage.setItem(0, rich(Material.DIAMOND, 17, s.id + "-source0"));
        storage.setItem(13, rich(Material.GOLD_INGOT, 64, s.id + "-source13"));
        storage.setItem(26, rich(Material.NETHERITE_INGOT, 3, s.id + "-source26"));
        if (s.doubled) { storage.setItem(27, rich(Material.EMERALD, 11, s.id + "-source27")); storage.setItem(53, rich(Material.BOOK, 7, s.id + "-source53")); }
        Block sentinel = sentinel(s); sentinel.setType(Material.CHEST, false);
        Inventory si = ((Chest) sentinel.getState()).getBlockInventory(); si.clear(); si.setItem(2, rich(Material.LAPIS_LAZULI, 23, s.id + "-sentinel"));
        p.getInventory().clear(); p.getEnderChest().clear();
        require(p.getInventory().getSize() == 43, "Full native 43-slot player inventory required");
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
        item.setItemMeta(meta); p.getInventory().setItem(s.slot(), item); p.getInventory().setHeldItemSlot(3); p.updateInventory();
        a.fixture = new LinkedHashMap<>(); a.fixture.put("case", s.id); a.fixture.put("player", s.player); a.fixture.put("uuid", p.getUniqueId().toString());
        a.fixture.put("dolly_slot", s.slot()); a.fixture.put("source_items", encode(storage)); a.fixture.put("source_halves", halves(source(s), s));
        a.fixture.put("original_dolly", enc(p.getInventory().getItem(s.slot())));
        a.fixture.put("registered_usable", dolly.canUse(p, false)); a.fixture.put("has_research", dolly.hasResearch());
        a.fixture.put("initial_profile_backpack_num", PlayerProfile.find(p).orElseThrow().getBackpackCount());
        a.fixture.put("clicked_offset", s.clickedOffset);
    }

    private void restore(Active a) throws Exception {
        a.fixture = read("seed-" + a.scenario.id + ".json");
        require(a.player.getUniqueId().toString().equals(a.fixture.get("uuid")), "Original actor UUID retained");
        Map<String, Object> previous = map(a.fixture.get("after")), current = snapshot(a);
        a.fixture.put("passive_verify", Map.of("expected", previous, "actual", current));
        require(equalItems(list(previous.get("player")), list(current.get("player"))), "Whole player inventory passive restart parity");
        require(equalItems(list(previous.get("ender")), list(current.get("ender"))), "Whole ender inventory passive restart parity");
        require(equalItems(list(previous.get("sentinel")), list(current.get("sentinel"))), "Whole sentinel inventory passive restart parity");
        require(previous.get("world").equals(current.get("world")), "Whole bounded world passive restart parity");
        require(sameHalves((List<?>) previous.get("source_halves"), halves(source(a.scenario), a.scenario)), "Complete source chest state passive restart parity");
        require(number(previous.get("selected")) == a.player.getInventory().getHeldItemSlot(), "Selected slot passive restart parity");
    }

    private void ready(Active a) throws Exception {
        Scenario s = a.scenario; Player p = a.player; Block clicked = source(s).getRelative(s.clickedOffset, 0, 0);
        require(p.teleport(new Location(world, clicked.getX() + 0.5, 4, 66.5, 180, 25)), "Public teleport to reachable fixture succeeded");
        a.before = snapshot(a); a.originalNative = nativeHandle(p.getInventory().getItem(s.slot()));
        Map<String, Object> ready = new LinkedHashMap<>(); ready.put("case", s.id); ready.put("phase", phase); ready.put("player", s.player);
        ready.put("hand", s.offhand ? 1 : 0); ready.put("location", List.of(clicked.getX(), clicked.getY(), clicked.getZ())); ready.put("direction", 3);
        ready.put("cursor", List.of(0.5, 0.5, 1.0)); ready.put("before", a.before); ready.put("pid", ProcessHandle.current().pid());
        write(phase + "-ready-" + s.id + ".json", ready);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void beforeInteraction(PlayerInteractEvent event) {
        Active a = active.get(event.getPlayer().getName());
        if (a == null || event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        try {
            require(event.getHand() == (a.scenario.offhand ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND), "Expected actual packet hand");
            require(++a.events == 1, "Exactly one actual refusal interaction");
            a.captured = event.getItem(); Object handle = nativeHandle(a.captured);
            a.eventObservation.put("event_item_class", a.captured.getClass().getName());
            a.eventObservation.put("event_native_is_original", handle == a.originalNative);
            a.eventObservation.put("event_native_is_current_hand", handle == nativeHandle(a.player.getInventory().getItem(a.scenario.slot())));
            a.eventObservation.put("online", a.player.isOnline()); a.eventObservation.put("connected", a.player.isConnected());
            a.eventObservation.put("hand", event.getHand().name()); a.eventObservation.put("tick_before", Bukkit.getCurrentTick());
            a.eventObservation.put("item_before", enc(a.captured));
            Block block = event.getClickedBlock();
            a.eventObservation.put("clicked", List.of(block.getX(), block.getY(), block.getZ()));
        } catch (Throwable failure) { fail(failure); }
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void afterInteraction(PlayerInteractEvent event) {
        Active a = active.get(event.getPlayer().getName());
        if (a == null || a.captured == null || event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        try {
            a.monitorTick = Bukkit.getCurrentTick();
            a.eventObservation.put("use_item", event.useItemInHand().name()); a.eventObservation.put("use_block", event.useInteractedBlock().name());
            a.eventObservation.put("operation_pending_at_monitor", operationPending(a.player));
            a.poll = Bukkit.getScheduler().runTaskTimer(this, () -> {
                try {
                    require(Bukkit.getCurrentTick() - a.monitorTick < 240, "Bounded native refusal completion wait");
                    if (!operationPending(a.player)) { a.poll.cancel(); complete(a); }
                } catch (Throwable failure) { a.poll.cancel(); fail(failure); }
            }, 1L, 1L);
        } catch (Throwable failure) { fail(failure); }
    }

    private void complete(Active a) throws Exception {
        Scenario s = a.scenario; Player p = a.player; Map<String, Object> after = snapshot(a);
        var current = p.getInventory().getItem(s.slot()).getItemMeta();
        Map<String, Object> checks = new LinkedHashMap<>();
        checks.put("connected_real_player", p.isOnline() && p.isConnected() && Bukkit.getPlayer(p.getUniqueId()) == p);
        checks.put("owner_thread", Bukkit.isPrimaryThread());
        checks.put("full_player_inventory", equalItems(list(a.before.get("player")), list(after.get("player"))));
        checks.put("ender_unchanged", equalItems(list(a.before.get("ender")), list(after.get("ender"))));
        checks.put("sentinel_unchanged", equalItems(list(a.before.get("sentinel")), list(after.get("sentinel"))));
        checks.put("full_source_contents", equalItems(list(a.fixture.get("source_items")), encode(((Chest) source(s).getState()).getInventory())));
        checks.put("full_source_metadata", sameHalves((List<?>) a.fixture.get("source_halves"), halves(source(s), s)));
        checks.put("world_exact", a.before.get("world").equals(after.get("world")));
        checks.put("no_item_drops", number(after.get("dropped_items")) == 0);
        checks.put("selected_slot_retained", p.getInventory().getHeldItemSlot() == 3);
        checks.put("no_backpack_identity", !PlayerBackpack.hasBackpackIdentity(current)
                && PlayerBackpack.getBackpackUUID(current).isEmpty() && PlayerBackpack.getOwnerUUID(current).isEmpty());
        checks.put("no_backpack_allocation", PlayerProfile.find(p).orElseThrow().getBackpackCount() == 0);
        checks.put("operation_completed", !operationPending(p));
        checks.put("actual_event_path", a.events == 1 && Boolean.TRUE.equals(a.eventObservation.get("event_native_is_original"))
                && Boolean.TRUE.equals(a.eventObservation.get("event_native_is_current_hand"))
                && "DENY".equals(a.eventObservation.get("use_item")) && "DENY".equals(a.eventObservation.get("use_block")));
        a.eventObservation.put("native_hand_object_retained_after", nativeHandle(a.captured) == nativeHandle(p.getInventory().getItem(s.slot())) && nativeHandle(a.captured) == a.originalNative);
        Map<String, Object> row = new LinkedHashMap<>(a.fixture);
        require(a.fixture.get("initial_profile_backpack_num") instanceof Number initial && initial.doubleValue() == 0.0,
                "The original profile allocation counter must be exactly zero");
        row.put("initial_profile_backpack_num", 0);
        row.put("dolly_slot", s.slot()); row.put("clicked_offset", s.clickedOffset);
        row.put("phase", phase); row.put("case", s.id); row.put("pid", ProcessHandle.current().pid()); row.put("before", a.before); row.put("after", after);
        row.put("checks", checks); row.put("event", a.eventObservation); row.put("complete_tick", Bukkit.getCurrentTick());
        row.put("backpack_uuid", PlayerBackpack.getBackpackUUID(current).orElse(null)); row.put("backpack_owner", PlayerBackpack.getOwnerUUID(current).orElse(null));
        row.put("profile_backpack_num", PlayerProfile.find(p).orElseThrow().getBackpackCount());
        row.put("passed", checks.values().stream().allMatch(Boolean.TRUE::equals)); write(phase + "-" + s.id + ".json", row);
        getLogger().info("DOLLY_CONNECTED_CASE " + phase + " " + s.id + " " + row.get("passed"));
    }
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
    private void fail(Throwable failure) {
        getLogger().log(java.util.logging.Level.SEVERE, "Dolly fixture failed", failure);
        try { Files.writeString(getDataFolder().toPath().resolve("failure.txt"), phase + ": " + failure + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND); } catch (Exception ignored) { getLogger().severe("Could not retain failure receipt"); }
    }
}
