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

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.concurrent.Flow;

import dev.langchain4j.spi.services.PublisherAdapter;

/**
 * Stands in for a reactive adapter a user puts on the classpath, such as the {@code Flux} one of
 * {@code langchain4j-reactor}, so the producer's return type validation can be tested without depending on Reactor or
 * Mutiny. Registered through {@code META-INF/services/dev.langchain4j.spi.services.PublisherAdapter}, which is how
 * LangChain4j finds the real ones.
 * <p>
 * Like the Reactor adapter, it only claims a parameterized type: {@code ReactiveBox<String>}, not a raw
 * {@code ReactiveBox}. A JDK proxy reports the raw one, so the producer has to read the generic return type off the
 * interface for this adapter to answer at all.
 */
public class ReactiveBoxAdapter implements PublisherAdapter {

    @Override
    public boolean canAdapt(Type type) {
        return type instanceof ParameterizedType
                && ((ParameterizedType) type).getRawType() == ReactiveBox.class;
    }

    @Override
    public Object fromPublisher(Type type, Flow.Publisher<?> publisher) {
        return new ReactiveBox<>(publisher);
    }
}
