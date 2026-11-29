# globs-http cookbook

`org.globsframework:globs-http` — an HTTP server whose routes, parameters, headers, bodies and responses
are GlobTypes, on Apache HttpCore 5 (async), plus the OpenAPI document generated from the same
declarations. Read the core cookbook first; bodies and responses are JSON through globs-gson. Every
snippet is executed by `src/test/java/org/globsframework/http/doc/CookbookTest.java`: keep the two in sync.

```java
import org.globsframework.http.HttpServerRegister;
import org.globsframework.http.HttpException;
import org.globsframework.http.HttpExceptionWithContent;
import org.globsframework.http.GlobHttpContent;
import org.globsframework.http.model.HttpGlobResponse;      // annotations for status + body responses
import org.globsframework.http.model.StatusCode;
import org.globsframework.http.model.HttpBodyData;
import org.globsframework.http.model.HttpHeader;
import org.globsframework.http.openapi.model.GlobOpenApi;
import org.globsframework.json.GSonUtils;                       // globs-gson, to encode a GlobHttpContent body
import org.globsframework.http.server.apache.GlobHttpApacheBuilder;
import org.globsframework.http.server.apache.Server;
import org.apache.hc.core5.http.impl.bootstrap.AsyncServerBootstrap;   // httpcore5, comes with globs-http
import org.apache.hc.core5.http.impl.bootstrap.HttpAsyncServer;
import org.apache.hc.core5.util.TimeValue;
```

## Declare routes, start, stop

```java
HttpServerRegister register = new HttpServerRegister("BookServer/1.0");    // the Server header

register.register("/books/{id}", BookPath.TYPE)          // path parameters: a type with a field "id"
        .get(null, (body, path, query) -> {              // query type null: no query parameters
            int id = path.get(BookPath.ID);
            return CompletableFuture.completedFuture(book(id));     // a Glob, written as JSON, 200
        });
register.register("/books", null)                        // no path parameter
        .post(Book.TYPE, null, (body, path, query) -> …);          // body type, query type, handler
register.register("/books", null)                        // same URL again: the same route, another method
        .get(Search.TYPE, (body, path, query) -> …);

Server started = new GlobHttpApacheBuilder(register).startAndWaitForStartup(AsyncServerBootstrap.bootstrap(), 0);
int port = started.getPort();                            // 0 asked for a free port
HttpAsyncServer server = started.getServer();
…
server.initiateShutdown();                               // stop
server.awaitShutdown(TimeValue.of(5, TimeUnit.SECONDS));
```

- Methods: `get(queryType, handler)`, `delete(queryType, handler)`, `post/put/patch(bodyType, queryType,
  handler)`. Each has an overload with a header type and a 4-argument handler (below). Pass `null` for a
  type you do not need.
- The handler returns a `CompletableFuture<Glob>` and may throw. It runs on the **I/O reactor thread**
  unless the route says `.withExecutor(executor)` (a virtual-thread executor, say): do that as soon as it
  blocks.
- Register every route before `startAndWaitForStartup`.

## Parameters and bodies

- Path: `{name}` segments fill the fields of the path type, by name. A last `{path}` bound to a
  `StringArrayField` takes all the remaining segments (`/files/a/b/c.txt` → `["a","b","c.txt"]`).
- Query: one field per parameter, by name; arrays are comma-separated (`?years=1965,2008`). Without a query
  string the handler still gets an empty Glob, never null.
- Supported parameter kinds (path and query): `String`, `Integer`, `Long`, `Boolean`, `Date`, `DateTime`,
  `StringArray`, `LongArray`, and `Glob` / `GlobArray` (as URL-safe Base64 of their JSON). Any other kind —
  `Double`, `BigDecimal`, `IntegerArray`… — makes the server **fail at startup**.
- Body: the JSON is decoded into a Glob of the body type (missing properties stay unset). A request without
  body gives a `null` body; a body that is not valid JSON is answered **400** before the handler runs; one
  over the size limit (10 MB, `register.setMaxBodySize`, `.withMaxBodySize`) **413**.

