package com.limelight.binding.input;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.view.InputDevice;

import com.limelight.LimeLog;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;

/**
 * Gamepad rumble sent through the Bluetooth stack's HID host instead of the Android input stack.
 *
 * Vibrating an InputDevice goes through system_server's input service. Several TV firmwares
 * (MediaTek based Android TV 12-14, e.g. Philips, TCL, waipu.tv 4K) crash system_server in the
 * input reader/dispatcher while a game rumbles the pad, which restarts the whole TV. The Bluetooth
 * stack (com.android.bluetooth) can write an HID output report to a connected pad itself:
 * BluetoothHidHost.sendData() ends in the same L2CAP/GATT write the kernel's force-feedback path
 * uses, but never touches system_server. The class and its methods are hidden APIs, reached through
 * reflection after a hidden-API exemption; the caller only needs BLUETOOTH_CONNECT.
 *
 * Every failure collapses to "no rumble" for that pad.
 *
 * Ported from Moonlight TCL by pabragin (GPLv3): https://github.com/pabragin/moonlight-tcl
 * (app/src/main/java/com/limelight/binding/input/BluetoothHidRumble.java), trimmed to rumble only and
 * made to work on Android 12+.
 */
public final class BluetoothHidRumble {
    /** BluetoothProfile.HID_HOST; the constant itself is a hidden system API. */
    private static final int PROFILE_HID_HOST = 4;
    /** BluetoothHidHost.REPORT_TYPE_OUTPUT / REPORT_TYPE_FEATURE */
    private static final byte REPORT_TYPE_OUTPUT = 2;
    private static final byte REPORT_TYPE_FEATURE = 3;
    /** Pause after a prelude so the pad acts on it before the first rumble report. */
    private static final long PRELUDE_SETTLE_MS = 60;
    /** How long after open the profile proxy may still be binding before it counts as unavailable. */
    private static final long PROXY_GRACE_MS = 5000;

