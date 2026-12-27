package com.jkess.server;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@SuppressLint("MissingPermission")
public class BleBankManager {
    private static final String TAG = "BleBankManager";
    private static final String PREFS_NAME = "jk_ess_prefs";
    private static final int MAX_HISTORY_POINTS = 160; // ~4 minuty wykresu na żywo (co 1.5s)

    // UUIDs JK BMS BLE
    public static final UUID SERVICE_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    public static final UUID CHAR_UUID    = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    public static final UUID CCCD_UUID    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Jedyne dwie komendy odczytu w protokole JK02 BLE (100% READ-ONLY)
    private static final byte CMD_DEVICE_INFO = (byte) 0x97; // -> zwraca ramkę 0x03
    private static final byte CMD_CELL_INFO   = (byte) 0x96; // -> zwraca ramkę 0x01, a potem strumień ramek 0x02

    private static BleBankManager instance;

    private final Context context;
    private final BluetoothAdapter bluetoothAdapter;
    private final BankConnection[] banks = new BankConnection[4];
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;

    // Bufor wykresu na żywo w pamięci RAM dla zakładki Suma
    private final Deque<HistoryPoint> summaryHistory = new ArrayDeque<>();

    // Skanowanie BLE
    private final Map<String, ScanResultItem> scanResults = new ConcurrentHashMap<>();
    private boolean isScanning = false;

    private static class HistoryPoint {
        final double p; // moc (W)
        final double c; // prąd (A)

        HistoryPoint(double p, double c) {
            this.p = p;
            this.c = c;
        }
    }

    public static class ScanResultItem {
        public String name = "";
        public String mac = "";
        public int rssi = 0;
        public long lastSeen = 0;
    }

    public static class BankData {
        public int index;
        public String macAddress = "";
        public String name = "";
        public String model = "";
        public String hwVersion = "";
        public String swVersion = "";
        public String protocol = "JK02_32S";
        public String status = "DISCONNECTED"; // DISCONNECTED, CONNECTING, CONNECTED, ACTIVE
        public double voltage = 0.0;
        public double current = 0.0;
        public double power = 0.0;
        public int soc = 0;
        public int deltaMv = 0;
        public double tempBattery = 0.0;
        public double tempMos = 0.0;
        public int cellCount = 16;
        public double[] cellVoltages = new double[16];
        public long lastUpdated = 0;

        public BankData(int index) {
            this.index = index;
            Arrays.fill(this.cellVoltages, 0.0);
        }

        public void resetTelemetry() {
            voltage = 0.0;
            current = 0.0;
            power = 0.0;
            soc = 0;
            deltaMv = 0;
            tempBattery = 0.0;
            tempMos = 0.0;
            lastUpdated = 0;
            Arrays.fill(cellVoltages, 0.0);
        }
    }

    private final Runnable historySamplerRunnable = new Runnable() {
        @Override
        public void run() {
            sampleLiveHistory();
            mainHandler.postDelayed(this, 1500);
        }
    };

    public static synchronized BleBankManager getInstance(Context context) {
        if (instance == null) {
            instance = new BleBankManager(context.getApplicationContext());
        }
        return instance;
    }

    private BleBankManager(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        BluetoothManager bm = (BluetoothManager) this.context.getSystemService(Context.BLUETOOTH_SERVICE);
        this.bluetoothAdapter = (bm != null) ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();

        for (int i = 0; i < 4; i++) {
            banks[i] = new BankConnection(i);
        }
    }

    public void init() {
        Log.i(TAG, "Initializing BleBankManager and loading saved banks...");
        startHistorySampler();
        for (int i = 0; i < 4; i++) {
            String mac = prefs.getString("bank_" + i + "_mac", "");
            String name = prefs.getString("bank_" + i + "_name", "");
            if (!mac.isEmpty()) {
                connectBank(i, mac, name);
            }
        }
    }

    private void startHistorySampler() {
        mainHandler.removeCallbacks(historySamplerRunnable);
        mainHandler.postDelayed(historySamplerRunnable, 1500);
    }

