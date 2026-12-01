package com.usbserial.bridge;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetSocketAddress;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
/**
 * Foreground service that bridges USB serial devices to a loopback TCP socket.
 * <p>
 * Uses the usb-serial-for-android library (mik3y) to detect and communicate
 * with USB serial adapters (CDC/ACM, FTDI, CP210x, CH340/CH341, PL2303, etc.)
 * and exposes them over a TCP ServerSocket so that processes running under
 * Termux/Proot can access the serial port via the loopback TCP socket.
 * <p>
 * Connection from Termux:
 *   socat - TCP:127.0.0.1:5000
 */
public class UsbSerialBridgeService extends Service {
    private static final String TAG = "UsbSerialBridge";
    private static final String ACTION_USB_PERMISSION = "com.usbserial.bridge.USB_PERMISSION";
    public static final String ACTION_START = "com.usbserial.bridge.START";
    public static final String ACTION_STOP = "com.usbserial.bridge.STOP";
    public static final String ACTION_STATUS = "com.usbserial.bridge.STATUS";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_BAUD = "baud_rate";
    public static final String LOCAL_SOCKET_NAME = "usb_serial_bridge";
    // Default serial config
    private static final int DEFAULT_BAUD_RATE = 115200;
    private static final int DEFAULT_DATA_BITS = 8;
    private static final int DEFAULT_STOP_BITS = UsbSerialPort.STOPBITS_1;
    private static final int DEFAULT_PARITY = UsbSerialPort.PARITY_NONE;
    private static final int READ_TIMEOUT_MS = 1000;
    private UsbManager usbManager;
    // Thread-safe: use AtomicReference so client handlers can atomically
    // read the current port and stopBridge() can swap to null before closing.
    private final AtomicReference<UsbSerialPort> serialPortRef = new AtomicReference<>(null);
    private UsbSerialDriver serialDriver;
    private UsbDeviceConnection usbConnection;
    private UsbDevice usbDevice;
    private int baudRate = DEFAULT_BAUD_RATE;
    private volatile ServerSocket localSocket;
    public static final int TCP_PORT = 5000;
    private ExecutorService ioPool = Executors.newCachedThreadPool();
    private final AtomicReference<Socket> activeClient = new AtomicReference<>(null);
    private boolean receiversRegistered;
    private final AtomicBoolean running = new AtomicBoolean(false);
    // ── Broadcast Receivers ────────────────────────────────────────────
    private final BroadcastReceiver usbPermissionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!ACTION_USB_PERMISSION.equals(intent.getAction())) return;
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            Log.i(TAG, "USB permission " + (granted ? "granted" : "denied")
                    + " for " + (device != null ? device.getDeviceName() : "null"));
            if (device == null || usbDevice == null || device.getDeviceId() != usbDevice.getDeviceId()) return;
            if (granted && usbManager.hasPermission(device)) {
                openSerialDevice(device);
            } else {
                broadcastStatus("permission_denied", "USB permission denied");
                stopSelf();
            }
        }
    };
    /** Handles hotplug while the service is already running. */
    private final BroadcastReceiver usbHotplugReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (device == null) return;
                Log.i(TAG, "USB device attached: " + formatVidPid(device));
                // Only handle if no device is currently open
                if (serialPortRef.get() != null) {
                    Log.d(TAG, "Already connected, ignoring attach event");
                    return;
                }
                UsbSerialDriver driver = UsbSerialProber.getDefaultProber().probeDevice(device);
                if (driver != null) {
                    serialDriver = driver;
                    usbDevice = device;
                    if (usbManager.hasPermission(device)) openSerialDevice(device);
                    else requestPermission(device);
                } else {
                    Log.w(TAG, "No USB serial driver for attached device");
                    broadcastStatus("unsupported_device", "No driver for " + formatVidPid(device));
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (device == null) return;
                // Only act if this is the device we're currently bridged to
                if (usbDevice != null && usbDevice.getDeviceId() == device.getDeviceId()) {
                    Log.w(TAG, "USB device detached: " + formatVidPid(device));
                    broadcastStatus("disconnected", "Device unplugged");
                    closeLocalSockets();
                    closeSerialPort();
                    updateNotification("Disconnected - device removed");
                }
            }
        }
    };
    // ── Service Lifecycle ─────────────────────────────────────────────
    @Override
    public void onCreate() {
        super.onCreate();
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        Log.i(TAG, "Bridge service created: " + BuildConfig.VERSION_NAME + " build " + BuildConfig.VERSION_CODE);
    }
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            intent = new Intent(ACTION_START);
        }
        String action = intent.getAction();
        baudRate = getSharedPreferences("bridge", 0).getInt("baud", DEFAULT_BAUD_RATE);
        Log.i(TAG, "onStartCommand: " + action);
        if (intent.hasExtra(EXTRA_BAUD)) {
            baudRate = intent.getIntExtra(EXTRA_BAUD, DEFAULT_BAUD_RATE);
        }
        if (ACTION_STOP.equals(action)) {
            getSharedPreferences("bridge", 0).edit().putBoolean("enabled", false).apply();
            stopBridge();
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            getSharedPreferences("bridge", 0).edit().putBoolean("enabled", true).putInt("baud", baudRate).apply();
            if (!receiversRegistered) startForegroundService();
            startBridge();
        } catch (RuntimeException e) {
            Log.e(TAG, "Bridge startup failed", e);
            broadcastStatus("error", "Startup: " + e.toString());
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }
    @Override
    public void onDestroy() {
        stopBridge();
        super.onDestroy();
    }
    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
    // ── Bridge Start / Stop ───────────────────────────────────────────
    private void startForegroundService() {
        String channelId = "usb_serial_bridge";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.NotificationChannel channel = new android.app.NotificationChannel(
                    channelId, "USB Serial Bridge",
                    android.app.NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Notification for USB Serial Bridge foreground service");
            ((android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                    .createNotificationChannel(channel);
        }
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, channelId)
                .setContentTitle("USB Serial Bridge")
                .setContentText("Starting...")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true);
        startForeground(1, builder.build());
    }
    private void startBridge() {
        if (running.get()) {
            Log.w(TAG, "Bridge already running");
            return;
        }
        // Register receivers for permission and hotplug events
        if (receiversRegistered) return;
        if (ioPool.isShutdown()) ioPool = Executors.newCachedThreadPool();
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbPermissionReceiver, new IntentFilter(ACTION_USB_PERMISSION), Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbPermissionReceiver, new IntentFilter(ACTION_USB_PERMISSION));
        }
        IntentFilter hotplugFilter = new IntentFilter();
        hotplugFilter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        hotplugFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbHotplugReceiver, hotplugFilter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(usbHotplugReceiver, hotplugFilter);
        }
        receiversRegistered = true;
        // Probe for existing USB serial devices
        List<UsbSerialDriver> availableDrivers =
                UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
        Log.i(TAG, "Found " + availableDrivers.size() + " USB serial driver(s)");
        if (availableDrivers.isEmpty()) {
            broadcastStatus("no_device", "No USB serial device found. Plug one in.");
            updateNotification("Waiting for USB device...");
            // Log any USB devices present that didn't match a driver
            for (UsbDevice device : usbManager.getDeviceList().values()) {
                Log.d(TAG, "Non-serial USB present: " + formatVidPid(device));
            }
            running.set(true);
            return;
        }
        // Use the first available driver
        serialDriver = availableDrivers.get(0);
        usbDevice = serialDriver.getDevice();
        Log.i(TAG, "Selected driver: " + serialDriver.getClass().getSimpleName()
                + " for " + formatVidPid(usbDevice));
        if (usbManager.hasPermission(usbDevice)) {
            openSerialDevice(usbDevice);
        } else {
            requestPermission(usbDevice);
        }
    }
    private void stopBridge() {
        Log.i(TAG, "Stopping bridge...");
        running.set(false);
        try { unregisterReceiver(usbPermissionReceiver); } catch (Exception ignored) {}
        try { unregisterReceiver(usbHotplugReceiver); } catch (Exception ignored) {}
        receiversRegistered = false;
        closeLocalSockets();
        closeSerialPort();
        ioPool.shutdownNow();
        updateNotification("Stopped");
        broadcastStatus("stopped", "Bridge stopped");
        stopForeground(true);
    }
    // ── USB Permission & Device Opening ───────────────────────────────
    private void requestPermission(UsbDevice device) {
        Log.i(TAG, "Requesting USB permission for " + device.getDeviceName());
        PendingIntent pi = PendingIntent.getBroadcast(
                this, 0, new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName()),
                Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        usbManager.requestPermission(device, pi);
        broadcastStatus("requesting_permission", "Requesting USB access...");
    }
    private void openSerialDevice(UsbDevice device) {
        Log.i(TAG, "Opening USB serial device...");
        usbConnection = usbManager.openDevice(device);
        if (usbConnection == null) {
            Log.e(TAG, "Failed to open USB device");
            broadcastStatus("open_failed", "Failed to open USB device");
            return;
        }
        try {
            UsbSerialPort port = serialDriver.getPorts().get(0);
            port.open(usbConnection);
            port.setParameters(baudRate, DEFAULT_DATA_BITS, DEFAULT_STOP_BITS, DEFAULT_PARITY);
            serialPortRef.set(port);
            usbDevice = device;
            String deviceInfo = String.format("%s @ %d baud | %s",
                    serialDriver.getClass().getSimpleName().replace("SerialDriver", ""),
                    baudRate, formatVidPid(device));
            Log.i(TAG, "Serial port opened: " + deviceInfo);
            updateNotification(deviceInfo);
            broadcastStatus("connected", deviceInfo);
            running.set(true);
            startLocalSocketServer();
        } catch (Exception e) {
            Log.e(TAG, "Failed to open serial port", e);
            broadcastStatus("error", "Failed to open serial port: " + e.getMessage());
            closeSerialPort();
        }
    }
    private void closeSerialPort() {
        UsbSerialPort port = serialPortRef.getAndSet(null);
        try {
            if (port != null) port.close();
        } catch (Exception e) {
            Log.w(TAG, "Error closing serial port", e);
        }
        try {
            if (usbConnection != null) {
                usbConnection.close();
                usbConnection = null;
            }
        } catch (Exception e) {
            Log.w(TAG, "Error closing USB connection", e);
        }
        usbDevice = null;
        serialDriver = null;
    }
    // ── Local Socket Server ───────────────────────────────────────────
    private void startLocalSocketServer() {
        closeLocalSockets();
        ServerSocket server = null;
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("127.0.0.1", TCP_PORT));
            localSocket = server;
            final ServerSocket listener = server;
            Log.i(TAG, "TCP listening on 127.0.0.1:" + TCP_PORT);
            broadcastStatus("listening", "Bridge ready on 127.0.0.1:" + TCP_PORT);
            ioPool.submit(() -> acceptLoop(listener));
        } catch (IOException e) {
            if (server != null) try { server.close(); } catch (IOException ignored) {}
            localSocket = null;
            Log.e(TAG, "Failed to create TCP server", e);
            broadcastStatus("error", "Failed to create bridge socket: " + e.getMessage());
        }
    }
    private void closeLocalSockets() {
        ServerSocket server = localSocket;
        localSocket = null;
        if (server != null) try { server.close(); } catch (IOException ignored) {}
        Socket client = activeClient.getAndSet(null);
        if (client != null) try { client.close(); } catch (IOException ignored) {}
    }
    private void acceptLoop(ServerSocket server) {
        while (running.get() && localSocket == server && !server.isClosed()) {
            try {
                Socket client = server.accept();
                client.setTcpNoDelay(true);
                if (localSocket != server || !running.get() || !activeClient.compareAndSet(null, client)) {
                    client.close();
                    continue;
                }
                ioPool.submit(() -> handleClient(client));
            } catch (IOException e) {
                if (!server.isClosed()) Log.e(TAG, "Accept error", e);
                break;
            }
        }
    }
    // ── Client Handler ────────────────────────────────────────────────
    private void handleClient(Socket client) {
        String clientLabel = "client@" + Integer.toHexString(System.identityHashCode(client));
        Log.d(TAG, "Handling " + clientLabel);
        try {
            client.setSoTimeout(0);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();
            // Client → USB writer (daemon thread)
            Thread clientToUsb = new Thread(() -> {
                byte[] buf = new byte[4096];
                try {
                    int n;
                    while (running.get() && !client.isClosed()
                            && (n = clientIn.read(buf)) != -1) {
                        if (n > 0) {
                            UsbSerialPort port = serialPortRef.get();
                            if (port != null) {
                                port.write(java.util.Arrays.copyOf(buf, n), 5000);
                            }
                        }
                    }
                } catch (IOException e) {
                    if (running.get()) Log.d(TAG, clientLabel + " client->usb ended: " + e.getMessage());
                } finally {
                    try { client.close(); } catch (IOException ignored) {}
                }
            }, "c2u-" + clientLabel);
            clientToUsb.setDaemon(true);
            clientToUsb.start();
            // USB → Client (main loop on IO pool thread)
            byte[] readBuf = new byte[4096];
            while (running.get() && !client.isClosed()) {
                UsbSerialPort port = serialPortRef.get();
                if (port == null) break; // device disconnected
                try {
                    int n = port.read(readBuf, READ_TIMEOUT_MS);
                    if (n > 0) {
                        clientOut.write(readBuf, 0, n);
                        clientOut.flush();
                    }
                } catch (IOException e) {
                    if (running.get()) Log.e(TAG, clientLabel + " USB read error", e);
                    break;
                }
            }
            client.close();
            if (clientToUsb.isAlive()) clientToUsb.interrupt();
            Log.d(TAG, clientLabel + " disconnected");
        } catch (Exception e) {
            Log.e(TAG, clientLabel + " handler error: " + e.getMessage());
            try { client.close(); } catch (Exception ignored) {}
        } finally {
            activeClient.compareAndSet(client, null);
        }
    }
    // ── Helpers ───────────────────────────────────────────────────────
    private static String formatVidPid(UsbDevice d) {
        return String.format("0x%04X:0x%04X", d.getVendorId(), d.getProductId());
    }
    private void updateNotification(String text) {
        String channelId = "usb_serial_bridge";
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, channelId)
                .setContentTitle("USB Serial Bridge")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true);
        startForeground(1, builder.build());
    }
    private void broadcastStatus(String status, String message) {
        Intent intent = new Intent(ACTION_STATUS);
        intent.putExtra(EXTRA_STATUS, status);
        intent.putExtra(EXTRA_MESSAGE, message);
        androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this)
                .sendBroadcast(intent);
        Log.i(TAG, "Status: " + status + " - " + message);
        try {
            java.io.File file = new java.io.File(getFilesDir(), "bridge.log");
            if (file.length() > 262144) {
                java.io.File previous = new java.io.File(getFilesDir(), "bridge.previous.log");
                previous.delete();
                file.renameTo(previous);
            }
            try (java.io.FileWriter writer = new java.io.FileWriter(file, true)) {
                writer.write(new java.util.Date() + " " + status + " - " + message + "\n");
            }
        } catch (IOException e) { Log.w(TAG, "Diagnostic log failed", e); }
    }
}
