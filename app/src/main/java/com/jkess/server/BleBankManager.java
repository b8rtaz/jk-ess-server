package com.jkess.server;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

@SuppressLint("MissingPermission")
public class BleBankManager {
    private static final String TAG = "BleBankManager";

    // UUIDs JK BMS BLE
    public static final UUID SERVICE_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    public static final UUID CHAR_UUID    = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    public static final UUID CCCD_UUID    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Kandydaci komend telemetrii do autodetekcji (JK02 seria PB)
    private static final byte[] TELEMETRY_CANDIDATE_CMDS = new byte[] {
            (byte) 0x98, // Główny kandydat telemetrii JK-PB
            (byte) 0x92, // Alternatywny kod JK02
            (byte) 0x91, 
            (byte) 0x93, 
            (byte) 0x94, 
            (byte) 0x90, 
            (byte) 0x02, 
            (byte) 0x99
    };

    // Globalnie zablokowany kod komendy po udanym rozpoznaniu ramki 0x02
    private static volatile Byte globalLockedTelemetryCmd = null;

    private final Context context;
    private final BluetoothAdapter bluetoothAdapter;
    private final BankConnection[] banks = new BankConnection[4];
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public BleBankManager(Context context, BluetoothAdapter adapter) {
        this.context = context.getApplicationContext();
        this.bluetoothAdapter = adapter;
        for (int i = 0; i < 4; i++) {
            banks[i] = new BankConnection(i);
        }
    }

    public void startBank(int bankIndex, String macAddress) {
        if (bankIndex < 0 || bankIndex >= 4) return;
        if (macAddress == null || macAddress.trim().isEmpty()) return;

        // Kaskadowe uruchamianie połączeń co 400ms aby nie zablokować stosu Bluetooth
        long startDelay = bankIndex * 400L;
        mainHandler.postDelayed(() -> {
            banks[bankIndex].setMacAddress(macAddress.trim());
            banks[bankIndex].connect();
        }, startDelay);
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

    public String getDebugReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("=== JK ESS SERVER BLE DIAGNOSTICS ===\n");
        sb.append("Global Locked Telemetry Cmd: ")
          .append(globalLockedTelemetryCmd != null ? String.format("0x%02X", globalLockedTelemetryCmd) : "AUTO-PROBING")
          .append("\n\n");

        for (int i = 0; i < 4; i++) {
            sb.append(banks[i].getDebugInfo()).append("\n");
        }
        return sb.toString();
    }

    // Dynamiczny generator komend zapytania JK02 z obliczeniem sumy kontrolnej CRC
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

    private class BankConnection {
        private final int bankIndex;
        private String macAddress = "";
        private BluetoothGatt gatt;
        private BluetoothGattCharacteristic notifyChar;
        private final BankData bankData;

        private boolean isConnecting = false;
        private boolean isConnected = false;
        private boolean gattReady = false;
        private boolean isDeviceQueried = false;

        private int candidateIndex = 0;
        private byte lastSentCommand = (byte) 0x97;

        private final byte[] frameBuffer = new byte[1024];
        private int frameBufferLen = 0;

        // Liczniki odebranych ramek
        private int countFrame01 = 0;
        private int countFrame02 = 0;
        private int countFrame03 = 0;
        private int countOtherFrames = 0;
        private String lastWriteResult = "NONE";

        private final byte[] lastFrame01 = new byte[300];
        private final byte[] lastFrame02 = new byte[300];
        private final byte[] lastFrame03 = new byte[300];

        private final Runnable pollRunnable = new Runnable() {
            @Override
            public void run() {
                if (isConnected && gattReady) {
                    sendNextPoll();
                }
                // Cykl odpytywania co 2000 ms
                mainHandler.postDelayed(this, 2000);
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

        public synchronized void connect() {
            if (bluetoothAdapter == null || macAddress.isEmpty()) return;
            disconnect();

            isConnecting = true;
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
            mainHandler.removeCallbacks(pollRunnable);
            isConnected = false;
            isConnecting = false;
            gattReady = false;
            isDeviceQueried = false;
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
                boolean writeOk = false;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    int res = g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    writeOk = (res == BluetoothStatusCodes.SUCCESS);
                } else {
                    descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    writeOk = g.writeDescriptor(descriptor);
                }

                if (!writeOk) {
                    Log.w(TAG, "Bank " + (bankIndex + 1) + " writeDescriptor returned false, retrying in 300ms");
                    mainHandler.postDelayed(() -> enableNotifications(g), 300);
                }
            }

            // Safety timeout: jeśli onDescriptorWrite nie dotrze, odblokuj odpytywanie po 1.2s
            mainHandler.postDelayed(() -> {
                if (isConnected && !gattReady) {
                    Log.i(TAG, "Bank " + (bankIndex + 1) + " Auto-ready timeout fallback activated");
                    gattReady = true;
                    startPollingLoop();
                }
            }, 1200);
        }

