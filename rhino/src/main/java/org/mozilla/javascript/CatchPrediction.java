/* -*- Mode: java; tab-width: 8; indent-tabs-mode: nil; c-basic-offset: 4 -*-
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.javascript;

/**
 * AutoJs6 async: whether a JavaScript handler will catch an exception that is being thrown, for
 * {@link org.mozilla.javascript.debug.DebugFrame#onExceptionThrown(Context, Throwable, boolean)}
 * (appendix C Q72). The interpreter asks only for a frame that has a debugger frame.
 *
 * <p>The frames are walked as the interpreter unwinds them. A frame catches when a catch handler
 * covers its pc; finally does not catch, nor do the handlers that always rethrow (closing an
 * iterator, a conditional catch without a default clause: {@link #RETHROWING_CATCH}). Between two
 * interpreter loops there is Java code, which is taken to pass the exception on, except where Rhino
 * turns the exception into the rejection of a promise: that code registers a {@link Boundary}, and
 * the rejection is followed through the reactions of the promise ({@link
 * NativePromise#catchesRejection}).
 */
final class CatchPrediction {

    /**
     * The type of an exception handler that catches only to run some code and rethrow; the
     * interpreter treats it as a catch handler (type 0), finally is type 1.
     */
    static final int RETHROWING_CATCH = 2;

    /** How many promises a rejection is followed through, against cycles. */
    private static final int MAX_DEPTH = 64;

    private CatchPrediction() {}

    /** Java code that rejects a promise with an exception that leaves the frames it calls. */
    static final class Boundary {
        /** The interpreter frame below the Java code: {@code cx.lastInterpreterFrame}. */
        final ACallFrame<?, ?> outer;

        /** The promise to reject, its resolving functions, or the driver of an async function. */
        final Object target;

        /**
         * Whether the promise is not in the hands of the caller yet (an executor, the body of an
         * async function before its first {@code await}): with nothing reacting to it, the caller
         * ({@link #outer}) decides.
         */
        final boolean sync;

        final Boundary next;

        Boundary(ACallFrame<?, ?> outer, Object target, boolean sync, Boundary next) {
            this.outer = outer;
            this.target = target;
            this.sync = sync;
            this.next = next;
        }
    }

    /** Registers a boundary when the Context has a debugger, and returns it; null otherwise. */
    static Boundary enter(Context cx, Object target, boolean sync) {
        if (cx.debugger == null) {
            return null;
        }
        Boundary boundary = new Boundary(cx.lastInterpreterFrame, target, sync, cx.catchBoundary);
        cx.catchBoundary = boundary;
        return boundary;
    }

    /** Removes {@code boundary}, as returned by {@link #enter}. */
    static void exit(Context cx, Boundary boundary) {
        if (boundary != null) {
            cx.catchBoundary = boundary.next;
        }
    }

    /**
     * Whether a JavaScript handler will catch {@code ex}, thrown in {@code frame}; {@code
     * catchable} is whether the interpreter lets catch handlers see it (EX_CATCH_STATE), otherwise
     * only finally runs.
     */
    static boolean predict(Context cx, CallFrame frame, Throwable ex, boolean catchable) {
        if (ex instanceof ContinuationPending
                || ex instanceof NativeGenerator.GeneratorClosedException) {
            // Control flow of the engine, which never leaves it as an exception.
            return true;
        }
        if (!catchable) {
            return false;
        }
        boolean rejects = ex instanceof RhinoException;
        Boundary boundary = cx.catchBoundary;
        ACallFrame<?, ?> x = frame;
        while (x != null) {
            if (!(x instanceof CallFrame)) {
                // A frame of another interpreter, whose handlers are not known here.
                return false;
            }
            CallFrame f = (CallFrame) x;
            if (catchesAt(f)) {
                return true;
            }
            if (f.parentFrame != null) {
                x = f.parentFrame;
                continue;
            }
            // The bottom of an interpreter loop: Java code called it from the frame below.
            ACallFrame<?, ?> outer = f.previousInterpreterFrame;
            if (boundary != null && boundary.outer == outer) {
                if (rejects) {
                    Boolean caught = rejectionCaught(cx, boundary.target, 0);
                    if (caught != null) {
                        return caught;
                    }
                    if (!boundary.sync) {
                        return false;
                    }
                }
                boundary = boundary.next;
            }
            x = outer;
        }
        return false;
    }

    /** Turns the catch handler that {@code top} ends in {@code table} into a rethrowing one. */
    static void markRethrowing(int[] table, int top) {
        int slot = top - Interpreter.EXCEPTION_SLOT_SIZE + Interpreter.EXCEPTION_TYPE_SLOT;
        table[slot] = RETHROWING_CATCH;
    }

    /** The name of an exception handler type, for Interpreter.dumpICode. */
    static String typeName(int type) {
        return type == 0 ? "catch" : type == 1 ? "finally" : "rethrow";
    }

    /** Whether a catch handler of {@code frame} covers its pc, as the interpreter looks it up. */
    static boolean catchesAt(CallFrame frame) {
        int[] table = frame.compilerData.exceptionTable;
        if (table == null) {
            return false;
        }
        int pc = frame.pc - 1;
        for (int i = 0; i != table.length; i += Interpreter.EXCEPTION_SLOT_SIZE) {
            if (table[i + Interpreter.EXCEPTION_TYPE_SLOT] == 0
                    && table[i + Interpreter.EXCEPTION_TRY_START_SLOT] <= pc
                    && pc < table[i + Interpreter.EXCEPTION_TRY_END_SLOT]) {
                return true;
            }
        }
        return false;
    }

    /** Whether the suspended body in {@code savedState} catches what its pending await throws. */
    static boolean frameCatches(Object savedState) {
        return savedState instanceof CallFrame && catchesAt((CallFrame) savedState);
    }

    /**
     * Whether a rejection of {@code promise} reaches a handler; for a reaction that passes it on.
     */
    static boolean promiseCatches(Context cx, Object promise, int depth) {
        Boolean caught = rejectionCaught(cx, promise, depth);
        return caught != null && caught;
    }

    /**
     * Whether a rejection of {@code target} reaches a handler; null when nothing reacts to the
     * promise yet. A promise that Rhino does not know is taken to handle it, like the reactions of
     * other Java code.
     */
    private static Boolean rejectionCaught(Context cx, Object target, int depth) {
        if (depth >= MAX_DEPTH) {
            return Boolean.TRUE;
        }
        Object promise =
                target instanceof AsyncFunctionDriver
                        ? ((AsyncFunctionDriver) target).rejectionTarget()
                        : target;
        return NativePromise.catchesRejection(cx, promise, depth + 1);
    }
}
