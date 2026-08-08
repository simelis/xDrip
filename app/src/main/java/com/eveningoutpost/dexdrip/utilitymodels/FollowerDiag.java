package com.eveningoutpost.dexdrip.utilitymodels;

import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.models.UserError;

/**
 * TEMPORARY instrumentation for the follower-diagnostics changes.
 *
 * Emits UserError.Log entries (which DO appear in xDrip's exported "Save logs" output,
 * unlike android.util.Log) tagged FDIAG, so it can be grepped and both the effect and
 * the overhead of the follower fixes measured against a pre-change baseline log.
 *
 * To remove: set ENABLED to false, or delete this class and its call sites.
 */
public class FollowerDiag {

    public static final boolean ENABLED = true;
    private static final String TAG = "FDIAG";

    // Rough on-the-wire size estimates (payload + framing) for the messages our fixes add,
    // used only to give an order-of-magnitude overhead figure.
    private static final long EST_BFR_BYTES = 70;    // backfill request: a timestamp + framing
    private static final long EST_RLCL_BYTES = 280;  // link probe: RollCall payload + framing

    // per-outage counters (reset on gap-open)
    private static volatile long gapOpenedAt = 0;
    private static volatile int gapBackfills = 0;
    private static volatile int gapProbes = 0;
    private static volatile int gapStaleWakes = 0;
    private static volatile long gapBytes = 0;

    // cumulative counters since process start (reset when the app process is recreated)
    private static volatile int totBackfills = 0;
    private static volatile int totProbes = 0;
    private static volatile int totStaleWakes = 0;
    private static volatile long totBytes = 0;

    private static volatile String lastFaultLane = "";

    private static void mark(final String event, final String detail) {
        UserError.Log.uel(TAG, (detail != null && detail.length() > 0) ? (event + " | " + detail) : event);
    }

    // A gap begins: logged once per outage, resets the per-outage overhead counters.
    public static void onStale(final long dataAgeMs) {
        if (!ENABLED) return;
        if (gapOpenedAt == 0) {
            gapOpenedAt = JoH.tsl();
            gapBackfills = 0;
            gapProbes = 0;
            gapStaleWakes = 0;
            gapBytes = 0;
            mark("gap-open", "no data for " + JoH.niceTimeScalar(dataAgeMs)
                    + " (master queue replay may recover this on reconnect; gap request only fires if a hole survives grace)");
        }
    }

    public static void onBackfillRequest(final String reason) {
        if (!ENABLED) return;
        gapBackfills++;
        totBackfills++;
        gapBytes += EST_BFR_BYTES;
        totBytes += EST_BFR_BYTES;
        mark("backfill-request", reason);
    }

    public static void onLinkProbe() {
        if (!ENABLED) return;
        gapProbes++;
        totProbes++;
        gapBytes += EST_RLCL_BYTES;
        totBytes += EST_RLCL_BYTES;
        mark("link-probe", null);
    }

    // Called each time the follower service wakes. While stale the failover is shortened
    // to 2 min (vs 10 min baseline), so these are the extra wakeups our change causes.
    // Also emits a running overhead total at most hourly.
    public static void onFollowerWake(final boolean stale) {
        if (!ENABLED) return;
        if (stale) {
            gapStaleWakes++;
            totStaleWakes++;
        }
        if (JoH.pratelimit("fdiag-overhead-summary", 3600)) {
            mark("overhead-total", "since app start: " + totBackfills + " backfill req, "
                    + totProbes + " probes, " + totStaleWakes + " stale-wakes (~1/5 as many without the 2-min failover), ~"
                    + (totBytes / 1024) + " KiB sent (healthy operation adds none of these)");
        }
    }

    // Was the most recent request able to name a gap range? Recorded so the reply can be
    // reported in context rather than assuming what the master sends.
    private static volatile boolean lastRequestRanged = false;

    public static void onBackfillRequestPayload(final String payload) {
        if (!ENABLED) return;
        lastRequestRanged = payload != null && payload.contains("^");
    }

    // A multi-reading backfill blob arrived from the master. Size is the decrypted
    // plaintext length (smaller compressed on the wire).
    public static void onBackfillReceived(final int readings, final long plaintextBytes) {
        if (!ENABLED) return;
        mark("backfill-received", readings + " readings, ~" + (plaintextBytes / 1024) + " KiB plaintext"
                + (lastRequestRanged
                    ? " (asked for a gap range: a master on this build answers from the gap onwards, an older one sends its whole 24h window)"
                    : " (asked from a single timestamp: the master sends its whole 24h window)"));
    }

    // Readings arrived: close any open gap and report duration + the overhead spent on it.
    public static void onReadingReceived() {
        if (!ENABLED) return;
        if (gapOpenedAt > 0) {
            mark("gap-close", "recovered after " + JoH.niceTimeScalar(JoH.msSince(gapOpenedAt))
                    + " | overhead: " + gapBackfills + " backfill req, " + gapProbes + " probes, "
                    + gapStaleWakes + " stale-wakes, ~" + gapBytes + " bytes sent");
            gapOpenedAt = 0;
        }
    }

    // Fault classification; logged only when the lane changes to avoid 1 Hz spam from
    // the foreground status refresh.
    public static void onFault(final String lane, final String message) {
        if (!ENABLED) return;
        if (!lane.equals(lastFaultLane)) {
            lastFaultLane = lane;
            mark("fault", lane + ((message != null && message.length() > 0) ? (": " + message) : ""));
        }
    }
}
