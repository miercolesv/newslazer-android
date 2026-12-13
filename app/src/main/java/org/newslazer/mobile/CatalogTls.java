package org.newslazer.mobile;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Opens a verified TLS connection to the desktop catalog endpoint. */
final class CatalogTls {
    private static final String HOST = "ams-srv-i2.aboutusenet.com";
    private static final int PORT = 5598;
    // SHA-256 of the fixed catalog endpoint's self-signed DER certificate.
    private static final String BUNDLED_FINGERPRINT =
            "81ea2369983360ad02d1fc79b0c1223d1677bcefdda961333b3d5f2bba206093";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 20_000;

    private CatalogTls() {}

    static SSLSocket connect(String pin) throws IOException {
        SSLSocketFactory factory = socketFactory(pin);
        Socket transport = new Socket();
        try {
            NetworkJob.track(transport);
            transport.connect(new InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS);
            transport.setSoTimeout(READ_TIMEOUT_MS);
            SSLSocket tls = (SSLSocket) factory.createSocket(transport, HOST, PORT, true);
            NetworkJob.track(tls);
            tls.setSoTimeout(READ_TIMEOUT_MS);
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            try {
                tls.startHandshake();
            } catch (javax.net.ssl.SSLHandshakeException error) {
                String guidance = pin == null || pin.trim().isEmpty()
                        ? "Check for an app update or confirm the certificate with your provider."
                        : "Check the custom fingerprint in Catalog certificate.";
                throw new IOException("Catalog TLS verification failed. No login sent. " + guidance, error);
            }
            return tls;
        } catch (IOException | RuntimeException error) {
            try {
                transport.close();
            } catch (IOException closing) {
                error.addSuppressed(closing);
            }
            throw error;
        }
    }

    static byte[] expectedFingerprint(String pin) throws IOException {
        String text = pin == null ? "" : pin.trim();
        return parseFingerprint(text.isEmpty() ? BUNDLED_FINGERPRINT : text);
    }

    private static SSLSocketFactory socketFactory(String pin) throws IOException {
        byte[] expected = expectedFingerprint(pin);
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new PinnedCertificate(expected)}, null);
            return context.getSocketFactory();
        } catch (GeneralSecurityException error) {
            throw new IOException("Could not initialize catalog TLS.", error);
        }
    }

    static byte[] parseFingerprint(String text) throws IOException {
        if (!text.matches("(?i)[0-9a-f]{64}|(?:[0-9a-f]{2}:){31}[0-9a-f]{2}")) {
            throw new IOException("Enter a SHA-256 certificate fingerprint with 64 hex digits.");
        }
        String hex = text.replace(":", "");
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }

    private static final class PinnedCertificate implements X509TrustManager {
        private final byte[] expected;

        PinnedCertificate(byte[] expected) {
            this.expected = expected;
        }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            if (chain == null || chain.length != 1) {
                throw new CertificateException("Expected one self-signed catalog certificate.");
            }
            X509Certificate leaf = chain[0];
            leaf.checkValidity();
            if (!leaf.getSubjectX500Principal().equals(leaf.getIssuerX500Principal())) {
                throw new CertificateException("Expected a self-signed catalog certificate.");
            }
            try {
                byte[] actual = MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded());
                if (!MessageDigest.isEqual(expected, actual)) {
                    throw new CertificateException("Catalog certificate fingerprint changed.");
                }
                leaf.verify(leaf.getPublicKey());
            } catch (CertificateException error) {
                throw error;
            } catch (GeneralSecurityException error) {
                throw new CertificateException("Could not verify the catalog certificate.", error);
            }
        }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            throw new CertificateException("Client certificates are not supported.");
        }

        @Override public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
