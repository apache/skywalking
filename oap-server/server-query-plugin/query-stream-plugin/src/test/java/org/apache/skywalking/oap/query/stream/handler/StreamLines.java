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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.linecorp.armeria.common.HttpData;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The lines of a response as they arrive.
 */
class StreamLines implements Subscriber<HttpData> {
    private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
    private final ByteArrayOutputStream unfinished = new ByteArrayOutputStream();
    private final long demand;
    private volatile Subscription subscription;
    private volatile boolean ended;

    StreamLines(final long demand) {
        this.demand = demand;
    }

    JsonObject next() throws InterruptedException {
        final String line = lines.poll(10, TimeUnit.SECONDS);
        assertNotNull(line, "no line within 10 seconds");
        return JsonParser.parseString(line).getAsJsonObject();
    }

    void cancel() {
        subscription.cancel();
    }

    /**
     * @return true when the response has ended, in whatever way
     */
    boolean hasEnded() {
        return ended;
    }

    @Override
    public void onSubscribe(final Subscription s) {
        subscription = s;
        s.request(demand);
    }

    @Override
    public void onNext(final HttpData data) {
        for (final byte b : data.array()) {
            if (b == '\n') {
                lines.add(unfinished.toString(StandardCharsets.UTF_8));
                unfinished.reset();
            } else {
                unfinished.write(b);
            }
        }
    }

    @Override
    public void onError(final Throwable t) {
        ended = true;
    }

    @Override
    public void onComplete() {
        ended = true;
    }
}
