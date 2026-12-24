/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.skywalking.oap.query.stream.handler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.SplitHttpResponse;
import com.linecorp.armeria.server.Server;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.OAuthTokenProvider;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.skywalking.oap.server.core.query.MetadataQueryService;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.OndemandLogQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamTimeoutException;
import org.apache.skywalking.oap.server.core.query.type.Attribute;
import org.apache.skywalking.oap.server.core.query.type.ServiceInstance;
import org.apache.skywalking.oap.server.library.server.http.HTTPServer;
import org.apache.skywalking.oap.server.library.server.http.HTTPServerConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Calls the Pod logs route on OAP's own HTTP server, in both HTTP versions. The Kubernetes API is a server of the test,
 * read with the client that OAP uses.
 */
@Timeout(60)
class PodLogStreamHandlerTest {
    private static final int FOLLOW_SECONDS = 6;
    private static final String REQUEST =
        "{\"condition\":{\"serviceInstanceId\":\"i-1\",\"container\":\"app\","
            + "\"duration\":{\"start\":\"2026-12-23 0800\",\"end\":\"2026-12-23 0815\",\"step\":\"MINUTE\"}},"
            + "\"follow\":false}";
    private static final String FOLLOW = REQUEST.replace("\"follow\":false", "\"follow\":true");
    private static final MetadataQueryService METADATA = mock(MetadataQueryService.class);
    private static final ClientFactory CLIENTS = ClientFactory.builder().build();
    private static final BlockingQueue<LogRequest> LOG_REQUESTS = new LinkedBlockingQueue<>();
    private static final org.apache.skywalking.oap.server.core.query.input.Duration DURATION =
        new org.apache.skywalking.oap.server.core.query.input.Duration();

    private static Server KUBERNETES_API;
    private static KubernetesClient KUBERNETES_CLIENT;
    private static int PORT;
    private static Instant START;
    private static Instant END;

    @BeforeAll
    static void startServers() throws IOException {
        KUBERNETES_API =
            Server.builder()
                  .requestTimeoutMillis(0)
                  .serviceUnder("/", (ctx, request) -> {
                      final LogRequest logRequest = new LogRequest(ctx.request().path());
                      ctx.log().whenComplete().thenAccept(ignored -> logRequest.ended.countDown());
                      LOG_REQUESTS.add(logRequest);
                      return logRequest.response;
                  })
                  .build();
        KUBERNETES_API.start().join();
        KUBERNETES_CLIENT = kubernetesClient(null);

        PORT = startOap(1, FOLLOW_SECONDS);

        DURATION.setStart("2026-12-23 0800");
        DURATION.setEnd("2026-12-23 0815");
        DURATION.setStep(Step.MINUTE);
        START = Instant.ofEpochMilli(DURATION.getStartTimestamp());
        END = Instant.ofEpochMilli(DURATION.getEndTimestamp());
    }

    private static KubernetesClient kubernetesClient(final OAuthTokenProvider credentials) {
        return new KubernetesClientBuilder().withConfig(
            new ConfigBuilder(Config.empty())
                .withMasterUrl("http://127.0.0.1:" + KUBERNETES_API.activeLocalPort())
                .withHttp2Disable(true)
                .withRequestTimeout(1000)
                .withRequestRetryBackoffLimit(0)
                .withOauthTokenProvider(credentials)
                .build()).build();
    }

    private static int startOap(final int progressSeconds, final int followSeconds) throws IOException {
        return startOap(progressSeconds, followSeconds, 100);
    }

    /**
     * @param maxStreams how many streams run at once, and besides them how many follow
     */
    private static int startOap(final int progressSeconds, final int followSeconds,
                                final int maxStreams) throws IOException {
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final HTTPServer server = new HTTPServer(
            HTTPServerConfig.builder().host("127.0.0.1").port(port).contextPath("/").idleTimeOut(30000).build());
        server.initialize();
        server.addHandler(
            new PodLogStreamHandler(
                new StreamResponder(
                    maxStreams, new QueryStreamOptions(Duration.ofSeconds(3), Duration.ofSeconds(progressSeconds)),
                    maxStreams, Duration.ofSeconds(followSeconds)),
                METADATA, () -> KUBERNETES_CLIENT),
            Collections.singletonList(HttpMethod.POST));
        server.start();
        return port;
    }

    @AfterAll
    static void stopServers() {
        KUBERNETES_CLIENT.close();
        KUBERNETES_API.stop().join();
        CLIENTS.close();
    }

