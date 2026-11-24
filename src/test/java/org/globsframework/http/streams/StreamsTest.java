package org.globsframework.http.streams;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The three buffer chains the handler moves request and response bodies through. They are exercised end to end by
 * the server tests, but only with bodies small enough to fit in their first buffer: the boundaries are checked here.
 */
public class StreamsTest {

    private static byte[] bytes(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        return data;
    }

    private static byte[] concat(List<ByteBuffer> buffers) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (ByteBuffer buffer : buffers) {
            ByteBuffer copy = buffer.duplicate();
            byte[] chunk = new byte[copy.remaining()];
            copy.get(chunk);
            out.writeBytes(chunk);
        }
        return out.toByteArray();
    }

    private static byte[] readAll(InputStream in, int chunk) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[chunk];
        int read;
        while ((read = in.read(buffer, 0, chunk)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    // ---- MultiBufferOutputStream

    @Test
    public void outputStreamKeepsSmallContentInASingleBuffer() throws IOException {
        MultiBufferOutputStream out = new MultiBufferOutputStream();
        byte[] data = bytes(100);
        out.write(data);
        out.close();

        Assert.assertEquals(100, out.size());
        Assert.assertEquals(1, out.data().size());
        Assert.assertArrayEquals(data, concat(out.data()));
    }

    @Test
    public void outputStreamChainsBuffersOnceTheFirstIsFull() throws IOException {
        MultiBufferOutputStream out = new MultiBufferOutputStream();
        byte[] data = bytes(10_000);
        out.write(data, 0, data.length);
        out.close();

        Assert.assertEquals(10_000, out.size());
        // 1024, then doubling: 1024 + 2048 + 4096 + 8192 >= 10_000
        Assert.assertEquals(4, out.data().size());
        Assert.assertArrayEquals(data, concat(out.data()));
    }

    @Test
    public void outputStreamSingleByteWritesCrossBufferBoundaries() throws IOException {
        MultiBufferOutputStream out = new MultiBufferOutputStream();
        byte[] data = bytes(3000);
        for (byte b : data) {
            out.write(b);
        }
        out.close();

        Assert.assertEquals(3000, out.size());
        Assert.assertArrayEquals(data, concat(out.data()));
    }

    @Test
    public void outputStreamMixesSingleBytesAndArraysAtTheBoundary() throws IOException {
        MultiBufferOutputStream out = new MultiBufferOutputStream();
        byte[] data = bytes(2500);
        out.write(data, 0, 1023);       // one byte short of the first buffer
        out.write(data[1023]);          // fills it exactly
        out.write(data, 1024, 1476);    // must open a new buffer before writing anything
        out.close();

        Assert.assertEquals(2500, out.size());
        Assert.assertArrayEquals(data, concat(out.data()));
    }

    @Test
    public void outputStreamOfNothingIsOneEmptyBuffer() {
        MultiBufferOutputStream out = new MultiBufferOutputStream();
        out.close();

        Assert.assertEquals(0, out.size());
        Assert.assertEquals(0, concat(out.data()).length);
    }

    // ---- MultiByteArrayInputStream

    @Test
    public void inputStreamOfNoBufferIsAtEnd() throws IOException {
        MultiByteArrayInputStream in = new MultiByteArrayInputStream();
        Assert.assertEquals(-1, in.read());
        Assert.assertEquals(-1, in.read(new byte[10], 0, 10));
    }

    @Test
    public void inputStreamReadsAcrossBuffersByteByByte() throws IOException {
        MultiByteArrayInputStream in = new MultiByteArrayInputStream();
        byte[] data = bytes(300);
        in.addBuffer(ByteBuffer.wrap(data, 0, 100));
        in.addBuffer(ByteBuffer.wrap(data, 100, 1));
        in.addBuffer(ByteBuffer.wrap(data, 101, 199));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            out.write(b);
        }
        Assert.assertArrayEquals(data, out.toByteArray());
        Assert.assertEquals(-1, in.read());
    }

    @Test
    public void inputStreamReadsAcrossBuffersInChunks() throws IOException {
        MultiByteArrayInputStream in = new MultiByteArrayInputStream();
        byte[] data = bytes(1000);
        for (int offset = 0; offset < data.length; offset += 128) {
            in.addBuffer(ByteBuffer.wrap(data, offset, Math.min(128, data.length - offset)));
        }
        // a chunk size that never lines up with the buffers
        Assert.assertArrayEquals(data, readAll(in, 77));
    }

    @Test
    public void inputStreamIgnoresEmptyBuffers() throws IOException {
        MultiByteArrayInputStream in = new MultiByteArrayInputStream();
        in.addBuffer(ByteBuffer.allocate(0));
        in.addBuffer(ByteBuffer.wrap(new byte[]{1, 2}));
        in.addBuffer(ByteBuffer.allocate(0));
        in.addBuffer(ByteBuffer.wrap(new byte[]{3}));

        Assert.assertArrayEquals(new byte[]{1, 2, 3}, readAll(in, 10));
    }

    @Test
    public void inputStreamCopiesTheByteBufferItIsGiven() throws IOException {
        MultiByteArrayInputStream in = new MultiByteArrayInputStream();
        ByteBuffer src = ByteBuffer.wrap(new byte[]{1, 2, 3});
        in.addBuffer(src);
        Assert.assertFalse("the source is consumed", src.hasRemaining());

        src.array()[0] = 42; // the reactor reuses its buffers
        Assert.assertEquals(1, in.read());
    }

    // ---- BufferedsInputStream

    @Test
    public void bufferedStreamReturnsWhatWasQueuedThenEnds() throws IOException {
        BufferedsInputStream in = new BufferedsInputStream();
        byte[] data = bytes(500);
        in.newBuffer(ByteBuffer.wrap(data, 0, 200), false);
        in.newBuffer(ByteBuffer.wrap(data, 200, 300), true);

        Assert.assertArrayEquals(data, readAll(in, 64));
    }

    /**
     * The end marker is consumed by the read that answers -1, so a second read finds an empty queue and waits for a
     * buffer nobody will send. The InputStream contract is to keep answering -1. The class has no caller in
     * src/main today; the reader is bounded here so the suite cannot hang on it.
     */
    @Test
    @org.junit.Ignore("bug: a read past the end blocks forever instead of answering -1")
    public void readingPastTheEndKeepsAnsweringMinusOne() throws Exception {
        BufferedsInputStream in = new BufferedsInputStream();
        in.newBuffer(ByteBuffer.wrap(new byte[]{1}), true);
        Assert.assertEquals(1, in.read());
        Assert.assertEquals(-1, in.read());

        CompletableFuture<Integer> secondRead = CompletableFuture.supplyAsync(in::read);
        try {
            Assert.assertEquals(-1, (int) secondRead.get(1, TimeUnit.SECONDS));
        } finally {
            in.close(); // releases the reader if it is stuck
        }
    }

    @Test
    public void bufferedStreamSingleByteReadSeesAllBuffers() {
        BufferedsInputStream in = new BufferedsInputStream();
        in.newBuffer(ByteBuffer.wrap(new byte[]{(byte) 0xFF}), false);
        in.newBuffer(null, false);
        in.newBuffer(ByteBuffer.wrap(new byte[]{2}), true);

        Assert.assertEquals("bytes are unsigned", 0xFF, in.read());
        Assert.assertEquals(2, in.read());
        Assert.assertEquals(-1, in.read());
    }

    @Test
    public void bufferedStreamWithOnlyTheEndMarkerIsEmpty() throws IOException {
        BufferedsInputStream in = new BufferedsInputStream();
        in.newBuffer(null, true);
        Assert.assertEquals(-1, in.read(new byte[4], 0, 4));
    }

    @Test
    public void bufferedStreamBlocksTheReaderUntilTheProducerFeedsIt() throws Exception {
        BufferedsInputStream in = new BufferedsInputStream();
        byte[] data = bytes(4096);
        CompletableFuture<byte[]> reader = CompletableFuture.supplyAsync(() -> {
            try {
                return readAll(in, 100);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });

        for (int offset = 0; offset < data.length; offset += 1000) {
            Assert.assertFalse("the reader cannot end before the last buffer", reader.isDone());
            in.newBuffer(ByteBuffer.wrap(data, offset, Math.min(1000, data.length - offset)), false);
            Thread.sleep(5);
        }
        in.newBuffer(null, true);

        Assert.assertArrayEquals(data, reader.get(5, TimeUnit.SECONDS));
    }

    @Test
    public void closingTheBufferedStreamWakesABlockedReader() throws Exception {
        BufferedsInputStream in = new BufferedsInputStream();
        CompletableFuture<Integer> reader = CompletableFuture.supplyAsync(in::read);
        Thread.sleep(50);
        Assert.assertFalse(reader.isDone());

        in.close();

        try {
            reader.get(5, TimeUnit.SECONDS);
            Assert.fail("a closed stream must not answer a value");
        } catch (java.util.concurrent.ExecutionException e) {
            Assert.assertTrue(e.getCause() instanceof IllegalStateException);
        }
    }

    @Test(expected = IllegalStateException.class)
    public void aClosedBufferedStreamRefusesNewBuffers() {
        BufferedsInputStream in = new BufferedsInputStream();
        in.close();
        in.newBuffer(ByteBuffer.wrap(new byte[]{1}), false);
    }

    @Test(expected = IndexOutOfBoundsException.class)
    public void bufferedStreamChecksTheRequestedRange() {
        new BufferedsInputStream().read(new byte[4], 2, 3);
    }
}
