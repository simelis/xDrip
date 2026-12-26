package com.eveningoutpost.dexdrip.utilitymodels;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import com.eveningoutpost.dexdrip.GcmListenerSvc;
import com.eveningoutpost.dexdrip.Home;
import com.eveningoutpost.dexdrip.R;
import com.eveningoutpost.dexdrip.g5model.CalibrationState;
import com.eveningoutpost.dexdrip.models.BgReading;
import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.xdrip;

import static com.eveningoutpost.dexdrip.models.JoH.msSince;
import static com.eveningoutpost.dexdrip.utilitymodels.Constants.MINUTE_IN_MS;

/**
 * Classifies the most likely fault source when a follower stops receiving readings:
 * a sensor fault, sensor to master connectivity, master to follower connectivity,
 * or this device being offline.
 *
 * Uses the signals every master already emits (nscu collector status and general
 * sync traffic), so classification is independent of the master's app version.
 */
public class FollowerFault {

    // staleness is derived from the observed reading cadence, see FollowerCadence
    private static final long FRESH_LINK_MS = MINUTE_IN_MS * 20;   // sync channel considered alive
    private static final long FRESH_STATUS_MS = MINUTE_IN_MS * 25; // remote status considered current
    private static final long QUIET_FAULT_MS = MINUTE_IN_MS * 60;  // sensor fault explains a quiet channel for this long
    private static final long RECOVERY_GRACE_MS = MINUTE_IN_MS * 3; // reading expected within this after recovery
    private static final long OFFLINE_CONFIRM_MS = MINUTE_IN_MS * 5; // no network for longer than a power saving lull

    public enum Lane {
        NONE,
        SENSOR_FAULT,
        SENSOR_MASTER_LINK,
        MASTER_FOLLOWER_LINK,
        FOLLOWER_OFFLINE,
        DATA_GAP
    }

    public static class Verdict {
        public final Lane lane;
        public final String message;

        Verdict(final Lane lane, final String message) {
            this.lane = lane;
            this.message = message;
        }
    }

    public static Verdict classify() {
        final Verdict v = classifyInternal();
        FollowerDiag.onFault(v.lane.name(), v.message);
        return v;
    }

    private static Verdict classifyInternal() {
        if (!Home.get_follower()) return new Verdict(Lane.NONE, "");
        final Signals s = new Signals(
                BgReading.getTimeSinceLastReading(),
                FollowerCadence.staleMs(),
                anyNetworkConnected(),
                // the master specifically, not any device on the channel: with a second
                // follower present, general sync traffic keeps flowing while the master is off
                ageOf(GcmListenerSvc.lastMasterMessageReceived),
                NanoStatus.getRemoteAgeMs(""),
                NanoStatus.getRemoteAgeMs(NanoStatus.COLLECTOR_STATE_PREFIX),
                NanoStatus.getRemote("").toString(),
                NanoStatus.getRemote(NanoStatus.COLLECTOR_STATE_PREFIX).toString());
        final Lane lane = laneFor(s);
        switch (lane) {
            case FOLLOWER_OFFLINE:
                return new Verdict(lane, xdrip.gs(R.string.follower_fault_device_offline));
            case SENSOR_FAULT:
                // no "master reports" prefix: the same string is also shown verbatim when
                // readings are still arriving, and on a follower a sensor state can only
                // have come from the master
                return new Verdict(lane, xdrip.gs(R.string.follower_fault_sensor_state,
                        s.remoteStatus, JoH.niceTimeScalar(s.statusAgeMs)));
            case SENSOR_MASTER_LINK:
                return new Verdict(lane, xdrip.gs(R.string.follower_fault_master_cannot_reach_sensor,
                        s.remoteStatus, JoH.niceTimeScalar(s.statusAgeMs)));
            case DATA_GAP:
                // this lane implies the link was alive, so a link age is always present
                return new Verdict(lane, xdrip.gs(R.string.follower_fault_no_glucose_data,
                        JoH.niceTimeScalar(s.linkAgeMs)));
            case MASTER_FOLLOWER_LINK:
                return new Verdict(lane, xdrip.gs(R.string.follower_fault_nothing_from_master,
                        s.linkAgeMs > -1 ? JoH.niceTimeScalar(s.linkAgeMs) : xdrip.gs(R.string.follower_fault_a_long_time)));
            default:
                return new Verdict(Lane.NONE, "");
        }
    }

    private static long ageOf(final long timestamp) {
        return timestamp > 0 ? msSince(timestamp) : -1;
    }

