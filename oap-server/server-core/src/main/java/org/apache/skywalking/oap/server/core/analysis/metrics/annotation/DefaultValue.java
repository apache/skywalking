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

package org.apache.skywalking.oap.server.core.analysis.metrics.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * An optional argument, such as the most labels a metric keeps. It configures the metric, so a script gives it as a
 * literal: a value read from each event would differ between the events merged into one metric.
 */
/**
 * An optional argument of a metrics function, which configures the metric and is a literal in the OAL script.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface DefaultValue {
    /**
     * @return the argument when the OAL script leaves it out
     */
    String value();

    /**
     * Only the instances made for a source pass the entrance method. The ones made to roll a metric up to hour and day,
     * to read it from the storage, or to receive it from another OAP node get the argument through this setter.
     *
     * @return the name of the setter which the constructor of the generated metrics class calls with the argument, empty
     * if only the entrance method needs it
     */
    String setter() default "";
}
