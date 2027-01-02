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
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.OptionsBuilder;

/**
 * Inflates an Envoy/Cilium-style service metadata target from a protobuf {@link Struct}.
 */
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class FieldsHelperBenchmark {
    public static class BenchmarkTarget {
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

    @Param({"true", "false"})
    private boolean exactCase;

    private FieldsHelper helper;
    private Struct metadata;
    private BenchmarkTarget target;

    @Setup
    public void setUp() {
        final String yaml = String.join(
            "\n",
            "serviceName: ${LABELS.\"service.istio.io/canonical-name\",LABELS.\"app.kubernetes.io/name\",LABELS.app,NAME}",
            "serviceInstanceName: ${NAME}",
            ""
        );
        helper = FieldsHelper.forClass(BenchmarkTarget.class);
        helper.init(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

        final Struct.Builder labels = Struct.newBuilder()
            .putFields("version", Value.newBuilder().setStringValue("v1").build())
            .putFields("security.istio.io/tlsMode", Value.newBuilder().setStringValue("istio").build())
            .putFields("pod-template-hash", Value.newBuilder().setStringValue("7f9c8b6d5").build())
            .putFields(exactCase ? "app" : "APP", Value.newBuilder().setStringValue("checkout").build())
            .putFields("env", Value.newBuilder().setStringValue("prod").build())
            .putFields("region", Value.newBuilder().setStringValue("us-east-1").build());

        metadata = Struct.newBuilder()
            .putFields(exactCase ? "LABELS" : "labels", Value.newBuilder().setStructValue(labels.build()).build())
            .putFields(exactCase ? "NAME" : "name", Value.newBuilder().setStringValue("checkout-7f9c8b6d5-x2p9").build())
            .putFields("NAMESPACE", Value.newBuilder().setStringValue("default").build())
            .putFields("CLUSTER_ID", Value.newBuilder().setStringValue("Kubernetes").build())
            .putFields("MESH_ID", Value.newBuilder().setStringValue("cluster.local").build())
            .build();
        target = new BenchmarkTarget();
    }

    @Benchmark
    public BenchmarkTarget inflate() {
        helper.inflate(metadata, target);
        return target;
    }

    @Test
    public void run() throws Exception {
        new Runner(new OptionsBuilder()
            .include(".*" + getClass().getSimpleName() + ".*")
            .addProfiler(GCProfiler.class)
            .jvmArgsAppend("-Xmx512m", "-Xms512m")
            .build()).run();
    }
}