    @BeforeEach
    void setUpInstance() throws IOException {
        LOG_REQUESTS.clear();
        reset(METADATA);
        final ServiceInstance instance = instance("shop", "cart-0");
        when(METADATA.getInstance("i-1")).thenReturn(instance);
    }

    @ParameterizedTest
    @ValueSource(strings = {"h1c", "h2c"})
    void writesEachLineAsARow(final String protocol) throws Exception {
        final StreamLines lines = open(protocol, REQUEST);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        assertEquals("/api/v1/namespaces/shop/pods/cart-0/log?container=app&timestamps=true&sinceTime=" + START,
                     log.path);
        log.answer();
        assertEquals("{\"source\":\"pod-logs\",\"incremental\":true,\"idsMayRepeat\":false,\"retrievedTimeRange\":"
                         + "{\"startTime\":" + START.toEpochMilli() + ",\"endTime\":" + END.toEpochMilli() + "},\"progressIntervalMs\":1000}",
                     lines.next().get("header").toString());

        log.write(START.plusNanos(1_234_567) + " one\n");
        assertEquals("{\"serviceName\":null,\"serviceId\":null,\"serviceInstanceName\":null,\"serviceInstanceId\":null,"
                         + "\"endpointId\":null,\"endpointName\":null,\"traceId\":null,\"timestamp\":"
                         + (START.toEpochMilli() + 1) + ",\"contentType\":\"TEXT\",\"content\":\"[app] one\",\"tags\":[]}",
                     lines.next().get("log").toString());

        // Neither the indentation nor an empty line is lost, and no part has to end with a line or a character.
        final byte[] text = (START.plusSeconds(1) + " \tat two\r\n" + START.plusSeconds(2) + " \n"
            + START.plusSeconds(3) + " gr\u00fc\u00dfe\nunable to retrieve container logs").getBytes(StandardCharsets.UTF_8);
        for (final byte b : text) {
            log.response.write(HttpData.copyOf(new byte[] {b}));
        }
        log.response.close();
        assertRow(lines.next(), 1, "[app] \tat two");
        assertRow(lines.next(), 2, "[app] ");
        assertRow(lines.next(), 3, "[app] gr\u00fc\u00dfe");
        assertRow(lines.next(), 3, "[app] unable to retrieve container logs");
        assertEquals("{\"rows\":5,\"completion\":\"EXHAUSTED\"}", lines.next().get("trailer").toString());
    }

    @Test
    void endsAtTheEndOfTheDuration() throws Exception {
        final StreamLines lines = open("h1c", REQUEST);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        log.write(END.minusMillis(1) + " in\n" + END + " out\n" + END.minusMillis(1) + " late\n");

        assertTrue(lines.next().has("header"));
        assertEquals("[app] in", lines.next().getAsJsonObject("log").get("content").getAsString());
        assertEquals("{\"rows\":1,\"completion\":\"EXHAUSTED\"}", lines.next().get("trailer").toString());
        assertTrue(log.ended.await(10, TimeUnit.SECONDS), "Kubernetes is not read any further");
    }

    @Test
    void filtersByTheKeywords() throws Exception {
        final StreamLines lines = open("h1c", REQUEST.replace(
            "\"container\"",
            "\"keywordsOfContent\":[\".*ERROR.*\",\"\\\\[app] WARN.*\"],"
                + "\"excludingKeywordsOfContent\":[\".*ignored.*\"],\"container\""));
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        log.write(START + " an ERROR\n" + START + " WARN\n" + START + " a WARN\n" + START + " an ERROR ignored\n");
        log.response.close();

        assertTrue(lines.next().has("header"));
        assertEquals("[app] an ERROR", lines.next().getAsJsonObject("log").get("content").getAsString());
        assertEquals("[app] WARN", lines.next().getAsJsonObject("log").get("content").getAsString());
        assertEquals(2, lines.next().getAsJsonObject("trailer").get("rows").getAsInt());
    }

