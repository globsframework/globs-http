package org.globsframework.http.doc;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.impl.bootstrap.AsyncServerBootstrap;
import org.apache.hc.core5.http.impl.bootstrap.HttpAsyncServer;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.util.TimeValue;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.GlobTypeBuilderFactory;
import org.globsframework.core.metamodel.annotations.KeyField;
import org.globsframework.core.metamodel.fields.*;
import org.globsframework.core.model.Glob;
import org.globsframework.http.GlobHttpContent;
import org.globsframework.http.GlobHttpUtils;
import org.globsframework.http.HttpException;
import org.globsframework.http.HttpExceptionWithContent;
import org.globsframework.http.HttpServerRegister;
import org.globsframework.http.model.HttpBodyData;
import org.globsframework.http.model.HttpGlobResponse;
import org.globsframework.http.model.HttpHeader;
import org.globsframework.http.model.StatusCode;
import org.globsframework.http.openapi.model.GlobOpenApi;
import org.globsframework.http.server.apache.GlobHttpApacheBuilder;
import org.globsframework.http.server.apache.Server;
import org.globsframework.json.GSonUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * Executes the snippets and claims of {@code doc/cookbook.md}. When one of them changes, change the
 * other.
 */
public class CookbookTest {

    public static class Book {
        public static final GlobType TYPE;
        public static final IntegerField ID;
        public static final StringField TITLE;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Book");
            ID = builder.declareIntegerField("id", KeyField.ZERO);
            TITLE = builder.declareStringField("title");
            TYPE = builder.build();
        }
    }

    public static class BookPath {
        public static final GlobType TYPE;
        public static final IntegerField ID;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("BookPath");
            ID = builder.declareIntegerField("id");
            TYPE = builder.build();
        }
    }

    public static class FilePath {
        public static final GlobType TYPE;
        public static final StringArrayField PATH;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("FilePath");
            PATH = builder.declareStringArrayField("path");
            TYPE = builder.build();
        }
    }

    public static class Search {
        public static final GlobType TYPE;
        public static final StringField TEXT;
        public static final LongArrayField YEARS;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Search");
            TEXT = builder.declareStringField("text");
            YEARS = builder.declareLongArrayField("years");
            TYPE = builder.build();
        }
    }

    public static class Headers {
        public static final GlobType TYPE;
        public static final StringField API_KEY;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Headers");
            API_KEY = builder.declareStringField("X-Api-Key");
            TYPE = builder.build();
        }
    }

    public static class Created {
        public static final GlobType TYPE;
        public static final IntegerField STATUS;
        public static final GlobField<?> BOOK;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Created");
            builder.addAnnotation(HttpGlobResponse.UNIQUE_INSTANCE);
            STATUS = builder.declareIntegerField("status", StatusCode.UNIQUE_INSTANCE);
            BOOK = builder.declareGlobField("book", () -> Book.TYPE, HttpBodyData.UNIQUE_INSTANCE);
            TYPE = builder.build();
        }
    }

    public static class BookList {
        public static final GlobType TYPE;
        public static final IntegerField STATUS;
        public static final GlobArrayField<?> BOOKS;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("BookList");
            builder.addAnnotation(HttpGlobResponse.UNIQUE_INSTANCE);
            STATUS = builder.declareIntegerField("status", StatusCode.UNIQUE_INSTANCE);
            BOOKS = builder.declareGlobArrayField("books", () -> Book.TYPE, HttpBodyData.UNIQUE_INSTANCE);
            TYPE = builder.build();
        }
    }

    public static class Error {
        public static final GlobType TYPE;
        public static final StringField MESSAGE;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Error");
            MESSAGE = builder.declareStringField("message");
            TYPE = builder.build();
        }
    }

    private HttpServerRegister register;
    private HttpAsyncServer server;
    private String base;
    private final HttpClient client = HttpClient.newHttpClient();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicReference<Glob> seenBody = new AtomicReference<>();
    private final AtomicReference<Glob> seenQuery = new AtomicReference<>();
    private final AtomicReference<String> seenThread = new AtomicReference<>();

    @Before
    public void setUp() {
        register = new HttpServerRegister("BookServer/1.0");

        // one URL, several methods: register returns the same Verb
        register.register("/books", null)
                .post(Book.TYPE, null, (body, path, query) ->
                        CompletableFuture.completedFuture(Created.TYPE.instantiate()
                                .set(Created.STATUS, 201).set(Created.BOOK, body)))
                .declareReturnType(Book.TYPE)
                .declareTags(new String[]{"books"});
        register.register("/books", null)
                .get(Search.TYPE, (body, path, query) -> {
                    seenQuery.set(query);
                    return CompletableFuture.completedFuture(BookList.TYPE.instantiate()
                            .set(BookList.STATUS, 200)
                            .set(BookList.BOOKS, new Glob[]{book(1, "Dune"), book(2, "Anathem")}));
                })
                .withExecutor(executor);
        register.register("/books/{id}", BookPath.TYPE)
                .get(null, (body, path, query) -> {
                    seenThread.set(Thread.currentThread().toString());
                    int id = path.get(BookPath.ID);
                    if (id == 404) {
                        throw new HttpException(404, "no such book");
                    }
                    if (id == 410) {
                        throw new HttpExceptionWithContent(410, Error.TYPE.instantiate().set(Error.MESSAGE, "gone"));
                    }
                    if (id == 500) {
                        throw new IllegalStateException("boom");
                    }
                    return CompletableFuture.completedFuture(book(id, "Book " + id));
                })
                .declareReturnType(Book.TYPE)
                .declareTags(new String[]{"books"})
                .addHeader("X-Served-By", "globs");
        register.register("/books/{id}", BookPath.TYPE)
                .delete(null, (body, path, query) -> CompletableFuture.completedFuture(null));
        register.register("/books/{id}", BookPath.TYPE)
                .put(Book.TYPE, null, (body, path, query) -> {
                    seenBody.set(body);
                    return CompletableFuture.completedFuture(body);
                });
        register.register("/files/{path}", FilePath.TYPE)
                .get(null, (body, path, query) -> CompletableFuture.completedFuture(
                        Error.TYPE.instantiate().set(Error.MESSAGE, String.join("/", path.get(FilePath.PATH)))));
        register.register("/secure", null)
                .get(null, Headers.TYPE, (body, path, query, headers) -> {
                    if (!"secret".equals(headers.get(Headers.API_KEY))) {
                        throw new HttpException(401, "missing api key");
                    }
                    return CompletableFuture.completedFuture(GlobHttpContent.TYPE.instantiate()
                            .set(GlobHttpContent.content, GSonUtils.encode(book(7, "Secret"), false).getBytes(StandardCharsets.UTF_8))
                            .set(GlobHttpContent.mimeType, "application/json")
                            .set(GlobHttpContent.statusCode, 200)
                            .set(GlobHttpContent.headers, new Glob[]{HttpHeader.create("X-Request-Id", "r-1")}));
                })
                .declareTags(new String[]{"other"});

        GlobOpenApi openApi = new GlobOpenApi(register);
        register.registerOpenApi(openApi);
        Server started = new GlobHttpApacheBuilder(register).startAndWaitForStartup(AsyncServerBootstrap.bootstrap(), 0);
        openApi.initOpenApiDoc(started.getPort());
        server = started.getServer();
        base = "http://localhost:" + started.getPort();
    }

    @After
    public void tearDown() throws InterruptedException {
        server.initiateShutdown();
        server.awaitShutdown(TimeValue.of(5, TimeUnit.SECONDS));
        executor.shutdown();
    }

    static Glob book(int id, String title) {
        return Book.TYPE.instantiate().set(Book.ID, id).set(Book.TITLE, title);
    }

    HttpResponse<String> send(String method, String path, String json, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        request.method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static JsonObject json(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    @Test
    public void responses() throws Exception {
        HttpResponse<String> one = send("GET", "/books/3", null);
        assertEquals(200, one.statusCode());
        assertEquals("Book 3", json(one).get("title").getAsString());
        assertEquals("application/json", one.headers().firstValue("Content-Type").orElse("").split(";")[0]);
        assertEquals("globs", one.headers().firstValue("X-Served-By").orElse(null));
        assertFalse(seenThread.get().contains("VirtualThread"));      // default executor: the reactor thread

        HttpResponse<String> created = send("POST", "/books", "{\"id\":5,\"title\":\"Piranesi\"}");
        assertEquals(201, created.statusCode());
        assertEquals("Piranesi", json(created).get("title").getAsString());

        HttpResponse<String> list = send("GET", "/books", null);
        assertEquals(200, list.statusCode());
        assertEquals(2, JsonParser.parseString(list.body()).getAsJsonArray().size());

        HttpResponse<String> deleted = send("DELETE", "/books/3", null);
        assertEquals(204, deleted.statusCode());
        assertEquals("", deleted.body());
    }

    @Test
    public void parameters() throws Exception {
        send("GET", "/books", null);
        assertNotNull(seenQuery.get());                               // no query string: an empty Glob, not null
        assertFalse(seenQuery.get().isSet(Search.TEXT));

        send("GET", "/books?text=dune&years=1965,2008", null);
        assertEquals("dune", seenQuery.get().get(Search.TEXT));
        assertArrayEquals(new long[]{1965, 2008}, seenQuery.get().get(Search.YEARS));

        assertEquals("a/b/c.txt", json(send("GET", "/files/a/b/c.txt", null)).get("message").getAsString());
    }

    @Test
    public void bodies() throws Exception {
        assertEquals(200, send("PUT", "/books/1", "{\"title\":\"Only a title\"}").statusCode());
        assertFalse(seenBody.get().isSet(Book.ID));
        assertEquals("Only a title", seenBody.get().get(Book.TITLE));

        seenBody.set(book(0, "untouched"));
        assertEquals(204, send("PUT", "/books/1", null).statusCode());   // no body: the handler gets null
        assertNull(seenBody.get());

        assertEquals(400, send("PUT", "/books/1", "{not json").statusCode());
    }

    @Test
    public void errors() throws Exception {
        HttpResponse<String> notFound = send("GET", "/books/404", null);
        assertEquals(404, notFound.statusCode());

        HttpResponse<String> gone = send("GET", "/books/410", null);
        assertEquals(410, gone.statusCode());
        assertEquals("gone", json(gone).get("message").getAsString());

        assertEquals(500, send("GET", "/books/500", null).statusCode());
        assertEquals(403, send("GET", "/nowhere", null).statusCode());         // unknown path: 403, not 404
        HttpResponse<String> notAllowed = send("PATCH", "/books/1", "{}");
        assertEquals(405, notAllowed.statusCode());
        assertTrue(notAllowed.headers().firstValue("Allow").orElse("").contains("GET"));
    }

    @Test
    public void headers() throws Exception {
        assertEquals(401, send("GET", "/secure", null).statusCode());
        HttpResponse<String> ok = send("GET", "/secure", null, "x-api-key", "secret");
        assertEquals(200, ok.statusCode());
        assertEquals("r-1", ok.headers().firstValue("X-Request-Id").orElse(null));
        assertEquals("Secret", json(ok).get("title").getAsString());
    }

    @Test
    public void openApi() throws Exception {
        JsonObject doc = json(send("GET", "/api", null));
        assertTrue(doc.getAsJsonObject("paths").has("/books/{id}"));
        assertTrue(doc.getAsJsonObject("paths").has("/secure"));
        assertTrue(doc.getAsJsonObject("components").getAsJsonObject("schemas").has("Book"));
        assertTrue(doc.getAsJsonArray("servers").get(0).getAsJsonObject().get("url").getAsString()
                .contains(base.substring(base.lastIndexOf(':') + 1)));

        JsonObject books = json(send("GET", "/api?scope=books", null));
        assertTrue(books.getAsJsonObject("paths").has("/books/{id}"));
        assertFalse(books.getAsJsonObject("paths").has("/secure"));
    }

    @Test
    public void client() throws Exception {
        Glob query = Search.TYPE.instantiate().set(Search.TEXT, "dune");
        try (CloseableHttpClient http = HttpClients.createDefault()) {
            int code = http.execute(GlobHttpUtils.createGet(base + "/books", query), response -> {
                EntityUtils.consume(response.getEntity());
                return response.getCode();
            });
            assertEquals(200, code);
        }
        assertEquals("dune", seenQuery.get().get(Search.TEXT));
        List<String> lines = Arrays.asList(GSonUtils.encode(seenQuery.get(), false));
        assertEquals(1, lines.size());
    }
}
