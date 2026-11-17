/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.javascript.tests.classsyntax;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.DataWatches;
import org.mozilla.javascript.DataWatches.Unwatchable;
import org.mozilla.javascript.DataWatches.Watch;
import org.mozilla.javascript.LocalScope;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.TopLevel;
import org.mozilla.javascript.VarScope;
import org.mozilla.javascript.debug.DebugFrame;
import org.mozilla.javascript.debug.DebuggableScript;
import org.mozilla.javascript.debug.Debugger;

/**
 * AutoJs6: write watches for data breakpoints (3-Probe P10.2a): which writes are reported for own
 * data properties, array elements, globals, top-level and block bindings, closure variables and
 * register locals, which locations cannot be watched, and when a watch stops being valid.
 */
class DataWatchesTest {

    /** Records every write it receives. */
    private static final class Writes implements DataWatches.Listener {
        final List<Object> values = Collections.synchronizedList(new ArrayList<>());
        final List<Boolean> withContext = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void onWrite(Context cx, Watch watch, Object newValue) {
            values.add(newValue);
            withContext.add(cx != null);
        }

        int count() {
            return values.size();
        }

        Object last() {
            return values.get(values.size() - 1);
        }
    }

    /** Watches a variable of a named function when the function is entered. */
    private static final class VariableWatcher implements Debugger {
        final String function;
        final String variable;
        final Writes writes = new Writes();
        final List<Watch> watches = new ArrayList<>();
        final List<Unwatchable> reasons = new ArrayList<>();
        boolean cancelOnExit;

        VariableWatcher(String function, String variable) {
            this.function = function;
            this.variable = variable;
        }

        @Override
        public DebugFrame getFrame(Context cx, DebuggableScript s) {
            if (!function.equals(s.getFunctionName())) {
                return null;
            }
            return new DebugFrame() {
                Watch watch;

                @Override
                public void onEnter(
                        Context cx, VarScope activation, Object thisObj, Object[] args) {
                    reasons.add(DataWatches.checkVariable(activation, variable));
                    watch = DataWatches.watchVariable(activation, variable, writes);
                    if (watch != null) {
                        watches.add(watch);
                    }
                }

                @Override
                public void onExit(Context cx, boolean byThrow, Object resultOrException) {
                    if (cancelOnExit && watch != null) {
                        watch.cancel();
                    }
                }
            };
        }

        @Override
        public void handleCompilationDone(Context cx, DebuggableScript s, String source) {}
    }

    private static Context enter(Debugger debugger, boolean interpreted) {
        Context cx = Context.enter();
        cx.setLanguageVersion(Context.VERSION_ES6);
        cx.setInterpretedMode(interpreted);
        if (debugger != null) {
            cx.setGeneratingDebug(true);
            cx.setDebugger(debugger, null);
        }
        return cx;
    }

    private static Object eval(Context cx, TopLevel scope, String source) {
        return cx.evaluateString(scope, source, "test.js", 1, null);
    }

    private static double number(Object value) {
        return ((Number) value).doubleValue();
    }

    @Test
    void propertyWritesAreReportedInBothModes() {
        for (boolean interpreted : new boolean[] {true, false}) {
            Context cx = enter(null, interpreted);
            try {
                TopLevel scope = cx.initStandardObjects();
                Scriptable o = (Scriptable) eval(cx, scope, "var o = {x: 0, y: 0}; o");
                Writes w = new Writes();
                assertNull(DataWatches.checkProperty(o, "x"));
                Watch watch = DataWatches.watchProperty(o, "x", w);
                assertNotNull(watch);
                assertFalse(watch.isRegister());
                assertEquals(o, watch.getOwner());
                assertEquals("x", watch.getKey());
                eval(
                        cx,
                        scope,
                        "o.x = 1; o.x += 2; o.x++; Object.assign(o, {x: 5}); ({a: o.x} = {a: 6});"
                                + " o.y = 9; o['x'] = 8;");
                assertEquals(6, w.count(), "mode " + interpreted + ": " + w.values);
                assertEquals(8, number(w.last()));
                assertTrue(w.withContext.stream().allMatch(b -> b));
                assertTrue(watch.isValid());
            } finally {
                Context.exit();
            }
        }
    }

