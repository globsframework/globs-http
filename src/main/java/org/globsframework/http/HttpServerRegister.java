package org.globsframework.http;

import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.GlobTypeBuilderFactory;
import org.globsframework.core.metamodel.fields.StringField;
import org.globsframework.core.model.Glob;
import org.globsframework.core.utils.Strings;
import org.globsframework.http.openapi.model.GetOpenApiParamType;
import org.globsframework.http.openapi.model.GlobOpenApi;
import org.globsframework.json.annotations.IsJsonContent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Declares the routes of an HTTP API; {@link org.globsframework.http.server.apache.GlobHttpApacheBuilder}
 * then serves them.
 * <pre>{@code
 * HttpServerRegister register = new HttpServerRegister("BookServer/1.0");
 * register.register("/books/{id}", BookPath.TYPE)
 *         .get(null, (body, path, query) -> CompletableFuture.completedFuture(findBook(path.get(BookPath.ID))))
 *         .declareReturnType(Book.TYPE);
 * register.register("/books", null)
 *         .post(Book.TYPE, null, (body, path, query) -> CompletableFuture.completedFuture(save(body)));
 *
 * Server started = new GlobHttpApacheBuilder(register).startAndWaitForStartup(AsyncServerBootstrap.bootstrap(), 0);
 * int port = started.getPort();
 * ...
 * started.getServer().initiateShutdown();
 * }</pre>
 * What a handler returns decides the response: a Glob is written as JSON with 200, {@code null} gives 204,
 * a type annotated {@link org.globsframework.http.model.HttpGlobResponse} carries its own status and body
 * (a Glob or a Glob array), a {@link GlobHttpContent} carries raw bytes and per-request headers. Throw
 * {@link HttpException} or {@link HttpExceptionWithContent} for an error status. An unknown path is answered
 * 403, a method the path does not declare 405.
 * <p>
 * Executed examples (cookbook): <a href="https://raw.githubusercontent.com/globsframework/globs-http/main/doc/cookbook.md">globs-http/doc/cookbook.md</a>
 * on GitHub — also bundled in this jar and in its {@code -sources.jar} under {@code META-INF/globs/cookbook.md}.
 */
public class HttpServerRegister {
    public final Map<String, Verb> verbMap = new LinkedHashMap<>();
    public final String serverInfo;
    public InterceptBuilder interceptBuilder = InterceptBuilder.NULL;
    public static final long DEFAULT_MAX_BODY_SIZE = 10L * 1024 * 1024;
    private long maxBodySize = DEFAULT_MAX_BODY_SIZE;

    /**
     * @param serverInfo a name for this API ({@code "BookServer/1.0"}), sent as the {@code Server} header of every
     *                   response (unless the route sets one itself), and used in the log lines and in the route
     *                   descriptions logged at startup ({@link HttpAPIDesc#serverName}).
     */
    public HttpServerRegister(String serverInfo) {
        this.serverInfo = serverInfo;
    }

    /**
     * Largest request body, in bytes, any route accepts unless it sets its own with
     * {@link OperationInfo#withMaxBodySize}. A body is buffered whole in memory before its handler runs, so this is
     * what bounds the memory a single request can take. {@link #DEFAULT_MAX_BODY_SIZE} (10 MB) by default;
     * {@code Long.MAX_VALUE} lifts the limit.
     */
    public HttpServerRegister setMaxBodySize(long maxBodySize) {
        if (maxBodySize < 0) {
            throw new IllegalArgumentException(serverInfo + ": maxBodySize must be >= 0, got " + maxBodySize);
        }
        this.maxBodySize = maxBodySize;
        return this;
    }

    /**
     * The default body limit, in bytes; see {@link #setMaxBodySize(long)}.
     */
    public long getMaxBodySize() {
        return maxBodySize;
    }

    /**
     * Wraps the handlers in an interceptor: authentication, logging, timing, error mapping...
     * <pre>{@code
     * register.addRequestDecorator(handler -> (body, path, query, headers) -> {
     *     long start = System.nanoTime();
     *     return handler.consume(body, path, query, headers)      // a future: time its completion
     *             .whenComplete((result, error) -> LOGGER.info("took {} us", (System.nanoTime() - start) / 1000));
     * });
     * }</pre>
     * <b>Call it before registering the routes</b>: a handler is wrapped when {@code get}, {@code post}... is
     * called, so the routes declared before this call are not intercepted. The binary routes
     * ({@code getBin}, {@code postBin}) are never intercepted. Several decorators stack; the one added first
     * is the outermost.
     */
    public void addRequestDecorator(InterceptBuilder interceptBuilder) {
        if (this.interceptBuilder == InterceptBuilder.NULL) {
            this.interceptBuilder = interceptBuilder;
        } else {
            this.interceptBuilder = new AncapsulateInterceptBuilder(this.interceptBuilder, interceptBuilder);
        }
    }

