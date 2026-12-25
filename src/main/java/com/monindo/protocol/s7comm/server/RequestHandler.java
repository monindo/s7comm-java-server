package com.monindo.protocol.s7comm.server;

import java.util.concurrent.CompletionStage;

/**
 * Decides how the server answers each request, for example to play a CPU that refuses an address or that stays silent. Use
 * it for the tests of a client. {@link S7Server.Builder#requestHandler} sets it.
 * {@snippet class=JavadocSnippetsTest region=request-handler}
 *
 * <p>It cannot permit what the {@link AccessPolicy} refuses. To decide the writes of a gateway, use a {@link WriteHandler}.
 */
@FunctionalInterface
public interface RequestHandler {

    /**
     * Decides a request. The method runs on the callback executor. Do not block: complete the stage later.
     *
     * @param event the request
     * @return the decision. The server refuses the request with the error 0x8302 if the stage fails, does not complete
     *         within {@link S7Server.Builder#requestHandler the time limit}, or does not fit the request
     */
    CompletionStage<RequestDecision> request(RequestEvent event);
}
