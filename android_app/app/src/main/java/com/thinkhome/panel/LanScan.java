package com.thinkhome.panel;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 扫描当前 WiFi 网段，探测开放 80 且 /api/state 返回 {"ver":... 的 ESP32 网桥 */
final class LanScan {
    interface Cb {
        void onFound(String url, int done, int total);
        void onDone(List<String> found);
    }

    private LanScan() {}

    private static String localPrefix() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String nm = ni.getName() == null ? "" : ni.getName().toLowerCase();
                if (nm.startsWith("rmnet") || nm.startsWith("tun") || nm.startsWith("ppp") || nm.startsWith("dummy")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    byte[] b = a.getAddress();
                    int first = b[0] & 0xff;
                    if (first == 127 || first == 169) continue;
                    return (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + ".";
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    static void scan(final Cb cb, final boolean[] cancel) {
        final String prefix = localPrefix();
        final List<String> found = Collections.synchronizedList(new ArrayList<String>());
        if (prefix == null) {
            cb.onDone(found);
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(48);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 1; i <= 254; i++) {
            final String ip = prefix + i;
            fs.add(pool.submit(new Callable<Void>() {
                @Override public Void call() {
                    if (cancel[0]) return null;
                    if (probe(ip)) {
                        String url = "http://" + ip;
                        found.add(url);
                        cb.onFound(url, 0, 254);
                    }
                    return null;
                }
            }));
        }
        pool.shutdown();
        try { pool.awaitTermination(9, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        pool.shutdownNow();
        try {
            Collections.sort(found, new Comparator<String>() {
                @Override public int compare(String a, String b) {
                    return lastOctet(a) - lastOctet(b);
                }
            });
        } catch (Exception ignored) {}
        cb.onDone(found);
    }

    private static int lastOctet(String url) {
        try {
            int p = url.lastIndexOf('.');
            return p < 0 ? 0 : Integer.parseInt(url.substring(p + 1));
        } catch (Exception e) {
            return 0;
        }
    }

    private static boolean probe(String ip) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, 80), 280);
            s.setSoTimeout(450);
            byte[] req = ("GET /api/state HTTP/1.0\r\nHost: " + ip + "\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1");
            s.getOutputStream().write(req);
            s.getOutputStream().flush();
            byte[] buf = new byte[600];
            int n = s.getInputStream().read(buf);
            if (n <= 0) return false;
            String head = new String(buf, 0, n, "ISO-8859-1");
            return head.contains(" 200") && (head.contains("\"ver\"") || head.contains("\"devs\""));
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }
}
