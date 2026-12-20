package dev.agentgateway.downstream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import dev.agentgateway.testsupport.FakeStdioServer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class StdioDownstreamTransportTest {
    private static final Duration SECONDS_5 = Duration.ofSeconds(5);
    private static final int ONE_MIB = 1_048_576;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private StdioDownstreamTransport t;

    @BeforeEach void startFake() throws Exception {
        t = new StdioDownstreamTransport(FakeStdioServer.command(), Map.of("FAKE_VAR", "v"), ONE_MIB);
        t.start();
    }

    @AfterEach void closeTransport() {
        t.close();
    }

    private static ObjectNode obj(String k, Object v) {
        ObjectNode o = MAPPER.createObjectNode();
        o.set(k, MAPPER.valueToTree(v));
        return o;
    }

    private static JsonNode result(CompletableFuture<JsonRpcMessage> f) throws Exception {
        JsonRpcMessage m = f.get(10, SECONDS);
        assertThat(m).isInstanceOf(Response.class);
        return ((Response) m).result();
    }

    private static int errorCode(CompletableFuture<JsonRpcMessage> f) throws Exception {
        return errorCode(f.get(10, SECONDS));
    }

    private static int errorCode(JsonRpcMessage m) {
        assertThat(m).isInstanceOf(ErrorResponse.class);
        return ((ErrorResponse) m).code();
    }

    private void awaitEchoWorks() throws Exception {
        long deadline = System.nanoTime() + SECONDS_5.toNanos();
        while (true) {
            JsonRpcMessage m = t.request("echo", obj("up", true), SECONDS_5).get(10, SECONDS);
            if (m instanceof Response r) {
                assertThat(r.result()).isEqualTo(obj("up", true));
                return;
            }
            assertThat(errorCode(m)).isEqualTo(-32001);
            assertThat(System.nanoTime()).as("restart within 5 s").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    @Test void requestResponseRoundTrip() throws Exception {
        assertThat(result(t.request("echo", obj("x", 1), SECONDS_5))).isEqualTo(obj("x", 1));
    }

    @Test void concurrentRequestsWithSameAgentIdNeverCross() throws Exception {
        // Agent ids never enter the transport (it assigns wire ids), so 50 concurrent callers that
        // might all have used id 1 upstream each get exactly their own answer.
        var go = new CountDownLatch(1);
        var futures = new AtomicReferenceArray<CompletableFuture<JsonRpcMessage>>(50);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            int n = i;
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                futures.set(n, t.request("echo", obj("n", n), SECONDS_5));
            }));
        }
        go.countDown();
        for (Thread th : threads) th.join();
        for (int i = 0; i < 50; i++) {
            assertThat(result(futures.get(i)).get("n").asInt()).isEqualTo(i);
        }
    }

    @Test void downstreamErrorPassesThroughWithWireId() throws Exception {
        JsonRpcMessage m = t.request("no-such-method", null, SECONDS_5).get(10, SECONDS);
        assertThat(errorCode(m)).isEqualTo(-32601);
        assertThat(((ErrorResponse) m).id().isIntegralNumber()).isTrue();
    }

    @Test void timeoutYieldsDownstreamTimeout() throws Exception {
        JsonRpcMessage m = t.request("slow", obj("ms", 2000), Duration.ofMillis(200)).get(10, SECONDS);
        assertThat(errorCode(m)).isEqualTo(-32002);
        assertThat(((ErrorResponse) m).id()).isNull();
    }

    @Test void timedOutRequestIsRemovedAndLateResponseDropped() throws Exception {
        assertThat(errorCode(t.request("slow", obj("ms", 500), Duration.ofMillis(100)))).isEqualTo(-32002);
        assertThat(t.pendingCount()).isZero();
        Thread.sleep(700); // the late response arrives and must be dropped, not mis-delivered
        assertThat(result(t.request("echo", obj("after", 1), SECONDS_5))).isEqualTo(obj("after", 1));
        assertThat(t.pendingCount()).isZero();
    }

    @Test void processDeathFailsPendingCallsFast() throws Exception {
        var pending = t.request("slow", obj("ms", 10_000), Duration.ofSeconds(30));
        t.request("die", null, SECONDS_5);
        assertThat(errorCode(pending.get(2, SECONDS))).isEqualTo(-32001); // within 2 s, not 30
    }

    @Test void restartsAfterDeath() throws Exception {
        assertThat(errorCode(t.request("die", null, SECONDS_5))).isEqualTo(-32001);
        awaitEchoWorks();
    }

    @Test void restartListenersRunAfterRespawnButNotOnFirstStart() throws Exception {
        var restarts = new AtomicInteger();
        t.onRestart(restarts::incrementAndGet);
        assertThat(result(t.request("echo", obj("x", 1), SECONDS_5))).isEqualTo(obj("x", 1));
        assertThat(restarts.get()).isZero();
        t.request("die", null, SECONDS_5).get(10, SECONDS);
        awaitEchoWorks();
        assertThat(restarts.get()).isEqualTo(1);
    }

    /** Fired at the moment of death: before in-flight calls fail and before any respawn. */
    @Test void connectionLostFiresBeforePendingCallsFailAndBeforeRespawn() throws Exception {
        var restarts = new AtomicInteger();
        var lost = new AtomicInteger();
        var pendingAtLoss = new AtomicInteger(-1);
        var restartsAtLoss = new AtomicInteger(-1);
        t.onRestart(restarts::incrementAndGet);
        t.onConnectionLost(() -> {
            lost.incrementAndGet();
            pendingAtLoss.set(t.pendingCount());
            restartsAtLoss.set(restarts.get());
        });
        var pending = t.request("slow", obj("ms", 10_000), Duration.ofSeconds(30));
        t.request("die", null, SECONDS_5);
        assertThat(errorCode(pending.get(2, SECONDS))).isEqualTo(-32001);
        assertThat(lost.get()).isEqualTo(1);
        assertThat(pendingAtLoss.get()).as("pending calls not yet swept").isPositive();
        assertThat(restartsAtLoss.get()).as("not yet respawned").isZero();
        awaitEchoWorks();
        assertThat(restarts.get()).isEqualTo(1);
        t.close();
        assertThat(lost.get()).as("close is not a connection loss").isEqualTo(1);
    }

    @Test void requestWhileDownFailsImmediately() throws Exception {
        t.request("die", null, SECONDS_5).get(10, SECONDS);
        // Process is down (restart backoff >= 200 ms): no queueing, an immediate -32001.
        CompletableFuture<JsonRpcMessage> f = t.request("echo", obj("x", 1), Duration.ofSeconds(30));
        assertThat(f).isDone();
        assertThat(errorCode(f)).isEqualTo(-32001);
    }

    @Test void oversizedLineBlocked() throws Exception {
        assertThat(errorCode(t.request("big", obj("bytes", 1_048_577), SECONDS_5))).isEqualTo(-32003);
        assertThat(result(t.request("echo", obj("ok", true), SECONDS_5))).isEqualTo(obj("ok", true)); // stream resynced
    }

    @Test void oversizedLineWithIdLastFailsOldestPending() throws Exception {
        assertThat(errorCode(t.request("big-id-last", obj("bytes", 1_048_577), SECONDS_5))).isEqualTo(-32003);
        assertThat(result(t.request("echo", obj("ok", true), SECONDS_5))).isEqualTo(obj("ok", true));
    }

    @Test void serverNotificationsReachListener() throws Exception {
        var received = new CopyOnWriteArrayList<JsonRpcMessage>();
        t.onServerMessage(received::add);
        result(t.request("notify-me", obj("x", 1), SECONDS_5));
        assertThat(received).hasSize(1);
        assertThat(received.getFirst()).isInstanceOfSatisfying(Notification.class,
                n -> assertThat(n.method()).isEqualTo("notifications/message"));
    }

    @Test void serverInitiatedRequestReachesListenerAndRespondReplies() throws Exception {
        t.onServerMessage(m -> {
            if (m instanceof Request r) t.respond(new Response(r.id(), obj("answer", 42)));
        });
        assertThat(result(t.request("ask", null, SECONDS_5))).isEqualTo(obj("answer", 42));
    }

    @Test void stderrIsDrainedNotParsed() throws Exception {
        assertThat(result(t.request("stderr", obj("x", 1), SECONDS_5))).isEqualTo(obj("x", 1));
        assertThat(result(t.request("echo", obj("y", 2), SECONDS_5))).isEqualTo(obj("y", 2));
    }

    @Test void childEnvironmentHoldsOnlyPathAndSuppliedVars() throws Exception {
        JsonNode env = result(t.request("env", null, SECONDS_5));
        assertThat(env.propertyNames()).containsExactlyInAnyOrder("PATH", "FAKE_VAR");
        assertThat(env.get("FAKE_VAR").asString()).isEqualTo("v");
    }

    @Test @Timeout(15) void childThatStopsReadingStdinNeverBlocksCallers() throws Exception {
        t.request("stop-reading", null, Duration.ofSeconds(30));
        // ~2.5 MB of requests: far past the OS pipe buffer, so the stdin writer is stuck.
        ObjectNode filler = obj("pad", "p".repeat(100_000));
        for (int i = 0; i < 25; i++) {
            long start = System.nanoTime();
            t.request("echo", filler, Duration.ofSeconds(30));
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
        }
        long start = System.nanoTime();
        CompletableFuture<JsonRpcMessage> f = t.request("echo", obj("x", 1), Duration.ofMillis(300));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("request() must not block").isLessThan(Duration.ofMillis(200));
        assertThat(errorCode(f.get(1, SECONDS))).isEqualTo(-32002);
    }

    @Test void closeFailsPendingAndRefusesNewRequests() throws Exception {
        var pending = t.request("slow", obj("ms", 10_000), Duration.ofSeconds(30));
        t.close();
        assertThat(errorCode(pending.get(2, SECONDS))).isEqualTo(-32001);
        CompletableFuture<JsonRpcMessage> after = t.request("echo", obj("x", 1), SECONDS_5);
        assertThat(after).isDone();
        assertThat(errorCode(after)).isEqualTo(-32001);
    }
}
