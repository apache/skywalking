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

package org.apache.skywalking.library.banyandb.v1.client.grpc;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.MethodDescriptor;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.library.banyandb.v1.client.Options;

/**
 * Limits every unary call that has no deadline of its own to {@link Options#getDeadline()}. Without a limit, a server
 * that keeps the connection open but doesn't answer blocks the calling thread for good.
 *
 * <p>A stream isn't limited here, because only its caller knows how long it may take.
 */
@RequiredArgsConstructor
public class DeadlineInterceptor implements ClientInterceptor {
    private final Options options;

    @Override
    public <REQ_T, RESP_T> ClientCall<REQ_T, RESP_T> interceptCall(final MethodDescriptor<REQ_T, RESP_T> method,
                                                                   final CallOptions callOptions,
                                                                   final Channel next) {
        if (method.getType() != MethodDescriptor.MethodType.UNARY || callOptions.getDeadline() != null) {
            return next.newCall(method, callOptions);
        }
        return next.newCall(method, callOptions.withDeadlineAfter(options.getDeadline(), TimeUnit.SECONDS));
    }
}
