/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.javascript.tests.classsyntax;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.mozilla.javascript.Callable;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContinuationPending;
import org.mozilla.javascript.EcmaError;
import org.mozilla.javascript.LambdaFunction;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.SerializableCallable;
import org.mozilla.javascript.TopLevel;

/**
 * AutoJs6 async (appendix C Q69): a tail call of the first frame that a Java call starts, in the
 * interpreter without debug information (the shell, or {@code setGeneratingDebug(false)}). The new
 * frame took the frame that it replaces as the frame before its group, so the stack had a group too
 * many and lost the outermost one (the script); a continuation could not be captured, because the
 * new frame was not the top frame of {@code callFunctionWithContinuations}.
 *
 * <p>Only the interpreter without debug information makes {@code return f()} a tail call, and the
 * frame of the caller is then not in the stack (upstream behaviour). The functions that end with a
 * tail call are named {@code tail*}: the expected stack is the stack in compiled mode, and in the
 * interpreter without debug information it is the same stack without the {@code tail*} frames. Each
 * frame is written as {@code name:line}, with {@code -} for the script.
 */
class TailCallStackTest {

    /** Lines 1 - 2: {@code frames} turns a stack into {@code name:line} words. */
    private static final String PRELUDE =
            """
            function frames(s) { return s.split(/\\r?\\n/).filter(function (l) { return l; }).map(function (l) { var m = /:(\\d+)(?: \\((.*)\\))?$/.exec(l); return (m[2] || '-') + ':' + m[1]; }).join(' '); }
            function leaf() { return frames(new Error('x').stack); }
            """;

    @Test
    void aTailCallOfTheFirstFrameOfAJavaCall() {
        // The interpreter lost the script: "leaf:2 tailInner:3 outer:3".
        assertStack(
                "leaf:2 tailInner:3 outer:3 -:3",
                """
                var r = [1].map(function outer() { return [1].map(function tailInner() { return leaf(); })[0]; })[0];
                r;
                """);
    }

    @Test
    void tailCallsOfTheFirstFrameAtEachLevel() {
        assertStack(
                "leaf:2 tailD:5 tailC:4 inner:4 tailB:3 outer:3 tailA:6 -:6",
                """
                function outer() { return [1].map(function tailB() { return inner(); })[0]; }
                function inner() { var s = [1].map(function tailC() { return tailD(); })[0]; return s; }
                function tailD() { return leaf(); }
                var r = [1].map(function tailA() { return outer(); })[0];
                r;
                """);
    }

    @Test
    void tailCallsInsideAGroupAndOfItsFirstFrame() {
        assertStack(
                "leaf:2 tailE:3 f:4 tailG:5 -:5",
                """
                function tailE() { return leaf(); }
                function f() { var s = tailE(); return s; }
                var r = [1].map(function tailG() { return f(); })[0];
                r;
                """);
    }

    @Test
    void theScriptStackOfAnErrorThrownAfterATailCall() {
        String script =
                """
                function thrower() { return null.x; }
                function tailT() { return thrower(); }
                [1].map(function outer() { return [1].map(function tailInner() { return tailT(); })[0]; });
                """;
        String expected = "thrower:3 tailT:4 tailInner:5 outer:5 -:5";
        assertEquals(expected, scriptStack(Context.EvaluationMethod.Compiler, false, script));
        assertEquals(expected, scriptStack(Context.EvaluationMethod.Interpreter, true, script));
        assertEquals(
                withoutTailCalls(expected),
                scriptStack(Context.EvaluationMethod.Interpreter, false, script));
    }

    @Test
    void aContinuationIsCapturedAfterATailCallOfTheTopFrame() {
        // The interpreter threw IllegalStateException: "Cannot capture continuation from
        // JavaScript code not called directly by executeScriptWithContinuations or
        // callFunctionWithContinuations".
        String expected = "resumed 42 leaf:2 inner:4 tailTop:3";
        assertEquals(expected, captureAndResume(true));
        assertEquals(withoutTailCalls(expected), captureAndResume(false));
    }

    private static void assertStack(String expected, String script) {
        assertEquals(expected, stack(Context.EvaluationMethod.Compiler, false, script), "compiled");
        assertEquals(
                expected,
                stack(Context.EvaluationMethod.Interpreter, true, script),
                "interpreted with debug information");
        assertEquals(
                withoutTailCalls(expected),
                stack(Context.EvaluationMethod.Interpreter, false, script),
                "interpreted without debug information");
    }

    private static String withoutTailCalls(String words) {
        return Arrays.stream(words.split(" "))
                .filter(w -> !w.startsWith("tail"))
                .collect(Collectors.joining(" "));
    }

    private static Context enter(Context.EvaluationMethod mode, boolean debug) {
        Context cx = Context.enter();
        cx.setEvaluationMethod(mode);
        cx.setGeneratingDebug(debug);
        cx.setLanguageVersion(Context.VERSION_ES6);
        return cx;
    }

    private static String stack(Context.EvaluationMethod mode, boolean debug, String script) {
        try (Context cx = enter(mode, debug)) {
            TopLevel scope = cx.initStandardObjects();
            return Context.toString(cx.evaluateString(scope, PRELUDE + script, "test.js", 1, null));
        }
    }

    private static String scriptStack(Context.EvaluationMethod mode, boolean debug, String script) {
        try (Context cx = enter(mode, debug)) {
            TopLevel scope = cx.initStandardObjects();
            EcmaError e =
                    assertThrows(
                            EcmaError.class,
                            () -> cx.evaluateString(scope, PRELUDE + script, "test.js", 1, null));
            return Arrays.stream(e.getScriptStack())
                    .map(
                            el ->
                                    (el.functionName == null ? "-" : el.functionName)
                                            + ":"
                                            + el.lineNumber)
                    .collect(Collectors.joining(" "));
        }
    }

    /** Continuations are a feature of the interpreter only. */
    private static String captureAndResume(boolean debug) {
        try (Context cx = enter(Context.EvaluationMethod.Interpreter, debug)) {
            TopLevel scope = cx.initStandardObjects();
            SerializableCallable capture =
                    (c, s, thisObj, args) -> {
                        throw c.captureContinuation();
                    };
            ScriptableObject.putProperty(
                    scope, "capture", new LambdaFunction(scope, "capture", 0, capture));
            cx.evaluateString(
                    scope,
                    PRELUDE
                            + """
                            function tailTop() { return inner(); }
                            function inner() { var v = capture(); return 'resumed ' + v + ' ' + leaf(); }
                            """,
                    "test.js",
                    1,
                    null);
            Callable top = (Callable) scope.get("tailTop", scope);
            ContinuationPending pending =
                    assertThrows(
                            ContinuationPending.class,
                            () -> cx.callFunctionWithContinuations(top, scope, new Object[0]));
            return Context.toString(cx.resumeContinuation(pending.getContinuation(), scope, 42));
        }
    }
}
