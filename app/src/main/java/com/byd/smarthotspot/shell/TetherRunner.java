package com.byd.smarthotspot.shell;

import android.os.IBinder;
import android.os.ResultReceiver;
import java.lang.reflect.Method;

/**
 * Executed via Local ADB shell (uid=2000) using app_process:
 *   CLASSPATH=<apk> app_process /system/bin com.byd.smarthotspot.shell.TetherRunner start|stop
 *
 * On Android 10 (BYD DiLink 3.0), uid=2000 (shell) lacks root for `cmd wifi`,
 * but can invoke IConnectivityManager.startTethering(TETHERING_WIFI = 0) and
 * stopTethering(0) directly without root to share SIM mobile data over Wi-Fi Hotspot.
 */
public class TetherRunner {

    private static final int TETHERING_WIFI = 0;

    public static void main(String[] args) {
        if (args.length == 0) {
            System.out.println("ERR: missing action (start|stop)");
            return;
        }
        String action = args[0].trim().toLowerCase();
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getService = smClass.getMethod("getService", String.class);
            IBinder binder = (IBinder) getService.invoke(null, "connectivity");
            if (binder == null) {
                System.out.println("ERR: connectivity binder is null");
                return;
            }

            Class<?> stubClass = Class.forName("android.net.IConnectivityManager$Stub");
            Method asInterface = stubClass.getMethod("asInterface", IBinder.class);
            Object cm = asInterface.invoke(null, binder);

            if ("start".equals(action)) {
                boolean invoked = invokeStartTethering(cm);
                System.out.println(invoked ? "OK: startTethering requested" : "ERR: startTethering method not found");
            } else if ("stop".equals(action)) {
                boolean invoked = invokeStopTethering(cm);
                System.out.println(invoked ? "OK: stopTethering requested" : "ERR: stopTethering method not found");
            } else {
                System.out.println("ERR: unknown action " + action);
            }
        } catch (Throwable t) {
            Throwable cause = (t.getCause() != null) ? t.getCause() : t;
            System.out.println("ERR: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    private static boolean invokeStartTethering(Object cm) throws Exception {
        ResultReceiver dummyReceiver = new ResultReceiver(null);
        for (Method m : cm.getClass().getMethods()) {
            if (!"startTethering".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 4) {
                // Android 8-10: startTethering(int type, ResultReceiver receiver, boolean showProvisioningUi, String callerPkg)
                m.invoke(cm, TETHERING_WIFI, dummyReceiver, false, "com.android.shell");
                return true;
            } else if (p.length == 3) {
                // Fallback 3-arg signature
                m.invoke(cm, TETHERING_WIFI, dummyReceiver, false);
                return true;
            }
        }
        return false;
    }

    private static boolean invokeStopTethering(Object cm) throws Exception {
        for (Method m : cm.getClass().getMethods()) {
            if (!"stopTethering".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2) {
                // stopTethering(int type, String callerPkg)
                m.invoke(cm, TETHERING_WIFI, "com.android.shell");
                return true;
            } else if (p.length == 1) {
                // stopTethering(int type)
                m.invoke(cm, TETHERING_WIFI);
                return true;
            }
        }
        return false;
    }
}