    @Test
    void definePropertyWithAValueIsReported() {
        Context cx = enter(null, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            Scriptable o = (Scriptable) eval(cx, scope, "var o = {x: 0}; o");
            Writes w = new Writes();
            Watch watch = DataWatches.watchProperty(o, "x", w);
            eval(
                    cx,
                    scope,
                    "Object.defineProperty(o, 'x', {value: 7}); Object.defineProperty(o, 'x', {value: 7});"
                            + " Object.defineProperty(o, 'x', {enumerable: false});");
            assertEquals(1, w.count());
            assertEquals(7, number(w.last()));
            assertEquals(
                    "false,true,true",
                    eval(
                            cx,
                            scope,
                            "var d = Object.getOwnPropertyDescriptor(o, 'x'); [d.enumerable, d.writable, d.configurable].join()"));
            assertTrue(watch.isValid());
        } finally {
            Context.exit();
        }
    }

    @Test
    void attributesStayHiddenAndFreezingStopsWrites() {
        Context cx = enter(null, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            ScriptableObject o = (ScriptableObject) eval(cx, scope, "var o = {x: 0}; o");
            Writes w = new Writes();
            Watch watch = DataWatches.watchProperty(o, "x", w);
            assertEquals(ScriptableObject.EMPTY, o.getAttributes("x"));
            eval(cx, scope, "Object.freeze(o); o.x = 5;");
            assertEquals(
                    ScriptableObject.READONLY | ScriptableObject.PERMANENT, o.getAttributes("x"));
            assertEquals(0, w.count());
            assertEquals(0, number(eval(cx, scope, "o.x")));
            assertTrue(watch.isValid());
            assertEquals(Unwatchable.READ_ONLY, DataWatches.checkProperty(o, "x"));
        } finally {
            Context.exit();
        }
    }

    @Test
    void aShadowingWriteOnAChildIsNotAWriteOfThePrototype() {
        Context cx = enter(null, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            Scriptable proto =
                    (Scriptable)
                            eval(
                                    cx,
                                    scope,
                                    "var proto = {x: 1}; var child = Object.create(proto); proto");
            Writes w = new Writes();
            DataWatches.watchProperty(proto, "x", w);
            eval(cx, scope, "child.x = 2; proto.x = 3;");
            assertEquals(1, w.count());
            assertEquals(3, number(w.last()));
            assertEquals(
                    Unwatchable.NOT_FOUND,
                    DataWatches.checkProperty(
                            (Scriptable) eval(cx, scope, "Object.create(proto)"), "x"));
        } finally {
            Context.exit();
        }
    }

    @Test
    void deletingOrReplacingThePropertyEndsTheWatch() {
        Context cx = enter(null, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            Scriptable d = (Scriptable) eval(cx, scope, "var d = {x: 0, y: 0}; d");
            Writes w = new Writes();
            Watch watch = DataWatches.watchProperty(d, "x", w);
            eval(cx, scope, "d.x = 1; delete d.x;");
            assertFalse(watch.isValid());
            eval(cx, scope, "d.x = 2;");
            assertEquals(1, w.count());
            assertFalse(watch.isValid());

            Writes wy = new Writes();
            Watch y = DataWatches.watchProperty(d, "y", wy);
            eval(
                    cx,
                    scope,
                    "Object.defineProperty(d, 'y', {get() { return 1; }, configurable: true});");
            assertFalse(y.isValid());
            assertEquals(Unwatchable.ACCESSOR, DataWatches.checkProperty(d, "y"));
            assertNull(DataWatches.watchProperty(d, "y", wy));
        } finally {
            Context.exit();
        }
    }

