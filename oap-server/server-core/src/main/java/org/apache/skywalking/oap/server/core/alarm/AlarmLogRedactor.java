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
import java.util.regex.Pattern;

/**
 * Redacts credentials from alarm hook URLs and response bodies before they are written to logs.
 */
public final class AlarmLogRedactor {
    public static final int MAX_BODY_LOG_LENGTH = 512;
    private static final String TRUNCATED_SUFFIX = "...(truncated)";
    private static final int MIN_ALPHANUMERIC_RUN = 16;

    private static final Pattern UUID_PATTERN = Pattern.compile(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern TOKEN_CHARS_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{24,}$");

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
            if (shouldRedactSegment(segments, i)) {
                result.append("***");
            } else {
                result.append(segment);
            }
        }
        return result.toString();
    }

    private static boolean shouldRedactSegment(final String[] segments, final int index) {
        return isSlackWebhookToken(segments, index)
            || isDiscordWebhookToken(segments, index)
            || isFeishuWebhookToken(segments, index)
            || isLikelyHighEntropyToken(segments[index]);
    }

    private static boolean isSlackWebhookToken(final String[] segments, final int index) {
        for (int i = 0; i + 3 < segments.length; i++) {
            if ("services".equalsIgnoreCase(segments[i]) && index > i && index <= i + 3) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDiscordWebhookToken(final String[] segments, final int index) {
        return index >= 4
            && "webhooks".equalsIgnoreCase(segments[index - 2])
            && "api".equalsIgnoreCase(segments[index - 3]);
    }

    private static boolean isFeishuWebhookToken(final String[] segments, final int index) {
        return index >= 5
            && "hook".equalsIgnoreCase(segments[index - 1])
            && "v2".equalsIgnoreCase(segments[index - 2])
            && "bot".equalsIgnoreCase(segments[index - 3])
            && "open-apis".equalsIgnoreCase(segments[index - 4]);
    }

    private static boolean isLikelyHighEntropyToken(final String segment) {
        if (UUID_PATTERN.matcher(segment).matches()) {
            return true;
        }
        if (!TOKEN_CHARS_PATTERN.matcher(segment).matches()) {
            return false;
        }
        boolean hasLetter = false;
        boolean hasDigit = false;
        int run = 0;
        int longestRun = 0;
        for (int i = 0; i < segment.length(); i++) {
            final char c = segment.charAt(i);
            final boolean letter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
            final boolean digit = c >= '0' && c <= '9';
            hasLetter |= letter;
            hasDigit |= digit;
            if (letter || digit) {
                run++;
                longestRun = Math.max(longestRun, run);
            } else {
                run = 0;
            }
        }
        return hasLetter && hasDigit && longestRun >= MIN_ALPHANUMERIC_RUN;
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
