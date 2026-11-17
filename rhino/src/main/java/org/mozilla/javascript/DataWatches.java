package org.mozilla.javascript;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Map;
import java.util.WeakHashMap;
import org.mozilla.javascript.typedarrays.NativeTypedArrayView;

/**
 * Data breakpoints of AutoJs6. Write watches for debuggers: own data properties of script objects
 * and scopes, array elements, and the register locals of interpreted frames (3-Probe P10.2a, T226).
 *
 * <p>A watched slot carries the hidden {@link StandardSlot#WATCHED} attribute, tested together with
 * the read-only bit in {@link StandardSlot#setValue}; a frame with watched registers has {@link
 * ACallFrame#dataWatches}, which the variable writes of the interpreter test for null. Nothing else
 * is checked, and these two tests are all that remains while nothing is watched.
 *
 * <p>Only writes are reported, after the new value was stored ({@code Object.defineProperty}:
 * before, and only when the value changes). Not reported: the first definition of a property or
 * variable, the reset of a block variable when its block is entered again, writes of a debugger
 * through {@link VarScope#put} on a frame's activation, writes inside Java code that stores into
 * slots directly (built-in properties), and anything compiled to Java classes (the optimizer keeps
 * locals in Java variables).
 */
public final class DataWatches {

    /** Why a location cannot be watched. */
    public enum Unwatchable {
        /** No own property or variable of that name or index. */
        NOT_FOUND,
        /** A getter / setter property. */
        ACCESSOR,
        /** A property implemented in Java (for example {@code length} of an array). */
        BUILT_IN,
        /** A non-writable property or a constant. */
        READ_ONLY,
        /** Not an object or scope with own slots (a Java object, a typed array, a proxy). */
        NOT_SUPPORTED
    }

    /**
     * Receives the writes of a watch. Called on the writing thread right after the value was
     * stored, possibly while a slot map lock is held ({@code Object.defineProperty}), inside a
     * built-in function ({@code Array.prototype.sort}) or on a thread without a Context: record the
     * write and return, without running scripts or blocking. Exceptions are ignored.
     */
    public interface Listener {
        void onWrite(Context cx, Watch watch, Object newValue);
    }

    /** A watch returned by {@link #watchProperty} or {@link #watchVariable}. */
    public abstract static class Watch {
        private final Listener listener;
        private final Object key;
        volatile boolean cancelled;

        Watch(Listener listener, Object key) {
            this.listener = listener;
            this.key = key;
        }

        /** The property name, symbol, array index ({@link Integer}) or variable name. */
        public final Object getKey() {
            return key;
        }

        /** True for a register local of an interpreted frame. */
        public boolean isRegister() {
            return false;
        }

        /**
         * The object or scope that owns the location, null once it was collected. For a register
         * local this is the activation the debugger received in {@code onEnter}.
         */
        public abstract Object getOwner();

        /**
         * False after {@link #cancel}, once the owner was collected, or when the property was
         * deleted or replaced (for example by an accessor). A register stays valid until its frame
         * is collected: debuggers cancel register watches when the frame exits.
         */
        public abstract boolean isValid();

        /** Stops the watch. The location is unwatched when no other watch is on it. */
        public abstract void cancel();

        final void fire(Context cx, Object value) {
            if (cancelled) {
                return;
            }
            try {
                listener.onWrite(cx, this, value);
            } catch (RuntimeException ignored) {
                // A listener must not break the write. zh-CN: 监听器不能打断写入.
            }
        }
    }

    private static final Map<Slot<?>, SlotWatch[]> SLOTS = new WeakHashMap<>();
    private static final SlotWatch[] NO_SLOT_WATCHES = new SlotWatch[0];

    private DataWatches() {}

