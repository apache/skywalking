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

package org.apache.skywalking.library.banyandb.v1.client;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.banyandb.common.v1.BanyandbCommon;
import org.apache.skywalking.banyandb.common.v1.ServiceGrpc;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase;
import org.apache.skywalking.banyandb.database.v1.GroupRegistryServiceGrpc;
import org.apache.skywalking.banyandb.property.v1.BanyandbProperty;
import org.apache.skywalking.banyandb.property.v1.PropertyServiceGrpc;
import org.apache.skywalking.banyandb.schema.v1.BanyandbSchema;
import org.apache.skywalking.banyandb.schema.v1.SchemaBarrierServiceGrpc;
import org.apache.skywalking.banyandb.stream.v1.BanyandbStream;
import org.apache.skywalking.banyandb.stream.v1.StreamServiceGrpc;
import org.apache.skywalking.library.banyandb.v1.client.grpc.exception.BanyanDBException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@Timeout(60)
public class BanyanDBClientDeadlineTest {
    private static final BanyandbSchema.SchemaKey KEY = BanyandbSchema.SchemaKey.getDefaultInstance();

    private final BlockingQueue<Optional<Deadline>> received = new LinkedBlockingQueue<>();
    private volatile boolean answering = true;
    private Server server;
    private BanyanDBClient client;

    @BeforeEach
    public void connect() throws Exception {
        server = NettyServerBuilder.forPort(0)
                                   .addService(new Version())
                                   .addService(new Groups())
                                   .addService(new Properties())
                                   .addService(new Barrier())
                                   .addService(new Streams())
                                   .build()
                                   .start();
        client = new BanyanDBClient("127.0.0.1:" + server.getPort());
        client.connect();
    }

    @AfterEach
    public void close() throws Exception {
        client.close();
        server.shutdownNow();
    }

    @Test
    public void shouldLimitCallsToTheDeadlineOfTheOptions() throws Exception {
        client.getAPIVersion();
        assertRemaining(20, 30);

        client.deleteGroup("sw");
        assertRemaining(20, 30);

        new PropertyStore(client.getChannel()).query(BanyandbProperty.QueryRequest.getDefaultInstance());
        assertRemaining(20, 30);

        client.getOptions().setDeadline(100);
        client.getAPIVersion();
        assertRemaining(90, 100);
    }

    @Test
    public void shouldLetTheServerWaitForTheWholeTimeoutOfTheFence() throws Exception {
        final SchemaWatcher watcher = client.getSchemaWatcher();

        watcher.awaitRevisionApplied(1, Duration.ofMinutes(3));
        assertRemaining(180, 190);

        watcher.awaitSchemaApplied(List.of(KEY), List.of(1L), Duration.ofMinutes(3));
        assertRemaining(180, 190);

        watcher.awaitSchemaDeleted(KEY, Duration.ofMinutes(3));
        assertRemaining(180, 190);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void shouldNotLimitAStream() throws Exception {
        client.getStreamServiceStub().write(mock(StreamObserver.class)).onCompleted();

        final Optional<Deadline> deadline = received.poll(20, TimeUnit.SECONDS);
        assertNotNull(deadline, "the server received no call");
        assertFalse(deadline.isPresent());
    }

    @Test
    public void shouldEndAnUnansweredCall() throws Exception {
        client.getOptions().setDeadline(1);
        answering = false;

        final BanyanDBException e = assertThrows(BanyanDBException.class, () -> client.getAPIVersion());
        assertEquals(Status.Code.DEADLINE_EXCEEDED, e.getStatus());

        client.getOptions().setDeadline(30);
        answering = true;
        assertNotNull(client.getAPIVersion());
    }

    private void assertRemaining(final long fromSeconds, final long toSeconds) throws InterruptedException {
        final Optional<Deadline> deadline = received.poll(20, TimeUnit.SECONDS);
        assertNotNull(deadline, "the server received no call");
        assertTrue(deadline.isPresent(), "the call has no deadline");
        final long remaining = deadline.get().timeRemaining(TimeUnit.MILLISECONDS);
        assertTrue(
            remaining > TimeUnit.SECONDS.toMillis(fromSeconds) && remaining <= TimeUnit.SECONDS.toMillis(toSeconds),
            "remaining milliseconds: " + remaining
        );
    }

    private void note() {
        received.add(Optional.ofNullable(Context.current().getDeadline()));
    }

    private <T> void answer(final StreamObserver<T> observer, final T response) {
        note();
        if (answering) {
            observer.onNext(response);
            observer.onCompleted();
        }
    }

    private class Version extends ServiceGrpc.ServiceImplBase {
        @Override
        public void getAPIVersion(final BanyandbCommon.GetAPIVersionRequest request,
                                  final StreamObserver<BanyandbCommon.GetAPIVersionResponse> observer) {
            answer(observer, BanyandbCommon.GetAPIVersionResponse.getDefaultInstance());
        }
    }

    private class Groups extends GroupRegistryServiceGrpc.GroupRegistryServiceImplBase {
        @Override
        public void delete(final BanyandbDatabase.GroupRegistryServiceDeleteRequest request,
                           final StreamObserver<BanyandbDatabase.GroupRegistryServiceDeleteResponse> observer) {
            answer(observer, BanyandbDatabase.GroupRegistryServiceDeleteResponse.getDefaultInstance());
        }
    }

    private class Properties extends PropertyServiceGrpc.PropertyServiceImplBase {
        @Override
        public void query(final BanyandbProperty.QueryRequest request,
                          final StreamObserver<BanyandbProperty.QueryResponse> observer) {
            answer(observer, BanyandbProperty.QueryResponse.getDefaultInstance());
        }
    }

    private class Barrier extends SchemaBarrierServiceGrpc.SchemaBarrierServiceImplBase {
        @Override
        public void awaitRevisionApplied(final BanyandbSchema.AwaitRevisionAppliedRequest request,
                                         final StreamObserver<BanyandbSchema.AwaitRevisionAppliedResponse> observer) {
            answer(observer, BanyandbSchema.AwaitRevisionAppliedResponse.getDefaultInstance());
        }

        @Override
        public void awaitSchemaApplied(final BanyandbSchema.AwaitSchemaAppliedRequest request,
                                       final StreamObserver<BanyandbSchema.AwaitSchemaAppliedResponse> observer) {
            answer(observer, BanyandbSchema.AwaitSchemaAppliedResponse.getDefaultInstance());
        }

        @Override
        public void awaitSchemaDeleted(final BanyandbSchema.AwaitSchemaDeletedRequest request,
                                       final StreamObserver<BanyandbSchema.AwaitSchemaDeletedResponse> observer) {
            answer(observer, BanyandbSchema.AwaitSchemaDeletedResponse.getDefaultInstance());
        }
    }

    private class Streams extends StreamServiceGrpc.StreamServiceImplBase {
        @Override
        @SuppressWarnings("unchecked")
        public StreamObserver<BanyandbStream.WriteRequest> write(
            final StreamObserver<BanyandbStream.WriteResponse> observer) {
            note();
            observer.onCompleted();
            return mock(StreamObserver.class);
        }
    }
}
