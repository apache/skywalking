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

package org.apache.skywalking.oap.server.core.query.stream;

/**
 * Why a streamed result is complete.
 */
public enum QueryStreamCompletion {
    /**
     * Every matching row was returned.
     */
    EXHAUSTED,
    /**
     * The query returned as many rows as its limit, and there are more. A storage DAO makes that certain with a
     * {@link LimitedQueryStream}.
     */
    LIMIT_REACHED,
    /**
     * A stream that follows its source ends because the source did, such as a container that stopped.
     */
    SOURCE_ENDED,
    /**
     * A stream that follows its source ends because it has been open for as long as it may be.
     */
    TIME_LIMIT
}
