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

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.ClientBuilder;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.GetOption;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.MethodDescriptor;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import lombok.AccessLevel;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.configuration.api.ConfigTable;
import org.apache.skywalking.oap.server.configuration.api.FetchingConfigWatcherRegister;
import org.apache.skywalking.oap.server.configuration.api.GroupConfigTable;
import org.apache.skywalking.oap.server.library.util.StringUtil;

@Slf4j
public class EtcdConfigWatcherRegister extends FetchingConfigWatcherRegister {

    private final KV client;
    /**
     * All dynamic configurations are synced by one thread, so without a limit, one call that is never answered stops
     * the sync for as long as the connection lives.
     */
    @Setter(AccessLevel.PACKAGE)
    private long timeoutMillis = TimeUnit.SECONDS.toMillis(30);

    public EtcdConfigWatcherRegister(EtcdServerSettings setting) {
        super(setting.getPeriod());
        ClientBuilder builder = Client.builder()
                                      .authority(setting.getAuthority())
                                      .target(setting.getEndpoints())
                                      .interceptor(new CallDeadline())
                                      .authInterceptors(new CallDeadline());

        if (StringUtil.isNotEmpty(setting.getNamespace())) {
            builder.namespace(ByteSequence.from(setting.getNamespace(), Charset.defaultCharset()));
        }
        if (setting.isAuthentication()) {
            builder.user(ByteSequence.from(setting.getUser(), Charset.defaultCharset()))
                   .password(ByteSequence.from(setting.getPassword(), Charset.defaultCharset()));
        }
        client = builder.build().getKVClient();
    }

    EtcdConfigWatcherRegister(final int period, final KV client) {
        super(period);
        this.client = client;
    }

    @Override
    public Optional<ConfigTable> readConfig(final Set<String> keys) {
        ConfigTable table = new ConfigTable();
        keys.forEach(e -> {
            try {
                GetResponse response = client.get(ByteSequence.from(e, Charset.defaultCharset()))
                                             .get(timeoutMillis, TimeUnit.MILLISECONDS);

                if (0 == response.getCount()) {
                    table.add(new ConfigTable.ConfigItem(e, null));
                } else {
                    response.getKvs().forEach(kv -> table.add(new ConfigTable.ConfigItem(
                                                                  kv.getKey().toString(Charset.defaultCharset()),
                                                                  kv.getValue().toString(Charset.defaultCharset())
                                                              )
                    ));
                }
            } catch (Exception exp) {
                throw new EtcdConfigException("Failed to read configuration", exp);
            }
        });
        return Optional.of(table);
    }

    @Override
    public Optional<GroupConfigTable> readGroupConfig(final Set<String> keys) {
        GroupConfigTable groupConfigTable = new GroupConfigTable();
        keys.forEach(key -> {
            GroupConfigTable.GroupConfigItems groupConfigItems = new GroupConfigTable.GroupConfigItems(key);
            groupConfigTable.addGroupConfigItems(groupConfigItems);
            String groupKey = key + "/";

            GetOption option = GetOption.newBuilder()
                                        .withPrefix(ByteSequence.from(groupKey, Charset.defaultCharset()))
                                        .build();
            try {
                GetResponse response = client.get(ByteSequence.from(groupKey, Charset.defaultCharset()), option)
                                             .get(timeoutMillis, TimeUnit.MILLISECONDS);
                if (0 != response.getCount()) {
                    List<KeyValue> groupItemKeys = response.getKvs();
                    if (groupItemKeys != null) {
                        groupItemKeys.forEach(groupItem -> {
                            String groupItemKey = groupItem.getKey().toString(Charset.defaultCharset());
                            if (!groupKey.equals(groupItemKey)) {
                                String itemValue = groupItem.getValue().toString(Charset.defaultCharset());
                                String itemName = groupItemKey.substring(groupKey.length());
                                groupConfigItems.add(
                                    new ConfigTable.ConfigItem(itemName, itemValue));
                            }
                        });
                    }
                }
            } catch (Exception exp) {
                throw new EtcdConfigException("Failed to read configuration", exp);
            }

        });
        return Optional.of(groupConfigTable);
    }

    /**
     * Ends the call itself after the timeout. The etcd client holds a lock until its login is answered, so without this,
     * one unanswered login blocks all later reads, although {@link #readConfig(Set)} no longer waits for it.
     */
    private class CallDeadline implements ClientInterceptor {
        @Override
        public <REQ, RESP> ClientCall<REQ, RESP> interceptCall(final MethodDescriptor<REQ, RESP> method,
                                                               final CallOptions options,
                                                               final Channel next) {
            return next.newCall(method, options.withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS));
        }
    }
}
