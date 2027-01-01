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

package org.apache.skywalking.oap.query.traceql.rt;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.antlr.v4.runtime.tree.ParseTree;
import org.apache.skywalking.oap.query.tempo.grammar.TraceQLParser;
import org.apache.skywalking.oap.query.tempo.grammar.TraceQLParserBaseVisitor;
import org.apache.skywalking.oap.query.traceql.exception.IllegalExpressionException;
import org.apache.skywalking.oap.server.core.Const;

import static org.apache.skywalking.oap.query.traceql.handler.TraceQLApiHandler.ALL;

/**
 * TraceQL query visitor to extract query parameters.
 */
public class TraceQLQueryVisitor extends TraceQLParserBaseVisitor<TraceQLParseResult> {

    private static final List<String> STATUS_VALUES = Arrays.asList("error", "ok", "unset");
    private static final List<String> KIND_VALUES = Arrays.asList(
        "unspecified", "internal", "server", "client", "producer", "consumer");
    private static final Pattern DURATION_PATTERN =
        Pattern.compile("^([0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)(us|µs|ms|s|m|h)?$");
    private static final BigDecimal MAX_DURATION_MICROS = BigDecimal.valueOf(Long.MAX_VALUE);
    private static final BigDecimal MICROS_PER_MS = BigDecimal.valueOf(1_000L);
    private static final BigDecimal MICROS_PER_SECOND = BigDecimal.valueOf(1_000_000L);
    private static final BigDecimal MICROS_PER_MINUTE = BigDecimal.valueOf(60_000_000L);
    private static final BigDecimal MICROS_PER_HOUR = BigDecimal.valueOf(3_600_000_000L);

    private final TraceQLQueryParams params = new TraceQLQueryParams();

    @Override
    public TraceQLParseResult visitQuery(TraceQLParser.QueryContext ctx) {
        visitChildren(ctx);
        return TraceQLParseResult.of(params);
    }

    /**
     * Every construct this visitor does not map is refused with {@link IllegalArgumentException}, which the handlers
     * answer with 400. Dropping it would return traces the query excludes, see #14093.
     */
    @Override
    public TraceQLParseResult visitAttributeFilterExpr(TraceQLParser.AttributeFilterExprContext ctx) {
        String attribute = extractAttributeName(ctx.attribute());
        String operator = ctx.operator().getText();
        String value = extractStaticValue(ctx.staticValue());
        if (!"=".equals(operator)) {
            throw new IllegalArgumentException(
                "Unsupported operator " + operator + " on " + attribute + ": attributes support = only");
        }

        // Handle specific attributes
        // Note: unscoped .service.name becomes "service.name", scoped becomes "resource.service.name"
        switch (attribute) {
            case "service.name":
            case "resource.service.name":
            case "resource.service":
                params.setServiceName(value);
                break;
            case "resource.remote.service":
                params.setRemoteServiceName(value);
                break;
            case "resource.instance":
                params.setServiceInstance(value);
                break;
            case "span.name":
            case "name":
                params.setSpanName(value);
                break;
            case "http.status_code":
            case "span.http.status_code":
                params.setHttpStatusCode(value);
                break;
            default:
                // Kept as written: `resource.env`, `span.env` or the unscoped `env`, which the OTLP datasource
                // matches in its own scope; the Zipkin and SkyWalking datasources read them flattened.
                params.getTags().put(attribute, value);
                break;
        }

        return visitChildren(ctx);
    }

