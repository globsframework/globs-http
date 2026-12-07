package org.globsframework.http.server.apache;

import org.apache.hc.core5.http.*;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.impl.BasicEntityDetails;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.DataStreamChannel;
import org.apache.hc.core5.http.nio.ResponseChannel;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.fields.*;
import org.globsframework.core.model.Glob;
import org.globsframework.core.model.MutableGlob;
import org.globsframework.http.*;
import org.globsframework.http.model.HttpBodyData;
import org.globsframework.http.model.HttpHeader;
import org.globsframework.http.model.HttpGlobResponse;
import org.globsframework.http.model.StatusCode;
import org.globsframework.http.streams.MultiBufferOutputStream;
import org.globsframework.http.streams.MultiByteArrayInputStream;
import org.globsframework.json.GSonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;

public class DefaultGlobHttpRequestHandler implements GlobHttpRequestHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger("org.globsframework.http.DefaultGlobHttpRequestHandler");
    public static final byte[] EMPTY_BYTE_ARRAY = new byte[0];
    private static final Map<GlobType, Map<String, Field>> HEADER_FIELDS = new ConcurrentHashMap<>();
    private final HttpOperation operation;
    private final Glob urlGlob;
    private final Glob paramType;
    private final HttpRequest request;
    private final EntityDetails requestEntityDetails;
    private final ResponseChannel responseChannel;
    private final HttpContext context;
    private final Glob header;
    // volatile: assigned by the worker thread (in the response* methods, before sendResponse)
    // and read by the I/O reactor thread under the monitor in produceResponse/availableInResponse.
    private volatile DataToSendProvider stream;
    // the InputStream of a KnownSizeStreamHttpOutputData response, from responseStream until closed: the server
    // owns it once the handler returned it, and closes it when the send ends or the exchange fails.
    private volatile InputStream responseInputStream;
    // true while sendResponse runs; see produceResponse.
    private volatile boolean committingResponse;
    private MultiByteArrayInputStream multiByteArrayInputStream;
    private long responseSize;
    private ByteBuffer currentResponseBuffer;
    private final long maxBodySize;
    // I/O reactor thread only, like multiByteArrayInputStream.
    private long receivedBodySize;
    private boolean bodyRejected;

    public DefaultGlobHttpRequestHandler(HttpOperation operation, Glob urlGlob, Glob paramType, HttpRequest request,
                                         EntityDetails requestEntityDetails, ResponseChannel responseChannel, HttpContext context) {
        this(operation, urlGlob, paramType, request, requestEntityDetails, responseChannel, context, Long.MAX_VALUE);
    }

    public DefaultGlobHttpRequestHandler(HttpOperation operation, Glob urlGlob, Glob paramType, HttpRequest request,
                                         EntityDetails requestEntityDetails, ResponseChannel responseChannel, HttpContext context,
                                         long maxBodySize) {
        this.maxBodySize = maxBodySize;
        this.operation = operation;
        this.urlGlob = urlGlob;
        this.paramType = paramType;
        this.request = request;
        this.requestEntityDetails = requestEntityDetails;
        this.responseChannel = responseChannel;
        this.context = context;
        GlobType headerType = operation.getHeaderType();
        this.header = headerType != null ? parseHeader(headerType, request.getHeaders()) : null;
    }

    /**
     * Header names are case-insensitive (RFC 9110) and clients do not agree on a casing, so fields are
     * matched on the lower-cased name. The per-type map is built once and cached rather than rescanning
     * the metamodel for every header of every request.
     */
    private static Map<String, Field> fieldsByLowerCaseName(GlobType headerType) {
        return HEADER_FIELDS.computeIfAbsent(headerType, type -> {
            Map<String, Field> byName = new HashMap<>();
            for (Field field : type.getFields()) {
                byName.put(field.getName().toLowerCase(Locale.ROOT), field);
            }
            return byName;
        });
    }

    private Glob parseHeader(GlobType headerType, Header[] allHeaders) {
        MutableGlob instance = headerType.instantiate();
        Map<String, Field> byName = fieldsByLowerCaseName(headerType);
        for (Header allHeader : allHeaders) {
            final String name = allHeader.getName();
            final Field field = byName.get(name.toLowerCase(Locale.ROOT));
            if (field != null) {
                if (field instanceof StringField) {
                    instance.set(field.asStringField(), allHeader.getValue());
                } else if (field instanceof IntegerField) {
                    instance.set(field.asIntegerField(), Integer.parseInt(allHeader.getValue()));
                } else if (field instanceof LongField) {
                    instance.set(field.asLongField(), Long.parseLong(allHeader.getValue()));
                } else if (field instanceof BooleanField) {
                    instance.set(field.asBooleanField(), Boolean.parseBoolean(allHeader.getValue()));
                }
            }
        }
        return instance;
    }

    public void callHandler() {
        operation.getExecutor().execute(() -> {
            callHandler(null);
        });
    }

    public void streamEnd(List<? extends Header> trailers) {
        if (bodyRejected) {
            // answered 413 already
        } else if (multiByteArrayInputStream != null) {
            operation.getExecutor().execute(() -> {
                if (operation.getBodyType() != null) {
                    Glob glob;
                    try {
                        glob = GSonUtils.decode(new InputStreamReader(multiByteArrayInputStream, UTF_8), operation.getBodyType());
                    } catch (Exception e) {
                        // escaping here, the exception closed the connection without any response
                        sendMalformedBody(e);
                        return;
                    }
                    callHandler(HttpInputData.fromGlob(glob));
                } else {
                    callHandler(HttpInputData.fromStream(multiByteArrayInputStream, requestEntityDetails.getContentLength()));
                }
            });
        } else {
            // already called in consumeRequest
        }
    }

    public void consumeRequest(ByteBuffer src) {
        if (isOverBodyLimit(src)) {
            return;
        }
        if (multiByteArrayInputStream != null) {
            multiByteArrayInputStream.addBuffer(src);
        } else if (src.limit() - src.position() == requestEntityDetails.getContentLength()) {
            HttpInputData inputData;
            if (operation.getBodyType() != null) {
                Glob glob = null;
                try {
                    CharBuffer decode = UTF_8.decode(src);
                    glob = GSonUtils.decode(new Reader() {
                        public int read(char[] chars, int offset, int length) throws IOException {
                            // -1 at the end, as the Reader contract says: answering 0 there made Gson ask again
                            // forever on a truncated document, spinning the I/O reactor thread.
                            if (!decode.hasRemaining()) {
                                return length == 0 ? 0 : -1;
                            }
                            int maxLen = Math.min(length, decode.remaining());
                            decode.get(chars, offset, maxLen);
                            return maxLen;
                        }

                        public void close() throws IOException {
                        }
                    }, operation.getBodyType());
                } catch (Exception e) {
                    sendMalformedBody(e);
                    return;
                }
                inputData = HttpInputData.fromGlob(glob);
            } else {
                int len = src.remaining();
                byte[] dst = new byte[len];
                src.get(dst);
                inputData = HttpInputData.fromStream(new ByteArrayInputStream(dst), len);
            }
            operation.getExecutor().execute(() -> {
                callHandler(inputData);
            });
        } else {
            multiByteArrayInputStream = new MultiByteArrayInputStream();
            multiByteArrayInputStream.addBuffer(src);
        }
    }

    /**
     * The 413 goes out on the first byte past the limit — straight away when the Content-Length announces it — and
     * the buffered part is dropped. What is left of the body is still read, and thrown away: closing the connection
     * instead would make a client that sends its whole body before reading the response (most blocking clients) see
     * a reset rather than the 413, and draining keeps the connection reusable.
     */
    private boolean isOverBodyLimit(ByteBuffer src) {
        if (bodyRejected) {
            src.position(src.limit());
            return true;
        }
        receivedBodySize += src.remaining();
        if (receivedBodySize <= maxBodySize && requestEntityDetails.getContentLength() <= maxBodySize) {
            return false;
        }
        bodyRejected = true;
        multiByteArrayInputStream = null;
        src.position(src.limit());
        sendStatusWithReason(413, "Request body larger than " + maxBodySize + " bytes");
        return true;
    }

    private void callHandler(HttpInputData inputData) {
        try {
            operation.consume(inputData, urlGlob, paramType, header)
                    .whenComplete((httpOutputData, throwable) -> {
                        if (throwable != null) {
                            if (throwable instanceof CompletionException) {
                                manageException(throwable.getCause());
                            } else {
                                manageException(throwable);
                            }
                        } else if (httpOutputData != null) {
                            switch (httpOutputData) {
                                case HttpOutputData.GlobArrayHttpOutputData outputData -> reponseGlobArray(outputData);
                                case HttpOutputData.GlobHttpOutputData outputData -> responseGlob(outputData);
                                case HttpOutputData.KnownSizeStreamHttpOutputData outputData ->
                                        responseStream(outputData);
                            }
                        } else {
                            send204();
                        }
                    });
        } catch (Exception ex) {
            manageException(ex);
        }
    }

    private void responseStream(HttpOutputData.KnownSizeStreamHttpOutputData outputData) {
        HttpOutputData.SizedStream data = outputData.getStream();
        if (data.size() == 0L) {
            // never read, so closed right away; the headers still go out, as for an empty GlobHttpContent
            closeResponseStream(data.stream());
            sendHttpResponse(withHeaders(new BasicHttpResponse(204), outputData.getHeaders()), null);
            return;
        }
        responseInputStream = data.stream();
        stream = new DataToSendProvider() {
            byte[] buffer = new byte[8192]; // can be reused

            public ByteBuffer nextBufferToSend() {
                InputStream in = responseInputStream;
                if (in == null) {
                    // closed by failed()/releaseResources() after an interruption
                    return null;
                }
                int read;
                try {
                    read = in.read(buffer);
                } catch (IOException e) {
                    closeResponseStream();
                    return null;
                }
                if (read < 0) {
                    closeResponseStream();
                    return null;
                }
                return ByteBuffer.wrap(buffer, 0, read);
            }
        };
        responseSize = data.size();
        // used to be application/json whatever the stream held
        String contentType = outputData.getContentType();
        sendHttpResponse(withHeaders(new BasicHttpResponse(200), outputData.getHeaders()),
                new BasicEntityDetails(responseSize,
                        contentType == null ? ContentType.APPLICATION_JSON : ContentType.parse(contentType)));
    }

    private static BasicHttpResponse withHeaders(BasicHttpResponse response, Glob[] headers) {
        for (Glob header : headers) {
            response.addHeader(header.get(HttpHeader.name), header.get(HttpHeader.value));
        }
        return response;
    }

    private void responseGlob(HttpOutputData.GlobHttpOutputData outputData) {
        Glob glob = outputData.getGlob();
        if (glob == null) {
            send204();
            return;
        }
        if (glob.getType() == GlobHttpContent.TYPE) {
            responseFromHttpContent(glob);
            return;
        }
        if (glob.getType().hasAnnotation(HttpGlobResponse.UNIQUE_KEY)) {
            responseCustomHttpContent(glob);
            return;
        }
        MultiBufferOutputStream out = new MultiBufferOutputStream();
        OutputStreamWriter streamWriter = new OutputStreamWriter(out);
        GSonUtils.encode(streamWriter, outputData.getGlob(), false);
        try {
            streamWriter.close();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        List<ByteBuffer> data = out.data();
        stream = () -> data.isEmpty() ? null : data.remove(0);
        responseSize = out.size();
        sendHttpResponse(new BasicHttpResponse(200), new BasicEntityDetails(responseSize,
                ContentType.APPLICATION_JSON));
    }

    private void reponseGlobArray(HttpOutputData.GlobArrayHttpOutputData outputData) {
        MultiBufferOutputStream out = new MultiBufferOutputStream();
        OutputStreamWriter streamWriter = new OutputStreamWriter(out);
        GSonUtils.encode(streamWriter, outputData.getGlob(), false);
        try {
            streamWriter.close();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        List<ByteBuffer> data = out.data();
        stream = () -> data.isEmpty() ? null : data.remove(0);
        responseSize = out.size();
        sendHttpResponse(new BasicHttpResponse(200), new BasicEntityDetails(responseSize,
                ContentType.APPLICATION_JSON));
    }

    private void manageException(Throwable throwable) {
        if (throwable instanceof HttpExceptionWithContent) {
            sendStatus(((HttpExceptionWithContent) throwable).getCode(),
                    GSonUtils.encode(((HttpExceptionWithContent) throwable).getContent()),
                    ContentType.APPLICATION_JSON
            );
        } else if (throwable instanceof org.globsframework.http.HttpException) {
            sendStatusWithReason(((org.globsframework.http.HttpException) throwable).getCode(),
                    ((org.globsframework.http.HttpException) throwable).getOriginalMessage());
        } else {
            send500(throwable);
        }
    }

    /** A body that does not decode is the client's mistake: 400, logged without a stack at error level. */
    private void sendMalformedBody(Exception ex) {
        LOGGER.debug("Malformed request body", ex);
        sendStatusWithReason(400, "Malformed request body");
    }

    private void send500(Throwable ex) {
        LOGGER.error("Fail to handle request", ex);
        sendHttpResponse(new BasicHttpResponse(500), null);
    }

    private void sendStatusWithReason(int statusCode, String reason) {
        LOGGER.info("Response code " + statusCode + " : " + reason);
        sendHttpResponse(new BasicHttpResponse(statusCode, reason), null);
    }

    private void sendStatus(int statusCode, String message, ContentType contentType) {
        LOGGER.info("Response code " + statusCode + " : " + message);
        byte[] data = message.getBytes(UTF_8);
        AtomicReference<ByteBuffer> wrap = new AtomicReference<>(ByteBuffer.wrap(data));
        stream = () -> {
            try {
                return wrap.get();
            } finally {
                wrap.set(null);
            }
        };
        sendHttpResponse(new BasicHttpResponse(statusCode), new BasicEntityDetails(data.length, contentType));
    }

    private void sendHttpResponse(BasicHttpResponse statusCode,
                                  EntityDetails responseEntityDetails) {
        try {
            // Headers declared through HttpServerRegister.addHeader used to be dropped: the only code
            // pushing them into the response lived in the pre-httpcore5 handler. Every response goes
            // through here, so this is where they belong.
            operation.headers(statusCode::addHeader);
            committingResponse = true;
            try {
                responseChannel.sendResponse(statusCode, responseEntityDetails, context);
            } finally {
                committingResponse = false;
            }
        } catch (HttpException e) {
            LOGGER.error("Fail to send response (http error)", e);
        } catch (IOException e) {
            LOGGER.error("Fail to send response (io error)", e);
        }
    }

    private void responseFromHttpContent(Glob glob) {
        var ref = new Object() {
            byte[] bytes = glob.get(GlobHttpContent.content, EMPTY_BYTE_ARRAY);
        };
        stream = ref.bytes.length > 0 ? () -> {
            try {
                return ref.bytes != null ? ByteBuffer.wrap(ref.bytes) : null;
            } finally {
                ref.bytes = null;
            }
        } : null;
        BasicHttpResponse response =
                new BasicHttpResponse(glob.get(GlobHttpContent.statusCode, ref.bytes.length == 0 ? 204 : 200));
        withHeaders(response, glob.getOrEmpty(GlobHttpContent.headers));
        sendHttpResponse(response,
                ref.bytes.length == 0 ? null : new BasicEntityDetails(ref.bytes.length,
                        ContentType.create(
                                glob.get(GlobHttpContent.mimeType, "application/octet-stream"),
                                glob.get(GlobHttpContent.charset))));
    }

    private void responseCustomHttpContent(Glob glob) {
        try {
            GlobType globType = glob.getType();
            Field fieldWithStatusCode = globType.findFieldWithAnnotation(StatusCode.UNIQUE_KEY);
            Field fieldWithData = globType.findFieldWithAnnotation(HttpBodyData.UNIQUE_KEY);

            int statusCode;
            String strData;
            if (fieldWithStatusCode instanceof IntegerField statusField
                && (fieldWithData instanceof GlobField<?> || fieldWithData instanceof GlobArrayField)) {

                if (fieldWithData instanceof GlobField<?> globDataField) {
                    Glob data = glob.get(globDataField);
                    strData = data != null ? GSonUtils.encode(data, false) : null;
                } else {
                    Glob[] data = glob.get((GlobArrayField<?>) fieldWithData);
                    strData = data != null ? GSonUtils.encode(data, false) : null;
                }

                statusCode = glob.get(statusField, strData == null ? 204 : 200);

                var ref = new Object() {
                    byte[] bytes = strData != null ? strData.getBytes(UTF_8) : null;
                };
                stream = ref.bytes != null ? () -> {
                    try {
                        return ref.bytes != null ? ByteBuffer.wrap(ref.bytes) : null;
                    } finally {
                        ref.bytes = null;
                    }
                } : null;
                // through sendHttpResponse, which adds the headers declared on the route
                sendHttpResponse(new BasicHttpResponse(statusCode),
                        ref.bytes == null ? null :
                                new BasicEntityDetails(ref.bytes.length, ContentType.APPLICATION_JSON));
            } else {
                // used to send nothing at all, leaving the client to its timeout
                send500(new IllegalStateException(globType.getName() + " is an HttpGlobResponse without an Integer "
                        + "StatusCode field and a Glob or GlobArray HttpBodyData field"));
            }
        } catch (RuntimeException e) {
            send500(e);
        }
    }

    private void send204() {
        sendHttpResponse(new BasicHttpResponse(204), null);
    }

    interface DataToSendProvider {
        ByteBuffer nextBufferToSend();
    }

    // synchronized because produce() is invoked both from the thread calling sendResponse (synchronously,
    // inside httpcore's commitResponse) and from the I/O reactor thread on output-ready events.
    public synchronized void produceResponse(DataStreamChannel channel) throws IOException {
        // Do not write the body from inside sendResponse: leave it to the reactor's output event. httpcore
        // requests that event itself (commitResponse moves the response IDLE -> BODY and calls requestOutput).
        // Writing here instead lets a body be written and its stream ended from a worker thread while the
        // reactor runs onOutput: the reactor flushes the body and clears OP_WRITE while the message is still
        // open, then the worker's endStream finds the buffer empty and requests no further output event, and
        // commitResponse skips requestOutput because the response is already COMPLETE. The exchange is then
        // never retired (ServerHttp1StreamDuplexer.outputEnd), so the next keep-alive request is parked
        // behind it in the pipeline. A next response with a body wakes it up again; a bodiless one (204,
        // HttpException) requests no output and never leaves.
        if (committingResponse) {
            return;
        }
        // Finish writing a buffer that was only partially accepted by the channel last time.
        if (currentResponseBuffer != null && currentResponseBuffer.hasRemaining()) {
            channel.write(currentResponseBuffer);
            if (currentResponseBuffer.hasRemaining()) {
                return; // channel cannot accept more for now; wait for the next output event
            }
            currentResponseBuffer = null;
        }
        // Write as many buffers as the channel will accept, then terminate the stream.
        while (stream != null) {
            ByteBuffer next = stream.nextBufferToSend();
            if (next == null) {
                stream = null;
                channel.endStream(List.of());
                return;
            }
            if (!next.hasRemaining()) {
                continue;
            }
            channel.write(next);
            if (next.hasRemaining()) {
                currentResponseBuffer = next; // channel full; keep the rest for the next event
                return;
            }
        }
    }

    // synchronized and non-destructive: available() is only a hint (see AsyncDataProducer) and must
    // not consume the stream, otherwise it would race with produceResponse over the shared buffer.
    @Override
    public synchronized int availableInResponse() {
        if (currentResponseBuffer != null && currentResponseBuffer.hasRemaining()) {
            return currentResponseBuffer.remaining();
        }
        // As long as the provider is set there may be more data to send (or a stream to terminate):
        // return a positive hint so produceResponse() gets triggered to do the actual work.
        return stream != null ? 1 : 0;
    }

    @Override
    public void releaseResources() {
        // safety net: the exchange is retired (response fully sent, or failed) — close a response stream
        // that is still open, e.g. when sendResponse itself threw before any byte was produced.
        closeResponseStream();
    }

    /** Closes the current response stream at most once; safe from the worker and the I/O reactor threads. */
    private synchronized void closeResponseStream() {
        closeResponseStream(responseInputStream);
        responseInputStream = null;
    }

    private static void closeResponseStream(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException e) {
                LOGGER.debug("Fail to close response stream", e);
            }
        }
    }

    /**
     * httpcore stops reading a request body once its initial HTTP/1.1 window (64 KB) is used up, and asks here for
     * more; left empty, a larger body was never read to the end. The body is buffered whole before the handler
     * runs, so there is nothing to pace: grant everything, as httpcore's own {@code BasicAsyncEntityConsumer} does.
     */
    @Override
    public void updateCapacityToReceiveData(CapacityChannel capacityChannel) throws IOException {
        capacityChannel.update(Integer.MAX_VALUE);
    }

    @Override
    public void failed(Exception cause) {
        // the exchange is over (client gone, connection reset): a response stream still being sent is
        // closed here, it will not be read to its end anymore.
        closeResponseStream();
        // An I/O failure here is the client going away (connection reset, broken pipe): routine under load,
        // e.g. a load generator closing its pipelined connections at the end of a run. Not a server error.
        if (cause instanceof IOException) {
            LOGGER.debug("Connection lost while handling request", cause);
            return;
        }
        LOGGER.error("Fail to handle request", cause);
    }

