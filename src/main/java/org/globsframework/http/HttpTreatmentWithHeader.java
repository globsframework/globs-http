package org.globsframework.http;

import org.globsframework.core.metamodel.annotations.ArgName;
import org.globsframework.core.model.Glob;

import java.util.concurrent.CompletableFuture;

/**
 * A route handler that also receives the request headers, as a Glob of the header type given to the
 * {@code Verb} overload: {@code (body, pathParameters, queryParameters, headers) -> CompletableFuture<Glob>}.
 */
public interface HttpTreatmentWithHeader {

    CompletableFuture<Glob> consume(@ArgName("Body") Glob body,
                                    @ArgName("url") Glob url,
                                    @ArgName("queryParameters") Glob queryParameters,
                                    @ArgName("headers") Glob headerType
    ) throws Exception;
}
