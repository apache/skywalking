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

package org.apache.skywalking.oap.query.graphql.resolver;

import graphql.schema.DataFetchingEnvironment;
import graphql.schema.DataFetchingFieldSelectionSet;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.query.AlarmQueryService;
import org.apache.skywalking.oap.server.core.query.EventQueryService;
import org.apache.skywalking.oap.server.core.query.input.AlarmQueryCondition;
import org.apache.skywalking.oap.server.core.query.mqe.MQEMetric;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValue;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValues;
import org.apache.skywalking.oap.server.core.query.type.AlarmMessage;
import org.apache.skywalking.oap.server.core.query.type.Alarms;
import org.apache.skywalking.oap.server.core.query.type.event.Event;
import org.apache.skywalking.oap.server.core.query.type.event.EventQueryCondition;
import org.apache.skywalking.oap.server.core.query.type.event.Events;
import org.apache.skywalking.oap.server.core.query.type.event.Source;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class AlarmQueryTest {
    private static final String CHECKOUT = IDManager.ServiceID.buildId("checkout", true);
    private static final String PAYMENT = IDManager.ServiceID.buildId("payment", true);
    private static final String CHECKOUT_POD = IDManager.ServiceInstanceID.buildId(CHECKOUT, "pod-1");
    private static final String PAYMENT_POD = IDManager.ServiceInstanceID.buildId(PAYMENT, "pod-1");
    private static final String CHECKOUT_ORDERS = IDManager.EndpointID.buildId(CHECKOUT, "POST /orders");
    private static final String CHECKOUT_CART = IDManager.EndpointID.buildId(CHECKOUT, "GET /cart");
    private static final String PAYMENT_PAY = IDManager.EndpointID.buildId(PAYMENT, "POST /pay");

    private final AlarmQueryService alarmQueryService = mock(AlarmQueryService.class);
    private final EventQueryService eventQueryService = mock(EventQueryService.class);
    private final DataFetchingEnvironment env = mock(DataFetchingEnvironment.class);
    private AlarmQuery alarmQuery;

    @BeforeEach
    public void setUp() throws Exception {
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(AlarmQueryService.class)).thenReturn(alarmQueryService);
        when(serviceHolder.getService(EventQueryService.class)).thenReturn(eventQueryService);

        final DataFetchingFieldSelectionSet selectionSet = mock(DataFetchingFieldSelectionSet.class);
        when(env.getSelectionSet()).thenReturn(selectionSet);
        when(selectionSet.contains("**/events/**")).thenReturn(true);

        storeEvents(
            event("checkout-upgrade", "checkout", null, null),
            event("payment-upgrade", "payment", "", ""),
            event("checkout-pod-start", "checkout", "pod-1", null),
            event("payment-pod-start", "payment", "pod-1", null)
        );
        alarmQuery = new AlarmQuery(moduleManager);
    }

    @Test
    public void endpointAlarmHasTheEventsOfItsService() throws Exception {
        assertEvents(DefaultScopeDefine.ENDPOINT, CHECKOUT_ORDERS, "", "checkout-upgrade");
    }

    /**
     * IAlarmQueryDAO#buildAlarmMessage turns an absent id1 into the text "null", which is not an endpoint ID.
     */
    @Test
    public void endpointAlarmWithoutId1IsNotParsedAsARelation() throws Exception {
        assertEvents(DefaultScopeDefine.ENDPOINT, CHECKOUT_ORDERS, "null", "checkout-upgrade");
    }

    /**
     * An endpoint ID and an instance ID of the same service are equal when their names are.
     */
    @Test
    public void endpointAlarmHasNoEventOfAnInstanceWithTheSameName() throws Exception {
        assertEvents(
            DefaultScopeDefine.ENDPOINT, IDManager.EndpointID.buildId(CHECKOUT, "pod-1"), "", "checkout-upgrade");
    }

    @Test
    public void endpointAlarmHasNoEventOfAnotherEndpoint() throws Exception {
        storeEvents(
            event("orders-changed", "checkout", null, "POST /orders"),
            event("cart-changed", "checkout", null, "GET /cart")
        );

        assertEvents(DefaultScopeDefine.ENDPOINT, CHECKOUT_ORDERS, "", "orders-changed");
    }

    @Test
    public void endpointRelationAlarmHasTheEventsOfBothServices() throws Exception {
        assertEvents(
            DefaultScopeDefine.ENDPOINT_RELATION, CHECKOUT_ORDERS, PAYMENT_PAY, "checkout-upgrade", "payment-upgrade");
    }

    @Test
    public void endpointRelationAlarmInOneServiceHasEachEventOnce() throws Exception {
        assertEvents(DefaultScopeDefine.ENDPOINT_RELATION, CHECKOUT_ORDERS, CHECKOUT_CART, "checkout-upgrade");
    }

    @Test
    public void concurrentAlarmFormattingProducesExactValues() throws Exception {
        final int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        final int valuesPerQuery = 100;
        final CyclicBarrier barrier = new CyclicBarrier(threads);
        final DataFetchingFieldSelectionSet noEvents = mock(DataFetchingFieldSelectionSet.class);
        when(noEvents.contains("**/events/**")).thenReturn(false);
        final DataFetchingEnvironment noEventEnv = mock(DataFetchingEnvironment.class);
        when(noEventEnv.getSelectionSet()).thenReturn(noEvents);

        final List<double[]> expectedInputs = new ArrayList<>(threads);
        final List<String[]> expectedFormatted = new ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
            final double[] inputs = new double[valuesPerQuery];
            final String[] formatted = new String[valuesPerQuery];
            final DecimalFormat fmt = new DecimalFormat();
            fmt.setGroupingUsed(false);
            for (int i = 0; i < valuesPerQuery; i++) {
                inputs[i] = (t + 1) * 1000.0 + i + (i * 0.125);
                formatted[i] = fmt.format(inputs[i]);
            }
            expectedInputs.add(inputs);
            expectedFormatted.add(formatted);
        }

        final List<CompletableFuture<Void>> futures = new ArrayList<>(threads);
        when(alarmQueryService.getAlarm(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            final String keyword = invocation.getArgument(1);
            final int idx = Integer.parseInt(keyword);
            final double[] inputs = expectedInputs.get(idx);
            final MQEValues mqeValues = new MQEValues();
            for (final double v : inputs) {
                final MQEValue mqeValue = new MQEValue();
                mqeValue.setDoubleValue(v);
                mqeValue.setEmptyValue(false);
                mqeValues.getValues().add(mqeValue);
            }
            final MQEMetric expr = new MQEMetric();
            expr.setResults(List.of(mqeValues));
            final AlarmMessage msg = new AlarmMessage();
            msg.getSnapshot().setMetrics(List.of(expr));
            barrier.await(5, TimeUnit.SECONDS);
            return new Alarms(List.of(msg));
        });

        for (int t = 0; t < threads; t++) {
            final int idx = t;
            final String[] expected = expectedFormatted.get(idx);
            futures.add(alarmQuery.getAlarm(null, null, String.valueOf(idx), null, null, noEventEnv)
                                  .thenAccept(alarms -> {
                                      final List<MQEValue> values = alarms.getMsgs().get(0)
                                                                          .getSnapshot().getMetrics().get(0)
                                                                          .getResults().get(0).getValues();
                                      assertEquals(expected.length, values.size());
                                      for (int i = 0; i < expected.length; i++) {
                                          assertEquals(expected[i], values.get(i).getValue());
                                      }
                                  }));
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get();
    }

    @Test
    public void serviceAndInstanceAlarmsHaveTheirOwnEvents() throws Exception {
        assertEvents(DefaultScopeDefine.SERVICE, CHECKOUT, "", "checkout-upgrade");
        assertEvents(DefaultScopeDefine.SERVICE_RELATION, CHECKOUT, PAYMENT, "checkout-upgrade", "payment-upgrade");
        assertEvents(DefaultScopeDefine.SERVICE_INSTANCE, CHECKOUT_POD, "", "checkout-pod-start");
        assertEvents(
            DefaultScopeDefine.SERVICE_INSTANCE_RELATION, CHECKOUT_POD, PAYMENT_POD,
            "checkout-pod-start", "payment-pod-start"
        );
    }

    private void assertEvents(final int scopeId, final String id, final String id1,
                              final String... expectedUuids) throws Exception {
        when(alarmQueryService.getAlarm(any(), any(), any(), any(), any())).thenReturn(alarmOf(scopeId, id, id1));
        when(alarmQueryService.queryAlarms(any())).thenReturn(alarmOf(scopeId, id, id1));

        assertEquals(
            List.of(expectedUuids), eventUuids(alarmQuery.getAlarm(null, null, null, null, null, env).get()));
        assertEquals(
            List.of(expectedUuids), eventUuids(alarmQuery.queryAlarms(new AlarmQueryCondition(), env).get()));
    }

    private static List<String> eventUuids(final Alarms alarms) {
        return alarms.getMsgs().get(0).getEvents().stream().map(Event::getUuid).collect(Collectors.toList());
    }

    private static Alarms alarmOf(final int scopeId, final String id, final String id1) {
        final AlarmMessage message = new AlarmMessage();
        message.setScopeId(scopeId);
        message.setId(id);
        message.setId1(id1);
        return new Alarms(List.of(message));
    }

    /**
     * Filters by service and instance as every IEventQueryDAO does, so an event the resolver doesn't ask for is absent.
     */
    private void storeEvents(final Event... events) throws Exception {
        when(eventQueryService.queryEvents(anyList())).thenAnswer(invocation -> {
            final List<EventQueryCondition> conditions = invocation.getArgument(0);
            return new Events(
                List.of(events)
                    .stream()
                    .filter(event -> conditions.stream().anyMatch(it -> matches(it.getSource(), event.getSource())))
                    .collect(Collectors.toList()));
        });
    }

    private static boolean matches(final Source condition, final Source source) {
        return condition.getService().equals(source.getService())
            && (condition.getServiceInstance() == null
            || condition.getServiceInstance().equals(source.getServiceInstance()));
    }

    private static Event event(final String uuid, final String service, final String instance, final String endpoint) {
        final Event event = new Event();
        event.setUuid(uuid);
        event.setSource(new Source(service, instance, endpoint));
        return event;
    }
}
