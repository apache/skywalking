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

import com.google.protobuf.Empty;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineMetricPrediction;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineMetricsNames;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselinePredicatedValue;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineRequest;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineResponse;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineServiceGrpc;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineServiceMetric;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineSingleValue;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineValue;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class BaselineQueryServiceImplTest {
    private static final String METRIC = "service_cpm";
    private static final String HOUR = "2026010110";

    private BaselineServer baselineServer;
    private Server server;
    private ManagedChannel channel;
    private BaselineQueryServiceImpl service;

    @BeforeEach
    public void before() throws IOException {
        final String name = UUID.randomUUID().toString();
        baselineServer = new BaselineServer();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(baselineServer).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();

        service = new BaselineQueryServiceImpl("", 0);
        ReflectUtil.setInternalState(service, "stub", AlarmBaselineServiceGrpc.newBlockingStub(channel));
    }

    @AfterEach
    public void after() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @Test
    public void limitsTheTimeOfEveryRequest() {
        assertEquals(7, query().get(METRIC).getSingleValue().getValue());

        assertEquals(2, baselineServer.deadlines.size());
        for (final Deadline deadline : baselineServer.deadlines) {
            assertNotNull(deadline);
            assertTrue(deadline.timeRemaining(TimeUnit.SECONDS) <= 30);
        }
    }

    @Test
    public void pausesAfterAFailedQueryOfTheMetricNames() {
        baselineServer.failingNames = true;

        assertEquals(Map.of(), query());
        assertEquals(Map.of(), query());
        assertEquals(1, baselineServer.deadlines.size());
    }

    @Test
    public void pausesAfterAFailedQueryOfThePredictions() {
        baselineServer.failingPredictions = true;

        assertEquals(Map.of(), query());
        assertEquals(Map.of(), query());
        assertEquals(2, baselineServer.deadlines.size());
    }

    @Test
    public void asksAgainAfterThePause() {
        baselineServer.failingNames = true;
        assertEquals(Map.of(), query());
        final long nextRequestTime = ReflectUtil.getInternalState(service, "nextRequestTime");
        assertTrue(nextRequestTime <= System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1));

        baselineServer.failingNames = false;
        ReflectUtil.setInternalState(service, "nextRequestTime", System.currentTimeMillis());
        assertEquals(7, query().get(METRIC).getSingleValue().getValue());
    }

    private Map<String, PredictServiceMetrics.PredictMetricsValue> query() {
        return service.queryPredictMetricsFromCache("order", HOUR);
    }

    private static class BaselineServer extends AlarmBaselineServiceGrpc.AlarmBaselineServiceImplBase {
        /**
         * The deadline of every request received.
         */
        private final List<Deadline> deadlines = new ArrayList<>();
        private boolean failingNames;
        private boolean failingPredictions;

        @Override
        public void querySupportedMetricsNames(final Empty request,
                                               final StreamObserver<AlarmBaselineMetricsNames> observer) {
            answer(observer, failingNames, AlarmBaselineMetricsNames.newBuilder().addMetricNames(METRIC).build());
        }

        @Override
        public void queryPredictedMetrics(final AlarmBaselineRequest request,
                                          final StreamObserver<AlarmBaselineResponse> observer) {
            final AlarmBaselineValue value = AlarmBaselineValue.newBuilder().setValue(7).build();
            final AlarmBaselineMetricPrediction prediction =
                AlarmBaselineMetricPrediction
                    .newBuilder()
                    .setName(METRIC)
                    .addValues(AlarmBaselinePredicatedValue
                                   .newBuilder()
                                   .setTimeBucket(Long.parseLong(HOUR))
                                   .setSingleValue(AlarmBaselineSingleValue.newBuilder().setValue(value)))
                    .build();
            answer(observer, failingPredictions, AlarmBaselineResponse
                .newBuilder()
                .addServiceMetrics(AlarmBaselineServiceMetric
                                       .newBuilder()
                                       .setServiceName(request.getServiceMetricNames(0).getServiceName())
                                       .addPredictions(prediction))
                .build());
        }

        private <T> void answer(final StreamObserver<T> observer, final boolean failing, final T response) {
            deadlines.add(Context.current().getDeadline());
            if (failing) {
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            observer.onNext(response);
            observer.onCompleted();
        }
    }
}
