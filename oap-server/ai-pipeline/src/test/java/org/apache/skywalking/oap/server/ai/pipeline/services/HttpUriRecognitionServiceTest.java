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

package org.apache.skywalking.oap.server.ai.pipeline.services;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.ai.pipeline.grpc.HttpUriRecognitionResponse;
import org.apache.skywalking.oap.server.ai.pipeline.grpc.HttpUriRecognitionServiceGrpc;
import org.apache.skywalking.oap.server.ai.pipeline.grpc.HttpUriRecognitionSyncRequest;
import org.apache.skywalking.oap.server.ai.pipeline.grpc.Pattern;
import org.apache.skywalking.oap.server.core.config.group.ai.HttpUriPattern;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public class HttpUriRecognitionServiceTest {
    private RecognitionServer recognitionServer;
    private Server server;
    private ManagedChannel channel;
    private HttpUriRecognitionService service;

    @BeforeEach
    public void before() throws IOException {
        final String name = UUID.randomUUID().toString();
        recognitionServer = new RecognitionServer();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(recognitionServer).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();

        service = new HttpUriRecognitionService("", 0);
        ReflectUtil.setInternalState(service, "stub", HttpUriRecognitionServiceGrpc.newBlockingStub(channel));
    }

    @AfterEach
    public void after() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @Test
    public void fetchesThePatternsOfServicesWithTheSameVersion() {
        recognitionServer.train("order", "/order/{var}");
        recognitionServer.train("product", "/product/{var}");

        assertEquals(List.of("/order/{var}"), fetch("order"));
        assertEquals(List.of("/product/{var}"), fetch("product"));
    }

    @Test
    public void fetchesThePatternsOfAServiceAgainOnlyWhenTheyChange() {
        recognitionServer.train("order", "/order/{var}");

        assertEquals(List.of("/order/{var}"), fetch("order"));
        fetch("untrained");
        assertNull(fetch("order"));

        recognitionServer.train("order", "/order/{var}", "/order/{var}/items");
        assertEquals(List.of("/order/{var}", "/order/{var}/items"), fetch("order"));
        assertNull(fetch("order"));
    }

    @Test
    public void fetchesThePatternsAfterAFailure() {
        recognitionServer.train("order", "/order/{var}");

        recognitionServer.failing = true;
        assertNull(fetch("order"));

        recognitionServer.failing = false;
        assertEquals(List.of("/order/{var}"), fetch("order"));
    }

    private List<String> fetch(final String serviceName) {
        final List<HttpUriPattern> patterns = service.fetchAllPatterns(serviceName);
        return patterns == null ? null : patterns.stream().map(HttpUriPattern::getPattern).collect(Collectors.toList());
    }

    /**
     * Counts the versions per service and calls a service without patterns {@code NULL}, as the R3 server does.
     */
    private static class RecognitionServer extends HttpUriRecognitionServiceGrpc.HttpUriRecognitionServiceImplBase {
        private final Map<String, List<String>> patterns = new HashMap<>();
        private final Map<String, Integer> versions = new HashMap<>();
        private boolean failing;

        private void train(final String serviceName, final String... newPatterns) {
            patterns.put(serviceName, List.of(newPatterns));
            versions.merge(serviceName, 1, Integer::sum);
        }

        @Override
        public void fetchAllPatterns(final HttpUriRecognitionSyncRequest request,
                                     final StreamObserver<HttpUriRecognitionResponse> observer) {
            if (failing) {
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            final Integer number = versions.get(request.getService());
            final String version = number == null ? "NULL" : number.toString();
            final HttpUriRecognitionResponse.Builder response =
                HttpUriRecognitionResponse.newBuilder().setVersion(version);
            if (!version.equals(request.getVersion())) {
                patterns.getOrDefault(request.getService(), List.of()).forEach(
                    pattern -> response.addPatterns(Pattern.newBuilder().setPattern(pattern)));
            }
            observer.onNext(response.build());
            observer.onCompleted();
        }
    }
}
