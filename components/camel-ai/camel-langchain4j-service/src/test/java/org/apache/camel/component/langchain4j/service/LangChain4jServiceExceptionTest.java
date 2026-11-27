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

import java.io.IOException;

import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.moderation.Moderation;
import dev.langchain4j.service.ModerationException;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import org.apache.camel.CamelExecutionException;
import org.apache.camel.Exchange;
import org.apache.camel.NoSuchHeaderException;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.ai.observability.GenAiErrorCategory;
import org.apache.camel.component.ai.observability.GenAiErrorProperties;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.spi.Registry;
import org.apache.camel.test.junit6.CamelTestSupport;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Tests exception propagation from AI Service methods to Camel error handlers.
 */
class LangChain4jServiceExceptionTest extends CamelTestSupport {

    public interface FailingService {
        String chat(@UserMessage String text);
    }

    public interface VariableService {
        String chat(@UserMessage String text, @V("context") String context);
    }

    /**
     * Dedicated Error subclass, so the test does not rely on a test-framework type such as AssertionError.
     */
    private static final class ServiceFailureError extends Error {
        ServiceFailureError(String message) {
            super(message);
        }
    }

    @Override
    protected void bindToRegistry(Registry registry) {
        // Mock AI Service that throws RuntimeException
        FailingService runtimeExceptionService = text -> {
            throw new RuntimeException("AI model failure");
        };
        registry.bind("runtimeExceptionService", runtimeExceptionService);

        // Mock AI Service that throws IllegalArgumentException
        FailingService illegalArgumentService = text -> {
            throw new IllegalArgumentException("Invalid input");
        };
        registry.bind("illegalArgumentService", illegalArgumentService);

        // Mock AI Service that throws chained exception
        FailingService chainedExceptionService = text -> {
            throw new RuntimeException("Outer", new IOException("Inner"));
        };
        registry.bind("chainedExceptionService", chainedExceptionService);

        // Mock AI Service that throws an Error
        FailingService errorService = text -> {
            throw new ServiceFailureError("Service failure");
        };
        registry.bind("errorService", errorService);

        // Mock AI Service that throws the exception a LangChain4j provider raises when the quota is exhausted
        FailingService rateLimitedService = text -> {
            throw new RateLimitException("quota exceeded");
        };
        registry.bind("rateLimitedService", rateLimitedService);

        // Mock AI Service that throws what a @Moderate service throws when moderation refuses the answer
        FailingService moderatedService = text -> {
            throw new ModerationException("flagged", Moderation.flagged("violent content"));
        };
        registry.bind("moderatedService", moderatedService);

        // Binds a template variable, so invoking it without the variables header fails the exchange
        VariableService variableService = (text, context) -> "answered with " + context;
        registry.bind("variableService", variableService);
    }

    @Override
    protected RoutesBuilder createRouteBuilder() {
        return new RouteBuilder() {
            @Override
            public void configure() {
                // Route with error handler for RuntimeException - for testExceptionPropagation
                from("direct:runtimeException")
                        .onException(RuntimeException.class)
                            .handled(true)
                            .to("mock:error")
                        .end()
                        .to("langchain4j-service:runtimeExceptionService");

                // Routes without error handlers - exceptions should propagate to caller
                from("direct:illegalArgument")
                        .to("langchain4j-service:illegalArgumentService");

                from("direct:chainedException")
                        .to("langchain4j-service:chainedExceptionService");

                from("direct:error")
                        .to("langchain4j-service:errorService");

                // Provider failures the shared classifier knows, each captured so the test can read the properties
                from("direct:rateLimited")
                        .onException(RateLimitException.class)
                            .handled(true)
                            .to("mock:rateLimitError")
                        .end()
                        .to("langchain4j-service:rateLimitedService");

                from("direct:moderated")
                        .onException(ModerationException.class)
                            .handled(true)
                            .to("mock:moderationError")
                        .end()
                        .to("langchain4j-service:moderatedService");

                // A missing required header must be matchable by the Camel exception it is caused by
                from("direct:missingHeader")
                        .onException(NoSuchHeaderException.class)
                            .handled(true)
                            .to("mock:headerError")
                        .end()
                        .to("langchain4j-service:variableService");
            }
        };
    }

    /**
     * AC-7: Tests that exceptions propagate to Camel error handler. Verifies that RuntimeException from AI Service
     * method triggers onException handler.
     */
    @Test
    void testExceptionPropagation() throws Exception {
        MockEndpoint mockError = getMockEndpoint("mock:error");
        mockError.expectedMessageCount(1);

        template.sendBody("direct:runtimeException", "test message");

        mockError.assertIsSatisfied();

        // Verify the exception was captured by the error handler
        Exchange errorExchange = mockError.getReceivedExchanges().get(0);
        Exception exception = errorExchange.getProperty(Exchange.EXCEPTION_CAUGHT, Exception.class);

        assertThat(exception)
                .isNotNull()
                .isInstanceOf(RuntimeException.class)
                .hasMessage("AI model failure");
    }

