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

package org.apache.skywalking.oap.query.stream.handler;

import org.apache.skywalking.oap.server.core.UnexpectedException;
import org.apache.skywalking.oap.server.core.query.input.Duration;

final class DurationValidator {
    private DurationValidator() {
    }

    /**
     * @param field    the name of the duration in the condition
     * @param duration the duration, not null
     * @throws BadStreamRequestException if it does not describe a time range
     */
    static void validate(final String field, final Duration duration) throws BadStreamRequestException {
        if (duration.getStart() == null || duration.getEnd() == null || duration.getStep() == null) {
            throw new BadStreamRequestException("condition." + field + " needs start, end and step");
        }
        try {
            // The end timestamp is that of the step after the end.
            if (duration.getStartTimestamp() >= duration.getEndTimestamp()) {
                throw new BadStreamRequestException("condition." + field + " ends before it starts");
            }
        } catch (IllegalArgumentException | UnexpectedException e) {
            throw new BadStreamRequestException("condition." + field + " is not valid: " + e.getMessage());
        }
    }
}
