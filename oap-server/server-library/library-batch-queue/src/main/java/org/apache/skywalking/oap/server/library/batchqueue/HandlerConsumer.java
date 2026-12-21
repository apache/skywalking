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

package org.apache.skywalking.oap.server.library.batchqueue;

import java.util.List;

/**
 * Handler for processing a batch of data for a specific type.
 * Each metric type (or I/O queue user) provides its own handler instance.
 */
public interface HandlerConsumer<T> {
    /**
     * Process a batch of data belonging to this handler's type.
     *
     * @param data the batch of items to process
     */
    void consume(List<T> data);

    /**
     * Called when there is nothing to consume. Can be used as a timer trigger
     * (e.g. flush L1 aggregation cache periodically). On an adaptive queue with more than one
     * drain task that routes by type hash, calls start after the first item of the handler's
     * type is produced. In handler-map mode it is also called after a batch that had no item of
     * this handler's type, at most once per {@link BatchQueueConfig#getAbsentTypeNotifyIntervalMs()}
     * per drain task when that is set.
     */
    default void onIdle() {
    }
}
