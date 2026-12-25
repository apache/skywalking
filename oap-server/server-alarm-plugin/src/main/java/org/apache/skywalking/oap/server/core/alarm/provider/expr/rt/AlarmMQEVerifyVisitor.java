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

package org.apache.skywalking.oap.server.core.alarm.provider.expr.rt;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.Trees;
import org.apache.skywalking.mqe.rt.MQEVisitorBase;
import org.apache.skywalking.mqe.rt.grammar.MQEParser;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResult;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResultType;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValue;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValues;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.oap.server.library.module.ModuleManager;

/**
 * Used for verify the alarm expression and get the metrics name when read the alarm rules.
 */
@Getter
@Slf4j
public class AlarmMQEVerifyVisitor extends MQEVisitorBase {
    private final Set<String> includeMetrics = new HashSet<>();
    private int maxTrendRange = 0;

    public AlarmMQEVerifyVisitor(final ModuleManager moduleManager, final ParseTree expression) {
        super(moduleManager, Step.MINUTE);
        collectMetrics(expression);
    }

    /**
     * Collect the metrics and the max trend range of the whole expression from the syntax tree. The visit of the mock
     * values can leave some out, as a logical operation stops at the first value and other operations at an error.
     */
    private void collectMetrics(ParseTree expression) {
        Trees.findAllRuleNodes(expression, MQEParser.RULE_metricName).forEach(metricName -> {
            if (ValueColumnMetadata.INSTANCE.readValueColumnDefinition(metricName.getText()).isPresent()) {
                includeMetrics.add(metricName.getText());
            }
        });
        Trees.findAllRuleNodes(expression, MQEParser.RULE_trend).forEach(trend -> {
            MQEParser.TrendOPContext trendOP = (MQEParser.TrendOPContext) trend.getParent();
            maxTrendRange = Math.max(maxTrendRange, Integer.parseInt(trendOP.INTEGER().getText()));
        });
    }

    @Override
    public ExpressionResult visitMetric(MQEParser.MetricContext ctx) {
        ExpressionResult result = new ExpressionResult();
        String metricName = ctx.metricName().getText();
        Optional<ValueColumnMetadata.ValueColumn> valueColumn = ValueColumnMetadata.INSTANCE.readValueColumnDefinition(
            metricName);
        if (valueColumn.isEmpty()) {
            result.setType(ExpressionResultType.UNKNOWN);
            result.setError("Metric: [" + metricName + "] does not exist.");
            return result;
        }

        Column.ValueDataType dataType = valueColumn.get().getDataType();

        MQEValues mockMqeValues = new MQEValues();
        mockMqeValues.setValues(mockEmptyValues());
        result.getResults().add(mockMqeValues);
        result.setType(ExpressionResultType.TIME_SERIES_VALUES);
        if (dataType == Column.ValueDataType.COMMON_VALUE) {
            return result;
        } else if (dataType == Column.ValueDataType.LABELED_VALUE) {
            result.setLabeledResult(true);
            return result;
        } else {
            result.setType(ExpressionResultType.UNKNOWN);
            result.setError("Metric does not supported in alarm, metric: [" + metricName + "] is not a common or labeled metric.");
            return result;
        }
    }

    @Override
    public ExpressionResult visitTrendOP(MQEParser.TrendOPContext ctx) {
        int trendRange = Integer.parseInt(ctx.INTEGER().getText());
        if (trendRange < 1) {
            ExpressionResult result = new ExpressionResult();
            result.setType(ExpressionResultType.UNKNOWN);
            result.setError("The trend range must be greater than 0.");
            return result;
        }
        ExpressionResult result = super.visitTrendOP(ctx);
        // The trend takes away the only mock value, add it back to have as many values as the other metrics
        result.getResults().forEach(mqeValues -> mqeValues.setValues(mockEmptyValues()));
        return result;
    }

    private List<MQEValue> mockEmptyValues() {
        MQEValue mqeValue = new MQEValue();
        mqeValue.setEmptyValue(true);
        List<MQEValue> mqeValues = new ArrayList<>();
        mqeValues.add(mqeValue);
        return mqeValues;
    }
}
