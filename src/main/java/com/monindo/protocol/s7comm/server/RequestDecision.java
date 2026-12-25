package com.monindo.protocol.s7comm.server;

import com.monindo.protocol.s7comm.ReturnCode;
import java.util.List;

/** How the server answers a request. A {@link RequestHandler} gives it. */
public sealed interface RequestDecision {

    /**
     * Answers as without a handler.
     *
     * @return the decision
     */
    static RequestDecision proceed() {
        return new Proceed();
    }

    /**
     * Refuses single addresses of a read or a write.
     *
     * @param codes one code for each address of the {@link RequestEvent#addresses() event}. The server answers those with
     *              {@link ReturnCode#SUCCESS} as without a handler
     * @return the decision
     */
    static RequestDecision codes(List<ReturnCode> codes) {
        return new Codes(codes);
    }

    /**
     * Refuses the whole request. For example, 0x8104 is the answer of an S7-1200 that does not permit PUT/GET communication.
     *
     * @param error the error word, 1 to 0xFFFF
     * @return the decision
     * @throws IllegalArgumentException if the error is out of range
     */
    static RequestDecision error(int error) {
        return new JobError(error);
    }

    /**
     * Gives no answer. The client waits until its time-out.
     *
     * @return the decision
     */
    static RequestDecision silence() {
        return new Silence();
    }

    /**
     * Closes the connection of the client, without an answer.
     *
     * @return the decision
     */
    static RequestDecision close() {
        return new Close();
    }

    /** See {@link RequestDecision#proceed()}. */
    record Proceed() implements RequestDecision {
    }

    /**
     * See {@link RequestDecision#codes(List)}.
     *
     * @param codes the codes
     */
    record Codes(List<ReturnCode> codes) implements RequestDecision {

        /** Copies the list. */
        public Codes {
            codes = List.copyOf(codes);
        }
    }

    /**
     * See {@link RequestDecision#error(int)}.
     *
     * @param error the error word
     */
    record JobError(int error) implements RequestDecision {

        /**
         * Checks the error.
         *
         * @throws IllegalArgumentException if it is not 1 to 0xFFFF
         */
        public JobError {
            if (error < 1 || error > 0xFFFF) {
                throw new IllegalArgumentException("an error word is 1 to 0xFFFF");
            }
        }
    }

    /** See {@link RequestDecision#silence()}. */
    record Silence() implements RequestDecision {
    }

    /** See {@link RequestDecision#close()}. */
    record Close() implements RequestDecision {
    }
}
