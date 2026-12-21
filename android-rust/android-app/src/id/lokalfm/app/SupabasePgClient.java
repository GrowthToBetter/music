package id.lokalfm.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Ultra-lightweight PostgreSQL Wire Protocol v3 client over native TLS (SCRAM-SHA-256 / MD5 / Cleartext).
 * - ZERO external jars (pure Java stdlib, compatible with Android API 24..35 & desktop JVM)
 * - Persistent pooled socket with auto-reconnect on PgBouncer idle timeout
 * - Connects Android directly to the unified Supabase PostgreSQL database (schema: music)
 *   with ZERO SQLite storage load on low-spec phones.
 */
public final class SupabasePgClient {
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;

    private String host;
    private int port;
    private String database;
    private String user;
    private String password;

    private Socket rawSock;
    private SSLSocket sslSock;
    private DataInputStream in;
    private OutputStream out;

    public SupabasePgClient(String databaseUrl) {
        configure(databaseUrl);
    }

    public synchronized void configure(String databaseUrl) {
        closeQuietly();
        if (databaseUrl == null || databaseUrl.trim().isEmpty()) {
            this.host = "";
            return;
        }
        try {
            String normalized = databaseUrl.trim();
            if (normalized.startsWith("postgres://")) {
                normalized = "postgresql://" + normalized.substring("postgres://".length());
            }
            URI uri = new URI(normalized);
            this.host = uri.getHost() != null ? uri.getHost() : "";
            this.port = uri.getPort() > 0 ? uri.getPort() : 5432;
            String p = uri.getPath();
            this.database = (p != null && p.length() > 1) ? p.substring(1) : "postgres";
            String ui = uri.getRawUserInfo();
            if (ui != null) {
                int colon = ui.indexOf(':');
                if (colon >= 0) {
                    this.user = URLDecoder.decode(ui.substring(0, colon), "UTF-8");
                    this.password = URLDecoder.decode(ui.substring(colon + 1), "UTF-8");
                } else {
                    this.user = URLDecoder.decode(ui, "UTF-8");
                    this.password = "";
                }
            } else {
                this.user = "postgres";
                this.password = "";
            }
        } catch (Throwable t) {
            this.host = "";
        }
    }

    public synchronized boolean isConfigured() {
        return host != null && !host.isEmpty() && user != null && !user.isEmpty();
    }

    public synchronized List<Map<String, String>> query(String sql) throws IOException {
        if (!isConfigured()) throw new IOException("DATABASE_URL Supabase belum diatur");
        try {
            ensureConnected();
            return executeSimpleQuery(sql);
        } catch (IOException firstErr) {
            // Reconnect once in case PgBouncer closed an idle socket or network switched
            closeQuietly();
            ensureConnected();
            return executeSimpleQuery(sql);
        }
    }

    public synchronized void exec(String sql) throws IOException {
        query(sql);
    }

    private void ensureConnected() throws IOException {
        if (sslSock != null && !sslSock.isClosed() && sslSock.isConnected() && in != null && out != null) {
            return;
        }
        closeQuietly();

        rawSock = new Socket();
        rawSock.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        rawSock.setSoTimeout(READ_TIMEOUT_MS);
        rawSock.setTcpNoDelay(true);

        // 1. PostgreSQL SSLRequest (len=8, code=80877103)
        OutputStream rawOut = rawSock.getOutputStream();
        byte[] sslReq = new byte[]{0, 0, 0, 8, 4, (byte) 0xd2, 0x16, 0x2f};
        rawOut.write(sslReq);
        rawOut.flush();

        int sslResp = rawSock.getInputStream().read();
        if (sslResp != 'S') {
            closeQuietly();
            throw new IOException("Supabase PostgreSQL menolak TLS (resp=" + sslResp + ")");
        }

        // 2. Upgrade to TLS socket
        SSLSocketFactory factory = buildSslFactory();
        sslSock = (SSLSocket) factory.createSocket(rawSock, host, port, true);
        sslSock.setSoTimeout(READ_TIMEOUT_MS);
        sslSock.startHandshake();

        in = new DataInputStream(new BufferedInputStream(sslSock.getInputStream(), 16384));
        out = sslSock.getOutputStream();

        // 3. StartupMessage (protocol 3.0)
        ByteArrayOutputStream startupBody = new ByteArrayOutputStream(128);
        writeInt32(startupBody, 196608);
        writeCString(startupBody, "user");
        writeCString(startupBody, user);
        writeCString(startupBody, "database");
        writeCString(startupBody, database);
        writeCString(startupBody, "client_encoding");
        writeCString(startupBody, "UTF8");
        startupBody.write(0);

        byte[] bodyBytes = startupBody.toByteArray();
        ByteArrayOutputStream frame = new ByteArrayOutputStream(bodyBytes.length + 4);
        writeInt32(frame, bodyBytes.length + 4);
        frame.write(bodyBytes);
        out.write(frame.toByteArray());
        out.flush();

        // 4. Authentication handshake loop until ReadyForQuery ('Z')
        handleAuthLoop();
    }

