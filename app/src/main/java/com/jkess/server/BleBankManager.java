package com.jkess.server;

import android.annotation.SuppressLint;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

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
    private final byte[][] streamBuffers = new byte[4][1024];
    private final int[] streamLens = new int[4];

    private final List<Map<String, String>> scanResults = new ArrayList<>();
    private final List<HistoryPoint> history = new ArrayList<>();
    private final SharedPreferences prefs;

    private boolean isScanning = false;
    private ScanCallback activeScanCallback = null;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int pollBankIndex = 0;

    public static final UUID UUID_SERVICE = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Ramka odpytująca JK02 (rozkaz 0x97)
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
            streamLens[i] = 0;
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

        // Płynna pętla odpytująca: jeden bank co 350 ms zamiast wszystkich naraz
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pollNextBank();
                if (pollBankIndex == 0) recordHistory();
                mainHandler.postDelayed(this, 350);
            }
        }, 1000);
    }

    private void pollNextBank() {
        int idx = pollBankIndex;
        pollBankIndex = (pollBankIndex + 1) % 4;

        BluetoothGatt gatt = gatts[idx];
        if (gatt != null && banks[idx].connected) {
            try {
                BluetoothGattService s = gatt.getService(UUID_SERVICE);
                if (s == null) return;
                BluetoothGattCharacteristic c = s.getCharacteristic(UUID_CHAR);
                if (c == null) return;

                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeCharacteristic(c, REQ_POLL_FRAME, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                } else {
                    c.setValue(REQ_POLL_FRAME);
                    c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                    gatt.writeCharacteristic(c);
                }
            } catch (Exception ignored) {}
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
        if (history.size() > 150) history.remove(0);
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

                ScanRecord record = result.getScanRecord();
                if ((name == null || name.isEmpty()) && record != null) {
                    name = record.getDeviceName();
                }

                if (name == null || name.isEmpty()) {
                    name = "JK-BMS [" + mac.substring(Math.max(0, mac.length() - 5)) + "]";
                }

                synchronized (scanResults) {
                    boolean found = false;
                    for (Map<String, String> item : scanResults) {
                        if (mac.equalsIgnoreCase(item.get("mac"))) {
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
        mainHandler.postDelayed(this::stopScan, 8000);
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
                            // 1. Zażądaj MTU 512, aby odbierać całe ramki 300B bez szatkowania
                            mainHandler.postDelayed(() -> gatt.requestMtu(512), 200);
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            banks[index].connected = false;
                            streamLens[index] = 0;
                        }
                    }

                    @Override
                    public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
                        // 2. Odkryj serwisy dopiero po ustaleniu MTU
                        mainHandler.postDelayed(gatt::discoverServices, 200);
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
                    public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
                        byte[] val = ch.getValue();
                        if (val != null) processIncomingChunk(index, val);
                    }

                    @Override
                    public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] val) {
                        if (val != null) processIncomingChunk(index, val);
                    }
                }, BluetoothDevice.TRANSPORT_LE);
            } catch (Exception e) {
                Log.e(TAG, "Błąd GATT Bank " + index, e);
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
        streamLens[index] = 0;
    }

    // Stabilny montaż ramki 300B z weryfikacją sumy kontrolnej
    private synchronized void processIncomingChunk(int bankIdx, byte[] chunk) {
        byte[] buf = streamBuffers[bankIdx];
        int len = streamLens[bankIdx];

        if (len + chunk.length > buf.length) {
            len = 0; // Ochrona przed przepełnieniem
        }

        System.arraycopy(chunk, 0, buf, len, chunk.length);
        len += chunk.length;

        // Szukaj nagłówka: 55 AA EB 90
        int head = -1;
        for (int i = 0; i <= len - 4; i++) {
            if ((buf[i] & 0xFF) == 0x55 && (buf[i + 1] & 0xFF) == 0xAA &&
                (buf[i + 2] & 0xFF) == 0xEB && (buf[i + 3] & 0xFF) == 0x90) {
                head = i;
                break;
            }
        }

        if (head < 0) {
            if (len > 400) len = 0;
            streamLens[bankIdx] = len;
            return;
        }

        if (len - head < 300) {
            streamLens[bankIdx] = len;
            return;
        }

        // Mamy pełne 300 bajtów - sprawdzamy sumę kontrolną
        byte[] frame = new byte[300];
        System.arraycopy(buf, head, frame, 0, 300);

        int checkSum = 0;
        for (int i = 0; i < 299; i++) {
            checkSum += (frame[i] & 0xFF);
        }

        // Przesuń resztę danych na początek bufora
        int rem = len - (head + 300);
        if (rem > 0) {
            System.arraycopy(buf, head + 300, buf, 0, rem);
            streamLens[bankIdx] = rem;
        } else {
            streamLens[bankIdx] = 0;
        }

        // Jeśli suma kontrolna się zgadza - parsujemy czyste dane!
        if ((checkSum & 0xFF) == (frame[299] & 0xFF)) {
            parsePbFrame(bankIdx, frame);
        }
    }

    // Prawdziwe parsowanie ramek JK-PB (PB-100, PB-150, PB-200)
    private void parsePbFrame(int idx, byte[] d) {
        BankData b = banks[idx];

        // 1. Napięcia ogniw 1-16 (w serii PB zawsze od bajtu 40, Little Endian, mV)
        double minV = 999.0;
        double maxV = 0.0;
        for (int i = 0; i < 16; i++) {
            int pos = 40 + (i * 2);
            int mv = ((d[pos + 1] & 0xFF) << 8) | (d[pos] & 0xFF);
            double cv = mv / 1000.0;

            if (cv > 1.5 && cv < 4.5) { // Prawidłowe napięcie ogniwa LiFePO4
                b.cells[i] = cv;
                if (cv < minV) minV = cv;
                if (cv > maxV) maxV = cv;
            } else {
                b.cells[i] = 0.0;
            }
        }

        b.deltaMv = (maxV > minV && minV < 10.0) ? (int) Math.round((maxV - minV) * 1000.0) : 0;

        // 2. Napięcie całkowite baterii (Bajt 118-119, skala 0.01V)
        int rawV = ((d[119] & 0xFF) << 8) | (d[118] & 0xFF);
        b.voltage = rawV / 100.0;

        // 3. Prąd całkowity (Bajt 126-127, signed short, skala 0.01A)
        short rawC = (short) (((d[127] & 0xFF) << 8) | (d[126] & 0xFF));
        b.current = rawC / 100.0;
        b.power = Math.round(b.voltage * b.current * 10.0) / 10.0;

        // 4. Stan naładowania SOC (Bajt 141)
        b.soc = d[141] & 0xFF;
        if (b.soc > 100) b.soc = 100;

        // 5. Temperatury (Bajt 130 Aku, Bajt 134 MOS)
        short rawTB = (short) (((d[131] & 0xFF) << 8) | (d[130] & 0xFF));
        b.tempBat = rawTB > 150 ? (rawTB / 10.0) : rawTB;

        short rawTM = (short) (((d[135] & 0xFF) << 8) | (d[134] & 0xFF));
        b.tempMos = rawTM > 150 ? (rawTM / 10.0) : rawTM;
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
            if (b.connected && b.voltage > 20.0) {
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
