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

package org.apache.skywalking.oap.server.library.client.grpc;

import io.grpc.Context;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.skywalking.oap.server.library.util.HealthChecker;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

public class GRPCClientTest {
    @Test
    public void shouldLimitTheTimeOfAHealthCheck() throws Exception {
        final AtomicReference<Context> call = new AtomicReference<>();
        final Server server = NettyServerBuilder
            .forPort(0)
            .addService(new HealthGrpc.HealthImplBase() {
                @Override
                public void check(final HealthCheckRequest request,
                                  final StreamObserver<HealthCheckResponse> observer) {
                    call.set(Context.current());
                    observer.onNext(HealthCheckResponse.newBuilder()
                                                       .setStatus(HealthCheckResponse.ServingStatus.SERVING)
                                                       .build());
                    observer.onCompleted();
                }
            })
            .build()
            .start();
        final GRPCClient client = new GRPCClient("127.0.0.1", server.getPort());
        try {
            final HealthChecker healthChecker = mock(HealthChecker.class);
            client.registerChecker(healthChecker);
            client.connect();

            ((Runnable) ReflectUtil.getInternalState(client, "healthCheckRunnable")).run();

            verify(healthChecker, atLeastOnce()).health();
            assertNotNull(call.get().getDeadline());
        } finally {
            client.shutdown();
            server.shutdownNow();
        }
    }
}
