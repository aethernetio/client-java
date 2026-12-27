package io.aether.cli;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;

import static io.aether.cli.ProfileAccounts.*;

final class ProfileVault {
    private static final byte[] HEADER = "AEP1".getBytes(StandardCharsets.US_ASCII);

    static byte[] read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException();
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = in.readNBytes(MAX + 1);
            if (bytes.length > MAX) throw new IOException();
            return bytes;
        }
    }

    private static Cipher cipher(int mode, byte[] key, byte[] nonce, byte[] aad) throws Exception {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        return cipher;
    }

    private static Cipher vault(int mode, char[] password, byte[] salt, byte[] nonce) throws Exception {
        if (password.length < 12) throw new IllegalArgumentException();
        var spec = new PBEKeySpec(password, salt, 600_000, 256);
        try {
            var key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec);
            return cipher(mode, key.getEncoded(), nonce, HEADER);
        } finally {
            spec.clearPassword();
        }
    }

    static void save(Path file, char[] password, Object data) throws Exception {
        byte[] salt = RANDOM.generateSeed(16);
        byte[] nonce = RANDOM.generateSeed(12);
        var plain = JSON.toJson(data).getBytes(StandardCharsets.UTF_8);
        try {
            var encrypted = vault(Cipher.ENCRYPT_MODE, password, salt, nonce).doFinal(plain);
            var content = ByteBuffer.allocate(32 + encrypted.length).put(HEADER).put(salt).put(nonce).put(encrypted);
            if (content.capacity() > MAX) throw new IOException();
            var dir = file.toAbsolutePath().getParent();
            var temp = Files.getFileStore(dir).supportsFileAttributeView("posix")
                    ? Files.createTempFile(dir, ".profile-", ".tmp",
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                    : Files.createTempFile(dir, ".profile-", ".tmp");
            try {
                Files.write(temp, content.array(), StandardOpenOption.TRUNCATE_EXISTING);
                // A hard link publishes the complete file only if the destination is absent.
                Files.createLink(file, temp);
            } finally {
                Files.deleteIfExists(temp);
            }
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    static <T> T load(Path file, char[] password, Class<T> type) throws Exception {
        var bytes = ByteBuffer.wrap(read(file));
        var header = new byte[4];
        var salt = new byte[16];
        var nonce = new byte[12];
        bytes.get(header).get(salt).get(nonce);
        if (!Arrays.equals(header, HEADER)) throw new IOException();
        var plain = vault(Cipher.DECRYPT_MODE, password, salt, nonce).doFinal(
                bytes.array(), bytes.position(), bytes.remaining());
        try {
            return JSON.fromJson(new String(plain, StandardCharsets.UTF_8), type);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    static byte[] browser(Path file, Selection s, String ticket) throws Exception {
        if (!"client".equals(s.kind())) throw new IOException();
        var data = read(file);
        var secret = decode(ticket);
        if (secret.length != 32 || data.length <= 28 || data.length > ProfileState.LIMIT + 28) throw new IOException();
        var nonce = Arrays.copyOf(data, 12);
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(nonce, "HmacSHA256"));
        var extracted = mac.doFinal(secret);
        mac.init(new SecretKeySpec(extracted, "HmacSHA256"));
        mac.update(ProfileState.WEB.getBytes(StandardCharsets.UTF_8));
        var key = mac.doFinal(new byte[]{1});
        var aad = String.join("\n", ProfileState.WEB, s.root().toString(), s.uid().toString(), s.recipient());
        try {
            return cipher(Cipher.DECRYPT_MODE, key, nonce, aad.getBytes(StandardCharsets.UTF_8))
                    .doFinal(data, 12, data.length - 12);
        } finally {
            Arrays.fill(secret, (byte) 0);
            Arrays.fill(extracted, (byte) 0);
            Arrays.fill(key, (byte) 0);
        }
    }
}
