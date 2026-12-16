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
package org.apache.camel.component.langchain4j.service;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.ParameterNameResolver;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.UserName;
import dev.langchain4j.service.V;
import dev.langchain4j.spi.ServiceHelper;
import dev.langchain4j.spi.services.CompletableFutureAdapter;
import dev.langchain4j.spi.services.PublisherAdapter;
import dev.langchain4j.spi.services.TokenStreamAdapter;
import org.apache.camel.Exchange;
import org.apache.camel.NoSuchBeanException;
import org.apache.camel.NoSuchHeaderException;
import org.apache.camel.component.ai.observability.GenAiErrorSupport;
import org.apache.camel.component.bean.BeanInfo;
import org.apache.camel.component.bean.MethodInfo;
import org.apache.camel.support.DefaultProducer;
import org.apache.camel.support.ObjectHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Producer that invokes LangChain4j AI Service methods with parameter binding from Camel exchanges.
 * <p>
 * Method resolution is delegated to Camel's bean binding ({@link BeanInfo}), which pools the methods of the service
 * instance and of every interface it implements, and collects each parameter's annotations from wherever they are
 * declared. The producer then binds the parameters from the exchange body and headers according to the LangChain4j
 * annotations:
 * <ul>
 * <li>{@code @UserMessage} - binds from exchange body</li>
 * <li>{@code @V("variableName")} - binds from the {@code "variableName"} key of the
 * {@code CamelLangChain4jServiceVariables} map header</li>
 * <li>{@code @MemoryId} - binds from header {@code CamelLangChain4jServiceMemoryId}</li>
 * <li>any other parameter - binds from the key of that map header named after the parameter, which is the name
 * LangChain4j itself gives the template variable the parameter feeds</li>
 * </ul>
 * <p>
 * The only parameter of a method is the exception: it carries the user message, so it binds from the body unless
 * {@code @UserName} names it as the sender.
 * <p>
 * The AI Service is looked up in the registry and its target method resolved when the producer starts, so
 * {@code lazyStartProducer=true} defers both the resolution and its failures to the first message. Parameter binding
 * strategies are computed once at the same time for thread-safe, efficient invocation, and every start recomputes them,
 * so a restarted producer picks up a service that was rebound in the registry meanwhile.
 */
public class LangChain4jServiceProducer extends DefaultProducer {

    private static final Logger LOG = LoggerFactory.getLogger(LangChain4jServiceProducer.class);

    private Object serviceInstance;
    private MethodInfo targetMethodInfo;
    private Method targetMethod;
    private List<ParameterBinding> parameterBindings;

    /**
     * Creates a new producer.
     *
     * @param endpoint the endpoint
     */
    public LangChain4jServiceProducer(LangChain4jServiceEndpoint endpoint) {
        super(endpoint);
    }

    @Override
    public LangChain4jServiceEndpoint getEndpoint() {
        return (LangChain4jServiceEndpoint) super.getEndpoint();
    }

    @Override
    protected void doStart() throws Exception {
        super.doStart();

        // Resolve on producer start (not endpoint init) so lazyStartProducer can defer failures
        serviceInstance = lookupServiceInstance();
        targetMethodInfo = resolveTargetMethod();
        targetMethod = targetMethodInfo.getMethod();
        validateReturnType();
        parameterBindings = computeParameterBindings();

        LOG.debug("Started producer for AI Service '{}' method '{}' with {} parameter bindings",
                getEndpoint().getServiceName(), targetMethod.getName(), parameterBindings.size());
    }

    /**
     * Looks up the AI Service instance in the Camel registry.
     *
     * @return                     the AI Service instance
     * @throws NoSuchBeanException if no bean is registered under the configured service name
     */
    private Object lookupServiceInstance() {
        String serviceName = getEndpoint().getServiceName();
        Object instance = getEndpoint().getCamelContext().getRegistry().lookupByName(serviceName);
        if (instance == null) {
            throw new NoSuchBeanException(serviceName);
        }
        return instance;
    }

