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

package org.apache.skywalking.oap.server.ai.evaluation.service;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.ai.evaluation.context.AIEvaluationContext;
import org.apache.skywalking.oap.server.ai.evaluation.judge.JudgeModelProvider;
import org.apache.skywalking.oap.server.ai.evaluation.judge.JudgeModelRequest;
import org.apache.skywalking.oap.server.ai.evaluation.judge.JudgeModelResponse;
import org.apache.skywalking.oap.server.ai.evaluation.service.strategy.AIEvaluationStrategy;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueManager;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class AIEvaluationServiceTest {
    private final CounterMetrics dropped = mock(CounterMetrics.class);
    private final BlockingQueue<String> started = new LinkedBlockingQueue<>();
    private final CountDownLatch releaseOne = new CountDownLatch(1);
    private final CountDownLatch releaseFirst = new CountDownLatch(1);
    private final CountDownLatch releaseAll = new CountDownLatch(1);
    private AIEvaluationService service;

    @AfterEach
    void shutdown() {
        releaseOne.countDown();
        releaseFirst.countDown();
        releaseAll.countDown();
        BatchQueueManager.shutdown("AI_EVALUATION");
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 1, 8})
    void limitsQueuedEvaluationsAcrossPartitions(final int bufferSize) throws InterruptedException {
        start(bufferSize, 8);
        // Wait after each submission so even a one-slot buffer can occupy all eight consumers.
        for (int i = 0; i < 8; i++) {
            submitAndAwaitJudge("busy-" + i);
        }
        for (int i = 0; i < bufferSize; i++) {
            submit("queued-" + i);
        }
        submit("busy-0");
        submit("queued-0");
        verifyNoInteractions(dropped);

        submit("overflow");
        assertEquals(bufferSize, BatchQueueManager.get("AI_EVALUATION").stats().totalUsed());
        verify(dropped).inc();
    }

    @Test
    void releasesOneSlotAsEachEvaluationStartsAndAllowsRetryOfDroppedTasks() throws InterruptedException {
        start(2, 1);
        submitAndAwaitJudge("gate");
        submit("first");
        submit("second");
        submit("retry");
        verify(dropped).inc();

        releaseOne.countDown();
        assertEquals("first", started.poll(10, TimeUnit.SECONDS));
        // The second task is already in the drained batch but still occupies a slot.
        submit("second");
        submit("retry");
        verifyNoMoreInteractions(dropped);
        submit("other");
        verify(dropped, times(2)).inc();

        releaseFirst.countDown();
        assertEquals("second", started.poll(10, TimeUnit.SECONDS));
        submit("other");
        verifyNoMoreInteractions(dropped);
        releaseAll.countDown();
        assertEquals("retry", started.poll(10, TimeUnit.SECONDS));
        assertEquals("other", started.poll(10, TimeUnit.SECONDS));
    }

    @Test
    void returnsCapacityWhenTheSelectedPartitionIsFull() throws InterruptedException {
        start(2, 2);
        submitAndAwaitJudge("busy");
        submitAndAwaitJudge("gate");
        submit("queued-0");
        submit("queued-1");
        releaseOne.countDown();
        assertEquals("queued-1", started.poll(10, TimeUnit.SECONDS));

        // Round robin selects the full partition first, then the one just drained.
        submit("retry");
        verify(dropped).inc();
        submit("retry");
        assertEquals(2, BatchQueueManager.get("AI_EVALUATION").stats().totalUsed());
        verifyNoMoreInteractions(dropped);
    }

    private void start(final int bufferSize, final int threads) {
        service = new AIEvaluationService(id -> true, request -> {
            final String id = request.getUserPrompt();
            started.add(id);
            if ("gate".equals(id)) {
                releaseOne.await();
            } else if ("first".equals(id)) {
                releaseFirst.await();
            } else {
                releaseAll.await();
            }
            return JudgeModelResponse.builder().build();
        }, bufferSize, threads);
        service.setDroppedCounters(dropped, null);
        service.setStrategies(List.of(new AIEvaluationStrategy() {
            @Override
            public boolean support(final AIEvaluationContext context) {
                return true;
            }

            @Override
            public String taskId(final AIEvaluationContext context) {
                return context.getTraceId();
            }

            @Override
            public void evaluate(final AIEvaluationContext context, final JudgeModelProvider judge)
                throws IOException, InterruptedException {
                judge.judge(JudgeModelRequest.builder().userPrompt(context.getTraceId()).build());
            }
        }));
    }

    private void submitAndAwaitJudge(final String id) throws InterruptedException {
        submit(id);
        assertEquals(id, started.poll(10, TimeUnit.SECONDS));
    }

    private void submit(final String id) {
        service.sample(AIEvaluationContext.builder().traceId(id).build());
    }
}
