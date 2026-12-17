package com.byd.smarthotspot.shell;

import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ResultReceiver;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Executed via Local ADB shell (uid=2000) using app_process:
 *   CLASSPATH=<apk> app_process /system/bin com.byd.smarthotspot.shell.TetherRunner tether <iface>|untether <iface>|tetherinfo
 */
public class TetherRunner {

    private static final int TETHERING_WIFI_P2P = 3;

    private static class UpstreamInfo {
        final Network network;
        final String ifaceName;
        final String[] dnsServers;

        UpstreamInfo(Network network, String ifaceName, String[] dnsServers) {
            this.network = network;
            this.ifaceName = ifaceName;
            this.dnsServers = dnsServers;
        }
    }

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
                int code = -1;
                try {
                    code = invokeTetherIface(cm, iface, true);
                } catch (Throwable ignored) {}

                if (code == 0) {
                    System.out.println("OK: tethered " + iface);
                    return;
                }

                // Direct INetworkManagementService pipeline: bypasses tetherableWifiRegexs [softap0, wigig0]
                String nmsResult = enableDirectNatAndDns(cm, iface);
                System.out.println(nmsResult + " | cm.tether=" + code);
            } else if ("untether".equals(action)) {
                if (args.length < 2) {
                    System.out.println("ERR: missing iface");
                    return;
                }
                String iface = args[1].trim();
                int code = -1;
                try {
                    code = invokeTetherIface(cm, iface, false);
                } catch (Throwable ignored) {}
                try {
                    invokeStopTethering(cm, TETHERING_WIFI_P2P);
                } catch (Throwable ignored) {}
                String cleanup = disableDirectNat(cm, iface);
                System.out.println("OK: untether(" + iface + ")=" + code + " | " + cleanup);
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

    private static String enableDirectNatAndDns(Object cm, String downIface) {
        try {
            Object nms = getSystemInterface("network_management", "android.os.INetworkManagementService$Stub");
            UpstreamInfo upstream = findBestUpstream(cm);
            if (upstream == null || upstream.ifaceName == null || upstream.ifaceName.isEmpty()) {
                return "ERR: no upstream network found";
            }

            String upIface = upstream.ifaceName;
            StringBuilder steps = new StringBuilder();

            // Clean up stale wlan0 forwarding rules if routing through cellular (rmnet_data0)
            if (!"wlan0".equals(upIface)) {
                for (int i = 0; i < 4; i++) {
                    try {
                        invokeNoReturn(nms, "stopInterfaceForwarding",
                            new Class<?>[]{String.class, String.class}, downIface, "wlan0");
                    } catch (Throwable ignored) {
                        break;
                    }
                }
                try {
                    invokeNoReturn(nms, "disableNat",
                        new Class<?>[]{String.class, String.class}, downIface, "wlan0");
                } catch (Throwable ignored) {}
            }

            // 1. Enable IP forwarding
            String fwdRes = runStep(() ->
                invokeNoReturn(nms, "setIpForwardingEnabled", new Class<?>[]{boolean.class}, true)
            );
            steps.append("fwd=").append(fwdRes);

            // 2. Register p2p0 with netd TetherController
            String tetherRes = runStep(() ->
                invokeNoReturn(nms, "tetherInterface", new Class<?>[]{String.class}, downIface)
            );
            steps.append(" tether=").append(tetherRes);

            // 3. Ensure dnsmasq is started (ignore if already running)
            boolean started = false;
            try {
                Method m = nms.getClass().getMethod("isTetheringStarted");
                Object res = m.invoke(nms);
                started = (res instanceof Boolean) && ((Boolean) res);
            } catch (Throwable ignored) {}
            if (!started) {
                String dhcpRes = runStep(() ->
                    invokeNoReturn(nms, "startTethering",
                        new Class<?>[]{String[].class},
                        (Object) new String[]{"192.168.49.2", "192.168.49.254"})
                );
                steps.append(" dhcp=").append(dhcpRes);
            } else {
                steps.append(" dhcp=ALREADY_ON");
            }

            // 4. Enable NAT (MASQUERADE) from p2p0 -> upstream (rmnet_data0)
            String natRes = runStep(() ->
                invokeNoReturn(nms, "enableNat",
                    new Class<?>[]{String.class, String.class}, downIface, upIface)
            );
            steps.append(" nat=").append(natRes);

            // 5. Add ip rule 18000 forwarding from p2p0 -> upstream routing table
            String routeRes = runStep(() ->
                invokeNoReturn(nms, "startInterfaceForwarding",
                    new Class<?>[]{String.class, String.class}, downIface, upIface)
            );
            steps.append(" route=").append(routeRes);

            // 6. Configure DNS forwarders on netd/dnsmasq for upstream network
            String dnsRes = runStep(() ->
                invokeNoReturn(nms, "setDnsForwarders",
                    new Class<?>[]{Network.class, String[].class},
                    upstream.network, upstream.dnsServers)
            );
            steps.append(" dns=").append(dnsRes);

            boolean coreOk = "OK".equals(natRes) && "OK".equals(routeRes) && "OK".equals(dnsRes);
            String prefix = coreOk ? "OK" : "ERR";
            return prefix + ": nms(" + downIface + "->" + upIface + ", dns=" + Arrays.toString(upstream.dnsServers) + ") " + steps;
        } catch (Throwable t) {
            Throwable c = (t.getCause() != null) ? t.getCause() : t;
            return "ERR: nms(" + c.getClass().getSimpleName() + ":" + c.getMessage() + ")";
        }
    }

    private static String disableDirectNat(Object cm, String downIface) {
        try {
            Object nms = getSystemInterface("network_management", "android.os.INetworkManagementService$Stub");
            Set<String> candidates = new LinkedHashSet<>();
            UpstreamInfo up = findBestUpstream(cm);
            if (up != null && up.ifaceName != null && !up.ifaceName.isEmpty()) {
                candidates.add(up.ifaceName);
            }
            candidates.add("rmnet_data0");
            candidates.add("wlan0");

            for (String upIface : candidates) {
                for (int i = 0; i < 4; i++) {
                    try {
                        invokeNoReturn(nms, "stopInterfaceForwarding",
                            new Class<?>[]{String.class, String.class}, downIface, upIface);
                    } catch (Throwable ignored) {
                        break;
                    }
                }
                try {
                    invokeNoReturn(nms, "disableNat",
                        new Class<?>[]{String.class, String.class}, downIface, upIface);
                } catch (Throwable ignored) {}
            }
            try {
                invokeNoReturn(nms, "untetherInterface", new Class<?>[]{String.class}, downIface);
            } catch (Throwable ignored) {}
            return "nms_clean=OK";
        } catch (Throwable t) {
            Throwable c = (t.getCause() != null) ? t.getCause() : t;
            return "nms_clean=ERR(" + c.getClass().getSimpleName() + ")";
        }
    }

    private static UpstreamInfo findBestUpstream(Object cm) {
        UpstreamInfo cellularCandidate = null;
        UpstreamInfo fallbackCandidate = null;
        try {
            Method getAllNetworks = cm.getClass().getMethod("getAllNetworks");
            Method getLinkProperties = cm.getClass().getMethod("getLinkProperties", Network.class);
            Method getNetworkCapabilities = cm.getClass().getMethod("getNetworkCapabilities", Network.class);

            Network[] networks = (Network[]) getAllNetworks.invoke(cm);
            if (networks != null) {
                for (Network net : networks) {
                    if (net == null) continue;
                    LinkProperties lp = (LinkProperties) getLinkProperties.invoke(cm, net);
                    NetworkCapabilities nc = (NetworkCapabilities) getNetworkCapabilities.invoke(cm, net);
                    if (lp == null || nc == null) continue;
                    String iface = lp.getInterfaceName();
                    if (iface == null || iface.isEmpty() || iface.startsWith("p2p") || "lo".equals(iface)) continue;
                    if (!nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;

                    String[] dns = collectDnsServers(lp);
                    if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) || iface.startsWith("rmnet")) {
                        cellularCandidate = new UpstreamInfo(net, iface, dns);
                        break;
                    } else if (fallbackCandidate == null) {
                        fallbackCandidate = new UpstreamInfo(net, iface, dns);
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (cellularCandidate != null) return cellularCandidate;
        if (fallbackCandidate != null) return fallbackCandidate;

        try {
            Method getActiveNet = cm.getClass().getMethod("getActiveNetwork");
            Method getActiveLp = cm.getClass().getMethod("getActiveLinkProperties");
            Network active = (Network) getActiveNet.invoke(cm);
            LinkProperties lp = (LinkProperties) getActiveLp.invoke(cm);
            if (active != null && lp != null && lp.getInterfaceName() != null) {
                return new UpstreamInfo(active, lp.getInterfaceName(), collectDnsServers(lp));
            }
        } catch (Throwable ignored) {}

        return null;
    }

    private static String[] collectDnsServers(LinkProperties lp) {
        Set<String> servers = new LinkedHashSet<>();
        try {
            List<InetAddress> dnsList = lp.getDnsServers();
            if (dnsList != null) {
                for (InetAddress addr : dnsList) {
                    if (addr instanceof Inet4Address) {
                        String host = addr.getHostAddress();
                        if (host != null && !host.isEmpty()) {
                            servers.add(host);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        servers.add("8.8.8.8");
        servers.add("1.1.1.1");
        List<String> out = new ArrayList<>(servers);
        return out.toArray(new String[0]);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String runStep(ThrowingRunnable task) {
        try {
            task.run();
            return "OK";
        } catch (Throwable t) {
            Throwable c = (t.getCause() != null) ? t.getCause() : t;
            String msg = c.getMessage();
            if (msg != null && msg.length() > 48) {
                msg = msg.substring(0, 48);
            }
            return "ERR(" + c.getClass().getSimpleName() + (msg != null ? ":" + msg : "") + ")";
        }
    }

    private static void invokeNoReturn(Object target, String methodName, Class<?>[] paramTypes, Object... args) throws Exception {
        Method m = target.getClass().getMethod(methodName, paramTypes);
        m.invoke(target, args);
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
            Throwable c = (t.getCause() != null) ? t.getCause() : t;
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