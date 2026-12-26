package com.github.igniteprchecker.tc;

/**
 * Wraps an outbound TeamCity failure that occurred while inspecting or clearing the queue before {@code POST buildQueue}
 * was sent for the new build, so callers know the new build itself was not submitted yet.
 */
public class PreQueueException extends RuntimeException {
    public PreQueueException(RuntimeException cause) {
        super(cause);
    }
}
