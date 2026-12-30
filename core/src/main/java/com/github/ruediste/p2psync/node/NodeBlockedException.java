package com.github.ruediste.p2psync.node;

/**
 * Thrown when accessing a node which was blocked, see {@link Node#blockedBy()}.
 * The cause is the error which occurred.
 */
public class NodeBlockedException extends IllegalStateException {
    NodeBlockedException(Throwable cause) {
        super("The node stopped working because of an error, restart the application: " + cause, cause);
    }
}
