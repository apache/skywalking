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

package org.apache.skywalking.oap.server.receiver.envoy.persistence;

import com.google.gson.JsonObject;
import com.google.protobuf.Message;
import org.apache.skywalking.oap.server.core.query.type.ContentType;
import org.apache.skywalking.oap.server.core.source.Log;
import org.apache.skywalking.oap.server.core.source.LogBuilder;
import org.apache.skywalking.oap.server.core.source.LogMetadata;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.receiver.envoy.als.mx.EnvoyAlsJsonUtils;

/**
 * LAL output builder for envoy access logs (both HTTP and TCP).
 *
 * <p>Extends {@link LogBuilder} to serialize the raw protobuf access log entry
 * as JSON content. A LAL rule reads the fields of the proto object directly, so
 * the JSON is only needed as the content of a saved log ({@link #toLog()}) and
 * in the captures of a dsl-debugging session ({@link #appendBodyContent}).
 */
public class EnvoyAccessLogBuilder extends LogBuilder {
    public static final String NAME = "EnvoyAccessLog";

    private Message accessLogEntry;

    /**
     * Read it through {@link #accessLogEntryJson()}, which renders it on the first call.
     */
    private String accessLogEntryJson;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public void bindInput(final LogMetadata metadata, final Object input) {
        // Runs for every access log, before the rule decides whether to keep it, so don't render the entry here.
        // The sink binds the same entry again through init(): keep the JSON that a debug capture has rendered.
        if (input != null && input != accessLogEntry) {
            this.accessLogEntry = (Message) input;
            this.accessLogEntryJson = null;
        }
        // Envoy ALS doesn't deliver LogData, so skip super.bindInput's LogData
        // cast branch and just run the metadata-derived field population.
        initFromMetadata(metadata);
    }

    @Override
    public void init(final LogMetadata metadata, final Object input,
                     final ModuleManager moduleManager) {
        ensureInitialized(moduleManager);
        bindInput(metadata, input);
    }

    @Override
    public Log toLog() {
        final Log log = super.toLog();
        if (log.getContent() == null && accessLogEntry != null) {
            log.setContentType(ContentType.JSON);
            log.setContent(accessLogEntryJson());
        }
        return log;
    }

    /**
     * Mirrors {@link #toLog()}'s content substitution: when the base
     * {@code logData} body is empty (the envoy ALS path, where the proto
     * is the only payload), the DB-bound {@code content} field is the
     * proto JSON with {@code contentType=JSON}.
     */
    @Override
    protected void appendBodyContent(final JsonObject obj) {
        super.appendBodyContent(obj);
        if (!obj.has("content") && accessLogEntry != null) {
            obj.addProperty("contentType", ContentType.JSON.name());
            obj.addProperty("content", accessLogEntryJson());
        }
    }

    /**
     * Rendered at most once per log, however many debug captures read it. It must not throw, as that would drop the
     * log: {@link EnvoyAlsJsonUtils} degrades what it can't render, such as an unregistered {@code Any}, to a
     * placeholder.
     */
    private String accessLogEntryJson() {
        if (accessLogEntryJson == null) {
            accessLogEntryJson = EnvoyAlsJsonUtils.toJSON(accessLogEntry);
        }
        return accessLogEntryJson;
    }
}