    /**
     * Resolves the method to invoke on the AI Service.
     * <p>
     * The introspection is delegated to Camel's bean binding, so the method is found whatever shape the registered
     * instance has, and each parameter carries the annotations declared on the AI Service interface.
     *
     * @return                          the resolved method
     * @throws IllegalArgumentException if method resolution fails
     */
    private MethodInfo resolveTargetMethod() {
        String serviceName = getEndpoint().getServiceName();
        BeanInfo beanInfo = new BeanInfo(getEndpoint().getCamelContext(), serviceInstance.getClass());

        List<MethodInfo> businessMethods = collapseDuplicateSignatures(
                beanInfo.getMethods().stream()
                        .filter(this::isBusinessMethod)
                        .collect(Collectors.toList()));

        if (businessMethods.isEmpty()) {
            throw new IllegalArgumentException(
                    "AI Service '" + serviceName + "' (endpoint: " + getEndpoint().getEndpointUri()
                                               + ") has no method to invoke");
        }

        String methodName = getEndpoint().getConfiguration().getMethod();

        if (businessMethods.size() == 1) {
            MethodInfo single = businessMethods.get(0);
            // An explicitly configured method name must still match (never ignore it silently)
            if (methodName != null && !methodName.isEmpty() && !single.getMethod().getName().equals(methodName)) {
                throw new IllegalArgumentException(
                        "Method '" + methodName + "' not found on AI Service '" + serviceName
                                                   + "' (endpoint: " + getEndpoint().getEndpointUri()
                                                   + "). Available methods: " + single.getMethod().getName());
            }
            return single;
        }

        // Multiple methods: require an explicit method parameter. A service instance built by a framework exposes the
        // framework's own methods next to the AI Service ones, so this is the normal case outside plain Java
        if (methodName == null || methodName.isEmpty()) {
            throw new IllegalArgumentException(
                    "AI Service '" + serviceName + "' (endpoint: " + getEndpoint().getEndpointUri()
                                               + ") has multiple methods. Specify method parameter. Available methods: "
                                               + listMethodNames(businessMethods));
        }

        List<MethodInfo> matchingMethods = businessMethods.stream()
                .filter(info -> info.getMethod().getName().equals(methodName))
                .collect(Collectors.toList());

        if (matchingMethods.isEmpty()) {
            throw new IllegalArgumentException(
                    "Method '" + methodName + "' not found on AI Service '" + serviceName
                                               + "' (endpoint: " + getEndpoint().getEndpointUri()
                                               + "). Available methods: " + listMethodNames(businessMethods));
        }

        if (matchingMethods.size() > 1) {
            throw new IllegalArgumentException(
                    "AI Service '" + serviceName + "' (endpoint: " + getEndpoint().getEndpointUri()
                                               + ") has multiple methods named '" + methodName
                                               + "'. Method overloading is not supported: method names must be unique.");
        }

        return matchingMethods.get(0);
    }

    /**
     * Collapses the candidates that describe the same method twice.
     * <p>
     * Camel's bean binding keeps the declaration of a synthetic class next to the declaration of the interface it
     * implements: {@code BeanInfo.findMostSpecificOverride} skips the override check when the already registered method
     * is declared on a synthetic class, and the reverse check cannot match either, so neither entry wins and both are
     * kept. That is the shape of a class a framework generated, so bean binding reports the single method of the AI
     * Service interface twice, and {@link #resolveTargetMethod()} would reject it as ambiguous, or as an overload once
     * {@code method} names it.
     * <p>
     * A bridge method is never mistaken for the method it bridges here, because bean binding discards bridge methods
     * before this point.
     * <p>
     * When two candidates share a signature, the one not declared by a synthetic class is kept, which is the interface
     * declaration. That is also the declaration parameter binding wants: a class a framework generated carries no
     * parameter names, while the interface does when it was compiled with {@code -parameters}.
     *
     * @param  methods the candidates, as bean binding reported them
     * @return         one candidate per signature, in the order they were given
     */
    private static List<MethodInfo> collapseDuplicateSignatures(List<MethodInfo> methods) {
        Map<String, MethodInfo> bySignature = new LinkedHashMap<>();
        for (MethodInfo candidate : methods) {
            String signature = signatureOf(candidate.getMethod());
            MethodInfo kept = bySignature.get(signature);
            boolean preferCandidate = kept != null
                    && kept.getMethod().getDeclaringClass().isSynthetic()
                    && !candidate.getMethod().getDeclaringClass().isSynthetic();
            if (kept == null || preferCandidate) {
                // a LinkedHashMap keeps the position of the first insertion, so replacing a value keeps the order
                bySignature.put(signature, candidate);
            }
        }
        return new ArrayList<>(bySignature.values());
    }

