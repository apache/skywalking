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

package org.apache.skywalking.oap.server.core.query.enumeration;

import java.util.Locale;

public enum Language {
    UNKNOWN, JAVA, DOTNET, NODEJS, PYTHON, RUBY, GO, LUA, PHP;

    public static Language value(String language) {
        switch (language.toLowerCase(Locale.ROOT)) {
            case "java":
                return Language.JAVA;
            case ".net":
                return Language.DOTNET;
            case "nodejs":
                return Language.NODEJS;
            case "python":
                return Language.PYTHON;
            case "ruby":
                return Language.RUBY;
            case "go":
                return Language.GO;
            case "lua":
                return Language.LUA;
            case "php":
                return Language.PHP;
            default:
                return Language.UNKNOWN;
        }
    }
}