    @Test
    void aLineTooLongForTheRegularExpressionIsAnError() throws Exception {
        final StreamLines lines = open("h1c", FOLLOW.replace(
            "\"container\"", "\"keywordsOfContent\":[\"(.|\\\\s)*ERROR(.|\\\\s)*\"],\"container\""));
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        log.write(START + " an ERROR\n");
        assertTrue(lines.next().has("header"));
        assertEquals("[app] an ERROR", lines.next().getAsJsonObject("log").get("content").getAsString());

        log.write(START + " " + "x".repeat(500_000) + "\n");

        final JsonObject error = lines.next().getAsJsonObject("error");
        assertEquals(500, error.get("status").getAsInt());
        assertEquals("the regular expression (.|\\s)*ERROR(.|\\s)* repeats a group and cannot match a line as long as "
                         + "500006 characters", error.get("detail").getAsString());
        assertTrue(log.ended.await(10, TimeUnit.SECONDS), "Kubernetes is not read any further");
    }

    @Test
    void linesThatAreFilteredOutAreNotProgressEach() throws Exception {
        final long startNanos = System.nanoTime();
        final StreamLines lines = open("h1c", FOLLOW.replace(
            "\"container\"", "\"keywordsOfContent\":[\".*ERROR.*\"],\"container\""));
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        for (int i = 0; i < 25; i++) {
            log.write(START + " info\n");
            TimeUnit.MILLISECONDS.sleep(50);
        }
        log.write(START + " ERROR\n");

        assertTrue(lines.next().has("header"));
        int progress = 0;
        JsonObject line = lines.next();
        while (line.has("progress")) {
            assertEquals("{\"rows\":0}", line.get("progress").toString());
            progress++;
            line = lines.next();
        }
        assertEquals("[app] ERROR", line.getAsJsonObject("log").get("content").getAsString());
        // The pauses take longer on a busy machine, and each second that passes has its progress.
        final long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos);
        assertTrue(progress >= 1 && progress <= seconds, progress + " progress lines in " + seconds + " s");
        lines.cancel();
    }

    @Test
    void aFloodOfLinesThatAreFilteredOutKeepsNeitherProgressNorTheTimeLimitBack() throws Exception {
        final StreamLines lines = open("h1c", FOLLOW.replace(
            "\"container\"", "\"keywordsOfContent\":[\".*ERROR.*\"],\"container\""));
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        final byte[] info = (START + " info\n").repeat(1000).getBytes(StandardCharsets.UTF_8);
        final Thread container = new Thread(() -> {
            while (log.response.tryWrite(HttpData.wrap(info))) {
                log.response.whenConsumed().join();
            }
        });
        container.setDaemon(true);
        container.start();

        assertTrue(lines.next().has("header"));
        int progress = 0;
        JsonObject line = lines.next();
        while (line.has("progress")) {
            progress++;
            line = lines.next();
        }
        assertEquals("{\"rows\":0,\"completion\":\"TIME_LIMIT\"}", line.get("trailer").toString());
        assertTrue(progress >= FOLLOW_SECONDS - 2 && progress <= FOLLOW_SECONDS + 1, "progress lines: " + progress);
    }

    @ParameterizedTest
    @ValueSource(strings = {"h1c", "h2c"})
    void followsUntilTheContainerStops(final String protocol) throws Exception {
        final StreamLines lines = open(protocol, FOLLOW);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        assertTrue(log.path.endsWith("&sinceTime=" + START + "&follow=true"), log.path);
        log.answer();
        assertEquals("{\"source\":\"pod-logs\",\"incremental\":true,\"idsMayRepeat\":false,\"progressIntervalMs\":1000}",
                     lines.next().get("header").toString());

        // A quiet container, then lines after the end of the duration.
        assertEquals("{\"rows\":0}", lines.next().get("progress").toString());
        log.write(END.plusSeconds(1) + " one\n");
        assertEquals("[app] one", lines.next().getAsJsonObject("log").get("content").getAsString());
        log.write(END.plusSeconds(2) + " two\n");
        assertEquals("[app] two", lines.next().getAsJsonObject("log").get("content").getAsString());
        log.response.close();
        assertEquals("{\"rows\":2,\"completion\":\"SOURCE_ENDED\"}", lines.next().get("trailer").toString());
    }

    @Test
    void followsNoLongerThanItMay() throws Exception {
        final long startNanos = System.nanoTime();
        final StreamLines lines = open("h1c", FOLLOW);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        log.write(START + " one\n");

        assertTrue(lines.next().has("header"));
        assertTrue(lines.next().has("log"));
        JsonObject last = lines.next();
        while (last.has("progress")) {
            last = lines.next();
        }
        assertEquals("{\"rows\":1,\"completion\":\"TIME_LIMIT\"}", last.get("trailer").toString());
        final long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(millis >= FOLLOW_SECONDS * 1000 && millis < FOLLOW_SECONDS * 1000 + 2000, "ended after " + millis);
        assertTrue(log.ended.await(10, TimeUnit.SECONDS));
    }

    @Test
    void streamsThatFollowDoNotKeepTheOthersOut() throws Exception {
        final WebClient client = client("h1c", startOap(1, FOLLOW_SECONDS, 1));
        final List<StreamLines> streams = new ArrayList<>();
        for (final String request : List.of(FOLLOW, REQUEST)) {
            final StreamLines lines = lines(client.post("/query/stream/pod-logs", request), Long.MAX_VALUE);
            LOG_REQUESTS.poll(10, TimeUnit.SECONDS).answer();
            assertTrue(lines.next().has("header"), request);
            streams.add(lines);
        }

        assertProblem(client.post("/query/stream/pod-logs", FOLLOW).aggregate().join(), 429,
                      "all 1 streams that may follow at once are in use");
        assertProblem(client.post("/query/stream/pod-logs", REQUEST).aggregate().join(), 429,
                      "all 1 streams that may run at once are in use");

        // The permit goes back to where it came from, not to the other limit.
        streams.get(0).cancel();
        StreamLines next = lines(client.post("/query/stream/pod-logs", FOLLOW), Long.MAX_VALUE);
        LogRequest log = LOG_REQUESTS.poll(100, TimeUnit.MILLISECONDS);
        for (int i = 0; i < 100 && log == null; i++) {
            next = lines(client.post("/query/stream/pod-logs", FOLLOW), Long.MAX_VALUE);
            log = LOG_REQUESTS.poll(100, TimeUnit.MILLISECONDS);
        }
        assertNotNull(log, "a stream that follows is served again");
        assertProblem(client.post("/query/stream/pod-logs", REQUEST).aggregate().join(), 429,
                      "all 1 streams that may run at once are in use");
        next.cancel();
        streams.get(1).cancel();
    }

    @Test
    void theLookupOfTheInstanceCountsTowardTheTimeLimit() throws Exception {
        final int port = startOap(30, 3);
        final ServiceInstance instance = instance("shop", "cart-0");
        when(METADATA.getInstance("i-1")).thenAnswer(ignored -> {
            TimeUnit.SECONDS.sleep(2);
            return instance;
        });
        final long startNanos = System.nanoTime();
        final StreamLines lines = lines(client("h1c", port).post("/query/stream/pod-logs", FOLLOW), Long.MAX_VALUE);
        LOG_REQUESTS.poll(10, TimeUnit.SECONDS).answer();

        assertTrue(lines.next().has("header"));
        JsonObject last = lines.next();
        while (last.has("progress")) {
            last = lines.next();
        }
        assertEquals("{\"rows\":0,\"completion\":\"TIME_LIMIT\"}", last.get("trailer").toString());
        final long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(millis >= 3000 && millis < 4500, "ended after " + millis);
    }

    @Test
    void closingDoesNotWaitForTheClientToSendTheRequest() throws Exception {
        final CountDownLatch sending = new CountDownLatch(1);
        final CountDownLatch send = new CountDownLatch(1);
        try (KubernetesClient client = kubernetesClient(() -> {
            sending.countDown();
            await(send);
            return "token";
        })) {
            final PodLogStream stream = follow(client);
            final CompletableFuture<Throwable> failure = CompletableFuture.supplyAsync(
                () -> assertThrows(IOException.class, stream::header));
            assertTrue(sending.await(10, TimeUnit.SECONDS));

            CompletableFuture.runAsync(stream::close).get(5, TimeUnit.SECONDS);
            send.countDown();

            assertEquals("the stream is closed", failure.get(10, TimeUnit.SECONDS).getMessage());
            final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
            log.answer();
            assertTrue(log.ended.await(10, TimeUnit.SECONDS), "the answer is closed");
        }
    }

    @Test
    void readingTheCredentialsCountsTowardTheTimeToAnswer() {
        try (KubernetesClient client = kubernetesClient(() -> {
            await(new CountDownLatch(1), 900);
            return "token";
        })) {
            final PodLogStream stream = follow(client);
            final long startNanos = System.nanoTime();
            assertThrows(QueryStreamTimeoutException.class, stream::header);
            final long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            stream.close();
            assertTrue(millis >= 900 && millis < 1700, "gave up after " + millis);
        }
    }

    @Test
    void anAnswerToNewCredentialsThatComesTooLateIsClosed() throws Exception {
        final CountDownLatch refused = new CountDownLatch(1);
        final CountDownLatch refreshed = new CountDownLatch(1);
        try (KubernetesClient client = kubernetesClient(() -> {
            if (refused.getCount() == 0) {
                await(refreshed);
            }
            return "token";
        })) {
            final PodLogStream stream = follow(client);
            final CompletableFuture<Throwable> failure = CompletableFuture.supplyAsync(
                () -> assertThrows(QueryStreamTimeoutException.class, stream::header));
            final LogRequest first = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
            refused.countDown();
            first.response.write(ResponseHeaders.of(HttpStatus.UNAUTHORIZED));
            first.response.close();
            failure.get(10, TimeUnit.SECONDS);
            stream.close();

            // The client itself waits for twice the timeout of the request.
            TimeUnit.MILLISECONDS.sleep(1500);
            refreshed.countDown();
            final LogRequest second = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
            assertNotNull(second, "the client sends the request again");
            second.answer();
            assertTrue(second.ended.await(10, TimeUnit.SECONDS), "the answer is closed");
        }
    }

    private static void await(final CountDownLatch latch) {
        await(latch, 10_000);
    }

    private static void await(final CountDownLatch latch, final long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static PodLogStream follow(final KubernetesClient client) {
        final OndemandLogQueryCondition condition = new OndemandLogQueryCondition();
        condition.setContainer("app");
        condition.setDuration(DURATION);
        return new PodLogStream(
            client, "shop", "cart-0", condition, content -> true, true,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(30), Duration.ofSeconds(1));
    }

    @ParameterizedTest
    @CsvSource({"h1c,true", "h2c,true", "h1c,false", "h2c,false"})
    void aClientThatLeavesEndsTheRequestToKubernetes(final String protocol, final boolean answered) throws Exception {
        final HttpResponse response = client(protocol).post("/query/stream/pod-logs", FOLLOW);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        if (answered) {
            log.answer();
            final StreamLines lines = lines(response, Long.MAX_VALUE);
            assertTrue(lines.next().has("header"));
            lines.cancel();
        } else {
            response.abort();
            // OAP can only give up the request once Kubernetes answers it.
            TimeUnit.MILLISECONDS.sleep(200);
            log.answer();
        }
        // Each test server and client reports a closed connection only after a second.
        assertTrue(log.ended.await(FOLLOW_SECONDS - 1, TimeUnit.SECONDS), "ended before its own time limit");
    }

    @ParameterizedTest
    @ValueSource(strings = {"h1c", "h2c"})
    void aClientThatDoesNotReadHoldsKubernetesBack(final String protocol) throws Exception {
        final HttpResponse response = client(protocol).post("/query/stream/pod-logs", FOLLOW);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        lines(response, 1);
        final byte[] part = (START + " " + "x".repeat(1000) + "\n").repeat(64).getBytes(StandardCharsets.UTF_8);
        final AtomicInteger parts = new AtomicInteger();
        final Thread container = new Thread(() -> {
            while (parts.get() < 4_000 && log.response.tryWrite(HttpData.wrap(part))) {
                log.response.whenConsumed().join();
                parts.incrementAndGet();
            }
        });
        container.setDaemon(true);
        container.start();

        // The buffers of the connections take what they hold, then nothing more is sent.
        int before;
        do {
            before = parts.get();
            TimeUnit.MILLISECONDS.sleep(300);
        }
        while (parts.get() != before);
        assertTrue(before > 0 && before < 1_000, "parts of 64 KiB sent: " + before);
        assertTrue(log.ended.await(10, TimeUnit.SECONDS));
    }

    @Test
    void cutsALineThatDoesNotEnd() throws Exception {
        final StreamLines lines = open("h1c", REQUEST);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        // Two bytes each, at an odd offset, so that a cut at the limit would split a character. A cut can also follow any
        // of the carriage returns, which are not the end of the line.
        final String content = "\u00fc".repeat(PodLogStream.MAX_LINE_BYTES * 3 / 8) + "\r".repeat(PodLogStream.MAX_LINE_BYTES)
            + "end";
        log.write(START + " x" + content + "\n" + START.plusSeconds(1) + " next\n");
        log.response.close();

        assertTrue(lines.next().has("header"));
        final StringBuilder joined = new StringBuilder();
        for (int i = 0; i < 2; i++) {
            final JsonObject row = lines.next().getAsJsonObject("log");
            assertEquals(START.toEpochMilli(), row.get("timestamp").getAsLong());
            joined.append(row.get("content").getAsString().substring("[app] ".length()));
        }
        assertEquals("x" + content, joined.toString());
        assertRow(lines.next(), 1, "[app] next");
        assertEquals(3, lines.next().getAsJsonObject("trailer").get("rows").getAsInt());
    }

    @Test
    void theEndOfALineIsNotContentWhenTheLineIsCutInsideIt() throws Exception {
        final StreamLines lines = open("h1c", REQUEST);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        final String start = START + " ";
        final String content = "x".repeat(PodLogStream.MAX_LINE_BYTES - start.length() - 1);
        log.write(start + content + "\r");
        assertTrue(lines.next().has("header"));
        assertRow(lines.next(), 0, "[app] " + content);

        log.write("\n" + START.plusSeconds(1) + " next\n");
        log.response.close();
        assertRow(lines.next(), 1, "[app] next");
        assertEquals(2, lines.next().getAsJsonObject("trailer").get("rows").getAsInt());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "404 | pods \"cart-0\" not found                            | 404",
        "400 | container \"app\" in pod \"cart-0\" is waiting to start | 404",
        "403 | pods \"cart-0\" is forbidden                         | 500",
        "503 | the kubelet is down                                | 500"
    })
    void aRefusalOfKubernetesIsNotTheLog(final int code, final String message, final int status) throws Exception {
        final JsonObject refusal = new JsonObject();
        refusal.addProperty("kind", "Status");
        refusal.addProperty("apiVersion", "v1");
        refusal.addProperty("message", message);
        refusal.addProperty("code", code);
        final HttpResponse response = client("h1c").post("/query/stream/pod-logs", FOLLOW);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.response.write(ResponseHeaders.of(HttpStatus.valueOf(code), "content-type", MediaType.JSON));
        log.write(refusal.toString().substring(0, 30));
        log.response.whenConsumed().join();
        TimeUnit.MILLISECONDS.sleep(100);
        log.write(refusal.toString().substring(30));
        log.response.close();

        assertProblem(response.aggregate().join(), status, "Kubernetes answered " + code + ": " + message);
        assertNull(LOG_REQUESTS.poll(300, TimeUnit.MILLISECONDS), "not retried");
    }

    @Test
    void kubernetesThatDoesNotAnswerIsATimeout() throws Exception {
        assertProblem(post(FOLLOW), 503, "Kubernetes did not answer within 1000 ms");
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        // Since JDK 26 the timeout of a request covers its body, so it can only be that of the stream.
        assertTrue(log.ended.await(Runtime.version().feature() < 26 ? FOLLOW_SECONDS - 2 : FOLLOW_SECONDS + 7,
                                   TimeUnit.SECONDS), "the request does not stay open");
    }

    @Test
    void aLogThatBreaksOffIsAnError() throws Exception {
        final StreamLines lines = open("h1c", REQUEST);
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        log.answer();
        log.write(START + " one\n");
        assertTrue(lines.next().has("header"));
        assertTrue(lines.next().has("log"));

        log.response.close(new IOException("broken"));

        final JsonObject error = lines.next().getAsJsonObject("error");
        assertEquals(500, error.get("status").getAsInt());
        assertTrue(error.get("detail").getAsString().startsWith("Kubernetes ended the log early"), error.toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "     | cart-0 | the service instance has no Pod, its properties need both namespace and pod",
        "shop |        | the service instance has no Pod, its properties need both namespace and pod",
        "..   | cart-0 | the Pod of the service instance has a name that is not valid",
        "shop | a/b    | the Pod of the service instance has a name that is not valid",
        "shop | a?b    | the Pod of the service instance has a name that is not valid"
    })
    void anInstanceWithoutAPodIsNotFound(final String namespace, final String pod, final String detail) throws Exception {
        final ServiceInstance instance = instance(namespace, pod);
        when(METADATA.getInstance("i-1")).thenReturn(instance);

        assertProblem(post(REQUEST), 404, detail);
        assertTrue(LOG_REQUESTS.isEmpty());
    }

    @Test
    void anInstanceThatDoesNotExistIsNotFound() {
        assertProblem(post(REQUEST.replace("i-1", "i-2")), 404, "the service instance does not exist");
    }

    @Test
    void theContainerCannotChangeTheRequest() throws Exception {
        final HttpResponse response = client("h1c").post(
            "/query/stream/pod-logs", REQUEST.replace("\"app\"", "\"a&previous=true#\""));
        final LogRequest log = LOG_REQUESTS.poll(10, TimeUnit.SECONDS);
        response.abort();
        assertTrue(log.path.contains("?container=a%26previous%3Dtrue%23&timestamps=true"), log.path);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "\"i-1\"             | null             | condition.serviceInstanceId is required",
        "\"app\"             | \" \"            | condition.container is required",
        "\"step\":\"MINUTE\" | \"step\":null    | condition.duration needs start, end and step",
        "2026-12-23 0815     | 2026-12-23 0700  | condition.duration ends before it starts",
        "\"container\"       | \"keywordsOfContent\":[\"(\"],\"container\"           | condition.keywordsOfContent has a regular expression that is not valid: Unclosed group",
        "\"container\"       | \"excludingKeywordsOfContent\":[null],\"container\"  | condition.excludingKeywordsOfContent has a null",
        "\"container\"       | \"pod\":\"x\",\"container\"                          | unknown field condition.pod"
    })
    void refusesABadCondition(final String valid, final String invalid, final String detail) {
        assertTrue(REQUEST.contains(valid));
        assertProblem(post(REQUEST.replace(valid, invalid)), 400, detail);
        verifyNoInteractions(METADATA);
    }

    @Test
    void refusesAConditionWithoutADuration() {
        assertProblem(post("{\"condition\":{\"serviceInstanceId\":\"i-1\",\"container\":\"app\","
                               + "\"keywordsOfContent\":null}}"), 400, "condition.duration is required");
    }

    private static void assertRow(final JsonObject line, final int second, final String content) {
        final JsonObject row = line.getAsJsonObject("log");
        assertNotNull(row, line.toString());
        assertEquals(content, row.get("content").getAsString());
        assertEquals(START.plusSeconds(second).toEpochMilli(), row.get("timestamp").getAsLong());
        assertEquals(new JsonArray(), row.get("tags"));
    }

    private static void assertProblem(final AggregatedHttpResponse response, final int status, final String detail) {
        assertEquals(status, response.status().code(), response.contentUtf8());
        assertEquals("application/problem+json", response.headers().get("content-type"));
        assertEquals(detail, JsonParser.parseString(response.contentUtf8()).getAsJsonObject().get("detail").getAsString());
        assertFalse(response.contentUtf8().contains("\"header\""));
    }

    private static ServiceInstance instance(final String namespace, final String pod) {
        final ServiceInstance instance = new ServiceInstance();
        final List<Attribute> attributes = new ArrayList<>(Arrays.asList(
            new Attribute("language", "java"), new Attribute("namespace", namespace), new Attribute("pod", pod)));
        attributes.removeIf(attribute -> attribute.getValue() == null);
        instance.getAttributes().addAll(attributes);
        return instance;
    }

    private static AggregatedHttpResponse post(final String body) {
        return client("h1c").post("/query/stream/pod-logs", body).aggregate().join();
    }

    private static WebClient client(final String protocol) {
        return client(protocol, PORT);
    }

    private static WebClient client(final String protocol, final int port) {
        return WebClient.builder(protocol + "://127.0.0.1:" + port)
                        .factory(CLIENTS)
                        .maxResponseLength(0)
                        .responseTimeout(Duration.ofSeconds(30))
                        .build();
    }

    private static StreamLines open(final String protocol, final String body) {
        return lines(client(protocol).post("/query/stream/pod-logs", body), Long.MAX_VALUE);
    }

    private static StreamLines lines(final HttpResponse response, final long demand) {
        final SplitHttpResponse split = response.split();
        final StreamLines lines = new StreamLines(demand);
        split.body().subscribe(lines);
        return lines;
    }

    /**
     * A request for a log, which the test answers.
     */
    private static final class LogRequest {
        private final String path;
        private final HttpResponseWriter response = HttpResponse.streaming();
        private final CountDownLatch ended = new CountDownLatch(1);

        private LogRequest(final String path) {
            this.path = path;
        }

        void answer() {
            response.write(ResponseHeaders.of(HttpStatus.OK, "content-type", MediaType.PLAIN_TEXT));
        }

        void write(final String text) {
            response.write(HttpData.ofUtf8(text));
        }
    }
}
