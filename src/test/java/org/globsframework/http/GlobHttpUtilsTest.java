package org.globsframework.http;

import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.message.BasicNameValuePair;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.GlobTypeBuilderFactory;
import org.globsframework.core.metamodel.fields.*;
import org.globsframework.core.model.Glob;
import org.globsframework.core.model.MutableGlob;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

public class GlobHttpUtilsTest {

    @Test
    public void name() {
        HttpPost path = GlobHttpUtils.createPost("path", PARAM.TYPE.instantiate()
                .set(PARAM.aLong, 23)
                .set(PARAM.bool, true)
                .set(PARAM.str, "Some String with &=sdfsfd")
        );
        String s = path.getRequestUri();
        Assert.assertEquals("path?str=Some+String+with+%26%3Dsdfsfd&bool=true&aLong=23", s);
    }

    @Test
    public void testGlobInGlobInURL() {
        HttpPost path = GlobHttpUtils.createPost("path", PARAM.TYPE.instantiate()
                .set(PARAM.aLong, 23)
                .set(PARAM.bool, true)
                .set(PARAM.param, PARAM.TYPE.instantiate()
                        .set(PARAM.str, "some other info")
                        .set(PARAM.aLong, 42)
                )
        );
        String s = path.getRequestUri();
        Assert.assertEquals("path?bool=true&aLong=23&param=eyJfa2luZCI6IlBBUkFNIiwic3RyIjoic29tZSBvdGhlciBpbmZvIiwiYUxvbmciOjQyfQ%3D%3D", s);
    }

    @Test
    public void createPost_should_return_basic_route_when_params_are_null() {
        HttpPost path = GlobHttpUtils.createPost("path", null);
        Assert.assertEquals("path", path.getRequestUri());
    }

    @Test
    public void glob2ValuePairList_should_return_a_list_representing_the_glob_fields() {
        List<NameValuePair> list = GlobHttpUtils.glob2ValuePairList(PARAM.TYPE.instantiate()
                .set(PARAM.aLong, 23)
                .set(PARAM.bool, true)
                .set(PARAM.param, PARAM.TYPE.instantiate()
                        .set(PARAM.str, "some other info")
                        .set(PARAM.aLong, 42)
                )
                .set(PARAM.composedName, "John")
        );
        Assert.assertEquals(4, list.size());
        Assert.assertEquals(new BasicNameValuePair("bool", "true"), list.get(0));
        Assert.assertEquals(new BasicNameValuePair("aLong", "23"), list.get(1));
        Assert.assertEquals(new BasicNameValuePair("client.name", "John"), list.get(2));
        Assert.assertEquals(new BasicNameValuePair("param",
                "eyJfa2luZCI6IlBBUkFNIiwic3RyIjoic29tZSBvdGhlciBpbmZvIiwiYUxvbmciOjQyfQ=="), list.get(3));
    }

    @Test
    public void glob2ValuePairList_should_return_empty_list_when_params_are_null() {
        List<NameValuePair> list = GlobHttpUtils.glob2ValuePairList(null);
        Assert.assertTrue(list.isEmpty());
    }

    public static class TEST {
        public static GlobType TYPE;

        public static DateTimeField datetime;

        public static DateField date;

        public static StringArrayField multiString;

        static {
            GlobTypeBuilder typeBuilder = GlobTypeBuilderFactory.create("TEST");
            datetime = typeBuilder.declareDateTimeField("datetime");
            date = typeBuilder.declareDateField("date");
            multiString = typeBuilder.declareStringArrayField("multiString");
            TYPE = typeBuilder.build();
        }

    }

    @Test
    public void testTime() {
        {
            GlobHttpUtils.FromStringConverter converter = GlobHttpUtils.createConverter(TEST.datetime, ",");
            converter.convert(TEST.TYPE.instantiate(), "2021-09-01T14:55:43-02:00");
            converter.convert(TEST.TYPE.instantiate(), "2021-09-01T14:55:43+02:00");
            converter.convert(TEST.TYPE.instantiate(), "2021-09-01T14:55:43");
            converter.convert(TEST.TYPE.instantiate(), "2021-09-01");
        }
        {
            GlobHttpUtils.FromStringConverter converter = GlobHttpUtils.createConverter(TEST.date, ",");
            converter.convert(TEST.TYPE.instantiate(), "2021-09-01T14:55:43-02:00");
            converter.convert(TEST.TYPE.instantiate(), "2021-09-01T14:55:43+02:00");
            converter.convert(TEST.TYPE.instantiate(), "2021-09-01T14:55:43");
            converter.convert(TEST.TYPE.instantiate(), "2021-09-01");
        }
    }

    @Test
    public void multiValueStringIsAccumulatedByTheConverter() {
        // query params : the same name may appear several times, and each value may itself be a list
        GlobHttpUtils.FromStringConverter converter = GlobHttpUtils.createConverter(TEST.multiString, ",");
        MutableGlob glob = TEST.TYPE.instantiate();

        converter.convert(glob, "A,B");
        Assert.assertArrayEquals(new String[]{"A", "B"}, glob.get(TEST.multiString));

        converter.convert(glob, "C");
        Assert.assertArrayEquals(new String[]{"A", "B", "C"}, glob.get(TEST.multiString));

        converter.convert(glob, null);
        Assert.assertArrayEquals(new String[]{"A", "B", "C"}, glob.get(TEST.multiString));
    }

