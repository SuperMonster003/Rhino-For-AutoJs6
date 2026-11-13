/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.javascript.tests.classsyntax;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContinuationPending;
import org.mozilla.javascript.LambdaFunction;
import org.mozilla.javascript.RhinoException;
import org.mozilla.javascript.Script;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.TopLevel;
import org.mozilla.javascript.VarScope;
import org.mozilla.javascript.debug.DebugFrame;
import org.mozilla.javascript.debug.DebuggableScript;
import org.mozilla.javascript.debug.Debugger;

/**
 * AutoJs6: the debug callbacks of the interpreter that the 3-Probe debugger relies on (appendix C
 * Q70 - Q72). Q70: a {@code debugger} statement reports its own line. Q71: a resumed continuation
 * enters again every frame that capturing it exited, so onEnter / onExit stay paired. Q72: {@link
 * DebugFrame#onExceptionThrown(Context, Throwable, boolean)} tells whether a JavaScript handler
 * will catch the exception.
 */
class DebugCallbacksTest {

    private static final class Recorder implements Debugger {
        final List<String> events = new ArrayList<>();
        final List<String> throwsSeen = new ArrayList<>();
        final List<String> problems = new ArrayList<>();
        final Deque<Frame> stack = new ArrayDeque<>();
        final List<Frame> frames = new ArrayList<>();

        @Override
        public DebugFrame getFrame(Context cx, DebuggableScript s) {
            Frame f = new Frame(this, s);
            frames.add(f);
            return f;
        }

        @Override
        public void handleCompilationDone(Context cx, DebuggableScript s, String source) {}

        void assertPaired() {
            assertTrue(problems.isEmpty(), problems + "\n" + events);
            assertTrue(stack.isEmpty(), "frames left: " + stack.size() + "\n" + events);
            for (Frame f : frames) {
                assertEquals(f.enters, f.exits, "enter / exit of " + f.name + "\n" + events);
            }
        }

        void assertSubsequence(String... expected) {
            int i = 0;
            for (String e : events) {
                if (i < expected.length && e.equals(expected[i])) {
                    i++;
                }
            }
            if (i < expected.length) {
                fail("missing " + expected[i] + " in\n" + String.join("\n", events));
            }
        }
    }

    private static final class Frame implements DebugFrame {
        final Recorder r;
        final String name;
        int enters;
        int exits;
        int line = -1;

        Frame(Recorder r, DebuggableScript s) {
            this.r = r;
            String fn = s.isFunction() ? s.getFunctionName() : "<script>";
            name = fn == null || fn.isEmpty() ? "<anon>" : fn;
        }

        @Override
        public void onEnter(Context cx, VarScope activation, Object thisObj, Object[] args) {
            enters++;
            r.stack.push(this);
            r.events.add("enter " + name);
        }

        @Override
        public void onLineChange(Context cx, int lineNumber) {
            line = lineNumber;
            if (r.stack.peek() != this) {
                r.problems.add("line " + name + ":" + lineNumber + " outside its frame");
            }
            r.events.add("line " + name + ":" + lineNumber);
        }

        @Override
        public void onExceptionThrown(Context cx, Throwable ex, boolean willBeCaught) {
            String what = name + " " + (willBeCaught ? "caught" : "uncaught");
            if (ex instanceof ContinuationPending) {
                what += " (continuation)";
            } else if (!(ex instanceof RhinoException)) {
                what += " (" + ex.getClass().getSimpleName() + ")";
            }
            r.throwsSeen.add(what);
            r.events.add("throw " + what);
        }

        @Override
        public void onExit(Context cx, boolean byThrow, Object resultOrException) {
            exits++;
            if (r.stack.peek() == this) {
                r.stack.pop();
            } else {
                r.problems.add("exit " + name + " outside its frame");
                r.stack.remove(this);
            }
            r.events.add((byThrow ? "exit! " : "exit ") + name);
        }

        @Override
        public void onDebuggerStatement(Context cx) {
            r.events.add("debugger " + name + ":" + line);
        }
    }

    private static Context enter(Debugger debugger) {
        Context cx = Context.enter();
        cx.setLanguageVersion(Context.VERSION_ES6);
        cx.setInterpretedMode(true);
        cx.setGeneratingDebug(true);
        cx.setDebugger(debugger, null);
        return cx;
    }

