package org.globsframework.http;

import org.apache.hc.client5.http.classic.methods.HttpDelete;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpHead;
import org.apache.hc.client5.http.classic.methods.HttpOptions;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.impl.bootstrap.AsyncServerBootstrap;
import org.apache.hc.core5.http.impl.bootstrap.HttpAsyncServer;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.reactor.IOReactorConfig;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.annotations.DefaultInteger;
import org.globsframework.core.metamodel.annotations.FieldName;
import org.globsframework.core.metamodel.fields.*;
import org.globsframework.core.metamodel.impl.DefaultGlobTypeBuilder;
import org.globsframework.core.model.Glob;
import org.globsframework.core.utils.Ref;
import org.globsframework.http.model.HttpBodyData;
import org.globsframework.http.model.HttpHeader;
import org.globsframework.http.model.HttpGlobResponse;
import org.globsframework.http.model.StatusCode;
import org.globsframework.http.server.apache.GlobHttpApacheBuilder;
import org.globsframework.http.server.apache.Server;
import org.globsframework.json.GSonUtils;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Behaviour of a running server that the other test classes leave out: what the dispatcher does with a request it
 * has no handler for, bodies larger than one reactor buffer in both directions, the executor and interceptor
 * hooks, and how query parameters and headers are typed. The javadoc of a test that pins down a former bug says
 * what the code used to do.
 */
public class ServerBehaviourTest {
    private AsyncServerBootstrap bootstrap;
    private HttpAsyncServer server;
    private int port;
    private HttpServerRegister httpServerRegister;

    @Before
    public void init() {
        bootstrap = AsyncServerBootstrap.bootstrap()
                .setIOReactorConfig(IOReactorConfig.custom()
                        .setSoReuseAddress(true)
                        .setSoTimeout(15000, TimeUnit.MILLISECONDS)
                        .build());
        httpServerRegister = new HttpServerRegister("TestServer/1.1");
    }

    @After
    public void tearDown() throws InterruptedException {
        if (server != null) {
            server.initiateShutdown();
            server.awaitShutdown(TimeValue.of(10, TimeUnit.SECONDS));
        }
    }

    // ---- dispatch

    @Test
    public void anUnknownPathIsRefused() throws IOException {
        httpServerRegister.register("/known", null).get(null, (body, url, query) -> ok("known"));
        start();

        Assert.assertEquals(403, call(new HttpGet(url("/unknown"))).code());
        Assert.assertEquals(403, call(new HttpGet(url("/"))).code());
    }

    @Test
    public void anExactRouteDoesNotMatchALongerPath() throws IOException {
        httpServerRegister.register("/item/{id}", ItemUrl.TYPE)
                .get(null, (body, url, query) -> ok("item " + url.get(ItemUrl.id)));
        start();

        Assert.assertEquals("item 7", call(new HttpGet(url("/item/7"))).value());
        Assert.assertEquals(403, call(new HttpGet(url("/item/7/extra"))).code());
        Assert.assertEquals(403, call(new HttpGet(url("/item"))).code());
    }

    @Test
    public void routesOfTheSameLengthAreToldApartByTheirLiterals() throws IOException {
        httpServerRegister.register("/a/{id}/x", ItemUrl.TYPE)
                .get(null, (body, url, query) -> ok("x" + url.get(ItemUrl.id)));
        httpServerRegister.register("/a/{id}/y", ItemUrl.TYPE)
                .get(null, (body, url, query) -> ok("y" + url.get(ItemUrl.id)));
        start();

        Assert.assertEquals("x1", call(new HttpGet(url("/a/1/x"))).value());
        Assert.assertEquals("y2", call(new HttpGet(url("/a/2/y"))).value());
        Assert.assertEquals(403, call(new HttpGet(url("/a/3/z"))).code());
    }

    @Test
    public void anExactRouteWinsOverAWildcardOne() throws IOException {
        httpServerRegister.register("/files/{path}", FilesUrl.TYPE)
                .get(null, (body, url, query) -> ok("wildcard " + String.join("|", url.get(FilesUrl.path))));
        httpServerRegister.register("/files/readme", null)
                .get(null, (body, url, query) -> ok("exact"));
        start();

        Assert.assertEquals("exact", call(new HttpGet(url("/files/readme"))).value());
        Assert.assertEquals("wildcard a", call(new HttpGet(url("/files/a"))).value());
        Assert.assertEquals("wildcard a|b|c", call(new HttpGet(url("/files/a/b/c"))).value());
        // longer than the exact route: falls back to the wildcard
        Assert.assertEquals("wildcard readme|more", call(new HttpGet(url("/files/readme/more"))).value());
    }

