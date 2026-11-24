package org.globsframework.http.server.apache;

import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.DataStreamChannel;
import org.apache.hc.core5.http.nio.ResponseChannel;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.globsframework.http.GlobHttpRequestHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Answers a bare status (403 for an unknown path, 405 for an undeclared verb, …) whatever the request carries.
 * It answers on the first event it gets — {@code callHandler} when there is no body, the first body buffer
 * otherwise — and drains whatever body follows, so the connection stays usable: a body used to reach a handler
 * that ignored it (or no handler at all, on an unknown path) and the client never got an answer.
 */
class StatusOnlyRequestHandler implements GlobHttpRequestHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(StatusOnlyRequestHandler.class);
    private final ResponseChannel responseChannel;
    private final HttpContext context;
    private final int code;
    private final Header[] headers;
    private boolean sent;

    StatusOnlyRequestHandler(ResponseChannel responseChannel, HttpContext context, int code, Header... headers) {
        this.responseChannel = responseChannel;
        this.context = context;
        this.code = code;
        this.headers = headers;
    }

    private void sendOnce() {
        if (sent) {
            return;
        }
        sent = true;
        BasicHttpResponse response = new BasicHttpResponse(code);
        for (Header header : headers) {
            response.addHeader(header);
        }
        try {
            responseChannel.sendResponse(response, null, context);
        } catch (HttpException | IOException e) {
            LOGGER.error("Fail to send " + code, e);
        }
    }

    @Override
    public void callHandler() {
        sendOnce();
    }

    @Override
    public void consumeRequest(ByteBuffer src) {
        src.position(src.limit());
        sendOnce();
    }

    @Override
    public void streamEnd(List<? extends Header> trailers) {
        sendOnce();
    }

    @Override
    public void produceResponse(DataStreamChannel channel) {
    }

    @Override
    public int availableInResponse() {
        return 0;
    }

    @Override
    public void releaseResources() {
    }

    @Override
    public void updateCapacityToReceiveData(CapacityChannel capacityChannel) throws IOException {
        capacityChannel.update(Integer.MAX_VALUE);
    }

    @Override
    public void failed(Exception cause) {
        LOGGER.debug("Connection lost while answering " + code, cause);
    }
}
