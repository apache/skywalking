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

package org.apache.skywalking.oap.server.core.alarm.provider;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;
import org.apache.skywalking.mqe.rt.exception.IllegalExpressionException;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class AlarmRuleTest {
    @BeforeEach
    public void setUp() throws NoSuchFieldException, IllegalAccessException {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            "service_percent", "testColumn", Column.ValueDataType.COMMON_VALUE, 0,
            Scope.Service.getScopeId()
        );
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            "endpoint_percent", "testColumn", Column.ValueDataType.COMMON_VALUE, 0,
            Scope.Endpoint.getScopeId()
        );
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            "meter_status_code", "testColumn", Column.ValueDataType.LABELED_VALUE, 0,
            Scope.Service.getScopeId()
        );
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            "record", "testColumn", Column.ValueDataType.SAMPLED_RECORD, 0,
            Scope.Endpoint.getScopeId()
        );
        Field serviceField = DefaultScopeDefine.class.getDeclaredField("SERVICE_CATALOG");
        serviceField.setAccessible(true);
        Map<Integer, Boolean> serviceCatalog = (Map<Integer, Boolean>) serviceField.get(null);
        serviceCatalog.put(Scope.Service.getScopeId(), true);
        Field endpointField = DefaultScopeDefine.class.getDeclaredField("ENDPOINT_CATALOG");
        endpointField.setAccessible(true);
        Map<Integer, Boolean> endpointCatalog = (Map<Integer, Boolean>) endpointField.get(null);
        endpointCatalog.put(Scope.Endpoint.getScopeId(), true);
    }

    @Test
    public void testExpressionVerify() throws IllegalExpressionException {
        AlarmRule rule = new AlarmRule(null);
        //normal common metric
        rule.setExpression("sum(service_percent < 85) >= 3");
        //normal labeled metric
        //4xx + 5xx > 10
        rule.setExpression("sum(aggregate_labels(meter_status_code{_='4xx,5xx'},sum) > 10) > 3");
        rule.setExpression("sum(aggregate_labels(meter_status_code,sum) > 10) > 3");
        //4xx or 5xx > 10
        rule.setExpression("sum(meter_status_code{_='4xx,5xx'} > 10) >= 3");
        rule.setExpression("sum(meter_status_code > 10) >= 3");
        //illegal expression
        Assertions.assertThrows(IllegalExpressionException.class, () -> {
            rule.setExpression("what? sum(service_percent < 85) >= 3");
        });

        //not exist metric
        Assertions.assertEquals(
            "Expression: sum(service_percent111 < 85) >= 3 error: Metric: [service_percent111] does not exist.",
            Assertions.assertThrows(IllegalExpressionException.class, () -> {
                rule.setExpression("sum(service_percent111 < 85) >= 3");
            }).getMessage()
        );

        //root operation is not a Compare Operation
        Assertions.assertEquals(
            "Expression: sum(service_percent < 85) + 3 root operation is not a Compare Operation.",
            Assertions.assertThrows(IllegalExpressionException.class, () -> {
                rule.setExpression("sum(service_percent < 85) + 3");
            }).getMessage()
        );

        //not a SINGLE_VALUE result expression
        Assertions.assertEquals(
            "Expression: service_percent < 85 is not a SINGLE_VALUE result expression.",
            Assertions.assertThrows(IllegalExpressionException.class, () -> {
                rule.setExpression("service_percent < 85");
            }).getMessage()
        );

        //not a common or labeled metric
        Assertions.assertEquals(
            "Expression: sum(record < 85) > 1 error: Metric does not supported in alarm, metric: [record] is not a common or labeled metric.",
            Assertions.assertThrows(IllegalExpressionException.class, () -> {
                rule.setExpression("sum(record < 85) > 1");
            }).getMessage()
        );

        //metrics in expression must have the same scope level
        Assertions.assertTrue(Assertions.assertThrows(IllegalExpressionException.class, () -> {
            rule.setExpression("sum(service_percent > endpoint_percent) >= 1");
        }).getMessage().contains("The metrics in expression: sum(service_percent > endpoint_percent) >= 1 must have the same scope level, but got:"));

        //trend expression
        rule.setExpression("sum((increase(service_percent,5) + increase(service_percent,2)) > 0) >= 1");
        Assertions.assertEquals(5, rule.getMaxTrendRange());
    }

    @Test
    public void testTextAfterExpression() {
        for (String expression : new String[] {
            "sum(service_percent < 85) >= 3 and sum(service_percent < 50) >= 3",
            "sum(service_percent < 85) >= 3 sum(service_percent < 50) >= 3",
            "sum(service_percent < 85) >= 3)"}) {
            Assertions.assertTrue(Assertions.assertThrows(IllegalExpressionException.class, () -> {
                new AlarmRule(null).setExpression(expression);
            }).getMessage().startsWith("Expression: " + expression + " error: "));
        }
    }

    @Test
    public void testTopNIsNotSupported() {
        for (String expression : new String[] {
            "avg(top_n(service_percent, 10, des)) > 1",
            "avg(top_n(meter_status_code, 10, des)) > 1",
            "avg(top_n_of(top_n(service_percent, 10, des), top_n(service_percent, 10, des), 10, des)) > 1",
            "is_present(top_n(service_percent, 10, des), service_percent) == 1",
            "view_as_seq(avg(service_percent), avg(top_n(service_percent, 10, des))) > 1"}) {
            Assertions.assertEquals(
                "Expression: " + expression + " error: Unsupported operation: [top_n] in alarm expression.",
                Assertions.assertThrows(IllegalExpressionException.class, () -> {
                    new AlarmRule(null).setExpression(expression);
                }).getMessage()
            );
        }
    }

    @Test
    public void testRootOperation() throws IllegalExpressionException {
        // the root is sum(), not the bool operation in it
        String expression = "sum(service_percent > 1 && service_percent < 9)";
        Assertions.assertEquals(
            "Expression: " + expression + " root operation is not a Compare Operation.",
            Assertions.assertThrows(IllegalExpressionException.class, () -> {
                new AlarmRule(null).setExpression(expression);
            }).getMessage()
        );
        AlarmRule rule = new AlarmRule(null);
        rule.setExpression(expression + " >= 1");
        rule.setExpression("(avg(service_percent) > 1)");
        rule.setExpression("((avg(service_percent) > 1) && (avg(service_percent) < 9))");
    }

    @Test
    public void testLogicalOperationIncludesAllMetrics() throws IllegalExpressionException {
        AlarmRule rule = new AlarmRule(null);
        rule.setExpression(
            "view_as_seq(sum(service_percent), sum(not_exist), sum(increase(meter_status_code, 5))) > 1");
        Assertions.assertEquals(Set.of("service_percent", "meter_status_code"), rule.getIncludeMetrics());
        Assertions.assertEquals(5, rule.getMaxTrendRange());
        // the first operand has an error, which is_present() takes as no data
        rule.setExpression("is_present(aggregate_labels(service_percent, sum) + rate(meter_status_code, 3)) == 1");
        Assertions.assertEquals(Set.of("service_percent", "meter_status_code"), rule.getIncludeMetrics());
        Assertions.assertEquals(3, rule.getMaxTrendRange());
        Assertions.assertThrows(IllegalExpressionException.class, () -> {
            rule.setExpression("view_as_seq(sum(service_percent), sum(endpoint_percent)) > 1");
        });
    }

    @Test
    public void testTrendWithMetric() throws IllegalExpressionException {
        AlarmRule rule = new AlarmRule(null);
        for (String metric : new String[] {"service_percent", "meter_status_code"}) {
            rule.setExpression("sum(increase(" + metric + ",2) > " + metric + ") >= 1");
            rule.setExpression("sum(" + metric + " / rate(" + metric + ",2) > 1 && " + metric + " > 1) >= 1");
            Assertions.assertEquals(2, rule.getMaxTrendRange());
        }
    }
}
