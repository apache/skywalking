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
 */

package org.apache.skywalking.library.elasticsearch.response;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import lombok.Setter;

public final class Documents implements Iterable<Document> {
    @Setter
    private List<Document> docs;

    @Override
    public Iterator<Document> iterator() {
        if (docs == null) {
            return Collections.emptyIterator();
        }
        return docs.stream().filter(Document::isFound).iterator();
    }

    /**
     * @return all the entries, those not found and those with an {@code error} included
     */
    public List<Document> getDocs() {
        return docs == null ? Collections.emptyList() : docs;
    }
}
