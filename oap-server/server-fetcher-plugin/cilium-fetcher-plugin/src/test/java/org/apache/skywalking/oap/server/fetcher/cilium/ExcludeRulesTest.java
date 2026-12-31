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

package org.apache.skywalking.oap.server.fetcher.cilium;

import io.cilium.api.flow.Endpoint;
import java.io.IOException;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ExcludeRulesTest {

    @Test
    public void excludesTheEndpointsOfANamespace() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/rules.yaml");

        assertTrue(rules.shouldExclude(endpoint("kube-system")));
        assertTrue(rules.shouldExclude(endpoint("kube-system", "k8s:app=shop")));
        assertFalse(rules.shouldExclude(endpoint("default")));
        assertFalse(rules.shouldExclude(endpoint("default", "k8s:app=shop")));
    }

    /**
     * Hubble sends the labels sorted, so the longer key comes first.
     */
    @Test
    public void findsALabelBehindOneWithALongerKey() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/rules.yaml");

        assertTrue(rules.shouldExclude(endpoint("default", "k8s:app.kubernetes.io/name=shop", "k8s:app=gateway")));
    }

    @Test
    public void ignoresALabelThatOnlyStartsWithTheKey() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/rules.yaml");

        assertFalse(rules.shouldExclude(endpoint("default", "k8s:app-gateway")));
        assertFalse(rules.shouldExclude(endpoint("default", "k8s:app.kubernetes.io/name=gateway")));
    }

    @Test
    public void needsAllTheLabelsOfAnItem() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/rules.yaml");

        assertTrue(rules.shouldExclude(endpoint("default", "k8s:app=web", "k8s:tier=front")));
        assertFalse(rules.shouldExclude(endpoint("default", "k8s:app=web")));
        assertFalse(rules.shouldExclude(endpoint("default", "k8s:app=web", "k8s:tier=back")));
    }

    @Test
    public void matchesAnUnquotedAndAnEmptyValue() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/rules.yaml");

        assertTrue(rules.shouldExclude(endpoint("default", "k8s:internal=true")));
        assertFalse(rules.shouldExclude(endpoint("default", "k8s:internal=false")));
        assertTrue(rules.shouldExclude(endpoint("default", "k8s:batch")));
        assertFalse(rules.shouldExclude(endpoint("default", "k8s:batch=nightly")));
    }

    @Test
    public void ignoresAnEmptyItem() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/rules.yaml");

        assertFalse(rules.shouldExclude(endpoint("default", "k8s:tier=front")));
    }

    @Test
    public void loadsAFileWithoutLabels() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/only-namespaces.yaml");

        assertTrue(rules.shouldExclude(endpoint("kube-system", "k8s:app=gateway")));
        assertFalse(rules.shouldExclude(endpoint("default", "k8s:app=gateway")));
    }

    @Test
    public void loadsAFileWithoutNamespaces() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/only-labels.yaml");

        assertTrue(rules.shouldExclude(endpoint("kube-system", "k8s:app=gateway")));
        assertFalse(rules.shouldExclude(endpoint("kube-system", "k8s:app=shop")));
    }

    @Test
    public void loadsAFileWithoutRules() throws IOException {
        final ExcludeRules rules = ExcludeRules.loadRules("exclude-rules/no-rules.yaml");

        assertFalse(rules.shouldExclude(endpoint("kube-system", "k8s:app=gateway")));
    }

    private static Endpoint endpoint(final String namespace, final String... labels) {
        return Endpoint.newBuilder().setNamespace(namespace).addAllLabels(Arrays.asList(labels)).build();
    }
}
