package com.av.r1.home;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Android BLE GATT peripheral for one-time Meta Muse pairing (exact AdvertiseData + ScanResponse
 * format verified against Meta's Muse companion app). Relays raw packets to the VPS Gateway's
 * SetupController over our existing Tailscale WebSocket.
 */
public final class MuseBleServer {
    private static final String TAG = "R1MuseBle";
    private static final UUID SERVICE_UUID = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c");
    private static final UUID RX_UUID = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01");
    private static final UUID TX_UUID = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onBleStatus(String status);
        void onBleRx(String hex);
        void onBleMtu(int mtu);
        void onBleDisconnect();
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ConcurrentLinkedQueue<byte[]> txQueue = new ConcurrentLinkedQueue<>();

    private BluetoothManager manager;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattCharacteristic txChar;
    private BluetoothDevice peer;
    private String previousAdapterName;
    private String activeBleName;
    private volatile boolean running = false;
    private volatile boolean subscribed = false;
    private volatile boolean notifying = false;

    public MuseBleServer(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    public boolean hasPermissions() {
        return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
                && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    public synchronized boolean start(String bleName) {
        stop();
        if (!hasPermissions()) {
            postStatus("BLUETOOTH PERMISSION NEEDED");
            return false;
        }
        try {
            manager = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = manager != null ? manager.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                postStatus("TURN ON BLUETOOTH IN SETTINGS");
                return false;
            }
            if (!adapter.isMultipleAdvertisementSupported()) {
                postStatus("BLE PERIPHERAL UNSUPPORTED");
                return false;
            }
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) {
                postStatus("BLE ADVERTISER UNAVAILABLE");
                return false;
            }

            activeBleName = bleName;
            previousAdapterName = adapter.getName();
            adapter.setName(bleName);

            server = manager.openGattServer(ctx, gattCallback);
            if (server == null) {
                postStatus("GATT SERVER FAILED");
                return false;
            }

            BluetoothGattService svc = new BluetoothGattService(
                    SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            BluetoothGattCharacteristic rx = new BluetoothGattCharacteristic(
                    RX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            txChar = new BluetoothGattCharacteristic(
                    TX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ);
            txChar.addDescriptor(new BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
            svc.addCharacteristic(rx);
            svc.addCharacteristic(txChar);

            running = true;
            if (!server.addService(svc)) {
                stop();
                postStatus("GATT SERVICE ADD FAILED");
                return false;
            }
            postStatus("STARTING BLE " + bleName + "…");
            return true;
        } catch (SecurityException se) {
            stop();
            postStatus("BLUETOOTH PERMISSION DENIED");
            return false;
        } catch (Exception e) {
            stop();
            postStatus("BLE ERROR: " + e.getMessage());
            return false;
        }
    }

    public synchronized void sendTxHex(String hex) {
        if (!running || !subscribed || peer == null || txChar == null) return;
        byte[] data = fromHex(hex);
        txQueue.offer(data);
        drainTxLocked();
    }

    public synchronized void stop() {
        running = false;
        subscribed = false;
        notifying = false;
        txQueue.clear();
        try { if (advertiser != null) advertiser.stopAdvertising(advCallback); } catch (Exception ignored) { }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        try {
            BluetoothAdapter adapter = manager != null ? manager.getAdapter() : null;
            if (adapter != null && previousAdapterName != null && activeBleName != null
                    && activeBleName.equals(adapter.getName())) {
                adapter.setName(previousAdapterName);
            }
        } catch (Exception ignored) { }
        advertiser = null;
        server = null;
        txChar = null;
        peer = null;
    }

    private synchronized void drainTxLocked() {
        if (notifying || !running || !subscribed || peer == null || server == null || txChar == null) return;
        byte[] next = txQueue.poll();
        if (next == null) return;
        notifying = true;
        try {
            txChar.setValue(next);
            boolean ok = server.notifyCharacteristicChanged(peer, txChar, false);
            if (!ok) {
                notifying = false;
                Log.w(TAG, "notifyCharacteristicChanged returned false");
            }
        } catch (Exception e) {
            notifying = false;
            Log.w(TAG, "notify failed: " + e.getMessage());
        }
    }

    private final AdvertiseCallback advCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            postStatus("PAIRING: " + activeBleName);
        }
        @Override public void onStartFailure(int errorCode) {
            postStatus("BLE ADV FAILED (" + errorCode + ")");
            stop();
        }
    };

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override public void onServiceAdded(int status, BluetoothGattService service) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                postStatus("GATT SERVICE ERROR " + status);
                stop();
                return;
            }
            // Wait briefly for adapter name change to propagate before advertising ScanResponse
            ui.postDelayed(() -> {
                synchronized (MuseBleServer.this) {
                    if (!running || advertiser == null) return;
                    try {
                        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                                .setConnectable(true)
                                .setTimeout(0)
                                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                                .build();
                        AdvertiseData data = new AdvertiseData.Builder()
                                .addServiceUuid(new ParcelUuid(SERVICE_UUID))
                                .setIncludeDeviceName(false)
                                .build();
                        AdvertiseData scan = new AdvertiseData.Builder()
                                .setIncludeDeviceName(true)
                                .build();
                        advertiser.startAdvertising(settings, data, scan, advCallback);
                    } catch (Exception e) {
                        postStatus("BLE ADV ERROR: " + e.getMessage());
                    }
                }
            }, 250L);
        }

        @Override public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            synchronized (MuseBleServer.this) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    peer = device;
                    postStatus("PHONE CONNECTED · PAIRING…");
                } else if (device.equals(peer)) {
                    peer = null;
                    subscribed = false;
                    notifying = false;
                    txQueue.clear();
                    ui.post(listener::onBleDisconnect);
                    if (running) postStatus("PAIRING: " + activeBleName);
                }
            }
        }

        @Override public void onMtuChanged(BluetoothDevice device, int mtu) {
            if (device.equals(peer)) {
                final int clamped = Math.max(23, Math.min(512, mtu));
                ui.post(() -> listener.onBleMtu(clamped));
            }
        }

        @Override public void onCharacteristicReadRequest(
                BluetoothDevice device, int requestId, int offset, BluetoothGattCharacteristic ch) {
            if (server == null) return;
            try {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, new byte[0]);
            } catch (Exception ignored) { }
        }

        @Override public void onCharacteristicWriteRequest(
                BluetoothDevice device, int requestId, BluetoothGattCharacteristic ch,
                boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (server != null && responseNeeded) {
                try { server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null); } catch (Exception ignored) { }
            }
            if (RX_UUID.equals(ch.getUuid()) && value != null && value.length > 0) {
                final String hex = toHex(value);
                ui.post(() -> listener.onBleRx(hex));
            }
        }

        @Override public void onDescriptorWriteRequest(
                BluetoothDevice device, int requestId, BluetoothGattDescriptor desc,
                boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (server != null && responseNeeded) {
                try { server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null); } catch (Exception ignored) { }
            }
            if (CCCD_UUID.equals(desc.getUuid()) && value != null) {
                synchronized (MuseBleServer.this) {
                    subscribed = Arrays.equals(value, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                }
            }
        }

        @Override public void onNotificationSent(BluetoothDevice device, int status) {
            synchronized (MuseBleServer.this) {
                notifying = false;
                if (status == BluetoothGatt.GATT_SUCCESS) drainTxLocked();
            }
        }
    };

    private void postStatus(String s) {
        ui.post(() -> listener.onBleStatus(s));
    }

    private static String toHex(byte[] b) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] fromHex(String s) {
        int len = s.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
