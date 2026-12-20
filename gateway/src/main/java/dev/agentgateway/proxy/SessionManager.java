package dev.agentgateway.proxy;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Live agent sessions. Ids are 32 bytes from {@link SecureRandom}, base64url without padding, so they
 * cannot be guessed or enumerated.
 *
 * <p>Sessions are bounded: at most {@value #MAX_SESSIONS} live at once, and a session idle for
 * {@link #IDLE_TIMEOUT} is gone. Until inbound auth arrives (M2) anyone can {@code initialize}, so
 * without the cap the endpoint would let any caller grow gateway memory without limit. The count is
 * reserved before a session is stored, so concurrent creators cannot overshoot the cap. Expiry is
 * checked lazily on lookup, and expired sessions are swept when the cap is reached.
 */
@Component
public class SessionManager {
    static final int MAX_SESSIONS = 10_000;
    static final Duration IDLE_TIMEOUT = Duration.ofMinutes(30);
    private static final int ID_BYTES = 32;

    /** Thrown by {@link #create} when the live-session cap is reached. */
    public static final class TooManySessionsException extends RuntimeException {
        TooManySessionsException() {
            super("session limit reached");
        }
    }

    private static final class Entry {
        final McpSession session;
        volatile Instant lastUsed;

        Entry(McpSession session) {
            this.session = session;
            this.lastUsed = session.createdAt();
        }
    }

    private final SecureRandom random = new SecureRandom();
    private final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
    private final Map<String, Entry> sessions = new ConcurrentHashMap<>();
    private final AtomicInteger live = new AtomicInteger();
    private final Clock clock;
    private final int maxSessions;
    private final Duration idleTimeout;

    @Autowired
    public SessionManager() {
        this(Clock.systemUTC(), MAX_SESSIONS, IDLE_TIMEOUT);
    }

    SessionManager(Clock clock, int maxSessions, Duration idleTimeout) {
        this.clock = clock;
        this.maxSessions = maxSessions;
        this.idleTimeout = idleTimeout;
    }

    /** @throws TooManySessionsException if {@value #MAX_SESSIONS} sessions are live */
    public McpSession create(String protocolVersion) {
        if (!reserve()) {
            sweepExpired();
            if (!reserve()) throw new TooManySessionsException();
        }
        McpSession session = new McpSession(newId(), protocolVersion, clock.instant());
        sessions.put(session.id(), new Entry(session));
        return session;
    }

    /** The live session with this id, marking it used; empty if unknown, terminated or idle too long. */
    public Optional<McpSession> find(String id) {
        if (id == null) return Optional.empty();
        Entry entry = sessions.get(id);
        if (entry == null) return Optional.empty();
        Instant now = clock.instant();
        if (expired(entry, now)) {
            remove(id, entry);
            return Optional.empty();
        }
        entry.lastUsed = now;
        return Optional.of(entry.session);
    }

    /** Ends the session; a no-op for unknown ids. */
    public void terminate(String id) {
        if (id == null) return;
        Entry entry = sessions.get(id);
        if (entry != null) remove(id, entry);
    }

    private boolean reserve() {
        while (true) {
            int n = live.get();
            if (n >= maxSessions) return false;
            if (live.compareAndSet(n, n + 1)) return true;
        }
    }

    /** Frees the slot only if this call removed the entry, so a race cannot free it twice. */
    private void remove(String id, Entry entry) {
        if (sessions.remove(id, entry)) live.decrementAndGet();
    }

    private void sweepExpired() {
        Instant now = clock.instant();
        sessions.forEach((id, entry) -> {
            if (expired(entry, now)) remove(id, entry);
        });
    }

    private boolean expired(Entry entry, Instant now) {
        return !entry.lastUsed.plus(idleTimeout).isAfter(now);
    }

    private String newId() {
        byte[] bytes = new byte[ID_BYTES];
        random.nextBytes(bytes);
        return encoder.encodeToString(bytes);
    }
}