    /**
     * Whether an own data property (or an array element, {@code key} is an {@link Integer} index)
     * can be watched: null when it can, otherwise the reason. Runs no script code.
     */
    public static Unwatchable checkProperty(Scriptable object, Object key) {
        if (!(object instanceof ScriptableObject)
                || object instanceof NativeProxy
                || object instanceof NativeTypedArrayView) {
            return Unwatchable.NOT_SUPPORTED;
        }
        Object name = slotName(key);
        int index = slotIndex(key);
        Slot<Scriptable> slot = ((ScriptableObject) object).getMap().query(name, index);
        if (slot == null && name == null && object instanceof NativeArray) {
            // An element of the dense storage: plain data. zh-CN: 密集存储里的元素: 普通数据.
            return object.has(index, object) ? null : Unwatchable.NOT_FOUND;
        }
        return check(slot);
    }

    /**
     * Watches an own data property, or an array element when {@code key} is an {@link Integer}
     * index (the array leaves its dense storage, for good). Returns null when {@link
     * #checkProperty} gives a reason. Call it on a thread that may write the object (a stopped
     * script thread), as watching an array element rebuilds its storage.
     */
    public static Watch watchProperty(Scriptable object, Object key, Listener listener) {
        if (checkProperty(object, key) != null) {
            return null;
        }
        Object name = slotName(key);
        int index = slotIndex(key);
        if (name == null && object instanceof NativeArray) {
            ((NativeArray) object).leaveDenseForWatch();
        }
        return watchSlot((ScriptableObject) object, name, index, key, listener);
    }

    /**
     * Whether a variable seen through an activation can be watched: null when it can, otherwise the
     * reason. {@code scope} is the activation a debugger received in {@code onEnter} (register
     * locals or an activation object), a block scope, a top-level scope (its own {@code let} /
     * {@code const}, then the properties of its global object) or another declarative scope.
     */
    public static Unwatchable checkVariable(VarScope scope, String name) {
        if (scope instanceof AInterpreter.DebugScope) {
            AInterpreter.DebugScope ds = (AInterpreter.DebugScope) scope;
            int offset = ds.watchOffset(name);
            if (offset < 0) {
                return Unwatchable.NOT_FOUND;
            }
            ACallFrame<?, ?> frame = ds.watchFrame();
            return (frame.stackAttributes[offset] & ScriptableObject.READONLY) != 0
                    ? Unwatchable.READ_ONLY
                    : null;
        }
        if (scope instanceof ScopeObject) {
            Slot<VarScope> slot = ((ScopeObject) scope).getMap().query(name, 0);
            if (slot == null && scope instanceof TopLevel) {
                return checkProperty(((TopLevel) scope).getGlobalThis(), name);
            }
            return check(slot);
        }
        return Unwatchable.NOT_SUPPORTED;
    }

    /** Watches a variable (see {@link #checkVariable}). Returns null when it cannot be watched. */
    public static Watch watchVariable(VarScope scope, String name, Listener listener) {
        if (checkVariable(scope, name) != null) {
            return null;
        }
        if (scope instanceof AInterpreter.DebugScope) {
            AInterpreter.DebugScope ds = (AInterpreter.DebugScope) scope;
            return watchRegister(ds, ds.watchFrame(), ds.watchOffset(name), name, listener);
        }
        ScopeObject so = (ScopeObject) scope;
        if (so.getMap().query(name, 0) == null && so instanceof TopLevel) {
            return watchProperty(((TopLevel) so).getGlobalThis(), name, listener);
        }
        return watchSlot(so, name, 0, name, listener);
    }

    private static Object slotName(Object key) {
        if (key instanceof Integer) {
            return null;
        }
        if (key instanceof NativeSymbol) {
            return ((NativeSymbol) key).getKey();
        }
        if (key instanceof Symbol) {
            return key;
        }
        ScriptRuntime.StringIdOrIndex s = ScriptRuntime.toStringIdOrIndex(key);
        return s.stringId;
    }

