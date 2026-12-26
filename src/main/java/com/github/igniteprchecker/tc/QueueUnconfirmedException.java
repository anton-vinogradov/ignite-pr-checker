package com.github.igniteprchecker.tc;

/**
 * Thrown when a build-queue POST was sent to TeamCity, or started, and TeamCity did not confirm whether it accepted
 * the build (for example, a connection drop, read timeout or unreadable answer). Callers must check TeamCity's queue,
 * running and finished builds before sending the suite again.
 */
public class QueueUnconfirmedException extends RuntimeException {
    public QueueUnconfirmedException(String message, Throwable cause) {
        super(message, cause);
    }
}
