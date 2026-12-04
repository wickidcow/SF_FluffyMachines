package io.ncbpfluffybear.fluffymachines.machines;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.xzavier0722.mc.plugin.slimefun4.storage.controller.ASlimefunDataContainer;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

/**
 * Executes the production hooks and tier/admission logic without constructing a
 * registered machine. Actual regulator allocation, item metadata and restart
 * persistence are checked separately by the paired native core fixture.
 */
class AdvancedChargingBenchLocationCapacityTest {

    private static final Location LOW = new Location(null, 1, 64, 1);
    private static final Location HIGH = new Location(null, 2, 64, 1);
    private static final Location TICKED = new Location(null, 3, 64, 1);

    @ParameterizedTest
    @CsvSource({"0, 128", "1, 256", "12, 1664", "100, 12928"})
    void supportedTiersExposeTheirOwnCapacityWithoutStorageLookups(int tier, long expected) {
        AdvancedChargingBench bench = bench();
        StoredData data = new StoredData(String.valueOf(tier));
        Map<String, String> before = data.snapshot();

        try (MockedStatic<StorageCacheUtils> storage = mockStatic(StorageCacheUtils.class)) {
            assertEquals(expected, bench.getCapacityLong(LOW, data));
            assertTrue(bench.isChargeable(LOW, data));
            storage.verifyNoInteractions();
        }

        assertEquals(128, bench.getCapacity(), "local reads must not publish shared compatibility state");
        assertEquals(10, bench.getEnergyConsumption());
        assertEquals(before, data.snapshot());
        assertEquals(0, data.writes);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 12, 100})
    void anotherBenchTickCannotChangeEitherPhysicalCapacity(int tickedTier) {
        AdvancedChargingBench bench = bench();
        StoredData low = new StoredData("0");
        StoredData high = new StoredData("1");
        Map<String, String> beforeLow = low.snapshot();
        Map<String, String> beforeHigh = high.snapshot();

        tickWithoutMenu(bench, new StoredData(String.valueOf(tickedTier)), 0);

        assertEquals(128 * (tickedTier + 1), bench.getCapacity(), "retain the older-core refill bridge");
        assertEquals(10 * (tickedTier + 1), bench.getEnergyConsumption());
        assertEquals(128L, bench.getCapacityLong(LOW, low));
        assertEquals(256L, bench.getCapacityLong(HIGH, high));
        assertTrue(bench.isChargeable(LOW, low));
        assertTrue(bench.isChargeable(HIGH, high));
        assertEquals(beforeLow, low.snapshot());
        assertEquals(beforeHigh, high.snapshot());
        assertEquals(0, low.writes + high.writes);
    }

    @Test
    void lowAndHighTickOrdersLeaveTheLocalAnswersUnchanged() {
        AdvancedChargingBench bench = bench();
        StoredData low = new StoredData("0");
        StoredData high = new StoredData("1");

        for (String tier : new String[] {"0", "1", "1", "0"}) {
            tickWithoutMenu(bench, new StoredData(tier), 0);
            assertEquals(128L, bench.getCapacityLong(LOW, low));
            assertEquals(256L, bench.getCapacityLong(HIGH, high));
            assertEquals(256L, bench.getCapacityLong(HIGH, high));
            assertEquals(128L, bench.getCapacityLong(LOW, low));
        }
    }

    @Test
    void anUpgradeIsVisibleBeforeItsNextTickWithoutNormalizingTheTier() {
        AdvancedChargingBench bench = bench();
        StoredData data = new StoredData("0");
        assertEquals(128L, bench.getCapacityLong(LOW, data));

        data.setData("tier", "100");
        assertEquals(12928L, bench.getCapacityLong(LOW, data));
        data.setData("tier", "001");
        data.writes = 0;
        Map<String, String> before = data.snapshot();

        assertEquals(256L, bench.getCapacityLong(LOW, data));
        assertTrue(bench.isChargeable(LOW, data));
        assertEquals(128, bench.getCapacity(), "no tick has changed the legacy bridge");
        assertEquals(before, data.snapshot(), "a numeric historical string must not be canonicalized");
        assertEquals(0, data.writes);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-a-tier", "1.0", "-1", "101", "2147483647",
        "2147483648", "-2147483649", " 1", "1 "})
    void invalidTiersExposeNoCapacityAndPreserveAllSavedData(String tier) {
        AdvancedChargingBench bench = bench();
        StoredData data = new StoredData(tier);
        Map<String, String> before = data.snapshot();

        assertEquals(0L, bench.getCapacityLong(LOW, data));
        assertFalse(bench.isChargeable(LOW, data));
        assertEquals(128, bench.getCapacity());
        assertEquals(10, bench.getEnergyConsumption());
        assertEquals(before, data.snapshot(), "refusal must preserve the raw tier and historical charge");
        assertEquals(0, data.writes);
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, true"})
    void unavailableDataIsNotReadOrRewritten(boolean loaded, boolean pendingRemove) {
        AdvancedChargingBench bench = bench();
        StoredData data = new StoredData("100");
        Map<String, String> before = data.snapshot();
        data.setPendingRemove(pendingRemove);
        data.loaded(loaded);

        assertEquals(0L, bench.getCapacityLong(LOW, data));
        assertFalse(bench.isChargeable(LOW, data));
        assertEquals(0, data.reads, "the load/removal guard must precede the tier read");
        assertEquals(0, data.writes);
        data.loaded(true);
        assertEquals(before, data.snapshot());
    }

    @Test
    void aMissingContainerIsNotTreatedAsAnUnupgradedBench() {
        AdvancedChargingBench bench = bench();
        assertEquals(0L, bench.getCapacityLong(LOW, null));
        assertFalse(bench.isChargeable(LOW, null));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"not-a-tier", "-1", "101"})
    void anInvalidTickRetainsTheBridgeWithoutReadingEnergy(String tier) {
        AdvancedChargingBench bench = bench();
        tickWithoutMenu(bench, new StoredData("12"), 0);
        clearInvocations(bench);
        StoredData data = new StoredData(tier);
        Map<String, String> before = data.snapshot();

        tickWithoutMenu(bench, data, 2000);

        verify(bench, never()).getChargeLong(any(Location.class));
        assertEquals(1664, bench.getCapacity());
        assertEquals(130, bench.getEnergyConsumption());
        assertEquals(before, data.snapshot());
        assertEquals(0, data.writes);
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, true"})
    void anUnavailableTickDoesNotReadTierOrEnergy(boolean loaded, boolean pendingRemove) {
        AdvancedChargingBench bench = bench();
        StoredData data = new StoredData("100");
        Map<String, String> before = data.snapshot();
        data.setPendingRemove(pendingRemove);
        data.loaded(loaded);

        tickWithoutMenu(bench, data, 2000);

        verify(bench, never()).getChargeLong(any(Location.class));
        assertEquals(0, data.reads);
        assertEquals(0, data.writes);
        assertEquals(128, bench.getCapacity());
        data.loaded(true);
        assertEquals(before, data.snapshot());
    }

    @Test
    void aMissingBlockDataTickDoesNotReadEnergy() {
        AdvancedChargingBench bench = bench();
        Block block = mock(Block.class);
        when(block.getLocation()).thenReturn(TICKED);

        try (MockedStatic<StorageCacheUtils> storage = mockStatic(StorageCacheUtils.class)) {
            bench.tick(block);
            storage.verify(() -> StorageCacheUtils.getBlock(TICKED));
            storage.verifyNoMoreInteractions();
        }

        verify(bench, never()).getChargeLong(any(Location.class));
        assertEquals(128, bench.getCapacity());
    }

    @ParameterizedTest
    @CsvSource({"12, 0", "12, 128", "100, 0", "100, 128"})
    void olderCoresKeepTheHighTierRefillBridgeBeforeAdmission(int tier, long charge) {
        AdvancedChargingBench bench = bench();
        StoredData data = new StoredData(String.valueOf(tier));
        Map<String, String> before = data.snapshot();

        tickWithoutMenu(bench, data, charge);

        verify(bench).getChargeLong(TICKED);
        verify(bench, never()).removeCharge(any(Location.class), anyLong());
        assertEquals(128 * (tier + 1), bench.getCapacity());
        assertEquals(10 * (tier + 1), bench.getEnergyConsumption());
        assertEquals(before, data.snapshot());
        assertEquals(0, data.writes);
    }

    @Test
    void aTemporarilyMissingMenuDoesNotConsumeEnergy() {
        AdvancedChargingBench bench = bench();
        StoredData data = new StoredData("0");
        Block block = block();
        SlimefunBlockData cached = cached(data);
        doReturn(10L).when(bench).getChargeLong(TICKED);
        Map<String, String> before = data.snapshot();

        try (MockedStatic<StorageCacheUtils> storage = mockStatic(StorageCacheUtils.class)) {
            storage.when(() -> StorageCacheUtils.getBlock(TICKED)).thenReturn(cached);
            bench.tick(block);
            storage.verify(() -> StorageCacheUtils.getBlock(TICKED));
            storage.verify(() -> StorageCacheUtils.getMenu(TICKED));
            storage.verifyNoMoreInteractions();
        }

        verify(bench, never()).removeCharge(any(Location.class), anyLong());
        assertEquals(before, data.snapshot());
        assertEquals(0, data.writes);
    }

    private static AdvancedChargingBench bench() {
        return mock(AdvancedChargingBench.class, CALLS_REAL_METHODS);
    }

    private static void tickWithoutMenu(AdvancedChargingBench bench, StoredData data, long charge) {
        Block block = block();
        SlimefunBlockData cached = cached(data);
        doReturn(charge).when(bench).getChargeLong(TICKED);

        try (MockedStatic<StorageCacheUtils> storage = mockStatic(StorageCacheUtils.class)) {
            storage.when(() -> StorageCacheUtils.getBlock(TICKED)).thenReturn(cached);
            bench.tick(block);
            storage.verify(() -> StorageCacheUtils.getBlock(TICKED));
            storage.verifyNoMoreInteractions();
        }
    }

    private static Block block() {
        Block block = mock(Block.class);
        when(block.getLocation()).thenReturn(TICKED);
        return block;
    }

    private static SlimefunBlockData cached(StoredData data) {
        SlimefunBlockData cached = mock(SlimefunBlockData.class);
        when(cached.isDataLoaded()).thenAnswer(ignored -> data.isDataLoaded());
        when(cached.isPendingRemove()).thenAnswer(ignored -> data.isPendingRemove());
        when(cached.getData("tier")).thenAnswer(ignored -> data.getData("tier"));
        return cached;
    }

    /** Real container load/cache semantics with persistence recorded in memory. */
    private static final class StoredData extends ASlimefunDataContainer {
        private int reads;
        private int writes;

        private StoredData(String tier) {
            super("advanced-charging-bench-fixture", "ADVANCED_CHARGING_BENCH");
            setIsDataLoaded(true);
            if (tier != null) {
                setCacheInternal("tier", tier, true);
            }
            setCacheInternal("energy-charge", "001024", true);
            setCacheInternal("unrelated-owner", "preserve-this-value", true);
        }

        private void loaded(boolean loaded) {
            setIsDataLoaded(loaded);
        }

        private Map<String, String> snapshot() {
            return Map.copyOf(getAllData());
        }

        @Override
        public String getData(String key) {
            reads++;
            return super.getData(key);
        }

        @Override
        public void scheduleUpdateData(String key) {
            writes++;
        }
    }
}