    // Everything the classification looks at, captured in one place so the decision
    // below is a pure function the unit tests can drive directly.
    static final class Signals {
        final long dataAgeMs;        // since the last reading
        final long staleAfterMs;     // reading age at which data counts as missing
        final boolean networkConnected;
        final long linkAgeMs;        // since the last message from the master, -1 never
        final long statusAgeMs;      // since the remote status was received, -1 never
        final long stateAgeMs;       // since the collector state token was received, -1 never
        final String remoteStatus;   // remote status text, empty when none
        final String collectorState; // collector state token, empty when none

        Signals(final long dataAgeMs, final long staleAfterMs, final boolean networkConnected,
                final long linkAgeMs, final long statusAgeMs, final long stateAgeMs,
                final String remoteStatus, final String collectorState) {
            this.dataAgeMs = dataAgeMs;
            this.staleAfterMs = staleAfterMs;
            this.networkConnected = networkConnected;
            this.linkAgeMs = linkAgeMs;
            this.statusAgeMs = statusAgeMs;
            this.stateAgeMs = stateAgeMs;
            // collector statuses arrive space padded from their colour span, which both
            // breaks prefix matching and shows as double spaces once embedded in a message
            this.remoteStatus = remoteStatus.trim();
            this.collectorState = collectorState.trim();
        }
    }

    static Lane laneFor(final Signals s) {
        if (s.dataAgeMs < s.staleAfterMs) return Lane.NONE;
        if (!s.networkConnected) return Lane.FOLLOWER_OFFLINE;

        final boolean linkAlive = s.linkAgeMs > -1 && s.linkAgeMs < FRESH_LINK_MS;

        // The master only resends its status when the text changes, so age alone does not
        // make it stale: trust it while the sync channel is alive, and for a fixed window
        // once it is not.
        // Readings received after the status was reported disprove a sensor side cause:
        // the sensor has delivered glucose since, whatever it was reporting then. Without
        // this an unchanged status keeps being believed for as long as the channel lives,
        // and a recovery update which never arrived is never contradicted.
        final boolean dataOutlivesStatus = s.statusAgeMs > -1 && s.dataAgeMs < s.statusAgeMs;

        if (!dataOutlivesStatus && s.statusAgeMs > -1 && s.remoteStatus.length() > 0) {
            if (s.statusAgeMs < FRESH_STATUS_MS || linkAlive) {
                // classify from the state token when the master sends one, else match the text
                final String state = freshCollectorState(s, linkAlive);
                if (NanoStatus.STATE_SENSOR_PROBLEM.equals(state)) {
                    return Lane.SENSOR_FAULT;
                } else if (NanoStatus.STATE_SENSOR_LINK.equals(state)) {
                    return Lane.SENSOR_MASTER_LINK;
                } else if (NanoStatus.STATE_OK.equals(state)) {
                    // sensor side is fine - fall through to the link lanes
                } else {
                    if (matchesSensorState(s.remoteStatus)) return Lane.SENSOR_FAULT;
                    if (s.remoteStatus.startsWith(SEARCHING_FOR_PREFIX)) return Lane.SENSOR_MASTER_LINK;
                }
            } else if (masterQuietMs(s) < QUIET_FAULT_MS && reportsSensorFault(s)) {
                // a faulty sensor gives the master little to send, so a quiet channel is
                // expected for a while, but a reachable master still answers link probes
                return Lane.SENSOR_FAULT;
            }
        }

        if (linkAlive) {
            // a master which has just reported its collector healthy has not had time to
            // deliver a reading yet, so hold off reporting the gap it is about to close
            return recentlyRecovered(s) ? Lane.NONE : Lane.DATA_GAP;
        }
        return Lane.MASTER_FOLLOWER_LINK;
    }

    // Status ages are stamped on change, so a small age on a healthy report means the
    // recovery has only just been announced.
    private static boolean recentlyRecovered(final Signals s) {
        if (NanoStatus.STATE_OK.equals(s.collectorState)
                && s.stateAgeMs > -1 && s.stateAgeMs < RECOVERY_GRACE_MS) return true;
        // masters without the token report a blank status when healthy
        return s.remoteStatus.trim().length() == 0
                && s.statusAgeMs > -1 && s.statusAgeMs < RECOVERY_GRACE_MS;
    }

