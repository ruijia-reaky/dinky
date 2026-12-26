/*
 *
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

package org.dinky.service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Deployment key is never stored in the Dinky database. */
final class JobLogTokenCipher {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int KEY_LENGTH = 32;
    private static final int NONCE_LENGTH = 12;
    private static final byte[] CONTEXT = "dinky-job-logs:agent-token:v1".getBytes(StandardCharsets.US_ASCII);
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    private final String environmentKey;
    private final Path file;

    JobLogTokenCipher(String environmentKey, Path file) {
        this.environmentKey = environmentKey;
        this.file = file;
    }

    String encrypt(String plain) {
        try {
            byte[] iv = new byte[NONCE_LENGTH];
            RANDOM.nextBytes(iv);
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, iv);
            byte[] encrypted = cipher.doFinal(plain.getBytes(StandardCharsets.US_ASCII));
            byte[] value = ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted).array();
            return "v1:" + Base64.getEncoder().encodeToString(value);
        } catch (IOException | GeneralSecurityException | RuntimeException ex) {
            throw new IllegalStateException("Cannot encrypt Agent token. Check DINKY_LOG_SETTINGS_KEY or the data volume.");
        }
    }

    String decrypt(String value) {
        try {
            if (!value.startsWith("v1:")) {
                throw new GeneralSecurityException();
            }
            ByteBuffer input = ByteBuffer.wrap(Base64.getDecoder().decode(value.substring(3)));
            byte[] iv = new byte[NONCE_LENGTH];
            input.get(iv);
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, iv);
            return new String(cipher.doFinal(input.array(), NONCE_LENGTH, input.remaining()), StandardCharsets.US_ASCII);
        } catch (IOException | GeneralSecurityException | RuntimeException ex) {
            throw new IllegalStateException("Cannot decrypt Agent token. Restore the deployment key or replace the token.");
        }
    }

    private Cipher cipher(int mode, byte[] iv) throws GeneralSecurityException, IOException {
        byte[] key = environmentKey == null || environmentKey.isEmpty()
                ? volumeKey(mode == Cipher.ENCRYPT_MODE)
                : Base64.getDecoder().decode(environmentKey);
        if (key.length != KEY_LENGTH) {
            throw new GeneralSecurityException();
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD(CONTEXT);
        return cipher;
    }

    private byte[] volumeKey(boolean mayCreate) throws IOException {
        if (mayCreate && Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            // Publish a complete key atomically. A competing creator must never replace the first key.
            Path tmp = Files.createTempFile(file.getParent(), ".job-log-key-", ".tmp",
                    PosixFilePermissions.asFileAttribute(OWNER_ONLY));
            try {
                byte[] key = new byte[KEY_LENGTH];
                RANDOM.nextBytes(key);
                Files.write(tmp, key, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                try {
                    Files.createLink(file, tmp);
                } catch (FileAlreadyExistsException alreadyCreated) {
                    // Use the key published by the other instance.
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !OWNER_ONLY.containsAll(Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Expected a private key file");
        }
        ByteBuffer bytes = ByteBuffer.allocate(KEY_LENGTH + 1);
        try (SeekableByteChannel input =
                Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (bytes.hasRemaining() && input.read(bytes) > 0) {
                // Limit malformed files to KEY_LENGTH + 1 bytes.
            }
        }
        if (bytes.position() != KEY_LENGTH) {
            throw new IOException("Invalid key length");
        }
        byte[] key = new byte[KEY_LENGTH];
        bytes.flip();
        bytes.get(key);
        return key;
    }
}
