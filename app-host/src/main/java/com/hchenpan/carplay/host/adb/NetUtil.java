package com.hchenpan.carplay.host.adb;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.LinkProperties;

/**
 * P16（2026-12-06 专家方案 A）：E4 绕过工具集。
 * 实测结论（专家 Q3 定论）：无 NET_CAPABILITY_INTERNET 默认网络（specifier/LOH）时，
 * netd 对 untrusted_app 的流量（含 127.0.0.1）做隔离——new Socket("127.0.0.1") 被
 * DROP/REJECT（表现为 ECONNREFUSED）；shell（uid 2000）豁免。
 * 正解：Network.getSocketFactory().createSocket() + 真实局域网 IP——命中该网络的
 * fw_INPUT 放行规则。
 */
public final class NetUtil {

    private NetUtil() {
    }

    /** 本机站点内 IPv4（第一个非 lo 的 v4 站点地址；无则空串） */
    public static String localSiteIpv4() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** 找到拥有该站点 IPv4 的 Network（遍历系统全部网络的 LinkProperties）；无则 null */
    public static Network networkForIp(Context ctx, String ip) {
        if (ip == null || ip.isEmpty()) {
            return null;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network n : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) {
                    continue;
                }
                for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                    java.net.InetAddress a = la.getAddress();
                    if (a instanceof java.net.Inet4Address
                            && ip.equals(a.getHostAddress())) {
                        return n;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