    private static TopLevel scope(Context cx) {
        TopLevel scope = cx.initStandardObjects();
        // A Java function between two script frames, which catches nothing.
        ScriptableObject.putProperty(
                scope.getGlobalThis(),
                "callJava",
                new LambdaFunction(
                        scope,
                        "callJava",
                        1,
                        (c, s, thisObj, args) ->
                                ((org.mozilla.javascript.Callable) args[0])
                                        .call(c, s, thisObj, new Object[0])));
        // A Java function that swallows what its callee throws.
        ScriptableObject.putProperty(
                scope.getGlobalThis(),
                "swallow",
                new LambdaFunction(
                        scope,
                        "swallow",
                        1,
                        (c, s, thisObj, args) -> {
                            try {
                                return ((org.mozilla.javascript.Callable) args[0])
                                        .call(c, s, thisObj, new Object[0]);
                            } catch (RhinoException e) {
                                return null;
                            }
                        }));
        return scope;
    }

    private static Recorder run(String source) {
        Recorder r = new Recorder();
        try (Context cx = enter(r)) {
            TopLevel scope = scope(cx);
            Script script = cx.compileString(source, "test.js", 1, null);
            try {
                script.exec(cx, scope, scope.getGlobalThis());
            } catch (RhinoException e) {
                r.events.add("-- script threw");
            }
            cx.processMicrotasks();
        }
        return r;
    }

    private static void assertThrows(String source, String... expected) {
        Recorder r = run(source);
        assertEquals(List.of(expected), r.throwsSeen, source + "\n" + String.join("\n", r.events));
        r.assertPaired();
    }

    private static Recorder runContinuation(String source) {
        Recorder r = new Recorder();
        try (Context cx = enter(r)) {
            TopLevel scope = scope(cx);
            ScriptableObject.putProperty(
                    scope.getGlobalThis(),
                    "suspend",
                    new LambdaFunction(
                            scope,
                            "suspend",
                            0,
                            (c, s, thisObj, args) -> {
                                throw c.captureContinuation();
                            }));
            Script script = cx.compileString(source, "test.js", 1, null);
            Object pending = null;
            try {
                cx.executeScriptWithContinuations(script, scope);
                fail("should suspend");
            } catch (ContinuationPending p) {
                pending = p.getContinuation();
            }
            r.events.add("-- suspended");
            try {
                cx.resumeContinuation(pending, scope, 41);
            } catch (RhinoException e) {
                r.events.add("-- script threw");
            }
        }
        return r;
    }

    // Q70

    @Test
    void debuggerStatementReportsItsOwnLine() {
        Recorder r =
                run(
                        """
                        function f(v) {
                            var w = v + 1;
                            debugger;
                            return w;
                        }
                        f(1);
                        debugger;
                        """);
        r.assertPaired();
        r.assertSubsequence(
                "line f:3",
                "debugger f:3",
                "line f:4",
                "exit f",
                "line <script>:7",
                "debugger <script>:7");
    }

    // Q71

    @Test
    void continuationEntersFramesWithoutActivationAgain() {
        Recorder r =
                runContinuation(
                        """
                        function inner(v) {
                            var got = suspend();
                            return v + got;
                        }
                        function outer() {
                            var res = inner(1);
                            return res;
                        }
                        var result = outer();
                        result;
                        """);
        r.assertPaired();
        r.assertSubsequence(
                "throw inner caught (continuation)",
                "exit! inner",
                "exit! outer",
                "exit! <script>",
                "-- suspended",
                "line inner:3",
                "exit inner",
                "line outer:7",
                "exit outer",
                "line <script>:10",
                "exit <script>");
        assertEquals(3, r.events.stream().filter(e -> e.startsWith("enter ")).count() - 3);
    }

    @Test
    void continuationEntersTheScriptFrameAgain() {
        Recorder r =
                runContinuation(
                        """
                        var got = suspend();
                        var after = got + 1;
                        after;
                        """);
        r.assertPaired();
        r.assertSubsequence(
                "enter <script>",
                "exit! <script>",
                "-- suspended",
                "enter <script>",
                "line <script>:2",
                "exit <script>");
    }

    // Q72: synchronous frames

    @Test
    void catchInTheSameFrame() {
        assertThrows(
                """
                try {
                    throw new Error('a');
                } catch (e) {
                }
                """,
                "<script> caught");
    }

    @Test
    void catchInAnOuterFrame() {
        assertThrows(
                """
                function f() {
                    throw new Error('a');
                }
                function g() {
                    f();
                }
                try {
                    g();
                } catch (e) {
                }
                """,
                "f caught");
    }

