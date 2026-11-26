/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.camel.component.langchain4j.service.support;

import java.util.concurrent.Flow;

/**
 * A reactive type LangChain4j knows nothing about, until {@link ReactiveBoxAdapter} tells it that it adapts a
 * publisher. It stands in for a {@code Flux} or a {@code Multi}, so the component can be tested against the adapter SPI
 * without depending on Reactor or Mutiny.
 *
 * @param <T> what the wrapped publisher emits
 */
public final class ReactiveBox<T> {

    private final Flow.Publisher<T> publisher;

    public ReactiveBox(Flow.Publisher<T> publisher) {
        this.publisher = publisher;
    }

    public Flow.Publisher<T> publisher() {
        return publisher;
    }
}
