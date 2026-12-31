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

package org.apache.skywalking.oal.v2.generator;

import java.util.HashMap;
import java.util.List;
import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.analysis.meter.function.AcceptableValue;
import org.apache.skywalking.oap.server.core.analysis.meter.function.avg.AvgFunction;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.WithMetadata;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.source.Service;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The OAP node that aggregates a metric is picked by {@link Metrics#remoteHashCode()}. An alarm rule can combine OAL and
 * meter metrics of one entity, and sees only the metrics of its own node.
 */
public class OALAndMeterMetricsOwnerTest {
    private static final long TIME_BUCKET = 202612311200L;

    @BeforeEach
    public void setNamingControl() {
        MeterEntity.setNamingControl(new NamingControl(512, 512, 512, new EndpointNameGrouping()));
    }

    @AfterEach
    public void resetNamingControl() {
        MeterEntity.setNamingControl(null);
    }

    @Test
    public void oalAndMeterMetricsOfOneEntityHaveTheSameRemoteHashCode() throws Exception {
        final OALScriptRunner oal = OALScriptRunner.compile(
            "chk_owner_resp_time = from(Service.latency).longAvg();");
        for (int i = 0; i < 100; i++) {
            final String name = "service-" + i;
            final List<Metrics> oalMetrics = oal.dispatch(service(name));
            assertEquals(1, oalMetrics.size());
            final Metrics oalMetric = oalMetrics.get(0);
            final AvgMeter meter = new AvgMeter();
            meter.accept(MeterEntity.newService(name, Layer.GENERAL), 1L);

            assertEquals(((WithMetadata) oalMetric).getMeta().getId(), meter.getEntityId());
            assertEquals(oalMetric.remoteHashCode(), meter.remoteHashCode(), name);
        }
    }

    private static Service service(final String name) {
        final Service service = new Service();
        service.setName(name);
        service.setLayer(Layer.GENERAL);
        service.setLatency(1);
        service.setTimeBucket(TIME_BUCKET);
        service.setOriginalTags(new HashMap<>());
        service.prepare();
        return service;
    }

    private static class AvgMeter extends AvgFunction {
        @Override
        public AcceptableValue<Long> createNew() {
            return new AvgMeter();
        }
    }
}