    @Override
    public TraceQLParseResult visitIntrinsicFilterExpr(TraceQLParser.IntrinsicFilterExprContext ctx) {
        String field = ctx.intrinsicField().getText();
        String operator = ctx.operator().getText();
        String value = extractStaticValue(ctx.staticValue());

        // Tempo spells the span intrinsics both ways, `kind` and `span:kind`. The other scopes (trace:, event:,
        // link:, instrumentation:) have no column to filter on, so they are rejected rather than ignored.
        final int colon = field.indexOf(':');
        if (colon > 0) {
            final String scope = field.substring(0, colon);
            if (!"span".equals(scope)) {
                throw new IllegalArgumentException(
                    "Unsupported intrinsic " + field + ": only span intrinsics (name, kind, status, duration) can be filtered");
            }
            field = field.substring(colon + 1);
        }

        // Handle intrinsic fields
        if ("duration".equals(field)) {
            if (!(">".equals(operator) || ">=".equals(operator) || "<".equals(operator) || "<=".equals(operator))) {
                throw new IllegalArgumentException(
                    "Unsupported operator " + operator + " on duration: use >, >=, < or <=");
            }
            try {
                final long durationMicros = parseDuration(value);
                // Conditions in a spanset are ANDed. Intersect their bounds after converting strict comparisons
                // to inclusive bounds at microsecond precision.
                if (">".equals(operator) || ">=".equals(operator)) {
                    if (">".equals(operator) && durationMicros == Long.MAX_VALUE) {
                        throw new IllegalArgumentException("duration > " + value + " matches no span");
                    }
                    final long min = ">".equals(operator) ? durationMicros + 1 : durationMicros;
                    if (params.getMinDuration() == null || min > params.getMinDuration()) {
                        params.setMinDuration(min);
                    }
                } else {
                    if ("<".equals(operator) && durationMicros == 0) {
                        throw new IllegalArgumentException("duration < 0 matches no span");
                    }
                    final long max = "<".equals(operator) ? durationMicros - 1 : durationMicros;
                    if (params.getMaxDuration() == null || max < params.getMaxDuration()) {
                        params.setMaxDuration(max);
                    }
                }
            } catch (IllegalExpressionException e) {
                throw new IllegalArgumentException(e.getMessage());
            }
            return visitChildren(ctx);
        }
        if (!"=".equals(operator)) {
            throw new IllegalArgumentException(
                "Unsupported operator " + operator + " on " + field + ": intrinsics support = only");
        }
        if ("name".equals(field)) {
            params.setSpanName(value);
        } else if (("status".equals(field) || "kind".equals(field)) && ALL.equals(value)) {
            // A Grafana variable set to All sends `*`; the handlers treat it as no filter on the other fields too.
            return visitChildren(ctx);
        } else if ("status".equals(field)) {
            String status = value.toLowerCase(Locale.ROOT);
            if (!STATUS_VALUES.contains(status)) {
                throw new IllegalArgumentException("Unsupported status value " + value + ": expected one of " + STATUS_VALUES);
            }
            params.setStatus(status);
        } else if ("kind".equals(field)) {
            String kind = value.toLowerCase(Locale.ROOT);
            if (!KIND_VALUES.contains(kind)) {
                throw new IllegalArgumentException("Unsupported kind value " + value + ": expected one of " + KIND_VALUES);
            }
            params.setKind(kind);
        } else {
            throw new IllegalArgumentException(
                "Unsupported intrinsic " + field + ": only name, status, kind and duration can be filtered");
        }

        return visitChildren(ctx);
    }

