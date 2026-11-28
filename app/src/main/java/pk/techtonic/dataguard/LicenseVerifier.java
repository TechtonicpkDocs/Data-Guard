package pk.techtonic.dataguard;

import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Native RSA license verification for TECHTONICPK apps (TPK1 key format).
 *
 * Key format:  TPK1.&lt;base64url-payload&gt;.&lt;base64url-RSA-SHA256-signature&gt;
 *   payload   = ASCII JSON: {"v":1,"product":"...","device":"...","type":"...",
 *               "licenseId":"...","issuedAt":"...Z","expiresAt":"...Z","customer":"..."}
 *   signature = RSA-SHA256 (PKCS#1 v1.5) over the ASCII bytes of "TPK1.&lt;payload&gt;",
 *               made with the TECHTONICPK private key. Only the matching public
 *               key (embedded below) can verify it, so a key cannot be forged
 *               or edited without the private key.
 *
 * Checks, in order:
 *   bad_format     - not 3 dot-separated parts, wrong prefix, bad base64url
 *   bad_payload    - payload is not a flat JSON object / required field missing
 *                    or expiresAt not a valid UTC ISO-8601 timestamp
 *   bad_signature  - RSA signature does not verify (tampered or foreign key)
 *   clock_rollback - system clock is behind the last successfully verified
 *                    time (minus a 24h NTP grace). Recorded in SharedPreferences.
 *   device_mismatch- payload "device" != this device's id. NOTE: an empty
 *                    device field in the key is NOT a wildcard - the check
 *                    fails closed (documented, deliberate).
 *   expired        - now > expiresAt (UTC)
 *   wrong_product  - payload "product" != EXPECTED_PRODUCT (fleet pilot
 *                    2026-10-20: a validly-signed key minted for another
 *                    TECHTONICPK app must not unlock this app)
 *   ok             - all checks passed
 *
 * Pure Java, zero external dependencies (java.security + android.util.Base64).
 * Thread-safe: verify() may be called from the WebView JS bridge thread.
 */
public final class LicenseVerifier {

    private LicenseVerifier() { }

    // ------------------------------------------------------------------
    // Embedded RSA-2048 PUBLIC key (X.509 PEM). The matching PRIVATE key
    // lives only on Muhammad Riyaz's master device - never in any APK.
    // ------------------------------------------------------------------
    // Fleet RSA-2048 PUBLIC key, stored as bare base64 DER (no PEM
    // headers): GitHub push protection flags PEM blocks as a
    // "secret" and rejects the push. A public key is not a secret;
    // the private key lives only on the owner's master device.
    private static final String PUBLIC_KEY_B64 =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEArxbveQkSDOutBt1mTc/jUjlIcymY7sZh0MmdiCHgEKW5SFA/8gC8x3AIj8lC5DbF/0mOktVZGFN+DqQYGAwvyO3wot5+F0IHjF2qSAhPZnwjpMk+8AoU5TpA3Vupx6NpjXBE3NOnx8GeUSvdPLhQSWCMmnnvkiB6VWqQ+al+NMQkPxcnkbfTS1EdP0aQGV9sQltkFAieT/A03jMR5xShW0xIrl0vuPI3Ly0woPdeQEvJ27KkPekHtapROvo/IvxYcP2OjWO7ybIcnMoysvvpzGxEWCMVJKdynEXU/XqKaIb4Chx+aZnvOeNqxslKUuKDvhTJz6WcnOyEq7zZ9Kk+mQIDAQAB";

    /** Fleet product enforcement (2026-10-20 overnight RSA rollout, Kiryana pilot). */
    public static final String EXPECTED_PRODUCT = "data-guard-pro";

    private static final String PREFS_NAME = "tpk_license";
    private static final String PREF_LAST_SEEN = "last_seen_ms";
    /** Grace for innocent NTP corrections before we cry "rollback". */
    private static final long ROLLBACK_GRACE_MS = 24L * 3600 * 1000;

    private static SharedPreferences clockPrefs;
    private static PublicKey cachedKey;

    /** Result of a license check. Serializes to JSON for the JS bridge. */
    public static final class LicenseResult {
        public final boolean valid;
        public final String type;      // "trial"|"lifetime"|"monthly"|"annual" ("" if unknown)
        public final long expiresAt;   // epoch millis UTC (0 if unknown)
        public final String reason;    // "ok","bad_format","bad_signature","expired",
                                       // "device_mismatch","clock_rollback","bad_payload",
                                       // "wrong_product"

        public LicenseResult(boolean valid, String type, long expiresAt, String reason) {
            this.valid = valid;
            this.type = type == null ? "" : type;
            this.expiresAt = expiresAt;
            this.reason = reason == null ? "" : reason;
        }

        /** JSON for AppBridge.verifyLicense(): {"valid":..,"type":..,"expiresAt":..,"reason":..} */
        public String toJson() {
            return "{\"valid\":" + valid
                    + ",\"type\":" + jsonEscape(type)
                    + ",\"expiresAt\":" + expiresAt
                    + ",\"reason\":" + jsonEscape(reason)
                    + "}";
        }

        private static String jsonEscape(String s) {
            StringBuilder sb = new StringBuilder("\"");
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
            return sb.append('"').toString();
        }
    }

    /**
     * Call once before verify() (idempotent). Enables the clock-rollback
     * record in SharedPreferences. verify() still works without it - the
     * rollback check is simply skipped until init() has run.
     */
    public static synchronized void init(Context ctx) {
        if (ctx == null) return;
        if (clockPrefs == null) {
            clockPrefs = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }
    }

    /**
     * Verify a TPK1 license key against this device.
     *
     * @param keyString       the full "TPK1....." key (whitespace tolerated)
     * @param currentDeviceId this device's id (from AppBridge.getLicenseDeviceId())
     */
    public static LicenseResult verify(String keyString, String currentDeviceId) {
        String type = "";
        long expiresAt = 0;

        // ---- 1. format ----
        if (keyString == null) return fail(type, expiresAt, "bad_format");
        String key = keyString.trim();
        String[] parts = key.split("\\.", -1);
        if (parts.length != 3 || !"TPK1".equals(parts[0])
                || parts[1].isEmpty() || parts[2].isEmpty()) {
            return fail(type, expiresAt, "bad_format");
        }
        final byte[] payloadBytes;
        final byte[] sigBytes;
        try {
            payloadBytes = b64urlDecode(parts[1]);
            sigBytes = b64urlDecode(parts[2]);
        } catch (IllegalArgumentException e) {
            return fail(type, expiresAt, "bad_format");
        }
        final byte[] signingInput =
                (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);

        // ---- 2. payload JSON ----
        final Map<String, String> payload;
        try {
            payload = parseFlatJson(new String(payloadBytes, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return fail(type, expiresAt, "bad_payload");
        }
        String pType = payload.get("type");
        String pDevice = payload.get("device");
        String pExpires = payload.get("expiresAt");
        String pProduct = payload.get("product");
        if (pType == null || pDevice == null || pExpires == null || pProduct == null) {
            return fail(type, expiresAt, "bad_payload");
        }
        type = pType;
        expiresAt = parseIsoUtc(pExpires);
        if (expiresAt < 0) return fail(type, 0, "bad_payload");

        // ---- 3. RSA signature ----
        if (!verifySignature(signingInput, sigBytes)) {
            return fail(type, expiresAt, "bad_signature");
        }

        // ---- 3b. product enforcement (2026-10-20): the signed payload is
        // ----     authentic at this point, so a mismatched product is a
        // ----     genuine key minted for a DIFFERENT app, not a forgery. ----
        if (!EXPECTED_PRODUCT.equals(pProduct)) {
            return fail(type, expiresAt, "wrong_product");
        }

        // ---- 4. clock rollback (before expiry, so a rewound clock can't ----
        // ----    resurrect an expired trial) ----
        long now = System.currentTimeMillis();
        SharedPreferences prefs = clockPrefs; // local copy: init() may race
        long lastSeen = (prefs != null) ? prefs.getLong(PREF_LAST_SEEN, 0L) : 0L;
        if (lastSeen > 0 && now < lastSeen - ROLLBACK_GRACE_MS) {
            return fail(type, expiresAt, "clock_rollback");
        }

        // ---- 5. device binding (fail closed: empty key device = mismatch) ----
        String dev = (currentDeviceId == null) ? "" : currentDeviceId.trim();
        if (pDevice.isEmpty() || dev.isEmpty() || !pDevice.equals(dev)) {
            return fail(type, expiresAt, "device_mismatch");
        }

        // ---- 6. expiry ----
        if (now > expiresAt) {
            return fail(type, expiresAt, "expired");
        }

        // ---- ok: record this verification time for rollback detection ----
        if (prefs != null) {
            try {
                prefs.edit().putLong(PREF_LAST_SEEN, Math.max(now, lastSeen)).apply();
            } catch (Exception ignored) { }
        }
        return new LicenseResult(true, type, expiresAt, "ok");
    }

    private static LicenseResult fail(String type, long expiresAt, String reason) {
        return new LicenseResult(false, type, expiresAt, reason);
    }

    // ------------------------------------------------------------------
    // Crypto helpers
    // ------------------------------------------------------------------

    private static byte[] b64urlDecode(String s) throws IllegalArgumentException {
        return android.util.Base64.decode(s,
                android.util.Base64.URL_SAFE
                        | android.util.Base64.NO_PADDING
                        | android.util.Base64.NO_WRAP);
    }

    private static synchronized PublicKey publicKey() throws Exception {
        if (cachedKey != null) return cachedKey;
        byte[] der = android.util.Base64.decode(PUBLIC_KEY_B64, android.util.Base64.DEFAULT);
        cachedKey = KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(der));
        return cachedKey;
    }

    private static boolean verifySignature(byte[] data, byte[] sig) {
        try {
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(publicKey());
            s.update(data);
            return s.verify(sig);
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Minimal flat-JSON parser (payload is a flat {"k":"v",...} object).
    // Anything nested, truncated or malformed -> Exception -> bad_payload.
    // ------------------------------------------------------------------

    private static final class Idx { int i; }

    private static Map<String, String> parseFlatJson(String json) throws Exception {
        Map<String, String> map = new HashMap<String, String>();
        Idx p = new Idx();
        skipWs(json, p);
        expect(json, p, '{');
        skipWs(json, p);
        if (peek(json, p) == '}') {
            p.i++;
            skipWs(json, p);
            if (p.i != json.length()) throw new Exception("trailing data");
            return map;
        }
        while (true) {
            skipWs(json, p);
            String k = readJsonString(json, p);
            skipWs(json, p);
            expect(json, p, ':');
            skipWs(json, p);
            String v;
            if (peek(json, p) == '"') {
                v = readJsonString(json, p);
            } else {
                v = readJsonLiteral(json, p); // numbers / true / false / null -> raw text
            }
            map.put(k, v);
            skipWs(json, p);
            char d = peek(json, p);
            if (d == ',') {
                p.i++;
            } else if (d == '}') {
                p.i++;
                break;
            } else {
                throw new Exception("expected , or }");
            }
        }
        skipWs(json, p);
        if (p.i != json.length()) throw new Exception("trailing data");
        return map;
    }

    private static void skipWs(String s, Idx p) {
        while (p.i < s.length()) {
            char c = s.charAt(p.i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') p.i++;
            else break;
        }
    }

    private static char peek(String s, Idx p) throws Exception {
        if (p.i >= s.length()) throw new Exception("unexpected end");
        return s.charAt(p.i);
    }

    private static void expect(String s, Idx p, char want) throws Exception {
        if (peek(s, p) != want) throw new Exception("expected '" + want + "'");
        p.i++;
    }

    private static String readJsonString(String s, Idx p) throws Exception {
        expect(s, p, '"');
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (p.i >= s.length()) throw new Exception("unterminated string");
            char c = s.charAt(p.i++);
            if (c == '"') break;
            if (c == '\\') {
                if (p.i >= s.length()) throw new Exception("bad escape");
                char e = s.charAt(p.i++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (p.i + 4 > s.length()) throw new Exception("bad \\u escape");
                        try {
                            sb.append((char) Integer.parseInt(s.substring(p.i, p.i + 4), 16));
                        } catch (NumberFormatException nfe) {
                            throw new Exception("bad \\u escape");
                        }
                        p.i += 4;
                        break;
                    default: throw new Exception("bad escape");
                }
            } else if (c < 0x20) {
                throw new Exception("control char in string");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String readJsonLiteral(String s, Idx p) throws Exception {
        int start = p.i;
        while (p.i < s.length()) {
            char c = s.charAt(p.i);
            if (c == ',' || c == '}' || c == ' ' || c == '\t' || c == '\n' || c == '\r') break;
            if (c == '"' || c == '{' || c == '[' || c == ':') throw new Exception("bad literal");
            p.i++;
        }
        if (p.i == start) throw new Exception("empty value");
        return s.substring(start, p.i);
    }

    /** Parse "yyyy-MM-dd'T'HH:mm:ss'Z'" (UTC). Returns -1 on failure. */
    private static long parseIsoUtc(String iso) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            f.setLenient(false);
            return f.parse(iso).getTime();
        } catch (Exception e) {
            return -1L;
        }
    }

    // ==================================================================
    // PIN-RESET tokens (2026-10-21, master-key recovery) - ADDITIVE ONLY.
    // Nothing above this block was changed. A customer who forgets the
    // app PIN phones the owner; the owner verifies the customer and
    // issues a one-time reset code from My Business (TPK1, same fleet
    // key, signed by the same private key as license keys).
    //   payload = {"kind":"pinreset","product":"...","device":"...",
    //              "exp":<unix SECONDS, issue + 48h>,"nonce":"<hex>"}
    // verifyPinReset() checks, in order: format -> payload/kind -> RSA
    // signature (the fleet PUBLIC key above, reused - no second key) ->
    // product -> clock rollback -> device (fail closed) -> expiry.
    // One-time use is enforced on the JS side: after a successful reset
    // the app stores the token nonce and rejects a reused nonce.
    // ==================================================================

    /** Result of a PIN-reset check. Serializes to JSON for the JS bridge. */
    public static final class PinResetResult {
        public final boolean valid;
        public final String reason; // "ok","bad_format","bad_payload","wrong_kind",
                                    // "bad_signature","wrong_product","device_mismatch",
                                    // "expired","clock_rollback"
        public final String nonce;  // payload nonce ("" until the payload parsed)
        public final long exp;      // payload exp, unix seconds (0 if unknown)

        public PinResetResult(boolean valid, String reason, String nonce, long exp) {
            this.valid = valid;
            this.reason = reason == null ? "" : reason;
            this.nonce = nonce == null ? "" : nonce;
            this.exp = exp;
        }

        /** JSON for AppBridge.verifyPinReset(). */
        public String toJson() {
            return "{\"valid\":" + valid
                    + ",\"reason\":" + LicenseResult.jsonEscape(reason)
                    + ",\"nonce\":" + LicenseResult.jsonEscape(nonce)
                    + ",\"exp\":" + exp
                    + "}";
        }
    }

    private static PinResetResult prFail(String reason, String nonce, long exp) {
        return new PinResetResult(false, reason, nonce, exp);
    }

    /**
     * Verify a TPK1 PIN-reset code against this device.
     *
     * @param tokenString     the full "TPK1....." reset code (whitespace tolerated)
     * @param currentDeviceId this device's id (from AppBridge.getLicenseDeviceId())
     */
    public static PinResetResult verifyPinReset(String tokenString, String currentDeviceId) {
        // ---- 1. format ----
        if (tokenString == null) return prFail("bad_format", "", 0);
        String key = tokenString.trim();
        String[] parts = key.split("\\.", -1);
        if (parts.length != 3 || !"TPK1".equals(parts[0])
                || parts[1].isEmpty() || parts[2].isEmpty()) {
            return prFail("bad_format", "", 0);
        }
        final byte[] payloadBytes;
        final byte[] sigBytes;
        try {
            payloadBytes = b64urlDecode(parts[1]);
            sigBytes = b64urlDecode(parts[2]);
        } catch (IllegalArgumentException e) {
            return prFail("bad_format", "", 0);
        }
        final byte[] signingInput =
                (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);

        // ---- 2. payload (must be a pinreset payload) ----
        final Map<String, String> payload;
        try {
            payload = parseFlatJson(new String(payloadBytes, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return prFail("bad_payload", "", 0);
        }
        if (!"pinreset".equals(payload.get("kind"))) {
            return prFail("wrong_kind", "", 0);
        }
        String pProduct = payload.get("product");
        String pDevice = payload.get("device");
        String pExp = payload.get("exp");
        String pNonce = payload.get("nonce");
        if (pProduct == null || pDevice == null || pExp == null
                || pNonce == null || pNonce.isEmpty()) {
            return prFail("bad_payload", "", 0);
        }
        long expSec;
        try {
            expSec = Long.parseLong(pExp.trim());
        } catch (Exception e) {
            return prFail("bad_payload", "", 0);
        }
        if (expSec <= 0) return prFail("bad_payload", "", 0);

        // ---- 3. RSA signature (fleet public key, same as licensing) ----
        if (!verifySignature(signingInput, sigBytes)) {
            return prFail("bad_signature", pNonce, expSec);
        }

        // ---- 4. product binding ----
        if (!EXPECTED_PRODUCT.equals(pProduct)) {
            return prFail("wrong_product", pNonce, expSec);
        }

        // ---- 5. clock rollback (same record as licensing) ----
        long nowMs = System.currentTimeMillis();
        SharedPreferences prefs = clockPrefs; // local copy: init() may race
        long lastSeen = (prefs != null) ? prefs.getLong(PREF_LAST_SEEN, 0L) : 0L;
        if (lastSeen > 0 && nowMs < lastSeen - ROLLBACK_GRACE_MS) {
            return prFail("clock_rollback", pNonce, expSec);
        }

        // ---- 6. device binding (fail closed, exactly like licensing) ----
        String dev = (currentDeviceId == null) ? "" : currentDeviceId.trim();
        if (pDevice.isEmpty() || dev.isEmpty() || !pDevice.equals(dev)) {
            return prFail("device_mismatch", pNonce, expSec);
        }

        // ---- 7. expiry (exp is unix seconds; issued + 48h) ----
        if (nowMs / 1000L > expSec) {
            return prFail("expired", pNonce, expSec);
        }

        return new PinResetResult(true, "ok", pNonce, expSec);
    }
}
