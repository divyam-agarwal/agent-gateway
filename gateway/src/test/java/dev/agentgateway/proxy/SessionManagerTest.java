package dev.agentgateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SessionManagerTest {

    /** A clock the test moves by hand. */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-20T10:00:00Z");

        void advance(Duration d) { now = now.plus(d); }
        @Override public Instant instant() { return now; }
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
    }

    private final MutableClock clock = new MutableClock();

    @Test void productionLimits() {
        assertThat(SessionManager.MAX_SESSIONS).isEqualTo(10_000);
        assertThat(SessionManager.IDLE_TIMEOUT).isEqualTo(Duration.ofMinutes(30));
    }

    @Test void idsAre32RandomBytesBase64UrlUnpadded() {
        SessionManager m = new SessionManager(clock, 1000, Duration.ofMinutes(30));
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            McpSession s = m.create("2025-11-25");
            assertThat(s.id()).matches("[A-Za-z0-9_-]{43}");
            assertThat(Base64.getUrlDecoder().decode(s.id())).hasSize(32);
            assertThat(s.protocolVersion()).isEqualTo("2025-11-25");
            assertThat(s.createdAt()).isEqualTo(clock.instant());
            ids.add(s.id());
        }
        assertThat(ids).hasSize(200);
    }

    @Test void findAndTerminate() {
        SessionManager m = new SessionManager(clock, 10, Duration.ofMinutes(30));
        McpSession s = m.create("2025-11-25");
        assertThat(m.find(s.id())).contains(s);
        assertThat(m.find("unknown")).isEmpty();
        assertThat(m.find(null)).isEmpty();
        m.terminate(s.id());
        assertThat(m.find(s.id())).isEmpty();
        m.terminate(s.id()); // idempotent
        m.terminate("unknown");
    }

    @Test void capIsEnforcedAndFreedByTermination() {
        SessionManager m = new SessionManager(clock, 3, Duration.ofMinutes(30));
        McpSession first = m.create("2025-11-25");
        m.create("2025-11-25");
        m.create("2025-11-25");
        assertThatThrownBy(() -> m.create("2025-11-25")).isInstanceOf(SessionManager.TooManySessionsException.class);
        m.terminate(first.id());
        m.terminate(first.id()); // a double terminate must not free a second slot
        m.create("2025-11-25");
        assertThatThrownBy(() -> m.create("2025-11-25")).isInstanceOf(SessionManager.TooManySessionsException.class);
    }

    @Test void idleSessionsExpireAndUseResetsTheIdleTimer() {
        SessionManager m = new SessionManager(clock, 10, Duration.ofMinutes(30));
        McpSession used = m.create("2025-11-25");
        McpSession idle = m.create("2025-11-25");
        clock.advance(Duration.ofMinutes(20));
        assertThat(m.find(used.id())).isPresent();
        clock.advance(Duration.ofMinutes(20));
        assertThat(m.find(idle.id())).isEmpty();
        assertThat(m.find(used.id())).isPresent();
        clock.advance(Duration.ofMinutes(30));
        assertThat(m.find(used.id())).isEmpty();
    }

    /** Sessions nobody looks up again still stop counting against the cap once idle. */
    @Test void expiredSessionsAreReclaimedAtTheCap() {
        SessionManager m = new SessionManager(clock, 2, Duration.ofMinutes(30));
        m.create("2025-11-25");
        m.create("2025-11-25");
        clock.advance(Duration.ofMinutes(31));
        m.create("2025-11-25");
        m.create("2025-11-25");
        assertThatThrownBy(() -> m.create("2025-11-25")).isInstanceOf(SessionManager.TooManySessionsException.class);
    }

    @Test void endedListenersRunOnceOnTerminateAndOnExpiry() {
        SessionManager m = new SessionManager(clock, 10, Duration.ofMinutes(30));
        List<String> ended = new ArrayList<>();
        m.onEnded(ended::add);
        McpSession terminated = m.create("2025-11-25");
        McpSession lookedUp = m.create("2025-11-25");
        McpSession swept = m.create("2025-11-25");

        m.terminate(terminated.id());
        m.terminate(terminated.id());
        assertThat(ended).containsExactly(terminated.id());

        clock.advance(Duration.ofMinutes(30));
        assertThat(m.find(lookedUp.id())).isEmpty();
        m.sweepExpired();
        assertThat(ended).containsExactly(terminated.id(), lookedUp.id(), swept.id());
    }
}