    private void handleAuthLoop() throws IOException {
        String clientNonce = "";
        String clientFirstBare = "";
        byte[] expectedServerSig = null;

        while (true) {
            int tag = in.read();
            if (tag == -1) throw new IOException("EOF saat autentikasi PostgreSQL");
            int len = in.readInt();
            byte[] payload = new byte[Math.max(0, len - 4)];
            in.readFully(payload);

            if (tag == 'R') {
                int authType = readInt32(payload, 0);
                if (authType == 0) {
                    // AuthenticationOk
                } else if (authType == 3) {
                    // CleartextPassword
                    sendTaggedString('p', password);
                } else if (authType == 5) {
                    // MD5Password
                    byte[] salt = new byte[4];
                    System.arraycopy(payload, 4, salt, 0, 4);
                    String md5Pass = computePgMd5(user, password, salt);
                    sendTaggedString('p', md5Pass);
                } else if (authType == 10) {
                    // AuthenticationSASL (SCRAM-SHA-256)
                    clientNonce = randomNonce();
                    clientFirstBare = "n=,r=" + clientNonce;
                    String clientFirst = "n,," + clientFirstBare;
                    byte[] cfBytes = clientFirst.getBytes(StandardCharsets.UTF_8);

                    ByteArrayOutputStream saslInit = new ByteArrayOutputStream(64 + cfBytes.length);
                    writeCString(saslInit, "SCRAM-SHA-256");
                    writeInt32(saslInit, cfBytes.length);
                    saslInit.write(cfBytes);
                    sendTaggedBytes('p', saslInit.toByteArray());
                } else if (authType == 11) {
                    // AuthenticationSASLContinue
                    String serverFirst = new String(payload, 4, payload.length - 4, StandardCharsets.UTF_8);
                    Map<String, String> kv = parseScramKv(serverFirst);
                    String fullNonce = kv.get("r");
                    String saltB64 = kv.get("s");
                    int iterations = Integer.parseInt(kv.get("i"));
                    if (fullNonce == null || !fullNonce.startsWith(clientNonce)) {
                        throw new IOException("SCRAM nonce mismatch");
                    }
                    byte[] salt = b64Decode(saltB64);
                    byte[] saltedPassword = pbkdf2HmacSha256(password.getBytes(StandardCharsets.UTF_8), salt, iterations);
                    byte[] clientKey = hmacSha256(saltedPassword, "Client Key".getBytes(StandardCharsets.UTF_8));
                    byte[] storedKey = sha256(clientKey);

                    String clientFinalNoProof = "c=biws,r=" + fullNonce;
                    String authMessage = clientFirstBare + "," + serverFirst + "," + clientFinalNoProof;
                    byte[] authMsgBytes = authMessage.getBytes(StandardCharsets.UTF_8);

                    byte[] clientSig = hmacSha256(storedKey, authMsgBytes);
                    byte[] clientProof = xorBytes(clientKey, clientSig);

                    byte[] serverKey = hmacSha256(saltedPassword, "Server Key".getBytes(StandardCharsets.UTF_8));
                    expectedServerSig = hmacSha256(serverKey, authMsgBytes);

                    String clientFinal = clientFinalNoProof + ",p=" + b64Encode(clientProof);
                    sendTaggedBytes('p', clientFinal.getBytes(StandardCharsets.UTF_8));
                } else if (authType == 12) {
                    // AuthenticationSASLFinal
                    String serverFinal = new String(payload, 4, payload.length - 4, StandardCharsets.UTF_8);
                    Map<String, String> kv = parseScramKv(serverFinal);
                    String v = kv.get("v");
                    if (expectedServerSig == null || v == null || !v.equals(b64Encode(expectedServerSig))) {
                        throw new IOException("SCRAM server signature verification failed");
                    }
                } else {
                    throw new IOException("Auth PostgreSQL tidak didukung: " + authType);
                }
            } else if (tag == 'E') {
                throw new IOException("PostgreSQL Auth Error: " + parseErrorMessage(payload));
            } else if (tag == 'Z') {
                return; // ReadyForQuery
            }
            // Ignore 'S' (ParameterStatus), 'K' (BackendKeyData), 'N' (Notice)
        }
    }

