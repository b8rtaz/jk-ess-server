package com.jkess.server;

import android.annotation.SuppressLint;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.*;

@SuppressLint("MissingPermission")
public class BleBankManager {
    private static final String TAG = "BleBankManager";
    private static BleBankManager instance;
    private final Context ctx;
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;

    private final BankData[] banks = new BankData[4];
    private final BluetoothGatt[] gatts = new BluetoothGatt[4];
    private final ByteArrayOutputStream[] buffers = new ByteArrayOutputStream[4];
    private final List<Map<String, String>> scanResults = new ArrayList<>();
    private final List<HistoryPoint> history = new ArrayList<>();
    private final SharedPreferences prefs;

    private boolean isScanning = false;
    private ScanCallback activeScanCallback = null;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static final UUID UUID_SERVICE = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Ramka odpytująca JK02 (rozkaz 0x97 - wyślij wszystkie dane)
    private static final byte[] REQ_POLL_FRAME = new byte[]{
            (byte) 0xAA, (byte) 0x55, (byte) 0x90, (byte) 0xEB,
            (byte) 0x97, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, (byte) 0x11
    };

    public static class BankData {
        public String name = "Brak";
        public String mac = "";
        public boolean connected = false;
        public double voltage = 0.0;
        public double current = 0.0;
        public double power = 0.0;
        public int soc = 0;
        public int deltaMv = 0;
        public double tempBat = 0.0;
        public double tempMos = 0.0;
        public double[] cells = new double[16];
    }

    public static class HistoryPoint {
        public long time;
        public double power;
        public double current;
        public HistoryPoint(long t, double p, double c) { time = t; power = p; current = c; }
    }

    private BleBankManager(Context context) {
        this.ctx = context.getApplicationContext();
        this.prefs = ctx.getSharedPreferences("jk_banks", Context.MODE_PRIVATE);
        for (int i = 0; i < 4; i++) {
            banks[i] = new BankData();
            buffers[i] = new ByteArrayOutputStream();
        }
    }

    public static synchronized BleBankManager getInstance(Context context) {
        if (instance == null) instance = new BleBankManager(context);
        return instance;
    }

    public void init() {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) adapter = bm.getAdapter();

        for (int i = 0; i < 4; i++) {
            String mac = prefs.getString("mac_" + i, "");
            String name = prefs.getString("name_" + i, "Bank " + (i + 1));
            if (!mac.isEmpty()) {
                connectBank(i, mac, name);
            }
        }

