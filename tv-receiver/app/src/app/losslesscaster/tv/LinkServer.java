package app.losslesscaster.tv;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Waits for the PC. The PC opens every connection, so the PC's firewall is never involved:
 * one "control" connection for commands and status, and spare "pipe" connections that the TV
 * uses to ask for file data.
 */
final class LinkServer implements Closeable {
    static final int VERSION = 8;
    static final int PORT = 8766;
    static final int DISCOVERY_PORT = 8767;
    static final String DISCOVERY = "LOSSLESS-CASTER?";
    private static final int MAX_COMMAND = 1 << 20; // folder listings can be long
    private static final int MAX_BAD_CODES = 10;
    private static final long LOCK_MS = 60_000;

    /** Called on background threads. */
    interface Listener {
        void onConnected(String app);
        void onDisconnected();
        void onCommand(Map<String, String> command);
    }

    static final class Pipe implements Closeable {
        final InputStream in;
        final long size; // -1 when unknown (being converted while it plays)
        private final Socket socket;

        Pipe(Socket socket, long size) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.size = size;
        }

        @Override public void close() {
            quietly(socket);
        }
    }

    private final String id;
    private final String name;
    private final String code;
    private final Listener listener;
    private final ServerSocket server;
    private DatagramSocket udp;
    private final LinkedBlockingDeque<Socket> idle = new LinkedBlockingDeque<>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();
    private volatile boolean closed;
    private Socket control;
    private String session = "";
    private int badCodes;
    private long lockedUntil;
    private volatile Runnable door;
    private volatile java.util.function.Supplier<Map<String, String>> journal;

    LinkServer(String id, String name, String code, Listener listener) throws IOException {
        this.id = id;
        this.name = name;
        this.code = code;
        this.listener = listener;
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(PORT));
        start("accept", this::acceptLoop);
        try {
            udp = new DatagramSocket(null);
            udp.setReuseAddress(true);
            udp.bind(new InetSocketAddress(DISCOVERY_PORT));
            start("discovery", this::discoveryLoop);
        } catch (IOException e) {
            udp = null; // the PC can still connect by address
        }
    }

    /** From now on nobody gets in: whoever knocks on purpose makes this run instead. */
    void answerDoor(Runnable knock) {
        door = knock;
    }

    /** What to tell a phone that only asks what was watched. */
    void setJournal(java.util.function.Supplier<Map<String, String>> source) {
        journal = source;
    }

    /** Why this code isn't accepted, or null. */
    private String refuse(String given) {
        synchronized (lock) {
            long now = System.nanoTime() / 1_000_000;
            if (badCodes >= MAX_BAD_CODES && now < lockedUntil) return "locked";
            if (code.equals(given)) {
                badCodes = 0;
                return null;
            }
            if (given != null && !given.isEmpty() && ++badCodes >= MAX_BAD_CODES) lockedUntil = now + LOCK_MS;
            return "code";
        }
    }

    private static void start(String name, Runnable r) {
        Thread t = new Thread(r, "caster-" + name);
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket s = server.accept();
                start("client", () -> handle(s));
            } catch (IOException e) {
                if (!closed) pause(200);
            }
        }
    }

    private void discoveryLoop() {
        byte[] buf = new byte[256];
        while (!closed) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                udp.receive(p);
                if (new String(p.getData(), 0, p.getLength(), "UTF-8").equals(DISCOVERY)) {
                    byte[] out = Wire.encode(Wire.map("app", "lossless-caster", "id", id, "name", name));
                    udp.send(new DatagramPacket(out, out.length, p.getSocketAddress()));
                }
            } catch (IOException e) {
                if (!closed) pause(200);
            }
        }
    }

    private void handle(Socket s) {
        boolean keep = false;
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            s.setSoTimeout(10_000);
            Map<String, String> hello = Wire.decode(Wire.readLine(s.getInputStream()));
            if ("pipe".equals(hello.get("type"))) {
                synchronized (lock) {
                    if (control != null && session.equals(hello.get("session"))) {
                        idle.add(s);
                        keep = true;
                    }
                }
            } else if ("journal".equals(hello.get("type"))) {
                // Disturbs nobody: whoever plays here keeps the TV.
                String error = journal == null ? "none" : refuse(hello.get("code"));
                s.getOutputStream().write(Wire.encode(error == null ? journal.get() : Wire.map("ok", "0", "error", error)));
            } else if ("control".equals(hello.get("type"))) {
                control(s, hello.get("code"), hello.get("app"), "1".equals(hello.get("auto")));
            }
        } catch (IOException e) {
            // The PC went away; nothing to do.
        } finally {
            if (!keep) quietly(s);
        }
    }

    private void control(Socket s, String given, String app, boolean auto) throws IOException {
        Runnable knock = door;
        if (knock != null) {
            // Phones also look in by themselves, and that mustn't open anything.
            if (auto) {
                s.getOutputStream().write(Wire.encode(
                        Wire.map("ok", "0", "error", "busy", "id", id, "name", name)));
            } else {
                knock.run();
            }
            return;
        }
        String error = refuse(given);
        // Nobody asked for this connection, so it mustn't push another device out.
        synchronized (lock) {
            if (error == null && auto && control != null) error = "busy";
        }
        if (error != null) {
            s.getOutputStream().write(Wire.encode(
                    Wire.map("ok", "0", "error", error, "id", id, "name", name)));
            return;
        }
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder token = new StringBuilder();
        for (byte b : raw) token.append(String.format("%02x", b));
        Socket old;
        synchronized (lock) {
            old = control;
            dropPipes();
            session = token.toString();
            control = s;
        }
        if (old != null) { // the newest PC wins; tell the other so it doesn't fight back
            try {
                old.getOutputStream().write(Wire.encode(Wire.map("event", "bye", "why", "replaced")));
            } catch (IOException e) {
                // it was already gone
            }
            quietly(old);
        }
        try {
            s.getOutputStream().write(Wire.encode(
                    Wire.map("ok", "1", "session", token.toString(), "id", id, "name", name,
                            "version", Integer.toString(VERSION))));
            listener.onConnected(app == null ? "pc" : app);
            s.setSoTimeout(20_000); // the PC pings every few seconds
            InputStream in = new BufferedInputStream(s.getInputStream());
            while (true) {
                Map<String, String> m = Wire.decode(Wire.readLine(in, MAX_COMMAND));
                if (!"ping".equals(m.get("cmd"))) listener.onCommand(m);
            }
        } finally {
            boolean current;
            synchronized (lock) {
                current = control == s;
                if (current) {
                    control = null;
                    session = "";
                    dropPipes();
                }
            }
            if (current) listener.onDisconnected();
        }
    }

    /** Sends a status line to the PC without blocking the caller. */
    void send(Map<String, String> message) {
        Socket s;
        synchronized (lock) {
            s = control;
        }
        if (s == null) return;
        try {
            sender.execute(() -> {
                try {
                    s.getOutputStream().write(Wire.encode(message));
                } catch (IOException e) {
                    quietly(s);
                }
            });
        } catch (RejectedExecutionException e) {
            // closing
        }
    }

    /** Asks the PC for an item's bytes starting at a position. */
    Pipe open(String key, long position) throws IOException {
        IOException last = null;
        for (int i = 0; i < 6; i++) {
            Socket s;
            try {
                s = idle.poll(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException();
            }
            if (s == null) break;
            try {
                s.getOutputStream().write(Wire.encode(
                        Wire.map("key", key, "pos", Long.toString(position))));
                Map<String, String> r = Wire.decode(Wire.readLine(s.getInputStream()));
                if ("1".equals(r.get("ok"))) {
                    long size = Long.parseLong(r.get("size"));
                    // A file goes quiet only if the network is gone; a conversion may be slow.
                    s.setSoTimeout(size >= 0 ? 20_000 : 60_000);
                    return new Pipe(s, size);
                }
                last = new IOException("The PC no longer offers this file");
                quietly(s);
                break;
            } catch (IOException | NumberFormatException e) {
                last = new IOException(e); // a stale spare connection: try the next one
                quietly(s);
            }
        }
        throw last != null ? last : new IOException("No connection to the PC");
    }

    private void dropPipes() {
        for (Socket s; (s = idle.poll()) != null; ) quietly(s);
    }

    /** Frees the port at once, then says goodbye so the PC doesn't try to reconnect. */
    @Override public void close() {
        closed = true;
        quietly(server);
        if (udp != null) udp.close();
        send(Wire.map("event", "bye"));
        sender.execute(() -> {
            synchronized (lock) {
                quietly(control);
                dropPipes();
            }
        });
        sender.shutdown();
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void quietly(Closeable c) {
        try {
            if (c != null) c.close();
        } catch (IOException e) {
            // already gone
        }
    }
}
