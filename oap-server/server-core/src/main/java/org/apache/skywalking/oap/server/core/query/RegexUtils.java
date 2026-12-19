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
 * which are the common source of catastrophic backtracking in {@link Pattern}.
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
        boolean classFirst = false;
        boolean escaped = false;
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            if (escaped) {
                escaped = false;
                if (inClass) {
                    classFirst = false;
                }
                continue;
            }
            if (c == (char) 92) {
                escaped = true;
                continue;
            }
            if (inClass) {
                if (c == '^' && classFirst) {
                    continue;
                }
                if (c == ']' && !classFirst) {
                    inClass = false;
                } else {
                    classFirst = false;
                }
                continue;
            }
            if (c == '[') {
                inClass = true;
                classFirst = true;
            } else if (c == '(') {
                groups.push(false);
            } else if (c == ')') {
                boolean groupHasMultiQuantifier = groups.isEmpty() ? false : groups.pop();
                Quantifier following = i + 1 < regex.length() ? parseQuantifier(regex, i + 1) : null;
                if (groupHasMultiQuantifier && following != null && following.repeating) {
                    throw nestedQuantifierException();
                }
                if (groupHasMultiQuantifier && !groups.isEmpty()) {
                    groups.pop();
                    groups.push(true);
                }
            } else if (c == '?' && i > 0 && regex.charAt(i - 1) == '(') {
                // Group syntax such as (?:...), (?=...), (?i)...
                continue;
            } else {
                Quantifier quantifier = parseQuantifier(regex, i);
                if (quantifier != null) {
                    if (quantifier.repeating && !groups.isEmpty()) {
                        groups.pop();
                        groups.push(true);
                    }
                    i = quantifier.nextIndex - 1;
                }
            }
        }
    }

    private static Quantifier parseQuantifier(final String regex, final int startIndex) {
        char c = regex.charAt(startIndex);
        if (c == '*' || c == '+') {
            return new Quantifier(startIndex + 1, true);
        }
        if (c == '?') {
            // After a quantifier this is a lazy modifier; after an atom or group it is optional (max 1).
            return new Quantifier(startIndex + 1, false);
        }
        if (c == '{') {
            return parseBraceQuantifier(regex, startIndex);
        }
        return null;
    }

    private static Quantifier parseBraceQuantifier(final String regex, final int startIndex) {
        int index = startIndex + 1;
        int minStart = index;
        while (index < regex.length() && Character.isDigit(regex.charAt(index))) {
            index++;
        }
        if (index == minStart) {
            return null;
        }
        long min = parseLong(regex, minStart, index);
        long max = min;
        boolean unbounded = false;
        if (index < regex.length() && regex.charAt(index) == ',') {
            index++;
            int maxStart = index;
            while (index < regex.length() && Character.isDigit(regex.charAt(index))) {
                index++;
            }
            if (index == maxStart) {
                unbounded = true;
                max = Long.MAX_VALUE;
            } else {
                max = parseLong(regex, maxStart, index);
            }
        }
        if (index >= regex.length() || regex.charAt(index) != '}') {
            return null;
        }
        boolean repeating = unbounded || min > 1 || max > 1;
        return new Quantifier(index + 1, repeating);
    }

    private static long parseLong(final String value, final int start, final int end) {
        long result = 0;
        for (int i = start; i < end; i++) {
            int digit = value.charAt(i) - '0';
            if (result > (Long.MAX_VALUE - digit) / 10) {
                return Long.MAX_VALUE;
            }
            result = result * 10 + digit;
        }
        return result;
    }

    private static IllegalArgumentException nestedQuantifierException() {
        return new IllegalArgumentException(
            "Regular expression contains nested quantifiers that may cause excessive backtracking");
    }

    private static final class Quantifier {
        private final int nextIndex;
        private final boolean repeating;

        private Quantifier(final int nextIndex, final boolean repeating) {
            this.nextIndex = nextIndex;
            this.repeating = repeating;
        }
    }
}