    /** createRoute used to put path values in the URL unencoded: a space gave an invalid request URI. */
    @Test
    public void pathValuesBuiltByCreateRouteRoundTrip() throws IOException {
        httpServerRegister.register("/name/{name}", NameUrl.TYPE)
                .get(null, (body, url, query) -> ok(url.get(NameUrl.name)));
        httpServerRegister.register("/files/{path}", FilesUrl.TYPE)
                .get(null, (body, url, query) -> ok(String.join("|", url.get(FilesUrl.path))));
        start();

        String value = "a b/c?d#e%f+g&é";
        String route = GlobHttpUtils.createRoute("/name/{name}", NameUrl.TYPE.instantiate().set(NameUrl.name, value));
        Assert.assertEquals(value, call(new HttpGet(url(route))).value());

        String files = GlobHttpUtils.createRoute("/files/{path}",
                FilesUrl.TYPE.instantiate().set(FilesUrl.path, new String[]{"my dir", "a/b.txt"}));
        Assert.assertEquals("my dir|a/b.txt", call(new HttpGet(url(files))).value());
    }

    @Test
    public void headIsRefused() throws IOException {
        httpServerRegister.register("/r", null).get(null, (body, url, query) -> ok("r"));
        start();

        Assert.assertEquals(403, call(new HttpHead(url("/r"))).code());
    }

    @Test
    public void optionsWithoutAHandlerAnswersOk() throws IOException {
        httpServerRegister.register("/r", null).get(null, (body, url, query) -> ok("r"));
        start();

        Resp resp = call(new HttpOptions(url("/r")));
        Assert.assertEquals(200, resp.code());
        Assert.assertEquals("", resp.body());
    }

    /**
     * {@code GlobHttpRequestHandlerBuilder.create} used to throw an {@code IllegalStateException} ("No route for …")
     * out of {@code handleRequest}; httpcore dropped the connection without a status line, and the client, seeing
     * a {@code NoHttpResponseException}, silently retried the request.
     */
    @Test
    public void aMethodTheRouteDoesNotDeclareIsA405() throws IOException {
        httpServerRegister.register("/r", null).get(null, (body, url, query) -> ok("r"));
        start();

        Resp resp = call(new HttpDelete(url("/r")), 5);
        Assert.assertEquals(405, resp.code());
        Assert.assertEquals("GET, OPTIONS", resp.header("Allow"));
        // with a body too, which nothing reads
        Assert.assertEquals(405, call(postJson("/r", "{\"value\":\"" + "z".repeat(200_000) + "\"}"), 5).code());
        // and the server is still there
        Assert.assertEquals("r", call(new HttpGet(url("/r"))).value());
    }

    /** The 403 used to be sent with no handler behind it, so the body that followed hit a null handler. */
    @Test
    public void anUnknownPathIsRefusedEvenWithABody() throws IOException {
        httpServerRegister.register("/known", null).get(null, (body, url, query) -> ok("known"));
        start();

        Assert.assertEquals(403, call(postJson("/unknown", "{\"value\":\"v\"}"), 5).code());
        Assert.assertEquals(403, call(postJson("/unknown", "{\"value\":\"" + "z".repeat(200_000) + "\"}"), 5).code());
        Assert.assertEquals("known", call(new HttpGet(url("/known"))).value());
    }

    @Test
    public void severalVerbsShareOneUrl() throws IOException {
        HttpServerRegister.Verb first = httpServerRegister.register("/shared/{id}", ItemUrl.TYPE);
        HttpServerRegister.Verb second = httpServerRegister.register("/shared/{id}", ItemUrl.TYPE);
        Assert.assertSame(first, second);
        first.get(null, (body, url, query) -> ok("get " + url.get(ItemUrl.id)));
        second.post(Value.TYPE, null, (body, url, query) -> ok("post " + url.get(ItemUrl.id) + " " + body.get(Value.value)));
        start();

        Assert.assertEquals("get 1", call(new HttpGet(url("/shared/1"))).value());
        HttpPost post = new HttpPost(url("/shared/2"));
        post.setEntity(new StringEntity("{\"value\":\"v\"}", ContentType.APPLICATION_JSON));
        Assert.assertEquals("post 2 v", call(post).value());
    }

    @Test(expected = RuntimeException.class)
    public void oneUrlCannotHaveTwoPathParameterTypes() {
        httpServerRegister.register("/conflict/{id}", ItemUrl.TYPE);
        httpServerRegister.register("/conflict/{id}", FilesUrl.TYPE);
    }

    // ---- bodies

    @Test
    public void aRequestBodySpreadOverSeveralBuffersIsReassembled() throws IOException {
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        // ~37 KB, several reactor buffers; multi-byte characters so that some straddle a buffer boundary
        String large = "àéîõü-€-".repeat(2_500);
        Resp resp = call(postJson("/echo", GSonUtils.encode(Value.TYPE.instantiate().set(Value.value, large), false)));
        Assert.assertEquals(200, resp.code());
        Assert.assertEquals(large, resp.value());
    }

    /**
     * httpcore stops reading a body once its initial HTTP/1.1 flow-control window (64 KB) is used up, until the
     * handler grants more in {@code updateCapacityToReceiveData}. That method used to be empty: past ~64 KB the
     * handler waited for a {@code streamEnd} that never came, and the connection died on the socket timeout
     * (measured on httpcore 5.4.3: 66 000 bytes went through, 100 000 never did).
     */
    @Test
    public void aRequestBodyLargerThanTheFlowControlWindowIsRead() throws IOException {
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        for (int size : new int[]{100_000, 3_000_000}) {
            String large = "x".repeat(size);
            Resp resp = call(postJson("/echo", GSonUtils.encode(Value.TYPE.instantiate().set(Value.value, large), false)), 5);
            Assert.assertEquals(200, resp.code());
            Assert.assertEquals(large, resp.value());
        }
    }

