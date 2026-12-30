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

package org.apache.skywalking.oap.server.analyzer.agent.kafka;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.DescribeTopicsResult;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.utils.Bytes;
import org.apache.skywalking.oap.server.analyzer.agent.kafka.module.KafkaFetcherConfig;
import org.apache.skywalking.oap.server.analyzer.agent.kafka.provider.handler.KafkaHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

public class KafkaFetcherHandlerRegisterTest {
    private static final String TOPIC = "skywalking-segments";

    @ParameterizedTest(name = "{0} consumers, {1} handler threads")
    @CsvSource({
        "1, 1",
        "3, 3",
        "3, 1"
    })
    public void shouldHandleTheRecordsOfEveryConsumer(final int consumers, final int handlerThreads) throws Exception {
        final KafkaFetcherConfig config = new KafkaFetcherConfig();
        config.setBootstrapServers("localhost:9092");
        config.setConsumers(consumers);
        config.setKafkaHandlerThreadPoolSize(handlerThreads);

        final DescribeTopicsResult noMissingTopics = mock(DescribeTopicsResult.class);
        when(noMissingTopics.topicNameValues()).thenReturn(Map.of());
        final AdminClient adminClient = mock(AdminClient.class);
        when(adminClient.describeTopics(anyCollection())).thenReturn(noMissingTopics);

        final CountDownLatch unhandledRecords = new CountDownLatch(consumers);
        try (MockedConstruction<KafkaConsumer> ignored = mockConstruction(
                KafkaConsumer.class, (consumer, context) -> pollOneRecord(consumer));
             MockedStatic<AdminClient> admin = mockStatic(AdminClient.class)) {
            admin.when(() -> AdminClient.create(any(Properties.class))).thenReturn(adminClient);

            final KafkaFetcherHandlerRegister register = new KafkaFetcherHandlerRegister(config);
            register.register(new KafkaHandler() {
                @Override
                public String getTopic() {
                    return TOPIC;
                }

                @Override
                public void handle(final ConsumerRecord<String, Bytes> record) {
                    unhandledRecords.countDown();
                }
            });
            register.start();

            assertTrue(
                unhandledRecords.await(10, TimeUnit.SECONDS),
                () -> unhandledRecords.getCount() + " of " + consumers + " records were not handled"
            );
        }
    }

    /**
     * The first poll returns a record, and the second one never returns.
     */
    private static void pollOneRecord(final KafkaConsumer<String, Bytes> consumer) {
        final ConsumerRecord<String, Bytes> record = new ConsumerRecord<>(TOPIC, 0, 0, "key", new Bytes(new byte[0]));
        when(consumer.poll(any(Duration.class)))
            .thenReturn(new ConsumerRecords<>(Map.of(new TopicPartition(TOPIC, 0), List.of(record)), Map.of()))
            .thenAnswer(invocation -> {
                new CountDownLatch(1).await();
                return ConsumerRecords.empty();
            });
    }
}
