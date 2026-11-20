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

import java.lang.reflect.Proxy;
import java.util.Collections;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.modifier.Visibility;

/**
 * Builds an AI Service whose parameters carry no names, the shape of an interface compiled without the
 * {@code -parameters} compiler flag.
 * <p>
 * An interface declared in this module cannot stand in for it: the Camel build compiles its own sources with that flag,
 * so every parameter declared here carries its name and the producer would bind it happily. Byte Buddy writes no
 * {@code MethodParameters} attribute unless asked to, so an interface it generates reproduces the shape faithfully
 * inside a build that does the opposite.
 * <p>
 * The instance is a JDK proxy, which carries no parameter names either, so nothing in the hierarchy of the registered
 * bean can supply one.
 */
public final class UnnamedParameterAiServices {

    private UnnamedParameterAiServices() {
    }

    /**
     * An AI Service with a single method taking the given number of unnamed {@code String} parameters, answering
     * {@code "response from <method name>"} as {@link MockAiServices} does.
     *
     * @param  methodName     the name of the single method
     * @param  parameterCount how many parameters it takes
     * @return                the instance, to bind in the registry
     */
    public static Object create(String methodName, int parameterCount) {
        Class<?> serviceInterface = new ByteBuddy()
                .makeInterface()
                .defineMethod(methodName, String.class, Visibility.PUBLIC)
                .withParameters(Collections.nCopies(parameterCount, String.class))
                .withoutCode()
                .make()
                .load(UnnamedParameterAiServices.class.getClassLoader())
                .getLoaded();

        return Proxy.newProxyInstance(
                serviceInterface.getClassLoader(),
                new Class<?>[] { serviceInterface },
                (proxy, method, args) -> {
                    // Answer the Object methods sanely, so a registry lookup or a log statement never gets a String
                    // back from hashCode()
                    if (method.getDeclaringClass() == Object.class) {
                        switch (method.getName()) {
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                return "mock unnamed parameter service";
                        }
                    }
                    return "response from " + method.getName();
                });
    }
}
