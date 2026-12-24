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

package org.apache.skywalking.library.kubernetes;

import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;

/**
 * The client for responses that stay open and are read only as fast as someone else takes them, such as Pod logs.
 *
 * <p>{@link SharedKubernetesClient} sends its requests over one HTTP/2 connection. The JDK buffers 16 MiB for each
 * response there that is not read, and a few of them use up the window of the connection. No other response arrives on it
 * then, and the timeout of a request does not help, because it ends with the response headers. This client uses HTTP/1.1,
 * so that each response has a connection of its own. It does not retry a request either, because its caller waits for the
 * answer.
 */
public enum StreamingKubernetesClient {
    INSTANCE;

    private KubernetesClient client;

    /**
     * @return the client, created by the first call; a call that fails, such as for a certificate that cannot be read,
     * leaves it to the next one
     */
    public synchronized KubernetesClient get() {
        if (client == null) {
            client = new KubernetesClientBuilder()
                .withConfig(new ConfigBuilder().withHttp2Disable(true).withRequestRetryBackoffLimit(0).build())
                .withHttpClientFactory(new KubernetesHttpClientFactory())
                .build();
            Runtime.getRuntime().addShutdownHook(
                new Thread(client::close, "K8sStreamingClient-shutdown"));
        }
        return client;
    }
}
