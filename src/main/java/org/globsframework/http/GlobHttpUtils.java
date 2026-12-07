package org.globsframework.http;

import org.apache.hc.client5.http.classic.methods.HttpDelete;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpPut;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicNameValuePair;
import org.apache.hc.core5.net.WWWFormCodec;
import org.globsframework.core.metamodel.fields.*;
import org.globsframework.core.model.Glob;
import org.globsframework.core.model.MutableGlob;
import org.globsframework.json.GSonUtils;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

public class GlobHttpUtils {

    /**
     * Fills the {@code {name}} segments of {@code route} from the fields of {@code urlParam}. Each value is
     * percent-encoded as a path segment (see {@link #encodePathSegment(String)}); a {@code String[]} value (the
     * trailing wildcard of a route) becomes one encoded segment per element.
     */
    public static String createRoute(String route, Glob urlParam) {
        String[] split = route.split("/");
        StringBuilder r = new StringBuilder();
        r.append("/");
        for (String s : split) {
            if (!s.isEmpty()) {
                if (s.startsWith("{") && s.endsWith("}")) {
                    String param = s.substring(1, s.length() - 1);
                    Field field = urlParam.getType().getField(param);
                    Object value = urlParam.getValue(field);
                    if (value == null) {
                        throw new RuntimeException("Invalide url " + route + " " + GSonUtils.encode(urlParam, true));
                    }
                    if (value instanceof String[] segments) {
                        for (int i = 0; i < segments.length; i++) {
                            if (i > 0) {
                                r.append("/");
                            }
                            r.append(encodePathSegment(segments[i]));
                        }
                    } else {
                        r.append(encodePathSegment(value.toString()));
                    }
                } else {
                    r.append(s);
                }
                r.append("/");
            }
        }
        return r.deleteCharAt(r.length() - 1).toString();
    }

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    /**
     * Percent-encodes {@code value} for use as one URL path segment: the RFC 3986 unreserved characters
     * ({@code A-Z a-z 0-9 - . _ ~}) are kept, every other UTF-8 byte becomes {@code %XX} — so a space is
     * {@code %20} (never {@code +}) and {@code /} is {@code %2F}.
     */
    public static String encodePathSegment(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%').append(HEX[c >> 4]).append(HEX[c & 0xF]);
            }
        }
        return sb.toString();
    }

    /**
     * Reverse of {@link #encodePathSegment(String)}: {@code %XX} sequences are decoded as UTF-8, {@code +} stays a
     * plus. A {@code %} not followed by two hex digits is kept as is.
     */
    public static String decodePathSegment(String segment) {
        if (segment.indexOf('%') < 0) {
            return segment;
        }
        StringBuilder sb = new StringBuilder(segment.length());
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        int length = segment.length();
        for (int i = 0; i < length; i++) {
            char c = segment.charAt(i);
            int hi, lo;
            if (c == '%' && i + 2 < length
                    &&(hi = Character.digit(segment.charAt(i + 1), 16)) >= 0
                    && (lo = Character.digit(segment.charAt(i + 2), 16)) >= 0) {
                pending.write((hi << 4) | lo);
                i += 2;
            } else {
                if (pending.size() > 0) {
                    sb.append(pending.toString(StandardCharsets.UTF_8));
                    pending.reset();
                }
                sb.append(c);
            }
        }
        if (pending.size() > 0) {
            sb.append(pending.toString(StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    public static HttpPost createPost(String route, Glob parameters) {
        String format = formatURL(parameters);
        return new HttpPost(createURL(route, format));
    }

    public static HttpPut createPut(String route, Glob parameters) {
        String format = formatURL(parameters);
        return new HttpPut(createURL(route, format));
    }

    public static HttpDelete createDelete(String route, Glob parameters) {
        String format = formatURL(parameters);
        return new HttpDelete(createURL(route, format));
    }

    public static HttpPut createPut(String route, Glob parameters, Glob body) {
        String format = formatURL(parameters);
        HttpPut httpPut = new HttpPut(createURL(route, format));
        String encode = GSonUtils.encode(body, true);
        httpPut.setEntity(new StringEntity(encode, ContentType.APPLICATION_JSON));
        return httpPut;
    }

    private static String createURL(String route, String format) {
        return route + (format.isEmpty() ? "" : ("?" + format));
    }

    /**
     * Builds an httpclient5 POST with a query string from {@code parameters} and a JSON body from {@code body}.
     */
    public static HttpPost createPost(String route, Glob parameters, Glob body) {
        String format = formatURL(parameters);
        HttpPost httpPost = new HttpPost(createURL(route, format));
        String encode = GSonUtils.encode(body, true);
        httpPost.setEntity(new StringEntity(encode, ContentType.APPLICATION_JSON));
        return httpPost;
    }

    /**
     * Builds an httpclient5 GET whose query string comes from a Glob of query parameters, encoded as the server
     * decodes them.
     */
    public static HttpGet createGet(String route, Glob parameters) {
        String format = formatURL(parameters);
        return new HttpGet(createURL(route, format));
    }

    public static String formatURL(Glob parameters) {
        return WWWFormCodec.format(glob2ValuePairList(parameters), StandardCharsets.UTF_8);
    }

    static List<NameValuePair> glob2ValuePairList(Glob parameters) {
        List<NameValuePair> nameValuePairList = new ArrayList<>();
        if (parameters == null) {
            return nameValuePairList;
        }

        for (Field field : parameters.getType().getFields()) {
            if (!parameters.isNull(field)) {
                if (!field.getDataType().isPrimive()) {
                    var visitor = new FieldValueVisitor.AbstractWithErrorVisitor() {
                        String out;

                        public void visitGlob(GlobField<?> field, Glob value) throws Exception {
                            String encode = GSonUtils.encode(value, true);
                            out = Base64.getUrlEncoder().encodeToString(encode.getBytes(StandardCharsets.UTF_8));
                        }

                        public void visitGlobArray(GlobArrayField<?> field, Glob[] value) throws Exception {
                            String encode = GSonUtils.encode(value, true);
                            out = Base64.getUrlEncoder().encodeToString(encode.getBytes(StandardCharsets.UTF_8));
                        }

                        public void visitUnionGlob(GlobUnionField field, Glob value) throws Exception {
                            String encode = GSonUtils.encode(value, true);
                            out = Base64.getUrlEncoder().encodeToString(encode.getBytes(StandardCharsets.UTF_8));
                        }

                        public void visitUnionGlobArray(GlobArrayUnionField field, Glob[] value) throws Exception {
                            String encode = GSonUtils.encode(value, true);
                            out = Base64.getUrlEncoder().encodeToString(encode.getBytes(StandardCharsets.UTF_8));
                        }
                    };
                    field.safeAcceptValue(visitor, parameters.getValue(field));
                    nameValuePairList.add(new BasicNameValuePair(field.getName(), visitor.out));
                } else if (field.getDataType().isArray()) {
                    switch (field) {
                        case StringArrayField stringArrayField ->
                                nameValuePairList.add(new BasicNameValuePair(field.getName(), String.join(",", parameters.get(stringArrayField))));
                        case LongArrayField longArrayField ->
                                nameValuePairList.add(new BasicNameValuePair(field.getName(),
                                        Arrays.stream(parameters.get(longArrayField))
                                                .mapToObj(Long::toString).collect(Collectors.joining(","))));
                        case DoubleArrayField doubleArrayField ->
                                nameValuePairList.add(new BasicNameValuePair(field.getName(),
                                        Arrays.stream(parameters.get(doubleArrayField))
                                                .mapToObj(Double::toString).collect(Collectors.joining(","))));
                        default ->
                                throw new RuntimeException("Field type " + field.getDataType() + " not managed " + field.getFullName());
                    }
                } else {
                    nameValuePairList.add(new BasicNameValuePair(field.getName(),
                            Objects.toString(parameters.getValue(field))));
                }
            }
        }

        return nameValuePairList;
    }

    public static FromStringConverter createConverter(Field field, String arraySeparator) {
        return field.safeAccept(new FieldVisitor.AbstractWithErrorVisitor() {
            FromStringConverter fromStringConverter1;

            public void visitInteger(IntegerField field1) throws Exception {
                fromStringConverter1 = new ToIntegerConverter(field1);
            }

            public void visitLong(LongField field1) throws Exception {
                fromStringConverter1 = new ToLongConverter(field1);
            }

            public void visitString(StringField field1) throws Exception {
                fromStringConverter1 = new ToStringConverter(field1);
            }

            public void visitStringArray(StringArrayField field1) throws Exception {
                fromStringConverter1 = new ToStringArrayConverter(field1, arraySeparator);
            }

            public void visitLongArray(LongArrayField field1) throws Exception {
                fromStringConverter1 = new ToLongArrayConverter(field1, arraySeparator);
            }

            public void visitDateTime(DateTimeField field1) throws Exception {
                fromStringConverter1 = new ToDateTimeConverter(field1);
            }

            public void visitDate(DateField field1) throws Exception {
                fromStringConverter1 = new ToDateConverter(field1);
            }

            public void visitBoolean(BooleanField field) throws Exception {
                fromStringConverter1 = new ToBooleanConverter(field);
            }

            public void visitGlob(GlobField<?> field) throws Exception {
                fromStringConverter1 = new FromStringConverter() {
                    public void convert(MutableGlob glob, String str) {
                        glob.set(field, GSonUtils.decode(new String(Base64.getUrlDecoder().decode(str), StandardCharsets.UTF_8), field.getTargetType()));
                    }
                };
            }

            public void visitGlobArray(GlobArrayField<?> field) throws Exception {
                fromStringConverter1 = new FromStringConverter() {
                    public void convert(MutableGlob glob, String str) {
                        glob.set(field, GSonUtils.decodeArray(new String(Base64.getUrlDecoder().decode(str), StandardCharsets.UTF_8), field.getTargetType()));
                    }
                };
            }
        }).fromStringConverter1;
    }

    public interface FromStringConverter {
        void convert(MutableGlob glob, String str);
    }

    public static class ToStringConverter implements FromStringConverter {
        final StringField field;

        public ToStringConverter(StringField field) {
            this.field = field;
        }

        public void convert(MutableGlob glob, String str) {
            if (str != null) {
                glob.set(field, str);
            }
        }
    }

    public static class ToIntegerConverter implements FromStringConverter {
        final IntegerField field;

        public ToIntegerConverter(IntegerField field) {
            this.field = field;
        }

        public void convert(MutableGlob glob, String str) {
            if (str != null) {
                glob.set(field, Integer.parseInt(str));
            }
        }
    }

    public static class ToBooleanConverter implements FromStringConverter {
        private final BooleanField field;

        public ToBooleanConverter(BooleanField field) {
            this.field = field;
        }

        public void convert(MutableGlob glob, String str) {
            if (str != null) {
                glob.set(field, Boolean.valueOf(str));
            }
        }
    }

    public static class ToDateTimeConverter implements FromStringConverter {
        private final DateTimeField dateTimeField;

        public ToDateTimeConverter(DateTimeField dateTimeField) {
            this.dateTimeField = dateTimeField;
        }

        public void convert(MutableGlob glob, String str) {
            if (str != null) {
                final int indexOfT = str.indexOf("T");
                if (indexOfT != -1) {
                    if (str.contains("+") || str.lastIndexOf("-") > indexOfT || str.endsWith("Z")) {
                        glob.set(dateTimeField, ZonedDateTime.parse(str));
                    } else {
                        glob.set(dateTimeField, ZonedDateTime.of(LocalDateTime.parse(str), ZoneId.systemDefault()));
                    }
                } else {
                    LocalDate parse = LocalDate.parse(str);
                    glob.set(dateTimeField, ZonedDateTime.of(parse, LocalTime.MIDNIGHT, ZoneId.systemDefault()));
                }
            }
        }
    }

    public static class ToDateConverter implements FromStringConverter {
        private final DateField dateField;

        public ToDateConverter(DateField dateField) {
            this.dateField = dateField;
        }

        public void convert(MutableGlob glob, String str) {
            if (str != null) {
                final int indexOfT = str.indexOf("T");
                if (indexOfT != -1) {
                    if (str.contains("+") || str.lastIndexOf("-") > indexOfT || str.endsWith("Z")) {
                        glob.set(dateField, ZonedDateTime.parse(str).toLocalDate());
                    } else {
                        glob.set(dateField, LocalDateTime.parse(str).toLocalDate());
                    }
                } else {
                    LocalDate parse = LocalDate.parse(str);
                    glob.set(dateField, parse);
                }
            }
        }
    }

    public static class ToLongConverter implements FromStringConverter {
        final LongField field;

        public ToLongConverter(LongField field) {
            this.field = field;
        }

        public void convert(MutableGlob glob, String str) {
            if (str != null) {
                glob.set(field, Long.parseLong(str));
            }
        }
    }

    public static class ToStringArrayConverter implements FromStringConverter {
        final StringArrayField field;
        private final String arraySeparator;

        public ToStringArrayConverter(StringArrayField field, String arraySeparator) {
            this.field = field;
            this.arraySeparator = arraySeparator;
        }

        public void convert(MutableGlob glob, String str) {
            if (str != null) {
                String[] data;
                if (arraySeparator != null) {
                    data = str.split(arraySeparator);
                } else {
                    data = new String[]{str};
                }
                String[] actual = glob.getOrEmpty(field);
                String[] newValue = new String[actual.length + data.length];
                System.arraycopy(actual, 0, newValue, 0, actual.length);
                for (int i = 0; i < data.length; i++) {
                    String d = data[i];
                    newValue[actual.length + i] = d;
                }
                glob.set(field, newValue);
            }
        }
    }

    public static class ToLongArrayConverter implements FromStringConverter {
        final LongArrayField field;
        private final String arraySeparator;

        public ToLongArrayConverter(LongArrayField field, String arraySeparator) {
            this.field = field;
            this.arraySeparator = arraySeparator;
        }

        public void convert(MutableGlob glob, String str) {
            if (str != null) {
                String[] data;
                if (arraySeparator != null) {
                    data = str.split(arraySeparator);
                } else {
                    data = new String[]{str};
                }
                long[] actual = glob.getOrEmpty(field);
                long[] newValue = new long[actual.length + data.length];
                System.arraycopy(actual, 0, newValue, 0, actual.length);
                for (int i = 0; i < data.length; i++) {
                    String d = data[i];
                    newValue[actual.length + i] = Long.parseLong(d);
                }
                glob.set(field, newValue);
            }
        }
    }

}
