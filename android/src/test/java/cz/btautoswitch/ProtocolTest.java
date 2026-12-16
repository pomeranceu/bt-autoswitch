package cz.btautoswitch;

import static org.junit.Assert.*;

import org.junit.Test;

public class ProtocolTest {
    static final byte[] KEY = Protocol.key("ABCD-EFGH-JKLM-NPQR");

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    @Test public void sameBytesAsLinux() {
        // VECTOR in linux/test_bt_autoswitch.py
        assertEquals("b201026b49d200000a0409eee0a70186",
            hex(Protocol.packWant(KEY, 0x0102, 1_800_000_000L, 1_799_999_990L)));
    }

    @Test public void roundTripAndTamper() {
        byte[] d = Protocol.packWant(KEY, 7, 1_800_000_000L, 1_799_999_990L);
        assertArrayEquals(new long[]{7, 1_800_000_000L, 1_799_999_990L}, Protocol.parseWant(KEY, d));
        assertNull(Protocol.parseWant(Protocol.key("ZZZZ"), d));
        assertArrayEquals(d, Protocol.fromUuid(Protocol.toUuid(d)));
        assertEquals("b2", Protocol.toUuid(d).toString().substring(0, 2));
        d[10] ^= 1;
        assertNull(Protocol.parseWant(KEY, d));
    }

    @Test public void inbox() {
        Protocol.Inbox box = new Protocol.Inbox(KEY, 1);
        box.add(Protocol.packWant(KEY, 1, 1000, 990), 1000); // our own
        box.add(Protocol.packWant(KEY, 2, 900, 890), 1000); // stale
        assertNull(box.pop());
        byte[] m = Protocol.packWant(KEY, 2, 1000, 995);
        box.add(m, 1001);
        box.add(m, 1002);
        assertEquals(Long.valueOf(995), box.pop());
        box.add(m, 1003);
        assertNull(box.pop());
    }
}
