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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.skywalking.library.elasticsearch.response.bulk.BulkItemError;
import org.apache.skywalking.library.elasticsearch.response.bulk.BulkItemResult;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.METRIC_TABLE;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.OTHER_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.PLAIN_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.SYNTHETIC_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_PLAIN_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_SYNTHETIC_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.succeeded;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.writtenDoc;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class TimeSeriesIdVerifierTest {
    private static final String INDEX = "sw_verifier-20261218";
    private static final List<TimeSeriesIds.Layout> UNKNOWN =
        List.of(TimeSeriesIds.Layout.TSID_HASH, TimeSeriesIds.Layout.SYNTHETIC, TimeSeriesIds.Layout.PLAIN_TSID_HASH);
    private static final List<TimeSeriesIds.Layout> TSID_HASH = List.of(TimeSeriesIds.Layout.TSID_HASH);
    private static final List<TimeSeriesIds.Layout> SYNTHETIC = List.of(TimeSeriesIds.Layout.SYNTHETIC);
    private static final List<TimeSeriesIds.Layout> PLAIN_TSID_HASH = List.of(TimeSeriesIds.Layout.PLAIN_TSID_HASH);
    private static final List<TimeSeriesIds.Layout> SEARCH = List.of();

    private final TimeSeriesIdVerifier verifier = new TimeSeriesIdVerifier();
    private final CapturingAppender appender = new CapturingAppender();

    @BeforeEach
    void addAppender() {
        appender.start();
        logger().addAppender(appender);
    }

    @AfterEach
    void removeAppender() {
        logger().removeAppender(appender);
        appender.stop();
    }

    @Test
    void learnsTheLayoutOfTheIdOfABulkItem() {
        assertEquals(UNKNOWN, verifier.layouts(INDEX));
        verifier.verify(succeeded(INDEX, TSID_HASH_ID), writtenDoc());
        assertEquals(TSID_HASH, verifier.layouts(INDEX));

        final String synthetic = "sw_verifier_synthetic-20261218";
        verifier.verify(succeeded(synthetic, SYNTHETIC_ID), writtenDoc());
        assertEquals(SYNTHETIC, verifier.layouts(synthetic));

        final String plain = "sw_verifier_plain-20261218";
        verifier.verify(succeeded(plain, PLAIN_TSID_HASH_ID), writtenDoc());
        assertEquals(PLAIN_TSID_HASH, verifier.layouts(plain));
        assertEquals(0, logged(Level.ERROR));
    }

    @Test
    void learnsTheLayoutOfAThreeDimensionalId() {
        final Map<String, Object> doc = writtenDoc();
        doc.put(IndexController.LogicIndicesRegister.METRIC_TABLE_NAME, METRIC_TABLE);
        final String synthetic = "sw_verifier_table_synthetic-20261218";
        verifier.verify(succeeded(INDEX, TABLE_TSID_HASH_ID), doc);
        verifier.verify(succeeded(synthetic, TABLE_SYNTHETIC_ID), doc);
        final String plain = "sw_verifier_table_plain-20261218";
        verifier.verify(succeeded(plain, TABLE_PLAIN_TSID_HASH_ID), doc);

        assertEquals(TSID_HASH, verifier.layouts(INDEX));
        assertEquals(SYNTHETIC, verifier.layouts(synthetic));
        assertEquals(PLAIN_TSID_HASH, verifier.layouts(plain));
    }

    /**
     * An {@code _id} of no layout makes the index read by search, reported once.
     */
    @Test
    void idOfNoLayoutMakesTheIndexReadBySearch() {
        verifier.verify(succeeded(INDEX, OTHER_ID), writtenDoc());
        assertEquals(SEARCH, verifier.layouts(INDEX));
        verifier.verify(succeeded(INDEX, OTHER_ID), writtenDoc());
        verifier.learn(INDEX, TSID_HASH, TSID_HASH_ID);
        assertEquals(SEARCH, verifier.layouts(INDEX));
        assertEquals(1, logged(Level.ERROR));

        final String longId = "sw_verifier_long-20261218";
        verifier.verify(succeeded(longId, SYNTHETIC_ID.substring(1)), writtenDoc());
        assertEquals(SEARCH, verifier.layouts(longId));
        assertEquals(2, logged(Level.ERROR));
    }

    /**
     * The {@code _id} of an index of a known layout isn't computed: the document lacks the {@code @timestamp} to
     * compute it from.
     */
    @Test
    void knownIndexIsNotComparedAgain() {
        verifier.verify(succeeded(INDEX, TSID_HASH_ID), writtenDoc());
        final Map<String, Object> withoutTimestamp = writtenDoc();
        withoutTimestamp.remove(IndexController.TS_TIMESTAMP);
        verifier.verify(succeeded(INDEX, OTHER_ID), withoutTimestamp);

        assertEquals(TSID_HASH, verifier.layouts(INDEX));
        assertEquals(0, logged(Level.ERROR));
    }

    @Test
    void failedItemTeachesNothing() {
        final BulkItemResult rejected = succeeded(INDEX, TSID_HASH_ID);
        final BulkItemError error = new BulkItemError();
        error.setType("document_parsing_exception");
        rejected.setError(error);
        verifier.verify(rejected, writtenDoc());
        verifier.verify(succeeded(INDEX, null), writtenDoc());

        assertEquals(UNKNOWN, verifier.layouts(INDEX));
    }

    @Test
    void anotherLayoutMakesTheIndexReadBySearch() {
        verifier.learn(INDEX, TSID_HASH, TSID_HASH_ID);
        verifier.learn(INDEX, TSID_HASH, TSID_HASH_ID);
        assertEquals(TSID_HASH, verifier.layouts(INDEX));
        assertEquals(0, logged(Level.ERROR));

        verifier.learn(INDEX, SYNTHETIC, SYNTHETIC_ID);
        assertEquals(SEARCH, verifier.layouts(INDEX));
        assertEquals(1, logged(Level.ERROR));
    }

    @Test
    void forgottenIndexIsUnknown() {
        verifier.verify(succeeded(INDEX, OTHER_ID), writtenDoc());
        verifier.forget(INDEX);
        assertEquals(UNKNOWN, verifier.layouts(INDEX));

        verifier.verify(succeeded(INDEX, SYNTHETIC_ID), writtenDoc());
        assertEquals(SYNTHETIC, verifier.layouts(INDEX));
    }

    @Test
    void concurrentFirstItemsLearnOneLayout() throws Exception {
        runConcurrently(16, n -> verifier.verify(succeeded(INDEX, TSID_HASH_ID), writtenDoc()));
        assertEquals(TSID_HASH, verifier.layouts(INDEX));
        assertEquals(0, logged(Level.ERROR));

        final String conflicting = "sw_verifier_conflicting-20261218";
        runConcurrently(16, n -> {
            if (n % 2 == 0) {
                verifier.learn(conflicting, TSID_HASH, TSID_HASH_ID);
            } else {
                verifier.learn(conflicting, SYNTHETIC, SYNTHETIC_ID);
            }
        });
        assertEquals(SEARCH, verifier.layouts(conflicting));
        assertEquals(1, logged(Level.ERROR));
    }

    @Test
    void eachClientHasAVerifierOfItsOwn() {
        final ElasticSearchClient client = mock(ElasticSearchClient.class);
        assertSame(TimeSeriesIdVerifier.of(client), TimeSeriesIdVerifier.of(client));
        assertNotSame(TimeSeriesIdVerifier.of(client), TimeSeriesIdVerifier.of(mock(ElasticSearchClient.class)));
    }

    private long logged(final Level level) {
        synchronized (appender.events) {
            return appender.events.stream().filter(event -> event.getLevel() == level).count();
        }
    }

    private static Logger logger() {
        return (Logger) LogManager.getLogger(TimeSeriesIdVerifier.class);
    }

    private static void runConcurrently(final int threads, final IntConsumer task) throws Exception {
        final ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            final CountDownLatch start = new CountDownLatch(1);
            final Future<?>[] futures = new Future<?>[threads];
            for (int i = 0; i < threads; i++) {
                final int n = i;
                futures[i] = executor.submit(() -> {
                    start.await();
                    task.accept(n);
                    return null;
                });
            }
            start.countDown();
            for (final Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }

    private static final class CapturingAppender extends AbstractAppender {
        private final List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());

        private CapturingAppender() {
            super("time-series-id-verifier-capture", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(final LogEvent event) {
            events.add(event.toImmutable());
        }
    }
}
