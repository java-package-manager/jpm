package dev.jpm.api.client;

import dev.jpm.api.protocol.Protocol;

/**
 * The installed jpm speaks another major version of the protocol; the message names both versions.
 *
 * @since 0.12.0
 */
public final class ProtocolMismatch extends JpmError {
    /**
     * A mismatch.
     *
     * @param message jpm's message, naming both versions and what to upgrade
     * @since 0.12.0
     */
    public ProtocolMismatch(String message) {
        super(Protocol.PROTOCOL_MISMATCH, message, null);
    }
}