    @Test
    public void multiValueStringWithoutSeparatorKeepsTheWholeValue() {
        // path params are built without separator : a comma is a plain character
        GlobHttpUtils.FromStringConverter converter = GlobHttpUtils.createConverter(TEST.multiString, null);
        MutableGlob glob = TEST.TYPE.instantiate();

        converter.convert(glob, "A,B");
        Assert.assertArrayEquals(new String[]{"A,B"}, glob.get(TEST.multiString));
    }

    @Test
    public void multiValueStringIsSentAsASingleCommaSeparatedParam() {
        Glob parameters = TEST.TYPE.instantiate().set(TEST.multiString, new String[]{"A", "B", "C"});

        List<NameValuePair> list = GlobHttpUtils.glob2ValuePairList(parameters);
        Assert.assertEquals(1, list.size());
        Assert.assertEquals(new BasicNameValuePair("multiString", "A,B,C"), list.get(0));

        MutableGlob decoded = TEST.TYPE.instantiate();
        GlobHttpUtils.createConverter(TEST.multiString, ",").convert(decoded, list.get(0).getValue());
        Assert.assertArrayEquals(new String[]{"A", "B", "C"}, decoded.get(TEST.multiString));
    }

    @Test
    public void createRoute() {
        String r = GlobHttpUtils.createRoute("/xxx/{code}/yy/{userId}", Url.TYPE.instantiate().set(Url.code, "aCode").set(Url.userId, 33));
        Assert.assertEquals("/xxx/aCode/yy/33", r);

        String r2 = GlobHttpUtils.createRoute("xxx//{code}/yy/{userId}", Url.TYPE.instantiate().set(Url.code, "aCode").set(Url.userId, 33));
        Assert.assertEquals("/xxx/aCode/yy/33", r2);
        String r3 = GlobHttpUtils.createRoute("{code}/{userId}", Url.TYPE.instantiate().set(Url.code, "aCode").set(Url.userId, 33));
        Assert.assertEquals("/aCode/33", r3);
    }

    @Test
    public void createRouteEncodesPathValues() {
        String r = GlobHttpUtils.createRoute("/xxx/{code}/yy/{userId}",
                Url.TYPE.instantiate().set(Url.code, "a b/c?d#e%f+g&é").set(Url.userId, 33));
        Assert.assertEquals("/xxx/a%20b%2Fc%3Fd%23e%25f%2Bg%26%C3%A9/yy/33", r);
        // a valid request URI
        Assert.assertEquals(r, java.net.URI.create(r).getRawPath());
    }

    @Test
    public void createRouteEncodesEachSegmentOfATrailingWildcard() {
        String r = GlobHttpUtils.createRoute("/files/{multiString}",
                TEST.TYPE.instantiate().set(TEST.multiString, new String[]{"my dir", "a/b.txt"}));
        Assert.assertEquals("/files/my%20dir/a%2Fb.txt", r);
    }

    @Test
    public void pathSegmentEncodingRoundTrips() {
        for (String s : new String[]{"plain", "a b", "a+b", "100%", "é/ü?#&=", "%zz", "%", "a%2"}) {
            Assert.assertEquals(s, GlobHttpUtils.decodePathSegment(GlobHttpUtils.encodePathSegment(s)));
        }
        Assert.assertEquals("a+b", GlobHttpUtils.decodePathSegment("a+b"));
        // malformed escapes are kept as is
        Assert.assertEquals("%zz", GlobHttpUtils.decodePathSegment("%zz"));
        Assert.assertEquals("a%2", GlobHttpUtils.decodePathSegment("a%2"));
    }

    @Test
    public void urlMatcherDecodesPathValues() {
        String route = "/xxx/{code}/yy/{userId}";
        String r = GlobHttpUtils.createRoute(route, Url.TYPE.instantiate().set(Url.code, "a b/é").set(Url.userId, 33));
        Glob parsed = DefaultUrlMatcher.create(Url.TYPE, route).parse(r.substring(1).split("/"));
        Assert.assertEquals("a b/é", parsed.get(Url.code));
        Assert.assertEquals(33L, parsed.get(Url.userId).longValue());
    }

    static public class Url {
        public static GlobType TYPE;

        public static StringField code;

        public static LongField userId;

        static {
            GlobTypeBuilder typeBuilder = GlobTypeBuilderFactory.create("Url");
            code = typeBuilder.declareStringField("code");
            userId = typeBuilder.declareLongField("userId");
            TYPE = typeBuilder.build();
        }
    }

    static public class PARAM {
        public static GlobType TYPE;

        public static StringField str;

        public static BooleanField bool;

        public static LongField aLong;

        public static StringField composedName;

        public static GlobField<PARAM> param;

        static {
            GlobTypeBuilder typeBuilder = GlobTypeBuilderFactory.create("PARAM");
            str = typeBuilder.declareStringField("str");
            bool = typeBuilder.declareBooleanField("bool");
            aLong = typeBuilder.declareLongField("aLong");
            composedName = typeBuilder.declareStringField("client.name");
            param = typeBuilder.declareGlobField("param", () -> PARAM.TYPE);
            TYPE = typeBuilder.build();
        }
    }
}
