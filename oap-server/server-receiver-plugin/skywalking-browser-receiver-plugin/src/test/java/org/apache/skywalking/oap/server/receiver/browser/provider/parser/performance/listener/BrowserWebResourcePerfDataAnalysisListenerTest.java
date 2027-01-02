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

package org.apache.skywalking.oap.server.receiver.browser.provider.parser.performance.listener;

import org.apache.skywalking.apm.network.language.agent.v3.BrowserResourcePerfData;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataLabel;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataTable;
import org.apache.skywalking.oap.server.core.browser.source.BrowserAppResourcePerf;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.receiver.browser.provider.parser.performance.decorators.BrowserResourcePerfDataDecorator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

public class BrowserWebResourcePerfDataAnalysisListenerTest {
    @ParameterizedTest
    @CsvSource(delimiter = ' ', value = {
        "https://example.com/static/app.js?v=1.2&lang=en https://example.com/static/app.js?v=1.2&lang=en",
        "https://fonts.googleapis.com/css?family=Roboto|Open+Sans https://fonts.googleapis.com/css?family=Roboto%7COpen+Sans",
        "https://img.example.com/w_400,h_300/shoe.jpg https://img.example.com/w_400%2Ch_300/shoe.jpg",
        "https://img.example.com/shoe.jpg?size=400,w=2 https://img.example.com/shoe.jpg?size=400%2Cw=2"
    })
    public void urlIsStillOneLabelWhenReadFromTheStorage(String url, String label) {
        final BrowserAppResourcePerf source = parse(url);
        assertEquals(label, source.getName());

        final DataLabel stored = new DataLabel();
        stored.put("n", source.getName());
        final DataTable value = new DataTable();
        value.put(stored, 120L);
        value.put("{n=https://example.com/other.js}", 80L);

        final DataTable read = new DataTable(value.toStorageData());
        assertEquals(2, read.size());
        assertEquals(120L, read.get(stored.toString()));
        final DataLabel readLabel = new DataLabel();
        readLabel.put(stored.toString());
        assertEquals(stored, readLabel);
    }

    private static BrowserAppResourcePerf parse(String url) {
        final SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        final BrowserWebResourcePerfDataAnalysisListener listener = new BrowserWebResourcePerfDataAnalysisListener(
            sourceReceiver, new NamingControl(70, 70, 150, new EndpointNameGrouping()));
        final BrowserResourcePerfDataDecorator decorator = new BrowserResourcePerfDataDecorator(
            BrowserResourcePerfData.newBuilder()
                                   .setService("web-shop")
                                   .setServiceVersion("v1")
                                   .setPagePath("/product")
                                   .setName(url)
                                   .setDuration(120)
                                   .setSize(2048)
                                   .setProtocol("h2")
                                   .setResourceType("img")
                                   .build());
        decorator.setTime(1798848000000L);
        listener.parse(decorator);
        listener.build();
        final ArgumentCaptor<BrowserAppResourcePerf> source = ArgumentCaptor.forClass(BrowserAppResourcePerf.class);
        verify(sourceReceiver).receive(source.capture());
        return source.getValue();
    }
}
