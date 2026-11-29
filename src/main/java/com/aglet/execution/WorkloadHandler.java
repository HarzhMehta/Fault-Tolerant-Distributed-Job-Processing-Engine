package com.aglet.execution;

@FunctionalInterface 
public interface WorkloadHandler {
    Object process(Object input) throws Exception;
}
