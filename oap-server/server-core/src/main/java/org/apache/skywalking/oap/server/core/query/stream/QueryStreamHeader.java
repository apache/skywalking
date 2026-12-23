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

package org.apache.skywalking.oap.server.core.query.stream;

import java.time.Duration;
import javax.annotation.Nullable;
import lombok.Builder;
import lombok.Getter;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;

/**
 * What is known about a streamed result before its first row.
 */
@Getter
@Builder(toBuilder = true)
public class QueryStreamHeader {
    /**
     * False when the source cannot stream, so its query ran to the end before this header.
     */
    private final boolean incremental;
    /**
     * The most rows the stream returns, or null when there is no limit.
     */
    @Nullable
    private final Long limit;
    /**
     * Whether two rows can have the same id and each hold a part of the same object.
     */
    private final boolean idsMayRepeat;
    @Nullable
    private final RetrievedTimeRange retrievedTimeRange;
    /**
     * How often {@link QueryStream#next()} returns while there are no rows, or null when it waits until there are. It can
     * be longer than {@link QueryStreamOptions#getProgressInterval()}.
     */
    @Nullable
    private final Duration progressInterval;
}
