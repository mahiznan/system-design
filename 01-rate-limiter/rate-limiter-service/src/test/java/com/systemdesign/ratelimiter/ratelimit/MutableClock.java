package com.systemdesign.ratelimiter.ratelimit;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** A clock tests can move by hand, so window and refill boundaries never need Thread.sleep. */
public final class MutableClock extends Clock {
    private volatile Instant now;

    public MutableClock(Instant now) { this.now = now; }

    public void set(Instant now) { this.now = now; }

    @Override public Instant instant() { return now; }
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
}
