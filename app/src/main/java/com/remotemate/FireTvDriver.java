package com.remotemate;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Amazon Fire TV (sticks, Cube, and Fire TV Edition TVs) over ADB on port 5555.
 * The person turns on ADB debugging once, then presses Allow on the TV the first time this phone connects.
 * Buttons are Android key events typed into a shell kept open on the TV. Reference: androidtv (ADB) library.
 */
public final class FireTvDriver extends TvDriver {
    public static final int PORT = 5555;
    public static final String MDNS_TYPE = "_amzn-wplay._tcp";

    static final String HOW_TO_TURN_ON = "Turn on ADB debugging on the Fire TV: Settings › My Fire TV › Developer options › ADB debugging. "
            + "No Developer options? Go to Settings › My Fire TV › About and press OK on the device name 7 times, then go back.";

    /** Fire TV uses Android key codes, the same as Google TV, minus TV-input keys it doesn't have. */
    static final Map<Button, Integer> CODES = new EnumMap<>(GoogleTvDriver.CODES);
    static {
        for (Button b : new Button[]{Button.PROFILE, Button.INPUT, Button.USB, Button.HDMI1, Button.HDMI2, Button.HDMI3, Button.HDMI4, Button.APPS})
            CODES.remove(b);
    }

    private final File keyFile;
    private final String phoneName;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "firetv-io"); t.setDaemon(true); return t; });
    private final List<Integer> pendingKeys = new ArrayList<>();
    private volatile Adb adb;
    private volatile Adb.Stream shell;
    private volatile boolean wantConnected;
    private int generation;

    public FireTvDriver(File keyFile, String phoneName) { this.keyFile = keyFile; this.phoneName = phoneName; }

    @Override public String brand() { return "firetv"; }
    @Override public String brandName() { return "Fire TV"; }
    @Override public Pairing pairing() { return Pairing.ALLOW; }
    @Override public boolean supports(Button b) { return CODES.containsKey(b) || b == Button.SETTINGS; }

    private Adb open(String h, int allowWaitMs, Runnable waiting) throws Exception {
        KeyStore ks = Certs.loadOrCreate(keyFile); // the same phone key Google TV uses
        PrivateKey key = (PrivateKey) ks.getKey(Certs.ALIAS, Certs.PASS);
        RSAPublicKey pub = (RSAPublicKey) Certs.clientCert(ks).getPublicKey();
        return Adb.connect(h, PORT, key, pub, phoneName, allowWaitMs, waiting);
    }

    static String friendly(Exception e) {
        if (e instanceof Adb.NotAllowed) return e.getMessage();
        if (e instanceof ConnectException) return "The Fire TV isn't accepting connections. " + HOW_TO_TURN_ON;
        if (e instanceof NoRouteToHostException || e instanceof SocketTimeoutException) return "Can't reach the Fire TV. Is it on, and on the same Wi-Fi?";
        return String.valueOf(e.getMessage());
    }

    /** Connects; the TV asks "Allow USB debugging?" the first time. Waits up to a minute for Allow. Blocking. */
    @Override
    public void pairStart(String h, String name) throws Exception {
        try (Adb a = open(h, 60_000, null)) {
            a.exec("echo ok", 3000);
        } catch (Exception e) {
            throw new IOException(friendly(e));
        }
        host = h;
    }

    @Override
    public void connect() {
        wantConnected = true;
        if (host == null || state.equals("connected") || state.equals("connecting")) return;
        final int gen;
        synchronized (this) { gen = ++generation; }
        setState("connecting", host);
        io.execute(() -> run(gen));
    }

    private void run(int gen) {
        try {
            Adb a = open(host, 30_000, () -> setState("connecting", "On the TV, choose Allow."));
            synchronized (this) { if (gen != generation) { a.close(); return; } }
            adb = a;
            shell = a.open("shell:");
            setState("connected", host);
        } catch (Exception e) {
            synchronized (this) { if (gen != generation) return; }
            drop();
            if (e instanceof Adb.NotAllowed) { setState("needs_pairing", "The Fire TV hasn't allowed this phone. Set it up again and choose Allow."); return; }
            setState("offline", friendly(e));
            if (wantConnected && !(e instanceof ConnectException)) {
                Thread t = new Thread(() -> {
                    try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
                    synchronized (this) { if (gen != generation || !wantConnected) return; }
                    if (state.equals("offline")) connect();
                });
                t.setDaemon(true);
                t.start();
            }
        }
    }

    private void drop() {
        Adb a = adb;
        adb = null;
        shell = null;
        if (a != null) a.close();
    }

    @Override
    public void disconnect() {
        wantConnected = false;
        synchronized (this) { generation++; }
        io.execute(this::drop);
        setState("offline", "");
    }

    /** Sends one shell line on the open shell (connects first if needed). Runs on the io thread, in order. */
    private void shellLine(String line) {
        Adb.Stream s = shell;
        if (s == null || adb == null || !adb.isOpen()) {
            if (!state.equals("connecting")) { setState("offline", ""); connect(); }
            return;
        }
        try {
            s.write(line + "\n");
        } catch (IOException e) {
            drop();
            setState("offline", "Lost connection to the Fire TV.");
            connect();
        }
    }

    @Override
    public void press(Button b, int direction) {
        if (direction == Button.END_LONG) return; // a long press is sent in one go when it starts
        if (b == Button.SETTINGS) { io.execute(() -> shellLine("am start -a android.settings.SETTINGS >/dev/null 2>&1")); return; }
        Integer code = CODES.get(b);
        if (code == null) return;
        if (direction == Button.START_LONG) { io.execute(() -> shellLine("input keyevent --longpress " + code)); return; }
        // Each "input" command takes a moment on the TV, so keys pressed quickly are sent together.
        synchronized (pendingKeys) {
            pendingKeys.add(code);
            if (pendingKeys.size() > 1) return; // a send is already queued
        }
        io.execute(() -> {
            StringBuilder cmd = new StringBuilder("input keyevent");
            synchronized (pendingKeys) {
                for (int k : pendingKeys) cmd.append(' ').append(k);
                pendingKeys.clear();
            }
            shellLine(cmd.toString());
        });
    }

    /** Quotes text for the TV's shell. "input text" needs spaces as %s. */
    static String quote(String s) {
        return "'" + s.replace("'", "'\\''").replace(" ", "%s") + "'";
    }

    @Override
    public void text(String text) {
        if (text == null || text.isEmpty()) return;
        io.execute(() -> shellLine("input text " + quote(text)));
    }

    /** appRef = Android package name, e.g. com.netflix.ninja. */
    @Override
    public void launch(String appRef) {
        if (appRef == null || !appRef.matches("[A-Za-z0-9_.]+")) return;
        io.execute(() -> shellLine("monkey -p " + appRef + " -c android.intent.category.LEANBACK_LAUNCHER 1 >/dev/null 2>&1 || monkey -p "
                + appRef + " -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1"));
    }

    /** Voice on Fire TV: the phone hears the words, opens search on the TV, then types them. */
    @Override
    public void search(String text) {
        if (text == null || text.trim().isEmpty()) return;
        io.execute(() -> shellLine("input keyevent 84; sleep 1.5; input text " + quote(text.trim())));
    }

    static final String[][] KNOWN = {
            {"Netflix", "com.netflix.ninja"}, {"YouTube", "com.amazon.firetv.youtube"}, {"Prime Video", "com.amazon.avod"},
            {"Disney+", "com.disney.disneyplus"}, {"Stan", "au.com.stan.and"}, {"Binge", "au.com.streamotion.ares.tv"},
            {"Kayo", "au.com.kayosports.tv"}, {"ABC iview", "air.au.com.abc.iview"}, {"SBS On Demand", "com.sbs.ondemand.tv"},
            {"9Now", "au.com.ninenow.ctv"}, {"7plus", "au.com.seven.tv"}, {"10 Play", "au.com.tenplay.tv"}, {"Plex", "com.plexapp.android"},
            {"Spotify", "com.spotify.tv.android"}, {"Apple TV", "com.apple.atve.amazon.appletv"}, {"Kodi", "org.xbmc.kodi"},
            {"SmartTube", "com.teamsmart.videomanager.tv"}, {"VLC", "org.videolan.vlc"}, {"Twitch", "tv.twitch.android.viewer"},
    };

    /** Installed apps: known names first, then other apps by package name. */
    @Override
    public List<App> apps() {
        List<App> out = new ArrayList<>();
        Set<String> installed = new HashSet<>(), thirdParty = new HashSet<>();
        try (Adb a = open(host, 3000, null)) {
            for (String l : a.exec("pm list packages", 6000).split("\n")) if (l.startsWith("package:")) installed.add(l.substring(8).trim());
            for (String l : a.exec("pm list packages -3", 6000).split("\n")) if (l.startsWith("package:")) thirdParty.add(l.substring(8).trim());
        } catch (Exception ignored) { }
        for (String[] k : KNOWN) if (installed.isEmpty() || installed.contains(k[1])) out.add(new App(k[0], k[1]));
        Set<String> listed = new HashSet<>();
        for (App x : out) listed.add(x.ref);
        List<String> rest = new ArrayList<>(thirdParty);
        java.util.Collections.sort(rest);
        for (String p : rest) if (!listed.contains(p)) out.add(new App(p, p));
        return out;
    }
}
