package com.pearlite.remote;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.Charset;
import java.util.Collections;
import java.util.List;

/**
 * UDP discovery per docs/phone-remote.md section 1: broadcast
 * {@code PEARLITE_DISCOVER/2} to 255.255.255.255:8766 and to every interface's
 * broadcast address, listen for the JSON replies and report each PC once.
 */
final class Discovery {
    private static final String TAG = "PearLiteDiscovery";
    static final int DISCOVERY_PORT = 8766;
    private static final int BROADCAST_INTERVAL_MS = 2500;
    private static final byte[] PAYLOAD = "PEARLITE_DISCOVER/2".getBytes(Charset.forName("US-ASCII"));

    interface Listener {
        void onDeviceFound(Device device);
    }

    static final class Device {
        final String ip;
        final int port;
        final String name;
        final String version;

        Device(String ip, int port, String name, String version) {
            this.ip = ip;
            this.port = port;
            this.name = name == null ? "" : name;
            this.version = version == null ? "" : version;
        }

        String key() {
            return ip + ":" + port;
        }

        String label() {
            return name.isEmpty() ? ip : name;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final Context appContext;
    private volatile boolean running;
    private volatile boolean broadcastRequested;
    private DatagramSocket socket;
    private Thread thread;
    private WifiManager.MulticastLock multicastLock;

    Discovery(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    boolean isRunning() {
        return running;
    }

    void start() {
        if (running) {
            return;
        }
        running = true;
        broadcastRequested = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                runLoop();
            }
        }, "pearlite-discovery");
        thread.setDaemon(true);
        thread.start();
    }

    /** Ask the discovery thread to send another round of broadcasts right away. */
    void requestScan() {
        broadcastRequested = true;
    }

    void stop() {
        running = false;
        DatagramSocket current = socket;
        if (current != null) {
            try {
                current.close();
            } catch (Exception ignored) {
                // already closed
            }
        }
        releaseMulticastLock();
    }

    private void releaseMulticastLock() {
        WifiManager.MulticastLock lock = multicastLock;
        multicastLock = null;
        if (lock != null) {
            try {
                if (lock.isHeld()) {
                    lock.release();
                }
            } catch (Exception ignored) {
                // nothing to release
            }
        }
    }

    private void runLoop() {
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(400);
        } catch (Exception e) {
            Log.w(TAG, "could not open discovery socket", e);
            running = false;
            return;
        }
        try {
            WifiManager wifi = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("pearlite-discovery");
                multicastLock.setReferenceCounted(true);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
            // Optional: broadcast discovery works without the lock on most devices.
        }
        try {
            long lastBroadcast = 0;
            byte[] buffer = new byte[2048];
            while (running) {
                long now = System.currentTimeMillis();
                if (broadcastRequested || now - lastBroadcast >= BROADCAST_INTERVAL_MS) {
                    broadcastRequested = false;
                    broadcast();
                    lastBroadcast = now;
                }
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                } catch (Exception e) {
                    if (!running) {
                        break;
                    }
                    Log.w(TAG, "discovery receive failed", e);
                    break;
                }
                handlePacket(packet, buffer);
            }
        } finally {
            DatagramSocket current = socket;
            socket = null;
            if (current != null) {
                try {
                    current.close();
                } catch (Exception ignored) {
                    // already closed
                }
            }
            releaseMulticastLock();
        }
    }

    private void broadcast() {
        try {
            send(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
            // no global broadcast route
        }
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface networkInterface : interfaces) {
                try {
                    if (!networkInterface.isUp() || networkInterface.isLoopback()) {
                        continue;
                    }
                    for (InterfaceAddress address : networkInterface.getInterfaceAddresses()) {
                        InetAddress broadcastAddress = address.getBroadcast();
                        if (broadcastAddress != null) {
                            send(broadcastAddress);
                        }
                    }
                } catch (Exception ignored) {
                    // skip this interface
                }
            }
        } catch (Exception ignored) {
            // no network interfaces
        }
    }

    private void send(InetAddress address) {
        DatagramSocket current = socket;
        if (current == null) {
            return;
        }
        try {
            DatagramPacket packet = new DatagramPacket(PAYLOAD, PAYLOAD.length, address, DISCOVERY_PORT);
            current.send(packet);
        } catch (Exception ignored) {
            // best effort
        }
    }

    private void handlePacket(DatagramPacket packet, byte[] buffer) {
        try {
            String text = new String(packet.getData(), packet.getOffset(), packet.getLength(),
                    Charset.forName("UTF-8")).trim();
            JSONObject json = new JSONObject(text);
            String app = json.optString("app", "");
            int api = json.optInt("api", 0);
            int port = json.optInt("port", 0);
            if (!"Pear Lite".equals(app) || api != SecureLink.API || port <= 0 || port > 65535) {
                return;
            }
            InetAddress source = packet.getAddress();
            if (source == null) {
                return;
            }
            final Device device = new Device(source.getHostAddress(), port,
                    json.optString("device", ""), json.optString("version", ""));
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (running) {
                        listener.onDeviceFound(device);
                    }
                }
            });
        } catch (Exception ignored) {
            // Ignore datagrams that are not valid Pear Lite replies.
        }
    }
}