    private static int slotIndex(Object key) {
        if (key instanceof Integer) {
            return (Integer) key;
        }
        if (key instanceof Symbol) {
            return 0;
        }
        ScriptRuntime.StringIdOrIndex s = ScriptRuntime.toStringIdOrIndex(key);
        return s.stringId == null ? s.index : 0;
    }

    private static Unwatchable check(Slot<?> slot) {
        if (slot == null) {
            return Unwatchable.NOT_FOUND;
        }
        if (slot.getClass() != StandardSlot.class) {
            return slot instanceof AccessorSlot || slot instanceof LambdaAccessorSlot
                    ? Unwatchable.ACCESSOR
                    : Unwatchable.BUILT_IN;
        }
        return (slot.getAttributes() & ScriptableObject.READONLY) != 0
                ? Unwatchable.READ_ONLY
                : null;
    }

    private static <T extends PropHolder<T>> Watch watchSlot(
            SlotMapOwner<T> owner, Object name, int index, Object key, Listener listener) {
        Slot<T> slot = owner.getMap().query(name, index);
        if (check(slot) != null) {
            return null;
        }
        SlotWatch watch = new SlotWatch(owner, name, index, key, listener);
        synchronized (SLOTS) {
            SlotWatch[] list = SLOTS.getOrDefault(slot, NO_SLOT_WATCHES);
            SlotWatch[] next = Arrays.copyOf(list, list.length + 1);
            next[list.length] = watch;
            SLOTS.put(slot, next);
            ((StandardSlot<T>) slot).setWatched(true);
        }
        return watch;
    }

    /** A copy of a watched slot (scope copied per loop iteration, map grown) keeps the watches. */
    static void copied(Slot<?> from, StandardSlot<?> to) {
        if (!(from instanceof StandardSlot)
                || !((StandardSlot<?>) from).isWatched()
                || to.getClass() != StandardSlot.class) {
            return;
        }
        synchronized (SLOTS) {
            SlotWatch[] list = SLOTS.get(from);
            if (list != null) {
                SLOTS.put(to, list);
                to.setWatched(true);
            }
        }
    }

    /** The slow path of {@link StandardSlot#setValue} for watched (or read-only) slots. */
    static <T extends PropHolder<T>> boolean setWatched(
            StandardSlot<T> slot, Object value, T owner, T start, boolean isThrow) {
        boolean result = slot.setPlain(value, owner, start, isThrow);
        if (owner == start && (slot.getAttributes() & ScriptableObject.READONLY) == 0) {
            slotWritten(slot, value);
        }
        return result;
    }

    /**
     * A value about to be stored by {@code Object.defineProperty} (in the compute of the slot map,
     * maybe under its lock). Only a change counts: freezing, sealing and defining the same value
     * again are not writes.
     */
    static void defining(Slot<?> slot, Object value) {
        if (slot instanceof StandardSlot
                && ((StandardSlot<?>) slot).isWatched()
                && !ScriptRuntime.same(slot.value, value)) {
            slotWritten(slot, value);
        }
    }

    /** A value stored into a watched slot. */
    static void slotWritten(Slot<?> slot, Object value) {
        SlotWatch[] list;
        synchronized (SLOTS) {
            list = SLOTS.get(slot);
        }
        if (list == null) {
            return;
        }
        Context cx = Context.getCurrentContext();
        for (SlotWatch watch : list) {
            watch.fire(cx, value);
        }
    }

    private static Watch watchRegister(
            VarScope activation,
            ACallFrame<?, ?> frame,
            int offset,
            String name,
            Listener listener) {
        RegisterWatch watch = new RegisterWatch(activation, frame, offset, name, listener);
        synchronized (DataWatches.class) {
            RegisterWatch[] watches = frame.dataWatches;
            if (watches == null || watches.length <= offset) {
                RegisterWatch[] grown = new RegisterWatch[Math.max(frame.localShift, offset + 1)];
                if (watches != null) {
                    System.arraycopy(watches, 0, grown, 0, watches.length);
                }
                watches = grown;
            }
            watch.next = watches[offset];
            watches[offset] = watch;
            frame.dataWatches = watches;
        }
        return watch;
    }