    private List<Map<String, String>> executeSimpleQuery(String sql) throws IOException {
        sendTaggedString('Q', sql);

        List<String> columns = new ArrayList<>();
        List<Map<String, String>> rows = new ArrayList<>();
        String errorMsg = null;

        while (true) {
            int tag = in.read();
            if (tag == -1) throw new IOException("EOF saat membaca hasil query PostgreSQL");
            int len = in.readInt();
            byte[] payload = new byte[Math.max(0, len - 4)];
            in.readFully(payload);

            if (tag == 'T') {
                // RowDescription
                columns.clear();
                int count = readInt16(payload, 0);
                int pos = 2;
                for (int i = 0; i < count; i++) {
                    int end = pos;
                    while (end < payload.length && payload[end] != 0) end++;
                    columns.add(new String(payload, pos, end - pos, StandardCharsets.UTF_8));
                    pos = end + 1 + 18; // skip tableOid(4)+colAttr(2)+typeOid(4)+typeSize(2)+typeMod(4)+fmt(2)
                }
            } else if (tag == 'D') {
                // DataRow
                int count = readInt16(payload, 0);
                int pos = 2;
                Map<String, String> row = new HashMap<>(Math.max(4, count * 2));
                for (int i = 0; i < count; i++) {
                    int vlen = readInt32(payload, pos);
                    pos += 4;
                    String colName = i < columns.size() ? columns.get(i) : ("col_" + i);
                    if (vlen < 0) {
                        row.put(colName, null);
                    } else {
                        String val = new String(payload, pos, vlen, StandardCharsets.UTF_8);
                        pos += vlen;
                        row.put(colName, val);
                    }
                }
                rows.add(row);
            } else if (tag == 'E') {
                errorMsg = parseErrorMessage(payload);
            } else if (tag == 'Z') {
                if (errorMsg != null) throw new IOException("SQL Error: " + errorMsg);
                return rows;
            }
        }
    }

    public synchronized void closeQuietly() {
        try { if (out != null) { out.write(new byte[]{'X', 0, 0, 0, 4}); out.flush(); } } catch (Throwable ignored) {}
        try { if (in != null) in.close(); } catch (Throwable ignored) {}
        try { if (out != null) out.close(); } catch (Throwable ignored) {}
        try { if (sslSock != null) sslSock.close(); } catch (Throwable ignored) {}
        try { if (rawSock != null) rawSock.close(); } catch (Throwable ignored) {}
        in = null;
        out = null;
        sslSock = null;
        rawSock = null;
    }

    public static String sqlLit(String s) {
        if (s == null) return "''";
        String clean = s.replace("\0", "");
        return "'" + clean.replace("'", "''") + "'";
    }

    private void sendTaggedString(char tag, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream buf = new ByteArrayOutputStream(bytes.length + 6);
        buf.write((byte) tag);
        writeInt32(buf, bytes.length + 5);
        buf.write(bytes);
        buf.write(0);
        out.write(buf.toByteArray());
        out.flush();
    }

