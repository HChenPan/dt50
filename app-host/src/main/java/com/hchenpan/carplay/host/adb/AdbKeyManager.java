package com.hchenpan.carplay.host.adb;

import android.content.Context;
import android.util.Log;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Date;

/**
 * ADB TLS 凭据管理（doc/13 1.4a，移植 xlzhen AdbKeyManager 模式为纯 Java）：
 * RSA-2048 + 自签 X.509 证书（100 年有效期），PKCS#8 DER 私钥 + X.509 DER 证书存 getFilesDir()。
 * 私有数据卸载即清，不属于零残留约束（/sdcard 与 /data/local/tmp 的 server 临时文件）范围。
 * 注意：app 的证书与 PC adb 的密钥是两回事——首次使用必须在手机上完成一次 6 位码配对（1.4d）。
 */
public final class AdbKeyManager {

    private static final String TAG = "AdbKeyMgr";
    private static final String PRIV_KEY_FILE = "adbkey";
    private static final String CERT_FILE = "adbkey.cert";
    private static final long CERT_VALIDITY_MS = 100L * 365 * 24 * 3600 * 1000;

    /** libadb AdbConnection/PairingConnectionCtx 的凭据对 */
    public static final class AdbCredentials {
        public final PrivateKey privateKey;
        public final X509Certificate certificate;

        AdbCredentials(PrivateKey privateKey, X509Certificate certificate) {
            this.privateKey = privateKey;
            this.certificate = certificate;
        }
    }

    private static volatile AdbCredentials cached;

    private AdbKeyManager() {
        // static-only
    }

    /** 首次生成，之后加载（缓存复用）。任意线程可调。 */
    public static AdbCredentials ensure(Context context) throws Exception {
        AdbCredentials local = cached;
        if (local != null) {
            return local;
        }
        synchronized (AdbKeyManager.class) {
            if (cached != null) {
                return cached;
            }
            cached = loadOrCreate(context);
            return cached;
        }
    }

    private static AdbCredentials loadOrCreate(Context context) throws Exception {
        File privFile = context.getFileStreamPath(PRIV_KEY_FILE);
        File certFile = context.getFileStreamPath(CERT_FILE);

        PrivateKey privateKey = null;
        X509Certificate cert = null;

        if (privFile.exists() && privFile.length() > 0) {
            try (InputStream in = new FileInputStream(privFile)) {
                privateKey = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(readAll(in)));
            } catch (Exception e) {
                Log.e(TAG, "私钥加载失败，重新生成", e);
                privateKey = null;
            }
        }

        if (privateKey != null && certFile.exists() && certFile.length() > 0) {
            try (InputStream in = new FileInputStream(certFile)) {
                cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
            } catch (Exception e) {
                Log.e(TAG, "证书解析失败，重建", e);
                cert = null;
            }
        }

        if (privateKey != null && cert == null) {
            // 私钥在而证书缺：重建公钥并重签证书
            // 注意：Android Conscrypt 返回 OpenSSLRSAPrivateKey（非 CRT），不能强转 RSAPrivateCrtKey
            try {
                java.security.interfaces.RSAPrivateKey rsaKey =
                        (java.security.interfaces.RSAPrivateKey) privateKey;
                BigInteger exponent;
                try {
                    // 优先尝试 CRT 接口获取真实 publicExponent
                    RSAPrivateCrtKey crt = (RSAPrivateCrtKey) privateKey;
                    exponent = crt.getPublicExponent();
                } catch (ClassCastException ignored) {
                    // Conscrypt 非 CRT 私钥：ADB 标准 exponent 65537
                    exponent = BigInteger.valueOf(65537);
                }
                PublicKey pub = KeyFactory.getInstance("RSA")
                        .generatePublic(new RSAPublicKeySpec(rsaKey.getModulus(), exponent));
                cert = generateCertificate(privateKey, pub);
                writeFile(certFile, cert.getEncoded());
            } catch (Exception e) {
                Log.e(TAG, "证书重建失败，整体重新生成", e);
                privateKey = null;
                cert = null;
            }
        }

        if (privateKey == null || cert == null) {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            java.security.KeyPair kp = kpg.generateKeyPair();
            privateKey = kp.getPrivate();
            cert = generateCertificate(privateKey, kp.getPublic());
            writeFile(privFile, privateKey.getEncoded());
            writeFile(certFile, cert.getEncoded());
            Log.i(TAG, "ADB 凭据已生成: " + privFile.getAbsolutePath() + " / " + certFile.getAbsolutePath());
        } else {
            Log.i(TAG, "ADB 凭据已加载（缓存命中）");
        }
        return new AdbCredentials(privateKey, cert);
    }

    private static X509Certificate generateCertificate(PrivateKey privKey, PublicKey pubKey) throws Exception {
        long now = System.currentTimeMillis();
        X500Name name = new X500Name("CN=ivi-mirror-host");
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                name,
                BigInteger.valueOf(now),
                new Date(now - 86_400_000L),
                new Date(now + CERT_VALIDITY_MS),
                name,
                SubjectPublicKeyInfo.getInstance(pubKey.getEncoded()));
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(privKey)));
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = in.read(buf)) > 0) {
            bos.write(buf, 0, r);
        }
        return bos.toByteArray();
    }

    private static void writeFile(File file, byte[] data) throws Exception {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(data);
            out.flush();
        }
    }
}
