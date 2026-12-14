package com.aglet.messaging;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

@FunctionalInterface
public interface OutboxEventPublisher {
    void publish(OutboxEvent event)
        throws IOException, InterruptedException, TimeoutException;
}
