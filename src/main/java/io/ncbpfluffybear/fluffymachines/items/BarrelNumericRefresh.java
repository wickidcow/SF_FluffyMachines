package io.ncbpfluffybear.fluffymachines.items;

import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.ncbpfluffybear.fluffymachines.FluffyMachines;
import java.lang.reflect.Method;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

/** Optional paired-core contract; older cores retain normal Barrel operation. */
final class BarrelNumericRefresh {
    private static final NamespacedKey DISPLAY = new NamespacedKey("fluffymachines", "fluffykey");
    private static final AtomicBoolean reported = new AtomicBoolean();

    private record Binding(Object service, Method active, Method prepare) {}

    private static final class Holder {
        private static final Binding API = bind();
    }

    private BarrelNumericRefresh() {}

    private static Binding bind() {
        try {
            Object doctor = Slimefun.class.getMethod("getItemDoctorService").invoke(null);
            Object service = doctor.getClass().getMethod("getResourcePackDoctor").invoke(doctor);
            return new Binding(service, service.getClass().getMethod("isNumericStorageRefreshActive"),
                    service.getClass().getMethod("prepareFluffyBarrelTextureGroup",
                            Location.class, ItemStack[].class, int.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    static boolean isActive() {
        Binding api = Holder.API;
        if (api == null) return false;
        try {
            return Boolean.TRUE.equals(api.active.invoke(api.service));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            report(failure);
            return false;
        }
    }

    static ItemStack read(BlockMenu menu, int slot) {
        ItemStack item = menu.getItemInSlot(slot);
        return item == null || item.getType().isAir() ? null : item;
    }

    static boolean isPrivateTemplate(ItemStack item) {
        return item != null && !item.getType().isAir() && item.hasItemMeta()
                && Integer.valueOf(1).equals(item.getItemMeta().getPersistentDataContainer()
                        .get(DISPLAY, PersistentDataType.INTEGER));
    }

    static ItemStack snapshot(ItemStack item) {
        if (item == null || item.getType().isAir()) return null;
        ItemStack copy = new ItemStack(item.getType(), item.getAmount());
        if (!copy.setItemMeta(item.getItemMeta()) || !copy.equals(item)) {
            throw new IllegalStateException("Barrel item metadata cannot be detached exactly");
        }
        return copy;
    }

    static ItemStack[] prepare(Location location, ItemStack[] before, int stored) {
        Binding api = Holder.API;
        if (api == null || before.length != 5 || !isActive()) return null;
        try {
            Object value = api.prepare.invoke(api.service, location, before, stored);
            if (!(value instanceof ItemStack[] after) || after.length != before.length) return null;
            for (int i = 0; i < before.length; i++) {
                if (!sameOrFirstModelOnly(before[i], after[i])) return null;
            }
            return after;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            report(failure);
            return null;
        }
    }

    static boolean sameOrFirstModelOnly(ItemStack before, ItemStack after) {
        if (Objects.equals(before, after)) return true;
        if (before == null || after == null || before.getType() != after.getType()
                || before.getAmount() != after.getAmount() || !before.hasItemMeta() || !after.hasItemMeta()) return false;
        var original = before.getItemMeta();
        var candidate = after.getItemMeta();
        var oldModel = original.getCustomModelDataComponent();
        var newModel = candidate.getCustomModelDataComponent();
        var oldFloats = oldModel.getFloats();
        var newFloats = newModel.getFloats();
        if (newFloats.isEmpty() || !Float.isFinite(newFloats.getFirst()) || newFloats.getFirst() <= 0F
                || (!oldFloats.isEmpty() && Objects.equals(oldFloats.getFirst(), newFloats.getFirst()))
                || !oldFloats.subList(Math.min(1, oldFloats.size()), oldFloats.size())
                        .equals(newFloats.subList(1, newFloats.size()))
                || !oldModel.getFlags().equals(newModel.getFlags())
                || !oldModel.getStrings().equals(newModel.getStrings())
                || !oldModel.getColors().equals(newModel.getColors())) return false;
        original.setCustomModelDataComponent(null);
        candidate.setCustomModelDataComponent(null);
        ItemStack first = snapshot(before);
        ItemStack second = snapshot(after);
        return first.setItemMeta(original) && second.setItemMeta(candidate) && first.equals(second);
    }

    private static void report(Throwable failure) {
        if (reported.compareAndSet(false, true)) {
            FluffyMachines.getInstance().getLogger().log(Level.WARNING,
                    "Barrel numeric texture refresh deferred; review Doctor status.", failure);
        }
    }
}
