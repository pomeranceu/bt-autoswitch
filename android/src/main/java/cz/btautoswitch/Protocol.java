package cz.btautoswitch;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The BLE WANT message; same bytes as linux/bt_autoswitch.py (see the BLE handoff design). */
final class Protocol {
    static final int COMPANY = 0xFFFF; // Bluetooth company ID reserved for testing
    static final byte[] MAGIC = {0x42, 0x11}; // 'B', protocol version 1 + type WANT
    static final long MAX_SKEW = 60;

    static byte[] key(String code) {
        StringBuilder norm = new StringBuilder();
        for (char c : code.toUpperCase().toCharArray())
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) norm.append(c);
        try {
            return MessageDigest.getInstance("SHA-256")
                .digest(("bt-autoswitch v1:" + norm).getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static byte[] packWant(byte[] key, int sender, long now, long since) {
        byte[] body = ByteBuffer.allocate(14).put(MAGIC).putInt(sender).putInt((int) now).putInt((int) since).array();
        return ByteBuffer.allocate(22).put(body).put(mac(key, body)).array();
    }

    /** {sender, now, since} of a genuine WANT, else null. */
    static long[] parseWant(byte[] key, byte[] d) {
        if (d == null || d.length != 22 || d[0] != MAGIC[0] || d[1] != MAGIC[1]) return null;
        if (!MessageDigest.isEqual(mac(key, Arrays.copyOf(d, 14)), Arrays.copyOfRange(d, 14, 22))) return null;
        ByteBuffer b = ByteBuffer.wrap(d, 2, 12);
        return new long[]{Integer.toUnsignedLong(b.getInt()), Integer.toUnsignedLong(b.getInt()), Integer.toUnsignedLong(b.getInt())};
    }

    private static byte[] mac(byte[] key, byte[] body) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return Arrays.copyOf(m.doFinal(body), 8);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Fresh, genuine WANTs from other devices, collected between ticks. */
    static final class Inbox {
        private final byte[] key;
        private final int me;
        private final Map<Long, Long> seen = new HashMap<>();
        private Long pending;

        Inbox(byte[] key, int me) { this.key = key; this.me = me; }

        synchronized void add(byte[] data, long wall) {
            long[] m = parseWant(key, data);
            if (m == null) return;
            long id = (m[0] << 32) | m[1];
            // a replayed or stale message must not take the headphones
            if (m[0] == Integer.toUnsignedLong(me) || Math.abs(wall - m[1]) > MAX_SKEW || seen.containsKey(id)) return;
            seen.values().removeIf(t -> wall - t >= 2 * MAX_SKEW);
            seen.put(id, wall);
            pending = pending == null ? m[2] : Math.max(pending, m[2]);
        }

        synchronized Long pop() { Long p = pending; pending = null; return p; }
    }
}
