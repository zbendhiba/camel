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

import java.lang.reflect.Method;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.modifier.SyntheticState;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.implementation.bind.annotation.Origin;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;

import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;

/**
 * Builds a synthetic class implementing an AI Service interface, the shape a framework generates.
 * <p>
 * A JDK proxy, which {@link MockAiServices} builds, cannot stand in here: a {@code $Proxy} class is not marked
 * synthetic, and it is precisely the synthetic flag that makes Camel's bean binding keep both the declaration of the
 * generated class and the declaration of the interface. Only a synthetic class reproduces the duplicate candidates the
 * producer has to collapse.
 * <p>
 * Modelled on {@code BeanInfoTest.buildProxyObject()} in {@code camel-bean}, which uses the same Byte Buddy shape.
 */
public final class SyntheticAiServices {

    private SyntheticAiServices() {
    }

    /**
     * A synthetic implementation answering {@code "response from <method name>"}, so a test can tell which method was
     * selected, exactly as {@link MockAiServices#create} does for the proxy case.
     *
     * @param  serviceInterface the AI Service interface to implement
     * @return                  an instance of a synthetic class implementing the interface
     */
    @SuppressWarnings("unchecked")
    public static <T> T create(Class<T> serviceInterface) {
        try {
            return (T) new ByteBuddy()
                    .subclass(serviceInterface)
                    .modifiers(SyntheticState.SYNTHETIC, Visibility.PUBLIC)
                    .method(isDeclaredBy(serviceInterface))
                    .intercept(MethodDelegation.to(new Answering()))
                    .make()
                    .load(serviceInterface.getClassLoader())
                    .getLoaded()
                    .getDeclaredConstructor()
                    .newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Could not build a synthetic implementation of " + serviceInterface.getName(), e);
        }
    }

    /**
     * The delegate Byte Buddy calls for every method declared by the interface.
     */
    public static class Answering {

        @RuntimeType
        public Object intercept(@Origin Method method) {
            return "response from " + method.getName();
        }
    }
}
