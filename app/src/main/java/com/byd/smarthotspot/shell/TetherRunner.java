package com.byd.smarthotspot.shell;

import android.net.wifi.WifiConfiguration;
import android.os.IBinder;
import android.os.ResultReceiver;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Executed via Local ADB shell (uid=2000) using app_process:
 *   CLASSPATH=<apk> app_process /system/bin com.byd.smarthotspot.shell.TetherRunner start|stop|getconfig|config <ssid> <pass> <2|5>|inspect
 */
public class TetherRunner {

    private static final int TETHERING_WIFI = 0;

    public static void main(String[] args) {
        if (args.length == 0) {
            System.out.println("ERR: missing action");
            return;
        }
        String action = args[0].trim().toLowerCase();
        try {
            if ("start".equals(action)) {
                Object cm = getSystemInterface("connectivity", "android.net.IConnectivityManager$Stub");
                boolean invoked = invokeStartTethering(cm);
                System.out.println(invoked ? "OK: startTethering requested" : "ERR: startTethering not found");
            } else if ("stop".equals(action)) {
                Object cm = getSystemInterface("connectivity", "android.net.IConnectivityManager$Stub");
                boolean invoked = invokeStopTethering(cm);
                System.out.println(invoked ? "OK: stopTethering requested" : "ERR: stopTethering not found");
            } else if ("getconfig".equals(action)) {
                Object wm = getSystemInterface("wifi", "android.net.wifi.IWifiManager$Stub");
                WifiConfiguration cfg = invokeGetWifiApConfig(wm);
                if (cfg != null) {
                    String ssid = cfg.SSID != null ? cfg.SSID : "";
                    String pass = cfg.preSharedKey != null ? cfg.preSharedKey : "";
                    System.out.println("OK_CFG:" + ssid + "\t" + pass);
                } else {
                    System.out.println("ERR: null WifiConfiguration");
                }
            } else if ("config".equals(action)) {
                if (args.length < 3) {
                    System.out.println("ERR: missing ssid or password");
                    return;
                }
                String newSsid = args[1];
                String newPass = args[2];
                int bandVal = (args.length >= 4 && "5".equals(args[3])) ? 1 : 0; // 0=2.4GHz, 1=5GHz
                Object wm = getSystemInterface("wifi", "android.net.wifi.IWifiManager$Stub");
                StringBuilder errs = new StringBuilder();

                // 1) Standard Android 10 method: setWifiApConfiguration(WifiConfiguration, String)
                try {
                    WifiConfiguration cfg = null;
                    try {
                        cfg = invokeGetWifiApConfig(wm);
                    } catch (Throwable ignored) {}
                    if (cfg == null) cfg = new WifiConfiguration();
                    cfg.SSID = newSsid;
                    cfg.preSharedKey = newPass;
                    cfg.allowedKeyManagement.clear();
                    cfg.allowedKeyManagement.set(4); // WPA2_PSK (4 on Android 10)
                    try {
                        Field apBandField = WifiConfiguration.class.getDeclaredField("apBand");
                        apBandField.setAccessible(true);
                        apBandField.setInt(cfg, bandVal);
                    } catch (Throwable ignored) {}
                    if (invokeSetWifiApConfig(wm, cfg)) {
                        System.out.println("OK: config updated via setWifiApConfiguration");
                        return;
                    } else {
                        errs.append("setWifiApConfiguration returned false");
                    }
                } catch (Throwable t) {
                    Throwable cause = (t.getCause() != null) ? t.getCause() : t;
                    errs.append("setWifiApConfiguration: ").append(cause.getClass().getSimpleName()).append(" ").append(cause.getMessage());
                }

                // 2) BYD custom method: setAutoApConfiguration(String ssid, String password)
                try {
                    if (invokeSetAutoApConfig(wm, newSsid, newPass)) {
                        System.out.println("OK: config updated via setAutoApConfiguration");
                        return;
                    } else {
                        errs.append(" | setAutoApConfiguration returned false");
                    }
                } catch (Throwable t) {
                    Throwable cause = (t.getCause() != null) ? t.getCause() : t;
                    errs.append(" | setAutoApConfiguration: ").append(cause.getClass().getSimpleName()).append(" ").append(cause.getMessage());
                }

                System.out.println("ERR: " + errs.toString());
            } else if ("inspect".equals(action)) {
                inspectService("bydwifi", "android.net.wifi.IBydWifiManager$Stub", true);
                inspectService("connect_manager_service", "com.byd.connectmanager.IBYDConnectManager$Stub", true);
                inspectService("BYDMgmt", "android.os.IBYDMgmtService$Stub", false);
            } else {
                System.out.println("ERR: unknown action " + action);
            }
        } catch (Throwable t) {
            Throwable cause = (t.getCause() != null) ? t.getCause() : t;
            System.out.println("ERR: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    private static void inspectService(String serviceName, String stubClassName, boolean printAll) {
        System.out.println("[" + serviceName + "]");
        try {
            Object svc = getSystemInterface(serviceName, stubClassName);
            Method[] methods = svc.getClass().getDeclaredMethods();
            if (methods.length == 0) methods = svc.getClass().getMethods();
            for (Method m : methods) {
                String name = m.getName();
                if ("equals".equals(name) || "hashCode".equals(name) || "toString".equals(name)
                        || "getClass".equals(name) || "notify".equals(name) || "notifyAll".equals(name)
                        || "wait".equals(name) || "asBinder".equals(name) || "getInterfaceDescriptor".equals(name)) {
                    continue;
                }
                if (!printAll) {
                    String n = name.toLowerCase();
                    if (!(n.contains("net") || n.contains("wifi") || n.contains("ap") || n.contains("tether")
                            || n.contains("prop") || n.contains("defen") || n.contains("fire") || n.contains("route")
                            || n.contains("nat") || n.contains("sim") || n.contains("share") || n.contains("hot")
                            || n.contains("data") || n.contains("shell") || n.contains("exec") || n.contains("cmd"))) {
                        continue;
                    }
                }
                StringBuilder sb = new StringBuilder();
                sb.append("  ").append(m.getReturnType().getSimpleName()).append(" ").append(name).append("(");
                Class<?>[] params = m.getParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(params[i].getSimpleName());
                }
                sb.append(")");
                System.out.println(sb.toString());
            }
        } catch (Throwable t) {
            Throwable cause = (t.getCause() != null) ? t.getCause() : t;
            System.out.println("  ERR: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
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

    private static boolean invokeStartTethering(Object cm) throws Exception {
        ResultReceiver dummyReceiver = new ResultReceiver(null);
        for (Method m : cm.getClass().getMethods()) {
            if (!"startTethering".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 4) {
                m.invoke(cm, TETHERING_WIFI, dummyReceiver, false, "com.android.shell");
                return true;
            } else if (p.length == 3) {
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
                m.invoke(cm, TETHERING_WIFI, "com.android.shell");
                return true;
            } else if (p.length == 1) {
                m.invoke(cm, TETHERING_WIFI);
                return true;
            }
        }
        return false;
    }

    private static WifiConfiguration invokeGetWifiApConfig(Object wm) throws Exception {
        for (Method m : wm.getClass().getMethods()) {
            if (!"getWifiApConfiguration".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 0) {
                return (WifiConfiguration) m.invoke(wm);
            } else if (p.length == 1 && p[0] == String.class) {
                return (WifiConfiguration) m.invoke(wm, "com.android.shell");
            }
        }
        throw new NoSuchMethodException("getWifiApConfiguration not found");
    }

    private static boolean invokeSetWifiApConfig(Object wm, WifiConfiguration cfg) throws Exception {
        for (Method m : wm.getClass().getMethods()) {
            if (!"setWifiApConfiguration".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            Object res = null;
            if (p.length == 2 && p[0] == WifiConfiguration.class && p[1] == String.class) {
                res = m.invoke(wm, cfg, "com.android.shell");
            } else if (p.length == 1 && p[0] == WifiConfiguration.class) {
                res = m.invoke(wm, cfg);
            } else {
                continue;
            }
            if (res instanceof Boolean) return (Boolean) res;
            return true;
        }
        throw new NoSuchMethodException("setWifiApConfiguration not found");
    }

    private static boolean invokeSetAutoApConfig(Object wm, String ssid, String password) throws Exception {
        for (Method m : wm.getClass().getMethods()) {
            if (!"setAutoApConfiguration".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0] == String.class && p[1] == String.class) {
                Object res = m.invoke(wm, ssid, password);
                if (res instanceof Boolean) return (Boolean) res;
                return true;
            }
        }
        throw new NoSuchMethodException("setAutoApConfiguration(String, String) not found");
    }
}