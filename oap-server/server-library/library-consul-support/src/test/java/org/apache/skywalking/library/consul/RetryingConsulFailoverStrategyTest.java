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

package org.apache.skywalking.library.consul;

import com.google.common.net.HostAndPort;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kiwiproject.consul.Consul;
import org.kiwiproject.consul.ConsulException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the real Consul client against two local servers, which close the connection without an answer while they are
 * down.
 */
public class RetryingConsulFailoverStrategyTest {
    private static final String LOOPBACK = "127.0.0.1";
    private static final long SHORT_TIMEOUT_MILLIS = 500;
    private static final long LONG_TIMEOUT_MILLIS = 60_000;

    private final List<HttpServer> servers = new ArrayList<>();
    private final List<HostAndPort> addresses = new ArrayList<>();
    private final Set<Integer> down = ConcurrentHashMap.newKeySet();
    private final AtomicInteger requests = new AtomicInteger();
    private Consul consul;

    @BeforeEach
    public void setUp() throws IOException {
        startServer(0);
        startServer(1);
    }

    @AfterEach
    public void tearDown() {
        if (consul != null) {
            consul.destroy();
        }
        servers.forEach(server -> server.stop(0));
    }

    @Test
    public void usesTheNextServerWhenOneFails() {
        connect(LONG_TIMEOUT_MILLIS);
        down.add(0);

        assertEquals("leader-1", leader());
    }

    @Test
    public void usesTheServersAgainAfterAllHaveFailed() throws InterruptedException {
        connect(SHORT_TIMEOUT_MILLIS);
        down.addAll(Set.of(0, 1));
        assertThrows(ConsulException.class, this::leader);
        down.remove(1);

        Thread.sleep(SHORT_TIMEOUT_MILLIS + 100);

        assertEquals("leader-1", leader());
    }

    @Test
    public void sendsNoRequestBeforeTheTimeoutWhenAllHaveFailed() {
        connect(LONG_TIMEOUT_MILLIS);
        down.addAll(Set.of(0, 1));
        assertThrows(ConsulException.class, this::leader);
        final int requestsBefore = requests.get();

        assertThrows(ConsulException.class, this::leader);

        assertEquals(requestsBefore, requests.get());
    }

    @Test
    public void acceptsConcurrentRequestsWhenTheTimeoutEnds() throws Exception {
        final int threads = 8;
        final List<HostAndPort> hosts = List.of(HostAndPort.fromParts("a", 1), HostAndPort.fromParts("b", 2));
        final Request request = new Request.Builder().url("http://a:1/").build();
        final List<RetryingConsulFailoverStrategy> strategies = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            final RetryingConsulFailoverStrategy strategy = new RetryingConsulFailoverStrategy(hosts, 1);
            strategy.markRequestFailed(request);
            strategy.markRequestFailed(new Request.Builder().url("http://b:2/").build());
            strategies.add(strategy);
        }
        Thread.sleep(2);

        final ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            for (final RetryingConsulFailoverStrategy strategy : strategies) {
                final CyclicBarrier start = new CyclicBarrier(threads);
                final List<Future<Boolean>> results = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    results.add(executor.submit(() -> {
                        start.await();
                        return strategy.isRequestViable(request);
                    }));
                }
                for (final Future<Boolean> result : results) {
                    assertTrue(result.get());
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private void connect(final long timeoutMillis) {
        consul = Consul.builder()
                       .withPing(false)
                       .withMultipleHostAndPort(addresses, timeoutMillis)
                       .withFailoverInterceptor(new RetryingConsulFailoverStrategy(addresses, timeoutMillis))
                       .build();
    }

    private String leader() {
        return consul.statusClient().getLeader();
    }

    private void startServer(final int index) throws IOException {
        final HttpServer server = HttpServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            if (!down.contains(index)) {
                final byte[] body = ("\"leader-" + index + "\"").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        servers.add(server);
        addresses.add(HostAndPort.fromParts(LOOPBACK, server.getAddress().getPort()));
    }
}
