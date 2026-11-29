package com.aglet.exception;

public class TaskExecutionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TaskExecutionException(String message) {
        super(message);
    }
}
