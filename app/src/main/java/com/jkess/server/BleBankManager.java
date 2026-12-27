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
    private final byte[][] streamBuffers = new byte[4][2048];
    private final int[] streamLens = new int[4];
    private final byte[][] lastFrames = new byte[4][];
    private final int[] detCellOff = new int[4];
    private final int[] detVOff = new int[4];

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

    // Standardowa ramka zapytania o odczyt JK02 (Read All Data - 0x97)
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
            if (!mac.isEmpty()) connectBank(i, mac, name);
        }
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pollNextBank();
                if (pollBankIndex == 0) recordHistory();
                mainHandler.postDelayed(this, 300);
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
                
                c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeCharacteristic(c, REQ_POLL_FRAME, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                } else {
                    c.setValue(REQ_POLL_FRAME);
                    gatt.writeCharacteristic(c);
                }
            } catch (Exception ignored) {}
        }
    }

    private synchronized void recordHistory() {
        double pSum = 0, cSum = 0;
        for (BankData b : banks) {
            if (b.connected) { pSum += b.power; cSum += b.current; }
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
                if ((name == null || name.isEmpty()) && record != null) name = record.getDeviceName();
                if (name == null || name.isEmpty()) name = "JK-BMS [" + mac.substring(Math.max(0, mac.length() - 5)) + "]";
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
            try { scanner.stopScan(activeScanCallback); } catch (Exception ignored) {}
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
                            mainHandler.postDelayed(() -> {
                                boolean req = false;
                                try { req = gatt.requestMtu(512); } catch (Exception ignored) {}
                                if (!req) gatt.discoverServices();
                            }, 250);
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            banks[index].connected = false;
                            streamLens[index] = 0;
                        }
                    }

                    @Override
                    public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
                        mainHandler.postDelayed(() -> {
                            try { gatt.discoverServices(); } catch (Exception ignored) {}
                        }, 200);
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
                            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                            if (Build.VERSION.SDK_INT >= 33) {
                                gatt.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                            } else {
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
                Log.e(TAG, "Blad GATT Bank " + index, e);
            }
        });
    }

    public void disconnectBank(int index) {
        if (gatts[index] != null) {
            try { gatts[index].disconnect(); gatts[index].close(); } catch (Exception ignored) {}
            gatts[index] = null;
        }
        banks[index].connected = false;
        streamLens[index] = 0;
    }

    private synchronized void processIncomingChunk(int bankIdx, byte[] chunk) {
        byte[] buf = streamBuffers[bankIdx];
        int len = streamLens[bankIdx];
        if (len + chunk.length > buf.length) len = 0;
        System.arraycopy(chunk, 0, buf, len, chunk.length);
        len += chunk.length;

        int head = -1;
        for (int i = 0; i <= len - 4; i++) {
            if ((buf[i] & 0xFF) == 0x55 && (buf[i + 1] & 0xFF) == 0xAA &&
                (buf[i + 2] & 0xFF) == 0xEB && (buf[i + 3] & 0xFF) == 0x90) {
                head = i;
                break;
            }
        }

        if (head < 0) {
            if (len > 500) len = 0;
            streamLens[bankIdx] = len;
            return;
        }

        if (len - head < 300) {
            streamLens[bankIdx] = len;
            return;
        }

        byte[] frame = new byte[300];
        System.arraycopy(buf, head, frame, 0, 300);
        int rem = len - (head + 300);
        if (rem > 0) {
            System.arraycopy(buf, head + 300, buf, 0, rem);
            streamLens[bankIdx] = rem;
        } else {
            streamLens[bankIdx] = 0;
        }

        lastFrames[bankIdx] = frame;
        parseFrameJK02(bankIdx, frame);
    }

    // ===== DEKODER RAMKI JK02 (obsługa Little Endian i Big Endian) =====
    private void parseFrameJK02(int idx, byte[] d) {
        BankData b = banks[idx];

        // 1. ODCZYT OGNIW (Przeszukiwanie z autodetekcją Endianness)
        int cellOff = -1;
        boolean isLittleEndian = true;
        double[] tmpCells = new double[16];

        // Szukamy sekwencji 16 ogniw w zakresie 1.8V - 4.35V
        for (int start = 6; start <= 80; start += 2) {
            int okLE = 0, okBE = 0;
            double[] cLE = new double[16];
            double[] cBE = new double[16];

            for (int i = 0; i < 16; i++) {
                int p = start + (i * 2);
                if (p + 1 >= d.length) break;
                
                int mvLE = (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8);
                int mvBE = ((d[p] & 0xFF) << 8) | (d[p + 1] & 0xFF);

                cLE[i] = mvLE / 1000.0;
                cBE[i] = mvBE / 1000.0;

                if (mvLE >= 1800 && mvLE <= 4350) okLE++;
                if (mvBE >= 1800 && mvBE <= 4350) okBE++;
            }

            if (okLE >= 14) {
                cellOff = start;
                isLittleEndian = true;
                tmpCells = cLE;
                break;
            } else if (okBE >= 14) {
                cellOff = start;
                isLittleEndian = false;
                tmpCells = cBE;
                break;
            }
        }

        if (cellOff >= 0) {
            detCellOff[idx] = cellOff;
            double minV = 999.0, maxV = 0.0, sumV = 0.0;
            for (int i = 0; i < 16; i++) {
                b.cells[i] = tmpCells[i];
                if (tmpCells[i] > 1.5) {
                    sumV += tmpCells[i];
                    if (tmpCells[i] < minV) minV = tmpCells[i];
                    if (tmpCells[i] > maxV) maxV = tmpCells[i];
                }
            }
            b.voltage = Math.round(sumV * 100.0) / 100.0;
            b.deltaMv = (maxV >= minV && minV < 10.0) ? (int) Math.round((maxV - minV) * 1000.0) : 0;
        }

        // 2. SOC (Stan naładowania %)
        // W JK02 SOC występuje w bajtach 140-180
        for (int p = 135; p <= 180 && p < d.length; p++) {
            int val = d[p] & 0xFF;
            // Sprawdzamy bajt SOC (1..100)
            if (val >= 0 && val <= 100) {
                // Jeśli poprzedzające bajty pasują do struktury JK
                b.soc = val;
                break;
            }
        }

        // 3. PRĄD (A) i MOC (W)
        // W JK02 prąd to zazwyczaj int16 lub int32 (ze znakiem, krok 0.01A lub 0.001A)
        for (int p = 115; p <= 150 && p + 1 < d.length; p += 2) {
            int rawI = isLittleEndian ? 
                    (short)((d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8)) :
                    (short)(((d[p] & 0xFF) << 8) | (d[p + 1] & 0xFF));
            
            // Prąd realistyczny dla magazynu domowego (-300A do +300A)
            if (rawI != 0 && Math.abs(rawI) <= 30000 && Math.abs(rawI) >= 5) {
                b.current = Math.round((rawI * 0.01) * 100.0) / 100.0;
                b.power = Math.round(b.voltage * b.current * 10.0) / 10.0;
                break;
            }
        }

        // 4. TEMPERATURY (Aku i MOS)
        // Szukamy wartości int16 w zakresie 5°C - 85°C (zapisanych jako 50-850 dla 0.1°C lub 5-85)
        List<Double> temps = new ArrayList<>();
        for (int p = 120; p <= 160 && p + 1 < d.length; p += 2) {
            int t = isLittleEndian ? 
                    (short)((d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8)) :
                    (short)(((d[p] & 0xFF) << 8) | (d[p + 1] & 0xFF));
            
            if (t >= 50 && t <= 850) {
                temps.add(t / 10.0);
            }
        }
        if (temps.size() >= 2) {
            b.tempBat = temps.get(0);
            b.tempMos = temps.get(1);
        } else if (temps.size() == 1) {
            b.tempBat = temps.get(0);
            b.tempMos = temps.get(0);
        }
    }

    // ===== DIAGNOSTYKA: zrzut ostatniej ramki (dla /api/debug) =====
    public synchronized String getDebugText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            byte[] f = lastFrames[i];
            if (f == null) continue;
            sb.append("=== BANK ").append(i + 1).append(" ===\n");
            sb.append("detected: cellOff=").append(detCellOff[i])
              .append(" V=").append(banks[i].voltage)
              .append(" I=").append(banks[i].current)
              .append(" SOC=").append(banks[i].soc)
              .append(" delta=").append(banks[i].deltaMv)
              .append(" tBat=").append(banks[i].tempBat)
              .append(" tMos=").append(banks[i].tempMos).append("\n");
            for (int r = 0; r < 300; r += 16) {
                sb.append(String.format(Locale.US, "%03d:", r));
                for (int c = 0; c < 16 && r + c < 300; c++) {
                    sb.append(String.format(Locale.US, " %02X", f[r + c]));
                }
                sb.append("\n");
            }
            sb.append("\n");
        }
        if (sb.length() == 0) sb.append("Brak odebranych ramek. Polacz bank BLE, odczekaj 3 sekundy i odswiez.");
        return sb.toString();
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
            if (b.connected && b.voltage > 10.0) {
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
                sb.append(String.format(Locale.US, "{\"name\":\"%s\",\"mac\":\"%s\",\"rssi\":%s}", m.get("name"), m.get("mac"), m.get("rssi")));
            }
        }
        sb.append("]");
        return sb.toString();
    }
}