## Responses

| The handler returns | Response |
| --- | --- |
| a Glob of any ordinary type | 200, the Glob as JSON (`application/json`) |
| `null` (or a future of null) | **204**, no body |
| a Glob of a type annotated `HttpGlobResponse` | the status from its `StatusCode` field, the JSON body from its `HttpBodyData` field — a Glob, or a **Glob array written as a JSON array** |
| a `GlobHttpContent` Glob | raw bytes, with `mimeType`, `statusCode` and per-request `headers` |

A status other than 200, or a top-level JSON array, therefore needs a small response type:

```java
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

return CompletableFuture.completedFuture(Created.TYPE.instantiate().set(Created.STATUS, 201).set(Created.BOOK, body));
```

For a list, the same with `declareGlobArrayField("books", () -> Book.TYPE, HttpBodyData.UNIQUE_INSTANCE)`
and `STATUS` set to 200: the response body is `[{…},{…}]`. (These annotations expose `UNIQUE_INSTANCE`,
not `UNIQUE_GLOB`.)

## Errors

```java
throw new HttpException(404, "no such book");                       // status + reason, no JSON body
throw new HttpExceptionWithContent(404, Error.TYPE.instantiate()    // status + JSON body {"error":"…"}
        .set(Error.ERROR, "unknown counter"));
```

Any other exception (or a failed future) answers **500**. The server itself answers **403** for an unknown
path (not 404) and **405** with an `Allow` header for a method the path does not declare.

## Headers

Request headers are fields of a header type, named like the header and matched case-insensitively; use the
4-argument handler to read them:

```java
register.register("/secure", null)
        .get(null, Headers.TYPE, (body, path, query, headers) -> {     // Headers: a field "X-Api-Key"
            if (!"secret".equals(headers.get(Headers.API_KEY))) {
                throw new HttpException(401, "missing api key");
            }
            …
        });
```

Response headers:

- fixed ones: `.addHeader("X-Served-By", "globs")` on what `get`/`post`/… return (the `OperationInfo`) —
  **not** on the `Verb` returned by `register`, where it is not written. It returns `void`: call it last;
- per request: return a `GlobHttpContent`, encoding the JSON yourself:

```java
return CompletableFuture.completedFuture(GlobHttpContent.TYPE.instantiate()
        .set(GlobHttpContent.content, GSonUtils.encode(result, false).getBytes(StandardCharsets.UTF_8))
        .set(GlobHttpContent.mimeType, "application/json")
        .set(GlobHttpContent.statusCode, 200)
        .set(GlobHttpContent.headers, new Glob[]{HttpHeader.create("X-Request-Id", requestId)}));
```

`.withHeaderType(type)` on a 3-argument handler parses the headers but does not hand them to the lambda.

## OpenAPI

```java
GlobOpenApi openApi = new GlobOpenApi(register);
register.registerOpenApi(openApi);                               // serves GET /api
Server started = new GlobHttpApacheBuilder(register).startAndWaitForStartup(AsyncServerBootstrap.bootstrap(), 0);
openApi.initOpenApiDoc(started.getPort());                       // after the start: servers[].url gets the port
```

- Each route is a path of the document. Its response schema comes from `.declareReturnType(Book.TYPE)`;
  each GlobType becomes `components.schemas.<type name>`.
- `.declareTags(new String[]{"books"})` and `.comment("…")` document a route; `GET /api?scope=books` keeps
  only the routes with that tag.

## Calling such a server

`GlobHttpUtils.createGet(url, queryGlob)` / `createPost(url, queryGlob, bodyGlob)` / `createPut` /
`createDelete` build httpclient5 requests whose parameters and body come from Globs, with the same
encodings as the server.

## Pitfalls

- Unknown path → 403, not 404.
- A 201, any non-200 status with a JSON body, or a JSON array response needs an `HttpGlobResponse` type.
- Only some field kinds can be parameters; the others fail at startup.
- `addHeader` on the `OperationInfo`, not on the `Verb`.
- Blocking code in a handler: `.withExecutor(…)`.
