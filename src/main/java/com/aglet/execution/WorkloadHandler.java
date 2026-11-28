package com.aglet.execution;

@FunctionalInterface 
public interface WorkloadHandler <I, O> {
    // worker threads which pick tasks from queue and perform them
    O process(I input)throws Exception;
}