    /**
     * Tests that exception message is preserved when propagating to exchange. Verifies that the original exception type
     * and message are not wrapped or transformed.
     */
    @Test
    void testExceptionMessagePreserved() {
        assertThatThrownBy(() -> template.sendBody("direct:illegalArgument", "test message"))
                .isInstanceOf(CamelExecutionException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("Invalid input");
    }

    /**
     * Tests that exception cause chain is preserved. Verifies that nested exceptions maintain their cause relationship.
     */
    @Test
    void testExceptionCauseChained() {
        assertThatThrownBy(() -> template.sendBody("direct:chainedException", "test message"))
                .isInstanceOf(CamelExecutionException.class)
                .hasCauseInstanceOf(RuntimeException.class)
                .cause()
                .hasMessage("Outer")
                .hasCauseInstanceOf(IOException.class)
                .cause()
                .hasMessage("Inner");
    }

    /**
     * Tests that an Error thrown by the AI Service method is propagated as-is, never wrapped in a generic
     * RuntimeException by the InvocationTargetException unwrapping.
     */
    @Test
    void testErrorPropagatedUnwrapped() {
        Throwable thrown = catchThrowable(() -> template.sendBody("direct:error", "test message"));

        assertThat(thrown)
                .as("the Error thrown by the AI Service must fail the exchange")
                .isNotNull();
        // Assert the direct cause, not the root cause: a producer that wrapped the Error in a
        // RuntimeException would still show the Error as root cause, and the test must fail then
        Throwable unwrapped = thrown instanceof CamelExecutionException ? thrown.getCause() : thrown;
        assertThat(unwrapped)
                .as("an Error from the AI Service must stay an Error with its original message, "
                    + "so JVM-level failures are never masked as RuntimeException")
                .isExactlyInstanceOf(ServiceFailureError.class)
                .hasMessage("Service failure");
    }

    /**
     * Tests that a provider failure reaches the error handler as a category, which is the contract every other
     * LangChain4j producer holds and the AI LLM integration guide documents.
     */
    @Test
    void testRateLimitFailureIsClassified() throws Exception {
        MockEndpoint rateLimitError = getMockEndpoint("mock:rateLimitError");
        rateLimitError.expectedMessageCount(1);

        template.sendBody("direct:rateLimited", "test message");

        rateLimitError.assertIsSatisfied();

        Exchange failed = rateLimitError.getReceivedExchanges().get(0);

        assertThat(failed.getProperty(GenAiErrorProperties.ERROR_CATEGORY, String.class))
                .as("a quota failure must carry its category, so a route branches on five values instead of "
                    + "matching every LangChain4j exception class")
                .isEqualTo(GenAiErrorCategory.RATE_LIMIT.name());
        assertThat(failed.getProperty(GenAiErrorProperties.RETRY_AFTER_MILLIS))
                .as("a LangChain4j exception exposes no Retry-After header, that property is OpenAI SDK only")
                .isNull();
    }

    /**
     * Tests the guardrail case: a moderated AI Service refusing its answer is a validation failure, classified by the
     * shared classifier without the component knowing anything about moderation.
     */
    @Test
    void testModerationFailureIsClassifiedAsValidation() throws Exception {
        MockEndpoint moderationError = getMockEndpoint("mock:moderationError");
        moderationError.expectedMessageCount(1);

        template.sendBody("direct:moderated", "test message");

        moderationError.assertIsSatisfied();

        Exchange failed = moderationError.getReceivedExchanges().get(0);

        assertThat(failed.getProperty(GenAiErrorProperties.ERROR_CATEGORY, String.class))
                .as("a moderation refusal is a validation failure, not a server error, so a route does not retry it")
                .isEqualTo(GenAiErrorCategory.VALIDATION.name());
    }

    /**
     * Tests that a failure the classifier does not recognise still carries a category, so a route reading the property
     * never has to handle a null.
     */
    @Test
    void testUnrecognisedFailureStillCarriesACategory() throws Exception {
        MockEndpoint mockError = getMockEndpoint("mock:error");
        mockError.expectedMessageCount(1);

        template.sendBody("direct:runtimeException", "test message");

        mockError.assertIsSatisfied();

        Exchange failed = mockError.getReceivedExchanges().get(0);

        assertThat(failed.getProperty(GenAiErrorProperties.ERROR_CATEGORY, String.class))
                .as("a plain RuntimeException belongs to no provider, and the property is still set so a route "
                    + "reading it never gets a null")
                .isEqualTo(GenAiErrorCategory.UNKNOWN.name());
    }

    @Test
    void testMissingHeaderIsMatchedByItsCamelException() throws Exception {
        MockEndpoint headerError = getMockEndpoint("mock:headerError");
        headerError.expectedMessageCount(1);

        template.requestBody("direct:missingHeader", "Hello");

        headerError.assertIsSatisfied();

        Exchange failed = headerError.getReceivedExchanges().get(0);
        Throwable caught = failed.getProperty(Exchange.EXCEPTION_CAUGHT, Throwable.class);

        assertThat(caught)
                .as("the producer wraps a binding failure, so the clause matched through the cause chain rather "
                    + "than on the thrown type")
                .isInstanceOf(IllegalArgumentException.class)
                .hasRootCauseInstanceOf(NoSuchHeaderException.class);

        assertThat(failed.getProperty(GenAiErrorProperties.ERROR_CATEGORY))
                .as("a binding failure happens before the AI Service method is called, so it is a route authoring "
                    + "error and carries no AI error category")
                .isNull();
    }
}
