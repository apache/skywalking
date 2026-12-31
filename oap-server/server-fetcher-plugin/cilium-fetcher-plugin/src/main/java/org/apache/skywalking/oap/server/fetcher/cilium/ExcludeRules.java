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
import lombok.Data;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.ResourceUtils;
import org.yaml.snakeyaml.Yaml;

import java.io.FileReader;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

public class ExcludeRules {

    private final Set<String> namespaces;
    private final List<Labels> labels;

    public static ExcludeRules loadRules(final String path) throws IOException {
        try (FileReader r = new FileReader(ResourceUtils.getPath(path).toFile())) {
            final RuleYaml yaml = new Yaml().loadAs(r, RuleYaml.class);
            // the YAML of a file with only comments is null
            return new ExcludeRules(yaml == null ? new RuleYaml() : yaml);
        }
    }

    /**
     * check if the endpoint should be excluded
     */
    public boolean shouldExclude(Endpoint endpoint) {
        // if the namespace is in the exclude list, return true
        if (namespaces.contains(endpoint.getNamespace())) {
            return true;
        }
        // if the endpoint has no labels, return false
        if (endpoint.getLabelsCount() == 0) {
            return false;
        }
        return labels.stream().anyMatch(label -> label.isMatch(endpoint));
    }

    private ExcludeRules(RuleYaml yaml) {
        this.namespaces = yaml.getNamespaces() == null ? Set.of() : Set.copyOf(yaml.getNamespaces());
        this.labels = yaml.getLabels() == null ? List.of() : yaml.getLabels().stream()
            .filter(CollectionUtils::isNotEmpty)
            .map(Labels::new)
            .collect(Collectors.toList());
    }

    private static class Labels {
        private final List<String> labels;

        public Labels(Map<String, Object> labelMap) {
            this.labels = labelMap.entrySet().stream()
                .map(entry -> toCiliumLabel(entry.getKey(), entry.getValue()))
                .collect(Collectors.toList());
        }

        /**
         * validate if the endpoint matches all the labels
         */
        public boolean isMatch(Endpoint endpoint) {
            return endpoint.getLabelsList().containsAll(labels);
        }

        /**
         * Cilium sends a label as {@code key=value}, or as {@code key} when its value is empty.
         */
        private static String toCiliumLabel(String key, Object value) {
            final String text = Objects.toString(value, "");
            return text.isEmpty() ? key : key + "=" + text;
        }
    }

    @Data
    public static class RuleYaml {
        private List<String> namespaces;
        // YAML reads an unquoted true or 1 as a boolean or a number
        private List<Map<String, Object>> labels;
    }
}
