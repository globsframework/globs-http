package org.globsframework.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.annotations.Comment;
import org.globsframework.core.metamodel.annotations.FieldName;
import org.globsframework.core.metamodel.fields.*;
import org.globsframework.core.metamodel.impl.DefaultGlobTypeBuilder;
import org.globsframework.core.model.Glob;
import org.globsframework.http.openapi.model.GlobOpenApi;
import org.globsframework.json.GSonUtils;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Test;

import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;

/**
 * The OpenAPI document built from an {@link HttpServerRegister}, checked on its JSON form without starting a server.
 * The other test classes only compare it as one whole string, for one shape of API.
 */
public class GlobOpenApiTest {
    private HttpServerRegister register;

    @Before
    public void init() {
        register = new HttpServerRegister("DocServer/1.0");
    }

    @Test
    public void headerOfTheDocument() {
        register.register("/x", null).get(null, (body, url, query) -> null);
        GlobOpenApi openApi = new GlobOpenApi(register);
        openApi.initOpenApiDoc(8080);
        JsonObject doc = json(openApi.getOpenApiDoc());

        Assert.assertEquals("3.0.1", doc.get("openapi").getAsString());
        Assert.assertEquals("DocServer/1.0", doc.getAsJsonObject("info").get("title").getAsString());
        Assert.assertEquals("http://localhost:8080",
                doc.getAsJsonArray("servers").get(0).getAsJsonObject().get("url").getAsString());
    }

    @Test
    public void pathParametersAreRequiredAndTyped() {
        register.register("/item/{id}/{code}", PathParams.TYPE).get(null, (body, url, query) -> null);
        JsonArray parameters = operation(doc(), "/item/{id}/{code}", "get").getAsJsonArray("parameters");

        JsonObject id = parameter(parameters, "id");
        Assert.assertEquals("path", id.get("in").getAsString());
        Assert.assertTrue(id.get("required").getAsBoolean());
        assertSchema(id.getAsJsonObject("schema"), "integer", "int64");
        assertSchema(parameter(parameters, "code").getAsJsonObject("schema"), "string", null);
    }

    @Test
    public void queryParametersCarryTheirTypeAndFormat() {
        register.register("/search", null).get(AllQueryKinds.TYPE, (body, url, query) -> null);
        JsonArray parameters = operation(doc(), "/search", "get").getAsJsonArray("parameters");

        Assert.assertEquals(AllQueryKinds.TYPE.getFieldCount(), parameters.size());
        for (JsonElement parameter : parameters) {
            Assert.assertEquals("query", parameter.getAsJsonObject().get("in").getAsString());
        }
        assertSchema(parameter(parameters, "i").getAsJsonObject("schema"), "integer", "int32");
        assertSchema(parameter(parameters, "l").getAsJsonObject("schema"), "integer", "int64");
        assertSchema(parameter(parameters, "d").getAsJsonObject("schema"), "number", "double");
        assertSchema(parameter(parameters, "b").getAsJsonObject("schema"), "boolean", null);
        assertSchema(parameter(parameters, "s").getAsJsonObject("schema"), "string", null);
        assertSchema(parameter(parameters, "bd").getAsJsonObject("schema"), "number", "big-decimal");

        JsonObject ls = parameter(parameters, "ls").getAsJsonObject("schema");
        Assert.assertEquals("array", ls.get("type").getAsString());
        assertSchema(ls.getAsJsonObject("items"), "integer", "int64");
        JsonObject ss = parameter(parameters, "ss").getAsJsonObject("schema");
        Assert.assertEquals("array", ss.get("type").getAsString());
        assertSchema(ss.getAsJsonObject("items"), "string", null);
    }

    @Test
    public void bodyAndReturnTypeAreComponentsReferencedByName() {
        register.register("/order", null)
                .post(Order.TYPE, null, (body, url, query) -> null)
                .declareReturnType(Order.TYPE);
        JsonObject doc = doc();
        JsonObject post = operation(doc, "/order", "post");

        Assert.assertEquals("#/components/schemas/Order", post.getAsJsonObject("requestBody")
                .getAsJsonObject("content").getAsJsonObject("application/json")
                .getAsJsonObject("schema").get("$ref").getAsString());
        JsonObject ok = post.getAsJsonObject("responses").getAsJsonObject("200");
        Assert.assertEquals("#/components/schemas/Order", ok.getAsJsonObject("content")
                .getAsJsonObject("application/json").getAsJsonObject("schema").get("$ref").getAsString());
        Assert.assertEquals("the Comment of the return type", "an order", ok.get("description").getAsString());

        JsonObject order = schema(doc, "Order");
        Assert.assertEquals("object", order.get("type").getAsString());
        JsonObject properties = order.getAsJsonObject("properties");
        assertSchema(properties.getAsJsonObject("amount"), "number", "big-decimal");
        assertSchema(properties.getAsJsonObject("quantity"), "integer", "int32");
        Assert.assertEquals("#/components/schemas/Line",
                properties.getAsJsonObject("lines").getAsJsonObject("items").get("$ref").getAsString());
        Assert.assertEquals("array", properties.getAsJsonObject("lines").get("type").getAsString());
        Assert.assertNotNull("nested types are components too", schema(doc, "Line"));
    }

