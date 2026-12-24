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

package org.apache.skywalking.oap.query.stream;

import lombok.Getter;
import lombok.Setter;
import org.apache.skywalking.oap.server.library.module.ModuleConfig;

@Getter
@Setter
public class QueryStreamConfig extends ModuleConfig {
    /**
     * Streams served at once that do not follow their source, all sources together. On a JDK before 25 each stream, also
     * one that follows, occupies a thread of the pool that the other query APIs on the same server use, so streams must
     * not be able to take them all.
     */
    private int maxConcurrentStreams = 50;
    /**
     * The longest a stream may take that does not follow its source, in seconds.
     */
    private int timeout = 60;
    /**
     * How often a stream that has no rows to send says that it is still working, in seconds.
     */
    private int progressInterval = 10;
    /**
     * Streams that follow their source served at once, besides {@link #maxConcurrentStreams}.
     */
    private int maxFollowStreams = 50;
    /**
     * The longest a stream may follow its source, in seconds.
     */
    private int maxFollowTime = 1800;
    /**
     * Whether Pod logs are served. It is the switch of the GraphQL on-demand Pod logs too, and off by default because
     * a log can hold secrets.
     */
    private boolean enableOnDemandPodLog = false;
}
