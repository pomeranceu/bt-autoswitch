package cz.btautoswitch;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The BLE WANT message; same bytes as linux/bt_autoswitch.py (see the BLE handoff design). */
final class Protocol {
    static final int COMPANY = 0xFFFF; // Bluetooth company ID reserved for testing; Windows sends the message here
    static final byte MAGIC = (byte) 0xB2; // first byte of a WANT, protocol version 2
    static final long MAX_SKEW = 60;
    /** The message travels as a 128-bit service UUID (all macOS can advertise); these match its first byte. */
    static final UUID UUID_PREFIX = new UUID(0xB200000000000000L, 0), UUID_MASK = new UUID(0xFF00000000000000L, 0);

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
        int age = (int) Math.min(Math.max(now - since, 0), 0xFFFF);
        byte[] body = ByteBuffer.allocate(9).put(MAGIC).putShort((short) sender).putInt((int) now).putShort((short) age).array();
        return ByteBuffer.allocate(16).put(body).put(mac(key, body)).array();
    }

    /** {sender, now, since} of a genuine WANT, else null. */
    static long[] parseWant(byte[] key, byte[] d) {
        if (d == null || d.length != 16 || d[0] != MAGIC) return null;
        if (!MessageDigest.isEqual(mac(key, Arrays.copyOf(d, 9)), Arrays.copyOfRange(d, 9, 16))) return null;
        ByteBuffer b = ByteBuffer.wrap(d, 1, 8);
        long sender = Short.toUnsignedLong(b.getShort()), now = Integer.toUnsignedLong(b.getInt());
        return new long[]{sender, now, now - Short.toUnsignedLong(b.getShort())};
    }

    static UUID toUuid(byte[] d) { ByteBuffer b = ByteBuffer.wrap(d); return new UUID(b.getLong(), b.getLong()); }

    static byte[] fromUuid(UUID u) {
        return ByteBuffer.allocate(16).putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits()).array();
    }

    private static byte[] mac(byte[] key, byte[] body) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return Arrays.copyOf(m.doFinal(body), 7);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Fresh, genuine WANTs from other devices, collected between ticks. */
    static final class Inbox {
        private final byte[] key;
        private final int me;
        private final Map<Long, Long> seen = new HashMap<>();
        private Long pending;

        Inbox(byte[] key, int me) { this.key = key; this.me = me & 0xFFFF; }

        synchronized void add(byte[] data, long wall) {
            long[] m = parseWant(key, data);
            if (m == null) return;
            long id = (m[0] << 32) | m[1];
            // a replayed or stale message must not take the headphones
            if (m[0] == me || Math.abs(wall - m[1]) > MAX_SKEW || seen.containsKey(id)) return;
            seen.values().removeIf(t -> wall - t >= 2 * MAX_SKEW);
            seen.put(id, wall);
            pending = pending == null ? m[2] : Math.max(pending, m[2]);
        }

        synchronized Long pop() { Long p = pending; pending = null; return p; }
    }
}
