package dev.agentgateway.downstream;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Issues the ids the gateway puts on the wire to a downstream. Ids are unique per transport no
 * matter which (possibly colliding) ids agents used, so responses can never be routed to the wrong
 * caller.
 */
public final class IdRemapper {
    private final AtomicLong counter = new AtomicLong();

    public long next() {
        return counter.incrementAndGet();
    }
}
