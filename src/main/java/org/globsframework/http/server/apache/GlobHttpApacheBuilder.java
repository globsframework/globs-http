package org.globsframework.http.server.apache;

import org.apache.hc.core5.function.Supplier;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpRequestMapper;
import org.apache.hc.core5.http.URIScheme;
import org.apache.hc.core5.http.impl.bootstrap.AsyncServerBootstrap;
import org.apache.hc.core5.http.impl.bootstrap.HttpAsyncServer;
import org.apache.hc.core5.http.nio.AsyncServerExchangeHandler;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http2.impl.nio.bootstrap.H2ServerBootstrap;
import org.apache.hc.core5.reactor.ListenerEndpoint;
import org.globsframework.core.model.MutableGlob;
import org.globsframework.http.HttpOperation;
import org.globsframework.http.HttpServerRegister;
import org.globsframework.json.GSonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;

/**
 * Starts an Apache HttpCore 5 server answering the routes of an {@link HttpServerRegister}.
 * <pre>{@code
 * Server started = new GlobHttpApacheBuilder(register).startAndWaitForStartup(AsyncServerBootstrap.bootstrap(), 0);
 * }</pre>
 */
public class GlobHttpApacheBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger(GlobHttpApacheBuilder.class);
    private final HttpServerRegister httpServerRegister;
    private final RequestDispatcher dispatcher;

    private final Map<String, Supplier<AsyncServerExchangeHandler>> rawHandlers = new HashMap<>();

    public GlobHttpApacheBuilder(HttpServerRegister httpServerRegister) {
        this.httpServerRegister = httpServerRegister;
        dispatcher = createDispatcher();
    }

    /**
     * Registers a raw (non-Glob) handler for an exact path, taking precedence over the
     * {@link HttpServerRegister} routes.
     */
    public GlobHttpApacheBuilder registerRawHandler(String path, Supplier<AsyncServerExchangeHandler> handler) {
        rawHandlers.put(path, handler);
        return this;
    }

    public HttpAsyncServer create(BootStratServer serverBootstrap) {
        serverBootstrap.setRequestRouter((request, context) -> {
            String path = request.getPath();
            int q = path.indexOf('?');
            if (q != -1) {
                path = path.substring(0, q);
            }
            Supplier<AsyncServerExchangeHandler> raw = rawHandlers.get(path);
            if (raw != null) {
                return raw;
            }
            return () -> createAsyncServerExchangeHandler(request, context);
        });
        return serverBootstrap.create();
    }

    public AsyncServerExchangeHandler createAsyncServerExchangeHandler(HttpRequest request, HttpContext context) {
        return new HttpRequestHttpAsyncServerExchangeTree(dispatcher, request, context);
    }

    private RequestDispatcher createDispatcher() {
        RequestDispatcher requestDispatcher = new RequestDispatcher(httpServerRegister.serverInfo);
        for (Map.Entry<String, HttpServerRegister.Verb> stringVerbEntry : httpServerRegister.verbMap.entrySet()) {
            HttpServerRegister.Verb verb = stringVerbEntry.getValue();
            GlobHttpRequestHandlerBuilder globHttpRequestHandler = new GlobHttpRequestHandlerBuilder(httpServerRegister.serverInfo, verb.complete(),
                    httpServerRegister.getMaxBodySize());
            Collection<String> path = globHttpRequestHandler.createRegExp();
            requestDispatcher.register(path, globHttpRequestHandler);

            for (HttpOperation operation : stringVerbEntry.getValue().operations) {
                MutableGlob logs = HttpServerRegister.HttpAPIDesc.TYPE.instantiate()
                        .set(HttpServerRegister.HttpAPIDesc.serverName, httpServerRegister.serverInfo)
                        .set(HttpServerRegister.HttpAPIDesc.url, stringVerbEntry.getKey())
                        .set(HttpServerRegister.HttpAPIDesc.queryParam, GSonUtils.encodeGlobType(operation.getQueryParamType()))
                        .set(HttpServerRegister.HttpAPIDesc.body, GSonUtils.encodeGlobType(operation.getBodyType()))
                        .set(HttpServerRegister.HttpAPIDesc.returnType, GSonUtils.encodeGlobType(operation.getReturnType()))
                        .set(HttpServerRegister.HttpAPIDesc.comment, operation.getComment());
                LOGGER.info(httpServerRegister.serverInfo + " Api : {}", GSonUtils.encode(logs, false));
            }
        }
        return requestDispatcher;
    }

    public Server startAndWaitForStartup(H2ServerBootstrap bootstrap, int wantedPort) {
        final HttpAsyncServer server = createH2Async(bootstrap);
        return initHttpServer(new InetSocketAddress(wantedPort), server, false);
    }

    public Server startAndWaitForStartup(H2ServerBootstrap bootstrap, int wantedPort, boolean isHttps) {
        final HttpAsyncServer server = createH2Async(bootstrap);
        return initHttpServer(new InetSocketAddress(wantedPort), server, isHttps);
    }

    public HttpAsyncServer createH2Async(H2ServerBootstrap bootstrap) {
        HttpAsyncServer server = create(new BootStratServer() {
            @Override
            public void setRequestRouter(HttpRequestMapper<Supplier<AsyncServerExchangeHandler>> requestRouter) {
                bootstrap.setRequestRouter(requestRouter);
            }

            @Override
            public HttpAsyncServer create() {
                return bootstrap.create();
            }
        });
        return server;
    }

    /**
     * Starts the server and waits until it listens.
     *
     * @param wantedPort the port, or 0 for a free one
     * @return the bound port ({@link Server#getPort()}) and the server ({@link Server#getServer()}), to stop with
     *         {@code initiateShutdown()} then {@code awaitShutdown(...)}
     */
    public Server startAndWaitForStartup(AsyncServerBootstrap bootstrap, int wantedPort) {
        return startAndWaitForStartup(bootstrap, new InetSocketAddress(wantedPort), false);
    }

    public Server startAndWaitForStartup(AsyncServerBootstrap bootstrap, int wantedPort, boolean isHttps) {
        return startAndWaitForStartup(bootstrap, new InetSocketAddress(wantedPort), isHttps);
    }

    /**
     * Starts the server and waits until it listens on the given address (host + port, port 0 for a free one).
     */
    public Server startAndWaitForStartup(AsyncServerBootstrap bootstrap, InetSocketAddress listenAddress) {
        return startAndWaitForStartup(bootstrap, listenAddress, false);
    }

    public Server startAndWaitForStartup(AsyncServerBootstrap bootstrap, InetSocketAddress listenAddress, boolean isHttps) {
        final HttpAsyncServer server = createAsync(bootstrap);
        return initHttpServer(listenAddress, server, isHttps);
    }

    public HttpAsyncServer createAsync(AsyncServerBootstrap bootstrap) {
        return create(new BootStratServer() {
            @Override
            public void setRequestRouter(HttpRequestMapper<Supplier<AsyncServerExchangeHandler>> requestRouter) {
                bootstrap.setRequestRouter(requestRouter);
            }

            @Override
            public HttpAsyncServer create() {
                return bootstrap.create();
            }
        });
    }

    private Server initHttpServer(InetSocketAddress listenAddress, HttpAsyncServer server, boolean isHttps) {
        try {
            server.start();
            Future<ListenerEndpoint> listen = server.listen(listenAddress, isHttps ? URIScheme.HTTPS : URIScheme.HTTP);
            ListenerEndpoint listenerEndpoint = listen.get();
            InetSocketAddress address = (InetSocketAddress) listenerEndpoint.getAddress();
            int port = address.getPort();
            LOGGER.info(httpServerRegister.serverInfo);
            return new Server(server, port);
        } catch (Exception e) {
            String message = " Fail to start server" + httpServerRegister.serverInfo;
            LOGGER.error(message);
            throw new RuntimeException(message, e);
        }
    }

}
