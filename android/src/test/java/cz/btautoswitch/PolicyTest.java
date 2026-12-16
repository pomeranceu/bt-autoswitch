package cz.btautoswitch;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class PolicyTest {
    @Test public void idleHolderReleasesAtOnce() {
        Policy p = new Policy();
        p.step(false, true, 0, 1000, null, false);
        assertEquals("disconnect", p.step(false, true, 1, 1001, 990L, false));
        assertNull(p.step(false, false, 2, 1002, null, false));
    }

    @Test public void releasesAtMostOnceAMinute() {
        Policy p = new Policy();
        List<Integer> at = new ArrayList<>();
        for (int t = 0; t < 130; t++)
            if (p.step(false, true, t, 1000 + t, t % 5 == 0 ? 990L : null, false) != null) at.add(t);
        assertEquals(List.of(0, 60, 120), at);
    }

    @Test public void keepsHeadphonesWhenIdle() {
        Policy p = new Policy();
        for (int t = 0; t < 200; t++) assertNull(p.step(false, true, t, 1000 + t, null, false));
    }

    @Test public void newerPlayerWinsNoGrabBack() {
        Policy p = new Policy();
        p.step(true, true, 0, 1000, null, false);
        assertEquals("disconnect", p.step(true, true, 5, 1005, 1004L, false));
        for (int t = 6; t < 60; t++) {
            assertNull(p.step(true, false, t, 1000 + t, null, false));
            assertFalse(p.wants(true, false, t));
        }
    }

    @Test public void olderPlayerAndCallsKeep() {
        Policy p = new Policy();
        p.step(true, true, 0, 1000, null, false);
        assertNull(p.step(true, true, 5, 1005, 999L, false));
        assertNull(p.step(true, true, 6, 1006, 1005L, true));
    }

    @Test public void wantsAndRetriesFastFirst() {
        Policy p = new Policy();
        List<Integer> at = new ArrayList<>();
        for (int t = 0; t < 45; t++) if (p.step(true, false, t, 1000 + t, null, false) != null) at.add(t);
        assertEquals(List.of(2, 4, 6, 8, 10, 12, 14, 16, 18, 20, 22, 24, 26, 28, 30), at);
        assertTrue(p.wants(true, false, 44));
    }
}
