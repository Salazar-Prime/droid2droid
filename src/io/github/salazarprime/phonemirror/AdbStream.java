package io.github.salazarprime.phonemirror;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;

/**
 * One multiplexed ADB stream. ADB allows a single unacknowledged write per direction,
 * so acknowledgements are the flow control: incoming data is acknowledged on arrival
 * until a reader falls far behind, and outgoing writes wait for the device's OKAY.
 */
final class AdbStream implements Closeable {
    private static final int HIGH_WATER_BYTES = 8 * 1024 * 1024;
    private static final int LOW_WATER_BYTES = 1024 * 1024;
    private static final int WRITE_TIMEOUT_MS = 15_000;

    final int localId;
    private final AdbConnection connection;
    private final Object lock = new Object();
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private byte[] head;
    private int headOffset;
    private int queuedBytes;
    private boolean ackOwed;
    private int remoteId;
    private boolean opened;
    private boolean writable;
    private boolean remoteClosed;
    private boolean localClosed;
    private IOException failure;
    private int readTimeoutMs;

    AdbStream(AdbConnection connection, int localId) {
        this.connection = connection;
        this.localId = localId;
    }

    int remoteId() {
        synchronized (lock) {
            return remoteId;
        }
    }

    /** Zero (the default) waits indefinitely. */
    void setReadTimeout(int millis) {
        synchronized (lock) {
            readTimeoutMs = millis;
        }
    }

    InputStream in() {
        return input;
    }

    OutputStream out() {
        return output;
    }

    @Override public void close() {
        synchronized (lock) {
            if (localClosed) return;
            localClosed = true;
            queue.clear();
            head = null;
            queuedBytes = 0;
            lock.notifyAll();
        }
        connection.sendClose(this);
    }

    // ---- called by AdbConnection ----

    void awaitOpen(String destination, int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (lock) {
            while (!opened && !remoteClosed) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) throw new SocketTimeoutException("The other phone did not answer");
                waitOn(remaining);
            }
            if (failure != null) throw new IOException(failure.getMessage(), failure);
            if (!opened) throw new AdbConnection.RefusedException("The other phone refused " + destination);
        }
    }

    void onOkay(int remote) {
        synchronized (lock) {
            if (!opened) {
                opened = true;
                remoteId = remote;
            }
            writable = true;
            lock.notifyAll();
        }
    }

    void onData(byte[] data) throws IOException {
        boolean acknowledge;
        synchronized (lock) {
            if (localClosed) return;
            queue.add(data);
            queuedBytes += data.length;
            acknowledge = queuedBytes <= HIGH_WATER_BYTES;
            ackOwed = !acknowledge;
            lock.notifyAll();
        }
        if (acknowledge) connection.sendOkay(this);
    }

    void onRemoteClose() {
        synchronized (lock) {
            remoteClosed = true;
            lock.notifyAll();
        }
    }

    void onConnectionLost(IOException cause) {
        synchronized (lock) {
            failure = cause;
            remoteClosed = true;
            lock.notifyAll();
        }
    }

    private void waitOn(long millis) throws IOException {
        try {
            lock.wait(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    private final InputStream input = new InputStream() {
        private final byte[] single = new byte[1];

        @Override public int read() throws IOException {
            int n = read(single, 0, 1);
            return n < 0 ? -1 : single[0] & 0xff;
        }

        @Override public int read(byte[] target, int offset, int length) throws IOException {
            if (length == 0) return 0;
            int copied;
            boolean acknowledge = false;
            synchronized (lock) {
                long deadline = readTimeoutMs > 0 ? System.currentTimeMillis() + readTimeoutMs : 0;
                while (head == null) {
                    if (localClosed) throw new IOException("Stream closed");
                    head = queue.poll();
                    headOffset = 0;
                    if (head != null) break;
                    if (remoteClosed) {
                        if (failure != null) throw new IOException(failure.getMessage(), failure);
                        return -1;
                    }
                    if (deadline == 0) {
                        waitOn(0);
                    } else {
                        long remaining = deadline - System.currentTimeMillis();
                        if (remaining <= 0) throw new SocketTimeoutException("The other phone stopped sending");
                        waitOn(remaining);
                    }
                }
                copied = Math.min(length, head.length - headOffset);
                System.arraycopy(head, headOffset, target, offset, copied);
                headOffset += copied;
                queuedBytes -= copied;
                if (headOffset == head.length) head = null;
                if (ackOwed && queuedBytes <= LOW_WATER_BYTES) {
                    ackOwed = false;
                    acknowledge = true;
                }
            }
            if (acknowledge) connection.sendOkay(AdbStream.this);
            return copied;
        }

        @Override public int available() {
            synchronized (lock) {
                return queuedBytes;
            }
        }

        @Override public void close() {
            AdbStream.this.close();
        }
    };

    private final OutputStream output = new OutputStream() {
        @Override public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override public void write(byte[] source, int offset, int length) throws IOException {
            int max = connection.maxPayload();
            while (length > 0) {
                int chunk = Math.min(length, max);
                synchronized (lock) {
                    long deadline = System.currentTimeMillis() + WRITE_TIMEOUT_MS;
                    while (!writable && !remoteClosed && !localClosed) {
                        long remaining = deadline - System.currentTimeMillis();
                        if (remaining <= 0) throw new SocketTimeoutException("The other phone stopped responding");
                        waitOn(remaining);
                    }
                    if (failure != null) throw new IOException(failure.getMessage(), failure);
                    if (remoteClosed || localClosed) throw new EOFException("Stream closed");
                    writable = false;
                }
                connection.sendData(AdbStream.this, source, offset, chunk);
                offset += chunk;
                length -= chunk;
            }
        }

        @Override public void close() {
            AdbStream.this.close();
        }
    };
}
