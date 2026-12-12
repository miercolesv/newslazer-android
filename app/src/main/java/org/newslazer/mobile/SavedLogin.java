package org.newslazer.mobile;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.ProviderException;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Encrypted login for the app's single remembered account. */
final class SavedLogin {
    private static final String PROVIDER = "AndroidKeyStore";
    private static final String KEY_ALIAS = "org.newslazer.mobile.saved-login";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int MAGIC = 0x4e4c5331; // NLS1
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_BYTES = 65536;

    static final class Entry {
        final String host;
        final int port;
        final String user;
        final String password;
        final String catalogPin;

        private Entry(String host, int port, String user, String password, String catalogPin) {
            this.host = host;
            this.port = port;
            this.user = user;
            this.password = password;
            this.catalogPin = catalogPin;
        }
    }

    private SavedLogin() {}

    static synchronized Entry read(Context context) throws IOException {
        try (DataInputStream input = new DataInputStream(Files.newInputStream(path(context)))) {
            if (input.readInt() != MAGIC) throw new IOException("Unknown saved login format.");
            byte[] iv = new byte[IV_BYTES];
            input.readFully(iv);
            int length = input.readInt();
            if (length <= TAG_BITS / 8 || length > MAX_BYTES)
                throw new IOException("Invalid saved login length.");
            byte[] ciphertext = new byte[length];
            input.readFully(ciphertext);
            if (input.read() != -1) throw new IOException("Unexpected saved login data.");

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(TAG_BITS, iv));
            byte[] plaintext = cipher.doFinal(ciphertext);
            try (DataInputStream data = new DataInputStream(new ByteArrayInputStream(plaintext))) {
                String host = data.readUTF();
                int port = data.readInt();
                String user = data.readUTF();
                String password = data.readUTF();
                // Records from 0.5.2 end after the password.
                String catalogPin = data.available() == 0 ? "" : data.readUTF();
                if (data.read() != -1) throw new IOException("Unexpected saved login data.");
                validate(host, port, user, password, catalogPin);
                return new Entry(host, port, user, password, catalogPin);
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (NoSuchFileException e) {
            return null;
        } catch (GeneralSecurityException | ProviderException e) {
            throw new IOException("Could not unlock the saved login.", e);
        }
    }

    static synchronized void write(Context context, String host, int port, String user, String password,
            String catalogPin) throws IOException {
        validate(host, port, user, password, catalogPin);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != IV_BYTES) throw new IOException("Unexpected encryption IV size.");

            byte[] ciphertext;
            try (CredentialBuffer buffer = new CredentialBuffer();
                    DataOutputStream data = new DataOutputStream(buffer)) {
                data.writeUTF(host);
                data.writeInt(port);
                data.writeUTF(user);
                data.writeUTF(password);
                data.writeUTF(catalogPin);
                ciphertext = buffer.encrypt(cipher);
                if (ciphertext.length > MAX_BYTES) throw new IOException("Saved login is too large.");
            }

            Path file = path(context);
            Path temporary = temporaryPath(file);
            try {
                try (FileOutputStream stream = new FileOutputStream(temporary.toFile());
                        DataOutputStream output = new DataOutputStream(stream)) {
                    output.writeInt(MAGIC);
                    output.write(iv);
                    output.writeInt(ciphertext.length);
                    output.write(ciphertext);
                    output.flush();
                    stream.getFD().sync();
                }
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (GeneralSecurityException | ProviderException e) {
            throw new IOException("Could not encrypt the saved login.", e);
        }
    }

    static synchronized void clear(Context context) throws IOException {
        Path file = path(context);
        boolean removedTemporary = Files.deleteIfExists(temporaryPath(file));
        if (!Files.deleteIfExists(file) && !removedTemporary) return;
        try {
            keyStore().deleteEntry(KEY_ALIAS);
        } catch (GeneralSecurityException | ProviderException e) {
            throw new IOException("Could not remove the saved login key.", e);
        }
    }

    private static Path path(Context context) throws IOException {
        File directory = context.getNoBackupFilesDir();
        if (directory == null) throw new IOException("Private login storage is unavailable.");
        return directory.toPath().resolve("saved-login.bin");
    }

    private static Path temporaryPath(Path file) {
        return file.resolveSibling("saved-login.tmp");
    }

    private static KeyStore keyStore() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(PROVIDER);
        store.load(null);
        return store;
    }

    private static SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        Key stored = keyStore().getKey(KEY_ALIAS, null);
        if (stored instanceof SecretKey) return (SecretKey) stored;
        if (stored != null || !create) throw new IOException("Saved login key is unavailable.");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    private static void validate(String host, int port, String user, String password, String catalogPin)
            throws IOException {
        if (host == null || host.isEmpty() || port < 1 || port > 65535
                || user == null || user.isEmpty() || password == null || password.isEmpty())
            throw new IOException("Saved login is incomplete.");
        if (!catalogPin.isEmpty()) {
            if (!Catalog.supports(host)) throw new IOException("Unexpected catalog fingerprint.");
            CatalogTls.parseFingerprint(catalogPin);
        }
    }

    private static final class CredentialBuffer extends ByteArrayOutputStream {
        byte[] encrypt(Cipher cipher) throws GeneralSecurityException {
            return cipher.doFinal(buf, 0, count);
        }

        @Override public void close() {
            Arrays.fill(buf, (byte) 0);
        }
    }
}
