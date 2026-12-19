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

package org.apache.skywalking.oap.server.core.query;

import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.oap.server.core.query.type.Pagination;

public enum PaginationUtils {
    INSTANCE;

    public static final int MAX_PAGE_SIZE = 10000;

    public Page exchange(Pagination paging) {
        if (paging == null) {
            throw new IllegalArgumentException("Pagination must not be null");
        }
        int limit = paging.getPageSize();
        if (limit <= 0) {
            throw new IllegalArgumentException("pageSize must be greater than 0");
        }
        if (limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("pageSize must not exceed " + MAX_PAGE_SIZE);
        }
        int pageNum = paging.getPageNum();
        if (pageNum < 0) {
            throw new IllegalArgumentException("pageNum must not be negative");
        }
        long from = (long) limit * (Math.max(pageNum, 1) - 1L);
        if (from > Integer.MAX_VALUE || from + limit > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Pagination offset is out of range");
        }

        return new Page((int) from, limit);
    }

    @Data
    @RequiredArgsConstructor
    public static class Page {
        private final int from;
        private final int limit;
    }
}