    /**
     * Declares a route; the methods it answers are added on the returned {@link Verb}.
     *
     * @param url            the path, with {@code {name}} segments for path parameters
     * @param pathParameters a type with one field per {@code {name}}, or null when there is none. A last
     *                       {@code {name}} bound to a {@code StringArrayField} takes all the remaining segments.
     * @return the route; registering the same URL again returns the same {@code Verb}, which is how one path
     *         answers several methods
     */
    public Verb register(String url, GlobType pathParameters) {
        Verb current = verbMap.get(url);
        if (current == null) {
            Verb verb = new Verb(url, pathParameters);
            verbMap.put(url, verb);
            return verb;
        } else if (current.pathParameters != pathParameters) {
            throw new RuntimeException(serverInfo + ": Same query Type is expected for same url on different verb (" + url + ")");
        }
        return current;
    }

    /**
     * Serves the OpenAPI document at {@code GET /api} ({@code ?scope=<tag>} keeps the routes with that tag).
     * Call {@link GlobOpenApi#initOpenApiDoc(int)} once the server is started.
     */
    public void registerOpenApi(GlobOpenApi openApiDoc) {
        register("/api", null)
                .get(GetOpenApiParamType.TYPE, new HttpTreatment() {
                    public CompletableFuture<Glob> consume(Glob body, Glob pathParameters, Glob queryParameters) throws Exception {
                        String scope = queryParameters == null ? "" : queryParameters.get(GetOpenApiParamType.scope);
                        if (Strings.isNullOrEmpty(scope)) {
                            return CompletableFuture.completedFuture(openApiDoc.getOpenApiDoc());
                        }
                        return CompletableFuture.completedFuture(openApiDoc.createOpenApiDocByTags(scope));
                    }
                }); //.declareReturnType(OpenApiType.TYPE);
    }


    /**
     * Wraps a handler into another one; see {@link #addRequestDecorator(InterceptBuilder)}. Implement the
     * 4-argument form only (a lambda does): the 3-argument handlers are adapted to it.
     */
    public interface InterceptBuilder {
        /**
         * The identity: no interception.
         */
        InterceptBuilder NULL = httpTreatment -> httpTreatment;

        /** Adapts the handler, then wraps it like any other: this used to only adapt it, so a lambda interceptor
         * (which only implements the 4-argument form) was silently skipped for 3-argument handlers. */
        default HttpTreatmentWithHeader create(HttpTreatment httpTreatment) {
            return create((HttpTreatmentWithHeader) (body, url, queryParameters, headerType) ->
                    httpTreatment.consume(body, url, queryParameters));
        }

        HttpTreatmentWithHeader create(HttpTreatmentWithHeader httpTreatment);
    }

    /**
     * Options of one route and method, returned by {@code get}, {@code post}, ... on a {@link Verb}.
     */
    public interface OperationInfo {

        /**
         * Flags the route as handling sensitive data. Nothing in globs-http reads the flag in this version: it
         * does not mask or omit anything by itself.
         */
        OperationInfo withSensitiveData(boolean hasSensitiveData);

        /**
         * Declares the type of the response body, for the OpenAPI document (it becomes
         * {@code components.schemas.<type name>}). Does not change what is sent.
         */
        OperationInfo declareReturnType(GlobType globType);

        /**
         * Parses the request headers into a Glob of this type. With a 3-argument handler the lambda does not
         * receive it: use the overloads taking a header type and an {@link HttpTreatmentWithHeader} instead.
         */
        OperationInfo withHeaderType(GlobType headerType);

        /**
         * Tags of the route in the OpenAPI document; {@code GET /api?scope=<tag>} keeps only the routes with that tag.
         */
        OperationInfo declareTags(String[] tags);

        /**
         * The description of the operation, in the OpenAPI document and in the route description logged at
         * startup.
         */
        OperationInfo comment(String comment);

        /**
         * Runs the handler on this executor. By default it runs on the I/O reactor thread, which must not block:
         * pass an executor (a virtual-thread one, say) as soon as the handler does I/O or waits.
         */
        OperationInfo withExecutor(Executor executor);

        /** Largest request body this route accepts, in bytes, overriding {@link HttpServerRegister#setMaxBodySize}. */
        OperationInfo withMaxBodySize(long maxBodySize);

        /**
         * Adds a fixed header to every response of this route, error responses included. Returns nothing, so call
         * it last. A header known only per request goes through {@link GlobHttpContent#headers}.
         */
        void addHeader(String name, String value);
    }

    /**
     * The description of one route, logged as JSON for each operation when the server starts (server name, URL,
     * and the query, body and return types as {@code GSonUtils.encodeGlobType} JSON).
     */
    public static class HttpAPIDesc {
        public static final GlobType TYPE;

