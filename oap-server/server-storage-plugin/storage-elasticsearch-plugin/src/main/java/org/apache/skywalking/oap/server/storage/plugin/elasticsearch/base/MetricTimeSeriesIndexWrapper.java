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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base;

import org.apache.skywalking.oap.server.core.storage.SessionCacheCallback;
import org.apache.skywalking.oap.server.library.client.elasticsearch.IndexRequestWrapper;
import org.apache.skywalking.oap.server.library.client.request.UpdateRequest;

/**
 * An insert or update of a metric in a time series index. Both are sent as an index request without an ID: such
 * an index has no partial update, and the whole document replaces the one of the same dimensions and
 * {@code @timestamp}.
 */
public class MetricTimeSeriesIndexWrapper extends IndexRequestWrapper implements UpdateRequest {
    private final SessionCacheCallback callback;
    private final boolean update;

    public MetricTimeSeriesIndexWrapper(final IndexRequestWrapper requestWrapper,
                                        final SessionCacheCallback callback,
                                        final boolean update) {
        this.request = requestWrapper.getRequest();
        this.callback = callback;
        this.update = update;
    }

    public void onCompleted(final boolean succeeded) {
        if (callback == null) {
            return;
        }
        if (update && !succeeded) {
            callback.onUpdateFailure();
        } else if (!update && succeeded) {
            callback.onInsertCompleted();
        }
    }

    @Override
    public void onUpdateFailure() {
        onCompleted(false);
    }
}
