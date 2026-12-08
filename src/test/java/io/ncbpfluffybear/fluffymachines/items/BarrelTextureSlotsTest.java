package io.ncbpfluffybear.fluffymachines.items;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BarrelTextureSlotsTest {
    private static final String[] OLD = {"template-old", "input-old", null, "out1-old", "out2-old"};
    private static final String[] NEW = {"template-new", "input-new", null, "out1-new", "out2-new"};

    @Test
    void successfulGroupAndAfterWriteFailuresConserveAllFiveSlots() {
        for (int failure = 0; failure <= 4; failure++) {
            var live = OLD.clone();
            var writes = new AtomicInteger();
            var dirty = new AtomicInteger();
            int failAt = failure;
            Runnable publish = () -> BarrelTextureSlots.publish(OLD, NEW, i -> live[i], (i, value) -> {
                live[i] = value;
                if (writes.incrementAndGet() == failAt) throw new IllegalStateException("After write");
            }, value -> value, () -> true, () -> true, dirty::incrementAndGet);
            if (failure == 0) {
                publish.run();
                assertArrayEquals(NEW, live);
                assertEquals(4, writes.get());
            } else {
                assertTrue(assertThrows(BarrelTextureSlots.Failure.class, publish::run).restored());
                assertArrayEquals(OLD, live);
                assertEquals(failure * 2, writes.get());
            }
            assertEquals(1, dirty.get());
        }
    }

    @Test
    void revokedAuthorizationRestoresOnlyOwnWrites() {
        var live = OLD.clone();
        var authorized = new AtomicBoolean(true);
        var writes = new AtomicInteger();
        var failure = assertThrows(BarrelTextureSlots.Failure.class, () ->
                BarrelTextureSlots.publish(OLD, NEW, i -> live[i], (i, value) -> {
                    live[i] = value;
                    authorized.set(false);
                    writes.incrementAndGet();
                }, value -> value, () -> true, authorized::get, () -> {}));
        assertTrue(failure.restored());
        assertArrayEquals(OLD, live);
        assertEquals(2, writes.get());
    }

    @Test
    void replacedOwnerCannotBeRolledBackInto() {
        var live = OLD.clone();
        var owned = new AtomicBoolean(true);
        var writes = new AtomicInteger();
        var failure = assertThrows(BarrelTextureSlots.Failure.class, () ->
                BarrelTextureSlots.publish(OLD, NEW, i -> live[i], (i, value) -> {
                    live[i] = value;
                    owned.set(false);
                    writes.incrementAndGet();
                }, value -> value, owned::get, () -> true, () -> {}));
        assertFalse(failure.restored());
        assertEquals(1, writes.get());
        assertEquals(NEW[0], live[0]);
    }

    @Test
    void foreignSlotIsNotOverwrittenDuringConditionalRollback() {
        var live = OLD.clone();
        var writes = new AtomicInteger();
        var failure = assertThrows(BarrelTextureSlots.Failure.class, () ->
                BarrelTextureSlots.publish(OLD, NEW, i -> live[i], (i, value) -> {
                    live[i] = value;
                    if (writes.incrementAndGet() == 2) live[0] = "foreign";
                }, value -> value, () -> true, () -> true, () -> {}));
        assertFalse(failure.restored());
        assertEquals("foreign", live[0]);
        assertEquals(OLD[1], live[1]);
        assertEquals(OLD[3], live[3]);
    }

    @Test
    void initialConflictAndIdempotenceRequireNoWrites() {
        var live = OLD.clone();
        live[1] = "foreign";
        assertFalse(BarrelTextureSlots.publish(OLD, NEW, i -> live[i], (i, value) -> fail(),
                value -> value, () -> true, () -> true, () -> fail()));
        assertEquals("foreign", live[1]);
        assertFalse(BarrelTextureSlots.publish(NEW, NEW, i -> NEW[i], (i, value) -> fail(),
                value -> value, () -> true, () -> true, () -> fail()));
    }

    @Test
    void dirtyFailureRestoresEveryOriginalSlot() {
        var live = OLD.clone();
        var dirty = new AtomicInteger();
        var failure = assertThrows(BarrelTextureSlots.Failure.class, () ->
                BarrelTextureSlots.publish(OLD, NEW, i -> live[i], (i, value) -> live[i] = value,
                        value -> value, () -> true, () -> true, () -> {
                            if (dirty.incrementAndGet() == 1) throw new IllegalStateException("Dirty failure");
                        }));
        assertTrue(failure.restored());
        assertArrayEquals(OLD, live);
        assertEquals(2, dirty.get());
    }
}
