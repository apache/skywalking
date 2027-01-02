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
 */

package org.apache.skywalking.oap.server.configuration.etcd;

import com.google.protobuf.ByteString;
import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.api.AuthGrpc;
import io.etcd.jetcd.api.AuthenticateRequest;
import io.etcd.jetcd.api.AuthenticateResponse;
import io.etcd.jetcd.api.KVGrpc;
import io.etcd.jetcd.api.KeyValue;
import io.etcd.jetcd.api.RangeRequest;
import io.etcd.jetcd.api.RangeResponse;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.GetOption;
import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.skywalking.oap.server.configuration.api.ConfigTable;
import org.apache.skywalking.oap.server.configuration.api.GroupConfigTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(60)
public class EtcdConfigUnansweredCallTest {

    @Test
    public void shouldTimeOutReadConfigAndRecoverOnNextCall() {
        final KV client = mock(KV.class);
        final GetResponse okResponse = new GetResponse(
            RangeResponse.newBuilder()
                         .setCount(1)
                         .addKvs(KeyValue.newBuilder()
                                         .setKey(ByteString.copyFrom("k1", StandardCharsets.UTF_8))
                                         .setValue(ByteString.copyFrom("v1", StandardCharsets.UTF_8))
                                         .build())
                         .build(),
            ByteSequence.EMPTY
        );
        when(client.get(any(ByteSequence.class)))
            .thenReturn(new CompletableFuture<>())
            .thenReturn(CompletableFuture.completedFuture(okResponse));

        final EtcdConfigWatcherRegister register = new EtcdConfigWatcherRegister(1, client);
        register.setTimeoutMillis(200L);

        final EtcdConfigException ex = assertThrows(
            EtcdConfigException.class,
            () -> register.readConfig(Set.of("k1"))
        );
        assertInstanceOf(TimeoutException.class, ex.getCause());

        final Optional<ConfigTable> result = register.readConfig(Set.of("k1"));
        assertTrue(result.isPresent());
        assertEquals(1, result.get().getItems().size());
        assertEquals("k1", result.get().getItems().get(0).getName());
        assertEquals("v1", result.get().getItems().get(0).getValue());
    }

    @Test
    public void shouldTimeOutReadGroupConfigAndRecoverOnNextCall() {
        final KV client = mock(KV.class);
        final GetResponse okResponse = new GetResponse(
            RangeResponse.newBuilder()
                         .setCount(1)
                         .addKvs(KeyValue.newBuilder()
                                         .setKey(ByteString.copyFrom("group/item1", StandardCharsets.UTF_8))
                                         .setValue(ByteString.copyFrom("v1", StandardCharsets.UTF_8))
                                         .build())
                         .build(),
            ByteSequence.EMPTY
        );
        when(client.get(any(ByteSequence.class), any(GetOption.class)))
            .thenReturn(new CompletableFuture<>())
            .thenReturn(CompletableFuture.completedFuture(okResponse));

        final EtcdConfigWatcherRegister register = new EtcdConfigWatcherRegister(1, client);
        register.setTimeoutMillis(200L);

        final EtcdConfigException ex = assertThrows(
            EtcdConfigException.class,
            () -> register.readGroupConfig(Set.of("group"))
        );
        assertInstanceOf(TimeoutException.class, ex.getCause());

        final Optional<GroupConfigTable> result = register.readGroupConfig(Set.of("group"));
        assertTrue(result.isPresent());
        assertEquals(1, result.get().getGroupItems().size());
        assertEquals(1, result.get().getGroupItems().get(0).getItems().size());
        assertEquals("v1", result.get().getGroupItems().get(0).getItems().get("item1").getValue());
    }

    @Test
    public void shouldEndUnansweredLoginAndReadOfRealClient() throws Exception {
        final AtomicInteger logins = new AtomicInteger();
        final AtomicInteger reads = new AtomicInteger();
        final CountDownLatch firstReadEnded = new CountDownLatch(1);
        final Server etcd = NettyServerBuilder
            .forPort(0)
            .addService(new AuthGrpc.AuthImplBase() {
                @Override
                public void authenticate(final AuthenticateRequest request,
                                         final StreamObserver<AuthenticateResponse> observer) {
                    if (logins.incrementAndGet() > 1) {
                        observer.onNext(AuthenticateResponse.newBuilder().setToken("token").build());
                        observer.onCompleted();
                    }
                }
            })
            .addService(new KVGrpc.KVImplBase() {
                @Override
                public void range(final RangeRequest request, final StreamObserver<RangeResponse> observer) {
                    if (reads.incrementAndGet() == 1) {
                        ((ServerCallStreamObserver<RangeResponse>) observer).setOnCancelHandler(
                            firstReadEnded::countDown);
                        return;
                    }
                    observer.onNext(
                        RangeResponse.newBuilder()
                                     .setCount(1)
                                     .addKvs(KeyValue.newBuilder()
                                                     .setKey(request.getKey())
                                                     .setValue(ByteString.copyFromUtf8("v1")))
                                     .build());
                    observer.onCompleted();
                }
            })
            .build()
            .start();
        try {
            final EtcdServerSettings settings = new EtcdServerSettings();
            settings.setEndpoints("http://127.0.0.1:" + etcd.getPort());
            settings.setNamespace("/skywalking/");
            settings.setAuthentication(true);
            settings.setUser("user");
            settings.setPassword("password");
            final EtcdConfigWatcherRegister register = new EtcdConfigWatcherRegister(settings);
            register.setTimeoutMillis(2000L);

            assertThrows(EtcdConfigException.class, () -> register.readConfig(Set.of("k1")));
            assertEquals(1, logins.get());
            assertEquals(0, reads.get());

            assertThrows(EtcdConfigException.class, () -> register.readConfig(Set.of("k1")));
            assertEquals(2, logins.get());
            assertTrue(firstReadEnded.await(10, TimeUnit.SECONDS));

            final Optional<ConfigTable> result = register.readConfig(Set.of("k1"));
            assertTrue(result.isPresent());
            assertEquals("v1", result.get().getItems().get(0).getValue());
        } finally {
            etcd.shutdownNow();
        }
    }
}
