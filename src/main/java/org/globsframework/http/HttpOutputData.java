package org.globsframework.http;

import org.globsframework.core.model.Glob;

import java.io.InputStream;

public sealed interface HttpOutputData permits HttpOutputData.GlobArrayHttpOutputData, HttpOutputData.GlobHttpOutputData, HttpOutputData.KnownSizeStreamHttpOutputData {

    record SizedStream(InputStream stream, long size) {}

    static HttpOutputData asGlob(Glob glob) {
        return new GlobHttpOutputData(glob);
    }

    static HttpOutputData asGlobArray(Glob[] glob) {
        return new GlobArrayHttpOutputData(glob);
    }

    /**
     * Sent as {@code application/json}: kept for the callers that stream JSON. For any other content (a file
     * download, CSV, an image…) use {@link #asStream(InputStream, long, String)}.
     * <p>
     * The server closes {@code data} once it has been read to its end, and also if the client disconnects
     * before the end: the caller must not close it, and must not reuse it.
     */
    static HttpOutputData asStream(InputStream data, long size) {
        return new KnownSizeStreamHttpOutputData(data, size);
    }

    /**
     * @param contentType the full {@code Content-Type} value, e.g. {@code "application/pdf"} or
     *                    {@code "text/csv; charset=UTF-8"}; null means {@code application/json}.
     * @param headers     extra response headers, {@link org.globsframework.http.model.HttpHeader} Globs built with
     *                    {@code HttpHeader.create(name, value)} — e.g. a {@code Content-Disposition} for a download.
     *                    A name may repeat.
     *                    <p>
     *                    The server closes {@code data} once it has been read to its end, and also if the client
     *                    disconnects before the end: the caller must not close it, and must not reuse it.
     */
    static HttpOutputData asStream(InputStream data, long size, String contentType, Glob... headers) {
        return new KnownSizeStreamHttpOutputData(data, size, contentType, headers);
    }

    final class GlobHttpOutputData implements HttpOutputData {
        private final Glob glob;

        public GlobHttpOutputData(Glob glob) {
            this.glob = glob;
        }

        public Glob getGlob() {
            return glob;
        }
    }

    final class GlobArrayHttpOutputData implements HttpOutputData {
        private final Glob[] glob;

        public GlobArrayHttpOutputData(Glob[] glob) {
            this.glob = glob;
        }

        public Glob[] getGlob() {
            return glob;
        }
    }

    final class KnownSizeStreamHttpOutputData implements HttpOutputData {
        private final InputStream data;
        private final long size;
        private final String contentType;
        private final Glob[] headers;

        public KnownSizeStreamHttpOutputData(InputStream data, long size) {
            this(data, size, null);
        }

        public KnownSizeStreamHttpOutputData(InputStream data, long size, String contentType, Glob... headers) {
            this.data = data;
            this.size = size;
            this.contentType = contentType;
            this.headers = headers == null ? new Glob[0] : headers;
        }

        public SizedStream getStream() {
            return new SizedStream(data, size);
        }

        /** null when not given: the response is then sent as {@code application/json}. */
        public String getContentType() {
            return contentType;
        }

        /** {@link org.globsframework.http.model.HttpHeader} Globs; never null. */
        public Glob[] getHeaders() {
            return headers;
        }
    }
}
