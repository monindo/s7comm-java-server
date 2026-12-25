package com.monindo.protocol.s7comm.server;

import java.time.Duration;
import java.util.Objects;

/**
 * The bounds of one server. A client that reaches a bound gets a refusal; the server never grows without limit. Each
 * refusal gives a diagnostic event that names the bound.
 * {@snippet class=JavadocSnippetsTest region=limits}
 *
 * @param connections        connections in total; default 32
 * @param connectionsPerPeer connections from one IP address; default 8
 * @param parallelJobs       jobs of one connection that can wait for their answer, 1 to 32; default 8
 * @param pduLength          the longest message that the server grants, 240 to 8192 octets; default 480
 * @param subscriptions      subscriptions of one connection, 0 to 255: the server checks their values and sends the
 *                           changes; 0 refuses them; default 8
 * @param handshakeTimeout   the time from the TCP connection to the end of the negotiation; default 10 seconds
 * @param idleTimeout        the time after which a silent connection is closed; default 10 minutes
 * @param partialTimeout     the time to finish a packet that has started; default 10 seconds
 */
public record ServerLimits(int connections, int connectionsPerPeer, int parallelJobs, int pduLength, int subscriptions,
        Duration handshakeTimeout, Duration idleTimeout, Duration partialTimeout) {

    /** The smallest value of {@link #pduLength()}. */
    public static final int MIN_PDU_LENGTH = 240;
    /** The largest value of {@link #pduLength()}. */
    public static final int MAX_PDU_LENGTH = 8_192;

    /**
     * Checks the bounds.
     *
     * @throws IllegalArgumentException if a bound is out of its range
     * @throws NullPointerException     if a time is {@code null}
     */
    public ServerLimits {
        check(connections >= 1, "connections must be positive");
        check(connectionsPerPeer >= 1, "connectionsPerPeer must be positive");
        check(parallelJobs >= 1 && parallelJobs <= 32, "parallelJobs must be 1 to 32");
        check(pduLength >= MIN_PDU_LENGTH && pduLength <= MAX_PDU_LENGTH, "pduLength must be 240 to 8192");
        check(subscriptions >= 0 && subscriptions <= 255, "subscriptions must be 0 to 255");
        positive(handshakeTimeout, "handshakeTimeout");
        positive(idleTimeout, "idleTimeout");
        positive(partialTimeout, "partialTimeout");
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }

    private static void positive(Duration value, String name) {
        check(Objects.requireNonNull(value, name).compareTo(Duration.ZERO) > 0, name + " must be positive");
    }

    /**
     * Returns the default bounds, which the parameters list.
     *
     * @return the defaults
     */
    public static ServerLimits defaults() {
        return new ServerLimits(32, 8, 8, 480, 8, Duration.ofSeconds(10), Duration.ofMinutes(10), Duration.ofSeconds(10));
    }
}
