package com.eveningoutpost.dexdrip.utilitymodels;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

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
        final long dataAge = BgReading.getTimeSinceLastReading();
        if (dataAge < FollowerCadence.staleMs()) return new Verdict(Lane.NONE, "");

        if (!anyNetworkConnected()) {
            return new Verdict(Lane.FOLLOWER_OFFLINE, xdrip.gs(R.string.follower_fault_device_offline));
        }

        // the master specifically, not any device on the channel: with a second follower
        // present, general sync traffic keeps flowing while the master is off
        final long lastRx = GcmListenerSvc.lastMasterMessageReceived;
        final long linkAge = lastRx > 0 ? msSince(lastRx) : -1;
        final boolean linkAlive = linkAge > -1 && linkAge < FRESH_LINK_MS;

        final long statusAge = NanoStatus.getRemoteAgeMs("");
        final String remote = NanoStatus.getRemote("").toString();
        // The master resends its status only when the text CHANGES, so an unchanged
        // status is still current no matter how long ago it arrived - provided the sync
        // channel is alive, since a working channel is what vouches that a change would
        // have reached us. A sensor error lasting an hour must keep classifying as a
        // sensor fault rather than degrade to the generic lane after a fixed window;
        // the age shown with the verdict then reads as "reported this long ago and
        // unchanged since". Only once the channel goes quiet does the fixed window
        // apply, because then nothing vouches for the stored status any more.
        if (statusAge > -1 && (statusAge < FRESH_STATUS_MS || linkAlive) && remote.length() > 0) {
            // A master which sends the machine-readable collector state token has already
            // classified itself - no string matching needed. The display text still comes
            // from the human-readable status. Masters without the token (older app
            // versions, collectors not exposing one) fall back to matching the text.
            final String state = freshCollectorState(linkAlive);
            if (NanoStatus.STATE_SENSOR_PROBLEM.equals(state)) {
                // no "master reports" prefix: the same string is also shown verbatim when
                // readings are still arriving, and on a follower a sensor state can only
                // have come from the master
                return new Verdict(Lane.SENSOR_FAULT,
                        xdrip.gs(R.string.follower_fault_sensor_state, remote, JoH.niceTimeScalar(statusAge)));
            } else if (NanoStatus.STATE_SENSOR_LINK.equals(state)) {
                return new Verdict(Lane.SENSOR_MASTER_LINK,
                        xdrip.gs(R.string.follower_fault_master_cannot_reach_sensor, remote, JoH.niceTimeScalar(statusAge)));
            } else if (NanoStatus.STATE_OK.equals(state)) {
                // the master vouches its sensor side is fine - skip the string matching
                // and fall through to the link lanes below
            } else {
                if (matchesSensorState(remote)) {
                    return new Verdict(Lane.SENSOR_FAULT,
                            xdrip.gs(R.string.follower_fault_sensor_state, remote, JoH.niceTimeScalar(statusAge)));
                }
                if (remote.startsWith(SEARCHING_FOR_PREFIX)) {
                    return new Verdict(Lane.SENSOR_MASTER_LINK,
                            xdrip.gs(R.string.follower_fault_master_cannot_reach_sensor, remote, JoH.niceTimeScalar(statusAge)));
                }
            }
        }

        if (linkAlive) {
            return new Verdict(Lane.DATA_GAP, xdrip.gs(R.string.follower_fault_no_glucose_data));
        }

        return new Verdict(Lane.MASTER_FOLLOWER_LINK, xdrip.gs(R.string.follower_fault_nothing_from_master,
                linkAge > -1 ? JoH.niceTimeScalar(linkAge) : xdrip.gs(R.string.follower_fault_a_long_time)));
    }

    // Current readings prove the master reached the sensor, so a stored status saying it
    // cannot is an update which never arrived and should not be displayed.
    public static boolean searchStatusObsolete() {
        if (BgReading.getTimeSinceLastReading() >= FollowerCadence.staleMs()) return false;
        return NanoStatus.STATE_SENSOR_LINK.equals(
                NanoStatus.getRemote(NanoStatus.COLLECTOR_STATE_PREFIX).toString())
                || NanoStatus.getRemote("").toString().startsWith(SEARCHING_FOR_PREFIX);
    }

    // Current machine-readable collector state from a master which sends one, null
    // otherwise. Change gated like the display string, so the same trust rule applies:
    // current while the sync channel is alive, for the fixed window once it is not.
    private static String freshCollectorState(final boolean linkAlive) {
        final long age = NanoStatus.getRemoteAgeMs(NanoStatus.COLLECTOR_STATE_PREFIX);
        if (age < 0 || (age > FRESH_STATUS_MS && !linkAlive)) return null;
        final String state = NanoStatus.getRemote(NanoStatus.COLLECTOR_STATE_PREFIX).toString();
        return state.length() > 0 ? state : null;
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

    private static boolean anyNetworkConnected() {
        try {
            final ConnectivityManager cm = (ConnectivityManager) xdrip.getAppContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            final NetworkInfo active = cm.getActiveNetworkInfo();
            return active != null && active.isConnected();
        } catch (Exception e) {
            return true; // fail open - never misreport offline
        }
    }
}
