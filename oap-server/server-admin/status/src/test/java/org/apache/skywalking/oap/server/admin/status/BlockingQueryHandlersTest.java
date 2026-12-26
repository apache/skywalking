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

package org.apache.skywalking.oap.server.admin.status;

import com.linecorp.armeria.server.annotation.Blocking;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * A query handler that runs storage reads or blocking gRPC calls must be {@code @Blocking} on the class,
 * so every route it serves, including ones added later, runs off the HTTP event loop.
 */
class BlockingQueryHandlersTest {

    @Test
    void queryHandlersAreBlocking() {
        Assertions.assertTrue(DebuggingHTTPHandler.class.isAnnotationPresent(Blocking.class));
        Assertions.assertTrue(AlarmStatusQueryHandler.class.isAnnotationPresent(Blocking.class));
    }
}
