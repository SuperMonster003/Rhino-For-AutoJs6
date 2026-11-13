/* -*- Mode: java; tab-width: 8; indent-tabs-mode: nil; c-basic-offset: 4 -*-
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

// API class

package org.mozilla.javascript.debug;

import org.mozilla.javascript.Context;
import org.mozilla.javascript.VarScope;

/**
 * Interface to implement if the application is interested in receiving debug information during
 * execution of a particular script or function.
 */
public interface DebugFrame {

    /**
     * Called when execution is ready to start bytecode interpretation for entered a particular
     * function or script.
     *
     * @param cx current Context for this thread
     * @param activation the activation scope for the function or script.
     * @param thisObj value of the JavaScript {@code this} object
     * @param args the array of arguments
     */
    default void onEnter(Context cx, VarScope activation, Object thisObj, Object[] args) {}

    /**
     * Called when executed code reaches new line in the source.
     *
     * @param cx current Context for this thread
     * @param lineNumber current line number in the script source
     */
    default void onLineChange(Context cx, int lineNumber) {}

    /**
     * Called when thrown exception is handled by the function or script.
     *
     * @param cx current Context for this thread
     * @param ex exception object
     */
    default void onExceptionThrown(Context cx, Throwable ex) {}

    // AutoJs6: async: called when an exception is thrown, with whether a JavaScript handler will
    // AutoJs6: async: catch it (appendix C Q72). The interpreter (optimization level -1) calls
    // AutoJs6: async: this method, whose default calls the one above; other execution methods
    // AutoJs6: async: call that one only. willBeCaught follows the exception as it unwinds:
    // AutoJs6: async: the catch handlers of the frames (not finally, nor a handler that always
    // AutoJs6: async: rethrows), Java code between frames (taken to pass it on), and promises
    // AutoJs6: async: where Rhino turns it into a rejection (a handler of the promise, or an
    // AutoJs6: async: await in a try block). It is true for the control flow of the engine
    // AutoJs6: async: (ContinuationPending, a generator closing).
    default void onExceptionThrown( // AutoJs6: async
            Context cx, Throwable ex, boolean willBeCaught) { // AutoJs6: async
        onExceptionThrown(cx, ex); // AutoJs6: async
    } // AutoJs6: async

    /**
     * Called when the function or script for this frame is about to return.
     *
     * @param cx current Context for this thread
     * @param byThrow if true function will leave by throwing exception, otherwise it will execute
     *     normal return
     * @param resultOrException function result in case of normal return or exception object if
     *     about to throw exception
     */
    default void onExit(Context cx, boolean byThrow, Object resultOrException) {}

    /**
     * Called when the function or script executes a 'debugger' statement.
     *
     * @param cx current Context for this thread
     */
    default void onDebuggerStatement(Context cx) {}
}