//        private static byte[] getBoundaryIfMultipart(Header[] headers) {
//        byte[] boundary = null;
//        if (headers == null || headers.length == 0) {
//            return null;
//        }
//        for (Header element : headers) {
//            if (element.getName().equals(ContentType.MULTIPART_FORM_DATA.getMimeType())) {
//                for (NameValuePair parameter : element.getParameters()) {
//                    if (parameter.getName().equals("boundary")) {
//                        boundary = parameter.getValue().getBytes(Consts.ISO_8859_1);
//                    }
//                }
//            }
//        }
//        return boundary;
//    }

    // TODO =>feed a glob
//    public static class MultipartInputStream extends InputStream {
//        private final MultipartStream multipartStream;
//        final ReusableByteArrayOutputStream output = new ReusableByteArrayOutputStream();
//        private byte[] content;
//        private boolean hasMore;
//        int currentPos;
//        private int size;
//
//        public MultipartInputStream(MultipartStream multipartStream) throws IOException {
//            this.multipartStream = multipartStream;
//            hasMore = multipartStream.skipPreamble();
//            if (hasMore) {
//                readNext();
//            }
//        }
//
//        public int read(byte[] b, int off, int len) throws IOException {
//            if (currentPos < size) {
//                int realLen = Math.min(size - currentPos, len);
//                System.arraycopy(content, currentPos, b, off, realLen);
//                currentPos += realLen;
//                return realLen;
//            } else {
//                if (hasMore) {
//                    readNext();
//                    return read(b, off, len);
//                } else {
//                    return -1;
//                }
//            }
//        }
//
//        public int read() throws IOException {
//            if (currentPos < size) {
//                return content[currentPos++] & 0xff;
//            }
//            if (hasMore) {
//                readNext();
//            } else {
//                return -1;
//            }
//            return read();
//        }
//
//        private void readNext() throws IOException {
//            LOGGER.debug("Read next part");
//            multipartStream.readHeaders();
//            output.reset();
//            multipartStream.readBodyData(output);
//            content = output.getBuffer();
//            currentPos = 0;
//            size = output.size();
//            hasMore = multipartStream.readBoundary();
//        }
//    }

}