        private void startPollingLoop() {
            mainHandler.removeCallbacks(pollRunnable);
            // Przesunięcie fazowe odpytywania o 500ms między bankami
            long startOffset = (bankIndex * 500L) + 200L;
            mainHandler.postDelayed(pollRunnable, startOffset);
        }

        private void sendNextPoll() {
            if (gatt == null || notifyChar == null || !gattReady) return;

            byte cmdToSend;
            if (!isDeviceQueried) {
                // Krok 1: Jednorazowe pobranie nazwy i modelu (0x97 -> ramka 0x03)
                cmdToSend = (byte) 0x97;
                isDeviceQueried = true;
            } else if (globalLockedTelemetryCmd != null) {
                // Krok 2A: Użyj globalnie zablokowanego kodu telemetrii
                cmdToSend = globalLockedTelemetryCmd;
            } else {
                // Krok 2B: Przetestuj kolejnego kandydata telemetrii
                cmdToSend = TELEMETRY_CANDIDATE_CMDS[candidateIndex % TELEMETRY_CANDIDATE_CMDS.length];
                candidateIndex++;
            }

            lastSentCommand = cmdToSend;
            byte[] packet = buildQueryCommand(cmdToSend);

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
                    isConnecting = false;
                    gattReady = false;
                    isDeviceQueried = false;
                    bankData.status = "CONNECTED";
                    Log.d(TAG, "Bank " + (bankIndex + 1) + " connected. Discovering services...");
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    isConnected = false;
                    isConnecting = false;
                    gattReady = false;
                    bankData.status = "DISCONNECTED";
                    Log.w(TAG, "Bank " + (bankIndex + 1) + " disconnected. Scheduling reconnect...");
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
                    Log.d(TAG, "Bank " + (bankIndex + 1) + " Notifications enabled successfully.");
                    gattReady = true;
                    startPollingLoop();
                }
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
                byte[] data = ch.getValue();
                if (data != null && data.length > 0) {
                    onDataReceived(data);
                }
            }

