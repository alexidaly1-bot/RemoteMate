package com.remotemate;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;

/**
 * A small ADB client over Wi-Fi (TCP port 5555), enough to send shell commands to a Fire TV.
 * The first time, the TV asks "Allow USB debugging?"; after "Always allow", it remembers this phone's key.
 * Pure Java so it can be tested off the phone. Protocol: AOSP system/core/adb/protocol.txt.
 */
final class Adb implements Closeable {
    static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f, OKAY = 0x59414b4f, CLSE = 0x45534c43, WRTE = 0x45545257;
    static final int VERSION = 0x01000000, MAX_DATA = 256 * 1024;
    static final int TOKEN = 1, SIGNATURE = 2, PUBLIC_KEY = 3;

    /** Thrown when the TV didn't allow this phone (or the user didn't answer in time). */
    static final class NotAllowed extends IOException { NotAllowed(String m) { super(m); } }

    private final Socket sock;
    private final DataInputStream in;
    private final OutputStream out;
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private volatile boolean closed;
    private int maxData = 4096;

    /** One service on the TV, e.g. "shell:" (an open shell) or "shell:pm list packages" (one command). */
    final class Stream {
        final int localId;
        volatile int remoteId;
        volatile boolean done;
        final Semaphore okay = new Semaphore(0);
        final CountDownLatch finished = new CountDownLatch(1);
        final ByteArrayOutputStream output = new ByteArrayOutputStream();

        Stream(int id) { localId = id; }

        /** Writes to the stream and waits for the TV to take it. */
        void write(String s) throws IOException {
            byte[] d = s.getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < d.length; i += maxData) {
                byte[] part = java.util.Arrays.copyOfRange(d, i, Math.min(d.length, i + maxData));
                send(WRTE, localId, remoteId, part);
                awaitOkay();
            }
        }

        void awaitOkay() throws IOException {
            try {
                if (!okay.tryAcquire(5, TimeUnit.SECONDS)) throw new IOException("The TV stopped answering.");
            } catch (InterruptedException e) { throw new IOException(e); }
            if (done || closed) throw new IOException("The TV closed the connection.");
        }

