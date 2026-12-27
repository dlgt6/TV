package com.fongmi.android.tv.api.loader;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class EpgLoaderTest {

    @Test
    public void failureCooldownSuppressesImmediateRetryOnly() {
        long failedAt = 100_000L;
        assertTrue(EpgLoader.coolingDown(failedAt, failedAt));
        assertTrue(EpgLoader.coolingDown(failedAt, failedAt + EpgLoader.FAILURE_COOLDOWN_MS - 1));
        assertFalse(EpgLoader.coolingDown(failedAt, failedAt + EpgLoader.FAILURE_COOLDOWN_MS));
        assertFalse(EpgLoader.coolingDown(0, failedAt));
    }
}