    /**
     * Identifies a method by what makes two declarations the same method: its name and its parameter types.
     *
     * @param  method the method
     * @return        the signature, for use as a map key
     */
    private static String signatureOf(Method method) {
        return method.getName() + Arrays.toString(method.getParameterTypes());
    }

    /**
     * Checks whether a method is a business method of the AI Service, one the producer can invoke on the registered
     * instance.
     * <p>
     * Camel's bean binding has already discarded the {@link Object} and {@link java.lang.reflect.Proxy} methods, so
     * what is left to reject is a {@code static} method, never invoked on the instance, and {@code toString()}, which
     * bean binding keeps. A {@code default} method is a candidate like any other: it is callable, and a service built
     * by a framework implements it as a concrete method anyway, so there would be no way to tell it apart.
     *
     * @param  info the method to check, as Camel's bean binding describes it
     * @return      true if the producer can invoke the method
     */
    private boolean isBusinessMethod(MethodInfo info) {
        if (info.isStaticMethod()) {
            return false;
        }

        Method method = info.getMethod();
        return !(method.getName().equals("toString") && method.getParameterCount() == 0);
    }

    /**
     * Rejects a return type the producer cannot deliver to the route.
     * <p>
     * A streaming, asynchronous or reactive method hands back an object nobody subscribes to: the producer would set it
     * as the message body, the route would carry an object that never emits, and the caller would see neither an answer
     * nor an error. A failure of the model would surface later and elsewhere, as a type conversion error. The return
     * type is known when the producer starts, so this fails there rather than silently at runtime.
     * <p>
     * Which types those are is not a fixed list. Besides {@link TokenStream} and the asynchronous types LangChain4j
     * supports itself, {@link CompletionStage} (so {@code CompletableFuture} too) and {@link Flow.Publisher}, it adapts
     * whatever the {@link TokenStreamAdapter}, {@link CompletableFutureAdapter} and {@link PublisherAdapter}
     * implementations on the classpath claim, which is how {@code langchain4j-reactor} adds {@code Flux}. So the
     * producer asks those same service loader implementations rather than naming third-party types it does not depend
     * on.
     *
     * @throws IllegalArgumentException if the method returns a streaming, asynchronous or reactive type
     */
    private void validateReturnType() {
        Class<?> rawReturnType = targetMethod.getReturnType();
        boolean undeliverable = TokenStream.class.isAssignableFrom(rawReturnType)
                || CompletionStage.class.isAssignableFrom(rawReturnType)
                || Flow.Publisher.class.isAssignableFrom(rawReturnType)
                || isAdaptedByLangChain4j(genericReturnType());

        if (undeliverable) {
            throw new IllegalArgumentException(
                    "Method '" + targetMethod.getName() + "' of AI Service '" + getEndpoint().getServiceName()
                                               + "' (endpoint: " + getEndpoint().getEndpointUri()
                                               + ") returns " + rawReturnType.getName()
                                               + ". Streaming, asynchronous and reactive responses are not supported:"
                                               + " the method must return a synchronous result.");
        }
    }