    private void sampleLiveHistory() {
        double sumP = 0.0;
        double sumC = 0.0;
        int active = 0;

        for (int i = 0; i < 4; i++) {
            BankData d = banks[i].getData();
            if ("ACTIVE".equals(d.status)) {
                banks[i].addHistoryPoint(d.power, d.current);
                sumP += d.power;
                sumC += d.current;
                active++;
            }
        }

        if (active > 0) {
            synchronized (summaryHistory) {
                summaryHistory.addLast(new HistoryPoint(sumP, sumC));
                while (summaryHistory.size() > MAX_HISTORY_POINTS) {
                    summaryHistory.removeFirst();
                }
            }
        }
    }

    public void connectBank(int bankIndex, String mac, String name) {
        if (bankIndex < 0 || bankIndex >= 4) return;
        if (mac == null || mac.trim().isEmpty()) return;

        startHistorySampler();
        mac = mac.trim().toUpperCase(Locale.US);
        prefs.edit()
                .putString("bank_" + bankIndex + "_mac", mac)
                .putString("bank_" + bankIndex + "_name", name != null ? name.trim() : "")
                .apply();

        banks[bankIndex].setMacAddress(mac);
        if (name != null && !name.trim().isEmpty()) {
            banks[bankIndex].getData().name = name.trim();
        }

        long startDelay = bankIndex * 450L;
        mainHandler.postDelayed(() -> banks[bankIndex].connect(), startDelay);
    }

    public void disconnectBank(int bankIndex) {
        if (bankIndex < 0 || bankIndex >= 4) return;
        prefs.edit()
                .remove("bank_" + bankIndex + "_mac")
                .remove("bank_" + bankIndex + "_name")
                .apply();

        banks[bankIndex].disconnect();
        banks[bankIndex].clearHistory();
        banks[bankIndex].setMacAddress("");
        banks[bankIndex].getData().name = "";
        banks[bankIndex].getData().model = "";
        banks[bankIndex].getData().hwVersion = "";
        banks[bankIndex].getData().swVersion = "";
        banks[bankIndex].getData().resetTelemetry();
        banks[bankIndex].getData().status = "DISCONNECTED";
    }

    public void stopAll() {
        mainHandler.removeCallbacksAndMessages(null);
        for (BankConnection bank : banks) {
            bank.disconnect();
        }
    }

    public BankData getBankData(int bankIndex) {
        if (bankIndex < 0 || bankIndex >= 4) return new BankData(bankIndex);
        return banks[bankIndex].getData();
    }

    public void startScan() {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) return;
        BluetoothLeScanner scanner = bluetoothAdapter.getBluetoothLeScanner();
        if (scanner == null) return;

        if (isScanning) {
            try { scanner.stopScan(scanCallback); } catch (Exception ignored) {}
        }

        scanResults.clear();
        isScanning = true;