    @Override
    public TraceQLParseResult visitTrueExpr(TraceQLParser.TrueExprContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public TraceQLParseResult visitFalseExpr(TraceQLParser.FalseExprContext ctx) {
        throw new IllegalArgumentException("false matches no span");
    }

    @Override
    public TraceQLParseResult visitNotExpr(TraceQLParser.NotExprContext ctx) {
        throw new IllegalArgumentException("Negation (!) is not supported");
    }

    @Override
    public TraceQLParseResult visitAttributeExistsExpr(TraceQLParser.AttributeExistsExprContext ctx) {
        throw new IllegalArgumentException(
            "Attribute existence checks are not supported: compare " + extractAttributeName(ctx.attribute()) + " with =");
    }

    @Override
    public TraceQLParseResult visitSpansetAndExpr(TraceQLParser.SpansetAndExprContext ctx) {
        throw new IllegalArgumentException("Multiple spansets are not supported: put every condition in one {...}");
    }

    @Override
    public TraceQLParseResult visitSpansetOrExpr(TraceQLParser.SpansetOrExprContext ctx) {
        throw new IllegalArgumentException("Multiple spansets are not supported: || between {...} has no equivalent here");
    }

    /**
     * Extract attribute name from attribute context.
     */
    private String extractAttributeName(TraceQLParser.AttributeContext ctx) {
        if (ctx instanceof TraceQLParser.UnscopedAttributeContext) {
            TraceQLParser.UnscopedAttributeContext unscopedCtx = (TraceQLParser.UnscopedAttributeContext) ctx;
            // Extract the dotted identifier (e.g., service.name, http.status_code)
            return extractDottedIdentifier(unscopedCtx.dottedIdentifier());
        } else if (ctx instanceof TraceQLParser.ScopedAttributeContext) {
            TraceQLParser.ScopedAttributeContext scopedCtx = (TraceQLParser.ScopedAttributeContext) ctx;
            String scope = scopedCtx.scope().getText();
            String identifier = extractDottedIdentifier(scopedCtx.dottedIdentifier());
            return scope + Const.POINT + identifier;
        }
        return "";
    }

    /**
     * Extract dotted identifier string (e.g., service.name -> "service.name").
     */
    private String extractDottedIdentifier(TraceQLParser.DottedIdentifierContext ctx) {
        if (ctx == null) {
            return "";
        }
        // Join all IDENTIFIER tokens with dots
        return ctx.IDENTIFIER().stream()
            .map(ParseTree::getText)
            .collect(Collectors.joining(Const.POINT));
    }

    /**
     * Extract static value from static context.
     */
    private String extractStaticValue(TraceQLParser.StaticValueContext ctx) {
        if (ctx instanceof TraceQLParser.StringLiteralContext) {
            String text = ctx.getText();
            // Remove quotes
            return unescape(text.substring(1, text.length() - 1));
        } else if (ctx instanceof TraceQLParser.NumericLiteralContext) {
            return ctx.getText();
        } else if (ctx instanceof TraceQLParser.DurationLiteralContext) {
            return ctx.getText();
        } else if (ctx instanceof TraceQLParser.TrueLiteralContext) {
            return "true";
        } else if (ctx instanceof TraceQLParser.FalseLiteralContext) {
            return "false";
        }
        return ctx.getText();
    }

    /**
     * Resolve the escapes of a quoted string, as Tempo does. A backslash that starts no escape stays as written.
     */
    private static String unescape(String text) {
        if (text.indexOf('\\') < 0) {
            return text;
        }
        StringBuilder result = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\\') {
                result.append(c);
                continue;
            }
            // The lexer takes a backslash only together with the character after it.
            char escaped = text.charAt(++i);
            switch (escaped) {
                case '\\':
                case '"':
                case '\'':
                    result.append(escaped);
                    break;
                case 'n':
                    result.append('\n');
                    break;
                case 'r':
                    result.append('\r');
                    break;
                case 't':
                    result.append('\t');
                    break;
                default:
                    result.append(c).append(escaped);
                    break;
            }
        }
        return result.toString();
    }

    /**
     * Parse duration string to microseconds.
     *
     * @param duration Duration string (e.g., "100ms", "1s", "1m")
     * @return Duration in microseconds
     */
    public static long parseDuration(String duration) throws IllegalExpressionException {
        if (duration == null || duration.isEmpty()) {
            throw new IllegalExpressionException("Duration string cannot be null or empty");
        }

        final Matcher matcher = DURATION_PATTERN.matcher(duration);
        if (!matcher.matches()) {
            throw new IllegalExpressionException("Invalid duration: " + duration);
        }

        final String numPart = matcher.group(1);
        final String unitPart = matcher.group(2) == null ? "" : matcher.group(2);

        try {
            final BigDecimal value = new BigDecimal(numPart);
            final BigDecimal micros;

            switch (unitPart) {
                case "us":
                case "µs":
                    micros = value;
                    break;
                case "ms":
                    micros = value.multiply(MICROS_PER_MS);
                    break;
                case "s":
                    micros = value.multiply(MICROS_PER_SECOND);
                    break;
                case "m":
                    micros = value.multiply(MICROS_PER_MINUTE);
                    break;
                case "h":
                    micros = value.multiply(MICROS_PER_HOUR);
                    break;
                default:
                    // Assume microseconds if no unit
                    micros = value;
                    break;
            }
            if (micros.compareTo(MAX_DURATION_MICROS) > 0) {
                throw new IllegalExpressionException("Invalid duration: " + duration);
            }
            if (micros.compareTo(BigDecimal.ONE) < 0) {
                return 0L;
            }
            return micros.longValue();
        } catch (NumberFormatException e) {
            throw new IllegalExpressionException("Invalid duration: " + duration);
        }
    }

}
