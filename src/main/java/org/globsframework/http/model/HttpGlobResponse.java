package org.globsframework.http.model;

import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.GlobTypeBuilderFactory;
import org.globsframework.core.model.Glob;
import org.globsframework.core.model.Key;
import org.globsframework.core.model.KeyBuilder;

/**
 * Annotation of a response type that carries its own status and body: the field annotated
 * {@link StatusCode} (an {@code IntegerField}) is the status, the field annotated {@link HttpBodyData} (a
 * {@code GlobField} or a {@code GlobArrayField}) is the JSON body — an array field gives a top-level JSON
 * array. This is how a handler answers 201, or a list.
 * <pre>{@code
 * GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Created");
 * builder.addAnnotation(HttpGlobResponse.UNIQUE_INSTANCE);
 * STATUS = builder.declareIntegerField("status", StatusCode.UNIQUE_INSTANCE);
 * BOOK = builder.declareGlobField("book", () -> Book.TYPE, HttpBodyData.UNIQUE_INSTANCE);
 * TYPE = builder.build();
 * }</pre>
 * Note the name of the instance: {@code UNIQUE_INSTANCE}, not {@code UNIQUE_GLOB}.
 */
public class HttpGlobResponse {
    public static final GlobType TYPE;

    public static final Key UNIQUE_KEY;

    public static final Glob UNIQUE_INSTANCE;

    static {
        GlobTypeBuilder typeBuilder = GlobTypeBuilderFactory.create("HttpGlobResponse");
        TYPE = typeBuilder.build();
        UNIQUE_KEY = KeyBuilder.newEmptyKey(TYPE);
        UNIQUE_INSTANCE = TYPE.instantiate();
    }
}
