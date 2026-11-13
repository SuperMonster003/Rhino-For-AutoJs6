/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.javascript.tests.classsyntax;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mozilla.javascript.tests.classsyntax.AsyncScripts.assertLog;

import org.junit.jupiter.api.Test;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContinuationPending;
import org.mozilla.javascript.LambdaFunction;
import org.mozilla.javascript.Script;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.SerializableCallable;
import org.mozilla.javascript.TopLevel;

/**
 * AutoJs6 async (appendix C Q68): the stack of an error that is taken in an async function, in both
 * modes. The interpreter threw ArrayIndexOutOfBoundsException, or gave a wrong line, when the stack
 * was taken in a call before the first {@code await}: the frame of the caller was in the stack
 * twice, and its copy read the line from a pc that was a line number.
 *
 * <p>Each frame is written as {@code name:line}, with {@code -} for the script.
 */
class AsyncStackTest {

    /** Lines 1 - 3: {@code frames} turns a stack into {@code name:line} words. */
    private static final String PRELUDE =
            """
            function frames(s) { return s.split(/\\r?\\n/).filter(function (l) { return l; }).map(function (l) { var m = /:(\\d+)(?: \\((.*)\\))?$/.exec(l); return (m[2] || '-') + ':' + m[1]; }).join(' '); }
            function leaf() { return frames(new Error('x').stack); }
            function middle() { var s = leaf(); return s; }
            """;

    /** Lines that make a script long, so that a line number is past the end of the code. */
    private static String padding(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append("var v").append(i).append(" = ").append(i).append(" + 1;\n");
        }
        return sb.toString();
    }

    @Test
    void asyncFunctionBeforeAndAfterTheFirstAwait() {
        assertLog(
                "pre leaf:2 middle:3 fn:5 -:9|post leaf:2 middle:3 fn:7",
                PRELUDE
                        + """
                        async function fn() {
                          log.push('pre ' + middle());
                          await null;
                          log.push('post ' + middle());
                        }
                        fn();
                        """);
    }

    @Test
    void asyncFunctionAfterALongScript() {
        // The line of the function is past the end of its code: the interpreter threw
        // ArrayIndexOutOfBoundsException.
        assertLog(
                "pre leaf:2 middle:3 late:125 -:129|post leaf:2 middle:3 late:127",
                PRELUDE
                        + padding(120)
                        + """
                        async function late() {
                          log.push('pre ' + middle());
                          await null;
                          log.push('post ' + middle());
                        }
                        late();
                        """);
    }

    @Test
    void asyncArrowFunction() {
        assertLog(
                "pre leaf:2 middle:3 arrow:5 -:9|post leaf:2 middle:3 arrow:7",
                PRELUDE
                        + """
                        var arrow = async () => {
                          log.push('pre ' + middle());
                          await null;
                          log.push('post ' + middle());
                        };
                        arrow();
                        """);
    }

    @Test
    void asyncMethodOfAClass() {
        assertLog(
                "pre leaf:2 middle:3 m:6 -:11|post leaf:2 middle:3 m:8",
                PRELUDE
                        + """
                        class K {
                          async m() {
                            log.push('pre ' + middle());
                            await null;
                            log.push('post ' + middle());
                          }
                        }
                        new K().m();
                        """);
    }

    @Test
    void asyncMethodOfAnObjectLiteral() {
        assertLog(
                "pre leaf:2 middle:3 m:6 -:11|post leaf:2 middle:3 m:8",
                PRELUDE
                        + """
                        var o = {
                          async m() {
                            log.push('pre ' + middle());
                            await null;
                            log.push('post ' + middle());
                          }
                        };
                        o.m();
                        """);
    }

    @Test
    void asyncGenerator() {
        assertLog(
                "pre leaf:2 middle:3 gen:5 -:12|mid leaf:2 middle:3 gen:7"
                        + "|post leaf:2 middle:3 gen:9 resume:12",
                PRELUDE
                        + """
                        async function* gen() {
                          log.push('pre ' + middle());
                          await null;
                          log.push('mid ' + middle());
                          yield 1;
                          log.push('post ' + middle());
                        }
                        var it = gen();
                        it.next().then(function resume() { it.next(); });
                        """);
    }

    @Test
    void nestedAsyncCalls() {
        assertLog(
                "outer leaf:2 middle:3 outer:10 sync:14 -:15"
                        + "|inner leaf:2 middle:3 inner:5 outer:11 sync:14 -:15"
                        + "|inner post leaf:2 middle:3 inner:7"
                        + "|outer post leaf:2 middle:3 outer:12",
                PRELUDE
                        + """
                        async function inner() {
                          log.push('inner ' + middle());
                          await null;
                          log.push('inner post ' + middle());
                        }
                        async function outer() {
                          log.push('outer ' + middle());
                          await inner();
                          log.push('outer post ' + middle());
                        }
                        function sync() { outer(); }
                        sync();
                        """);
    }

    @Test
    void anErrorOfTheEngineBeforeAndAfterTheFirstAwait() {
        assertLog(
                "4|thrower:4 f:7 -:14|4|thrower:4 f:12",
                PRELUDE
                        + """
                        function thrower() { undefinedName; }
                        async function f() {
                          try {
                            thrower();
                          } catch (e) {
                            log.push(e.lineNumber, frames(e.stack));
                          }
                          await null;
                          try { thrower(); } catch (e) { log.push(e.lineNumber, frames(e.stack)); }
                        }
                        f();
                        """);
    }

    @Test
    void stackAfterAContinuationIsResumed() {
        // The copies of the frames took the pc of the caller of their caller.
        assertEquals("leaf:2 middle:3 f:6 a:10 -:13", resumeAndTakeTheStack(0));
    }

    @Test
    void stackAfterAContinuationIsResumedInALongScript() {
        // The pc of the call in the script is past the end of the code of the function: the
        // interpreter threw ArrayIndexOutOfBoundsException.
        assertEquals("leaf:2 middle:3 f:6 a:10 -:133", resumeAndTakeTheStack(120));
    }

    /** Continuations are a feature of the interpreter only. */
    private static String resumeAndTakeTheStack(int paddingLines) {
        try (Context cx = Context.enter()) {
            cx.setInterpretedMode(true);
            cx.setLanguageVersion(Context.VERSION_ES6);
            TopLevel scope = cx.initStandardObjects();
            SerializableCallable capture =
                    (c, s, thisObj, args) -> {
                        throw c.captureContinuation();
                    };
            ScriptableObject.putProperty(
                    scope.getGlobalThis(),
                    "capture",
                    new LambdaFunction(scope, "capture", 0, capture));
            Script script =
                    cx.compileString(
                            PRELUDE
                                    + """
                                    function f() {
                                      capture();
                                      var s = middle();
                                      return s;
                                    }
                                    function a() {
                                      var s = f();
                                      return s;
                                    }
                                    """
                                    + padding(paddingLines)
                                    + """
                                    var r = a();
                                    r;
                                    """,
                            "test.js",
                            1,
                            null);
            ContinuationPending pending =
                    assertThrows(
                            ContinuationPending.class,
                            () -> cx.executeScriptWithContinuations(script, scope));
            return Context.toString(cx.resumeContinuation(pending.getContinuation(), scope, null));
        }
    }
}
