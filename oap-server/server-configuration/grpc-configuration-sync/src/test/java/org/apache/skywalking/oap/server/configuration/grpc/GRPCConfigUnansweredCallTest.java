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

package org.apache.skywalking.oap.server.configuration.grpc;

import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.skywalking.oap.server.configuration.api.ConfigChangeWatcher;
import org.apache.skywalking.oap.server.configuration.api.GroupConfigChangeWatcher;
import org.apache.skywalking.oap.server.configuration.service.Config;
import org.apache.skywalking.oap.server.configuration.service.ConfigurationRequest;
import org.apache.skywalking.oap.server.configuration.service.ConfigurationResponse;
import org.apache.skywalking.oap.server.configuration.service.ConfigurationServiceGrpc;
import org.apache.skywalking.oap.server.configuration.service.GroupConfigItems;
import org.apache.skywalking.oap.server.configuration.service.GroupConfigurationResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The server leaves one call without an answer and answers all the others. The sync has to go on after it, and the
 * values read before have to stay until then. That call comes after the first value has arrived, so a slow first
 * call, which can exceed the short deadline of this test, is only repeated.
 */
public class GRPCConfigUnansweredCallTest {
    private final AtomicBoolean leaveCallUnanswered = new AtomicBoolean();
    private final AtomicBoolean leaveGroupCallUnanswered = new AtomicBoolean();
    private final List<String> changes = new CopyOnWriteArrayList<>();
    private volatile int version = 1;
    private Server server;
    private GRPCConfigWatcherRegister register;

    @BeforeEach
    public void setUp() throws Exception {
        server = NettyServerBuilder.forPort(0).addService(new UnansweringConfigService()).build().start();

        final RemoteEndpointSettings settings = new RemoteEndpointSettings();
        settings.setHost("127.0.0.1");
        settings.setPort(server.getPort());
        settings.setPeriod(1);
        register = new GRPCConfigWatcherRegister(settings);
        register.setDeadlineMillis(500);
    }

    @AfterEach
    public void tearDown() throws Exception {
        server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
    }

    @Test
    @Timeout(20)
    public void shouldReadSingleConfigAfterAnUnansweredCall() throws Exception {
        final SingleWatcher watcher = new SingleWatcher();
        register.registerConfigChangeWatcher(watcher);
        register.start();

        awaitChange("value-1");
        leaveNextUnanswered(leaveCallUnanswered);

        version = 2;
        awaitChange("value-2");
        assertEquals(List.of("value-1", "value-2"), changes);
        assertEquals("value-2", watcher.value());
    }

    @Test
    @Timeout(20)
    public void shouldReadGroupConfigAfterAnUnansweredCall() throws Exception {
        final GroupWatcher watcher = new GroupWatcher();
        register.registerConfigChangeWatcher(watcher);
        register.start();

        awaitChange("value-1");
        leaveNextUnanswered(leaveGroupCallUnanswered);

        version = 2;
        awaitChange("value-2");
        assertEquals(List.of("value-1", "value-2"), changes);
        assertEquals(Map.of("item", "value-2"), watcher.groupItems());
    }

    private void leaveNextUnanswered(final AtomicBoolean unanswered) throws InterruptedException {
        unanswered.set(true);
        while (unanswered.get()) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    private void awaitChange(final String expected) throws InterruptedException {
        while (!changes.contains(expected)) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    private class UnansweringConfigService extends ConfigurationServiceGrpc.ConfigurationServiceImplBase {
        @Override
        public void call(final ConfigurationRequest request,
                         final StreamObserver<ConfigurationResponse> responseObserver) {
            if (leaveCallUnanswered.compareAndSet(true, false)) {
                return;
            }
            responseObserver.onNext(ConfigurationResponse.newBuilder()
                                                         .setUuid("uuid-" + version)
                                                         .addConfigTable(config("test-module.grpc.single"))
                                                         .build());
            responseObserver.onCompleted();
        }

        @Override
        public void callGroup(final ConfigurationRequest request,
                              final StreamObserver<GroupConfigurationResponse> responseObserver) {
            if (leaveGroupCallUnanswered.compareAndSet(true, false)) {
                return;
            }
            responseObserver.onNext(
                GroupConfigurationResponse.newBuilder()
                                          .setUuid("uuid-" + version)
                                          .addGroupConfigTable(GroupConfigItems.newBuilder()
                                                                               .setGroupName("test-module.grpc.group")
                                                                               .addItems(config("item")))
                                          .build());
            responseObserver.onCompleted();
        }

        private Config config(final String name) {
            return Config.newBuilder().setName(name).setValue("value-" + version).build();
        }
    }

    private class SingleWatcher extends ConfigChangeWatcher {
        private volatile String value;

        private SingleWatcher() {
            super("test-module", new GRPCConfigurationProvider(), "single");
        }

        @Override
        public void notify(final ConfigChangeEvent event) {
            value = event.getNewValue();
            changes.add(String.valueOf(value));
        }

        @Override
        public String value() {
            return value;
        }
    }

    private class GroupWatcher extends GroupConfigChangeWatcher {
        private final Map<String, String> items = new ConcurrentHashMap<>();

        private GroupWatcher() {
            super("test-module", new GRPCConfigurationProvider(), "group");
        }

        @Override
        public void notifyGroup(final Map<String, ConfigChangeEvent> events) {
            events.forEach((name, event) -> {
                if (EventType.DELETE.equals(event.getEventType())) {
                    items.remove(name);
                } else {
                    items.put(name, event.getNewValue());
                }
                changes.add(String.valueOf(event.getNewValue()));
            });
        }

        @Override
        public Map<String, String> groupItems() {
            return items;
        }
    }
}
