package org.telegram.messenger.puregram.push;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Manages local P-256 (secp256r1) ECDH keypair, 16-byte WebPush auth secret,
 * and RFC 8291 / RFC 8188 (aes128gcm) decryption for Telegram WebPush payloads.
 */
public final class WebPushCryptoManager {

    static final String PREFS_NAME = "puregram_webpush_keys";
    private static final String KEY_PRIVATE_PKCS8 = "ec_private_pkcs8";
    private static final String KEY_PUBLIC_UNCOMPRESSED = "ec_public_uncompressed";
    private static final String KEY_AUTH_SECRET = "webpush_auth_secret";

    private static final int P256_COORD_BYTES = 32;
    private static final int P256_UNCOMPRESSED_BYTES = 65;
    private static final int AUTH_SECRET_BYTES = 16;
    private static final int RFC8188_SALT_BYTES = 16;
    private static final int RFC8188_HEADER_FIXED_BYTES = 21; // 16 (salt) + 4 (rs) + 1 (idlen)
    private static final int GCM_TAG_BYTES = 16;
    private static final int GCM_NONCE_BYTES = 12;
    private static final int AES128_KEY_BYTES = 16;

    private static final byte[] INFO_WEBPUSH_PREFIX = "WebPush: info\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] INFO_CEK = "Content-Encoding: aes128gcm\0\u0001".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] INFO_NONCE = "Content-Encoding: nonce\0\u0001".getBytes(StandardCharsets.US_ASCII);

    private static final Object LOCK = new Object();
    private static ECPrivateKey cachedPrivateKey;
    private static byte[] cachedPublicKeyUncompressed;
    private static byte[] cachedAuthSecret;

    private WebPushCryptoManager() {
    }

    /**
     * Returns the local 65-byte uncompressed P-256 public key (0x04 || X || Y)
     * encoded as Base64URL without padding.
     */
    public static String getP256dhBase64Url() {
        synchronized (LOCK) {
            if (!ensureKeysInitializedLocked()) {
                return null;
            }
            return Base64.encodeToString(cachedPublicKeyUncompressed, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        }
    }

    /**
     * Returns the local 16-byte WebPush auth secret encoded as Base64URL without padding.
     */
    public static String getAuthBase64Url() {
        synchronized (LOCK) {
            if (!ensureKeysInitializedLocked()) {
                return null;
            }
            return Base64.encodeToString(cachedAuthSecret, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        }
    }

    /**
     * Decrypts an RFC 8291 (aes128gcm) WebPush payload using the local P-256 private key
     * and 16-byte auth secret.
     *
     * @return decrypted plaintext bytes, or {@code null} on any validation or crypto error.
     */
    public static byte[] decryptAes128Gcm(byte[] encryptedPayload) {
        if (encryptedPayload == null || encryptedPayload.length <= RFC8188_HEADER_FIXED_BYTES + P256_UNCOMPRESSED_BYTES + GCM_TAG_BYTES) {
            return null;
        }

        final ECPrivateKey localPrivateKey;
        final byte[] uaPublic;
        final byte[] authSecret;
        synchronized (LOCK) {
            if (!ensureKeysInitializedLocked()) {
                return null;
            }
            localPrivateKey = cachedPrivateKey;
            uaPublic = cachedPublicKeyUncompressed;
            authSecret = cachedAuthSecret;
        }

        try {
            // 1. Parse RFC 8188 header: salt(16) | rs(4) | idlen(1) | keyid(idlen)
            byte[] salt = Arrays.copyOfRange(encryptedPayload, 0, RFC8188_SALT_BYTES);
            long rs = ((encryptedPayload[16] & 0xFFL) << 24)
                    | ((encryptedPayload[17] & 0xFFL) << 16)
                    | ((encryptedPayload[18] & 0xFFL) << 8)
                    | (encryptedPayload[19] & 0xFFL);
            int idLen = encryptedPayload[20] & 0xFF;

            if (idLen != P256_UNCOMPRESSED_BYTES) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e("WebPushCryptoManager: unexpected keyid length " + idLen);
                }
                return null;
            }
            if (rs < GCM_TAG_BYTES + 2 || rs > Integer.MAX_VALUE) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e("WebPushCryptoManager: invalid record size rs=" + rs);
                }
                return null;
            }

            int ciphertextOffset = RFC8188_HEADER_FIXED_BYTES + idLen;
            if (encryptedPayload.length <= ciphertextOffset + GCM_TAG_BYTES) {
                return null;
            }

