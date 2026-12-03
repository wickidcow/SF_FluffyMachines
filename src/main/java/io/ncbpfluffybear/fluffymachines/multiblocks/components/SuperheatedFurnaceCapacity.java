package io.ncbpfluffybear.fluffymachines.multiblocks.components;

/**
 * Admission for a complete Foundry input stack. Preserve the existing vanilla
 * iron boundary: the resulting reserve must stay strictly below capacity.
 * Existing over-capacity or invalid reserves are left untouched, not clamped.
 */
final class SuperheatedFurnaceCapacity {

    private SuperheatedFurnaceCapacity() {
    }

    static boolean canAccept(int stored, int amount, int capacity) {
        return stored >= 0 && amount > 0 && (long) stored + amount < capacity;
    }
}