    // Is the stored master status contradicted by the readings we hold? A status saying
    // the master cannot reach the sensor, or that the sensor is in a state which yields no
    // glucose, cannot be true of a sensor which has delivered readings since it was
    // reported - the recovery update simply never arrived. States which do still yield
    // glucose, such as needing a calibration, remain worth showing alongside live data.
    public static boolean statusObsolete() {
        return statusObsolete(BgReading.getTimeSinceLastReading(), FollowerCadence.staleMs(),
                NanoStatus.getRemoteAgeMs(""),
                NanoStatus.getRemote("").toString(),
                NanoStatus.getRemote(NanoStatus.COLLECTOR_STATE_PREFIX).toString());
    }

    static boolean statusObsolete(final long dataAgeMs, final long staleAfterMs, final long statusAgeMs,
                                  final String remoteStatus, final String collectorState) {
        if (dataAgeMs >= staleAfterMs) return false;
        final String remote = remoteStatus.trim();
        if (remote.length() == 0) return false;
        // A search is reported only once the master's own readings are overdue, so any
        // current reading contradicts it, even one stamped before the search arrived.
        if (NanoStatus.STATE_SENSOR_LINK.equals(collectorState.trim())
                || remote.startsWith(SEARCHING_FOR_PREFIX)) return true;
        return statusAgeMs > -1 && dataAgeMs < statusAgeMs && precludesReadings(remote);
    }

    // Does the reported sensor state mean no glucose can be produced? Text matched, as the
    // state token does not distinguish a sensor which has stopped from one which is merely
    // asking for a calibration. Unrecognised text is left alone rather than suppressed.
    private static boolean precludesReadings(final String remote) {
        for (final CalibrationState state : CalibrationState.values()) {
            if (state == CalibrationState.Unknown) continue;
            if (remote.contains(state.getText())) return !state.usableGlucose();
        }
        return false;
    }

    // How long the master has been silent, counted from its status when nothing has been
    // heard since this app started.
    private static long masterQuietMs(final Signals s) {
        return s.linkAgeMs > -1 ? s.linkAgeMs : s.statusAgeMs;
    }

    // Sensor fault by the stored token regardless of its age, else by the text.
    private static boolean reportsSensorFault(final Signals s) {
        if (s.collectorState.length() > 0) {
            return NanoStatus.STATE_SENSOR_PROBLEM.equals(s.collectorState);
        }
        return matchesSensorState(s.remoteStatus);
    }

    // Collector state token from a master which sends one, null otherwise. Change gated
    // like the display string, so the same trust rule applies: current while the sync
    // channel is alive, for the fixed window once it is not.
    private static String freshCollectorState(final Signals s, final boolean linkAlive) {
        if (s.stateAgeMs < 0 || (s.stateAgeMs > FRESH_STATUS_MS && !linkAlive)) return null;
        return s.collectorState.length() > 0 ? s.collectorState : null;
    }

    // Does the master's collector status text indicate a sensor-side problem?
    //
    // Fallback for masters which do not send the collector state token (older app
    // versions, collectors not exposing one). Best effort only: it recognises the states
    // of the native Dexcom collector (CalibrationState plus the transitional strings it
    // emits). A master collecting from another sensor family simply does not match here
    // and its follower falls back to the generic DATA_GAP lane, which is still correct,
    // just less specific. These literals track untranslated strings in the collector;
    // should those ever become localised, matching degrades to the generic lane rather
    // than misreporting.
    private static final String SEARCHING_FOR_PREFIX = "Searching for";

    private static boolean matchesSensorState(final String remote) {
        if (remote.startsWith("Starting Sensor") || remote.startsWith("Stopping Sensor") || remote.startsWith("Sending calibration")) {
            return true;
        }
        for (final CalibrationState state : CalibrationState.values()) {
            if (state == CalibrationState.Ok || state == CalibrationState.Unknown) continue;
            if (remote.contains(state.getText())) return true;
        }
        return false;
    }

    // Power saving can hide the network from a background app for a while, so being told
    // there is none is not on its own evidence that this phone is offline. Blame it only
    // once it has looked that way for longer than such a lull lasts; until then the
    // classification falls through to the link lanes, which are true either way.
    private static volatile long offlineSince = 0;

    private static boolean anyNetworkConnected() {
        if (networkAvailable()) {
            offlineSince = 0;
            return true;
        }
        if (offlineSince == 0) offlineSince = JoH.tsl();
        return msSince(offlineSince) < OFFLINE_CONFIRM_MS;
    }

    private static boolean networkAvailable() {
        try {
            final ConnectivityManager cm = (ConnectivityManager) xdrip.getAppContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true; // fail open - never misreport offline
            final Network network = cm.getActiveNetwork();
            if (network == null) return false;
            final NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps == null || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true; // fail open - never misreport offline
        }
    }
}
