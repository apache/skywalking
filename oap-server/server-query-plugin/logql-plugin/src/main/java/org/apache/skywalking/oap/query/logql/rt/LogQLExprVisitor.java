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

package org.apache.skywalking.oap.query.logql.rt;

import java.util.Map;
import java.util.Objects;
import org.apache.skywalking.logql.rt.grammar.LogQLParser;
import org.apache.skywalking.logql.rt.grammar.LogQLParserBaseVisitor;
import org.apache.skywalking.oap.query.logql.rt.result.LogQLParseResult;
import org.apache.skywalking.oap.server.library.util.StringUtil;

public class LogQLExprVisitor extends LogQLParserBaseVisitor<LogQLParseResult> {

    private static final String ALL_VALUE = "*";

    @Override
    public LogQLParseResult visitRoot(final LogQLParser.RootContext ctx) {
        LogQLParseResult result = visit(ctx.streamSelector());
        if (ctx.lineFilterList() != null) {
            LogQLParseResult filterResult = visit(ctx.lineFilterList());
            result.setKeywordsOfContent(filterResult.getKeywordsOfContent());
            result.setExcludingKeywordsOfContent(filterResult.getExcludingKeywordsOfContent());
        }
        return result;
    }

    @Override
    public LogQLParseResult visitStreamSelector(final LogQLParser.StreamSelectorContext ctx) {
        LogQLParseResult result = new LogQLParseResult();
        Map<String, String> labelMap = result.getLabelMap();
        if (ctx.labelList() != null) {
            for (LogQLParser.LabelContext labelCtx : ctx.labelList().label()) {
                String labelName = labelCtx.labelName().getText();
                String labelValueTrim = unquote(labelCtx.labelValue().getText());
                // filter blank value or * to support service_instance & endpoint All query in Grafana
                if (StringUtil.isBlank(labelValueTrim) || Objects.equals(ALL_VALUE, labelValueTrim)) {
                    continue;
                }

                labelMap.put(labelName, labelValueTrim);
            }
        }
        return result;
    }

    @Override
    public LogQLParseResult visitLineFilterList(final LogQLParser.LineFilterListContext ctx) {
        LogQLParseResult filterResult = new LogQLParseResult();
        for (final LogQLParser.LineFilterContext lineFilterContext : ctx.lineFilter()) {
            String filterValueTrim = unquote(lineFilterContext.filterValue().getText());
            if (StringUtil.isEmpty(filterValueTrim)) {
                continue;
            }

            if (lineFilterContext.operator().getStart().getType() == LogQLParser.CONTAINS) {
                filterResult.getKeywordsOfContent().add(filterValueTrim);
            }
            if (lineFilterContext.operator().getStart().getType() == LogQLParser.NOT_CONTAINS) {
                filterResult.getExcludingKeywordsOfContent().add(filterValueTrim);
            }
        }
        return filterResult;
    }

    /**
     * Remove the quotes and resolve the escapes, as Loki does. A value in backticks has no escapes.
     * A backslash that starts no escape stays as written.
     */
    private static String unquote(final String literal) {
        String text = literal.substring(1, literal.length() - 1);
        if (literal.charAt(0) == '`' || text.indexOf('\\') < 0) {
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
}
