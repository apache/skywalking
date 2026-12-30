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

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import java.lang.reflect.Field;
import org.apache.skywalking.library.kubernetes.SharedKubernetesClient;
import org.apache.skywalking.oap.server.core.query.input.OndemandLogQueryCondition;
import org.apache.skywalking.oap.server.core.query.type.Logs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class OndemandLogQueryTest {
    private final KubernetesClient client = mock(KubernetesClient.class);
    private Field clientField;
    private Object sharedClient;

    @BeforeEach
    public void replaceSharedClient() throws Exception {
        clientField = SharedKubernetesClient.class.getDeclaredField("client");
        clientField.setAccessible(true);
        sharedClient = clientField.get(SharedKubernetesClient.INSTANCE);
        clientField.set(SharedKubernetesClient.INSTANCE, client);
    }

    @AfterEach
    public void restoreSharedClient() throws Exception {
        clientField.set(SharedKubernetesClient.INSTANCE, sharedClient);
    }

    /**
     * The instance of a deleted Pod can still be queried.
     */
    @Test
    @SuppressWarnings("unchecked")
    public void namesTheReasonWhenThePodIsDeleted() {
        final MixedOperation<Pod, PodList, PodResource> pods = mock(MixedOperation.class);
        final NonNamespaceOperation<Pod, PodList, PodResource> podsOfNamespace = mock(NonNamespaceOperation.class);
        final PodResource deletedPod = mock(PodResource.class);
        when(client.pods()).thenReturn(pods);
        when(pods.inNamespace("default")).thenReturn(podsOfNamespace);
        when(podsOfNamespace.withName("checkout-0")).thenReturn(deletedPod);
        when(deletedPod.get()).thenReturn(null);
        final OndemandLogQuery query = new OndemandLogQuery(null);

        final Logs logs = query.ondemandPodLogs("default", "checkout-0", new OndemandLogQueryCondition());

        assertEquals("No pod can be found", logs.getErrorReason());
        assertTrue(logs.getLogs().isEmpty());
        assertEquals("No pod can be found", query.listContainers("default", "checkout-0").getErrorReason());
    }
}
