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

import com.google.common.base.Ticker;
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
import java.util.concurrent.atomic.AtomicLong;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineMetricPrediction;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineMetricsNames;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselinePredicatedValue;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineRequest;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineResponse;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineServiceGrpc;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineServiceMetric;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineSingleValue;
import org.apache.skywalking.apm.baseline.v3.AlarmBaselineValue;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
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

    private final AtomicLong nanos = new AtomicLong();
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

        service = new BaselineQueryServiceImpl("", 0, new Ticker() {
            @Override
            public long read() {
                return nanos.get();
            }
        });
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

    @Test
    public void asksAgainAfterAnHour() {
        assertEquals(7, query().get(METRIC).getSingleValue().getValue());
        baselineServer.value = 8;

        pass(59);
        assertEquals(7, query().get(METRIC).getSingleValue().getValue());
        assertEquals(2, baselineServer.deadlines.size());

        pass(1);
        assertEquals(8, query().get(METRIC).getSingleValue().getValue());
        assertEquals(4, baselineServer.deadlines.size());
    }

    /**
     * A request loads the predictions of the next 24 hours, so the rules don't need the server for that long.
     */
    @Test
    public void usesTheLoadedPredictionsForADayWhileTheServerIsDown() {
        final long now = System.currentTimeMillis();
        baselineServer.hours.clear();
        for (int hour = 0; hour <= 24; hour++) {
            baselineServer.hours.add(hourBucket(now, hour));
        }
        assertEquals(7, query(hourBucket(now, 0)).get(METRIC).getSingleValue().getValue());
        baselineServer.failingNames = true;

        for (int hour = 1; hour <= 24; hour++) {
            pass(60);
            assertEquals(7, query(hourBucket(now, hour)).get(METRIC).getSingleValue().getValue());
        }
        pass(59);
        assertEquals(7, query(hourBucket(now, 24)).get(METRIC).getSingleValue().getValue());
        pass(1);
        assertEquals(Map.of(), query(hourBucket(now, 24)));
    }

    /**
     * Every request that isn't answered holds the alarm check for up to 30 seconds.
     */
    @Test
    public void asksOnlyOnceAnHourWhileItHasLoadedPredictions() {
        query();
        baselineServer.failingNames = true;
        pass(60);

        for (int minute = 0; minute < 59; minute++) {
            assertEquals(7, query().get(METRIC).getSingleValue().getValue());
            ReflectUtil.setInternalState(service, "nextRequestTime", 0L);
            pass(1);
        }
        assertEquals(3, baselineServer.deadlines.size());
    }

    /**
     * SkyPredictor answers without the service when it has no result for one of the metrics.
     */
    @Test
    public void keepsTheLoadedPredictionsWhenTheAnswerHasNone() {
        query();
        baselineServer.hours.clear();

        pass(60);

        assertEquals(7, query().get(METRIC).getSingleValue().getValue());
        assertEquals(4, baselineServer.deadlines.size());
    }

    private void pass(final int minutes) {
        nanos.addAndGet(TimeUnit.MINUTES.toNanos(minutes));
    }

    private static String hourBucket(final long time, final int hoursLater) {
        return String.valueOf(
            TimeBucket.getTimeBucket(time + TimeUnit.HOURS.toMillis(hoursLater), DownSampling.Hour));
    }

    private Map<String, PredictServiceMetrics.PredictMetricsValue> query() {
        return query(HOUR);
    }

    private Map<String, PredictServiceMetrics.PredictMetricsValue> query(final String hour) {
        return service.queryPredictMetricsFromCache("order", hour);
    }

    private static class BaselineServer extends AlarmBaselineServiceGrpc.AlarmBaselineServiceImplBase {
        /**
         * The deadline of every request received.
         */
        private final List<Deadline> deadlines = new ArrayList<>();
        /**
         * The hours with a prediction. Without any, the answer doesn't have the service.
         */
        private final List<String> hours = new ArrayList<>(List.of(HOUR));
        private long value = 7;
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
            final AlarmBaselineValue value = AlarmBaselineValue.newBuilder().setValue(this.value).build();
            final AlarmBaselineMetricPrediction.Builder prediction =
                AlarmBaselineMetricPrediction.newBuilder().setName(METRIC);
            for (final String hour : hours) {
                prediction.addValues(AlarmBaselinePredicatedValue
                                         .newBuilder()
                                         .setTimeBucket(Long.parseLong(hour))
                                         .setSingleValue(AlarmBaselineSingleValue.newBuilder().setValue(value)));
            }
            final AlarmBaselineResponse.Builder response = AlarmBaselineResponse.newBuilder();
            if (!hours.isEmpty()) {
                response.addServiceMetrics(AlarmBaselineServiceMetric
                                               .newBuilder()
                                               .setServiceName(request.getServiceMetricNames(0).getServiceName())
                                               .addPredictions(prediction));
            }
            answer(observer, failingPredictions, response.build());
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
