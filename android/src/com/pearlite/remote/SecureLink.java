package com.pearlite.remote;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The phone's side of Pear Lite's protocol v2 (docs/phone-remote.md): pairing with SPAKE2
 * (RFC 9382) and an encrypted channel. It mirrors src/secure.rs in the desktop app.
 *
 * <p>A pairing is kept as one string, the credential: PC ID, phone ID and the shared key. It never
 * leaves the phone. All calls block.
 */
final class SecureLink {
    /** Sends one JSON request to the PC. */
    interface Http {
        Reply send(String method, String path, JSONObject body) throws IOException;
    }

    static final class Reply {
        final int status;
        final JSONObject json;

        Reply(int status, JSONObject json) {
            this.status = status;
            this.json = json == null ? new JSONObject() : json;
        }
    }

    /** The PC refused to pair, or isn't the PC that shows the PIN. */
    static final class PairingFailed extends IOException {
        /** {@code pairing_closed}, {@code invalid_pin}, {@code not_the_pc} or {@code old_version}. */
        final String code;

        PairingFailed(String code) {
            super(code);
            this.code = code;
        }
    }

    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] PHONE = "phone".getBytes(UTF_8);
    private static final int NONCE_LENGTH = 12;
    static final int API = 2;

    final String pcId;
    private final String phoneId;
    private final byte[] key;
    private String boot = "";
    private long last;

    private SecureLink(String pcId, String phoneId, byte[] key) {
        this.pcId = pcId;
        this.phoneId = phoneId;
        this.key = key;
    }

    /** The link for a stored credential, or null if it isn't one (such as a token from before v2). */
    static SecureLink from(String credential) {
        String[] parts = credential == null ? new String[0] : credential.split(":");
        if (parts.length != 4 || !parts[0].equals("v2") || !parts[3].matches("[0-9a-f]{64}")) return null;
        return new SecureLink(parts[1], parts[2], unhex(parts[3]));
    }

    // ------------------------------------------------------------- pairing

    /** Pairs with the PIN the PC shows and returns the credential to store. */
    static String pair(Http http, String pin, String phoneName) throws IOException {
        JSONObject info = http.send("GET", "/api/info", null).json;
        String pcId = info.optString("id", "");
        if (info.optInt("api") != API || !pcId.matches("[0-9a-f]{32}")) throw new PairingFailed("old_version");
        try {
            BigInteger w = password(pin, pcId);
            BigInteger x = new BigInteger(320, RANDOM).mod(P256.ORDER);
            byte[] pa = P256.encode(P256.add(P256.multiply(P256.G, x), P256.multiply(P256.M, w)));
            Reply started = http.send("POST", "/api/pair/start", json("name", phoneName, "pa", hex(pa)));
            check(started);
            byte[] pb = unhex(started.json.optString("pb"));
            BigInteger[] peer = P256.decode(pb);
            BigInteger[] shared = P256.multiply(P256.subtract(peer, P256.multiply(P256.N, w)), x);
            if (shared == null) throw new PairingFailed("not_the_pc");
            Agreed agreed = new Agreed(PHONE, pcId.getBytes(UTF_8), pa, pb, P256.encode(shared), w);

            Reply finished = http.send("POST", "/api/pair/finish",
                    json("session", started.json.optString("session"), "proof", hex(hmac(agreed.confirmA, agreed.transcript))));
            check(finished);
            // The PC proves that it knew the PIN too. Without this, any computer could answer.
            if (!MessageDigest.isEqual(hmac(agreed.confirmB, agreed.transcript), unhex(finished.json.optString("proof")))) {
                throw new PairingFailed("not_the_pc");
            }
            String phoneId = finished.json.optString("phone");
            if (!phoneId.matches("[0-9a-f]{32}")) throw new PairingFailed("not_the_pc");
            return "v2:" + pcId + ":" + phoneId + ":"
                    + hex(hkdf(new byte[0], agreed.shared, "PearLite device key".getBytes(UTF_8)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new PairingFailed("not_the_pc");
        }
    }

    private static void check(Reply reply) throws PairingFailed {
        if (reply.status == 200 && reply.json.optBoolean("ok")) return;
        throw new PairingFailed(reply.json.optString("error", "bad_request"));
    }

    private static BigInteger password(String pin, String pcId) throws GeneralSecurityException {
        return new BigInteger(1, hkdf("PearLite pairing v2".getBytes(UTF_8), pin.getBytes(UTF_8), pcId.getBytes(UTF_8)))
                .mod(P256.ORDER);
    }

    /** What both sides derive from a finished exchange. */
    static final class Agreed {
        final byte[] transcript, shared, confirmA, confirmB;

        Agreed(byte[] a, byte[] b, byte[] pa, byte[] pb, byte[] k, BigInteger w) throws GeneralSecurityException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (byte[] part : new byte[][]{a, b, pa, pb, k, P256.fixed(w)}) {
                byte[] length = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(part.length).array();
                out.write(length, 0, length.length);
                out.write(part, 0, part.length);
            }
            transcript = out.toByteArray();
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(transcript);
            shared = Arrays.copyOf(hash, 16);
            byte[] keys = hkdf(new byte[0], Arrays.copyOfRange(hash, 16, 32), "ConfirmationKeys".getBytes(UTF_8));
            confirmA = Arrays.copyOf(keys, 16);
            confirmB = Arrays.copyOfRange(keys, 16, 32);
        }
    }

    // ------------------------------------------------------------- encrypted requests

    /**
     * Sends {@code request} encrypted and returns the PC's decrypted reply. Status 401 means the PC
     * doesn't know this phone (any more), or isn't the paired PC. One at a time: request numbers
     * have to arrive in order.
     */
    synchronized Reply send(Http http, JSONObject request) throws IOException {
        if (boot.isEmpty()) boot = http.send("GET", "/api/info", null).json.optString("boot", "");
        Reply reply = attempt(http, request);
        String now = reply.json.optString("boot", "");
        if (reply.status == 401 && !now.isEmpty() && !now.equals(boot)) {
            // Pear Lite was restarted since the last request.
            boot = now;
            reply = attempt(http, request);
        }
        return reply;
    }

    private Reply attempt(Http http, JSONObject request) throws IOException {
        try {
            long n = last = Math.max(last + 1, System.currentTimeMillis());
            byte[] aad = (phoneId + "|" + n).getBytes(UTF_8);
            byte[] nonce = new byte[NONCE_LENGTH];
            RANDOM.nextBytes(nonce);
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, "phone to pc", nonce, aad).doFinal(request.toString().getBytes(UTF_8));
            byte[] data = Arrays.copyOf(nonce, NONCE_LENGTH + sealed.length);
            System.arraycopy(sealed, 0, data, NONCE_LENGTH, sealed.length);

            Reply reply = http.send("POST", "/api/secure", json("phone", phoneId, "n", n, "data", hex(data)));
            if (reply.status != 200) return reply;
            byte[] answer = unhex(reply.json.optString("data"));
            if (answer.length < NONCE_LENGTH) throw new IOException("bad reply");
            byte[] plain = cipher(Cipher.DECRYPT_MODE, "pc to phone", Arrays.copyOf(answer, NONCE_LENGTH), aad)
                    .doFinal(answer, NONCE_LENGTH, answer.length - NONCE_LENGTH);
            JSONObject inner = new JSONObject(new String(plain, UTF_8));
            return new Reply(inner.getInt("status"), inner.getJSONObject("body"));
        } catch (GeneralSecurityException | JSONException | IllegalArgumentException e) {
            throw new IOException("bad reply");
        }
    }

    private Cipher cipher(int mode, String direction, byte[] nonce, byte[] aad) throws GeneralSecurityException {
        byte[] derived = hkdf(boot.getBytes(UTF_8), key, direction.getBytes(UTF_8));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(derived, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        return cipher;
    }

    // ------------------------------------------------------------- helpers

    static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    /** HKDF-SHA256 (RFC 5869) with 32 bytes of output. */
    private static byte[] hkdf(byte[] salt, byte[] secret, byte[] info) throws GeneralSecurityException {
        byte[] extracted = hmac(salt.length == 0 ? new byte[32] : salt, secret);
        byte[] block = Arrays.copyOf(info, info.length + 1);
        block[info.length] = 1;
        return hmac(extracted, block);
    }

    private static JSONObject json(Object... pairs) {
        JSONObject out = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return out;
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }

    static byte[] unhex(String text) {
        if (!text.matches("([0-9a-fA-F]{2})*")) throw new IllegalArgumentException("not hex");
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    /**
     * Just enough P-256 for SPAKE2, which Android has no API for. Points are {x, y}, or null for
     * infinity. Not constant time: it only runs while pairing, on the user's own phone.
     */
    static final class P256 {
        private static final BigInteger P = big("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff");
        private static final BigInteger A = P.subtract(BigInteger.valueOf(3));
        private static final BigInteger B = big("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b");
        private static final BigInteger THREE = BigInteger.valueOf(3);
        static final BigInteger ORDER = big("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551");
        static final BigInteger[] G = {
                big("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"),
                big("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")};
        static final BigInteger[] M = decode(unhex("02886e2f97ace46e55ba9dd7242579f2993b64e16ef3dcab95afd497333d8fa12f"));
        static final BigInteger[] N = decode(unhex("03d8bbd6c639c62937b04d997f38c3770719c629d7014d49a24b4f98baa1292b49"));

        private static BigInteger big(String hex) {
            return new BigInteger(hex, 16);
        }

        static BigInteger[] add(BigInteger[] a, BigInteger[] b) {
            if (a == null) return b;
            if (b == null) return a;
            BigInteger slope;
            if (a[0].equals(b[0])) {
                if (a[1].add(b[1]).mod(P).signum() == 0) return null;
                slope = a[0].pow(2).multiply(THREE).add(A).multiply(a[1].shiftLeft(1).modInverse(P)).mod(P);
            } else {
                slope = b[1].subtract(a[1]).multiply(b[0].subtract(a[0]).modInverse(P)).mod(P);
            }
            BigInteger x = slope.pow(2).subtract(a[0]).subtract(b[0]).mod(P);
            return new BigInteger[]{x, slope.multiply(a[0].subtract(x)).subtract(a[1]).mod(P)};
        }

        static BigInteger[] subtract(BigInteger[] a, BigInteger[] b) {
            return add(a, b == null ? null : new BigInteger[]{b[0], P.subtract(b[1])});
        }

        static BigInteger[] multiply(BigInteger[] point, BigInteger by) {
            BigInteger[] result = null;
            for (int i = by.bitLength() - 1; i >= 0; i--) {
                result = add(result, result);
                if (by.testBit(i)) result = add(result, point);
            }
            return result;
        }

        static byte[] fixed(BigInteger value) {
            byte[] bytes = value.toByteArray();
            byte[] out = new byte[32];
            int length = Math.min(32, bytes.length);
            System.arraycopy(bytes, bytes.length - length, out, 32 - length, length);
            return out;
        }

        /** SEC1 uncompressed. */
        static byte[] encode(BigInteger[] point) {
            byte[] out = new byte[65];
            out[0] = 4;
            System.arraycopy(fixed(point[0]), 0, out, 1, 32);
            System.arraycopy(fixed(point[1]), 0, out, 33, 32);
            return out;
        }

        /** Reads a SEC1 point and rejects anything that isn't on the curve. */
        static BigInteger[] decode(byte[] bytes) {
            boolean compressed = bytes.length == 33 && (bytes[0] == 2 || bytes[0] == 3);
            if (!compressed && !(bytes.length == 65 && bytes[0] == 4)) throw new IllegalArgumentException("bad point");
            BigInteger x = new BigInteger(1, Arrays.copyOfRange(bytes, 1, 33));
            BigInteger square = x.pow(3).add(A.multiply(x)).add(B).mod(P);
            BigInteger y;
            if (compressed) {
                y = square.modPow(P.add(BigInteger.ONE).shiftRight(2), P);
                if (y.testBit(0) != (bytes[0] == 3)) y = P.subtract(y);
            } else {
                y = new BigInteger(1, Arrays.copyOfRange(bytes, 33, 65));
            }
            if (x.compareTo(P) >= 0 || y.compareTo(P) >= 0 || !y.pow(2).mod(P).equals(square)) {
                throw new IllegalArgumentException("bad point");
            }
            return new BigInteger[]{x, y};
        }

        private P256() {
        }
    }
}
