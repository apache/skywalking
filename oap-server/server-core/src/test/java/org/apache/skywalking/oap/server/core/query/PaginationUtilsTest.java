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

import org.apache.skywalking.oap.server.core.query.type.Pagination;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaginationUtilsTest {

    @Test
    void exchangesValidPagination() {
        PaginationUtils.Page page = PaginationUtils.INSTANCE.exchange(new Pagination(3, 20));
        assertEquals(40, page.getFrom());
        assertEquals(20, page.getLimit());

        assertEquals(0, PaginationUtils.INSTANCE.exchange(new Pagination(0, 20)).getFrom());
        assertEquals(0, PaginationUtils.INSTANCE.exchange(new Pagination(1, 20)).getFrom());
    }

    @Test
    void allowsPageSizesAboveTenThousand() {
        PaginationUtils.Page page = PaginationUtils.INSTANCE.exchange(new Pagination(2, 20_000));
        assertEquals(20_000, page.getFrom());
        assertEquals(20_000, page.getLimit());

        PaginationUtils.Page large = PaginationUtils.INSTANCE.exchange(new Pagination(1, Integer.MAX_VALUE));
        assertEquals(0, large.getFrom());
        assertEquals(Integer.MAX_VALUE, large.getLimit());
    }

    @Test
    void rejectsInvalidPageSize() {
        assertThrows(IllegalArgumentException.class,
                     () -> PaginationUtils.INSTANCE.exchange(new Pagination(1, 0)));
        assertThrows(IllegalArgumentException.class,
                     () -> PaginationUtils.INSTANCE.exchange(new Pagination(1, -1)));
    }

    @Test
    void rejectsInvalidPageNumber() {
        assertThrows(IllegalArgumentException.class,
                     () -> PaginationUtils.INSTANCE.exchange(new Pagination(-1, 20)));
        assertThrows(IllegalArgumentException.class,
                     () -> PaginationUtils.INSTANCE.exchange(new Pagination(Integer.MIN_VALUE, 20)));
    }

    @Test
    void rejectsOverflowingOffset() {
        assertThrows(IllegalArgumentException.class,
                     () -> PaginationUtils.INSTANCE.exchange(new Pagination(3, Integer.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class,
                     () -> PaginationUtils.INSTANCE.exchange(new Pagination(Integer.MAX_VALUE, Integer.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class,
                     () -> PaginationUtils.INSTANCE.exchange(null));
    }

    @Test
    void rejectsOffsetPlusLimitOverflow() {
        assertThrows(IllegalArgumentException.class,
                     () -> PaginationUtils.INSTANCE.exchange(new Pagination(214_749, 10_000)));
        PaginationUtils.Page page = PaginationUtils.INSTANCE.exchange(
            new Pagination(214_748, 10_000));
        assertEquals(2_147_470_000, page.getFrom());
        assertEquals(10_000, page.getLimit());
    }
}