        try {
            scanner.startScan(scanCallback);
            mainHandler.postDelayed(() -> {
                try {
                    if (isScanning) {
                        scanner.stopScan(scanCallback);
                        isScanning = false;
                    }
                } catch (Exception ignored) {}
            }, 10000);
        } catch (Exception e) {
            Log.e(TAG, "startScan error: " + e.getMessage());
            isScanning = false;
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice dev = result.getDevice();
            if (dev == null || dev.getAddress() == null) return;
            String name = dev.getName();
            if (name == null || name.trim().isEmpty()) {
                if (result.getScanRecord() != null) {
                    name = result.getScanRecord().getDeviceName();
                }
            }
            if (name == null || name.trim().isEmpty()) {
                name = "Unknown BLE Device";
            }
            ScanResultItem item = new ScanResultItem();
            item.mac = dev.getAddress();
            item.name = name;
            item.rssi = result.getRssi();
            item.lastSeen = System.currentTimeMillis();
            scanResults.put(item.mac, item);
        }
    };

    public String getScanResultsJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("[");
        boolean first = true;
        for (ScanResultItem item : scanResults.values()) {
            if (!first) sb.append(",");
            sb.append(String.format(Locale.US, "{\"mac\":\"%s\",\"name\":\"%s\",\"rssi\":%d}",
                    escapeJson(item.mac), escapeJson(item.name), item.rssi));
            first = false;
        }
        sb.append("]");
        return sb.toString();
    }

    private static void appendHistoryJson(StringBuilder sb, Deque<HistoryPoint> history) {
        sb.append("[");
        synchronized (history) {
            boolean first = true;
            for (HistoryPoint pt : history) {
                if (!first) sb.append(",");
                sb.append(String.format(Locale.US, "{\"p\":%.0f,\"c\":%.2f}", pt.p, pt.c));
                first = false;
            }
        }
        sb.append("]");
    }

    public String getStatusJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"banks\":[");

        double vSum = 0.0;
        double totalI = 0.0;
        double totalP = 0.0;
        int socSum = 0;
        int activeCount = 0;
        int maxDelta = 0;
        double maxTempBat = -999.0;
        double maxTempMos = -999.0;

        for (int i = 0; i < 4; i++) {
            if (i > 0) sb.append(",");
            BankData d = banks[i].getData();
            boolean conn = "ACTIVE".equals(d.status) || "CONNECTED".equals(d.status);

            sb.append("{");
            sb.append("\"index\":").append(d.index).append(",");
            sb.append("\"mac\":\"").append(escapeJson(d.macAddress)).append("\",");
            sb.append("\"name\":\"").append(escapeJson(d.name)).append("\",");
            sb.append("\"model\":\"").append(escapeJson(d.model)).append("\",");
            sb.append("\"status\":\"").append(d.status).append("\",");
            sb.append("\"connected\":").append(conn).append(",");
            sb.append("\"voltage\":").append(String.format(Locale.US, "%.2f", d.voltage)).append(",");
            sb.append("\"current\":").append(String.format(Locale.US, "%.2f", d.current)).append(",");
            sb.append("\"power\":").append(String.format(Locale.US, "%.0f", d.power)).append(",");
            sb.append("\"soc\":").append(d.soc).append(",");
            sb.append("\"delta\":").append(d.deltaMv).append(",");
            sb.append("\"deltaMv\":").append(d.deltaMv).append(",");
            sb.append("\"tempBat\":").append(String.format(Locale.US, "%.1f", d.tempBattery)).append(",");
            sb.append("\"tempBattery\":").append(String.format(Locale.US, "%.1f", d.tempBattery)).append(",");
            sb.append("\"tempMos\":").append(String.format(Locale.US, "%.1f", d.tempMos)).append(",");
            sb.append("\"cellCount\":").append(d.cellCount).append(",");
            sb.append("\"lastUpdated\":").append(d.lastUpdated).append(",");
            sb.append("\"cells\":[");
            for (int c = 0; c < 16; c++) {
                if (c > 0) sb.append(",");
                sb.append(String.format(Locale.US, "%.3f", d.cellVoltages[c]));
            }
            sb.append("],\"history\":");
            appendHistoryJson(sb, banks[i].getHistory());
            sb.append("}");

            if ("ACTIVE".equals(d.status)) {
                vSum += d.voltage;
                totalI += d.current;
                totalP += d.power;
                socSum += d.soc;
                if (d.deltaMv > maxDelta) maxDelta = d.deltaMv;
                if (d.tempBattery > maxTempBat) maxTempBat = d.tempBattery;
                if (d.tempMos > maxTempMos) maxTempMos = d.tempMos;
                activeCount++;
            }
        }
        sb.append("],");

        double avgV = activeCount > 0 ? (vSum / activeCount) : 0.0;
        int avgSoc = activeCount > 0 ? (int) Math.round((double) socSum / activeCount) : 0;
        double sumTBat = activeCount > 0 ? maxTempBat : 0.0;
        double sumTMos = activeCount > 0 ? maxTempMos : 0.0;

        sb.append("\"summary\":{");
        sb.append("\"voltage\":").append(String.format(Locale.US, "%.2f", avgV)).append(",");
        sb.append("\"current\":").append(String.format(Locale.US, "%.2f", totalI)).append(",");
        sb.append("\"power\":").append(String.format(Locale.US, "%.0f", totalP)).append(",");
        sb.append("\"soc\":").append(avgSoc).append(",");
        sb.append("\"delta\":").append(maxDelta).append(",");
        sb.append("\"tempBat\":").append(String.format(Locale.US, "%.1f", sumTBat)).append(",");
        sb.append("\"tempMos\":").append(String.format(Locale.US, "%.1f", sumTMos)).append(",");
        sb.append("\"totalVoltage\":").append(String.format(Locale.US, "%.2f", avgV)).append(",");
        sb.append("\"totalCurrent\":").append(String.format(Locale.US, "%.2f", totalI)).append(",");
        sb.append("\"totalPower\":").append(String.format(Locale.US, "%.0f", totalP)).append(",");
        sb.append("\"avgSoc\":").append(avgSoc).append(",");
        sb.append("\"maxDeltaMv\":").append(maxDelta).append(",");
        sb.append("\"activeBanks\":").append(activeCount);
        sb.append("},\"history\":");
        appendHistoryJson(sb, summaryHistory);

        sb.append("}");
        return sb.toString();
    }

    public String getDebugText() {
        StringBuilder sb = new StringBuilder();
        sb.append("=== JK ESS SERVER BLE DIAGNOSTICS (JK02: 0x97 -> 0x96 STREAM) ===\n\n");
        for (int i = 0; i < 4; i++) {
            sb.append(banks[i].getDebugInfo()).append("\n");
        }
        return sb.toString();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    // Generator komend JK02 (20 bajtów, ostatni bajt = suma CRC)
    public static byte[] buildQueryCommand(byte cmdType) {
        byte[] cmd = new byte[20];
        cmd[0] = (byte) 0xAA;
        cmd[1] = (byte) 0x55;
        cmd[2] = (byte) 0x90;
        cmd[3] = (byte) 0xEB;
        cmd[4] = cmdType;
        int sum = 0;
        for (int i = 0; i < 19; i++) {
            sum += (cmd[i] & 0xFF);
        }
        cmd[19] = (byte) (sum & 0xFF);
        return cmd;
    }

    private static int getUInt16LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static short getInt16LE(byte[] b, int off) {
        return (short) ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8));
    }

    private static long getUInt32LE(byte[] b, int off) {
        return ((long) (b[off] & 0xFF)) |
               ((long) (b[off + 1] & 0xFF) << 8) |
               ((long) (b[off + 2] & 0xFF) << 16) |
               ((long) (b[off + 3] & 0xFF) << 24);
    }

    private static int getInt32LE(byte[] b, int off) {
        return (b[off] & 0xFF) |
               ((b[off + 1] & 0xFF) << 8) |
               ((b[off + 2] & 0xFF) << 16) |
               ((b[off + 3] & 0xFF) << 24);
    }

    private class BankConnection {
        private final int bankIndex;
        private String macAddress = "";
        private BluetoothGatt gatt;
        private BluetoothGattCharacteristic notifyChar;
        private final BankData bankData;
        private final Deque<HistoryPoint> bankHistory = new ArrayDeque<>();

        private volatile boolean isConnected = false;
        private volatile boolean gattReady = false;
        private volatile boolean hasReceived03 = false;
        private volatile boolean hasSent96 = false;
        private volatile long lastCommandTime = 0;
        private volatile long lastFrame02Time = 0;
        private volatile byte lastSentCommand = 0;

        private final byte[] frameBuffer = new byte[2048];
        private int frameBufferLen = 0;

        private int countFrame01 = 0;
        private int countFrame02 = 0;
        private int countFrame03 = 0;
        private int countOtherFrames = 0;
        private int countCrcErrors = 0;
        private long totalRxBytes = 0;
        private String lastWriteResult = "NONE";

        private final byte[] lastFrame01 = new byte[300];
        private final byte[] lastFrame02 = new byte[300];
        private final byte[] lastFrame03 = new byte[300];

        private final Runnable watchdogRunnable = new Runnable() {
            @Override
            public void run() {
                if (isConnected && gattReady) {
                    checkAndSendCommand();
                }
                mainHandler.postDelayed(this, 1500);
            }
        };

        public BankConnection(int bankIndex) {
            this.bankIndex = bankIndex;
            this.bankData = new BankData(bankIndex);
        }

        public void setMacAddress(String mac) {
            this.macAddress = mac;
            this.bankData.macAddress = mac;
        }

        public BankData getData() {
            return bankData;
        }

        public Deque<HistoryPoint> getHistory() {
            return bankHistory;
        }

        public void addHistoryPoint(double p, double c) {
            synchronized (bankHistory) {
                bankHistory.addLast(new HistoryPoint(p, c));
                while (bankHistory.size() > MAX_HISTORY_POINTS) {
                    bankHistory.removeFirst();
                }
            }
        }

        public void clearHistory() {
            synchronized (bankHistory) {
                bankHistory.clear();
            }
        }

        public synchronized void connect() {
            if (bluetoothAdapter == null || macAddress.isEmpty()) return;
            disconnect();

            bankData.status = "CONNECTING";
            Log.d(TAG, "Bank " + (bankIndex + 1) + " connecting to " + macAddress);

            try {
                BluetoothDevice device = bluetoothAdapter.getRemoteDevice(macAddress);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
                } else {
                    gatt = device.connectGatt(context, false, gattCallback);
                }
            } catch (Exception e) {
                Log.e(TAG, "Bank " + (bankIndex + 1) + " connect error: " + e.getMessage());
                scheduleReconnect(5000);
            }
        }

        public synchronized void disconnect() {
            mainHandler.removeCallbacks(watchdogRunnable);
            isConnected = false;
            gattReady = false;
            hasReceived03 = false;
            hasSent96 = false;
            lastCommandTime = 0;
            lastFrame02Time = 0;
            notifyChar = null;
            frameBufferLen = 0;

            if (gatt != null) {
                try {
                    gatt.disconnect();
                    gatt.close();
                } catch (Exception ignored) {}
                gatt = null;
            }
            bankData.status = "DISCONNECTED";
        }

        private void scheduleReconnect(long delayMs) {
            mainHandler.postDelayed(() -> {
                if (!isConnected && !macAddress.isEmpty()) {
                    connect();
                }
            }, delayMs);
        }

        private void enableNotifications(BluetoothGatt g) {
            if (g == null) return;
            BluetoothGattService service = g.getService(SERVICE_UUID);
            if (service == null) {
                Log.e(TAG, "Bank " + (bankIndex + 1) + " Service FFE0 not found!");
                return;
            }
            notifyChar = service.getCharacteristic(CHAR_UUID);
            if (notifyChar == null) {
                Log.e(TAG, "Bank " + (bankIndex + 1) + " Char FFE1 not found!");
                return;
            }

            g.setCharacteristicNotification(notifyChar, true);
            BluetoothGattDescriptor descriptor = notifyChar.getDescriptor(CCCD_UUID);
            if (descriptor != null) {
                boolean writeOk;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    int res = g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    writeOk = (res == BluetoothStatusCodes.SUCCESS);
                } else {
                    descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    writeOk = g.writeDescriptor(descriptor);
                }

                if (!writeOk) {
                    Log.w(TAG, "Bank " + (bankIndex + 1) + " writeDescriptor busy, retrying in 350ms");
                    mainHandler.postDelayed(() -> enableNotifications(g), 350);
                }
            }

            mainHandler.postDelayed(() -> {
                if (isConnected && !gattReady) {
                    Log.i(TAG, "Bank " + (bankIndex + 1) + " Auto-ready fallback activated");
                    gattReady = true;
                    startWatchdog();
                }
            }, 1200);
        }

        private void startWatchdog() {
            mainHandler.removeCallbacks(watchdogRunnable);
            long startOffset = (bankIndex * 350L) + 200L;
            mainHandler.postDelayed(watchdogRunnable, startOffset);
        }

        private void checkAndSendCommand() {
            long now = System.currentTimeMillis();

            if (!hasReceived03) {
                if (now - lastCommandTime >= 3500) {
                    writeCommand(CMD_DEVICE_INFO);
                }
            } else if (!hasSent96) {
                hasSent96 = true;
                writeCommand(CMD_CELL_INFO);
            } else if (now - lastFrame02Time >= 4500 && now - lastCommandTime >= 3500) {
                writeCommand(CMD_CELL_INFO);
            }
        }

        private void writeCommand(byte cmd) {
            if (gatt == null || notifyChar == null || !gattReady) return;

            lastSentCommand = cmd;
            lastCommandTime = System.currentTimeMillis();
            byte[] packet = buildQueryCommand(cmd);

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    int res = gatt.writeCharacteristic(notifyChar, packet, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                    lastWriteResult = "API33_RES_" + res;
                } else {
                    notifyChar.setValue(packet);
                    notifyChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                    boolean ok = gatt.writeCharacteristic(notifyChar);
                    lastWriteResult = ok ? "LEGACY_OK" : "LEGACY_FAIL";
                }
            } catch (Exception e) {
                lastWriteResult = "ERR_" + e.getMessage();
            }
        }

        private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    isConnected = true;
                    gattReady = false;
                    hasReceived03 = false;
                    hasSent96 = false;
                    lastCommandTime = 0;
                    lastFrame02Time = 0;
                    frameBufferLen = 0;
                    bankData.status = "CONNECTED";
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    isConnected = false;
                    gattReady = false;
                    bankData.status = "DISCONNECTED";
                    scheduleReconnect(3000);
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    enableNotifications(g);
                }
            }

            @Override
            public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    gattReady = true;
                    startWatchdog();
                }
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
                byte[] data = ch.getValue();
                if (data != null && data.length > 0) {
                    onDataReceived(data);
                }
            }

            public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
                if (value != null && value.length > 0) {
                    onDataReceived(value);
                }
            }
        };

        private synchronized void onDataReceived(byte[] chunk) {
            totalRxBytes += chunk.length;

            if (frameBufferLen + chunk.length > frameBuffer.length) {
                if (frameBufferLen > 300) {
                    System.arraycopy(frameBuffer, frameBufferLen - 300, frameBuffer, 0, 300);
                    frameBufferLen = 300;
                } else {
                    frameBufferLen = 0;
                }
            }

            System.arraycopy(chunk, 0, frameBuffer, frameBufferLen, chunk.length);
            frameBufferLen += chunk.length;

            while (frameBufferLen >= 4) {
                int headerIdx = -1;
                for (int i = 0; i <= frameBufferLen - 4; i++) {
                    if ((frameBuffer[i] & 0xFF) == 0x55 &&
                        (frameBuffer[i + 1] & 0xFF) == 0xAA &&
                        (frameBuffer[i + 2] & 0xFF) == 0xEB &&
                        (frameBuffer[i + 3] & 0xFF) == 0x90) {
                        headerIdx = i;
                        break;
                    }
                }

                if (headerIdx == -1) {
                    int keep = Math.min(3, frameBufferLen);
                    System.arraycopy(frameBuffer, frameBufferLen - keep, frameBuffer, 0, keep);
                    frameBufferLen = keep;
                    break;
                }

                if (headerIdx > 0) {
                    System.arraycopy(frameBuffer, headerIdx, frameBuffer, 0, frameBufferLen - headerIdx);
                    frameBufferLen -= headerIdx;
                }

                if (frameBufferLen < 5) {
                    break;
                }

                int frameType = frameBuffer[4] & 0xFF;
                if (frameType != 0x01 && frameType != 0x02 && frameType != 0x03) {
                    countOtherFrames++;
                    System.arraycopy(frameBuffer, 4, frameBuffer, 0, frameBufferLen - 4);
                    frameBufferLen -= 4;
                    continue;
                }

                if (frameBufferLen < 300) {
                    break;
                }

                int calcCrc = 0;
                for (int i = 0; i < 299; i++) {
                    calcCrc += (frameBuffer[i] & 0xFF);
                }
                calcCrc &= 0xFF;
                int frameCrc = frameBuffer[299] & 0xFF;

                if (calcCrc != frameCrc) {
                    countCrcErrors++;
                    System.arraycopy(frameBuffer, 4, frameBuffer, 0, frameBufferLen - 4);
                    frameBufferLen -= 4;
                    continue;
                }

                byte[] fullFrame = new byte[300];
                System.arraycopy(frameBuffer, 0, fullFrame, 0, 300);

                System.arraycopy(frameBuffer, 300, frameBuffer, 0, frameBufferLen - 300);
                frameBufferLen -= 300;

                process300ByteFrame(fullFrame);
            }
        }

        private void process300ByteFrame(byte[] frame) {
            int frameType = frame[4] & 0xFF;

            if (frameType == 0x02) {
                countFrame02++;
                lastFrame02Time = System.currentTimeMillis();
                System.arraycopy(frame, 0, lastFrame02, 0, 300);
                parseTelemetryFrame02(frame);

            } else if (frameType == 0x03) {
                countFrame03++;
                System.arraycopy(frame, 0, lastFrame03, 0, 300);
                parseDeviceInfoFrame03(frame);

                if (!hasReceived03) {
                    hasReceived03 = true;
                    mainHandler.postDelayed(() -> {
                        if (isConnected && gattReady && !hasSent96) {
                            hasSent96 = true;
                            writeCommand(CMD_CELL_INFO);
                        }
                    }, 400);
                }

            } else if (frameType == 0x01) {
                countFrame01++;
                System.arraycopy(frame, 0, lastFrame01, 0, 300);
            }
        }

        private void parseTelemetryFrame02(byte[] frame) {
            double sumVolts = 0.0;
            int validCells = 0;
            int minMv = 99999;
            int maxMv = 0;

            for (int i = 0; i < 16; i++) {
                int mv = getUInt16LE(frame, 6 + (i * 2));
                if (mv >= 1000 && mv <= 5000) {
                    double v = mv / 1000.0;
                    bankData.cellVoltages[i] = v;
                    sumVolts += v;
                    validCells++;
                    if (mv < minMv) minMv = mv;
                    if (mv > maxMv) maxMv = mv;
                } else {
                    bankData.cellVoltages[i] = 0.0;
                }
            }

            bankData.cellCount = validCells > 0 ? validCells : 16;
            bankData.deltaMv = (validCells > 0 && maxMv >= minMv) ? (maxMv - minMv) : 0;

            long v32Mv = getUInt32LE(frame, 150);
            long v24Mv = getUInt32LE(frame, 118);
            double sumMv = sumVolts * 1000.0;

            int off = 32;
            if (sumMv > 5000) {
                boolean match32 = Math.abs(v32Mv - sumMv) < 3000;
                boolean match24 = Math.abs(v24Mv - sumMv) < 3000;
                if (match32) {
                    off = 32;
                } else if (match24) {
                    off = 0;
                }
            }
            bankData.protocol = (off == 32) ? "JK02_32S" : "JK02_24S";

            long packMv = getUInt32LE(frame, 118 + off);
            if (packMv >= 10000 && packMv <= 120000) {
                bankData.voltage = Math.round((packMv / 1000.0) * 100.0) / 100.0;
            } else {
                bankData.voltage = Math.round(sumVolts * 100.0) / 100.0;
            }

            int rawCurrentMa = getInt32LE(frame, 126 + off);
            double currentA = rawCurrentMa / 1000.0;
            bankData.current = Math.round(currentA * 100.0) / 100.0;

            bankData.power = Math.round(bankData.voltage * bankData.current);

            short rawMos = getInt16LE(frame, 112 + off);
            short rawT1  = getInt16LE(frame, 130 + off);
            short rawT2  = getInt16LE(frame, 132 + off);

            if (rawMos > -400 && rawMos < 1200) {
                bankData.tempMos = Math.round(rawMos) / 10.0;
            }

            boolean t1Valid = (rawT1 > -400 && rawT1 < 1200 && rawT1 != 0);
            boolean t2Valid = (rawT2 > -400 && rawT2 < 1200 && rawT2 != 0);
            if (t1Valid && t2Valid) {
                bankData.tempBattery = Math.max(rawT1, rawT2) / 10.0;
            } else if (t1Valid) {
                bankData.tempBattery = rawT1 / 10.0;
            } else if (t2Valid) {
                bankData.tempBattery = rawT2 / 10.0;
            } else if (rawT1 == 0 && rawT2 == 0) {
                bankData.tempBattery = 0.0;
            }

            int soc = frame[141 + off] & 0xFF;
            if (soc <= 100) {
                bankData.soc = soc;
            }

            bankData.lastUpdated = System.currentTimeMillis();
            bankData.status = "ACTIVE";
        }

        private void parseDeviceInfoFrame03(byte[] frame) {
            try {
                String model = extractAscii(frame, 6, 16);
                if (!model.isEmpty()) bankData.model = model;

                String hw = extractAscii(frame, 22, 8);
                if (!hw.isEmpty()) bankData.hwVersion = hw;

                String sw = extractAscii(frame, 30, 8);
                if (!sw.isEmpty()) bankData.swVersion = sw;

                String name = extractAscii(frame, 46, 16);
                if (!name.isEmpty()) bankData.name = name;
            } catch (Exception ignored) {}
        }

        private String extractAscii(byte[] data, int offset, int maxLen) {
            int end = offset;
            while (end < offset + maxLen && end < data.length && data[end] != 0 && data[end] >= 32 && data[end] <= 126) {
                end++;
            }
            if (end > offset) {
                return new String(data, offset, end - offset, StandardCharsets.US_ASCII).trim();
            }
            return "";
        }

        public String getDebugInfo() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("=== BANK %d (%s) ===\n", bankIndex + 1, bankData.name.isEmpty() ? macAddress : bankData.name));
            sb.append(String.format("Status: %s | MAC: %s | Model: %s (HW:%s SW:%s) | Proto: %s\n",
                    bankData.status, macAddress, bankData.model, bankData.hwVersion, bankData.swVersion, bankData.protocol));
            sb.append(String.format("GATT Ready: %b | Last Write: %s | Last Sent: 0x%02X | rxBytes: %d\n",
                    gattReady, lastWriteResult, lastSentCommand, totalRxBytes));
            sb.append(String.format("Frames: [0x01]=%d [0x02]=%d [0x03]=%d [other]=%d [crcErr]=%d\n",
                    countFrame01, countFrame02, countFrame03, countOtherFrames, countCrcErrors));
            sb.append(String.format(Locale.US, "V=%.2fV I=%.2fA P=%.0fW SOC=%d%% delta=%dmV tBat=%.1fC tMos=%.1fC\n",
                    bankData.voltage, bankData.current, bankData.power, bankData.soc, bankData.deltaMv, bankData.tempBattery, bankData.tempMos));

            if (countFrame02 > 0) {
                sb.append("Cells: ");
                for (int c = 0; c < 16; c++) {
                    sb.append(String.format(Locale.US, "%.3f ", bankData.cellVoltages[c]));
                }
                sb.append("\n--- OSTATNIA RAMKA 0x02 (TELEMETRIA - HEX) ---\n");
                sb.append(formatHexDump(lastFrame02));
            } else if (countFrame01 > 0) {
                sb.append("--- OSTATNIA RAMKA 0x01 (USTAWIENIA - HEX) ---\n");
                sb.append(formatHexDump(lastFrame01));
            } else if (countFrame03 > 0) {
                sb.append("--- OSTATNIA RAMKA 0x03 (DANE URZĄDZENIA - HEX) ---\n");
                sb.append(formatHexDump(lastFrame03));
            }
            return sb.toString();
        }

        private String formatHexDump(byte[] data) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < data.length; i += 16) {
                sb.append(String.format("%03d: ", i));
                for (int j = 0; j < 16 && (i + j) < data.length; j++) {
                    sb.append(String.format("%02X ", data[i + j]));
                }
                sb.append("\n");
            }
            return sb.toString();
        }
    }
}
