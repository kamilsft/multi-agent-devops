package dev.forge.run.domain;

public class IllegalRunTransitionException extends RuntimeException {

    public IllegalRunTransitionException(String event, RunStatus status) {
        super("Cannot %s a run in status %s".formatted(event, status));
    }
}
