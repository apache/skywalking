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

package org.apache.skywalking.oap.server.library.util;

import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FieldsHelperCaseInsensitiveTest {
    public static class SampleTarget {
        private String serviceName;
        private String serviceInstanceName;

        public String getServiceName() {
            return serviceName;
        }

        public void setServiceName(final String serviceName) {
            this.serviceName = serviceName;
        }

        public String getServiceInstanceName() {
            return serviceInstanceName;
        }

        public void setServiceInstanceName(final String serviceInstanceName) {
            this.serviceInstanceName = serviceInstanceName;
        }
    }

    @Test
    void inflatesExactCaseInsensitiveNonStructAndDefaultValues() {
        final String yaml = String.join(
            "\n",
            "serviceName: ${LABELS.\"service.istio.io/canonical-name\",LABELS.app,NAME}",
            "serviceInstanceName: ${NAMESPACE.nested.leaf,POD_NAME}",
            ""
        );
        final FieldsHelper helper = FieldsHelper.forClass(SampleTarget.class);
        helper.init(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

        final Struct labelsWithMixedCase = Struct.newBuilder()
            .putFields("service.istio.io/canonical-name", Value.newBuilder().setStringValue("-").build())
            .putFields("APP", Value.newBuilder().setStringValue("checkout").build())
            .build();
        final Struct metadata = Struct.newBuilder()
            .putFields("labels", Value.newBuilder().setStructValue(labelsWithMixedCase).build())
            .putFields("NAMESPACE", Value.newBuilder().setStringValue("prod-not-a-struct").build())
            .putFields("pod_name", Value.newBuilder().setStringValue("checkout-7f9c").build())
            .build();

        final SampleTarget target = new SampleTarget();
        helper.inflate(metadata, target);

        assertEquals("checkout", target.getServiceName());
        assertEquals("checkout-7f9c", target.getServiceInstanceName());

        final SampleTarget emptyTarget = new SampleTarget();
        helper.inflate(Struct.getDefaultInstance(), emptyTarget);
        assertEquals("-", emptyTarget.getServiceName());
        assertEquals("-", emptyTarget.getServiceInstanceName());
    }
}
