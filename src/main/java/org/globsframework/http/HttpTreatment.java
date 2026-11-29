package org.globsframework.http;

import org.globsframework.core.metamodel.annotations.ArgName;
import org.globsframework.core.model.Glob;

import java.util.concurrent.CompletableFuture;

/**
 * A route handler: {@code (body, pathParameters, queryParameters) -> CompletableFuture<Glob>}.
 * <p>
 * {@code body} is null for a method without body or a request without one; {@code queryParameters} is never
 * null. Return what {@link HttpServerRegister} describes (a Glob, null for 204, an {@code HttpGlobResponse},
 * a {@link GlobHttpContent}); throw {@link HttpException} for an error status, anything else gives a 500.
 */
public interface HttpTreatment {

    CompletableFuture<Glob> consume(@ArgName("body") Glob body,
                                    @ArgName("pathParameters") Glob pathParameters,
                                    @ArgName("queryParameters") Glob queryParameters) throws Exception;
}