    @Test
    void noCatch() {
        assertThrows(
                """
                function f() {
                    throw new Error('a');
                }
                f();
                """,
                "f uncaught");
    }

    @Test
    void finallyDoesNotCatch() {
        // The rethrow at the end of the finally block is reported again, as before Q72.
        assertThrows(
                """
                function f() {
                    try {
                        throw new Error('a');
                    } finally {
                        var cleaned = true;
                    }
                }
                f();
                """,
                "f uncaught",
                "f uncaught");
        assertThrows(
                """
                function f() {
                    try {
                        throw new Error('a');
                    } finally {
                        var cleaned = true;
                    }
                }
                try {
                    f();
                } catch (e) {
                }
                """,
                "f caught",
                "f caught");
    }

    @Test
    void catchAfterTheTryBlockDoesNotCount() {
        assertThrows(
                """
                try {
                } catch (e) {
                }
                throw new Error('a');
                """,
                "<script> uncaught");
    }

    // for-of closes the iterator in a catch that always rethrows, then a finally rethrows.
    void closingAnIteratorDoesNotCatch() {
        // for-of closes the iterator in a catch that always rethrows.
        assertThrows(
                """
                function f() {
                    for (var x of [1]) {
                        throw new Error('a');
                    }
                }
                f();
                """,
                "f uncaught",
                "f uncaught",
                "f uncaught");
        assertThrows(
                """
                function f() {
                    for (var x of [1]) {
                        throw new Error('a');
                    }
                }
                try {
                    f();
                } catch (e) {
                }
                """,
                "f caught",
                "f caught",
                "f caught");
    }

    @Test
    void javaFrameInBetween() {
        // The exception is reported again when it reaches the interpreter loop of the caller.
        assertThrows(
                """
                try {
                    [1].forEach(function each() {
                        throw new Error('a');
                    });
                } catch (e) {
                }
                """,
                "each caught",
                "<script> caught");
        assertThrows(
                """
                callJava(function inner() {
                    throw new Error('a');
                });
                """,
                "inner uncaught",
                "<script> uncaught");
    }

    @Test
    void javaCodeIsTakenToPassTheExceptionOn() {
        // Conservative value: a Java catch is not seen (appendix C Q72).
        assertThrows(
                """
                swallow(function inner() {
                    throw new Error('a');
                });
                """,
                "inner uncaught");
    }

    @Test
    void generators() {
        assertThrows(
                """
                function* gen() {
                    throw new Error('a');
                }
                try {
                    gen().next();
                } catch (e) {
                }
                """,
                "gen caught",
                "<script> caught");
        assertThrows(
                """
                function* gen() {
                    try {
                        yield 1;
                    } catch (e) {
                    }
                }
                var it = gen();
                it.next();
                it.throw(new Error('a'));
                """,
                "gen caught");
        assertThrows(
                """
                function* gen() {
                    yield 1;
                }
                var it = gen();
                it.next();
                it.throw(new Error('a'));
                """,
                "gen uncaught",
                "<script> uncaught");
    }

    @Test
    void closingAGeneratorIsControlFlow() {
        // Reported again when the finally block rethrows it.
        assertThrows(
                """
                function* gen() {
                    try {
                        yield 1;
                    } finally {
                        var cleaned = true;
                    }
                }
                var it = gen();
                it.next();
                it.return(2);
                """,
                "gen caught (GeneratorClosedException)",
                "gen caught (GeneratorClosedException)");
    }

    @Test
    void continuations() {
        Recorder r =
                runContinuation(
                        """
                        function inner() {
                            var got = suspend();
                            throw new Error(got);
                        }
                        try {
                            inner();
                        } catch (e) {
                        }
                        """);
        assertEquals(List.of("inner caught (continuation)", "inner caught"), r.throwsSeen);
        r.assertPaired();
        r =
                runContinuation(
                        """
                        function inner() {
                            var got = suspend();
                            throw new Error(got);
                        }
                        inner();
                        """);
        assertEquals(List.of("inner caught (continuation)", "inner uncaught"), r.throwsSeen);
        r.assertPaired();
    }

    // Q72: promises and async functions

    @Test
    void thenHandlers() {
        assertThrows(
                """
                Promise.resolve().then(function h() {
                    throw new Error('a');
                }).catch(function (e) {});
                """,
                "h caught");
        assertThrows(
                """
                Promise.resolve().then(function h() {
                    throw new Error('a');
                }).then(null, function (e) {});
                """,
                "h caught");
        assertThrows(
                """
                Promise.resolve().then(function h() {
                    throw new Error('a');
                });
                """,
                "h uncaught");
        // finally passes the rejection on.
        assertThrows(
                """
                Promise.resolve().then(function h() {
                    throw new Error('a');
                }).finally(function () {});
                """,
                "h uncaught");
        assertThrows(
                """
                Promise.resolve().then(function h() {
                    throw new Error('a');
                }).finally(function () {}).catch(function (e) {});
                """,
                "h caught");
    }

