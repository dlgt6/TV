package com.fongmi.android.tv.player.audio;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AudioCaptionBufferTest {

    @Test
    public void queuedFinalIsStaleOnlyPastBudget() {
        long submittedAt = 50_000L;
        assertFalse(AudioCaptionBuffer.isStaleFinal(submittedAt, submittedAt));
        assertFalse(AudioCaptionBuffer.isStaleFinal(submittedAt, submittedAt + AudioCaptionBuffer.FINAL_STALE_MS));
        assertTrue(AudioCaptionBuffer.isStaleFinal(submittedAt, submittedAt + AudioCaptionBuffer.FINAL_STALE_MS + 1));
    }
}
