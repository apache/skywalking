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
import java.util.Locale;
import java.util.Set;

/**
 * Redacts credentials from alarm hook URLs and response bodies before they are written to logs.
 */
public final class AlarmLogRedactor {
    public static final int MAX_BODY_LOG_LENGTH = 512;
    private static final String TRUNCATED_SUFFIX = "...(truncated)";

    private static final Set<String> SAFE_PATH_SEGMENTS = Set.of(
        "api", "v1", "v2", "v3", "webhook", "webhooks", "hooks", "hook", "services", "service",
        "open-apis", "bot", "robot", "send", "cgi-bin", "message", "messages", "event", "events",
        "integration", "integrations", "trigger", "triggers", "channel", "channels", "slack",
        "dingtalk", "feishu", "discord", "wechat", "pagerduty", "alarm", "alerts", "notify"
    );

    private static final String[] SENSITIVE_QUERY_KEY_PARTS = {
        "token", "key", "secret", "sign", "password", "passwd", "auth", "credential", "webhook", "sig"
    };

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
        if (scheme == null || host == null) {
            return "<redacted-url>";
        }
        final StringBuilder result = new StringBuilder();
        result.append(scheme).append("://");
        if (uri.getRawUserInfo() != null) {
            result.append("***@");
        }
        result.append(host);
        if (uri.getPort() != -1) {
            result.append(':').append(uri.getPort());
        }
        final String path = uri.getRawPath();
        if (path != null && !path.isEmpty()) {
            result.append(redactPath(path));
        }
        final String query = uri.getRawQuery();
        if (query != null && !query.isEmpty()) {
            result.append('?').append(redactQuery(query));
        }
        if (uri.getRawFragment() != null) {
            result.append("#***");
        }
        return result.toString();
    }

    public static String redactSecret(final String secret) {
        return secret == null || secret.isEmpty() ? "" : "***";
    }

    public static String truncateBody(final String body) {
        if (body == null || body.length() <= MAX_BODY_LOG_LENGTH) {
            return body;
        }
        return body.substring(0, MAX_BODY_LOG_LENGTH - TRUNCATED_SUFFIX.length()) + TRUNCATED_SUFFIX;
    }

    private static String redactPath(final String path) {
        if ("/".equals(path)) {
            return path;
        }
        final String[] segments = path.split("/", -1);
        final StringBuilder result = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                result.append('/');
            }
            final String segment = segments[i];
            if (segment.isEmpty()) {
                continue;
            }
            if (SAFE_PATH_SEGMENTS.contains(segment.toLowerCase(Locale.ROOT))) {
                result.append(segment);
            } else {
                result.append("***");
            }
        }
        return result.toString();
    }

    private static String redactQuery(final String query) {
        final String[] pairs = query.split("&", -1);
        final StringBuilder result = new StringBuilder();
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                result.append('&');
            }
            final String pair = pairs[i];
            final int separator = pair.indexOf('=');
            if (separator < 0) {
                result.append(pair);
                continue;
            }
            final String key = pair.substring(0, separator);
            final String value = pair.substring(separator + 1);
            result.append(key).append('=');
            if (isSensitiveKey(key)) {
                result.append("***");
            } else {
                result.append(value);
            }
        }
        return result.toString();
    }

    private static boolean isSensitiveKey(final String key) {
        final String normalized = key.toLowerCase(Locale.ROOT);
        for (final String part : SENSITIVE_QUERY_KEY_PARTS) {
            if (normalized.contains(part)) {
                return true;
            }
        }
        return false;
    }
}