    @Test
    void executorsAndPromiseTry() {
        // Nothing reacts to the promise yet: the handlers of the caller decide.
        assertThrows(
                """
                new Promise(function ex() {
                    throw new Error('a');
                });
                """,
                "ex uncaught");
        assertThrows(
                """
                async function f() {
                    try {
                        await new Promise(function ex() {
                            throw new Error('a');
                        });
                    } catch (e) {
                    }
                }
                f();
                """,
                "ex caught",
                "f caught");
        // Resolved first: the rejection is ignored.
        assertThrows(
                """
                new Promise(function ex(resolve) {
                    resolve(1);
                    throw new Error('a');
                });
                """,
                "ex caught");
        assertThrows(
                """
                Promise.try(function t() {
                    throw new Error('a');
                });
                """,
                "t uncaught");
    }

    @Test
    void asyncFunctionAfterAnAwait() {
        assertThrows(
                """
                async function f() {
                    await null;
                    throw new Error('a');
                }
                f().catch(function (e) {});
                """,
                "f caught");
        assertThrows(
                """
                async function f() {
                    await null;
                    throw new Error('a');
                }
                f();
                """,
                "f uncaught");
        assertThrows(
                """
                async function f() {
                    await null;
                    throw new Error('a');
                }
                f().finally(function () {});
                """,
                "f uncaught");
    }

    @Test
    void asyncFunctionAwaitedByAnother() {
        // g rejects, then h is resumed with the rejection at its await.
        assertThrows(
                """
                async function g() {
                    await null;
                    throw new Error('a');
                }
                async function h() {
                    try {
                        await g();
                    } catch (e) {
                    }
                }
                h();
                """,
                "g caught",
                "h caught");
        assertThrows(
                """
                async function g() {
                    await null;
                    throw new Error('a');
                }
                async function h() {
                    await g();
                }
                h().catch(function (e) {});
                """,
                "g caught",
                "h caught");
        assertThrows(
                """
                async function g() {
                    await null;
                    throw new Error('a');
                }
                async function h() {
                    await g();
                }
                h();
                """,
                "g uncaught",
                "h uncaught");
    }

    @Test
    void asyncFunctionBeforeItsFirstAwait() {
        // Nothing reacts to the promise yet: the handlers of the caller decide.
        assertThrows(
                """
                async function g() {
                    throw new Error('a');
                }
                async function h() {
                    try {
                        await g();
                    } catch (e) {
                    }
                }
                h();
                """,
                "g caught",
                "h caught");
        assertThrows(
                """
                async function g() {
                    throw new Error('a');
                }
                g();
                """,
                "g uncaught");
    }

    @Test
    void asyncGenerators() {
        assertThrows(
                """
                async function* ag() {
                    await null;
                    throw new Error('a');
                }
                ag().next().catch(function (e) {});
                """,
                "ag caught");
        assertThrows(
                """
                async function* ag() {
                    await null;
                    throw new Error('a');
                }
                ag().next();
                """,
                "ag uncaught");
        assertThrows(
                """
                async function* ag() {
                    throw new Error('a');
                }
                async function h() {
                    try {
                        await ag().next();
                    } catch (e) {
                    }
                }
                h();
                """,
                "ag caught",
                "h caught");
    }

    @Test
    void framesOverridingTheOldCallbackStillGetIt() {
        List<String> seen = new ArrayList<>();
        Debugger debugger =
                new Debugger() {
                    @Override
                    public DebugFrame getFrame(Context cx, DebuggableScript s) {
                        return new DebugFrame() {
                            @Override
                            public void onExceptionThrown(Context cx, Throwable ex) {
                                seen.add(ex.getClass().getSimpleName());
                            }
                        };
                    }

                    @Override
                    public void handleCompilationDone(
                            Context cx, DebuggableScript s, String source) {}
                };
        try (Context cx = enter(debugger)) {
            TopLevel scope = scope(cx);
            cx.evaluateString(scope, "try { null.x; } catch (e) {}", "test.js", 1, null);
        }
        assertEquals(List.of("EcmaError"), seen);
    }
}
