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

package org.apache.skywalking.oap.server.receiver.zabbix.provider.protocol;

import org.apache.skywalking.oap.server.receiver.zabbix.provider.ZabbixMetrics;
import org.apache.skywalking.oap.server.receiver.zabbix.provider.ZabbixModuleConfig;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZabbixServerTest {

    @Test
    void rejectsNonPositiveMaxFrameLengthAtConstruction() {
        final ZabbixMetrics metrics = Mockito.mock(ZabbixMetrics.class);
        final ZabbixModuleConfig config = new ZabbixModuleConfig();

        config.setMaxFrameLength(0);
        assertThrows(IllegalArgumentException.class, () -> new ZabbixServer(config, metrics));

        config.setMaxFrameLength(-1);
        assertThrows(IllegalArgumentException.class, () -> new ZabbixServer(config, metrics));

        config.setMaxFrameLength(1);
        assertNotNull(new ZabbixServer(config, metrics));
    }
}
