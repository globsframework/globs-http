package org.globsframework.http;

import org.apache.hc.core5.http.impl.bootstrap.AsyncServerBootstrap;
import org.apache.hc.core5.util.TimeValue;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilderFactory;
import org.globsframework.http.server.apache.GlobHttpApacheBuilder;
import org.globsframework.http.server.apache.Server;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * A response with a body used to be written, and its stream ended, from the worker thread inside sendResponse.
 * Racing with the reactor's output event, that could leave the exchange never retired, so the next request on
 * the same keep-alive connection was parked behind it; a bodiless answer (204, HttpException) then never left.
 * It hung in about a third of the runs, hence the loops.
 */
public class KeepAliveReproTest {
    private static final int RUNS = 50;
    private ExecutorService executor;
    private Server server;
    private String base;

    @Before
    public void setUp() throws Exception {
        GlobType body = GlobTypeBuilderFactory.create("ReproBody").build();
        HttpServerRegister register = new HttpServerRegister("Repro/1.0");
        executor = Executors.newVirtualThreadPerTaskExecutor();
        register.register("/ok", null).get(null, (b, p, q) -> CompletableFuture.completedFuture(body.instantiate())).withExecutor(executor);
        register.register("/empty", null).get(null, (b, p, q) -> CompletableFuture.completedFuture(null)).withExecutor(executor);
        register.register("/notFound", null).get(null, (b, p, q) -> {
            throw new org.globsframework.http.HttpException(404, "nope");
        }).withExecutor(executor);
        register.register("/post", null).post(body, null, (b, p, q) -> CompletableFuture.completedFuture(body.instantiate())).withExecutor(executor);
        server = new GlobHttpApacheBuilder(register).startAndWaitForStartup(AsyncServerBootstrap.bootstrap(), 0);
        base = "http://localhost:" + server.getPort();
    }

    @After
    public void tearDown() throws Exception {
        server.getServer().initiateShutdown();
        server.getServer().awaitShutdown(TimeValue.of(5, TimeUnit.SECONDS));
        executor.close();
    }

    @Test
    public void noContentAfterBodyOnKeepAlive() throws Exception {
        for (int i = 0; i < RUNS; i++) {
            try (HttpClient client = HttpClient.newHttpClient()) {
                Assert.assertEquals(200, get(client, "/ok"));
                Assert.assertEquals(204, get(client, "/empty"));
            }
        }
    }

    @Test
    public void httpExceptionAfterBodyOnKeepAlive() throws Exception {
        for (int i = 0; i < RUNS; i++) {
            try (HttpClient client = HttpClient.newHttpClient()) {
                Assert.assertEquals(200, get(client, "/ok"));
                Assert.assertEquals(404, get(client, "/notFound"));
            }
        }
    }

    @Test
    public void mixedSequenceOnKeepAlive() throws Exception {
        for (int i = 0; i < RUNS; i++) {
            try (HttpClient client = HttpClient.newHttpClient()) {
                Assert.assertEquals(200, post(client, "/post"));
                Assert.assertEquals(204, get(client, "/empty"));
                Assert.assertEquals(200, get(client, "/ok"));
                Assert.assertEquals(200, get(client, "/ok"));
                Assert.assertEquals(404, get(client, "/notFound"));
                Assert.assertEquals(200, get(client, "/ok"));
                Assert.assertEquals(204, get(client, "/empty"));
            }
        }
    }

    private int get(HttpClient client, String path) throws Exception {
        return send(client, HttpRequest.newBuilder(URI.create(base + path)).GET());
    }

    private int post(HttpClient client, String path) throws Exception {
        return send(client, HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));
    }

    private static int send(HttpClient client, HttpRequest.Builder request) throws Exception {
        return client.send(request.timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }
}
