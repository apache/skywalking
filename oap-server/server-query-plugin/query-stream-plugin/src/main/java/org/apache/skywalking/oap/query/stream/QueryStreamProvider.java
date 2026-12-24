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

package org.apache.skywalking.oap.query.stream;

import com.linecorp.armeria.common.HttpMethod;
import java.time.Duration;
import java.util.Collections;
import org.apache.skywalking.library.kubernetes.StreamingKubernetesClient;
import org.apache.skywalking.oap.query.server.QueryServerModule;
import org.apache.skywalking.oap.query.stream.handler.OTLPTraceStreamHandler;
import org.apache.skywalking.oap.query.stream.handler.PodLogStreamHandler;
import org.apache.skywalking.oap.query.stream.handler.StreamResponder;
import org.apache.skywalking.oap.query.stream.handler.TraceStreamHandler;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.MetadataQueryService;
import org.apache.skywalking.oap.server.core.query.OTLPTraceQueryService;
import org.apache.skywalking.oap.server.core.query.TraceQueryService;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.server.HTTPHandlerRegister;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.apache.skywalking.oap.server.library.module.ModuleProvider;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.library.module.ModuleStartException;

public class QueryStreamProvider extends ModuleProvider {
    private QueryStreamConfig config;

    @Override
    public String name() {
        return "default";
    }

    @Override
    public Class<? extends ModuleDefine> module() {
        return QueryStreamModule.class;
    }

    @Override
    public ConfigCreator<QueryStreamConfig> newConfigCreator() {
        return new ConfigCreator<>() {
            @Override
            public Class<QueryStreamConfig> type() {
                return QueryStreamConfig.class;
            }

            @Override
            public void onInitialized(final QueryStreamConfig initialized) {
                config = initialized;
            }
        };
    }

    @Override
    public void prepare() throws ModuleStartException {
        requirePositive("maxConcurrentStreams", config.getMaxConcurrentStreams());
        requirePositive("timeout", config.getTimeout());
        requirePositive("progressInterval", config.getProgressInterval());
        requirePositive("maxFollowStreams", config.getMaxFollowStreams());
        requirePositive("maxFollowTime", config.getMaxFollowTime());
    }

    @Override
    public void start() {
        final StreamResponder responder = new StreamResponder(
            config.getMaxConcurrentStreams(),
            new QueryStreamOptions(
                Duration.ofSeconds(config.getTimeout()), Duration.ofSeconds(config.getProgressInterval())),
            config.getMaxFollowStreams(), Duration.ofSeconds(config.getMaxFollowTime()));
        final ModuleServiceHolder core = getManager().find(CoreModule.NAME).provider();
        final HTTPHandlerRegister server =
            getManager().find(QueryServerModule.NAME).provider().getService(HTTPHandlerRegister.class);
        server.addHandler(
            new TraceStreamHandler(responder, core.getService(TraceQueryService.class)),
            Collections.singletonList(HttpMethod.POST));
        server.addHandler(
            new OTLPTraceStreamHandler(
                responder, new OTLPTraceQueryService(getManager()), core.getService(NamingControl.class),
                core.getService(ConfigService.class)),
            Collections.singletonList(HttpMethod.POST));
        if (config.isEnableOnDemandPodLog()) {
            server.addHandler(
                new PodLogStreamHandler(
                    responder, core.getService(MetadataQueryService.class), StreamingKubernetesClient.INSTANCE::get),
                Collections.singletonList(HttpMethod.POST));
        }
    }

    @Override
    public void notifyAfterCompleted() {
    }

    @Override
    public String[] requiredModules() {
        return new String[] {
            CoreModule.NAME,
            QueryServerModule.NAME,
            // OTLPTraceQueryService finds the storage DAO through the module manager.
            StorageModule.NAME
        };
    }

    private static void requirePositive(final String setting, final int value) throws ModuleStartException {
        if (value <= 0) {
            throw new ModuleStartException(
                "query-stream: " + setting + " has to be greater than 0, but it is " + value + ".");
        }
    }
}