        public static final StringField serverName;

        public static final StringField url;

        public static final StringField verb;

        public static final StringField queryParam;

        public static final StringField body;

        public static final StringField returnType;

        public static final StringField comment;

        static {
            GlobTypeBuilder globTypeBuilder = GlobTypeBuilderFactory.create("HttpAPIDesc");
            serverName = globTypeBuilder.declareStringField("serverName");
            url = globTypeBuilder.declareStringField("url");
            verb = globTypeBuilder.declareStringField("verb");
            queryParam = globTypeBuilder.declareStringField("queryParam", IsJsonContent.UNIQUE_GLOB);
            body = globTypeBuilder.declareStringField("body", IsJsonContent.UNIQUE_GLOB);
            returnType = globTypeBuilder.declareStringField("returnType", IsJsonContent.UNIQUE_GLOB);
            comment = globTypeBuilder.declareStringField("comment");
            TYPE = globTypeBuilder.build();
        }

    }

    private static class AncapsulateInterceptBuilder implements InterceptBuilder {
        private final InterceptBuilder interceptBuilder;
        private final InterceptBuilder builder;

        public AncapsulateInterceptBuilder(InterceptBuilder interceptBuilder, InterceptBuilder builder) {
            this.interceptBuilder = interceptBuilder;
            this.builder = builder;
        }

        public HttpTreatmentWithHeader create(HttpTreatment httpTreatment) {
            return interceptBuilder.create(builder.create(httpTreatment));
        }

        public HttpTreatmentWithHeader create(HttpTreatmentWithHeader httpTreatment) {
            return interceptBuilder.create(builder.create(httpTreatment));
        }
    }


    /**
     * The methods answered on one path, from {@link HttpServerRegister#register(String, GlobType)}.
     * <p>
     * {@code get}/{@code delete} take {@code (queryType, handler)}, {@code post}/{@code put}/{@code patch} take
     * {@code (bodyType, queryType, handler)}; pass null for a type that is not needed. Each has an overload with
     * a header type, whose handler also receives the header Glob. Query parameters are matched by field name,
     * arrays comma-separated; without a query string the handler gets an empty Glob. Path and query parameters
     * can only be {@code String}, {@code Integer}, {@code Long}, {@code Boolean}, {@code Date}, {@code DateTime},
     * {@code StringArray}, {@code LongArray}, {@code Glob} or {@code GlobArray} fields: any other kind fails when
     * the server starts.
     */
    public class Verb {
        public final String url;
        public final GlobType pathParameters;
        public final Map<String, String> headers = new LinkedHashMap<>();
        // TODO: these are scoped
        public List<HttpOperation> operations = new ArrayList<>();


        public Verb(String url, GlobType pathParameters) {
            this.url = url;
            this.pathParameters = pathParameters;
        }

