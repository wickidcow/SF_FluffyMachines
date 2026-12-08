package io.ncbpfluffybear.fluffymachines.items;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;

/** Bounded publication of detached, owner-prepared texture changes. */
final class BarrelTextureSlots {
    private BarrelTextureSlots() {}

    static final class Failure extends IllegalStateException {
        private final boolean restored;

        Failure(Throwable cause, boolean restored) {
            super("Barrel texture transaction failed; restored=" + restored, cause);
            this.restored = restored;
        }

        boolean restored() { return restored; }
    }

    static <T> boolean publish(T[] before, T[] after, IntFunction<T> read,
            BiConsumer<Integer, T> write, UnaryOperator<T> copy,
            BooleanSupplier owns, BooleanSupplier authorized, Runnable dirty) {
        if (before.length != 5 || after.length != 5) {
            throw new IllegalArgumentException("Expected exactly five Barrel storage slots");
        }
        T[] originals = snapshot(before, copy);
        T[] candidates = snapshot(after, copy);
        T[] expected = originals.clone();
        if (!owns.getAsBoolean() || !authorized.getAsBoolean() || !matches(originals, read)) return false;
        boolean[] attempted = new boolean[5];
        boolean changed = false;
        try {
            for (int i = 0; i < 5; i++) {
                if (Objects.equals(originals[i], candidates[i])) continue;
                verify(expected, read, owns, authorized);
                attempted[i] = true; // A setter can commit and then throw.
                changed = true;
                write.accept(i, detached(candidates[i], copy));
                expected[i] = candidates[i];
                verify(expected, read, owns, authorized);
            }
            if (changed) {
                dirty.run();
                verify(candidates, read, owns, authorized);
            }
            return changed;
        } catch (RuntimeException | LinkageError failure) {
            boolean restored = true;
            // Authorization may have been revoked. It forbids new changes,
            // not restoration of our own writes while ownership still holds.
            for (int i = 4; i >= 0; i--) {
                if (!attempted[i]) continue;
                try {
                    if (!owns.getAsBoolean()) { restored = false; break; }
                    T observed = read.apply(i);
                    if (Objects.equals(originals[i], observed)) continue;
                    if (!Objects.equals(candidates[i], observed)) { restored = false; continue; }
                    write.accept(i, detached(originals[i], copy));
                    if (!Objects.equals(originals[i], read.apply(i))) restored = false;
                } catch (RuntimeException | LinkageError rollback) {
                    restored = false;
                    failure.addSuppressed(rollback);
                }
            }
            try {
                if (changed && owns.getAsBoolean()) dirty.run();
                restored = restored && owns.getAsBoolean() && matches(originals, read);
            } catch (RuntimeException | LinkageError rollback) {
                restored = false;
                failure.addSuppressed(rollback);
            }
            throw new Failure(failure, restored);
        }
    }

    private static <T> T[] snapshot(T[] source, UnaryOperator<T> copy) {
        T[] result = source.clone();
        for (int i = 0; i < source.length; i++) result[i] = detached(source[i], copy);
        return result;
    }

    private static <T> T detached(T value, UnaryOperator<T> copy) {
        if (value == null) return null;
        T result = copy.apply(value);
        if (!Objects.equals(value, result)) throw new IllegalStateException("Texture snapshot changed identity");
        return result;
    }

    private static <T> boolean matches(T[] expected, IntFunction<T> read) {
        for (int i = 0; i < expected.length; i++) {
            if (!Objects.equals(expected[i], read.apply(i))) return false;
        }
        return true;
    }

    private static <T> void verify(T[] expected, IntFunction<T> read,
            BooleanSupplier owns, BooleanSupplier authorized) {
        if (!owns.getAsBoolean() || !authorized.getAsBoolean() || !matches(expected, read)) {
            throw new IllegalStateException("Barrel owner, authorization or slot changed");
        }
    }
}
