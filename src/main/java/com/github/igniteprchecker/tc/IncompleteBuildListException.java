package com.github.igniteprchecker.tc;

/**
 * Thrown when TeamCity omits part of a build list or leaves pagination unfinished, so the caller cannot safely conclude
 * that an unconfirmed suite is absent from the queue, running builds or finished builds.
 */
public class IncompleteBuildListException extends RuntimeException {
    public IncompleteBuildListException(String message) {
        super(message);
    }
}
