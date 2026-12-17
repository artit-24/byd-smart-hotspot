package com.byd.smarthotspot.shell;

import android.os.Bundle;
import android.os.IBinder;
import android.os.ResultReceiver;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Executed via Local ADB shell (uid=2000) using app_process:
 *   CLASSPATH=<apk> app_process /system/bin com.byd.smarthotspot.shell.TetherRunner tether <iface>|untether <iface>|tetherinfo
 */
public class TetherRunner {

    private static final int TETHERING_WIFI_P2P = 3;

    public static void main(String[] args) {
        if (args.length == 0) {
            System.out.println("ERR: missing action");
            return;
        }
        String action = args[0].trim().toLowerCase();
        try {
            Object cm = getSystemInterface("connectivity", "android.net.IConnectivityManager$Stub");
            if ("tether".equals(action)) {
                if (args.length < 2) {
                    System.out.println("ERR: missing iface");
                    return;
                }
                String iface = args[1].trim();
                int code = invokeTetherIface(cm, iface, true);
                if (code == 0) {
                    System.out.println("OK: tethered " + iface);
                } else {
                    String p2pRes;
                    try {
                        p2pRes = invokeStartTetheringWithResult(cm, TETHERING_WIFI_P2P);
                    } catch (Throwable t) {
                        Throwable c = t.getCause() != null ? t.getCause() : t;
                        p2pRes = "ERR(" + c.getClass().getSimpleName() + ":" + c.getMessage() + ")";
                    }
                    System.out.println("tether(" + iface + ")=" + code + " | startTethering(3)=" + p2pRes);
                }
            } else if ("untether".equals(action)) {
                if (args.length < 2) {
                    System.out.println("ERR: missing iface");
                    return;
                }
                String iface = args[1].trim();
                int code = invokeTetherIface(cm, iface, false);
                try {
                    invokeStopTethering(cm, TETHERING_WIFI_P2P);
                } catch (Throwable ignored) {}
                System.out.println("OK: untether(" + iface + ")=" + code);
            } else if ("tetherinfo".equals(action)) {
                printStringArray(cm, "getTetherableIfaces");
                printStringArray(cm, "getTetheredIfaces");
                printStringArray(cm, "getTetherableWifiRegexs");
                printStringArray(cm, "getTetherableUsbRegexs");
                printStringArray(cm, "getTetherableBluetoothRegexs");
            } else {
                System.out.println("ERR: unknown action " + action);
            }
        } catch (Throwable t) {
            Throwable cause = (t.getCause() != null) ? t.getCause() : t;
            System.out.println("ERR: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    private static void printStringArray(Object cm, String methodName) {
        try {
            Method m = cm.getClass().getMethod(methodName);
            Object res = m.invoke(cm);
            if (res instanceof String[]) {
                System.out.println(methodName + "=" + Arrays.toString((String[]) res));
            } else {
                System.out.println(methodName + "=" + res);
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println(methodName + "=ERR(" + c.getClass().getSimpleName() + ")");
        }
    }

    private static int invokeTetherIface(Object cm, String iface, boolean enable) throws Exception {
        String methodName = enable ? "tether" : "untether";
        for (Method m : cm.getClass().getMethods()) {
            if (!methodName.equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            Object res;
            if (p.length == 2 && p[0] == String.class && p[1] == String.class) {
                res = m.invoke(cm, iface, "com.android.shell");
            } else if (p.length == 1 && p[0] == String.class) {
                res = m.invoke(cm, iface);
            } else {
                continue;
            }
            if (res instanceof Integer) return (Integer) res;
            return 0;
        }
        throw new NoSuchMethodException(methodName + "(String) not found");
    }

    private static Object getSystemInterface(String serviceName, String stubClassName) throws Exception {
        Class<?> smClass = Class.forName("android.os.ServiceManager");
        Method getService = smClass.getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, serviceName);
        if (binder == null) throw new IllegalStateException(serviceName + " binder is null");
        Class<?> stubClass = Class.forName(stubClassName);
        Method asInterface = stubClass.getMethod("asInterface", IBinder.class);
        return asInterface.invoke(null, binder);
    }

    private static String invokeStartTetheringWithResult(Object cm, int type) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger codeHolder = new AtomicInteger(-999);
        ResultReceiver receiver = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                codeHolder.set(resultCode);
                latch.countDown();
            }
        };
        boolean invoked = false;
        for (Method m : cm.getClass().getMethods()) {
            if (!"startTethering".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 4) {
                m.invoke(cm, type, receiver, false, "com.android.shell");
                invoked = true;
                break;
            } else if (p.length == 3) {
                m.invoke(cm, type, receiver, false);
                invoked = true;
                break;
            }
        }
        if (!invoked) return "NOT_FOUND";
        boolean got = latch.await(2500, TimeUnit.MILLISECONDS);
        if (!got) return "TIMEOUT";
        int rc = codeHolder.get();
        return (rc == 0) ? "OK(0)" : "CODE(" + rc + ")";
    }

    private static boolean invokeStopTethering(Object cm, int type) throws Exception {
        for (Method m : cm.getClass().getMethods()) {
            if (!"stopTethering".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2) {
                m.invoke(cm, type, "com.android.shell");
                return true;
            } else if (p.length == 1) {
                m.invoke(cm, type);
                return true;
            }
        }
        return false;
    }
}