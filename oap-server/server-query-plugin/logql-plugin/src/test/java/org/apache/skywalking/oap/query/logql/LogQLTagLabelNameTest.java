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

package org.apache.skywalking.oap.query.logql;

import java.util.Map;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.apache.skywalking.logql.rt.grammar.LogQLLexer;
import org.apache.skywalking.logql.rt.grammar.LogQLParser;
import org.apache.skywalking.oap.query.logql.rt.LogQLExprVisitor;
import org.apache.skywalking.oap.query.logql.rt.exception.ParseErrorListener;
import org.apache.skywalking.oap.query.logql.rt.result.LogQLParseResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;

/**
 * The labels API lists the log tag keys, and a tag key is used as a label of the stream selector. Tag keys have dots
 * and hyphens, as the default searchable {@code http.status_code} does.
 */
public class LogQLTagLabelNameTest {
    @Test
    public void tagKeyWithDotsIsALabel() {
        final LogQLParseResult result = parse("{service=\"shop\", level=\"ERROR\", http.status_code=\"500\"}");

        assertEquals(Map.of("service", "shop", "level", "ERROR", "http.status_code", "500"), result.getLabelMap());
    }

    @Test
    public void tagKeyWithHyphensIsALabel() {
        final LogQLParseResult result = parse("{x-request-id=\"abc\"} |= `timeout`");

        assertEquals(Map.of("x-request-id", "abc"), result.getLabelMap());
        assertEquals("timeout", result.getKeywordsOfContent().get(0));
    }

    @Test
    public void labelNameStillNeedsAValue() {
        assertThrowsExactly(ParseCancellationException.class, () -> parse("{http.status_code}"));
        assertThrowsExactly(ParseCancellationException.class, () -> parse("{http.status_code=500}"));
    }

    private static LogQLParseResult parse(final String expression) {
        final LogQLLexer lexer = new LogQLLexer(CharStreams.fromString(expression));
        lexer.addErrorListener(new ParseErrorListener());
        final LogQLParser parser = new LogQLParser(new CommonTokenStream(lexer));
        parser.addErrorListener(new ParseErrorListener());
        return new LogQLExprVisitor().visit(parser.root());
    }
}
