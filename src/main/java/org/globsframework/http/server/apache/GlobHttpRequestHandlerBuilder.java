package org.globsframework.http.server.apache;

import org.apache.hc.client5.http.async.methods.SimpleHttpResponse;
import org.apache.hc.client5.http.classic.methods.*;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.DataStreamChannel;
import org.apache.hc.core5.http.nio.ResponseChannel;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.net.WWWFormCodec;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.annotations.FieldName;
import org.globsframework.core.metamodel.fields.Field;
import org.globsframework.core.metamodel.impl.DefaultGlobTypeBuilder;
import org.globsframework.core.model.Glob;
import org.globsframework.core.model.MutableGlob;
import org.globsframework.core.utils.Strings;
import org.globsframework.http.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class GlobHttpRequestHandlerBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger(GlobHttpRequestHandlerBuilder.class);
    private final String serverInfo;
    private final HttpReceiver httpReceiver;
    private final UrlMatcher urlMatcher;
    private final long serverMaxBodySize;
    private HttpHandler onPost;
    private HttpHandler onPut;
    private HttpHandler onPatch;
    private HttpHandler onDelete;
    private HttpHandler onGet;
    private HttpHandler onOption;

    public boolean hasWildcardAtEnd() {
        return urlMatcher.withWildCard();
    }


    public interface ParamProcessor {
        Glob treat(String queryParams);
    }

    public static class DefaultParamProcessor implements ParamProcessor {
        private final String serverInfo;
        GlobType paramType;
        Map<String, GlobHttpUtils.FromStringConverter> converterMap = new HashMap<>();

        public DefaultParamProcessor(String serverInfo, GlobType paramType) {
            this.serverInfo = serverInfo;
            this.paramType = paramType;
            for (Field field : paramType.getFields()) {
                converterMap.put(FieldName.getName(field), GlobHttpUtils.createConverter(field, ","));
            }
        }

        public Glob treat(String queryParams) {
            if (Strings.isNotEmpty(queryParams)) {
                MutableGlob instantiate = paramType.instantiateWithDefaults();
                List<NameValuePair> parse = WWWFormCodec.parse(queryParams, StandardCharsets.UTF_8);
                for (NameValuePair nameValuePair : parse) {
                    GlobHttpUtils.FromStringConverter fromStringConverter = converterMap.get(nameValuePair.getName());
                    if (fromStringConverter != null) {
                        fromStringConverter.convert(instantiate, nameValuePair.getValue());
                    } else {
                        LOGGER.error("{} : unexpected param {}", serverInfo, nameValuePair.getName());
                    }
                }
                return instantiate;
            }
            // no query string at all: the declared defaults apply all the same
            return paramType.instantiateWithDefaults();
        }
    }

    public static class EmptyType {
        public static final GlobType TYPE;

        static {
            GlobTypeBuilder typeBuilder = new DefaultGlobTypeBuilder("EmptyType");
            TYPE = typeBuilder.build();
        }
    }


    public static class HttpHandler {
        private final String serverInfo;
        public final HttpOperation operation;
        public final ParamProcessor paramProcessor;

        public HttpHandler(String serverInfo, HttpOperation operation) {
            this.serverInfo = serverInfo;
            this.operation = operation;
            paramProcessor = operation.getQueryParamType() == null ? allHeaders -> null : new DefaultParamProcessor(this.serverInfo, operation.getQueryParamType());
        }

        public Glob teatParam(String queryParam) {
            return paramProcessor.treat(queryParam);
        }
    }

    public GlobHttpRequestHandlerBuilder(String serverInfo, HttpReceiver httpReceiver) {
        this(serverInfo, httpReceiver, Long.MAX_VALUE);
    }

    public GlobHttpRequestHandlerBuilder(String serverInfo, HttpReceiver httpReceiver, long serverMaxBodySize) {
        this.serverMaxBodySize = serverMaxBodySize;
        this.serverInfo = serverInfo;
        this.httpReceiver = httpReceiver;
        this.urlMatcher = DefaultUrlMatcher.create(httpReceiver.getUrlType(), httpReceiver.getUrl());
        for (HttpOperation operation : httpReceiver.getOperations()) {
            switch (operation.verb()) {
                case post -> onPost = new HttpHandler(serverInfo, operation);
                case put -> onPut = new HttpHandler(serverInfo, operation);
                case patch -> onPatch = new HttpHandler(serverInfo, operation);
                case delete -> onDelete = new HttpHandler(serverInfo, operation);
                case get -> onGet = new HttpHandler(serverInfo, operation);
                case option -> onOption = new HttpHandler(serverInfo, operation);
                default -> throw new IllegalStateException("Unexpected value: " + operation.verb());
            }
        }
    }


    public Collection<String> createRegExp() {
        String[] split = httpReceiver.getUrl().split("/");
        List<String> matcher = new ArrayList<>();
        StringBuilder stringBuilder = new StringBuilder();
        for (String s : split) {
            if (!s.isEmpty()) {
                if (s.startsWith("{") && s.endsWith("}")) {
                    matcher.add(null);
                } else {
                    matcher.add(s);
                    stringBuilder.append(s);
                }
            }
        }
        LOGGER.debug("{} regex: {}", serverInfo, stringBuilder);
        return matcher;
    }

    private String allowedMethods() {
        StringJoiner allowed = new StringJoiner(", ");
        if (onGet != null) allowed.add(HttpGet.METHOD_NAME);
        if (onPost != null) allowed.add(HttpPost.METHOD_NAME);
        if (onPut != null) allowed.add(HttpPut.METHOD_NAME);
        if (onPatch != null) allowed.add(HttpPatch.METHOD_NAME);
        if (onDelete != null) allowed.add(HttpDelete.METHOD_NAME);
        allowed.add(HttpOptions.METHOD_NAME);
        return allowed.toString();
    }

    public GlobHttpRequestHandlerFactory create(String[] path, String method, String paramStr, boolean hasBody) {
        if (method.equals(HttpHead.METHOD_NAME)) {
            return (request, entityDetails, responseChannel, context) ->
                    new StatusOnlyRequestHandler(responseChannel, context, 403);
        }
        Glob urlGlob = urlMatcher.parse(path);
        HttpHandler httpHandler = switch (method) {
            case HttpGet.METHOD_NAME -> onGet;
            case HttpPost.METHOD_NAME -> onPost;
            case HttpPut.METHOD_NAME -> onPut;
            case HttpPatch.METHOD_NAME -> onPatch;
            case HttpDelete.METHOD_NAME -> onDelete;
            case HttpOptions.METHOD_NAME -> onOption;
            default -> null;
        };
        if (httpHandler == null) {
            if (method.equals(HttpOptions.METHOD_NAME)) {
                return (request, entityDetails, responseChannel, context) ->
                        new StatusOnlyRequestHandler(responseChannel, context, 200);
            }
            // used to throw, out of the reactor: the connection closed without any response
            Header allow = new BasicHeader(HttpHeaders.ALLOW, allowedMethods());
            return (request, entityDetails, responseChannel, context) ->
                    new StatusOnlyRequestHandler(responseChannel, context, 405, allow);
        }
        Glob paramType = httpHandler.teatParam(paramStr);
        long ownLimit = httpHandler.operation.getMaxBodySize();
        long maxBodySize = ownLimit == HttpOperation.SERVER_DEFAULT ? serverMaxBodySize : ownLimit;
        return (request, entityDetails, responseChannel, context) ->
                new DefaultGlobHttpRequestHandler(httpHandler.operation, urlGlob, paramType, request, entityDetails,
                        responseChannel, context, maxBodySize);
    }
}
