package io.ncbpfluffybear.fluffymachines.multiblocks.components;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SuperheatedFurnaceCapacityTest {

    private static final int CAPACITY = 138240;

    @Test
    void acceptsWholeStacksBelowTheExistingBoundary() {
        assertTrue(SuperheatedFurnaceCapacity.canAccept(0, 64, CAPACITY));
        assertTrue(SuperheatedFurnaceCapacity.canAccept(731, 13, CAPACITY));
        assertTrue(SuperheatedFurnaceCapacity.canAccept(CAPACITY - 65, 64, CAPACITY));
        assertTrue(SuperheatedFurnaceCapacity.canAccept(CAPACITY - 2, 1, CAPACITY));
    }

    @Test
    void keepsTheExistingStrictVanillaIronBoundary() {
        assertFalse(SuperheatedFurnaceCapacity.canAccept(CAPACITY - 1, 1, CAPACITY));
        assertFalse(SuperheatedFurnaceCapacity.canAccept(CAPACITY - 64, 64, CAPACITY));
        assertFalse(SuperheatedFurnaceCapacity.canAccept(0, CAPACITY, CAPACITY));
    }

    @Test
    void refusesAnEntireStackWhenOnlyPartWouldFit() {
        assertFalse(SuperheatedFurnaceCapacity.canAccept(CAPACITY - 32, 64, CAPACITY));
        assertFalse(SuperheatedFurnaceCapacity.canAccept(CAPACITY - 1, 2, CAPACITY));
    }

    @Test
    void fullAndHistoricalOverCapacityReservesCannotAcceptMoreInput() {
        for (int stored : new int[] {CAPACITY, CAPACITY + 1, Integer.MAX_VALUE}) {
            assertFalse(SuperheatedFurnaceCapacity.canAccept(stored, 1, CAPACITY));
            assertFalse(SuperheatedFurnaceCapacity.canAccept(stored, 64, CAPACITY));
        }
    }

    @Test
    void integerOverflowCannotReopenCapacity() {
        assertFalse(SuperheatedFurnaceCapacity.canAccept(Integer.MAX_VALUE - 63, 64, CAPACITY));
        assertFalse(SuperheatedFurnaceCapacity.canAccept(731, Integer.MAX_VALUE, CAPACITY));
    }

    @Test
    void invalidReserveOrInputDoesNotAuthorizeConsumption() {
        assertFalse(SuperheatedFurnaceCapacity.canAccept(-1, 1, CAPACITY));
        assertFalse(SuperheatedFurnaceCapacity.canAccept(Integer.MIN_VALUE, Integer.MAX_VALUE, CAPACITY));
        assertFalse(SuperheatedFurnaceCapacity.canAccept(0, 0, CAPACITY));
        assertFalse(SuperheatedFurnaceCapacity.canAccept(0, -1, CAPACITY));
        assertFalse(SuperheatedFurnaceCapacity.canAccept(731, Integer.MIN_VALUE, CAPACITY));
    }
}
