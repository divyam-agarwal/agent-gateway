package dev.agentgateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.agentgateway.identity.CallerIdentity;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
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

    private static final CallerIdentity ALICE = new CallerIdentity("acme", "alice", "coding-agent");
    private static final CallerIdentity BOB = new CallerIdentity("acme", "bob", "coding-agent");
    private static final String V = "2025-11-25";

    /** A manager whose per-principal cap is out of the way, for tests of everything else. */
    private SessionManager manager(int maxSessions) {
        return new SessionManager(clock, maxSessions, Integer.MAX_VALUE, Duration.ofMinutes(30));
    }

    @Test void productionLimits() {
        assertThat(SessionManager.MAX_SESSIONS).isEqualTo(10_000);
        assertThat(SessionManager.IDLE_TIMEOUT).isEqualTo(Duration.ofMinutes(30));
        assertThat(new SessionProperties(null).perPrincipalMax()).isEqualTo(10);
    }

    @Test void idsAre32RandomBytesBase64UrlUnpadded() {
        SessionManager m = manager(1000);
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            McpSession s = m.create(V, ALICE);
            assertThat(s.id()).matches("[A-Za-z0-9_-]{43}");
            assertThat(Base64.getUrlDecoder().decode(s.id())).hasSize(32);
            assertThat(s.protocolVersion()).isEqualTo("2025-11-25");
            assertThat(s.createdAt()).isEqualTo(clock.instant());
            assertThat(s.owner()).isEqualTo(ALICE);
            assertThat(s.toString()).doesNotContain(s.id());
            ids.add(s.id());
        }
        assertThat(ids).hasSize(200);
    }

    @Test void findAndTerminate() {
        SessionManager m = manager(10);
        McpSession s = m.create(V, ALICE);
        assertThat(m.find(s.id())).contains(s);
        assertThat(m.find("unknown")).isEmpty();
        assertThat(m.find(null)).isEmpty();
        m.terminate(s.id());
        assertThat(m.find(s.id())).isEmpty();
        m.terminate(s.id()); // idempotent
        m.terminate("unknown");
    }

    @Test void capIsEnforcedAndFreedByTermination() {
        SessionManager m = manager(3);
        McpSession first = m.create(V, ALICE);
        m.create(V, ALICE);
        m.create(V, ALICE);
        assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.TooManySessionsException.class);
        m.terminate(first.id());
        m.terminate(first.id()); // a double terminate must not free a second slot
        m.create(V, ALICE);
        assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.TooManySessionsException.class);
    }

    @Test void idleSessionsExpireAndUseResetsTheIdleTimer() {
        SessionManager m = manager(10);
        McpSession used = m.create(V, ALICE);
        McpSession idle = m.create(V, ALICE);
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
        SessionManager m = manager(2);
        m.create(V, ALICE);
        m.create(V, ALICE);
        clock.advance(Duration.ofMinutes(31));
        m.create(V, ALICE);
        m.create(V, ALICE);
        assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.TooManySessionsException.class);
    }

    @Test void endedListenersRunOnceOnTerminateAndOnExpiry() {
        SessionManager m = manager(10);
        List<String> ended = new ArrayList<>();
        m.onEnded(ended::add);
        McpSession terminated = m.create(V, ALICE);
        McpSession lookedUp = m.create(V, ALICE);
        McpSession swept = m.create(V, ALICE);

        m.terminate(terminated.id());
        m.terminate(terminated.id());
        assertThat(ended).containsExactly(terminated.id());

        clock.advance(Duration.ofMinutes(30));
        assertThat(m.find(lookedUp.id())).isEmpty();
        m.sweepExpired();
        assertThat(ended).containsExactly(terminated.id(), lookedUp.id(), swept.id());
    }

    // ---- per-principal binding and cap -------------------------------------------------------------

    @Test void perPrincipalCapIsEnforced() {
        SessionManager m = new SessionManager(clock, 1000, 10, Duration.ofMinutes(30));
        for (int i = 0; i < 10; i++) m.create(V, ALICE);
        assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.PrincipalSessionLimitException.class);
        m.create(V, BOB);
        // The principal is the whole (tenant, user, agent) triple: each part alone is a different one.
        m.create(V, new CallerIdentity("globex", "alice", "coding-agent"));
        m.create(V, new CallerIdentity("acme", "alice", "other-agent"));
        // A refused create took no global slot either: 1000 - 13 are still free.
        for (int i = 0; i < 9; i++) m.create(V, BOB);
        assertThatThrownBy(() -> m.create(V, BOB)).isInstanceOf(SessionManager.PrincipalSessionLimitException.class);
    }

    /** Review Focus 5: every end path (DELETE, expiry found by a lookup, sweep) frees the slot. */
    @Test void capSlotFreedOnTerminateExpiryAndSweep() {
        SessionManager m = new SessionManager(clock, 1000, 2, Duration.ofMinutes(30));
        McpSession terminated = m.create(V, ALICE);
        m.create(V, ALICE);
        assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.PrincipalSessionLimitException.class);

        m.terminate(terminated.id());
        m.terminate(terminated.id()); // a double terminate must not free a second slot
        McpSession lookedUp = m.create(V, ALICE);
        assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.PrincipalSessionLimitException.class);

        clock.advance(Duration.ofMinutes(30));
        assertThat(m.findOwned(lookedUp.id(), ALICE)).isEmpty(); // expiry found by a lookup
        m.create(V, ALICE);
        m.sweepExpired(); // ends the other expired one
        m.create(V, ALICE);
        assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.PrincipalSessionLimitException.class);

        // Expired sessions nobody looked up are reclaimed when the principal reaches its cap.
        clock.advance(Duration.ofMinutes(30));
        m.create(V, ALICE);
        m.create(V, ALICE);
    }

    @Test void foreignLookupIsEmptyAndDoesNotRefreshLastUsed() {
        SessionManager m = manager(10);
        McpSession s = m.create(V, ALICE);
        assertThat(m.findOwned(s.id(), ALICE)).contains(s);
        assertThat(m.findOwned(s.id(), BOB)).isEmpty();
        assertThat(m.findOwned(s.id(), new CallerIdentity("globex", "alice", "coding-agent"))).isEmpty();
        assertThat(m.findOwned(s.id(), new CallerIdentity("acme", "alice", "other-agent"))).isEmpty();
        assertThat(m.findOwned("unknown", ALICE)).isEmpty();
        assertThat(m.findOwned(null, ALICE)).isEmpty();

        clock.advance(Duration.ofMinutes(20));
        assertThat(m.findOwned(s.id(), BOB)).isEmpty(); // must not keep the session alive
        clock.advance(Duration.ofMinutes(10));
        assertThat(m.findOwned(s.id(), ALICE)).isEmpty(); // 30 min since the owner last used it
    }

    @Test void foreignLookupDoesNotEndTheSession() {
        SessionManager m = manager(10);
        List<String> ended = new ArrayList<>();
        m.onEnded(ended::add);
        McpSession s = m.create(V, ALICE);
        assertThat(m.findOwned(s.id(), BOB)).isEmpty();
        assertThat(ended).isEmpty();
        assertThat(m.findOwned(s.id(), ALICE)).contains(s);
    }

    @Test void concurrentCreatesNeverExceedPerPrincipalCap() throws InterruptedException {
        SessionManager m = new SessionManager(clock, 10_000, 10, Duration.ofMinutes(30));
        AtomicInteger created = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    start.await();
                    m.create(V, ALICE);
                    created.incrementAndGet();
                } catch (SessionManager.PrincipalSessionLimitException e) {
                    refused.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        start.countDown();
        for (Thread t : threads) t.join();
        assertThat(created.get()).isEqualTo(10);
        assertThat(refused.get()).isEqualTo(54);
    }

    /** At the global cap, a create refused there must give back the per-principal slot it reserved. */
    @Test void globalRefusalReleasesThePrincipalSlot() {
        SessionManager m = new SessionManager(clock, 2, 2, Duration.ofMinutes(30));
        m.create(V, BOB);
        McpSession bobs = m.create(V, BOB);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.TooManySessionsException.class);
        }
        m.terminate(bobs.id());
        m.create(V, ALICE); // would be PrincipalSessionLimitException had the refusals leaked slots
        assertThatThrownBy(() -> m.create(V, ALICE)).isInstanceOf(SessionManager.TooManySessionsException.class);
    }

    @Test void ownerIsRequired() {
        SessionManager m = manager(10);
        assertThatThrownBy(() -> m.create(V, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> m.findOwned("x", null)).isInstanceOf(NullPointerException.class);
    }
}