    @Test
    public void aTypeUsedSeveralTimesIsDescribedOnce() {
        register.register("/a", null).post(Order.TYPE, null, (body, url, query) -> null).declareReturnType(Order.TYPE);
        register.register("/b", null).put(Order.TYPE, null, (body, url, query) -> null);
        JsonObject schemas = doc().getAsJsonObject("components").getAsJsonObject("schemas");

        Assert.assertEquals("Order and Line, nothing more", 2, schemas.size());
    }

    @Test
    public void aSelfReferencingTypeTerminates() {
        register.register("/tree", null).get(null, (body, url, query) -> null).declareReturnType(TreeNode.TYPE);
        JsonObject node = schema(doc(), "TreeNode");

        Assert.assertEquals("#/components/schemas/TreeNode",
                node.getAsJsonObject("properties").getAsJsonObject("children")
                        .getAsJsonObject("items").get("$ref").getAsString());
    }

    @Test
    public void withoutAReturnTypeTheResponseHasNoContent() {
        register.register("/void", null).delete(null, (body, url, query) -> null);
        JsonObject ok = operation(doc(), "/void", "delete").getAsJsonObject("responses").getAsJsonObject("200");

        Assert.assertEquals("None", ok.get("description").getAsString());
        Assert.assertFalse(ok.has("content"));
    }

    @Test
    public void commentAndTagsDescribeTheOperation() {
        register.register("/c", null)
                .get(null, (body, url, query) -> null)
                .comment("lists the c")
                .declareTags(new String[]{"admin", "v2"});
        JsonObject get = operation(doc(), "/c", "get");

        Assert.assertEquals("lists the c", get.get("description").getAsString());
        JsonArray tags = get.getAsJsonArray("tags");
        Assert.assertEquals(2, tags.size());
        Assert.assertEquals("admin", tags.get(0).getAsString());
        Assert.assertEquals("v2", tags.get(1).getAsString());
    }

    @Test
    public void everyVerbOfAPathIsDocumented() {
        HttpServerRegister.Verb verb = register.register("/r/{id}", PathParams.TYPE);
        verb.get(null, (body, url, query) -> null);
        verb.put(Order.TYPE, null, (body, url, query) -> null);
        verb.patch(Order.TYPE, null, (body, url, query) -> null);
        verb.delete(null, (body, url, query) -> null);
        JsonObject path = doc().getAsJsonObject("paths").getAsJsonObject("/r/{id}");

        for (String method : new String[]{"get", "put", "patch", "delete"}) {
            Assert.assertTrue(method, path.has(method));
            Assert.assertNotNull(parameter(path.getAsJsonObject(method).getAsJsonArray("parameters"), "id"));
        }
        Assert.assertFalse(path.has("post"));
        Assert.assertFalse("no body on a GET", path.getAsJsonObject("get").has("requestBody"));
    }

    @Test
    public void filteringByTagKeepsOnlyTheTaggedPaths() {
        register.register("/public", null).get(null, (body, url, query) -> null).declareTags(new String[]{"public"});
        register.register("/private", null).get(null, (body, url, query) -> null).declareTags(new String[]{"private"});
        register.register("/untagged", null).get(null, (body, url, query) -> null);
        GlobOpenApi openApi = new GlobOpenApi(register);
        openApi.initOpenApiDoc(1);

        JsonObject paths = json(openApi.createOpenApiDocByTags("public")).getAsJsonObject("paths");
        Assert.assertEquals(1, paths.size());
        Assert.assertTrue(paths.has("/public"));
        Assert.assertEquals("the full document is untouched",
                3, json(openApi.getOpenApiDoc()).getAsJsonObject("paths").size());
    }

    /**
     * The server reads a query parameter under {@code FieldName.getName(field)} (see
     * {@code GlobHttpRequestHandlerBuilder.DefaultParamProcessor}), the document names it {@code field.getName()}:
     * a client generated from {@code /api} sends {@code pageSize}, which the server ignores.
     */
    @Test
    @Ignore("bug: the document names a query parameter after the field, the server reads it under its FieldName")
    public void aQueryParameterIsDocumentedUnderTheNameTheServerReads() {
        register.register("/page", null).get(Paging.TYPE, (body, url, query) -> null);
        JsonArray parameters = operation(doc(), "/page", "get").getAsJsonArray("parameters");

        Assert.assertNotNull(parameter(parameters, "page-size"));
    }