    @Test
    public void aChunkedRequestBodyLargerThanTheFlowControlWindowIsRead() throws IOException {
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        String large = "y".repeat(500_000);
        byte[] json = GSonUtils.encode(Value.TYPE.instantiate().set(Value.value, large), false)
                .getBytes(StandardCharsets.UTF_8);
        HttpPost post = new HttpPost(url("/echo"));
        post.setEntity(new InputStreamEntity(new ByteArrayInputStream(json), -1, ContentType.APPLICATION_JSON));
        Resp resp = call(post, 5);
        Assert.assertEquals(200, resp.code());
        Assert.assertEquals(large, resp.value());
    }

    @Test
    public void aChunkedRequestBodyIsRead() throws IOException {
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        byte[] json = "{\"value\":\"chunked\"}".getBytes(StandardCharsets.UTF_8);
        HttpPost post = new HttpPost(url("/echo"));
        // -1: no Content-Length, the client sends Transfer-Encoding: chunked
        post.setEntity(new InputStreamEntity(new ByteArrayInputStream(json), -1, ContentType.APPLICATION_JSON));
        Resp resp = call(post);
        Assert.assertEquals(200, resp.code());
        Assert.assertEquals("chunked", resp.value());
    }

    // ---- body size limit

    /** {"value":"xxx…"}: 12 bytes of JSON around the value. */
    private static String jsonOfSize(int size) {
        String json = "{\"value\":\"" + "x".repeat(size - 12) + "\"}";
        Assert.assertEquals(size, json.length());
        return json;
    }

    @Test
    public void aBodyOverTheServerLimitIsRefusedWith413() throws IOException {
        httpServerRegister.setMaxBodySize(1000);
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok("" + body.get(Value.value).length()));
        start();

