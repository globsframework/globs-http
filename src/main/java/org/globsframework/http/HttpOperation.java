package org.globsframework.http;

import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.model.Glob;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * One HTTP method on one route, as the server sees it: the types that describe the request and the response,
 * and the handler. The server and the OpenAPI generator read it; application code does not implement or call
 * it.
 * <p>
 * To configure a route, use what {@code get}, {@code post}, ... on {@link HttpServerRegister} return, an
 * {@link HttpServerRegister.OperationInfo}: {@code withHeaderType}, {@code addHeader},
 * {@code withExecutor}, {@code declareReturnType}, {@code declareTags}, {@code comment},
 * {@code withMaxBodySize}. Each getter below says which of those sets it.
 * <p>
 * Request headers are parsed into a Glob of {@link #getHeaderType()}; fixed response headers come from
 * {@link #headers(HeaderConsumer)}; per-request response headers are not here, they travel in a
 * {@link GlobHttpContent} returned by the handler.
 */
public interface HttpOperation {

    /**
     * Set by {@code OperationInfo.withExecutor}.
     */
    void withExecutor(Executor executor);

    /**
     * The description of the operation in the OpenAPI document; set by {@code OperationInfo.comment}.
     */
    String getComment();

    /**
     * The HTTP method.
     */
    HttpOp verb();

    /**
     * Runs the handler. Called by the server on {@link #getExecutor()}, with the parsed path, query and header
     * Globs. When the route declared a query or header type, an absent query string or header reaches the
     * handler as an empty Glob of that type, not as null.
     *
     * @return the response; a future of {@code null} is answered 204
     */
    CompletableFuture<HttpOutputData> consume(HttpInputData data, Glob url, Glob queryParameters, Glob header) throws Exception;

    /**
     * The type the JSON request body is decoded into; {@code null} for a method without body ({@code get},
     * {@code delete}) or when the route takes none.
     */
    GlobType getBodyType();

    /**
     * The type the query string is parsed into, one field per parameter; an empty type when the route
     * declared none.
     */
    GlobType getQueryParamType();

    /**
     * The response body type, as declared with {@code OperationInfo.declareReturnType}; used only by the
     * OpenAPI document, {@code null} if not declared. It does not constrain what the handler returns.
     */
    GlobType getReturnType();

    /**
     * The OpenAPI tags, from {@code OperationInfo.declareTags}; {@code null} if none.
     */
    String[] getTags();

    /**
     * Pushes the fixed response headers of this route, added with {@code OperationInfo.addHeader}. The server
     * writes them on every response of the route, error responses included.
     */
    void headers(HeaderConsumer headerConsumer);

    /**
     * The flag set by {@code OperationInfo.withSensitiveData}. Nothing in globs-http reads it in this version:
     * it does not mask anything by itself.
     */
    boolean hasSensitiveData();

    /**
     * The type the request headers are parsed into, one field per header, named like the header and matched
     * case-insensitively; {@code null} if the route did not declare one ({@code withHeaderType}, or the
     * overloads of {@code get}/{@code post}... taking a header type). Only the handlers of those overloads
     * ({@link HttpTreatmentWithHeader}) receive the parsed Glob.
     */
    GlobType getHeaderType();

    /**
     * Receives the fixed response headers, one call per header.
     */
    interface HeaderConsumer {
        void push(String name, String value);
    }

    /**
     * Where the handler runs. By default {@code Runnable::run}: on the I/O reactor thread, which must not
     * block; {@code OperationInfo.withExecutor} changes it.
     */
    Executor getExecutor();

    /** Largest request body accepted, in bytes; a larger one is answered 413. {@link #SERVER_DEFAULT} defers to
     * {@link HttpServerRegister#setMaxBodySize}. */
    default long getMaxBodySize() {
        return SERVER_DEFAULT;
    }

    long SERVER_DEFAULT = -1;
}
