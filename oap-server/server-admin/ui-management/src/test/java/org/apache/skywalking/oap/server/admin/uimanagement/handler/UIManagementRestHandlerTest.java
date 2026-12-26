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

package org.apache.skywalking.oap.server.admin.uimanagement.handler;

import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.util.SafeCloseable;
import com.linecorp.armeria.common.util.TimeoutMode;
import com.linecorp.armeria.server.RequestTimeoutException;
import com.linecorp.armeria.server.ServiceRequestContext;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.management.ui.template.UITemplateManagementService;
import org.apache.skywalking.oap.server.core.query.input.DashboardSetting;
import org.apache.skywalking.oap.server.core.query.type.TemplateChangeStatus;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class UIManagementRestHandlerTest {

    @Test
    void queuedWritesAreSkippedWhenTheRequestWasCancelled() throws Exception {
        final UITemplateManagementService templateService = Mockito.mock(UITemplateManagementService.class);
        final UIManagementRestHandler handler = handlerWith(templateService);
        final DashboardSetting setting = templateSetting();

        final ServiceRequestContext ctx = ServiceRequestContext.builder(
            HttpRequest.of(HttpMethod.POST, "/ui-management/templates"))
            .requestStartTime(System.nanoTime(), TimeUnit.MILLISECONDS.toMicros(System.currentTimeMillis()))
            .build();
        ctx.cancel();
        try (SafeCloseable ignored = ctx.push()) {
            assertTimedOut(handler.addTemplate(setting));
            assertTimedOut(handler.changeTemplate(setting));
            assertTimedOut(handler.disableTemplate("template-1"));
        }

        Mockito.verify(templateService, Mockito.never()).addTemplate(Mockito.any());
        Mockito.verify(templateService, Mockito.never()).changeTemplate(Mockito.any());
        Mockito.verify(templateService, Mockito.never()).disableTemplate(Mockito.anyString());
    }

    @Test
    void queuedWritesAreSkippedWhenTheRequestDeadlinePassed() throws Exception {
        final UITemplateManagementService templateService = Mockito.mock(UITemplateManagementService.class);
        final UIManagementRestHandler handler = handlerWith(templateService);
        final DashboardSetting setting = templateSetting();

        assertTimedOutAfterDeadline(HttpMethod.POST, "/ui-management/templates", () -> handler.addTemplate(setting));
        assertTimedOutAfterDeadline(HttpMethod.PUT, "/ui-management/templates", () -> handler.changeTemplate(setting));
        assertTimedOutAfterDeadline(HttpMethod.POST, "/ui-management/templates/template-1/disable",
                                    () -> handler.disableTemplate("template-1"));

        Mockito.verify(templateService, Mockito.never()).addTemplate(Mockito.any());
        Mockito.verify(templateService, Mockito.never()).changeTemplate(Mockito.any());
        Mockito.verify(templateService, Mockito.never()).disableTemplate(Mockito.anyString());
    }

    @Test
    void activeWritesProceedWithinTheRequestDeadline() throws Exception {
        final UITemplateManagementService templateService = Mockito.mock(UITemplateManagementService.class);
        final TemplateChangeStatus ok = TemplateChangeStatus.builder().id("template-1").status(true).build();
        Mockito.when(templateService.addTemplate(Mockito.any())).thenReturn(ok);
        Mockito.when(templateService.changeTemplate(Mockito.any())).thenReturn(ok);
        Mockito.when(templateService.disableTemplate("template-1")).thenReturn(ok);
        final UIManagementRestHandler handler = handlerWith(templateService);
        final DashboardSetting setting = templateSetting();

        final ServiceRequestContext ctx = ServiceRequestContext.builder(
            HttpRequest.of(HttpMethod.POST, "/ui-management/templates"))
            .requestStartTime(System.nanoTime(), TimeUnit.MILLISECONDS.toMicros(System.currentTimeMillis()))
            .build();
        ctx.setRequestTimeoutMillis(TimeoutMode.SET_FROM_START, 10_000L);
        try (SafeCloseable ignored = ctx.push()) {
            Assertions.assertEquals(HttpStatus.OK, handler.addTemplate(setting).aggregate().join().status());
            Assertions.assertEquals(HttpStatus.OK, handler.changeTemplate(setting).aggregate().join().status());
            Assertions.assertEquals(HttpStatus.OK, handler.disableTemplate("template-1").aggregate().join().status());
        }

        Mockito.verify(templateService).addTemplate(setting);
        Mockito.verify(templateService).changeTemplate(setting);
        Mockito.verify(templateService).disableTemplate("template-1");
    }

    private static UIManagementRestHandler handlerWith(final UITemplateManagementService templateService) {
        final ModuleManager moduleManager = Mockito.mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = Mockito.mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = Mockito.mock(ModuleServiceHolder.class);
        Mockito.when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        Mockito.when(providerHolder.provider()).thenReturn(serviceHolder);
        Mockito.when(serviceHolder.getService(UITemplateManagementService.class)).thenReturn(templateService);
        return new UIManagementRestHandler(moduleManager);
    }

    private static DashboardSetting templateSetting() {
        final DashboardSetting setting = new DashboardSetting();
        setting.setId("template-1");
        setting.setConfiguration("{}");
        return setting;
    }

    private static void assertTimedOutAfterDeadline(final HttpMethod method,
                                                    final String path,
                                                    final Supplier<HttpResponse> call) {
        final ServiceRequestContext ctx = ServiceRequestContext.builder(HttpRequest.of(method, path))
            .requestStartTime(System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(600L),
                              TimeUnit.MILLISECONDS.toMicros(System.currentTimeMillis() - 600L))
            .build();
        ctx.setRequestTimeoutMillis(TimeoutMode.SET_FROM_START, 300L);
        try (SafeCloseable ignored = ctx.push()) {
            assertTimedOut(call.get());
        }
        Assertions.assertTrue(ctx.isTimedOut());
    }

    private static void assertTimedOut(final HttpResponse response) {
        final CompletionException failure = Assertions.assertThrows(
            CompletionException.class, () -> response.aggregate().join());
        Assertions.assertTrue(failure.getCause() instanceof RequestTimeoutException,
                              String.valueOf(failure.getCause()));
    }
}