        // Pętla odpytująca BMS co 1.5 sekundy (KLUCZOWE DLA JK02)
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pollConnectedBanks();
                recordHistory();
                mainHandler.postDelayed(this, 1500);
            }
        }, 1500);
    }

    private void pollConnectedBanks() {
        for (int i = 0; i < 4; i++) {
            BluetoothGatt gatt = gatts[i];
            if (gatt != null && banks[i].connected) {
                try {
                    BluetoothGattService s = gatt.getService(UUID_SERVICE);
                    if (s == null) continue;
                    BluetoothGattCharacteristic c = s.getCharacteristic(UUID_CHAR);
                    if (c == null) continue;

                    // Obsługa nowego API zapisu dla Android 13/14+
                    if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeCharacteristic(c, REQ_POLL_FRAME, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                    } else {
                        c.setValue(REQ_POLL_FRAME);
                        gatt.writeCharacteristic(c);
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    private synchronized void recordHistory() {
        double pSum = 0, cSum = 0;
        for (BankData b : banks) {
            if (b.connected) {
                pSum += b.power;
                cSum += b.current;
            }
        }
        history.add(new HistoryPoint(System.currentTimeMillis(), pSum, cSum));
        if (history.size() > 200) history.remove(0);
    }

    public synchronized void startScan() {
        if (adapter == null || !adapter.isEnabled()) return;
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return;

        stopScan();

        synchronized (scanResults) { scanResults.clear(); }
        isScanning = true;

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();

        activeScanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice dev = result.getDevice();
                if (dev == null || dev.getAddress() == null) return;

                String mac = dev.getAddress();
                String name = dev.getName();
                
                // Szukanie nazwy w ScanRecord (dla nowych Androidów)
                ScanRecord record = result.getScanRecord();
                if ((name == null || name.isEmpty()) && record != null) {
                    name = record.getDeviceName();
                }

                // Jeśli nadal brak nazwy, rozpoznaj po UUID serwisu JK BMS
                if (name == null || name.isEmpty()) {
                    if (record != null && record.getServiceUuids() != null) {
                        for (ParcelUuid u : record.getServiceUuids()) {
                            if (u.getUuid().equals(UUID_SERVICE)) {
                                name = "JK-BMS (" + mac.substring(Math.max(0, mac.length() - 5)) + ")";
                                break;
                            }
                        }
                    }
                }

                if (name == null || name.isEmpty()) {
                    name = "BMS [" + mac + "]";
                }

                synchronized (scanResults) {
                    boolean found = false;
                    for (Map<String, String> item : scanResults) {
                        if (mac.equalsIgnoreCase(item.get("mac"))) {
                            if (!name.startsWith("BMS [") && item.get("name").startsWith("BMS [")) {
                                item.put("name", name);
                            }
                            item.put("rssi", String.valueOf(result.getRssi()));
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        Map<String, String> m = new HashMap<>();
                        m.put("name", name);
                        m.put("mac", mac);
                        m.put("rssi", String.valueOf(result.getRssi()));
                        scanResults.add(m);
                    }
                }
            }
        };

        scanner.startScan(null, settings, activeScanCallback);
        mainHandler.postDelayed(this::stopScan, 10000);
    }

    public synchronized void stopScan() {
        if (scanner != null && isScanning && activeScanCallback != null) {
            try {
                scanner.stopScan(activeScanCallback);
            } catch (Exception ignored) {}
            isScanning = false;
            activeScanCallback = null;
        }
    }

    public void connectBank(int index, String mac, String name) {
        if (index < 0 || index >= 4 || adapter == null || mac == null || mac.isEmpty()) return;

        stopScan();

        mainHandler.post(() -> {
            disconnectBank(index);

            banks[index].mac = mac;
            banks[index].name = (name != null && !name.isEmpty()) ? name : "Bank " + (index + 1);
            prefs.edit().putString("mac_" + index, mac).putString("name_" + index, banks[index].name).apply();

            try {
                BluetoothDevice device = adapter.getRemoteDevice(mac);
                gatts[index] = device.connectGatt(ctx, false, new BluetoothGattCallback() {
                    @Override
                    public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            banks[index].connected = true;
                            mainHandler.postDelayed(gatt::discoverServices, 400);
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            banks[index].connected = false;
                        }
                    }

                    @Override
                    public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                        if (status != BluetoothGatt.GATT_SUCCESS) return;

                        BluetoothGattService s = gatt.getService(UUID_SERVICE);
                        if (s == null) return;
                        BluetoothGattCharacteristic c = s.getCharacteristic(UUID_CHAR);
                        if (c == null) return;

                        gatt.setCharacteristicNotification(c, true);
                        BluetoothGattDescriptor d = c.getDescriptor(UUID_CCCD);
                        if (d != null) {
                            if (Build.VERSION.SDK_INT >= 33) {
                                gatt.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                            } else {
                                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                                gatt.writeDescriptor(d);
                            }
                        }
                    }

                    @Override
                    public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                        // Natychmiast po włączeniu powiadomień wyślij pierwsze zapytanie o dane
                        pollConnectedBanks();
                    }

                    @Override
                    public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
                        byte[] val = ch.getValue();
                        if (val != null) processBleData(index, val);
                    }

                    @Override
                    public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] val) {
                        if (val != null) processBleData(index, val);
                    }
                }, BluetoothDevice.TRANSPORT_LE);
            } catch (Exception e) {
                Log.e(TAG, "Błąd łączenia z bankiem " + index, e);
            }
        });
    }

    public void disconnectBank(int index) {
        if (gatts[index] != null) {
            try {
                gatts[index].disconnect();
                gatts[index].close();
            } catch (Exception ignored) {}
            gatts[index] = null;
        }
        banks[index].connected = false;
    }

    private synchronized void processBleData(int bankIdx, byte[] chunk) {
        ByteArrayOutputStream buf = buffers[bankIdx];
        buf.write(chunk, 0, chunk.length);
        byte[] arr = buf.toByteArray();
        int head = -1;
        for (int i = 0; i <= arr.length - 4; i++) {
            if ((arr[i] & 0xFF) == 0x55 && (arr[i+1] & 0xFF) == 0xAA && (arr[i+2] & 0xFF) == 0xEB && (arr[i+3] & 0xFF) == 0x90) {
                head = i;
                break;
            }
        }
        if (head < 0) {
            if (arr.length > 600) buf.reset();
            return;
        }
        if (arr.length - head < 300) return;
        byte[] frame = new byte[300];
        System.arraycopy(arr, head, frame, 0, 300);
        buf.reset();
        int rem = arr.length - (head + 300);
        if (rem > 0) buf.write(arr, head + 300, rem);
        parseFrame(bankIdx, frame);
    }

    private void parseFrame(int idx, byte[] d) {
        BankData b = banks[idx];
        int offset = 32; // Seria PB (32S)
        int cellCount = d[offset + 6] & 0xFF;
        if (cellCount <= 0 || cellCount > 24) {
            offset = 0; // Seria standardowa 24S
            cellCount = d[6] & 0xFF;
        }
        if (cellCount <= 0 || cellCount > 24) cellCount = 16;

        double minV = 999.0;
        double maxV = 0.0;
        for (int i = 0; i < 16; i++) {
            if (i < cellCount) {
                int pos = (offset == 32 ? 40 : 8) + (i * 2);
                int mv = ((d[pos+1] & 0xFF) << 8) | (d[pos] & 0xFF);
                double cv = mv / 1000.0;
                b.cells[i] = cv;
                if (cv > 0.5) {
                    if (cv < minV) minV = cv;
                    if (cv > maxV) maxV = cv;
                }
            } else {
                b.cells[i] = 0.0;
            }
        }
        b.deltaMv = (maxV > minV && minV < 900.0) ? (int) Math.round((maxV - minV) * 1000.0) : 0;

        int vPos = (offset == 32) ? 118 : 20;
        int rawV = ((d[vPos+1] & 0xFF) << 8) | (d[vPos] & 0xFF);
        b.voltage = rawV / 100.0;

        int cPos = (offset == 32) ? 126 : 24;
        short rawC = (short) (((d[cPos+1] & 0xFF) << 8) | (d[cPos] & 0xFF));
        b.current = rawC / 100.0;
        b.power = Math.round(b.voltage * b.current * 10.0) / 10.0;

        int socPos = (offset == 32) ? 141 : 32;
        b.soc = d[socPos] & 0xFF;

        int tBatPos = (offset == 32) ? 130 : 28;
        b.tempBat = (short) (((d[tBatPos+1] & 0xFF) << 8) | (d[tBatPos] & 0xFF));

        int tMosPos = (offset == 32) ? 134 : 30;
        b.tempMos = (short) (((d[tMosPos+1] & 0xFF) << 8) | (d[tMosPos] & 0xFF));
    }

    public synchronized String getStatusJson() {
        StringBuilder sb = new StringBuilder("{");
        double sumV = 0, sumI = 0, sumP = 0;
        int active = 0, sumSoc = 0;
        sb.append("\"banks\":[");
        for (int i = 0; i < 4; i++) {
            BankData b = banks[i];
            if (i > 0) sb.append(",");
            sb.append(String.format(Locale.US,
                "{\"idx\":%d,\"name\":\"%s\",\"mac\":\"%s\",\"connected\":%b,\"voltage\":%.2f,\"current\":%.2f,\"power\":%.1f,\"soc\":%d,\"delta\":%d,\"tempBat\":%.1f,\"tempMos\":%.1f,\"cells\":[",
                i, b.name, b.mac, b.connected, b.voltage, b.current, b.power, b.soc, b.deltaMv, b.tempBat, b.tempMos
            ));
            for (int c = 0; c < 16; c++) {
                if (c > 0) sb.append(",");
                sb.append(String.format(Locale.US, "%.3f", b.cells[c]));
            }
            sb.append("]}");
            if (b.connected) {
                sumV = Math.max(sumV, b.voltage);
                sumI += b.current;
                sumP += b.power;
                sumSoc += b.soc;
                active++;
            }
        }
        sb.append("],");
        int avgSoc = active > 0 ? (sumSoc / active) : 0;
        sb.append(String.format(Locale.US, "\"summary\":{\"voltage\":%.2f,\"current\":%.2f,\"power\":%.1f,\"soc\":%d,\"active\":%d},", sumV, sumI, sumP, avgSoc, active));
        sb.append("\"history\":[");
        for (int i = 0; i < history.size(); i++) {
            if (i > 0) sb.append(",");
            HistoryPoint hp = history.get(i);
            sb.append(String.format(Locale.US, "{\"t\":%d,\"p\":%.1f,\"c\":%.2f}", hp.time, hp.power, hp.current));
        }
        sb.append("]}");
        return sb.toString();
    }

    public synchronized String getScanResultsJson() {
        StringBuilder sb = new StringBuilder("[");
        synchronized (scanResults) {
            for (int i = 0; i < scanResults.size(); i++) {
                if (i > 0) sb.append(",");
                Map<String, String> m = scanResults.get(i);
                sb.append(String.format("{\"name\":\"%s\",\"mac\":\"%s\",\"rssi\":%s}", m.get("name"), m.get("mac"), m.get("rssi")));
            }
        }
        sb.append("]");
        return sb.toString();
    }
}