    @Test
    void arrayElementsLeaveTheDenseStorage() {
        Context cx = enter(null, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            Scriptable a = (Scriptable) eval(cx, scope, "var a = [0, 1, 2, 3, 4, 5, 6, 7]; a");
            Writes w = new Writes();
            assertNull(DataWatches.checkProperty(a, 5));
            Watch watch = DataWatches.watchProperty(a, 5, w);
            assertNotNull(watch);
            eval(
                    cx,
                    scope,
                    "a[5] = 50; a[4] = 40; a.fill(9); a.reverse(); a.push(10); a.sort(); a[5]++;");
            assertEquals(5, w.count(), w.values.toString());
            assertEquals("10,9,9,9,9,10,9,9,9", eval(cx, scope, "a.join()"));
            assertEquals(Unwatchable.BUILT_IN, DataWatches.checkProperty(a, "length"));
            Scriptable holes = (Scriptable) eval(cx, scope, "[1, , 3]");
            assertEquals(Unwatchable.NOT_FOUND, DataWatches.checkProperty(holes, 1));
            assertNull(DataWatches.checkProperty(holes, "2"));
            Writes w2 = new Writes();
            assertNotNull(DataWatches.watchProperty(holes, "2", w2));
            assertEquals(Unwatchable.NOT_FOUND, DataWatches.checkProperty(a, 100));
            eval(cx, scope, "a.length = 2;");
            assertFalse(watch.isValid());
        } finally {
            Context.exit();
        }
    }

    @Test
    void globalsTopLevelBindingsAndBlockCopies() {
        Context cx = enter(null, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            eval(
                    cx,
                    scope,
                    "var g = 0; let t = 0; const k = 1; function bumpG() { for (var i = 0; i < 10; i++) { g++; } }");
            Writes wg = new Writes();
            Watch g = DataWatches.watchVariable(scope, "g", wg);
            assertNotNull(g);
            assertEquals(scope.getGlobalThis(), g.getOwner());
            eval(cx, scope, "bumpG(); g = 100; globalThis.g = 101;");
            assertEquals(12, wg.count());

            Writes wt = new Writes();
            Watch t = DataWatches.watchVariable(scope, "t", wt);
            assertNotNull(t);
            eval(cx, scope, "t = 5; t++;");
            assertEquals(2, wt.count());
            assertEquals(Unwatchable.READ_ONLY, DataWatches.checkVariable(scope, "k"));
            assertEquals(Unwatchable.NOT_FOUND, DataWatches.checkVariable(scope, "nothing"));

            LocalScope block = new LocalScope(scope);
            block.put("v", block, 1);
            Writes wb = new Writes();
            assertNotNull(DataWatches.watchVariable(block, "v", wb));
            VarScope copy = block.copyScope();
            copy.put("v", copy, 2);
            block.put("v", block, 3);
            assertEquals(2, wb.count());
        } finally {
            Context.exit();
        }
    }

    @Test
    void closureVariablesOfAnActivation() {
        VariableWatcher watcher = new VariableWatcher("outer", "c");
        Context cx = enter(watcher, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            Object result =
                    eval(
                            cx,
                            scope,
                            "function outer() { var c = 0; function inc() { c++; } for (var i = 0; i < 4; i++) inc(); c = 10; return inc; }"
                                    + " var keep = outer(); keep(); 0");
            assertEquals(0, number(result));
            assertEquals(Collections.singletonList(null), watcher.reasons);
            assertFalse(watcher.watches.get(0).isRegister());
            // var c = 0, four c++, c = 10, and c++ after outer returned.
            assertEquals(7, watcher.writes.count(), watcher.writes.values.toString());
            assertEquals(11, number(watcher.writes.last()));
        } finally {
            Context.exit();
        }
    }