            byte[] asPublic = Arrays.copyOfRange(encryptedPayload, RFC8188_HEADER_FIXED_BYTES, ciphertextOffset);
            if (asPublic[0] != 0x04) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e("WebPushCryptoManager: server keyid is not uncompressed P-256 point");
                }
                return null;
            }

            // 2. Reconstruct server P-256 public key and compute ECDH shared secret
            ECPublicKey serverPublicKey = decodeUncompressedP256PublicKey(asPublic, localPrivateKey.getParams());
            KeyAgreement keyAgreement = KeyAgreement.getInstance("ECDH");
            keyAgreement.init(localPrivateKey);
            keyAgreement.doPhase(serverPublicKey, true);
            byte[] sharedSecret = keyAgreement.generateSecret();

            // 3. HKDF-SHA256 key derivation per RFC 8291
            byte[] prkKey = hmacSha256(authSecret, sharedSecret);

            byte[] keyInfo = new byte[INFO_WEBPUSH_PREFIX.length + uaPublic.length + asPublic.length + 1];
            int pos = 0;
            System.arraycopy(INFO_WEBPUSH_PREFIX, 0, keyInfo, pos, INFO_WEBPUSH_PREFIX.length);
            pos += INFO_WEBPUSH_PREFIX.length;
            System.arraycopy(uaPublic, 0, keyInfo, pos, uaPublic.length);
            pos += uaPublic.length;
            System.arraycopy(asPublic, 0, keyInfo, pos, asPublic.length);
            pos += asPublic.length;
            keyInfo[pos] = 0x01;

            byte[] ikm = hmacSha256(prkKey, keyInfo);
            byte[] prk = hmacSha256(salt, ikm);

            byte[] cekFull = hmacSha256(prk, INFO_CEK);
            byte[] cek = Arrays.copyOfRange(cekFull, 0, AES128_KEY_BYTES);

            byte[] nonceFull = hmacSha256(prk, INFO_NONCE);
            byte[] baseNonce = Arrays.copyOfRange(nonceFull, 0, GCM_NONCE_BYTES);

            // 4. Decrypt RFC 8188 records
            SecretKeySpec aesKey = new SecretKeySpec(cek, "AES");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            int offset = ciphertextOffset;
            long seq = 0;

            while (offset < encryptedPayload.length) {
                int remaining = encryptedPayload.length - offset;
                int recordLen = (int) Math.min(rs, remaining);
                boolean isLast = (offset + recordLen >= encryptedPayload.length);
                if (recordLen <= GCM_TAG_BYTES) {
                    return null;
                }

                byte[] recordNonce = deriveRecordNonce(baseNonce, seq);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BYTES * 8, recordNonce));
                byte[] decryptedRecord = cipher.doFinal(encryptedPayload, offset, recordLen);

                int unpaddedLen = findUnpaddedLength(decryptedRecord, isLast);
                if (unpaddedLen < 0) {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.e("WebPushCryptoManager: invalid RFC 8188 padding delimiter");
                    }
                    return null;
                }
                output.write(decryptedRecord, 0, unpaddedLen);

                offset += recordLen;
                seq++;
            }

            return output.toByteArray();
        } catch (Throwable t) {
            FileLog.e("WebPushCryptoManager: decryptAes128Gcm failed", t);
            return null;
        }
    }

    /**
     * Extracts the Telegram push JSON string from decrypted WebPush bytes.
     * Supports both raw UTF-8 JSON starting with '{' and 4-byte little-endian length-prefixed JSON.
     */
    public static String extractTelegramPushJson(byte[] decryptedBytes) {
        if (decryptedBytes == null || decryptedBytes.length == 0) {
            return null;
        }
        try {
            String direct = new String(decryptedBytes, StandardCharsets.UTF_8).trim();
            if (direct.startsWith("{")) {
                return direct;
            }
            if (decryptedBytes.length >= 4) {
                int len = (decryptedBytes[0] & 0xFF)
                        | ((decryptedBytes[1] & 0xFF) << 8)
                        | ((decryptedBytes[2] & 0xFF) << 16)
                        | ((decryptedBytes[3] & 0xFF) << 24);
                if (len > 0 && 4 + len <= decryptedBytes.length) {
                    String prefixed = new String(decryptedBytes, 4, len, StandardCharsets.UTF_8).trim();
                    if (prefixed.startsWith("{")) {
                        return prefixed;
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.e("WebPushCryptoManager: extractTelegramPushJson failed", t);
        }
        return null;
    }

    private static boolean ensureKeysInitializedLocked() {
        if (cachedPrivateKey != null && cachedPublicKeyUncompressed != null && cachedAuthSecret != null) {
            return true;
        }
        Context context = ApplicationLoader.applicationContext;
        if (context == null) {
            return false;
        }
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String privB64 = prefs.getString(KEY_PRIVATE_PKCS8, null);
            String pubB64 = prefs.getString(KEY_PUBLIC_UNCOMPRESSED, null);
            String authB64 = prefs.getString(KEY_AUTH_SECRET, null);

            if (privB64 != null && pubB64 != null && authB64 != null) {
                byte[] privBytes = Base64.decode(privB64, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
                byte[] pubBytes = Base64.decode(pubB64, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
                byte[] authBytes = Base64.decode(authB64, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
                if (pubBytes.length == P256_UNCOMPRESSED_BYTES && pubBytes[0] == 0x04 && authBytes.length == AUTH_SECRET_BYTES) {
                    KeyFactory kf = KeyFactory.getInstance("EC");
                    ECPrivateKey priv = (ECPrivateKey) kf.generatePrivate(new PKCS8EncodedKeySpec(privBytes));
                    cachedPrivateKey = priv;
                    cachedPublicKeyUncompressed = pubBytes;
                    cachedAuthSecret = authBytes;
                    return true;
                }
            }

            // Generate fresh P-256 keypair and 16-byte auth secret
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
            KeyPair kp = kpg.generateKeyPair();

            ECPrivateKey priv = (ECPrivateKey) kp.getPrivate();
            ECPublicKey pub = (ECPublicKey) kp.getPublic();
            byte[] pubUncompressed = encodeUncompressedP256PublicKey(pub);

            byte[] auth = new byte[AUTH_SECRET_BYTES];
            new SecureRandom().nextBytes(auth);

            prefs.edit()
                    .putString(KEY_PRIVATE_PKCS8, Base64.encodeToString(priv.getEncoded(), Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP))
                    .putString(KEY_PUBLIC_UNCOMPRESSED, Base64.encodeToString(pubUncompressed, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP))
                    .putString(KEY_AUTH_SECRET, Base64.encodeToString(auth, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP))
                    .commit();

            cachedPrivateKey = priv;
            cachedPublicKeyUncompressed = pubUncompressed;
            cachedAuthSecret = auth;
            return true;
        } catch (Throwable t) {
            FileLog.e("WebPushCryptoManager: failed to initialize keys", t);
            return false;
        }
    }

    private static byte[] encodeUncompressedP256PublicKey(ECPublicKey publicKey) {
        ECPoint w = publicKey.getW();
        byte[] x = toFixed32Bytes(w.getAffineX());
        byte[] y = toFixed32Bytes(w.getAffineY());
        byte[] out = new byte[P256_UNCOMPRESSED_BYTES];
        out[0] = 0x04;
        System.arraycopy(x, 0, out, 1, P256_COORD_BYTES);
        System.arraycopy(y, 0, out, 1 + P256_COORD_BYTES, P256_COORD_BYTES);
        return out;
    }

    private static ECPublicKey decodeUncompressedP256PublicKey(byte[] uncompressed, ECParameterSpec params) throws Exception {
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(uncompressed, 1, 1 + P256_COORD_BYTES));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(uncompressed, 1 + P256_COORD_BYTES, P256_UNCOMPRESSED_BYTES));
        ECPublicKeySpec spec = new ECPublicKeySpec(new ECPoint(x, y), params);
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(spec);
    }

    private static byte[] toFixed32Bytes(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length == P256_COORD_BYTES) {
            return raw;
        }
        byte[] out = new byte[P256_COORD_BYTES];
        if (raw.length > P256_COORD_BYTES) {
            System.arraycopy(raw, raw.length - P256_COORD_BYTES, out, 0, P256_COORD_BYTES);
        } else {
            System.arraycopy(raw, 0, out, P256_COORD_BYTES - raw.length, raw.length);
        }
        return out;
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] deriveRecordNonce(byte[] baseNonce, long seq) {
        byte[] nonce = Arrays.copyOf(baseNonce, GCM_NONCE_BYTES);
        for (int i = 0; i < 8; i++) {
            nonce[GCM_NONCE_BYTES - 1 - i] ^= (byte) ((seq >>> (i * 8)) & 0xFF);
        }
        return nonce;
    }

    private static int findUnpaddedLength(byte[] decryptedRecord, boolean isLast) {
        int i = decryptedRecord.length - 1;
        while (i >= 0 && decryptedRecord[i] == 0x00) {
            i--;
        }
        if (i < 0) {
            return -1;
        }
        byte expectedDelimiter = isLast ? (byte) 0x02 : (byte) 0x01;
        if (decryptedRecord[i] != expectedDelimiter) {
            return -1;
        }
        return i;
    }
}
