package com.eveningoutpost.dexdrip.utilitymodels;

import static com.google.common.truth.Truth.assertThat;

import com.eveningoutpost.dexdrip.RobolectricTestWithConfig;
import com.eveningoutpost.dexdrip.models.BgReading;
import com.eveningoutpost.dexdrip.models.JoH;

import org.junit.Test;

import java.lang.reflect.Field;

/** Requests for an interior gap, from first sighting until the gap is rested. */
public class FollowerBackfillTest extends RobolectricTestWithConfig {

    private static final long MINUTE = 60_000;

    // makes the observed gap old enough, and the last request long enough ago, to ask again
    private static void letTimePass() throws Exception {
        final Field observedAt = FollowerBackfill.class.getDeclaredField("lastGapSignatureAt");
        observedAt.setAccessible(true);
        observedAt.setLong(null, JoH.tsl() - 4 * MINUTE);
        JoH.clearRatelimit("follower-gap-backfill");
    }

    private static long saveReading(final long timestamp) {
        final BgReading reading = new BgReading();
        reading.timestamp = timestamp;
        reading.calculated_value = 120;
        reading.raw_data = 120;
        reading.uuid = "reading-" + timestamp;
        reading.save();
        return timestamp;
    }

    @Test
    public void bothRequestsNameTheGapBeforeItIsRested() throws Exception {
        // :: Setup
        final long newest = JoH.tsl() - MINUTE;
        long older = 0;
        long newer = 0;
        for (int i = 0; i < 280; i++) {
            if (i >= 10 && i <= 14) continue; // the gap
            final long timestamp = saveReading(newest - i * 5 * MINUTE);
            if (i == 9) newer = timestamp;
            if (i == 15) older = timestamp;
        }
        final String gap = older + "^" + newer;

        // :: Act and verify
        assertThat(FollowerBackfill.gapRequestDue()).isFalse(); // only just seen

        for (int attempt = 0; attempt < 2; attempt++) {
            letTimePass();
            assertThat(FollowerBackfill.gapRequestDue()).isTrue();
            assertThat(FollowerBackfill.requestPayload()).isEqualTo(gap);
        }

        letTimePass();
        assertThat(FollowerBackfill.gapRequestDue()).isFalse();
        assertThat(FollowerBackfill.requestPayload()).isEqualTo(Long.toString(newest)); // rested
    }
}
