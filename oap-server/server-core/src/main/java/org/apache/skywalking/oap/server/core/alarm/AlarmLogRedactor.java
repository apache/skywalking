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

package org.apache.skywalking.oap.server.core.alarm;

import java.net.URI;

/**
 * Redacts alarm hook URLs to {@code scheme://host[:port]} and truncates response bodies before they are written to logs.
 */
public final class AlarmLogRedactor {
    public static final int MAX_BODY_LOG_LENGTH = 512;
    private static final String TRUNCATED_SUFFIX = "...(truncated)";

    private AlarmLogRedactor() {
    }

    public static String redactUrl(final String url) {
        if (url == null) {
            return null;
        }
        try {
            return redactUrl(URI.create(url));
        } catch (IllegalArgumentException e) {
            return "<invalid-url>";
        }
    }

    public static String redactUrl(final URI uri) {
        if (uri == null) {
            return null;
        }
        final String scheme = uri.getScheme();
        final String host = uri.getHost();
        if (scheme == null || host == null || host.isEmpty()) {
            return "<redacted-url>";
        }
        final StringBuilder result = new StringBuilder();
        result.append(scheme).append("://").append(host);
        if (uri.getPort() != -1) {
            result.append(':').append(uri.getPort());
        }
        return result.toString();
    }

    public static String truncateBody(final String body) {
        if (body == null || body.length() <= MAX_BODY_LOG_LENGTH) {
            return body;
        }
        return body.substring(0, MAX_BODY_LOG_LENGTH - TRUNCATED_SUFFIX.length()) + TRUNCATED_SUFFIX;
    }
}