        Assert.assertEquals("988", call(postJson("/echo", jsonOfSize(1000))).value());
        Assert.assertEquals(413, call(postJson("/echo", jsonOfSize(1001))).code());
        // past the flow-control window: the rest of the body is drained, not left to stall the connection
        Assert.assertEquals(413, call(postJson("/echo", jsonOfSize(3_000_000)), 5).code());
    }

    @Test
    public void aChunkedBodyOverTheLimitIsRefusedWith413() throws IOException {
        httpServerRegister.setMaxBodySize(1000);
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        for (int size : new int[]{1001, 500_000}) {
            HttpPost post = new HttpPost(url("/echo"));
            post.setEntity(new InputStreamEntity(new ByteArrayInputStream(jsonOfSize(size).getBytes(StandardCharsets.UTF_8)),
                    -1, ContentType.APPLICATION_JSON));
            Assert.assertEquals(413, call(post, 5).code());
        }
    }

    @Test
    public void aRouteLimitOverridesTheServerOne() throws IOException {
        httpServerRegister.setMaxBodySize(1000);
        httpServerRegister.register("/big", null)
                .post(Value.TYPE, null, (body, url, query) -> ok("big"))
                .withMaxBodySize(100_000);
        httpServerRegister.register("/small", null)
                .post(Value.TYPE, null, (body, url, query) -> ok("small"))
                .withMaxBodySize(20);
        httpServerRegister.register("/default", null)
                .post(Value.TYPE, null, (body, url, query) -> ok("default"));
        start();

        Assert.assertEquals("big", call(postJson("/big", jsonOfSize(100_000))).value());
        Assert.assertEquals(413, call(postJson("/big", jsonOfSize(100_001))).code());
        Assert.assertEquals("small", call(postJson("/small", jsonOfSize(20))).value());
        Assert.assertEquals(413, call(postJson("/small", jsonOfSize(21))).code());
        Assert.assertEquals(413, call(postJson("/default", jsonOfSize(1001))).code());
    }

    @Test
    public void aBodyWithinTheLimitIsUnaffectedByAnEarlier413() throws Exception {
        httpServerRegister.setMaxBodySize(1000);
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        // one client, so the second request goes over the connection the first one was refused on
        try (CloseableHttpClient client = HttpClients.custom().disableAutomaticRetries().build()) {
            int refused = client.execute(postJson("/echo", jsonOfSize(200_000)), response -> {
                EntityUtils.consume(response.getEntity());
                return response.getCode();
            });
            Assert.assertEquals(413, refused);
            String accepted = client.execute(postJson("/echo", "{\"value\":\"ok\"}"),
                    response -> EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
            Assert.assertEquals("ok", GSonUtils.decode(accepted, Value.TYPE).get(Value.value));
        }
    }

    @Test
    public void theDefaultLimitIsTenMegabytes() throws IOException {
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok("" + body.get(Value.value).length()));
        start();

        int limit = (int) HttpServerRegister.DEFAULT_MAX_BODY_SIZE;
        Assert.assertEquals(10 * 1024 * 1024, limit);
        Assert.assertEquals("" + (limit - 12), call(postJson("/echo", jsonOfSize(limit)), 10).value());
        Assert.assertEquals(413, call(postJson("/echo", jsonOfSize(limit + 1)), 10).code());
    }

    @Test(expected = IllegalArgumentException.class)
    public void aNegativeLimitIsRejected() {
        httpServerRegister.setMaxBodySize(-1);
    }

    /**
     * A body that arrives in one buffer is decoded through an anonymous {@code Reader} in
     * {@code DefaultGlobHttpRequestHandler.consumeRequest}. Its {@code read} used to answer 0 instead of -1 once
     * the buffer was drained, so Gson asked again forever on a truncated document — spinning the I/O reactor
     * thread, which a handful of such requests was enough to do to every reactor thread.
     */
    @Test
    public void aMalformedJsonBodyIsABadRequest() throws IOException {
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        Assert.assertEquals(400, call(postJson("/echo", "{\"value\": "), 5).code());
        Assert.assertEquals(400, call(postJson("/echo", "{"), 5).code());
    }

    @Test
    public void malformedBodiesDoNotHoldTheReactorThreads() throws IOException {
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        // more than there are reactor threads (one per core by default)
        for (int i = 0; i < Runtime.getRuntime().availableProcessors() + 2; i++) {
            Assert.assertEquals(400, call(postJson("/echo", "{\"value\": \"unterminated"), 5).code());
        }
        Assert.assertEquals("still served", call(postJson("/echo", "{\"value\":\"still served\"}"), 5).value());
    }

    /**
     * A body in several buffers is decoded in {@code streamEnd}, inside the executor's {@code Runnable}; there used
     * to be no try/catch around {@code GSonUtils.decode}, so the exception left the handler instead of becoming an
     * answer, and httpcore dropped the connection.
     */
    @Test
    public void aMalformedChunkedJsonBodyIsABadRequest() throws IOException {
        httpServerRegister.register("/echo", null)
                .post(Value.TYPE, null, (body, url, query) -> ok(body.get(Value.value)));
        start();

        HttpPost post = new HttpPost(url("/echo"));
        post.setEntity(new InputStreamEntity(new ByteArrayInputStream("{\"value\": ".getBytes(StandardCharsets.UTF_8)),
                -1, ContentType.APPLICATION_JSON));
        Assert.assertEquals(400, call(post, 5).code());
    }

    @Test
    public void aLargeResponseIsSentWhole() throws IOException {
        // several MB: more than the growing output buffers and more than the socket accepts in one write
        String large = "0123456789abcdef".repeat(300_000);
        httpServerRegister.register("/large", null).get(null, (body, url, query) -> ok(large));
        start();

        Resp resp = call(new HttpGet(url("/large")));
        Assert.assertEquals(200, resp.code());
        Assert.assertEquals(large.length(), resp.value().length());
        Assert.assertEquals(large, resp.value());
    }

    @Test
    public void aLargeStreamResponseIsSentWhole() throws IOException {
        byte[] data = new byte[1_000_000];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        httpServerRegister.register("/bin", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asStream(new ByteArrayInputStream(data), data.length)));
        start();

        try (CloseableHttpClient client = HttpClients.createDefault()) {
            byte[] received = client.execute(new HttpGet(url("/bin")), response -> {
                Assert.assertEquals(200, response.getCode());
                return EntityUtils.toByteArray(response.getEntity());
            });
            Assert.assertArrayEquals(data, received);
        }
    }

    @Test
    public void aStreamResponseCarriesItsContentType() throws IOException {
        byte[] csv = "id;name\n1;a\n".getBytes(StandardCharsets.UTF_8);
        httpServerRegister.register("/csv", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asStream(new ByteArrayInputStream(csv), csv.length, "text/csv; charset=UTF-8")));
        httpServerRegister.register("/json", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asStream(new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)), 2)));
        start();

        Resp resp = call(new HttpGet(url("/csv")));
        Assert.assertEquals(200, resp.code());
        Assert.assertEquals("id;name\n1;a\n", resp.body());
        Assert.assertEquals("text/csv; charset=UTF-8", resp.header("Content-Type"));

        // without a content type: still application/json, as before
        Assert.assertTrue(call(new HttpGet(url("/json"))).header("Content-Type").startsWith("application/json"));
    }

    @Test
    public void aStreamResponseCarriesItsHeaders() throws IOException {
        byte[] pdf = "%PDF-1.7".getBytes(StandardCharsets.US_ASCII);
        httpServerRegister.register("/download", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asStream(new ByteArrayInputStream(pdf), pdf.length, "application/pdf",
                                HttpHeader.create("Content-Disposition", "attachment; filename=\"report.pdf\""),
                                HttpHeader.create("X-Tag", "a"),
                                HttpHeader.create("X-Tag", "b"))));
        httpServerRegister.register("/emptyDownload", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asStream(new ByteArrayInputStream(new byte[0]), 0, "application/pdf",
                                HttpHeader.create("ETag", "\"e1\""))));
        start();

        try (CloseableHttpClient client = HttpClients.createDefault()) {
            client.execute(new HttpGet(url("/download")), response -> {
                Assert.assertEquals(200, response.getCode());
                Assert.assertArrayEquals(pdf, EntityUtils.toByteArray(response.getEntity()));
                Assert.assertEquals("application/pdf", response.getFirstHeader("Content-Type").getValue());
                Assert.assertEquals("attachment; filename=\"report.pdf\"",
                        response.getFirstHeader("Content-Disposition").getValue());
                Assert.assertEquals(List.of("a", "b"),
                        Arrays.stream(response.getHeaders("X-Tag")).map(Header::getValue).toList());
                return null;
            });
        }

        // an empty stream is a 204, and its headers still go out
        Resp empty = call(new HttpGet(url("/emptyDownload")));
        Assert.assertEquals(204, empty.code());
        Assert.assertEquals("\"e1\"", empty.header("ETag"));
    }

    /**
     * The server owns the stream of an {@code asStream} response: it must close it once it has read it to
     * the end — for a file, the descriptor would otherwise stay open. A zero-size stream is never read, so
     * it is closed right away (the answer is a 204).
     */
    @Test
    public void aStreamResponseIsClosedOnceFullySent() throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        byte[] data = "streamed data".getBytes(StandardCharsets.UTF_8);
        InputStream in = new ByteArrayInputStream(data) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
        AtomicBoolean emptyClosed = new AtomicBoolean();
        InputStream empty = new ByteArrayInputStream(new byte[0]) {
            @Override
            public void close() throws IOException {
                emptyClosed.set(true);
                super.close();
            }
        };
        httpServerRegister.register("/file", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asStream(in, data.length, "text/plain")));
        httpServerRegister.register("/empty", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asStream(empty, 0, "text/plain")));
        start();

        Resp resp = call(new HttpGet(url("/file")));
        Assert.assertEquals(200, resp.code());
        Assert.assertEquals("streamed data", resp.body());
        // the client may have its Content-Length before the server's last read returned -1: wait for the close
        waitFor(closed, "stream not closed after a full send");

        Assert.assertEquals(204, call(new HttpGet(url("/empty"))).code());
        Assert.assertTrue("zero-size stream not closed", emptyClosed.get());
    }

    /**
     * A client that disconnects before the end of a stream response must not leave the stream open: the
     * exchange fails and {@code failed()} closes the stream instead of waiting for a last read that will
     * never come.
     */
    @Test
    public void aStreamResponseIsClosedWhenTheClientDisconnects() throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        // endless: the server is still sending when the client goes away
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                return 'x';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                Arrays.fill(b, off, off + len, (byte) 'x');
                return len;
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };
        httpServerRegister.register("/endless", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asStream(endless, 100_000_000L, "application/octet-stream")));
        start();

        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write("GET /endless HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            // read some of the body, then drop the connection
            InputStream socketIn = socket.getInputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            while (total < 128 * 1024) {
                int read = socketIn.read(buf);
                if (read < 0) {
                    break;
                }
                total += read;
            }
        }
        waitFor(closed, "stream not closed after the client disconnected");
    }

    @Test
    public void aGlobArrayIsAJsonArray() throws IOException {
        httpServerRegister.register("/array", null)
                .getBin(null, null, (body, url, query, header) -> CompletableFuture.completedFuture(
                        HttpOutputData.asGlobArray(new Glob[]{
                                Value.TYPE.instantiate().set(Value.value, "a"),
                                Value.TYPE.instantiate().set(Value.value, "b")})));
        start();

        Resp resp = call(new HttpGet(url("/array")));
        Assert.assertEquals(200, resp.code());
        Assert.assertEquals("[{\"value\":\"a\"},{\"value\":\"b\"}]", resp.body());
        Assert.assertTrue(resp.header("Content-Type").startsWith("application/json"));
    }

    // ---- HttpGlobResponse

    @Test
    public void aGlobResponseCanCarryAnArrayBody() throws IOException {
        httpServerRegister.register("/created", null)
                .get(null, (body, url, query) -> CompletableFuture.completedFuture(ArrayResponse.TYPE.instantiate()
                        .set(ArrayResponse.status, 207)
                        .set(ArrayResponse.data, new Glob[]{Value.TYPE.instantiate().set(Value.value, "x")})));
        start();

        Resp resp = call(new HttpGet(url("/created")));
        Assert.assertEquals(207, resp.code());
        Assert.assertEquals("[{\"value\":\"x\"}]", resp.body());
    }

    @Test
    public void aGlobResponseWithoutBodyNorStatusIs204() throws IOException {
        httpServerRegister.register("/nothing", null)
                .get(null, (body, url, query) -> CompletableFuture.completedFuture(ArrayResponse.TYPE.instantiate()));
        start();

        Assert.assertEquals(204, call(new HttpGet(url("/nothing"))).code());
    }

    @Test
    public void aGlobResponseWithoutBodyKeepsItsStatus() throws IOException {
        httpServerRegister.register("/accepted", null)
                .get(null, (body, url, query) -> CompletableFuture.completedFuture(ArrayResponse.TYPE.instantiate()
                        .set(ArrayResponse.status, 202)));
        start();

        Resp resp = call(new HttpGet(url("/accepted")));
        Assert.assertEquals(202, resp.code());
        Assert.assertEquals("", resp.body());
    }

    /**
     * Every other response goes through {@code sendHttpResponse}, which writes the headers declared with
     * {@code addHeader}; {@code responseCustomHttpContent} used to call {@code responseChannel.sendResponse} directly.
     */
    @Test
    public void aGlobResponseCarriesTheDeclaredHeaders() throws IOException {
        httpServerRegister.register("/created", null)
                .get(null, (body, url, query) -> CompletableFuture.completedFuture(ArrayResponse.TYPE.instantiate()
                        .set(ArrayResponse.status, 201)
                        .set(ArrayResponse.data, new Glob[0])))
                .addHeader("X-Served-By", "globs");
        start();

        Resp resp = call(new HttpGet(url("/created")));
        Assert.assertEquals(201, resp.code());
        Assert.assertEquals("globs", resp.header("X-Served-By"));
    }

    // ---- executor and interceptor

    @Test
    public void theHandlerRunsOnTheDeclaredExecutor() throws IOException {
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "globs-http-test-worker"));
        try {
            httpServerRegister.register("/where", null)
                    .get(null, (body, url, query) -> ok(Thread.currentThread().getName()))
                    .withExecutor(executor);
            start();

            Assert.assertEquals("globs-http-test-worker", call(new HttpGet(url("/where"))).value());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void aBlockingHandlerOnAnExecutorDoesNotHoldBackOtherRoutes() throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            httpServerRegister.register("/slow", null)
                    .get(null, (body, url, query) -> {
                        release.get(10, TimeUnit.SECONDS);
                        return ok("slow");
                    })
                    .withExecutor(executor);
            httpServerRegister.register("/fast", null).get(null, (body, url, query) -> ok("fast"));
            start();

            CompletableFuture<Resp> slow = CompletableFuture.supplyAsync(() -> {
                try {
                    return call(new HttpGet(url("/slow")));
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
            Assert.assertEquals("fast", call(new HttpGet(url("/fast"))).value());
            Assert.assertFalse(slow.isDone());

            release.complete(null);
            Assert.assertEquals("slow", slow.get(10, TimeUnit.SECONDS).value());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void anInterceptorWrapsHandlersRegisteredAfterIt() throws IOException {
        httpServerRegister.register("/before", null)
                .get(null, TokenHeader.TYPE, (body, url, query, header) -> ok("before"));
        httpServerRegister.addRequestDecorator(requireToken());
        httpServerRegister.register("/after", null)
                .get(null, TokenHeader.TYPE, (body, url, query, header) -> ok("after"));
        start();

        Assert.assertEquals("registered earlier: not wrapped", "before", call(new HttpGet(url("/before"))).value());
        Assert.assertEquals(401, call(new HttpGet(url("/after"))).code());
        HttpGet withToken = new HttpGet(url("/after"));
        withToken.addHeader("X-Token", "secret");
        Assert.assertEquals("after", call(withToken).value());
    }

    @Test
    public void interceptorsNestInDeclarationOrder() throws IOException {
        StringBuilder trace = new StringBuilder();
        httpServerRegister.addRequestDecorator(tracing(trace, "outer"));
        httpServerRegister.addRequestDecorator(tracing(trace, "inner"));
        httpServerRegister.register("/traced", null)
                .get(null, TokenHeader.TYPE, (body, url, query, header) -> {
                    trace.append("handler ");
                    return ok("traced");
                });
        start();

        Assert.assertEquals("traced", call(new HttpGet(url("/traced"))).value());
        Assert.assertEquals("outer inner handler ", trace.toString());
    }

    /**
     * {@code InterceptBuilder} is a functional interface whose abstract method takes the 4-argument treatment;
     * the 3-argument one goes through its {@code default create(HttpTreatment)}, which adapts the treatment and
     * used to return it without ever calling the interceptor. So a lambda interceptor never saw the handlers
     * written with the 3-argument form — the one the README shows.
     */
    @Test
    public void anInterceptorAlsoWrapsThreeArgumentHandlers() throws IOException {
        httpServerRegister.addRequestDecorator(requireToken());
        httpServerRegister.register("/three", null)
                .get(null, (body, url, query) -> ok("three"))
                .withHeaderType(TokenHeader.TYPE);
        start();

        Assert.assertEquals(401, call(new HttpGet(url("/three"))).code());
    }

    private static HttpServerRegister.InterceptBuilder requireToken() {
        return treatment -> (body, url, query, header) -> {
            if (header == null || !"secret".equals(header.get(TokenHeader.token))) {
                throw new HttpException(401, "missing token");
            }
            return treatment.consume(body, url, query, header);
        };
    }

    private static HttpServerRegister.InterceptBuilder tracing(StringBuilder trace, String name) {
        return treatment -> (body, url, query, header) -> {
            trace.append(name).append(' ');
            return treatment.consume(body, url, query, header);
        };
    }

    // ---- typed query parameters and headers

    @Test
    public void queryParametersAreConvertedToTheirFieldType() throws IOException {
        Ref<Glob> seen = new Ref<>();
        httpServerRegister.register("/q", null)
                .get(QueryTypes.TYPE, (body, url, query) -> {
                    seen.set(query);
                    return ok("q");
                });
        start();

        call(new HttpGet(url("/q?count=3&big=12345678901&flag=true&text=a%20b%26c&ids=1,2&ids=3")));
        Glob query = seen.get();
        Assert.assertEquals(3, query.get(QueryTypes.count, 0));
        Assert.assertEquals(12345678901L, query.get(QueryTypes.big, 0L));
        Assert.assertTrue(query.get(QueryTypes.flag, false));
        Assert.assertEquals("url-decoded", "a b&c", query.get(QueryTypes.text));
        Assert.assertArrayEquals("comma-separated and repeated", new long[]{1, 2, 3}, query.get(QueryTypes.ids));
    }

    /**
     * {@code GlobHttpUtils.createConverter} knows Integer, Long, Boolean, String, Date, DateTime, StringArray,
     * LongArray and the Glob kinds, but not Double, BigDecimal or the other arrays — while {@code GlobOpenApi}
     * happily documents a Double query parameter. At least it fails when the server is built, naming the field,
     * rather than on the first request.
     */
    @Test
    public void anUnsupportedQueryParameterKindFailsWhenTheServerIsBuilt() {
        httpServerRegister.register("/d", null).get(DoubleQuery.TYPE, (body, url, query) -> ok("d"));
        try {
            start();
            Assert.fail("a Double query parameter is not supported");
        } catch (RuntimeException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("DoubleQuery.ratio"));
        }
    }

    @Test
    public void anUnknownQueryParameterIsIgnored() throws IOException {
        Ref<Glob> seen = new Ref<>();
        httpServerRegister.register("/q", null)
                .get(QueryTypes.TYPE, (body, url, query) -> {
                    seen.set(query);
                    return ok("q");
                });
        start();

        Assert.assertEquals(200, call(new HttpGet(url("/q?nope=1&count=4"))).code());
        Assert.assertEquals(4, seen.get().get(QueryTypes.count, 0));
    }

    @Test
    public void aQueryParameterIsMatchedOnItsFieldNameAnnotation() throws IOException {
        Ref<Glob> seen = new Ref<>();
        httpServerRegister.register("/q", null)
                .get(QueryTypes.TYPE, (body, url, query) -> {
                    seen.set(query);
                    return ok("q");
                });
        start();

        call(new HttpGet(url("/q?page-size=25")));
        Assert.assertEquals(25, seen.get().get(QueryTypes.pageSize, 0));
    }

    @Test
    public void declaredDefaultsApplyWhenTheQueryHasOtherParameters() throws IOException {
        Ref<Glob> seen = new Ref<>();
        httpServerRegister.register("/q", null)
                .get(QueryTypes.TYPE, (body, url, query) -> {
                    seen.set(query);
                    return ok("q");
                });
        start();

        call(new HttpGet(url("/q?flag=false")));
        Assert.assertEquals(10, seen.get().get(QueryTypes.count, 0));
    }

    /**
     * {@code DefaultParamProcessor.treat} answered {@code instantiateWithDefaults()} for a non-empty query string,
     * but null for an absent one, which {@code DefaultHttpOperation} replaced with a plain {@code instantiate()}:
     * the default of {@code count} depended on whether some unrelated parameter was sent.
     */
    @Test
    public void declaredDefaultsApplyWithoutAnyQueryString() throws IOException {
        Ref<Glob> seen = new Ref<>();
        httpServerRegister.register("/q", null)
                .get(QueryTypes.TYPE, (body, url, query) -> {
                    seen.set(query);
                    return ok("q");
                });
        start();

        call(new HttpGet(url("/q")));
        Assert.assertEquals(10, seen.get().get(QueryTypes.count, 0));
    }

    @Test
    public void headersAreConvertedToTheirFieldType() throws IOException {
        Ref<Glob> seen = new Ref<>();
        httpServerRegister.register("/h", null)
                .get(null, TypedHeader.TYPE, (body, url, query, header) -> {
                    seen.set(header);
                    return ok("h");
                });
        start();

        HttpGet get = new HttpGet(url("/h"));
        get.addHeader("X-Count", "12");
        get.addHeader("X-Big", "9876543210");
        get.addHeader("X-Flag", "true");
        get.addHeader("X-Other", "ignored");
        call(get);

        Glob header = seen.get();
        Assert.assertEquals(12, header.get(TypedHeader.count, 0));
        Assert.assertEquals(9876543210L, header.get(TypedHeader.big, 0L));
        Assert.assertTrue(header.get(TypedHeader.flag, false));
    }

    @Test
    public void absentHeadersLeaveTheirFieldUnset() throws IOException {
        Ref<Glob> seen = new Ref<>();
        httpServerRegister.register("/h", null)
                .get(null, TypedHeader.TYPE, (body, url, query, header) -> {
                    seen.set(header);
                    return ok("h");
                });
        start();

        call(new HttpGet(url("/h")));
        Assert.assertNotNull(seen.get());
        Assert.assertFalse(seen.get().isSet(TypedHeader.count));
        Assert.assertFalse(seen.get().isSet(TypedHeader.flag));
    }

    // ---- helpers

    private static CompletableFuture<Glob> ok(String value) {
        return CompletableFuture.completedFuture(Value.TYPE.instantiate().set(Value.value, value));
    }

    private static void waitFor(AtomicBoolean flag, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!flag.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        Assert.assertTrue(message, flag.get());
    }

    private void start() {
        Server serverInstance = new GlobHttpApacheBuilder(httpServerRegister).startAndWaitForStartup(bootstrap, 0);
        server = serverInstance.getServer();
        port = serverInstance.getPort();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpPost postJson(String path, String json) {
        HttpPost post = new HttpPost(url(path));
        post.setEntity(new StringEntity(json, ContentType.APPLICATION_JSON));
        return post;
    }

    private static Resp call(HttpUriRequestBase request) throws IOException {
        return call(request, 30);
    }

    /** No automatic retry, so a dropped connection is seen as one; a bounded wait, so a stuck server fails the test. */
    private static Resp call(HttpUriRequestBase request, int responseTimeoutSeconds) throws IOException {
        request.setConfig(RequestConfig.custom()
                .setResponseTimeout(Timeout.ofSeconds(responseTimeoutSeconds))
                .build());
        try (CloseableHttpClient client = HttpClients.custom().disableAutomaticRetries().build()) {
            return client.execute(request, response -> {
                Map<String, String> headers = new HashMap<>();
                for (Header header : response.getHeaders()) {
                    headers.put(header.getName().toLowerCase(Locale.ROOT), header.getValue());
                }
                String body = response.getEntity() == null ? "" :
                        EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                return new Resp(response.getCode(), body, headers);
            });
        }
    }

    record Resp(int code, String body, Map<String, String> headers) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        /** The {@code value} of a {@link Value} body, after checking the call succeeded. */
        String value() {
            Assert.assertEquals("body: " + body, 200, code);
            return GSonUtils.decode(body, Value.TYPE).get(Value.value);
        }
    }

    // ---- types

    public static class Value {
        public static final GlobType TYPE;
        public static final StringField value;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("Value");
            value = builder.declareStringField("value");
            TYPE = builder.build();
        }
    }

    public static class ItemUrl {
        public static final GlobType TYPE;
        public static final LongField id;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("ItemUrl");
            id = builder.declareLongField("id");
            TYPE = builder.build();
        }
    }

    public static class NameUrl {
        public static final GlobType TYPE;
        public static final StringField name;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("NameUrl");
            name = builder.declareStringField("name");
            TYPE = builder.build();
        }
    }

    public static class FilesUrl {
        public static final GlobType TYPE;
        public static final StringArrayField path;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("FilesUrl");
            path = builder.declareStringArrayField("path");
            TYPE = builder.build();
        }
    }

    public static class ArrayResponse {
        public static final GlobType TYPE;
        public static final IntegerField status;
        public static final GlobArrayField<Value> data;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("ArrayResponse");
            builder.addAnnotation(HttpGlobResponse.UNIQUE_INSTANCE);
            status = builder.declareIntegerField("status", StatusCode.UNIQUE_INSTANCE);
            data = builder.declareGlobArrayField("data", () -> Value.TYPE, HttpBodyData.UNIQUE_INSTANCE);
            TYPE = builder.build();
        }
    }

    public static class TokenHeader {
        public static final GlobType TYPE;
        public static final StringField token;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("TokenHeader");
            token = builder.declareStringField("X-Token");
            TYPE = builder.build();
        }
    }

    public static class TypedHeader {
        public static final GlobType TYPE;
        public static final IntegerField count;
        public static final LongField big;
        public static final BooleanField flag;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("TypedHeader");
            count = builder.declareIntegerField("X-Count");
            big = builder.declareLongField("X-Big");
            flag = builder.declareBooleanField("X-Flag");
            TYPE = builder.build();
        }
    }

    public static class QueryTypes {
        public static final GlobType TYPE;
        public static final IntegerField count;
        public static final LongField big;
        public static final BooleanField flag;
        public static final StringField text;
        public static final LongArrayField ids;
        public static final IntegerField pageSize;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("QueryTypes");
            count = builder.declareIntegerField("count", DefaultInteger.create(10));
            big = builder.declareLongField("big");
            flag = builder.declareBooleanField("flag");
            text = builder.declareStringField("text");
            ids = builder.declareLongArrayField("ids");
            pageSize = builder.declareIntegerField("pageSize", FieldName.create("page-size"));
            TYPE = builder.build();
        }
    }

    public static class DoubleQuery {
        public static final GlobType TYPE;
        public static final DoubleField ratio;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("DoubleQuery");
            ratio = builder.declareDoubleField("ratio");
            TYPE = builder.build();
        }
    }
}
