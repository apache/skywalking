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

package org.apache.skywalking.oap.server.receiver.zipkin.kafka;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.receiver.zipkin.ZipkinReceiverConfig;
import org.apache.skywalking.oap.server.receiver.zipkin.trace.SpanForward;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedConstruction;
import zipkin2.Span;
import zipkin2.codec.SpanBytesEncoder;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

class KafkaHandlerTest {
    private static final String TOPIC = "zipkin";
    private static final List<Span> SPANS = List.of(Span.newBuilder().traceId("1").id("2").build());

    @ParameterizedTest(name = "{0} consumers, {1} handler threads")
    @CsvSource({
        "1, 1",
        "3, 3",
        "3, 1"
    })
    void shouldForwardTheSpansOfEveryConsumer(final int consumers, final int handlerThreads) throws Exception {
        final ZipkinReceiverConfig config = new ZipkinReceiverConfig();
        config.setKafkaBootstrapServers("localhost:9092");
        config.setKafkaConsumers(consumers);
        config.setKafkaHandlerThreadPoolSize(handlerThreads);

        final ModuleServiceHolder telemetry = mock(ModuleServiceHolder.class);
        when(telemetry.getService(MetricsCreator.class)).thenReturn(mock(MetricsCreator.class));
        final ModuleProviderHolder telemetryHolder = mock(ModuleProviderHolder.class);
        when(telemetryHolder.provider()).thenReturn(telemetry);
        final ModuleManager manager = mock(ModuleManager.class);
        when(manager.find(TelemetryModule.NAME)).thenReturn(telemetryHolder);

        final CountDownLatch unhandledMessages = new CountDownLatch(consumers);
        final SpanForward forward = mock(SpanForward.class);
        doAnswer(invocation -> {
            unhandledMessages.countDown();
            return null;
        }).when(forward).send(eq(SPANS), any(), any());

        try (MockedConstruction<KafkaConsumer> ignored = mockConstruction(
            KafkaConsumer.class, (consumer, context) -> pollOneMessage(consumer))) {
            new KafkaHandler(config, forward, manager).start();

            assertTrue(
                unhandledMessages.await(10, TimeUnit.SECONDS),
                () -> unhandledMessages.getCount() + " of " + consumers + " messages were not handled"
            );
        }
    }

    /**
     * The first poll returns a message, and the second one never returns.
     */
    private static void pollOneMessage(final KafkaConsumer<byte[], byte[]> consumer) {
        final ConsumerRecord<byte[], byte[]> record = new ConsumerRecord<>(
            TOPIC, 0, 0, null, SpanBytesEncoder.JSON_V2.encodeList(SPANS));
        when(consumer.poll(any(Duration.class)))
            .thenReturn(new ConsumerRecords<>(Map.of(new TopicPartition(TOPIC, 0), List.of(record)), Map.of()))
            .thenAnswer(invocation -> {
                new CountDownLatch(1).await();
                return ConsumerRecords.empty();
            });
    }
}
