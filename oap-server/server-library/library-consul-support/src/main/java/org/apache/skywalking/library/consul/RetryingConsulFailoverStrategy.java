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

package org.apache.skywalking.library.consul;

import com.google.common.net.HostAndPort;
import java.util.Collection;
import java.util.Optional;
import okhttp3.Request;
import okhttp3.Response;
import org.kiwiproject.consul.util.failover.strategy.BlacklistingConsulFailoverStrategy;

/**
 * Uses the next Consul server when one fails, and tries a failed server again after a timeout, also when all servers
 * have failed.
 * <p>
 * The strategy of the Consul client refuses every request once all servers have failed, and never looks at the timeout
 * again, so the client stays without a server until OAP restarts. This is fixed in consul-client 1.4.3, which needs
 * Java 17, see <a href="https://github.com/kiwiproject/consul-client/issues/388">the issue of the client</a>. Remove
 * this class when OAP can use that version.
 * <p>
 * Every access to the failed servers has to be synchronized. The search for the next server throws a
 * NullPointerException when another request ends the timeout of the same server at that moment, and all watchers of the
 * dynamic configuration retry at the same time.
 */
public class RetryingConsulFailoverStrategy extends BlacklistingConsulFailoverStrategy {

    /**
     * @param servers       all servers, at least one
     * @param timeoutMillis how long a failed server isn't used
     */
    public RetryingConsulFailoverStrategy(final Collection<HostAndPort> servers, final long timeoutMillis) {
        super(servers, timeoutMillis);
    }

    @Override
    public synchronized Optional<Request> computeNextStage(final Request previousRequest,
                                                           final Response previousResponse) {
        return super.computeNextStage(previousRequest, previousResponse);
    }

    @Override
    public synchronized boolean isRequestViable(final Request request) {
        // Only the search for the next server compares the time of a failure with the timeout.
        return super.isRequestViable(request) || computeNextStage(request, null).isPresent();
    }

    @Override
    public synchronized void markRequestFailed(final Request request) {
        super.markRequestFailed(request);
    }
}