    /**
     * A body, unlike a query string, is consistent: globs-gson ignores core's {@code FieldName} and writes the
     * field name, which is what the schema documents.
     */
    @Test
    public void aBodyPropertyIsDocumentedUnderTheNameGsonWrites() {
        Assert.assertEquals("{\"pageSize\":3}",
                GSonUtils.encode(Paging.TYPE.instantiate().set(Paging.pageSize, 3), false));

        register.register("/page", null).post(Paging.TYPE, null, (body, url, query) -> null);
        JsonObject properties = schema(doc(), "Paging").getAsJsonObject("properties");

        Assert.assertTrue(properties.toString(), properties.has("pageSize"));
    }

    // ---- helpers

    private JsonObject doc() {
        return json(new GlobOpenApi(register).getOpenApiDoc());
    }

    private static JsonObject json(Glob glob) {
        return JsonParser.parseString(GSonUtils.encode(glob, false)).getAsJsonObject();
    }

    private static JsonObject operation(JsonObject doc, String path, String method) {
        JsonObject paths = doc.getAsJsonObject("paths");
        Assert.assertTrue("no path " + path + " in " + paths.keySet(), paths.has(path));
        JsonObject operation = paths.getAsJsonObject(path).getAsJsonObject(method);
        Assert.assertNotNull("no " + method + " on " + path, operation);
        return operation;
    }

    private static JsonObject schema(JsonObject doc, String name) {
        JsonObject schemas = doc.getAsJsonObject("components").getAsJsonObject("schemas");
        Assert.assertTrue("no schema " + name + " in " + schemas.keySet(), schemas.has(name));
        return schemas.getAsJsonObject(name);
    }

    private static JsonObject parameter(JsonArray parameters, String name) {
        for (JsonElement parameter : parameters) {
            if (name.equals(parameter.getAsJsonObject().get("name").getAsString())) {
                return parameter.getAsJsonObject();
            }
        }
        Assert.fail("no parameter " + name + " in " + parameters);
        return null;
    }

    private static void assertSchema(JsonObject schema, String type, String format) {
        Assert.assertEquals(schema.toString(), type, schema.get("type").getAsString());
        if (format == null) {
            Assert.assertFalse(schema.toString(), schema.has("format"));
        } else {
            Assert.assertEquals(schema.toString(), format, schema.get("format").getAsString());
        }
    }

    // ---- types

    public static class PathParams {
        public static final GlobType TYPE;
        public static final LongField id;
        public static final StringField code;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("PathParams");
            id = builder.declareLongField("id");
            code = builder.declareStringField("code");
            TYPE = builder.build();
        }
    }

    public static class AllQueryKinds {
        public static final GlobType TYPE;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("AllQueryKinds");
            builder.declareIntegerField("i");
            builder.declareLongField("l");
            builder.declareDoubleField("d");
            builder.declareBooleanField("b");
            builder.declareStringField("s");
            builder.declareBigDecimalField("bd");
            builder.declareLongArrayField("ls");
            builder.declareStringArrayField("ss");
            TYPE = builder.build();
        }
    }

    public static class Line {
        public static final GlobType TYPE;
        public static final StringField product;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("Line");
            product = builder.declareStringField("product");
            TYPE = builder.build();
        }
    }

    public static class Order {
        public static final GlobType TYPE;
        public static final BigDecimalField amount;
        public static final IntegerField quantity;
        public static final GlobArrayField<Line> lines;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("Order");
            builder.addAnnotation(Comment.create("an order"));
            amount = builder.declareBigDecimalField("amount");
            quantity = builder.declareIntegerField("quantity");
            lines = builder.declareGlobArrayField("lines", () -> Line.TYPE);
            TYPE = builder.build();
        }
    }

    public static class TreeNode {
        public static final GlobType TYPE;
        public static final StringField label;
        public static final GlobArrayField<TreeNode> children;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("TreeNode");
            label = builder.declareStringField("label");
            children = builder.declareGlobArrayField("children", () -> TreeNode.TYPE);
            TYPE = builder.build();
        }
    }

    public static class Paging {
        public static final GlobType TYPE;
        public static final IntegerField pageSize;

        static {
            GlobTypeBuilder builder = DefaultGlobTypeBuilder.init("Paging");
            pageSize = builder.declareIntegerField("pageSize", FieldName.create("page-size"));
            TYPE = builder.build();
        }
    }
}
