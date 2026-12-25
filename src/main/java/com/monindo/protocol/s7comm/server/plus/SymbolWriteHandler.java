package com.monindo.protocol.s7comm.server.plus;

import java.util.concurrent.CompletionStage;

/**
 * Decides each write before {@link S7PlusServer} stores it and answers the client, for example to pass it to another device. The
 * {@link com.monindo.protocol.s7comm.server.AccessPolicy AccessPolicy} must still allow the write.
 * {@snippet class=JavadocSnippetsTest region=symbol-write-handler}
 */
@FunctionalInterface
public interface SymbolWriteHandler {

    /**
     * Decides the write of one value. A client that writes several values, or several elements of an array, gives one call for
     * each of them. The method runs on the callback executor. Do not block: complete the stage later.
     *
     * @param event the write, not done yet
     * @return {@code true} to store the value, {@code false} to refuse it. The server also refuses the write if the stage fails, or
     *         does not complete within {@link S7PlusServer.Builder#writeHandler the time limit}
     */
    CompletionStage<Boolean> write(SymbolWrite event);
}