    /** A register written by {@code SETVAR}, {@code SETVAR1} or {@code VAR_INC_DEC}. */
    static void localWritten(Context cx, ACallFrame<?, ?> varSource, int index) {
        RegisterWatch[] watches = varSource.dataWatches;
        if (watches == null || index >= watches.length || watches[index] == null) {
            return;
        }
        Object value = varSource.getFromVars(index);
        for (RegisterWatch watch = watches[index]; watch != null; watch = watch.next) {
            watch.fire(cx, value);
        }
    }

    private static final class SlotWatch extends Watch {
        private final WeakReference<SlotMapOwner<?>> owner;
        private final Object name;
        private final int index;

        SlotWatch(SlotMapOwner<?> owner, Object name, int index, Object key, Listener listener) {
            super(listener, key);
            this.owner = new WeakReference<>(owner);
            this.name = name;
            this.index = index;
        }

        @Override
        public Object getOwner() {
            return owner.get();
        }

        private Slot<?> current() {
            SlotMapOwner<?> o = owner.get();
            return o == null ? null : o.getMap().query(name, index);
        }

        @Override
        public boolean isValid() {
            if (cancelled) {
                return false;
            }
            Slot<?> slot = current();
            if (slot == null) {
                return false;
            }
            synchronized (SLOTS) {
                SlotWatch[] list = SLOTS.get(slot);
                return list != null && Arrays.asList(list).contains(this);
            }
        }

        @Override
        public void cancel() {
            cancelled = true;
            Slot<?> slot = current();
            synchronized (SLOTS) {
                if (slot == null) {
                    return;
                }
                SlotWatch[] list = SLOTS.get(slot);
                if (list == null) {
                    return;
                }
                SlotWatch[] rest =
                        Arrays.stream(list).filter(w -> w != this).toArray(SlotWatch[]::new);
                if (rest.length == 0) {
                    SLOTS.remove(slot);
                    if (slot instanceof StandardSlot) {
                        ((StandardSlot<?>) slot).setWatched(false);
                    }
                } else {
                    SLOTS.put(slot, rest);
                }
            }
        }
    }

    static final class RegisterWatch extends Watch {
        private final WeakReference<VarScope> activation;
        private final WeakReference<ACallFrame<?, ?>> frame;
        private final int offset;
        RegisterWatch next;

        RegisterWatch(
                VarScope activation,
                ACallFrame<?, ?> frame,
                int offset,
                String name,
                Listener listener) {
            super(listener, name);
            this.activation = new WeakReference<>(activation);
            this.frame = new WeakReference<>(frame);
            this.offset = offset;
        }

        @Override
        public boolean isRegister() {
            return true;
        }

        @Override
        public Object getOwner() {
            return activation.get();
        }

        @Override
        public boolean isValid() {
            return !cancelled && frame.get() != null;
        }

        @Override
        public void cancel() {
            cancelled = true;
            ACallFrame<?, ?> f = frame.get();
            if (f == null) {
                return;
            }
            synchronized (DataWatches.class) {
                RegisterWatch[] watches = f.dataWatches;
                if (watches == null || watches.length <= offset) {
                    return;
                }
                RegisterWatch head = null;
                RegisterWatch tail = null;
                for (RegisterWatch w = watches[offset]; w != null; w = w.next) {
                    if (w == this) {
                        continue;
                    }
                    RegisterWatch copy = w;
                    if (tail == null) {
                        head = copy;
                    } else {
                        tail.next = copy;
                    }
                    tail = copy;
                }
                if (tail != null) {
                    tail.next = null;
                }
                watches[offset] = head;
                boolean empty = true;
                for (RegisterWatch w : watches) {
                    if (w != null) {
                        empty = false;
                        break;
                    }
                }
                if (empty) {
                    f.dataWatches = null;
                }
            }
        }
    }
}