    @Test
    void registerLocals() {
        VariableWatcher watcher = new VariableWatcher("regs", "s");
        Context cx = enter(watcher, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            eval(
                    cx,
                    scope,
                    "function regs() { var s = 0; var t = 0; s++; s += 2; t = 5; [s] = [7]; for (s of [1, 2]) {} return s; } regs();");
            Watch watch = watcher.watches.get(0);
            assertTrue(watch.isRegister());
            assertEquals("s", watch.getKey());
            // = 0, ++, += 2, [s] =, two for-of iterations
            assertEquals(6, watcher.writes.count(), watcher.writes.values.toString());
            assertEquals(2, number(watcher.writes.last()));
            assertTrue(watcher.writes.withContext.stream().allMatch(b -> b));
        } finally {
            Context.exit();
        }
    }

    @Test
    void registerConstantsAndCancelledRegisters() {
        VariableWatcher constant = new VariableWatcher("consts", "k");
        Context cx = enter(constant, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            eval(cx, scope, "function consts() { const k = 1; return k; } consts();");
            assertEquals(Collections.singletonList(Unwatchable.READ_ONLY), constant.reasons);
            assertTrue(constant.watches.isEmpty());
        } finally {
            Context.exit();
        }
        VariableWatcher once = new VariableWatcher("twice", "n");
        once.cancelOnExit = true;
        cx = enter(once, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            eval(cx, scope, "function twice() { var n = 1; n = 2; return n; } twice(); twice();");
            // Two calls, two watches, each cancelled when its frame exits.
            assertEquals(2, once.watches.size());
            assertEquals(4, once.writes.count());
            assertFalse(once.watches.get(0).isValid());
        } finally {
            Context.exit();
        }
    }

    @Test
    void unsupportedLocations() {
        Context cx = enter(null, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            Scriptable javaObject = (Scriptable) eval(cx, scope, "new java.util.ArrayList()");
            assertEquals(Unwatchable.NOT_SUPPORTED, DataWatches.checkProperty(javaObject, "size"));
            Scriptable typed = (Scriptable) eval(cx, scope, "new Int32Array(4)");
            assertEquals(Unwatchable.NOT_SUPPORTED, DataWatches.checkProperty(typed, 1));
            Scriptable proxy = (Scriptable) eval(cx, scope, "new Proxy({x: 1}, {})");
            assertEquals(Unwatchable.NOT_SUPPORTED, DataWatches.checkProperty(proxy, "x"));
            assertNull(DataWatches.watchProperty(proxy, "x", new Writes()));
            Scriptable fn = (Scriptable) eval(cx, scope, "(function f(a, b) {})");
            assertTrue(DataWatches.checkProperty(fn, "length") != null);
        } finally {
            Context.exit();
        }
    }

    @Test
    void cancelSymbolsListenersAndOtherThreads() throws Exception {
        Context cx = enter(null, true);
        try {
            TopLevel scope = cx.initStandardObjects();
            ScriptableObject o =
                    (ScriptableObject)
                            eval(cx, scope, "var s = Symbol('s'); var o = {x: 0, [s]: 0}; o");
            Writes w = new Writes();
            Watch first = DataWatches.watchProperty(o, "x", w);
            Writes w2 = new Writes();
            Watch second = DataWatches.watchProperty(o, "x", w2);
            DataWatches.watchProperty(
                    o,
                    "x",
                    (c, watch, value) -> {
                        throw new IllegalStateException("ignored");
                    });
            eval(cx, scope, "o.x = 1;");
            assertEquals(1, w.count());
            assertEquals(1, w2.count());
            first.cancel();
            assertFalse(first.isValid());
            assertTrue(second.isValid());
            eval(cx, scope, "o.x = 2;");
            assertEquals(1, w.count());
            assertEquals(2, w2.count());

            Object symbol = eval(cx, scope, "s");
            Writes ws = new Writes();
            assertNotNull(DataWatches.watchProperty(o, symbol, ws));
            eval(cx, scope, "o[s] = 3;");
            assertEquals(1, ws.count());

            Thread writer = new Thread(() -> o.put("x", o, 42));
            writer.start();
            writer.join();
            assertEquals(3, w2.count());
            assertFalse(w2.withContext.get(2));
            assertEquals(42, number(w2.last()));
        } finally {
            Context.exit();
        }
    }
}
