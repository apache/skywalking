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

import java.io.IOException;
import java.util.List;
import lombok.RequiredArgsConstructor;

/**
 * The rows up to a limit, of a source that was asked for one row more. The source reaches its own limit only when it has
 * that row, so {@link QueryStreamCompletion#LIMIT_REACHED} is certain that there is a next page.
 *
 * @param <T> the row type
 */
@RequiredArgsConstructor
public class LimitedQueryStream<T> implements QueryStream<T> {
    /**
     * Its limit is {@link #limit} + 1.
     */
    private final QueryStream<T> source;
    private final long limit;
    private long returned;

    @Override
    public QueryStreamHeader header() throws IOException {
        return source.header().toBuilder().limit(limit).build();
    }

    @Override
    public List<T> next() throws IOException {
        for (List<T> rows = source.next(); rows != null; rows = source.next()) {
            final int kept = (int) Math.min(rows.size(), limit - returned);
            returned += kept;
            if (kept == rows.size()) {
                return rows;
            }
            if (kept > 0) {
                return rows.subList(0, kept);
            }
            // Only the row past the limit came. An empty list would say that the source is still working.
        }
        return null;
    }

    @Override
    public QueryStreamCompletion completion() {
        return source.completion();
    }

    @Override
    public void close() {
        source.close();
    }
}
