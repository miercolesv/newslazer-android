package org.newslazer.mobile;

import java.io.IOException;
import java.util.Arrays;

public final class CatalogTlsTest {
    public static void main(String[] args) throws IOException {
        byte[] bundled = CatalogTls.parseFingerprint(
                "81:ea:23:69:98:33:60:ad:02:d1:fc:79:b0:c1:22:3d:16:77:bc:ef:dd:a9:61:33:3b:3d:5f:2b:ba:20:60:93");
        assert Arrays.equals(bundled, CatalogTls.expectedFingerprint(""));
        assert Arrays.equals(bundled, CatalogTls.expectedFingerprint(null));
        assert Arrays.equals(bundled, CatalogTls.expectedFingerprint("  "));
        StringBuilder plain = new StringBuilder();
        StringBuilder separated = new StringBuilder();
        byte[] expected = new byte[32];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) (i + 128);
            String octet = Integer.toHexString(expected[i] & 0xff);
            plain.append(octet);
            if (i != 0) separated.append(':');
            separated.append(octet);
        }
        assert Arrays.equals(expected, CatalogTls.parseFingerprint(plain.toString()));
        assert Arrays.equals(expected, CatalogTls.parseFingerprint(separated.toString()));
        assert Arrays.equals(expected, CatalogTls.expectedFingerprint(separated.toString()));
        rejects(plain.substring(1));
        rejects(plain.substring(0, 63) + "g");
        rejects(":" + separated);
        System.out.println("CatalogTlsTest passed");
    }

    private static void rejects(String text) {
        try {
            CatalogTls.expectedFingerprint(text);
            throw new AssertionError("Invalid fingerprint accepted.");
        } catch (IOException expected) {
            // Expected.
        }
    }
}