        void close() {
            if (done) return;
            done = true;
            streams.remove(localId);
            try { send(CLSE, localId, remoteId, new byte[0]); } catch (IOException ignored) { }
            finished.countDown();
        }
    }

    private Adb(Socket s) throws IOException {
        sock = s;
        in = new DataInputStream(s.getInputStream());
        out = s.getOutputStream();
    }

    boolean isOpen() { return !closed; }

    // ---------------- connecting ----------------

    /**
     * Connects and signs in with the phone's key. If the TV doesn't know the key yet it shows "Allow USB debugging?";
     * waiting runs then, and this waits up to allowWaitMs for the person to press Allow. Blocking.
     */
    static Adb connect(String host, int port, PrivateKey key, RSAPublicKey pub, String phoneName, int allowWaitMs, Runnable waiting) throws IOException {
        Socket s = new Socket(java.net.Proxy.NO_PROXY);
        s.connect(new InetSocketAddress(host, port), 4000);
        s.setSoTimeout(8000);
        s.setTcpNoDelay(true);
        Adb a = new Adb(s);
        try {
            a.send(CNXN, VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.US_ASCII));
            boolean signed = false, sentKey = false;
            while (true) {
                int[] h = new int[6];
                byte[] data;
                try { data = a.read(h); } catch (IOException e) {
                    // after the TV has shown "Allow USB debugging?", a closed connection or no answer means not allowed
                    if (sentKey) throw new NotAllowed("The TV didn't allow this phone. Try again and choose Allow on the TV.");
                    throw e;
                }
                if (h[0] == AUTH && h[1] == TOKEN) {
                    if (!signed) {
                        a.send(AUTH, SIGNATURE, 0, sign(key, data));
                        signed = true;
                    } else if (!sentKey) {
                        a.send(AUTH, PUBLIC_KEY, 0, publicKey(pub, phoneName));
                        sentKey = true;
                        if (waiting != null) waiting.run();
                        s.setSoTimeout(allowWaitMs);
                    } else {
                        throw new NotAllowed("The TV said no. Try again and choose Allow on the TV.");
                    }
                } else if (h[0] == CNXN) {
                    a.maxData = Math.max(1024, Math.min(h[2], MAX_DATA));
                    break;
                }
            }
            s.setSoTimeout(0);
            Thread t = new Thread(a::readLoop, "adb-read");
            t.setDaemon(true);
            t.start();
            return a;
        } catch (IOException e) {
            a.close();
            throw e;
        }
    }

    /** ADB signs the 20-byte token as if it were a SHA-1 hash (PKCS#1 v1.5). */
    static byte[] sign(PrivateKey key, byte[] token) throws IOException {
        byte[] prefix = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};
        byte[] digestInfo = new byte[prefix.length + token.length];
        System.arraycopy(prefix, 0, digestInfo, 0, prefix.length);
        System.arraycopy(token, 0, digestInfo, prefix.length, token.length);
        try {
            Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            c.init(Cipher.ENCRYPT_MODE, key);
            return c.doFinal(digestInfo);
        } catch (Exception e) { throw new IOException("Couldn't sign in to the TV: " + e.getMessage()); }
    }

    /** The phone's public key in Android's format: base64 of {len, n0inv, n[], rr[], e} then " name". */
    static byte[] publicKey(RSAPublicKey pub, String name) {
        BigInteger n = pub.getModulus();
        int words = (n.bitLength() + 31) / 32;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32));
        BigInteger rr = BigInteger.ONE.shiftLeft(words * 32 * 2).mod(n);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(words);
        b.putInt(n0inv.intValue());
        for (int i = 0; i < words; i++) b.putInt(n.shiftRight(32 * i).mod(r32).intValue());
        for (int i = 0; i < words; i++) b.putInt(rr.shiftRight(32 * i).mod(r32).intValue());
        b.putInt(pub.getPublicExponent().intValue());
        String s = Base64.getEncoder().encodeToString(b.array()) + " " + name.replaceAll("[^A-Za-z0-9@._-]", "_") + "\0";
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    // ---------------- messages ----------------

    void send(int cmd, int a0, int a1, byte[] data) throws IOException {
        int sum = 0;
        for (byte x : data) sum += x & 0xff;
        ByteBuffer h = ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(cmd).putInt(a0).putInt(a1).putInt(data.length).putInt(sum).putInt(~cmd).put(data);
        synchronized (out) {
            out.write(h.array());
            out.flush();
        }
    }

    private byte[] read(int[] h) throws IOException {
        byte[] head = new byte[24];
        in.readFully(head);
        ByteBuffer b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 6; i++) h[i] = b.getInt();
        if (h[5] != ~h[0]) throw new IOException("Bad message from the TV.");
        if (h[3] < 0 || h[3] > 1024 * 1024) throw new IOException("Message from the TV too large.");
        byte[] data = new byte[h[3]];
        in.readFully(data);
        return data;
    }

    private void readLoop() {
        try {
            int[] h = new int[6];
            while (!closed) {
                byte[] d = read(h);
                Stream st = streams.get(h[2]);
                if (h[0] == OKAY) {
                    if (st != null) { st.remoteId = h[1]; st.okay.release(); }
                } else if (h[0] == WRTE) {
                    if (st != null) {
                        synchronized (st.output) { st.output.write(d, 0, d.length); }
                        send(OKAY, st.localId, h[1], new byte[0]);
                    }
                } else if (h[0] == CLSE) {
                    if (st != null) {
                        st.done = true;
                        streams.remove(st.localId);
                        st.okay.release();
                        st.finished.countDown();
                        send(CLSE, st.localId, h[1], new byte[0]);
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            close();
        }
    }

    // ---------------- services ----------------

    Stream open(String service) throws IOException {
        if (closed) throw new IOException("Not connected.");
        Stream st = new Stream(nextId.getAndIncrement());
        streams.put(st.localId, st);
        send(OPEN, st.localId, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
        st.awaitOkay();
        return st;
    }

    /** Runs one shell command and returns what it printed. Blocking. */
    String exec(String command, int timeoutMs) throws IOException {
        Stream st = open("shell:" + command);
        try {
            if (!st.finished.await(timeoutMs, TimeUnit.MILLISECONDS)) st.close();
        } catch (InterruptedException e) { throw new IOException(e); }
        synchronized (st.output) { return st.output.toString("UTF-8"); }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try { sock.close(); } catch (IOException ignored) { }
        for (Stream st : streams.values()) { st.done = true; st.okay.release(); st.finished.countDown(); }
        streams.clear();
    }

}
