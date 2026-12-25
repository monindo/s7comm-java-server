package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.support.Diagnostics;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs the listeners of the application. */
final class Callbacks {

    private static final int PENDING_LIMIT = 256;

    private final Diagnostics diagnostics;
    private final Executor callbacks;
    private final AtomicInteger pending = new AtomicInteger();

    Callbacks(Diagnostics diagnostics, Executor callbacks) {
        this.diagnostics = diagnostics;
        this.callbacks = callbacks;
    }

    /**
     * Tells a listener of the application. Notifications beyond the bound are lost and counted, so that a client cannot
     * fill the memory when a listener is slow.
     */
    void tell(Runnable listener) {
        if (pending.incrementAndGet() > PENDING_LIMIT) {
            pending.decrementAndGet();
            diagnostics.emit(DiagnosticEvent.Type.SECURITY_OVERLOAD, "", "a notification is lost: the listener is too slow");
            return;
        }
        call(() -> {
            try {
                listener.run();
            } finally {
                pending.decrementAndGet();
            }
        });
    }

    /** Runs code of the application on the callback executor. Its exceptions are reported and go no further. */
    void call(Runnable code) {
        try {
            callbacks.execute(() -> {
                try {
                    code.run();
                } catch (RuntimeException e) {
                    diagnostics.emit(DiagnosticEvent.Type.HANDLER_ERROR, "", "listener failed: " + e);
                }
            });
        } catch (RejectedExecutionException e) {
            diagnostics.count(DiagnosticEvent.Type.HANDLER_ERROR);
        }
    }
}
