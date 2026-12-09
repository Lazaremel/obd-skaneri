package ge.obd.scanner;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * OBD სკანერი: WebView-ში გაშვებული ინტერფეისი (assets/index.html) და
 * მშობლიური კავშირი ELM327-ის ტიპის ადაპტერებთან:
 * ჩვეულებრივი Bluetooth (SPP), Bluetooth LE და Wi-Fi (TCP).
 * JavaScript-თან ურთიერთობა: window.AndroidOBD (გამოძახება) და window.__nat (პასუხები).
 */
public class MainActivity extends Activity {

    static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    /** ცნობილი BLE OBD სერვისები: {სერვისი, notify, write} */
    static final String[][] BLE_UUIDS = {
            {"0000fff0-0000-1000-8000-00805f9b34fb", "0000fff1-0000-1000-8000-00805f9b34fb", "0000fff2-0000-1000-8000-00805f9b34fb"},
            {"0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe1-0000-1000-8000-00805f9b34fb", "0000ffe1-0000-1000-8000-00805f9b34fb"},
            {"000018f0-0000-1000-8000-00805f9b34fb", "00002af0-0000-1000-8000-00805f9b34fb", "00002af1-0000-1000-8000-00805f9b34fb"},
            {"e7810a71-73ae-499d-8c15-faa9aef0c3f2", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f"},
    };

    WebView web;
    BluetoothAdapter bt;
    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService io = Executors.newSingleThreadExecutor();
    final ExecutorService net = Executors.newCachedThreadPool();
    volatile Link link;
    BluetoothLeScanner scanner;
    ScanCallback scanCb;
    final Runnable scanTimeout = () -> {
        stopScan();
        js("__nat.onBleScanEnd()");
    };

    interface Link {
        void write(byte[] b) throws Exception;
        void close();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        bt = bm != null ? bm.getAdapter() : null;

        web = new WebView(this);
        web.setBackgroundColor(0xFF0E1114);
        setContentView(web);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setTextZoom(100);
        web.addJavascriptInterface(new Bridge(), "AndroidOBD");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");

        if (!hasBtPerms()) requestBtPerms();
    }

    @Override
    protected void onDestroy() {
        stopScan();
        closeLink();
        io.shutdownNow();
        net.shutdownNow();
        if (web != null) web.destroy();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        js("window.loadPaired&&window.loadPaired()");
    }

    // ------------------------------------------------------------------ helpers

    void js(final String code) {
        ui.post(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    static String q(String s) {
        return JSONObject.quote(s == null ? "" : s);
    }

    void emitData(String d) {
        js("__nat.onData(" + q(d) + ")");
    }

    void fail(String m) {
        js("__nat.onError(" + q(m) + ")");
    }

    static String msg(Exception e) {
        if (e == null) return "";
        String m = e.getMessage();
        return m != null ? m : e.getClass().getSimpleName();
    }

    static void closeQuiet(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }

    String[] btPerms() {
        if (Build.VERSION.SDK_INT >= 31)
            return new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN};
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    boolean granted(String p) {
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    boolean hasBtPerms() {
        for (String p : btPerms()) if (!granted(p)) return false;
        return true;
    }

    void requestBtPerms() {
        if (Build.VERSION.SDK_INT >= 23) ui.post(() -> requestPermissions(btPerms(), 1));
    }

    /** აბრუნებს შეცდომის ტექსტს ან null-ს, თუ Bluetooth მზადაა. */
    String checkBt(boolean scan) {
        if (bt == null) return "ამ ტელეფონს Bluetooth არ აქვს.";
        if (Build.VERSION.SDK_INT >= 31) {
            if (!granted(Manifest.permission.BLUETOOTH_CONNECT) || (scan && !granted(Manifest.permission.BLUETOOTH_SCAN))) {
                requestBtPerms();
                return "მიეცი აპს „ახლომდებარე მოწყობილობების“ ნებართვა და სცადე თავიდან.";
            }
        } else if (scan) {
            if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                requestBtPerms();
                return "BLE ძებნისთვის Android-ის ამ ვერსიას მდებარეობის ნებართვა სჭირდება. მიეცი ნებართვა და სცადე თავიდან.";
            }
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm != null && !lm.isProviderEnabled(LocationManager.GPS_PROVIDER) && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                return "BLE ძებნისთვის ჩართე მდებარეობა (Location) და სცადე თავიდან.";
        }
        if (!bt.isEnabled()) {
            ui.post(() -> {
                try {
                    startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
                } catch (Exception ignored) {
                }
            });
            return "ჩართე Bluetooth და სცადე თავიდან.";
        }
        return null;
    }

    void closeLink() {
        Link l = link;
        link = null;
        if (l != null) l.close();
    }

    void stopScan() {
        ui.removeCallbacks(scanTimeout);
        try {
            if (scanner != null && scanCb != null) scanner.stopScan(scanCb);
        } catch (Exception ignored) {
        }
        scanCb = null;
    }

    static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        in.close();
        return new String(o.toByteArray(), StandardCharsets.UTF_8);
    }

    static String jsonErr(String m) {
        try {
            return new JSONObject().put("error", m).toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    // ------------------------------------------------------------------ links

    /** ჩვეულებრივი Bluetooth (RFCOMM) და Wi-Fi (TCP): ორივე უბრალო ბაიტების ნაკადია. */
    class StreamLink implements Link {
        final Closeable sock;
        final InputStream in;
        final OutputStream out;
        volatile boolean closed;

        StreamLink(Closeable sock, InputStream in, OutputStream out) {
            this.sock = sock;
            this.in = in;
            this.out = out;
            Thread t = new Thread(this::readLoop, "obd-read");
            t.setDaemon(true);
            t.start();
        }

        void readLoop() {
            byte[] buf = new byte[1024];
            try {
                int n;
                while (!closed && (n = in.read(buf)) > 0)
                    emitData(new String(buf, 0, n, StandardCharsets.ISO_8859_1));
            } catch (IOException ignored) {
            }
            if (!closed) {
                closed = true;
                closeQuiet(sock);
                if (link == this) {
                    link = null;
                    js("__nat.onClose()");
                }
            }
        }

        @Override
        public void write(byte[] b) throws IOException {
            out.write(b);
            out.flush();
        }

        @Override
        public void close() {
            closed = true;
            closeQuiet(sock);
        }
    }

    /** Bluetooth LE: notify მახასიათებლიდან ვკითხულობთ, write-ში ვწერთ 20-ბაიტიან ნაწილებად. */
    class BleLink extends BluetoothGattCallback implements Link {
        volatile BluetoothGatt gatt;
        BluetoothGattCharacteristic nc, wc;
        volatile boolean ready, closed;
        final Semaphore wsem = new Semaphore(0);

        BleLink(BluetoothDevice d) {
            if (Build.VERSION.SDK_INT >= 23)
                gatt = d.connectGatt(MainActivity.this, false, this, BluetoothDevice.TRANSPORT_LE);
            else gatt = d.connectGatt(MainActivity.this, false, this);
        }

        void failBle(String m) {
            closed = true;
            if (link == this) link = null;
            try {
                if (gatt != null) {
                    gatt.disconnect();
                    gatt.close();
                }
            } catch (Exception ignored) {
            }
            fail(m);
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            gatt = g;
            if (closed) return;
            if (state == BluetoothProfile.STATE_CONNECTED) {
                try {
                    if (!g.discoverServices()) failBle("BLE სერვისების ძებნა ვერ დაიწყო.");
                } catch (SecurityException e) {
                    failBle("Bluetooth-ის ნებართვა არ არის მიცემული.");
                }
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                boolean wasReady = ready;
                closed = true;
                try {
                    g.close();
                } catch (Exception ignored) {
                }
                if (link == this) link = null;
                if (wasReady) js("__nat.onClose()");
                else fail("BLE კავშირი ვერ დამყარდა (კოდი " + status + "). ადაპტერი ჩართულია და სხვა ტელეფონს ხომ არ უერთდება?");
            }
        }

        boolean skipService(BluetoothGattService s) {
            String u = s.getUuid().toString();
            return u.startsWith("00001800") || u.startsWith("00001801") || u.startsWith("0000180a");
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (closed) return;
            for (String[] u : BLE_UUIDS) {
                BluetoothGattService s = g.getService(UUID.fromString(u[0]));
                if (s == null) continue;
                BluetoothGattCharacteristic n = s.getCharacteristic(UUID.fromString(u[1]));
                BluetoothGattCharacteristic w = s.getCharacteristic(UUID.fromString(u[2]));
                if (n != null && w != null) {
                    nc = n;
                    wc = w;
                    break;
                }
            }
            if (nc == null) {
                for (BluetoothGattService s : g.getServices()) {
                    if (skipService(s)) continue;
                    BluetoothGattCharacteristic n = null, w = null;
                    for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                        int p = c.getProperties();
                        if (n == null && (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) n = c;
                        if (w == null && (p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) w = c;
                    }
                    if (n != null && w != null) {
                        nc = n;
                        wc = w;
                        break;
                    }
                }
            }
            if (nc == null) {
                failBle("ამ მოწყობილობაზე OBD სერვისი ვერ მოიძებნა. შესაძლოა ის ჩვეულებრივი Bluetooth ადაპტერია: სცადე „Bluetooth“ ჩანართიდან.");
                return;
            }
            try {
                g.setCharacteristicNotification(nc, true);
                BluetoothGattDescriptor d = nc.getDescriptor(CCCD);
                if (d == null) {
                    onReady(g);
                    return;
                }
                byte[] v = (nc.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                        ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                boolean ok;
                if (Build.VERSION.SDK_INT >= 33) {
                    ok = g.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS;
                } else {
                    d.setValue(v);
                    ok = g.writeDescriptor(d);
                }
                if (!ok) onReady(g);
            } catch (SecurityException e) {
                failBle("Bluetooth-ის ნებართვა არ არის მიცემული.");
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            onReady(g);
        }

        void onReady(BluetoothGatt g) {
            if (ready || closed) return;
            ready = true;
            try {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
            } catch (Exception ignored) {
            }
            js("__nat.onOpen()");
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v != null) emitData(new String(v, StandardCharsets.ISO_8859_1));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (value != null) emitData(new String(value, StandardCharsets.ISO_8859_1));
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            wsem.release();
        }

        @SuppressWarnings("deprecation")
        boolean writeChunk(byte[] ch, boolean noResp) {
            BluetoothGatt g = gatt;
            if (g == null) return false;
            int type = noResp ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
            if (Build.VERSION.SDK_INT >= 33) return g.writeCharacteristic(wc, ch, type) == BluetoothStatusCodes.SUCCESS;
            wc.setWriteType(type);
            wc.setValue(ch);
            return g.writeCharacteristic(wc);
        }

        @Override
        public void write(byte[] b) throws Exception {
            if (!ready || closed) throw new IOException("BLE not ready");
            boolean noResp = (wc.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
            for (int i = 0; i < b.length; i += 20) {
                byte[] ch = Arrays.copyOfRange(b, i, Math.min(b.length, i + 20));
                wsem.drainPermits();
                boolean ok = false;
                for (int t = 0; t < 4 && !ok; t++) {
                    ok = writeChunk(ch, noResp);
                    if (!ok) Thread.sleep(40);
                }
                if (!ok) throw new IOException("BLE write failed");
                wsem.tryAcquire(600, TimeUnit.MILLISECONDS);
            }
        }

        @Override
        public void close() {
            closed = true;
            try {
                if (gatt != null) {
                    gatt.disconnect();
                    gatt.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ JS bridge

    class Bridge {

        @JavascriptInterface
        public String version() {
            return "1.0";
        }

        @JavascriptInterface
        public String paired() {
            try {
                if (bt == null) return jsonErr("ამ ტელეფონს Bluetooth არ აქვს.");
                if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
                    requestBtPerms();
                    return jsonErr("მიეცი აპს „ახლომდებარე მოწყობილობების“ ნებართვა, შემდეგ დააჭირე სიის განახლებას.");
                }
                if (!bt.isEnabled()) {
                    ui.post(() -> {
                        try {
                            startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
                        } catch (Exception ignored) {
                        }
                    });
                    return jsonErr("ჩართე Bluetooth, შემდეგ დააჭირე სიის განახლებას.");
                }
                JSONArray a = new JSONArray();
                for (BluetoothDevice d : bt.getBondedDevices()) {
                    if (d.getType() == BluetoothDevice.DEVICE_TYPE_LE) continue;
                    JSONObject o = new JSONObject();
                    String n = d.getName();
                    o.put("name", n == null ? "" : n);
                    o.put("address", d.getAddress());
                    a.put(o);
                }
                return a.toString();
            } catch (SecurityException e) {
                requestBtPerms();
                return jsonErr("Bluetooth-ის ნებართვა არ არის მიცემული.");
            } catch (Exception e) {
                return jsonErr(msg(e));
            }
        }

        @JavascriptInterface
        public void openBtSettings() {
            ui.post(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void connectClassic(final String addr) {
            io.execute(() -> {
                closeLink();
                String err = checkBt(false);
                if (err != null) {
                    fail(err);
                    return;
                }
                try {
                    BluetoothDevice d = bt.getRemoteDevice(addr);
                    try {
                        bt.cancelDiscovery();
                    } catch (Exception ignored) {
                    }
                    BluetoothSocket sock = null;
                    Exception last = null;
                    for (int attempt = 0; attempt < 3 && sock == null; attempt++) {
                        BluetoothSocket t = null;
                        try {
                            if (attempt == 0) t = d.createRfcommSocketToServiceRecord(SPP);
                            else if (attempt == 1) t = d.createInsecureRfcommSocketToServiceRecord(SPP);
                            else t = (BluetoothSocket) d.getClass().getMethod("createRfcommSocket", int.class).invoke(d, 1);
                            t.connect();
                            sock = t;
                        } catch (Exception e) {
                            last = e;
                            closeQuiet(t);
                        }
                    }
                    if (sock == null) {
                        fail("Bluetooth კავშირი ვერ დამყარდა. ადაპტერი ჩართულია და სხვა აპს (მაგ. Torque) ხომ არ უერთდება? " + msg(last));
                        return;
                    }
                    link = new StreamLink(sock, sock.getInputStream(), sock.getOutputStream());
                    js("__nat.onOpen()");
                } catch (SecurityException e) {
                    requestBtPerms();
                    fail("Bluetooth-ის ნებართვა არ არის მიცემული.");
                } catch (Exception e) {
                    fail("Bluetooth კავშირი ვერ დამყარდა: " + msg(e));
                }
            });
        }

        @JavascriptInterface
        public String scanBle() {
            String err = checkBt(true);
            if (err != null) return err;
            final BluetoothLeScanner sc = bt.getBluetoothLeScanner();
            if (sc == null) return "Bluetooth გამორთულია.";
            ui.post(() -> {
                stopScan();
                scanner = sc;
                scanCb = new ScanCallback() {
                    @Override
                    public void onScanResult(int type, ScanResult r) {
                        BluetoothDevice d = r.getDevice();
                        String name = null;
                        try {
                            name = d.getName();
                        } catch (SecurityException ignored) {
                        }
                        if (name == null && r.getScanRecord() != null) name = r.getScanRecord().getDeviceName();
                        if (name == null || name.isEmpty()) return;
                        try {
                            JSONObject o = new JSONObject();
                            o.put("name", name);
                            o.put("address", d.getAddress());
                            js("__nat.onBleFound(" + o + ")");
                        } catch (JSONException ignored) {
                        }
                    }

                    @Override
                    public void onScanFailed(int code) {
                        stopScan();
                        js("__nat.onBleScanEnd()");
                    }
                };
                try {
                    ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                    sc.startScan(null, st, scanCb);
                    ui.postDelayed(scanTimeout, 8000);
                } catch (SecurityException e) {
                    requestBtPerms();
                    js("__nat.onBleScanEnd()");
                } catch (Exception e) {
                    js("__nat.onBleScanEnd()");
                }
            });
            return "";
        }

        @JavascriptInterface
        public void connectBle(final String addr) {
            ui.post(MainActivity.this::stopScan);
            io.execute(() -> {
                closeLink();
                String err = checkBt(false);
                if (err != null) {
                    fail(err);
                    return;
                }
                try {
                    link = new BleLink(bt.getRemoteDevice(addr));
                } catch (SecurityException e) {
                    requestBtPerms();
                    fail("Bluetooth-ის ნებართვა არ არის მიცემული.");
                } catch (Exception e) {
                    fail("BLE კავშირი ვერ დამყარდა: " + msg(e));
                }
            });
        }

        @JavascriptInterface
        public void connectWifi(final String host, final int port) {
            io.execute(() -> {
                closeLink();
                Socket s = null;
                try {
                    // ადაპტერის Wi-Fi-ს ინტერნეტი არ აქვს, ამიტომ სოკეტს პირდაპირ Wi-Fi ქსელზე ვაბამთ,
                    // თორემ Android შეიძლება მობილური ინტერნეტით ცადოს.
                    ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                    if (cm != null && Build.VERSION.SDK_INT >= 23) {
                        for (Network n : cm.getAllNetworks()) {
                            NetworkCapabilities c = cm.getNetworkCapabilities(n);
                            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                                s = n.getSocketFactory().createSocket();
                                break;
                            }
                        }
                    }
                    if (s == null) s = new Socket();
                    s.connect(new InetSocketAddress(host, port), 6000);
                    s.setTcpNoDelay(true);
                    link = new StreamLink(s, s.getInputStream(), s.getOutputStream());
                    js("__nat.onOpen()");
                } catch (Exception e) {
                    closeQuiet(s);
                    fail("Wi-Fi ადაპტერთან დაკავშირება ვერ მოხერხდა (" + host + ":" + port + "). შეამოწმე, რომ ტელეფონი ადაპტერის Wi-Fi ქსელს უერთდება. " + msg(e));
                }
            });
        }

        @JavascriptInterface
        public void write(final String s) {
            final Link l = link;
            if (l == null) {
                js("__nat.onClose()");
                return;
            }
            io.execute(() -> {
                try {
                    l.write(s.getBytes(StandardCharsets.ISO_8859_1));
                } catch (Exception e) {
                    if (link == l) {
                        link = null;
                        l.close();
                        js("__nat.onClose()");
                    }
                }
            });
        }

        @JavascriptInterface
        public void disconnect() {
            closeLink();
        }

        @JavascriptInterface
        public void httpGet(final String url, final String id) {
            net.execute(() -> {
                int st = 0;
                String body = "";
                HttpURLConnection c = null;
                try {
                    if (!url.startsWith("https://vpic.nhtsa.dot.gov/")) throw new IOException("blocked");
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(8000);
                    st = c.getResponseCode();
                    body = readAll(st < 400 ? c.getInputStream() : c.getErrorStream());
                } catch (Exception e) {
                    st = 0;
                } finally {
                    if (c != null) c.disconnect();
                }
                js("__nat.onHttp(" + q(id) + "," + st + "," + q(body) + ")");
            });
        }

        @JavascriptInterface
        public void saveFile(String name, String text) throws IOException {
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
                v.put(MediaStore.MediaColumns.MIME_TYPE, safe.endsWith(".csv") ? "text/csv" : "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (u == null) throw new IOException("insert failed");
                OutputStream o = getContentResolver().openOutputStream(u);
                if (o == null) throw new IOException("open failed");
                try {
                    o.write(data);
                } finally {
                    o.close();
                }
            } else {
                if (!granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                    ui.post(() -> requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 2));
                    throw new IOException("storage permission");
                }
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("mkdir failed");
                FileOutputStream o = new FileOutputStream(new File(dir, safe));
                try {
                    o.write(data);
                } finally {
                    o.close();
                }
            }
        }

        @JavascriptInterface
        public void share(final String text) {
            ui.post(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                try {
                    startActivity(Intent.createChooser(i, "გაზიარება"));
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void copy(final String text) {
            ui.post(() -> {
                ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cb != null) cb.setPrimaryClip(ClipData.newPlainText("OBD", text));
            });
        }

        @JavascriptInterface
        public void keepAwake(final boolean on) {
            ui.post(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }
}
