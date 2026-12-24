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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.linecorp.armeria.common.HttpStatus;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamHeader;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;

/**
 * The members of the events that every stream has. The fields are the JSON.
 */
final class StreamEvents {
    private StreamEvents() {
    }

    @Getter
    @JsonInclude(JsonInclude.Include.NON_NULL)
    static final class Header {
        private final String source;
        private final boolean incremental;
        private final Long limit;
        private final boolean idsMayRepeat;
        private final RetrievedTimeRange retrievedTimeRange;
        private final Long progressIntervalMs;

        Header(final String source, final QueryStreamHeader header) {
            this.source = source;
            this.incremental = header.isIncremental();
            this.limit = header.getLimit();
            this.idsMayRepeat = header.isIdsMayRepeat();
            this.retrievedTimeRange = header.getRetrievedTimeRange();
            this.progressIntervalMs =
                header.getProgressInterval() == null ? null : header.getProgressInterval().toMillis();
        }
    }

    @Getter
    @RequiredArgsConstructor
    static final class Progress {
        private final long rows;
    }

    @Getter
    @RequiredArgsConstructor
    static final class Trailer {
        private final long rows;
        private final QueryStreamCompletion completion;
    }

    /**
     * A failure as RFC 9457 describes it: the body of a response that failed before its header, and the last event of
     * one that failed after it.
     */
    @Getter
    static final class Problem {
        private final String type = "about:blank";
        private final String title;
        private final int status;
        private final String detail;

        Problem(final HttpStatus status, final String detail) {
            this.title = status.reasonPhrase();
            this.status = status.code();
            this.detail = detail == null ? "" : detail;
        }
    }
}