            // Android 13+
            public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
                if (value != null && value.length > 0) {
                    onDataReceived(value);
                }
            }
        };

        private synchronized void onDataReceived(byte[] chunk) {
            if (frameBufferLen + chunk.length > frameBuffer.length) {
                frameBufferLen = 0;
            }

            System.arraycopy(chunk, 0, frameBuffer, frameBufferLen, chunk.length);
            frameBufferLen += chunk.length;

            // Szukaj nagłówka ramki odpowiedzi: 55 AA EB 90
            while (frameBufferLen >= 300) {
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
                    frameBufferLen = 0;
                    break;
                }

                if (headerIdx > 0) {
                    System.arraycopy(frameBuffer, headerIdx, frameBuffer, 0, frameBufferLen - headerIdx);
                    frameBufferLen -= headerIdx;
                }

                if (frameBufferLen < 300) {
                    break; // Poczekaj na resztę pakietu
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
                // === RAMKA 0x02: TELEMETRIA OGNIW, PRĄD, NAPIĘCIE, SOC, TEMPERATURY ===
                countFrame02++;
                System.arraycopy(frame, 0, lastFrame02, 0, 300);

                // Zablokuj komendę sukcesu dla wszystkich banków
                if (globalLockedTelemetryCmd == null) {
                    globalLockedTelemetryCmd = lastSentCommand;
                    Log.i(TAG, "Bank " + (bankIndex + 1) + " SUCCESS! Locked telemetry command to 0x" +
                            String.format("%02X", globalLockedTelemetryCmd));
                }

                parseTelemetryFrame02(frame);

            } else if (frameType == 0x03) {
                // === RAMKA 0x03: INFORMACJE O URZĄDZENIU (NAZWA, MODEL) ===
                countFrame03++;
                System.arraycopy(frame, 0, lastFrame03, 0, 300);
                parseDeviceInfoFrame03(frame);

            } else if (frameType == 0x01) {
                // === RAMKA 0x01: PROGI ZABEZPIECZEŃ / USTAWIENIA ===
                countFrame01++;
                System.arraycopy(frame, 0, lastFrame01, 0, 300);

            } else {
                countOtherFrames++;
            }
        }

        private void parseTelemetryFrame02(byte[] frame) {
            // 1. Napięcia ogniw 1..16 (od bajtu 6, po 2 bajty na ogniwo, uint16 mV Little Endian)
            double sumVolts = 0.0;
            int validCells = 0;
            int minMv = 99999;
            int maxMv = 0;

            for (int i = 0; i < 16; i++) {
                int offset = 6 + (i * 2);
                int mv = (frame[offset] & 0xFF) | ((frame[offset + 1] & 0xFF) << 8);

                // Fallback Big Endian jeśli wartości wychodzą poza zakres 1.0V - 5.0V
                if (mv < 1000 || mv > 5000) {
                    int mvBe = ((frame[offset] & 0xFF) << 8) | (frame[offset + 1] & 0xFF);
                    if (mvBe >= 2000 && mvBe <= 4500) {
                        mv = mvBe;
                    }
                }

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
            bankData.voltage = Math.round(sumVolts * 100.0) / 100.0;
            bankData.deltaMv = (maxMv >= minMv && minMv > 0) ? (maxMv - minMv) : 0;

            // 2. Prąd (Bajty 126..129, int32 Little Endian)
            int rawCurrent = (frame[126] & 0xFF) |
                    ((frame[127] & 0xFF) << 8) |
                    ((frame[128] & 0xFF) << 16) |
                    ((frame[129] & 0xFF) << 24);

            double currentA = (Math.abs(rawCurrent) > 50000) ? (rawCurrent / 1000.0) : (rawCurrent / 100.0);
            bankData.current = Math.round(currentA * 10.0) / 10.0;
            bankData.power = Math.round(bankData.voltage * bankData.current);

            // 3. Temperatury (int16 Little Endian, 0.1 °C)
            short rawMos = (short) ((frame[130] & 0xFF) | ((frame[131] & 0xFF) << 8));
            short rawT1  = (short) ((frame[132] & 0xFF) | ((frame[133] & 0xFF) << 8));
            short rawT2  = (short) ((frame[134] & 0xFF) | ((frame[135] & 0xFF) << 8));

            bankData.tempMos = (rawMos > -400 && rawMos < 1200) ? (rawMos / 10.0) : 0.0;
            bankData.tempBattery = (rawT1 > -400 && rawT1 < 1200) ? (rawT1 / 10.0) : 0.0;

            // 4. SOC (Bajt 141, uint8 0..100%)
            int soc = frame[141] & 0xFF;
            bankData.soc = Math.min(soc, 100);

            bankData.lastUpdated = System.currentTimeMillis();
            bankData.status = "ACTIVE";
        }

        private void parseDeviceInfoFrame03(byte[] frame) {
            try {
                // Model urządzenia (od bajtu 6, do 16 znaków ASCII)
                String model = extractAscii(frame, 6, 16);
                if (!model.isEmpty()) {
                    bankData.model = model;
                }

                // Nazwa własna akumulatora (od bajtu 48, do 16 znaków ASCII)
                String name = extractAscii(frame, 48, 16);
                if (name.isEmpty()) {
                    name = extractAscii(frame, 32, 20);
                }
                if (!name.isEmpty()) {
                    bankData.name = name;
                }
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
            sb.append(String.format("Status: %s | MAC: %s | Model: %s\n", bankData.status, macAddress, bankData.model));
            sb.append(String.format("GATT Ready: %b | Last Write: %s | Last Sent: 0x%02X\n", gattReady, lastWriteResult, lastSentCommand));
            sb.append(String.format("Frames: [0x01]=%d [0x02]=%d [0x03]=%d [other]=%d\n", countFrame01, countFrame02, countFrame03, countOtherFrames));
            sb.append(String.format("V=%.2f I=%.1f P=%.0f SOC=%d%% delta=%dmV tBat=%.1f tMos=%.1f\n",
                    bankData.voltage, bankData.current, bankData.power, bankData.soc, bankData.deltaMv, bankData.tempBattery, bankData.tempMos));

            if (countFrame02 > 0) {
                sb.append("--- OSTATNIA RAMKA 0x02 (TELEMETRIA - HEX) ---\n");
                sb.append(formatHexDump(lastFrame02));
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
