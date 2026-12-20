package dev.agentgateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.identity.CallerIdentity;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class AgentEventStreamsTest {
    private static final CallerIdentity OWNER = new CallerIdentity("acme", "alice", "coding-agent");
    private final SessionManager sessions = new SessionManager(new SessionProperties(null));
    private final DownstreamRegistry registry = new DownstreamRegistry(List.of());
    private final AgentEventStreams streams = new AgentEventStreams(sessions, new ToolCatalog(registry), registry,
            Duration.ofMillis(250), Duration.ofHours(1));

    @AfterEach void close() {
        streams.close();
    }

    /** Records the data of every event sent; optionally fails every send. */
    private static final class TestEmitter extends SseEmitter {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final boolean broken;
        volatile boolean completed;

        TestEmitter(boolean broken) {
            super(0L);
            this.broken = broken;
        }

        @Override public void send(SseEventBuilder builder) throws IOException {
            if (broken) throw new IOException("connection reset");
            StringBuilder text = new StringBuilder();
            builder.build().forEach(d -> text.append(d.getData()));
            if (text.indexOf("data:") >= 0) sent.add(text.toString());
        }

        @Override public void complete() {
            completed = true;
        }
    }

    private static final Notification LIST_CHANGED = new Notification("notifications/tools/list_changed", null);

    @Test void brokenStreamIsRemovedAndOthersStillReceive() {
        String a = sessions.create("2025-11-25", OWNER).id();
        String b = sessions.create("2025-11-25", OWNER).id();
        TestEmitter broken = new TestEmitter(true);
        TestEmitter healthy = new TestEmitter(false);
        streams.register(a, broken);
        streams.register(b, healthy);

        streams.broadcast(LIST_CHANGED);

        await().atMost(Duration.ofSeconds(5)).until(() -> healthy.sent.size() == 1);
        assertThat(healthy.sent.getFirst()).isEqualTo(
                "event:message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n");
        await().atMost(Duration.ofSeconds(5)).until(() -> !streams.hasStream(a));
        assertThat(broken.completed).isTrue();
        TestEmitter reconnected = new TestEmitter(false);
        streams.register(a, reconnected); // the session may reconnect
        streams.broadcast(LIST_CHANGED);
        await().atMost(Duration.ofSeconds(5)).until(() -> reconnected.sent.size() == 1);
    }

    @Test void newStreamReplacesTheSessionsOldOneAndSendTargetsOnlyThatSession() {
        String a = sessions.create("2025-11-25", OWNER).id();
        String b = sessions.create("2025-11-25", OWNER).id();
        TestEmitter old = new TestEmitter(false);
        TestEmitter ea = new TestEmitter(false);
        TestEmitter eb = new TestEmitter(false);
        streams.register(a, old);
        streams.register(a, ea);
        streams.register(b, eb);
        assertThat(old.completed).isTrue();
        assertThat(streams.streamCount()).isEqualTo(2);

        streams.send(a, LIST_CHANGED);
        await().atMost(Duration.ofSeconds(5)).until(() -> ea.sent.size() == 1);
        assertThat(eb.sent).isEmpty();
        assertThat(old.sent).isEmpty();
    }

    /** Concurrent registrations for one session leave exactly one live stream, and it receives events. */
    @Test void concurrentRegistrationsLeaveExactlyOneLiveStream() throws Exception {
        String a = sessions.create("2025-11-25", OWNER).id();
        List<TestEmitter> emitters = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) emitters.add(new TestEmitter(false));
        var start = new java.util.concurrent.CountDownLatch(1);
        List<Thread> threads = new java.util.ArrayList<>();
        for (TestEmitter e : emitters) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                } catch (InterruptedException ex) {
                    return;
                }
                streams.register(a, e);
                streams.broadcast(LIST_CHANGED); // broadcasts racing the swaps must not fail
            }));
        }
        start.countDown();
        for (Thread t : threads) t.join();

        assertThat(streams.streamCount()).isEqualTo(1);
        List<TestEmitter> live = emitters.stream().filter(e -> !e.completed).toList();
        assertThat(live).hasSize(1);
        streams.broadcast(LIST_CHANGED);
        await().atMost(Duration.ofSeconds(5)).until(() -> !live.getFirst().sent.isEmpty());
    }

    /** Payload text cannot start a new SSE line: the codec escapes line breaks inside JSON strings. */
    @Test void payloadCannotInjectSseFields() {
        String a = sessions.create("2025-11-25", OWNER).id();
        TestEmitter e = new TestEmitter(false);
        streams.register(a, e);
        var params = tools.jackson.databind.json.JsonMapper.builder().build().createObjectNode()
                .put("text", "x\nevent: evil\r\ndata: {}\u2028");
        streams.send(a, new Notification("notifications/tools/list_changed", params));
        await().atMost(Duration.ofSeconds(5)).until(() -> e.sent.size() == 1);
        String event = e.sent.getFirst();
        // SSE splits lines on CR and LF only: one event line, one data line, the blank terminator.
        assertThat(event).doesNotContain("\r");
        assertThat(event.chars().filter(c -> c == '\n').count()).isEqualTo(3);
        assertThat(event).startsWith("event:message\ndata: {").endsWith("}\n\n");
    }

    @Test void sessionEndCompletesItsStream() {
        String a = sessions.create("2025-11-25", OWNER).id();
        TestEmitter e = new TestEmitter(false);
        streams.register(a, e);
        sessions.terminate(a);
        assertThat(e.completed).isTrue();
        assertThat(streams.hasStream(a)).isFalse();
        streams.broadcast(LIST_CHANGED); // nothing registered: no effect, no exception
    }

    @Test void listChangedFromDownstreamsIsCoalescedIntoOneBroadcast() throws Exception {
        String a = sessions.create("2025-11-25", OWNER).id();
        TestEmitter e = new TestEmitter(false);
        streams.register(a, e);
        streams.toolsChanged("fs");
        streams.toolsChanged("crm");
        streams.toolsChanged("fs");
        await().atMost(Duration.ofSeconds(5)).until(() -> e.sent.size() == 1);
        Thread.sleep(500);
        assertThat(e.sent).hasSize(1);
    }
}