        /**
         * Answers GET.
         *
         * @param queryParameters the type of the query parameters, or null
         */
        public OperationInfo get(GlobType queryParameters, HttpTreatment httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.get, null, queryParameters, interceptBuilder.create(httpTreatment));
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers GET, giving the handler the request headers as a Glob of {@code headerType}: one field per header,
         * named like it and matched ignoring case ({@code "X-Api-Key"}).
         */
        public OperationInfo get(GlobType queryParameters, GlobType headerType, HttpTreatmentWithHeader httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.get, null, queryParameters, interceptBuilder.create(httpTreatment));
            operation.withHeader(headerType);
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers GET with a handler that returns {@link HttpOutputData} rather than a Glob: a stream
         * ({@code HttpOutputData.asStream(data, size, contentType, headers...)} for a file, a CSV, an image), a
         * Glob or a Glob array. The decorators of {@link #addRequestDecorator} do not apply to it.
         *
         * @param queryParameters the type of the query parameters, or null
         * @param headerType      the type of the request headers, or null
         */
        public OperationInfo getBin(GlobType queryParameters, GlobType headerType, HttpDataTreatmentWithHeader httpTreatment) {
            DefaultHttpDataOperation operation = new DefaultHttpDataOperation(HttpOp.get, null, queryParameters, httpTreatment);
            operation.withHeader(headerType);
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers POST. The JSON body is decoded into a Glob of {@code bodyParam} (null when the request has no
         * body); a body that is not valid JSON is answered 400 before the handler runs.
         */
        public OperationInfo post(GlobType bodyParam, GlobType queryParameters, HttpTreatment httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.post, bodyParam, queryParameters, interceptBuilder.create(httpTreatment));
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers POST, giving the handler the request headers as a Glob of {@code headerType}. See
         * {@link #post(GlobType, GlobType, HttpTreatment)} and {@link #get(GlobType, GlobType, HttpTreatmentWithHeader)}.
         */
        public OperationInfo post(GlobType bodyParam, GlobType paramType, GlobType headerType, HttpTreatmentWithHeader httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.post, bodyParam, paramType, interceptBuilder.create(httpTreatment));
            operation.withHeader(headerType);
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers POST with the raw request body: {@code body.asStream()} gives its {@code InputStream} and size,
         * whatever its content type (an upload, a file). The handler returns {@link HttpOutputData}, as for
         * {@link #getBin}. The decorators of {@link #addRequestDecorator} do not apply to it.
         */
        public OperationInfo postBin(GlobType queryParameters, GlobType headerType, HttpDataTreatmentWithHeader httpTreatment) {
            MutableHttpDataOperation operation = new DefaultHttpDataOperation(HttpOp.post, null, queryParameters, httpTreatment);
            operation.withHeader(headerType);
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers PUT; the body is handled as for {@link #post(GlobType, GlobType, HttpTreatment)}.
         */
        public OperationInfo put(GlobType bodyParam, GlobType queryParameters, HttpTreatment httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.put, bodyParam, queryParameters, interceptBuilder.create(httpTreatment));
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers PUT, giving the handler the request headers as a Glob of {@code headerType}.
         */
        public OperationInfo put(GlobType bodyParam, GlobType queryParameters, GlobType headerType, HttpTreatmentWithHeader httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.put, bodyParam, queryParameters, interceptBuilder.create(httpTreatment));
            operation.withHeader(headerType);
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers PATCH; the body is handled as for {@link #post(GlobType, GlobType, HttpTreatment)}.
         */
        public OperationInfo patch(GlobType bodyParam, GlobType queryParameters, HttpTreatment httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.patch, bodyParam, queryParameters, interceptBuilder.create(httpTreatment));
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers PATCH, giving the handler the request headers as a Glob of {@code headerType}.
         */
        public OperationInfo patch(GlobType bodyParam, GlobType queryParameters, GlobType headerType, HttpTreatmentWithHeader httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.patch, bodyParam, queryParameters, interceptBuilder.create(httpTreatment));
            operation.withHeader(headerType);
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers DELETE. The handler's {@code body} is null. Return {@code null} for a 204.
         */
        public OperationInfo delete(GlobType queryParameters, HttpTreatment httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.delete, null, queryParameters, interceptBuilder.create(httpTreatment));
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Answers DELETE, giving the handler the request headers as a Glob of {@code headerType}.
         */
        public OperationInfo delete(GlobType queryParameters, GlobType headerType, HttpTreatmentWithHeader httpTreatment) {
            DefaultHttpOperation operation = new DefaultHttpOperation(HttpOp.delete, null, queryParameters, interceptBuilder.create(httpTreatment));
            operation.withHeader(headerType);
            operations.add(operation);
            return new DefaultOperationInfo(operation);
        }

        /**
         * Records a header for the whole path, but it is <b>not written</b> on the responses: call
         * {@link OperationInfo#addHeader(String, String)} on what {@code get}, {@code post}, ... return instead.
         */
        public void addHeader(String name, String value) {
            headers.put(name, value);
        }

        /**
         * Internal: called by {@code GlobHttpApacheBuilder} when the server starts, to freeze the route.
         */
        public HttpReceiver complete() {
            DefaultHttpReceiver defaultHttpReceiver = new DefaultHttpReceiver(url, pathParameters, operations.toArray(new HttpOperation[0]));
            headers.forEach(defaultHttpReceiver::addHeader);
            return defaultHttpReceiver;
        }

        private class DefaultOperationInfo implements OperationInfo {
            private final MutableHttpDataOperation operation;

            public DefaultOperationInfo(MutableHttpDataOperation operation) {
                this.operation = operation;
            }

            public OperationInfo withSensitiveData(boolean hasSensitiveData) {
                operation.withSensitiveData(hasSensitiveData);
                return this;
            }

            public OperationInfo declareReturnType(GlobType type) {
                operation.withReturnType(type);
                return this;
            }

            public OperationInfo withHeaderType(GlobType headerType) {
                operation.withHeader(headerType);
                return this;
            }

            public OperationInfo declareTags(String[] tags) {
                operation.withTags(tags);
                return this;
            }

            public OperationInfo comment(String comment) {
                operation.withComment(comment);
                return this;
            }

            public OperationInfo withExecutor(Executor executor) {
                operation.withExecutor(executor);
                return this;
            }

            public OperationInfo withMaxBodySize(long maxBodySize) {
                if (maxBodySize < 0) {
                    throw new IllegalArgumentException(serverInfo + ": maxBodySize must be >= 0, got " + maxBodySize);
                }
                operation.withMaxBodySize(maxBodySize);
                return this;
            }

            public void addHeader(String name, String value) {
                operation.addHeader(name, value);
            }
        }
    }
}
