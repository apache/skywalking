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

package org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter;

import java.util.stream.DoubleStream;

/**
 * The aggregations that combine the samples of a group into one value.
 */
public enum Aggregation {
    SUM {
        @Override
        public double of(final DoubleStream values) {
            return values.reduce(Double::sum).orElse(0.0D);
        }
    },
    AVG {
        @Override
        public double of(final DoubleStream values) {
            return values.average().orElse(0.0D);
        }
    },
    MAX {
        @Override
        public double of(final DoubleStream values) {
            return values.reduce(Double::max).orElse(0.0D);
        }
    },
    MIN {
        @Override
        public double of(final DoubleStream values) {
            return values.reduce(Double::min).orElse(0.0D);
        }
    };

    public abstract double of(DoubleStream values);
}
