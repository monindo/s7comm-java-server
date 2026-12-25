package com.monindo.protocol.s7comm.server;

import com.monindo.protocol.s7comm.ReturnCode;
import java.util.concurrent.CompletionStage;

/**
 * Decides each write before the server stores it and answers the client, for example to pass it to another device. The
 * {@link AccessPolicy} must still allow the write.
 * {@snippet class=JavadocSnippetsTest region=write-handler}
 */
@FunctionalInterface
public interface WriteHandler {

    /**
     * Decides a write. The method runs on the callback executor. Do not block: complete the stage later.
     *
     * @param event the write
     * @return {@link ReturnCode#SUCCESS} to store the write, another code to refuse it. The server refuses the write with
     *         {@link ReturnCode#HARDWARE_FAULT} if the stage fails, or does not complete within
     *         {@link S7Server.Builder#writeHandler the time limit}
     */
    CompletionStage<ReturnCode> write(WriteEvent event);
}
