package com.aglet.scheduling;
import java.util.*;
import java.util.concurrent.PriorityBlockingQueue;
import com.aglet.domain.Task;


public class ReadyQueue {
    private final  PriorityBlockingQueue<Task> queue;
    
    public ReadyQueue(){
        this.queue = new PriorityBlockingQueue<>(11,
        Comparator.comparingInt(Task::getPriority)
                .thenComparing(Task::getTaskId));
    }

    public void add(Task task){
        queue.add(task);
    }
    public Task poll(){
        return queue.poll();
    }
    public boolean isEmpty(){
        return queue.isEmpty();
    }
}
