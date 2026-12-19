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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Compiles user-supplied regular expressions with bounded length and rejection of nested quantifiers,
 * which are the common source of catastrophic backtracking in {@link java.util.regex}.
 */
public final class RegexUtils {
    public static final int MAX_REGEX_LENGTH = 1024;

    private RegexUtils() {
    }

    public static Pattern compile(final String regex) {
        if (regex == null) {
            throw new IllegalArgumentException("Regular expression must not be null");
        }
        if (regex.length() > MAX_REGEX_LENGTH) {
            throw new IllegalArgumentException(
                "Regular expression exceeds the maximum length of " + MAX_REGEX_LENGTH);
        }
        validateNoNestedQuantifiers(regex);
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid regular expression: " + e.getDescription(), e);
        }
    }

    private static void validateNoNestedQuantifiers(final String regex) {
        Deque<Boolean> groups = new ArrayDeque<>();
        boolean inClass = false;
        boolean escaped = false;
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == (char) 92) {
                escaped = true;
                continue;
            }
            if (inClass) {
                if (c == ']') {
                    inClass = false;
                }
                continue;
            }
            if (c == '[') {
                inClass = true;
            } else if (c == '(') {
                groups.push(false);
            } else if (c == ')') {
                boolean hasQuantifier = groups.isEmpty() ? false : groups.pop();
                boolean isQuantified = i + 1 < regex.length() && isQuantifierStart(regex.charAt(i + 1));
                if (hasQuantifier && isQuantified) {
                    throw new IllegalArgumentException(
                        "Regular expression contains nested quantifiers that may cause excessive backtracking");
                }
                if (hasQuantifier && !groups.isEmpty()) {
                    groups.pop();
                    groups.push(true);
                }
            } else if (isQuantifierStart(c)) {
                if (c == '?' && i > 0 && regex.charAt(i - 1) == '(') {
                    continue;
                }
                if (!groups.isEmpty()) {
                    groups.pop();
                    groups.push(true);
                }
            }
        }
    }

    private static boolean isQuantifierStart(final char c) {
        return c == '*' || c == '+' || c == '?' || c == '{';
    }
}