    private static final boolean HIDDEN_API_EXEMPTED;
    static {
        boolean ok = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                ok = HiddenApiBypass.addHiddenApiExemptions(
                        "Landroid/bluetooth/BluetoothHidHost;",
                        "Landroid/view/InputDevice;");
            } catch (Throwable t) {
                LimeLog.warning("Bluetooth HID rumble: hidden API exemption failed: " + t);
            }
        }
        else {
            // No hidden API restrictions before Android 9
            ok = true;
        }
        HIDDEN_API_EXEMPTED = ok;
    }

    /**
     * Builds the HID output reports (as the ASCII hex strings the stack expects) for one gamepad
     * family. Formats with a sequence counter get one instance per gamepad from reportFormatFor().
     * Motor levels are unsigned 16-bit (0..65535); low frequency = strong/left, high = weak/right.
     */
    public abstract static class ReportFormat {
        public abstract String name();

        public abstract String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor);

        /** Never send reports closer together than this: the radio and the pad's firmware set the pace. */
        public int minIntervalMs() {
            return 20;
        }

        /** Whether the pad has trigger motors this report can drive. */
        public boolean hasTriggerMotors() {
            return false;
        }

        /** Re-send a running level after this long without a change; 0 = the pad keeps rumbling on its own. */
        public int refreshIntervalMs() {
            return 0;
        }

        /** Feature report to GET once before the first rumble (0 = none); the reply is ignored. */
        public int preludeFeatureReportId() {
            return 0;
        }

        /** Output reports to send once before the first rumble, e.g. "enable vibration". */
        public List<String> preludeReports() {
            return Collections.emptyList();
        }
    }

    /**
     * Xbox Wireless Controller (Bluetooth, report protocol). Output report 0x03:
     * enable bits (BIT0 weak/right, BIT1 strong/left, BIT2 right trigger, BIT3 left trigger), then
     * left trigger, right trigger, strong, weak magnitudes 0..100, duration, start delay and loop count
     * (10 ms units). Same layout as the Linux hid-microsoft driver (xb1s_ff_report).
     */
    public static final ReportFormat XBOX_03 = new ReportFormat() {
        @Override
        public String name() {
            return "xbox-03";
        }

        @Override
        public String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor) {
            return buildXbox03(0x0F, scalePercent(leftTriggerMotor), scalePercent(rightTriggerMotor),
                    scalePercent(lowFreqMotor), scalePercent(highFreqMotor));
        }

        @Override
        public boolean hasTriggerMotors() {
            return true;
        }
    };

    public static String buildXbox03(int enable, int leftTrigger, int rightTrigger, int strong, int weak) {
        byte[] report = {
                0x03, (byte) enable,
                (byte) leftTrigger, (byte) rightTrigger, (byte) strong, (byte) weak,
                (byte) 0xFF, 0x00, (byte) 0xFF
        };
        return toHex(report);
    }

    /**
     * DualShock 4 over Bluetooth (Linux hid-playstation, SDL_hidapi_ps4). Output report 0x11, 78 bytes,
     * motors only, CRC32 over the 0xA2 HIDP header plus the first 74 bytes. Untested.
     */
    public static final class DualShock4Format extends ReportFormat {
        @Override
        public String name() {
            return "dualshock4-11";
        }

        @Override
        public String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor) {
            return buildDualShock4_11(scaleByte(lowFreqMotor), scaleByte(highFreqMotor));
        }
    }

    public static String buildDualShock4_11(int strong, int weak) {
        byte[] report = new byte[78];
        report[0] = 0x11;
        report[1] = (byte) 0xC4;
        report[3] = 0x01;
        report[6] = (byte) weak;
        report[7] = (byte) strong;
        appendSonyCrc(report);
        return toHex(report);
    }

    /**
     * DualSense / DualSense Edge over Bluetooth (Linux hid-playstation, SDL_hidapi_ps5). Output report
     * 0x31, 78 bytes, "compatible vibration", sequence number in the high nibble. Untested.
     */
    public static final class DualSenseFormat extends ReportFormat {
        private int seq;

        @Override
        public String name() {
            return "dualsense-31";
        }

        @Override
        public String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor) {
            String report = buildDualSense31(seq, scaleByte(lowFreqMotor), scaleByte(highFreqMotor));
            seq = (seq + 1) & 0xF;
            return report;
        }
    }

    public static String buildDualSense31(int seq, int strong, int weak) {
        byte[] report = new byte[78];
        report[0] = 0x31;
        report[1] = (byte) ((seq & 0xF) << 4);
        report[2] = 0x10;
        report[3] = 0x03;
        report[5] = (byte) weak;
        report[6] = (byte) strong;
        appendSonyCrc(report);
        return toHex(report);
    }

    /**
     * Nintendo Switch Pro Controller and Joy-Cons over Bluetooth (hid-nintendo, SDL_hidapi_switch).
     * Output report 0x10 with HD rumble data per motor; needs subcommand 0x48 "enable vibration" first,
     * reports at least 30 ms apart and a running level repeated every 50 ms. Untested.
     */
    public static final class SwitchFormat extends ReportFormat {
        private final boolean singleJoyCon;
        private int counter;

        public SwitchFormat(boolean singleJoyCon) {
            this.singleJoyCon = singleJoyCon;
        }

        @Override
        public String name() {
            return singleJoyCon ? "joycon-10" : "switch-10";
        }

        @Override
        public String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor) {
            int left = scaleSwitchAmp(lowFreqMotor), right = scaleSwitchAmp(highFreqMotor);
            if (singleJoyCon) {
                left = right = Math.max(left, right);
            }
            String report = buildSwitch10(counter, left, right);
            counter = (counter + 1) & 0xF;
            return report;
        }

        @Override
        public int minIntervalMs() {
            return 30;
        }

        @Override
        public int refreshIntervalMs() {
            return 50;
        }

        @Override
        public List<String> preludeReports() {
            String report = buildSwitchEnableVibration(counter);
            counter = (counter + 1) & 0xF;
            return Collections.singletonList(report);
        }
    }

    /** Amplitude steps of the kernel driver's table; index i encodes as high byte 2i, low word 0x40+i/2 (bit 15 for odd i). */
    private static final int[] SWITCH_AMP_STEPS = {
            0, 10, 12, 14, 17, 20, 24, 28, 33, 40, 47, 56, 67, 80, 95, 112, 117, 123, 128, 134, 140, 146, 152, 159,
            166, 173, 181, 189, 198, 206, 215, 225, 230, 235, 240, 245, 251, 256, 262, 268, 273, 279, 286, 292, 298,
            305, 311, 318, 325, 332, 340, 347, 355, 362, 370, 378, 387, 395, 404, 413, 422, 431, 440, 450, 460, 470,
            480, 491, 501, 512, 524, 535, 547, 559, 571, 584, 596, 609, 623, 636, 650, 665, 679, 694, 709, 725, 741,
            757, 773, 790, 808, 825, 843, 862, 881, 900, 920, 940, 960, 981, 1003
    };
    private static final int SWITCH_MAX_AMP = 1003;

    /** 0..65535 -> index into SWITCH_AMP_STEPS, the way hid-nintendo picks it (first step >= amplitude). */
    static int scaleSwitchAmp(short value) {
        int amp = (int) (((value & 0xFFFFL) * SWITCH_MAX_AMP) / 65535);
        if (amp <= 0) {
            return 0;
        }
        for (int i = 1; i < SWITCH_AMP_STEPS.length - 1; i++) {
            if (amp <= SWITCH_AMP_STEPS[i]) {
                return i;
            }
        }
        return SWITCH_AMP_STEPS.length - 1;
    }

    /** Four rumble bytes for one motor: 320 Hz high band (0x0001) and 160 Hz low band (0x40) at amplitude step i. */
    private static void encodeSwitchMotor(byte[] out, int offset, int ampIndex) {
        int ampHigh = ampIndex * 2;
        int ampLow = 0x40 + (ampIndex >> 1) + ((ampIndex & 1) != 0 ? 0x8000 : 0);
        out[offset] = 0x00;
        out[offset + 1] = (byte) (0x01 + ampHigh);
        out[offset + 2] = (byte) (0x40 + ((ampLow >> 8) & 0xFF));
        out[offset + 3] = (byte) (ampLow & 0xFF);
    }

    public static String buildSwitch10(int counter, int leftAmpIndex, int rightAmpIndex) {
        byte[] report = new byte[10];
        report[0] = 0x10;
        report[1] = (byte) (counter & 0xF);
        encodeSwitchMotor(report, 2, leftAmpIndex);
        encodeSwitchMotor(report, 6, rightAmpIndex);
        return toHex(report);
    }

    /** Output report 0x01 carrying subcommand 0x48 (enable vibration) with neutral rumble data. */
    public static String buildSwitchEnableVibration(int counter) {
        byte[] report = new byte[12];
        report[0] = 0x01;
        report[1] = (byte) (counter & 0xF);
        encodeSwitchMotor(report, 2, 0);
        encodeSwitchMotor(report, 6, 0);
        report[10] = 0x48;
        report[11] = 0x01;
        return toHex(report);
    }

    /**
     * 8BitDo pads in their own Bluetooth mode (SDL_hidapi_8bitdo). Output report 0x05: strong, weak,
     * left trigger, right trigger, 0..255 each. Older models need feature report 0x06 read first.
     */
    public static final class EightBitDoFormat extends ReportFormat {
        private final boolean enhancedModeFeature;

        public EightBitDoFormat(boolean enhancedModeFeature) {
            this.enhancedModeFeature = enhancedModeFeature;
        }

        @Override
        public String name() {
            return "8bitdo-05";
        }

        @Override
        public String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor) {
            return build8BitDo05(scaleByte(lowFreqMotor), scaleByte(highFreqMotor),
                    scaleByte(leftTriggerMotor), scaleByte(rightTriggerMotor));
        }

        @Override
        public boolean hasTriggerMotors() {
            return true;
        }

        @Override
        public int preludeFeatureReportId() {
            return enhancedModeFeature ? 0x06 : 0;
        }
    }

    public static String build8BitDo05(int strong, int weak, int leftTrigger, int rightTrigger) {
        byte[] report = {0x05, (byte) strong, (byte) weak, (byte) leftTrigger, (byte) rightTrigger};
        return toHex(report);
    }

    /** 8BitDo Ultimate 2.4G in D-mode over Bluetooth (2dc8:3012): A5 DB, strong, weak (0..255). */
    public static final ReportFormat EIGHT_BIT_DO_ULTIMATE_24G = new ReportFormat() {
        @Override
        public String name() {
            return "8bitdo-ultimate24g-a5db";
        }

        @Override
        public String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor) {
            byte[] report = {(byte) 0xA5, (byte) 0xDB,
                    (byte) scaleByte(lowFreqMotor), (byte) scaleByte(highFreqMotor)};
            return toHex(report);
        }
    };

    /** Amazon Luna Controller: the Xbox output report 0x03 without trigger motors. Untested. */
    public static final ReportFormat LUNA_03 = new ReportFormat() {
        @Override
        public String name() {
            return "luna-03";
        }

        @Override
        public String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor) {
            return buildXbox03(0x0F, 0, 0, scalePercent(lowFreqMotor), scalePercent(highFreqMotor));
        }
    };

    /** Google Stadia Controller (Bluetooth firmware): report 0x05, strong and weak as 16-bit LE. Untested. */
    public static final class StadiaFormat extends ReportFormat {
        @Override
        public String name() {
            return "stadia-05";
        }

        @Override
        public String build(short lowFreqMotor, short highFreqMotor, short leftTriggerMotor, short rightTriggerMotor) {
            return buildStadia05(lowFreqMotor & 0xFFFF, highFreqMotor & 0xFFFF);
        }
    }

    public static String buildStadia05(int strong, int weak) {
        byte[] report = {0x05, (byte) strong, (byte) (strong >> 8), (byte) weak, (byte) (weak >> 8)};
        return toHex(report);
    }

    /** Which report format a pad speaks, by USB/Bluetooth vendor and product ID; null = unknown pad. */
    public static ReportFormat reportFormatFor(int vendorId, int productId) {
        switch (vendorId) {
            case 0x045e: // Microsoft
                switch (productId) {
                    case 0x0b13: // Xbox Series X|S controller (1914), BLE
                    case 0x0b20: // Xbox One S controller (1708) with BLE firmware
                    case 0x0b22: // Xbox Elite Series 2 with BLE firmware
                    case 0x0b05: // Xbox Elite Series 2, classic Bluetooth
                    case 0x02fd: // Xbox One S controller (1708), classic Bluetooth
                    case 0x02e0: // 8BitDo SN30 Pro+ and friends in X-input mode
                        return XBOX_03;
                    default:
                        return null;
                }
            case 0x054c: // Sony
                switch (productId) {
                    case 0x05c4: // DualShock 4 (CUH-ZCT1)
                    case 0x09cc: // DualShock 4 v2 (CUH-ZCT2)
                        return new DualShock4Format();
                    case 0x0ce6: // DualSense
                    case 0x0df2: // DualSense Edge
                        return new DualSenseFormat();
                    default:
                        return null;
                }
            case 0x057e: // Nintendo
                switch (productId) {
                    case 0x2009: // Pro Controller (also 8BitDo and other pads in Switch mode)
                        return new SwitchFormat(false);
                    case 0x2006: // Joy-Con (L)
                    case 0x2007: // Joy-Con (R)
                        return new SwitchFormat(true);
                    default:
                        return null;
                }
            case 0x2dc8: // 8BitDo
                switch (productId) {
                    case 0x3012: // Ultimate 2.4G, D-mode Bluetooth
                        return EIGHT_BIT_DO_ULTIMATE_24G;
                    case 0x6000: // SF30 Pro
                    case 0x6100: // SF30 Pro, Bluetooth
                    case 0x6001: // SN30 Pro
                    case 0x6101: // SN30 Pro, Bluetooth
                    case 0x6003: // Pro 2
                    case 0x6006: // Pro 2, Bluetooth
                    case 0x6009: // Pro 3
                        return new EightBitDoFormat(true);
                    case 0x6012: // Ultimate 2 Wireless
                    case 0x202f: // Ultimate 3
                        return new EightBitDoFormat(false);
                    default:
                        return null;
                }
            case 0x1949: // Amazon, USB vendor ID
                switch (productId) {
                    case 0x0419: // Luna Controller
                    case 0x041a: // Luna Controller, later revision
                        return LUNA_03;
                    default:
                        return null;
                }
            case 0x0171: // Amazon, Bluetooth vendor ID
                return productId == 0x0419 ? LUNA_03 : null;
            case 0x18d1: // Google
                return productId == 0x9400 ? new StadiaFormat() : null; // Stadia Controller
            default:
                return null;
        }
    }

    /** 0..65535 (unsigned short) -> 0..100 */
    static int scalePercent(short value) {
        return ((value & 0xFFFF) * 100 + 32767) / 65535;
    }

    /** 0..65535 (unsigned short) -> 0..255 */
    static int scaleByte(short value) {
        return (value & 0xFFFF) >> 8;
    }

    /** Sony Bluetooth output reports end in a CRC32 over the 0xA2 HIDP header and the rest of the report. */
    private static void appendSonyCrc(byte[] report) {
        CRC32 crc = new CRC32();
        crc.update(0xA2);
        crc.update(report, 0, report.length - 4);
        long value = crc.getValue();
        int n = report.length - 4;
        report[n] = (byte) value;
        report[n + 1] = (byte) (value >> 8);
        report[n + 2] = (byte) (value >> 16);
        report[n + 3] = (byte) (value >> 24);
    }

    private static String toHex(byte[] data) {
        char[] digits = "0123456789ABCDEF".toCharArray();
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            out[i * 2] = digits[(data[i] >> 4) & 0xF];
            out[i * 2 + 1] = digits[data[i] & 0xF];
        }
        return new String(out);
    }

    /** The runtime permission this path needs (Nearby devices on Android 12+). */
    public static String requiredPermission() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? Manifest.permission.BLUETOOTH_CONNECT
                : Manifest.permission.BLUETOOTH;
    }

    public static boolean hasPermission(Context context) {
        return context.checkCallingOrSelfPermission(requiredPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Starts binding the HID host profile proxy. Returns null when the path cannot work at all (no
     * permission, no Bluetooth or Bluetooth off). Binding is asynchronous: check isReady() before sending.
     */
    public static BluetoothHidRumble openIfAvailable(Context context) {
        if (!hasPermission(context)) {
            return null;
        }
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager != null ? manager.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            return null;
        }
        BluetoothHidRumble rumble = new BluetoothHidRumble(adapter);
        try {
            if (!adapter.getProfileProxy(context.getApplicationContext(), rumble.listener, PROFILE_HID_HOST)) {
                return null;
            }
        } catch (Throwable t) {
            LimeLog.warning("Bluetooth HID rumble: getProfileProxy(HID_HOST) failed: " + t);
            return null;
        }
        return rumble;
    }

    private final BluetoothAdapter adapter;
    private final long openedAtMs = SystemClock.uptimeMillis();
    private volatile BluetoothProfile proxy;
    private volatile Method sendDataMethod;
    private volatile Method getReportMethod;
    private volatile String lastResolveMethod = "none";
    private volatile boolean closed;

    private final BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile connectedProxy) {
            if (closed) {
                try {
                    adapter.closeProfileProxy(PROFILE_HID_HOST, connectedProxy);
                } catch (Throwable ignored) {
                }
                return;
            }
            Class<?> cls = connectedProxy.getClass();
            sendDataMethod = findMethod(cls, "sendData", BluetoothDevice.class, String.class);
            getReportMethod = findMethod(cls, "getReport", BluetoothDevice.class, byte.class, byte.class, int.class);
            proxy = connectedProxy;
            if (sendDataMethod == null) {
                LimeLog.warning("Bluetooth HID rumble: " + cls.getName() + " has no reachable sendData()");
            }
            else {
                LimeLog.info("Bluetooth HID rumble: HID host proxy bound");
            }
        }

        @Override
        public void onServiceDisconnected(int profile) {
            proxy = null;
            sendDataMethod = null;
            getReportMethod = null;
        }
    };

    private BluetoothHidRumble(BluetoothAdapter adapter) {
        this.adapter = adapter;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            return cls.getMethod(name, params);
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                // Exemption did not take (or the method is not public): ask the bypass directly
                return HiddenApiBypass.getDeclaredMethod(cls, name, params);
            } catch (Throwable t) {
                LimeLog.info("Bluetooth HID rumble: " + cls.getName() + "." + name + " not found: " + t);
            }
        }
        return null;
    }

    /** Proxy bound and sendData() resolved. */
    public boolean isReady() {
        return proxy != null && sendDataMethod != null;
    }

    /** Not ready and past the binding grace period: the path is not going to work in this session. */
    public boolean isUnavailable() {
        return !isReady() && (closed || SystemClock.uptimeMillis() - openedAtMs > PROXY_GRACE_MS);
    }

    public boolean hiddenApiExempted() {
        return HIDDEN_API_EXEMPTED;
    }

    /** How the last resolve() found (or failed to find) the Bluetooth device; for diagnostics. */
    public String lastResolveMethod() {
        return lastResolveMethod;
    }

    /**
     * The Bluetooth device behind an InputDevice, or null for USB/internal devices and for pads that
     * cannot be told apart (two bonded pads with the same name and no address).
     */
    public BluetoothDevice resolve(InputDevice dev) {
        if (dev == null) {
            return null;
        }
        String address = null;
        try {
            // Hidden getter (Android 14+); missing on older releases, then the name match below is used
            Method getter = findMethod(InputDevice.class, "getBluetoothAddress");
            if (getter != null) {
                address = (String) getter.invoke(dev);
            }
        } catch (Throwable t) {
            Throwable cause = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            LimeLog.info("Bluetooth HID rumble: getBluetoothAddress failed: " + cause);
        }
        if (address != null) {
            try {
                lastResolveMethod = "InputDevice.getBluetoothAddress";
                return adapter.getRemoteDevice(address);
            } catch (IllegalArgumentException e) {
                lastResolveMethod = "bad address from InputDevice: " + address;
                return null;
            }
        }
        // Fallback: the one bonded peripheral with this name; with several bonded pads of the same
        // model, the one the HID host currently reports as connected
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            List<BluetoothDevice> connected = connectedHidDevices();
            BluetoothDevice match = null;
            BluetoothDevice connectedMatch = null;
            int matches = 0;
            int connectedMatches = 0;
            if (bonded != null) {
                for (BluetoothDevice candidate : bonded) {
                    if (!dev.getName().equals(candidate.getName())) {
                        continue;
                    }
                    BluetoothClass cls = candidate.getBluetoothClass();
                    if (cls != null && cls.getMajorDeviceClass() != BluetoothClass.Device.Major.PERIPHERAL) {
                        continue;
                    }
                    match = candidate;
                    matches++;
                    if (connected != null && connected.contains(candidate)) {
                        connectedMatch = candidate;
                        connectedMatches++;
                    }
                }
            }
            if (matches == 1) {
                lastResolveMethod = "bonded device with the same name";
                return match;
            }
            if (connectedMatches == 1) {
                lastResolveMethod = "the only connected pad with the same name (" + matches + " bonded)";
                return connectedMatch;
            }
            lastResolveMethod = matches == 0 ? "no bonded device with this name"
                    : "ambiguous name (" + matches + " bonded, " + connectedMatches + " connected)";
        } catch (Throwable t) {
            lastResolveMethod = "getBondedDevices failed: " + t;
        }
        return null;
    }

    /** Devices the HID host profile reports as connected, or null while the proxy is not bound. */
    private List<BluetoothDevice> connectedHidDevices() {
        BluetoothProfile p = proxy;
        if (p == null) {
            return null;
        }
        try {
            return p.getConnectedDevices();
        } catch (Throwable t) {
            LimeLog.info("Bluetooth HID rumble: getConnectedDevices failed: " + t);
            return null;
        }
    }

    /** DATA write of an output report (the path the kernel's force feedback takes). Blocking binder call. */
    public boolean send(BluetoothDevice device, String hexReport) {
        return invoke(sendDataMethod, device, hexReport);
    }

    /** GET_REPORT of a feature report; some pads (8BitDo) only care that the request happened. Blocking. */
    public boolean requestFeatureReport(BluetoothDevice device, int reportId) {
        return invoke(getReportMethod, device, REPORT_TYPE_FEATURE, (byte) reportId, 64);
    }

    /** One-time setup a pad family needs before its first rumble report. Blocking; call on the rumble thread. */
    public void runPrelude(BluetoothDevice device, ReportFormat format) {
        boolean sent = false;
        int feature = format.preludeFeatureReportId();
        if (feature != 0) {
            sent |= requestFeatureReport(device, feature);
        }
        for (String hex : format.preludeReports()) {
            sent |= send(device, hex);
        }
        if (sent) {
            LimeLog.info("Bluetooth HID rumble: prelude sent for " + format.name() + " to " + device.getAddress());
            SystemClock.sleep(PRELUDE_SETTLE_MS);
        }
    }

    private boolean invoke(Method method, BluetoothDevice device, Object... args) {
        BluetoothProfile p = proxy;
        if (method == null || p == null || device == null) {
            return false;
        }
        Object[] fullArgs = new Object[args.length + 1];
        fullArgs[0] = device;
        System.arraycopy(args, 0, fullArgs, 1, args.length);
        try {
            return Boolean.TRUE.equals(method.invoke(p, fullArgs));
        } catch (Throwable t) {
            Throwable cause = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            LimeLog.warning("Bluetooth HID rumble: " + method.getName() + " failed: " + cause);
            return false;
        }
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        BluetoothProfile p = proxy;
        proxy = null;
        sendDataMethod = null;
        getReportMethod = null;
        if (p != null) {
            try {
                adapter.closeProfileProxy(PROFILE_HID_HOST, p);
            } catch (Throwable ignored) {
            }
        }
    }
}