    private void sendTaggedBytes(char tag, byte[] payload) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(payload.length + 5);
        buf.write((byte) tag);
        writeInt32(buf, payload.length + 4);
        buf.write(payload);
        out.write(buf.toByteArray());
        out.flush();
    }

    private static SSLSocketFactory buildSslFactory() throws IOException {
        try {
            // Matches server/db.js: ssl: { rejectUnauthorized: false } so Supabase pooler certs work on API 24..35
            SSLContext sc = SSLContext.getInstance("TLS");
            TrustManager[] tm = new TrustManager[]{
                new X509TrustManager() {
                    @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
                    @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }
            };
            sc.init(null, tm, new SecureRandom());
            return sc.getSocketFactory();
        } catch (Throwable t) {
            throw new IOException("TLS init failed: " + t.getMessage(), t);
        }
    }

    private static String parseErrorMessage(byte[] payload) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < payload.length && payload[i] != 0) {
            char code = (char) payload[i++];
            int start = i;
            while (i < payload.length && payload[i] != 0) i++;
            String val = new String(payload, start, i - start, StandardCharsets.UTF_8);
            i++; // skip NUL
            if (code == 'M' || code == 'C' || code == 'D') {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(code).append(':').append(val);
            }
        }
        return sb.toString();
    }

    private static Map<String, String> parseScramKv(String s) {
        Map<String, String> m = new HashMap<>();
        for (String part : s.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) m.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return m;
    }

    private static String randomNonce() {
        byte[] b = new byte[18];
        new SecureRandom().nextBytes(b);
        return b64Encode(b);
    }

    private static byte[] sha256(byte[] data) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Throwable t) {
            throw new IOException(t);
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] msg) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(msg);
        } catch (Throwable t) {
            throw new IOException(t);
        }
    }

    // Pure PBKDF2-HMAC-SHA256 (works identically on Android API 24..35 without provider quirks)
    private static byte[] pbkdf2HmacSha256(byte[] password, byte[] salt, int iterations) throws IOException {
        byte[] saltPlusOne = new byte[salt.length + 4];
        System.arraycopy(salt, 0, saltPlusOne, 0, salt.length);
        saltPlusOne[salt.length + 3] = 1;
        byte[] u = hmacSha256(password, saltPlusOne);
        byte[] result = u.clone();
        for (int i = 1; i < iterations; i++) {
            u = hmacSha256(password, u);
            for (int j = 0; j < result.length; j++) result[j] ^= u[j];
        }
        return result;
    }

    private static byte[] xorBytes(byte[] a, byte[] b) {
        byte[] out = new byte[a.length];
        for (int i = 0; i < a.length; i++) out[i] = (byte) (a[i] ^ b[i]);
        return out;
    }

    private static String computePgMd5(String user, String password, byte[] salt) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            String inner = toHex(md.digest((password + user).getBytes(StandardCharsets.UTF_8)));
            md.reset();
            md.update(inner.getBytes(StandardCharsets.UTF_8));
            md.update(salt);
            return "md5" + toHex(md.digest());
        } catch (Throwable t) {
            throw new IOException(t);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    // Minimal RFC 4648 Base64 (API 24 safe without java.util.Base64 or android.util.Base64 dependency)
    private static final char[] B64_ENC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int[] B64_DEC = new int[128];
    static {
        for (int i = 0; i < B64_DEC.length; i++) B64_DEC[i] = -1;
        for (int i = 0; i < B64_ENC.length; i++) B64_DEC[B64_ENC[i]] = i;
    }

    private static String b64Encode(byte[] src) {
        StringBuilder sb = new StringBuilder(((src.length + 2) / 3) * 4);
        int i = 0;
        while (i < src.length) {
            int b0 = src[i++] & 0xFF;
            int b1 = i < src.length ? (src[i++] & 0xFF) : -1;
            int b2 = i < src.length ? (src[i++] & 0xFF) : -1;
            sb.append(B64_ENC[b0 >>> 2]);
            sb.append(B64_ENC[((b0 & 0x03) << 4) | (b1 >= 0 ? (b1 >>> 4) : 0)]);
            sb.append(b1 >= 0 ? B64_ENC[((b1 & 0x0F) << 2) | (b2 >= 0 ? (b2 >>> 6) : 0)] : '=');
            sb.append(b2 >= 0 ? B64_ENC[b2 & 0x3F] : '=');
        }
        return sb.toString();
    }

    private static byte[] b64Decode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream((s.length() * 3) / 4);
        int buf = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=' || c >= 128) continue;
            int v = B64_DEC[c];
            if (v < 0) continue;
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >>> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    private static void writeInt32(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeCString(ByteArrayOutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.write(0);
    }

    private static int readInt16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readInt32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
            | ((b[off + 1] & 0xFF) << 16)
            | ((b[off + 2] & 0xFF) << 8)
            | (b[off + 3] & 0xFF);
    }
}
