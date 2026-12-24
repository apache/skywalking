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

package org.apache.skywalking.oap.query.stream.handler;

import javax.annotation.Nullable;
import lombok.Getter;
import lombok.Setter;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.type.QueryOrder;

/**
 * The condition of the stream of OTLP traces, which GraphQL does not have.
 */
@Getter
@Setter
class OTLPTraceStreamCondition {
    /**
     * A TraceQL expression, as {@code q} of the Tempo search. Without one every trace of the time range matches.
     */
    @Nullable
    private String query;
    private Duration queryDuration;
    private QueryOrder queryOrder = QueryOrder.BY_START_TIME;
    /**
     * The most traces to return.
     */
    private int limit;
    /**
     * The most matching spans to list per trace, as {@code spss} of the Tempo search.
     */
    private int spansPerSpanSet = 3;
}
