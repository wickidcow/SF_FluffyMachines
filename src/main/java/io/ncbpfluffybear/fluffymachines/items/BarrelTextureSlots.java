package io.ncbpfluffybear.fluffymachines.items;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;

/** Bounded publication of detached, owner-prepared texture changes. */
final class BarrelTextureSlots {
    private BarrelTextureSlots() {}

    /** A lost owner must never be reacquired within the same attempted transaction. */
    static final class Custody implements BooleanSupplier {
        private final BooleanSupplier owner;
        private boolean lost;

        Custody(BooleanSupplier owner) { this.owner = Objects.requireNonNull(owner); }

        @Override
        public boolean getAsBoolean() {
            if (lost) return false;
            try {
                if (!owner.getAsBoolean()) lost = true;
                return !lost;
            } catch (RuntimeException | LinkageError failure) {
                lost = true;
                throw failure;
            }
        }
    }

    static final class Failure extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private final boolean restored;

        Failure(Throwable cause, boolean restored) {
            super("Barrel texture transaction failed; restored=" + restored, cause);
            this.restored = restored;
        }

        boolean restored() { return restored; }
    }

    static <T> boolean publish(T[] before, T[] after, IntFunction<T> read,
            BiConsumer<Integer, T> write, UnaryOperator<T> copy,
            BooleanSupplier owner, BooleanSupplier authorized, Runnable dirty) {
        if (before.length != 5 || after.length != 5) {
            throw new IllegalArgumentException("Expected exactly five Barrel storage slots");
        }
        Custody owns = owner instanceof Custody custody ? custody : new Custody(owner);
        T[] originals = snapshot(before, copy);
        T[] candidates = snapshot(after, copy);
        T[] expected = originals.clone();
        if (!owns.getAsBoolean() || !authorized.getAsBoolean() || !matches(originals, read, owns)
                || !authorized.getAsBoolean() || !owns.getAsBoolean()) return false;
        boolean[] attempted = new boolean[5];
        boolean changed = false;
        try {
            for (int i = 0; i < 5; i++) {
                if (Objects.equals(originals[i], candidates[i])) continue;
                verify(expected, read, owns, authorized);
                T replacement = detached(candidates[i], copy);
                requireOwner(owns);
                if (!authorized.getAsBoolean()) throw new IllegalStateException("Barrel authorization changed");
                requireOwner(owns);
                attempted[i] = true; // A setter can commit and then throw.
                changed = true;
                write.accept(i, replacement);
                expected[i] = candidates[i];
                verify(expected, read, owns, authorized);
            }
            if (changed) {
                requireOwner(owns);
                if (!authorized.getAsBoolean()) throw new IllegalStateException("Barrel authorization changed");
                requireOwner(owns);
                dirty.run();
                verify(candidates, read, owns, authorized);
            }
            return changed;
        } catch (RuntimeException | LinkageError failure) {
            boolean restored = true;
            // Authorization may have been revoked. It forbids new changes,
            // not restoration of our own writes while continuous custody still holds.
            for (int i = 4; i >= 0; i--) {
                if (!attempted[i]) continue;
                try {
                    if (!owns.getAsBoolean()) { restored = false; break; }
                    T observed = read.apply(i);
                    requireOwner(owns);
                    if (Objects.equals(originals[i], observed)) continue;
                    if (!Objects.equals(candidates[i], observed)) { restored = false; continue; }
                    T original = detached(originals[i], copy);
                    requireOwner(owns);
                    write.accept(i, original);
                    requireOwner(owns);
                    T actual = read.apply(i);
                    requireOwner(owns);
                    if (!Objects.equals(originals[i], actual)) restored = false;
                } catch (RuntimeException | LinkageError rollback) {
                    restored = false;
                    if (rollback != failure) failure.addSuppressed(rollback);
                }
            }
            try {
                if (changed && owns.getAsBoolean()) {
                    dirty.run();
                    requireOwner(owns);
                }
                restored = restored && owns.getAsBoolean() && matches(originals, read, owns);
            } catch (RuntimeException | LinkageError rollback) {
                restored = false;
                if (rollback != failure) failure.addSuppressed(rollback);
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

    private static void requireOwner(Custody owns) {
        if (!owns.getAsBoolean()) throw new IllegalStateException("Barrel owner changed");
    }

    private static <T> boolean matches(T[] expected, IntFunction<T> read, Custody owns) {
        for (int i = 0; i < expected.length; i++) {
            if (!owns.getAsBoolean()) return false;
            T observed = read.apply(i);
            if (!owns.getAsBoolean() || !Objects.equals(expected[i], observed)) return false;
        }
        return owns.getAsBoolean();
    }

    private static <T> void verify(T[] expected, IntFunction<T> read,
            Custody owns, BooleanSupplier authorized) {
        if (!owns.getAsBoolean() || !authorized.getAsBoolean() || !matches(expected, read, owns)
                || !authorized.getAsBoolean() || !owns.getAsBoolean()) {
            throw new IllegalStateException("Barrel owner, authorization or slot changed");
        }
    }
}
