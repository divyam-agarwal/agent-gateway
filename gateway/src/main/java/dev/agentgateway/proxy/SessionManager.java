package dev.agentgateway.proxy;

import dev.agentgateway.identity.CallerIdentity;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Live agent sessions. Ids are 32 bytes from {@link SecureRandom}, base64url without padding, so they
 * cannot be guessed or enumerated.
 *
 * <p>Each session belongs to the principal (tenant, user, agent) that created it, and
 * {@link #findOwned} finds it for that principal only: for anyone else it does not exist, and a
 * foreign lookup neither refreshes nor ends it (ADR-0006).
 *
 * <p>Sessions are bounded: at most {@value #MAX_SESSIONS} live at once, at most
 * {@code gateway.sessions.per-principal-max} (default 10) per principal, and a session idle for
 * {@link #IDLE_TIMEOUT} is gone. Only authenticated, registered agents reach {@link #create}, so the
 * per-principal cap bounds what one identity can hold, and the global cap bounds the total. Both
 * counts are reserved before a session is stored, so concurrent creators cannot overshoot either cap,
 * and both are released in the one {@code remove} path every end (terminate, expiry found by a
 * lookup, sweep) goes through. Expiry is checked lazily on lookup; expired sessions are also swept
 * when a cap is reached and periodically by {@link AgentEventStreams}, so an idle session's event
 * stream is closed even if nothing looks it up.
 */
@Component
@EnableConfigurationProperties(SessionProperties.class)
public class SessionManager {
    private static final Logger log = LoggerFactory.getLogger(SessionManager.class);
    static final int MAX_SESSIONS = 10_000;
    static final Duration IDLE_TIMEOUT = Duration.ofMinutes(30);
    private static final int ID_BYTES = 32;

    /** Thrown by {@link #create} when the live-session cap is reached. */
    public static final class TooManySessionsException extends RuntimeException {
        TooManySessionsException() {
            super("session limit reached");
        }
    }

    /** Thrown by {@link #create} when the principal already holds its maximum of live sessions. */
    public static final class PrincipalSessionLimitException extends RuntimeException {
        PrincipalSessionLimitException() {
            super("per-principal session limit reached");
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
    /** Live sessions per owner; a principal with none has no entry, so the map stays bounded by {@link #sessions}. */
    private final Map<CallerIdentity, Integer> perPrincipal = new ConcurrentHashMap<>();
    private final List<Consumer<String>> endedListeners = new CopyOnWriteArrayList<>();
    private final Clock clock;
    private final int maxSessions;
    private final int perPrincipalMax;
    private final Duration idleTimeout;

    @Autowired
    public SessionManager(SessionProperties properties) {
        this(Clock.systemUTC(), MAX_SESSIONS, properties.perPrincipalMax(), IDLE_TIMEOUT);
    }

    SessionManager(Clock clock, int maxSessions, int perPrincipalMax, Duration idleTimeout) {
        this.clock = clock;
        this.maxSessions = maxSessions;
        this.perPrincipalMax = perPrincipalMax;
        this.idleTimeout = idleTimeout;
    }

    /**
     * A new session owned by {@code owner}.
     *
     * @throws PrincipalSessionLimitException if {@code owner} already holds its maximum of live sessions
     * @throws TooManySessionsException if {@value #MAX_SESSIONS} sessions are live
     */
    public McpSession create(String protocolVersion, CallerIdentity owner) {
        Objects.requireNonNull(owner, "owner");
        if (!reservePrincipal(owner)) {
            sweepExpired();
            if (!reservePrincipal(owner)) throw new PrincipalSessionLimitException();
        }
        if (!reserve()) {
            sweepExpired();
            if (!reserve()) {
                releasePrincipal(owner);
                throw new TooManySessionsException();
            }
        }
        McpSession session = new McpSession(newId(), protocolVersion, clock.instant(), owner);
        sessions.put(session.id(), new Entry(session));
        return session;
    }

    /**
     * The live session with this id if {@code caller} owns it, marking it used. Empty if unknown,
     * terminated, idle too long, or owned by anyone else; a session owned by someone else is left
     * exactly as it was (not marked used, not ended), so the lookup cannot keep it alive or end it.
     */
    public Optional<McpSession> findOwned(String id, CallerIdentity caller) {
        Objects.requireNonNull(caller, "caller");
        return find(id, session -> session.owner().equals(caller));
    }

    /**
     * The live session with this id, whoever owns it, marking it used. Package-private on purpose:
     * anything acting on an agent-supplied id must use {@link #findOwned}.
     */
    Optional<McpSession> find(String id) {
        return find(id, session -> true);
    }

    private Optional<McpSession> find(String id, Predicate<McpSession> visible) {
        if (id == null) return Optional.empty();
        Entry entry = sessions.get(id);
        if (entry == null || !visible.test(entry.session)) return Optional.empty();
        Instant now = clock.instant();
        if (expired(entry, now)) {
            remove(id, entry);
            return Optional.empty();
        }
        entry.lastUsed = now;
        return Optional.of(entry.session);
    }

    /**
     * Runs with a session's id once when it ends (terminated, or found expired by a lookup or sweep),
     * on the thread that ended it. Must not block.
     */
    public void onEnded(Consumer<String> listener) {
        endedListeners.add(listener);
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

    /** Takes one of the owner's slots, atomically with respect to every other create and remove. */
    private boolean reservePrincipal(CallerIdentity owner) {
        boolean[] reserved = {false};
        perPrincipal.compute(owner, (k, n) -> {
            int count = n == null ? 0 : n;
            if (count >= perPrincipalMax) return n;
            reserved[0] = true;
            return count + 1;
        });
        return reserved[0];
    }

    private void releasePrincipal(CallerIdentity owner) {
        perPrincipal.computeIfPresent(owner, (k, n) -> n <= 1 ? null : n - 1);
    }

    /**
     * The single end path: frees the global and per-principal slots only if this call removed the
     * entry, so a race cannot free them twice, then tells the end listeners.
     */
    private void remove(String id, Entry entry) {
        if (!sessions.remove(id, entry)) return;
        live.decrementAndGet();
        releasePrincipal(entry.session.owner());
        for (Consumer<String> listener : endedListeners) {
            try {
                listener.accept(id);
            } catch (RuntimeException e) {
                log.warn("session-ended listener failed", e);
            }
        }
    }

    /** Ends every session idle for longer than the timeout. */
    void sweepExpired() {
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