    /**
     * Asks the adapters on the classpath whether they turn a {@code TokenStream}, a {@code CompletableFuture} or a
     * {@code Flow.Publisher} into this return type, which is what makes it asynchronous or reactive.
     *
     * @param  returnType the generic return type of the method
     * @return            true when one of the adapters claims the type
     */
    private static boolean isAdaptedByLangChain4j(Type returnType) {
        for (TokenStreamAdapter adapter : ServiceHelper.loadFactories(TokenStreamAdapter.class)) {
            if (adapter.canAdaptTokenStreamTo(returnType)) {
                return true;
            }
        }
        for (CompletableFutureAdapter adapter : ServiceHelper.loadFactories(CompletableFutureAdapter.class)) {
            if (adapter.canAdapt(returnType)) {
                return true;
            }
        }
        for (PublisherAdapter adapter : ServiceHelper.loadFactories(PublisherAdapter.class)) {
            if (adapter.canAdapt(returnType)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the generic return type to hand to the adapters.
     * <p>
     * A JDK proxy is generated without a signature attribute, so a proxy method reports {@code Flux} where the
     * interface declares {@code Flux<String>}, and an adapter that requires a parameterized type, as the Reactor one
     * does, would not recognize it. So the producer reads the generic return type off the declaration that carries one,
     * which is the declaration LangChain4j itself sees.
     *
     * @return the generic return type of the declaration that carries one, or the resolved method's own when none does
     */
    private Type genericReturnType() {
        Type own = targetMethod.getGenericReturnType();
        if (own instanceof ParameterizedType) {
            return own;
        }
        Method declaration = findDeclaration(serviceInstance.getClass(),
                method -> method.getGenericReturnType() instanceof ParameterizedType);
        return declaration != null ? declaration.getGenericReturnType() : own;
    }

    /**
     * Lists the names of business methods for error messages.
     *
     * @param  methods the list of business methods
     * @return         a comma-separated list of method names
     */
    private String listMethodNames(List<MethodInfo> methods) {
        return methods.stream()
                .map(info -> info.getMethod().getName())
                .sorted()
                .collect(Collectors.joining(", "));
    }

    /**
     * Finds an annotation among the ones Camel's bean binding collected for a parameter.
     *
     * @param  annotations    the annotations collected for the parameter
     * @param  annotationType the annotation to look for
     * @return                the annotation, or null when the parameter does not carry it
     */
    private static <T extends Annotation> T findAnnotation(Annotation[] annotations, Class<T> annotationType) {
        for (Annotation annotation : annotations) {
            if (annotationType.isInstance(annotation)) {
                return annotationType.cast(annotation);
            }
        }
        return null;
    }

    /**
     * Computes parameter binding strategies by analyzing method parameters and their annotations.
     * <p>
     * The annotations come from Camel's bean binding, which collected them across the whole type hierarchy, so they are
     * found even when the registered instance is a class generated by a framework. Validates that parameter bindings
     * are unambiguous and fail-fast on configuration errors.
     *
     * @return                          list of parameter bindings, one per method parameter
     * @throws IllegalArgumentException if parameter binding configuration is invalid
     */
    private List<ParameterBinding> computeParameterBindings() {
        Parameter[] parameters = targetMethod.getParameters();
        // the parameter names live on the AI Service interface, not always on the declaration bean binding resolved
        Parameter[] namedParameters = parametersCarryingNames();
        Annotation[][] parameterAnnotations = targetMethodInfo.getParameterAnnotations();
        List<ParameterBinding> bindings = new ArrayList<>(parameters.length);

        // Track @UserMessage and @MemoryId parameters for validation
        int userMessageCount = 0;
        int memoryIdCount = 0;

        // Track template variable names for duplicate detection
        Set<String> variableNames = new HashSet<>();

        for (int i = 0; i < parameters.length; i++) {
            Parameter param = parameters[i];
            Parameter namedParam = namedParameters[i];
            Class<?> paramType = param.getType();
            // A declaration generated at runtime carries no parameter names, and the synthetic 'arg0' identifies
            // nothing, so fall back to the position, saying "position" so it does not read like a name
            String paramName = namedParam.isNamePresent()
                    ? "'" + namedParam.getName() + "'"
                    : "at position " + (i + 1);

            rejectCallerSuppliedType(paramType, paramName);

            // Check for annotations
            Annotation[] annotations = parameterAnnotations[i];
            UserMessage userMessageAnnotation = findAnnotation(annotations, UserMessage.class);
            V vAnnotation = findAnnotation(annotations, V.class);
            MemoryId memoryIdAnnotation = findAnnotation(annotations, MemoryId.class);
            // @UserName picks no source, it only rules the body out: it names the sender, never the question
            boolean namesTheSender = findAnnotation(annotations, UserName.class) != null;

            // Count how many binding annotations are present
            int annotationCount = 0;
            if (userMessageAnnotation != null) {
                annotationCount++;
            }
            if (vAnnotation != null) {
                annotationCount++;
            }
            if (memoryIdAnnotation != null) {
                annotationCount++;
            }

            // Validate: no conflicting annotations
            if (annotationCount > 1) {
                List<String> conflictingAnnotations = new ArrayList<>();
                if (userMessageAnnotation != null) {
                    conflictingAnnotations.add("@UserMessage");
                }
                if (vAnnotation != null) {
                    conflictingAnnotations.add("@V");
                }
                if (memoryIdAnnotation != null) {
                    conflictingAnnotations.add("@MemoryId");
                }
                throw new IllegalArgumentException(
                        "Parameter " + paramName + " on method '" + targetMethod.getName()
                                                   + "' of AI Service '" + getEndpoint().getServiceName()
                                                   + "' (endpoint: " + getEndpoint().getEndpointUri()
                                                   + ") has conflicting annotations: "
                                                   + String.join(" and ", conflictingAnnotations)
                                                   + ". A parameter can only have one binding annotation.");
            }

            // Create appropriate binding
            if (userMessageAnnotation != null) {
                userMessageCount++;
                bindings.add(new UserMessageBinding(paramType, "the @UserMessage parameter"));
            } else if (vAnnotation != null) {
                String variableName = vAnnotation.value();
                if (variableName.isEmpty()) {
                    throw new IllegalArgumentException(
                            "Parameter " + paramName + " on method '" + targetMethod.getName()
                                                       + "' of AI Service '" + getEndpoint().getServiceName()
                                                       + "' (endpoint: " + getEndpoint().getEndpointUri()
                                                       + ") has an empty @V template variable name.");
                }
                bindings.add(templateVariableBinding(
                        paramType, variableName, "the @V(\"" + variableName + "\") parameter", variableNames));
            } else if (memoryIdAnnotation != null) {
                memoryIdCount++;
                bindings.add(new MemoryIdBinding(paramType, "the @MemoryId parameter"));
            } else if (parameters.length == 1 && !namesTheSender) {
                // The only parameter of a method carries the user message, and the user message is the body
                bindings.add(new UserMessageBinding(paramType, "the parameter " + paramName));
            } else {
                // LangChain4j turns every other parameter into a template variable named after it, so bind it from
                // that same map rather than demand an annotation LangChain4j does not need
                bindings.add(templateVariableBinding(
                        paramType, templateVariableNameOf(namedParam, paramName),
                        namesTheSender ? "the @UserName parameter" : "the parameter " + paramName,
                        variableNames));
            }
        }

        // Validate: at most one @UserMessage parameter
        if (userMessageCount > 1) {
            throw new IllegalArgumentException(
                    "Method '" + targetMethod.getName() + "' of AI Service '" + getEndpoint().getServiceName()
                                               + "' (endpoint: " + getEndpoint().getEndpointUri()
                                               + ") has multiple @UserMessage parameters. Only one parameter can be annotated with @UserMessage.");
        }

        // Validate: at most one @MemoryId parameter (they would all silently feed from the same header)
        if (memoryIdCount > 1) {
            throw new IllegalArgumentException(
                    "Method '" + targetMethod.getName() + "' of AI Service '" + getEndpoint().getServiceName()
                                               + "' (endpoint: " + getEndpoint().getEndpointUri()
                                               + ") has multiple @MemoryId parameters. Only one parameter can be annotated with @MemoryId.");
        }

        return bindings;
    }

    /**
     * Rejects a parameter whose value the caller of the AI Service supplies, which a route does not.
     * <p>
     * {@link ChatRequestParameters} overrides the model settings of a single call, and {@link InvocationParameters}
     * carries data from the caller down to retrievers, tools and listeners without ever reaching the model. Both are
     * the plumbing of a Java caller, and an exchange holds nothing to fill them from. Leaving them unset is not an
     * option either: LangChain4j finds such an argument by its declared type and rejects a null one, so every message
     * would fail. So the route fails to start instead, where the shape of the method is still visible.
     *
     * @param  paramType                the type of the parameter
     * @param  paramName                the parameter, as error messages name it
     * @throws IllegalArgumentException if the value of the parameter is one only a caller can supply
     */
    private void rejectCallerSuppliedType(Class<?> paramType, String paramName) {
        if (ChatRequestParameters.class.isAssignableFrom(paramType)) {
            throw callerSuppliedType(paramType, paramName,
                    "overrides the model settings of a single call",
                    "Configure the model on the AI Service, or remove the parameter.");
        }
        if (InvocationParameters.class.isAssignableFrom(paramType)) {
            throw callerSuppliedType(paramType, paramName,
                    "carries per-invocation data from the caller down to retrievers, tools and listeners",
                    "Remove the parameter.");
        }
    }

    /**
     * Builds the failure for a parameter only a caller can fill.
     *
     * @param  paramType the type of the parameter
     * @param  paramName the parameter, as error messages name it
     * @param  role      what the type does, so the message says why a route cannot fill it
     * @param  advice    what to do instead
     * @return           the failure to throw
     */
    private IllegalArgumentException callerSuppliedType(
            Class<?> paramType, String paramName, String role, String advice) {
        return new IllegalArgumentException(
                "Parameter " + paramName + " on method '" + targetMethod.getName()
                                            + "' of AI Service '" + getEndpoint().getServiceName()
                                            + "' (endpoint: " + getEndpoint().getEndpointUri()
                                            + ") is a " + paramType.getName() + ", which " + role
                                            + ". The caller of the AI Service supplies that value and a route does not,"
                                            + " while LangChain4j rejects a null one on every invocation. " + advice);
    }

    /**
     * Names the template variable a parameter feeds, the way LangChain4j will name it.
     * <p>
     * {@link ParameterNameResolver} is the LangChain4j SPI for this, loaded through a {@code ServiceLoader}, so asking
     * it returns the very key the AI Service will look the value up under. Which resolver answers is up to the
     * classpath, and the two that LangChain4j ships report a missing name differently, so both shapes are rejected
     * here: the agentic resolver returns {@code null}, while the default one falls back to the reflective name, which
     * is {@code argN} when the declaring type was not compiled with {@code -parameters}. Neither names anything a route
     * could fill. A resolver contributed by a runtime such as Quarkus returns the name it recorded at build time, which
     * is why a resolved name differing from the reflective one is accepted even when the parameter itself carries none.
     *
     * @param  param                    the parameter, taken from the declaration that carries the names
     * @param  paramName                the parameter, as error messages name it
     * @return                          the name of the template variable the parameter feeds
     * @throws IllegalArgumentException if the parameter has no name to bind from
     */
    private String templateVariableNameOf(Parameter param, String paramName) {
        String variableName = ParameterNameResolver.name(param);
        if (variableName == null || (!param.isNamePresent() && variableName.equals(param.getName()))) {
            throw new IllegalArgumentException(
                    "Parameter " + paramName + " on method '" + targetMethod.getName()
                                               + "' of AI Service '" + getEndpoint().getServiceName()
                                               + "' (endpoint: " + getEndpoint().getEndpointUri()
                                               + ") has no name, so the template variable it feeds cannot be named."
                                               + " Annotate it with @V(\"someName\"), or compile the AI Service"
                                               + " interface with the -parameters compiler flag.");
        }
        return variableName;
    }

    /**
     * Binds a parameter to its key of the variables map header, and reserves that key.
     *
     * @param  paramType                the type of the parameter
     * @param  variableName             the name of the template variable the parameter feeds
     * @param  description              the parameter, as error messages describe it
     * @param  variableNames            the names already bound, which this call adds to
     * @return                          the binding
     * @throws IllegalArgumentException if another parameter already feeds from that name
     */
    private ParameterBinding templateVariableBinding(
            Class<?> paramType, String variableName, String description, Set<String> variableNames) {
        // Two parameters with the same variable name would silently feed from the same map key
        if (!variableNames.add(variableName)) {
            throw new IllegalArgumentException(
                    "Method '" + targetMethod.getName() + "' of AI Service '"
                                               + getEndpoint().getServiceName() + "' (endpoint: "
                                               + getEndpoint().getEndpointUri()
                                               + ") has two parameters bound to the template variable '"
                                               + variableName + "'. Template variable names must be unique.");
        }
        return new TemplateVariableBinding(paramType, description, variableName);
    }

    /**
     * Finds the parameters that carry the names LangChain4j will read.
     * <p>
     * Bean binding resolves the method on the registered instance, and for the JDK proxy that
     * {@code AiServices.builder(...).build()} returns it keeps the declaration of the proxy class: a {@code $Proxy}
     * class is not synthetic, so {@code BeanInfo.findMostSpecificOverride} discards the declaration of the interface in
     * its favour. A proxy method is generated without the {@code MethodParameters} attribute, so its parameters are
     * {@code arg0}, {@code arg1} and so on, whatever the interface was compiled with.
     * <p>
     * LangChain4j never sees that declaration: its own invocation handler is handed the interface method, and
     * {@link ParameterNameResolver} reads the names from there. So the producer looks the same declaration up, to name
     * a template variable the way the AI Service will.
     *
     * @return the parameters of the declaration that carries names, or the resolved method's own when none does
     */
    private Parameter[] parametersCarryingNames() {
        Parameter[] own = targetMethod.getParameters();
        if (own.length == 0 || carriesParameterNames(own)) {
            return own;
        }
        Method declaration = findDeclaration(serviceInstance.getClass(),
                method -> carriesParameterNames(method.getParameters()));
        return declaration != null ? declaration.getParameters() : own;
    }

    /**
     * Searches a type and what it extends for a declaration of the resolved method that satisfies a criterion.
     * <p>
     * Both callers need something the resolved method does not carry when bean binding resolved it on a proxy: the
     * parameter names, and the generic return type.
     *
     * @param  type      the type to search, with its superclass and its interfaces
     * @param  criterion what the declaration must carry
     * @return           the declaration, or null when this branch of the hierarchy has none
     */
    private Method findDeclaration(Class<?> type, Predicate<Method> criterion) {
        // the order bean binding introspects in: the type, then its superclass, then its interfaces
        try {
            Method declared = type.getDeclaredMethod(targetMethod.getName(), targetMethod.getParameterTypes());
            if (criterion.test(declared)) {
                return declared;
            }
        } catch (NoSuchMethodException e) {
            // this type does not declare the method, so keep walking what it extends
        }
        Class<?> superClass = type.getSuperclass();
        if (superClass != null && !superClass.equals(Object.class)) {
            Method found = findDeclaration(superClass, criterion);
            if (found != null) {
                return found;
            }
        }
        for (Class<?> implemented : type.getInterfaces()) {
            Method found = findDeclaration(implemented, criterion);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Tells whether a declaration was compiled with {@code -parameters}.
     *
     * @param  parameters the parameters of a declaration
     * @return            true when they carry their names
     */
    private static boolean carriesParameterNames(Parameter[] parameters) {
        for (Parameter parameter : parameters) {
            if (parameter.isNamePresent()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void process(Exchange exchange) throws Exception {
        // 1. Resolve parameter values
        Object[] args = new Object[parameterBindings.size()];
        for (int i = 0; i < parameterBindings.size(); i++) {
            ParameterBinding binding = parameterBindings.get(i);
            try {
                args[i] = binding.resolve(exchange);
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "Failed to resolve " + binding.describe() + " for method '"
                                                   + targetMethod.getName() + "' of AI Service '"
                                                   + getEndpoint().getServiceName() + "' (endpoint: "
                                                   + getEndpoint().getEndpointUri() + "): " + e.getMessage(),
                        e);
            }
        }

        // 2. Invoke method
        Object result;
        try {
            result = ObjectHelper.invokeMethodSafe(targetMethod, serviceInstance, args);
        } catch (InvocationTargetException e) {
            // Unwrap and propagate the original cause, so onException clauses match its real type
            Throwable cause = e.getCause();
            // Classify it first, so a route can branch on CamelAiErrorCategory instead of matching
            // every LangChain4j exception class, as the other LangChain4j producers let it do
            GenAiErrorSupport.apply(exchange, cause);
            if (cause instanceof Exception) {
                throw (Exception) cause;
            } else if (cause instanceof Error) {
                throw (Error) cause;
            } else {
                throw new RuntimeException("Unexpected throwable from AI Service method", cause);
            }
        }

        // 3. Handle return value
        if (targetMethod.getReturnType() != void.class && targetMethod.getReturnType() != Void.class) {
            exchange.getMessage().setBody(result);
        }
        // If void, leave body unchanged
    }

    /**
     * Strategy for resolving a method parameter value from an exchange.
     */
    interface ParameterBinding {
        /**
         * Resolves the parameter value from the exchange.
         *
         * @param  exchange  the exchange
         * @return           the resolved parameter value
         * @throws Exception if resolution fails
         */
        Object resolve(Exchange exchange) throws Exception;

        /**
         * Describes the parameter for error messages, by the role its annotation gives it.
         *
         * @return the description, such as {@code the @UserMessage parameter}
         */
        String describe();
    }

    /**
     * Binds a parameter from the exchange body (for @UserMessage or single un-annotated parameter).
     */
    private static class UserMessageBinding implements ParameterBinding {
        private final Class<?> parameterType;
        private final String description;

        UserMessageBinding(Class<?> parameterType, String description) {
            this.parameterType = parameterType;
            this.description = description;
        }

        @Override
        public Object resolve(Exchange exchange) throws Exception {
            Object body = exchange.getMessage().getBody();
            if (body == null) {
                throw new IllegalArgumentException(
                        "Message body is null but " + description + " expects a "
                                                   + parameterType.getName() + " user message");
            }
            // Use Camel type conversion
            return exchange.getContext().getTypeConverter().mandatoryConvertTo(parameterType, exchange, body);
        }

        @Override
        public String describe() {
            return description;
        }
    }

    /**
     * Binds a parameter from a key of the {@link LangChain4jServiceHeaders#VARIABLES} map header (for @V template
     * variables).
     */
    private static class TemplateVariableBinding implements ParameterBinding {
        private final Class<?> parameterType;
        private final String description;
        private final String variableName;

        TemplateVariableBinding(Class<?> parameterType, String description, String variableName) {
            this.parameterType = parameterType;
            this.description = description;
            this.variableName = variableName;
        }

        @Override
        public Object resolve(Exchange exchange) throws Exception {
            Map<?, ?> variables = exchange.getMessage().getHeader(LangChain4jServiceHeaders.VARIABLES, Map.class);
            if (variables == null) {
                throw new NoSuchHeaderException(exchange, LangChain4jServiceHeaders.VARIABLES, parameterType);
            }
            // A map answers null both for a key it does not hold and for a key held with a null value. LangChain4j
            // tells those two apart when it renders the template, so the route author sees the same distinction here
            if (!variables.containsKey(variableName)) {
                throw new IllegalArgumentException(
                        "Template variable '" + variableName + "' is missing from the '"
                                                   + LangChain4jServiceHeaders.VARIABLES + "' map header");
            }
            Object value = variables.get(variableName);
            if (value == null) {
                throw new IllegalArgumentException(
                        "Template variable '" + variableName + "' is null in the '"
                                                   + LangChain4jServiceHeaders.VARIABLES + "' map header");
            }
            // Use Camel type conversion
            return exchange.getContext().getTypeConverter().mandatoryConvertTo(parameterType, exchange, value);
        }

        @Override
        public String describe() {
            return description;
        }
    }

    /**
     * Binds a parameter from the memory ID header (for @MemoryId).
     */
    private static class MemoryIdBinding implements ParameterBinding {
        private final Class<?> parameterType;
        private final String description;

        MemoryIdBinding(Class<?> parameterType, String description) {
            this.parameterType = parameterType;
            this.description = description;
        }

        @Override
        public Object resolve(Exchange exchange) throws Exception {
            Object headerValue = exchange.getMessage().getHeader(LangChain4jServiceHeaders.MEMORY_ID);
            if (headerValue == null) {
                throw new NoSuchHeaderException(exchange, LangChain4jServiceHeaders.MEMORY_ID, parameterType);
            }
            // Use Camel type conversion
            return exchange.getContext().getTypeConverter().mandatoryConvertTo(parameterType, exchange, headerValue);
        }

        @Override
        public String describe() {
            return description;
        }
    }
}
