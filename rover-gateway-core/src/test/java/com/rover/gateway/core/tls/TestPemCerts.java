package com.rover.gateway.core.tls;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * 测试专用真实 X.509 PEM 证书与 PKCS#8 私钥生成器（仅依赖 JDK 17 自带 keytool，无外部依赖）。
 */
public final class TestPemCerts {

    private static final String STORE_PASSWORD = "changeit";
    private static final String ALIAS = "server";

    private TestPemCerts() {
    }

    public record Material(Path certPem, Path keyPem, Path pkcs12, X509Certificate certificate) {
        public TlsSettings.CertPair toCertPair() {
            return TlsSettings.CertPair.of(certPem, keyPem);
        }
    }

    public static Material generate(Path dir, String name, String commonName, String san) throws Exception {
        Files.createDirectories(dir);
        Path pkcs12 = dir.resolve(name + ".p12");
        Path certPem = dir.resolve(name + ".crt");
        Path keyPem = dir.resolve(name + ".key");

        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        ProcessBuilder pb = new ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias", ALIAS,
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "7",
                "-storetype", "PKCS12",
                "-keystore", pkcs12.toString(),
                "-storepass", STORE_PASSWORD,
                "-keypass", STORE_PASSWORD,
                "-dname", "CN=" + commonName + ",O=RoverTest",
                "-ext", "san=" + san);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("keytool failed (exit=" + exit + "): " + output);
        }

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(pkcs12)) {
            ks.load(in, STORE_PASSWORD.toCharArray());
        }
        Certificate cert = ks.getCertificate(ALIAS);
        Key key = ks.getKey(ALIAS, STORE_PASSWORD.toCharArray());

        Files.writeString(certPem, toPem("CERTIFICATE", cert.getEncoded()), StandardCharsets.US_ASCII);
        Files.writeString(keyPem, toPem("PRIVATE KEY", key.getEncoded()), StandardCharsets.US_ASCII);
        return new Material(certPem, keyPem, pkcs12, (X509Certificate) cert);
    }

    static SSLContext trustSslContext(List<Path> trustedCertPems) throws Exception {
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        int idx = 0;
        for (Path pem : trustedCertPems) {
            byte[] bytes = Files.readAllBytes(pem);
            X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(bytes));
            trustStore.setCertificateEntry("ca-" + (idx++), cert);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    static SSLContext serverSslContext(Material material) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(material.pkcs12())) {
            ks.load(in, STORE_PASSWORD.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, STORE_PASSWORD.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private static String toPem(String type, byte[] der) {
        String base64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + base64 + "\n-----END " + type + "-----\n";
    }
}
