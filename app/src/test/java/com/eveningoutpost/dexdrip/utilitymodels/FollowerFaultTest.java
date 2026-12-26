package com.eveningoutpost.dexdrip.utilitymodels;

import static com.google.common.truth.Truth.assertThat;

import com.eveningoutpost.dexdrip.utilitymodels.FollowerFault.Lane;
import com.eveningoutpost.dexdrip.utilitymodels.FollowerFault.Signals;

import org.junit.Test;

/**
 * Truth table for the follower fault classifier.
 *
 * Ages are given in minutes; -1 means never seen. The trust windows under test:
 * the sync link counts as alive under 20 minutes, and a stored status is trusted
 * while the link is alive, or for 25 minutes once it is not - except a sensor fault,
 * which holds until readings newer than it arrive or the master has been silent an hour.
 */
public class FollowerFaultTest {

    private static final long MINUTE = 60_000;
    private static final long STALE_AFTER = 7 * MINUTE;

    private static final String NO_STATUS = "";
    private static final String NO_TOKEN = "";
    private static final String SEARCHING = "Searching for 8087";

    private static Signals signals(final long dataAgeMins, final boolean network, final long linkAgeMins,
                                   final long statusAgeMins, final long stateAgeMins,
                                   final String remoteStatus, final String collectorState) {
        return new Signals(
                dataAgeMins * MINUTE, STALE_AFTER, network,
                linkAgeMins < 0 ? -1 : linkAgeMins * MINUTE,
                statusAgeMins < 0 ? -1 : statusAgeMins * MINUTE,
                stateAgeMins < 0 ? -1 : stateAgeMins * MINUTE,
                remoteStatus, collectorState);
    }

    @Test
    public void currentDataIsNeverAFault() {
        assertThat(FollowerFault.laneFor(signals(5, false, -1, 1, 1, SEARCHING, NanoStatus.STATE_SENSOR_LINK)))
                .isEqualTo(Lane.NONE);
    }

    @Test
    public void dataAgeAtTheThresholdCountsAsStale() {
        assertThat(FollowerFault.laneFor(signals(7, true, 2, -1, -1, NO_STATUS, NO_TOKEN)))
                .isNotEqualTo(Lane.NONE);
    }

    @Test
    public void noNetworkClassifiesAsOffline() {
        assertThat(FollowerFault.laneFor(signals(30, false, 2, 1, 1, SEARCHING, NO_TOKEN)))
                .isEqualTo(Lane.FOLLOWER_OFFLINE);
    }

    @Test
    public void liveLinkWithoutStatusIsADataGap() {
        assertThat(FollowerFault.laneFor(signals(30, true, 2, -1, -1, NO_STATUS, NO_TOKEN)))
                .isEqualTo(Lane.DATA_GAP);
    }

    @Test
    public void deadLinkWithoutStatusIsAMasterLinkFault() {
        assertThat(FollowerFault.laneFor(signals(30, true, 25, -1, -1, NO_STATUS, NO_TOKEN)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
    }

    @Test
    public void noLinkEverIsAMasterLinkFault() {
        assertThat(FollowerFault.laneFor(signals(30, true, -1, -1, -1, NO_STATUS, NO_TOKEN)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
    }

    @Test
    public void searchingTextClassifiesAsSensorMasterLink() {
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, -1, SEARCHING, NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_MASTER_LINK);
    }

    @Test
    public void sensorStateTextClassifiesAsSensorFault() {
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, -1, "Sensor Failed", NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_FAULT);
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, -1, "Sensor Errors", NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_FAULT);
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, -1, "Starting Sensor", NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_FAULT);
    }

    @Test
    public void unrecognisedStatusTextFallsToTheLinkLanes() {
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, -1, "Some other status", NO_TOKEN)))
                .isEqualTo(Lane.DATA_GAP);
        assertThat(FollowerFault.laneFor(signals(30, true, 25, 5, -1, "Some other status", NO_TOKEN)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
    }

    @Test
    public void stateTokenBeatsTextMatching() {
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, 5, "Some other status", NanoStatus.STATE_SENSOR_PROBLEM)))
                .isEqualTo(Lane.SENSOR_FAULT);
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, 5, "Some other status", NanoStatus.STATE_SENSOR_LINK)))
                .isEqualTo(Lane.SENSOR_MASTER_LINK);
    }

    @Test
    public void okTokenSkipsTextMatching() {
        // the master vouches its sensor side is fine even though the text would match
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, 5, "Sensor Failed", NanoStatus.STATE_OK)))
                .isEqualTo(Lane.DATA_GAP);
    }

    @Test
    public void staleTokenFallsBackToTextMatching() {
        // token too old to trust with a dead link, but the status text still qualifies
        assertThat(FollowerFault.laneFor(signals(30, true, 25, 5, 40, SEARCHING, NanoStatus.STATE_OK)))
                .isEqualTo(Lane.SENSOR_MASTER_LINK);
    }

    @Test
    public void unchangedStatusIsTrustedWhileTheLinkIsAlive() {
        // hours old, but nothing has arrived since it was reported and the live channel
        // vouches that a change would have reached us
        assertThat(FollowerFault.laneFor(signals(180, true, 2, 120, -1, SEARCHING, NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_MASTER_LINK);
    }

    @Test
    public void staleStatusIsIgnoredOnceTheLinkIsDead() {
        assertThat(FollowerFault.laneFor(signals(45, true, 25, 40, -1, SEARCHING, NO_TOKEN)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
    }

    @Test
    public void sensorFaultOutlastsTheQuietLinkItCauses() {
        // reported after our last reading, then the master fell silent for lack of data
        assertThat(FollowerFault.laneFor(signals(34, true, 28, 28, 28, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)))
                .isEqualTo(Lane.SENSOR_FAULT);
        assertThat(FollowerFault.laneFor(signals(180, true, 59, 170, -1, "Sensor Errors", NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_FAULT);
        // a stored token vouching for the sensor side is not overridden by the text
        assertThat(FollowerFault.laneFor(signals(45, true, 25, 40, 40, "Sensor Errors", NanoStatus.STATE_OK)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
        // readings since the report still disprove it
        assertThat(FollowerFault.laneFor(signals(20, true, 25, 40, 40, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
    }

    @Test
    public void sensorFaultDoesNotHideAMasterSilentForAnHour() {
        assertThat(FollowerFault.laneFor(signals(180, true, 60, 170, 170, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
        assertThat(FollowerFault.laneFor(signals(180, true, 150, 170, -1, "Sensor Errors", NO_TOKEN)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
        // nothing heard since this app started: judged by the age of the report
        assertThat(FollowerFault.laneFor(signals(50, true, -1, 40, 40, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)))
                .isEqualTo(Lane.SENSOR_FAULT);
        assertThat(FollowerFault.laneFor(signals(180, true, -1, 170, 170, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
    }

    @Test
    public void currentReadingsHideASearchWhicheverArrivedFirst() {
        // search reported a minute after the newest reading was stamped: still contradicted
        assertThat(FollowerFault.statusObsolete(2 * MINUTE, STALE_AFTER, MINUTE, SEARCHING, NO_TOKEN)).isTrue();
        assertThat(FollowerFault.statusObsolete(2 * MINUTE, STALE_AFTER, MINUTE, "Some other status", NanoStatus.STATE_SENSOR_LINK)).isTrue();
        // without current readings the search may well be true
        assertThat(FollowerFault.statusObsolete(10 * MINUTE, STALE_AFTER, MINUTE, SEARCHING, NO_TOKEN)).isFalse();
    }

    @Test
    public void sensorStatesNeedReadingsNewerThanTheReport() {
        assertThat(FollowerFault.statusObsolete(2 * MINUTE, STALE_AFTER, 30 * MINUTE, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)).isTrue();
        assertThat(FollowerFault.statusObsolete(2 * MINUTE, STALE_AFTER, MINUTE, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)).isFalse();
        // states which still yield glucose stay visible
        assertThat(FollowerFault.statusObsolete(2 * MINUTE, STALE_AFTER, 30 * MINUTE, "Needs Calibration", NanoStatus.STATE_SENSOR_PROBLEM)).isFalse();
    }

    @Test
    public void readingsNewerThanTheStatusDisproveIt() {
        // reported hours ago, but we have been given readings since: the sensor recovered
        // and the recovery update never reached us
        assertThat(FollowerFault.laneFor(signals(10, true, 2, 300, 300, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)))
                .isEqualTo(Lane.DATA_GAP);
        assertThat(FollowerFault.laneFor(signals(10, true, 2, 300, -1, SEARCHING, NO_TOKEN)))
                .isEqualTo(Lane.DATA_GAP);
    }

    @Test
    public void statusNewerThanOurReadingsIsStillBelieved() {
        // reported after our last reading: it explains why nothing has arrived since
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, 5, "Sensor Errors", NanoStatus.STATE_SENSOR_PROBLEM)))
                .isEqualTo(Lane.SENSOR_FAULT);
    }

    @Test
    public void paddedStatusTextStillMatches() {
        // statuses arrive wrapped in the spaces their colour span adds, and a master
        // without the state token is classified purely from this text
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, -1, " " + SEARCHING + " ", NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_MASTER_LINK);
        assertThat(FollowerFault.laneFor(signals(30, true, 2, 5, -1, " Starting Sensor ", NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_FAULT);
    }

    @Test
    public void freshRecoveryEarnsASettlingWindow() {
        // ok token flipped moments ago: the master has not had time to deliver a reading
        assertThat(FollowerFault.laneFor(signals(10, true, 0, 1, 1, NO_STATUS, NanoStatus.STATE_OK)))
                .isEqualTo(Lane.NONE);
        // a tokenless master announces recovery as a freshly blank status
        assertThat(FollowerFault.laneFor(signals(10, true, 0, 1, -1, " ", NO_TOKEN)))
                .isEqualTo(Lane.NONE);
        // the same healthy report grown old: the gap is real
        assertThat(FollowerFault.laneFor(signals(10, true, 2, 5, 5, NO_STATUS, NanoStatus.STATE_OK)))
                .isEqualTo(Lane.DATA_GAP);
    }

    @Test
    public void statusAgeBoundaryIsExclusive() {
        // exactly at the 25 minute window with a dead link: no longer trusted
        assertThat(FollowerFault.laneFor(signals(45, true, 25, 25, -1, SEARCHING, NO_TOKEN)))
                .isEqualTo(Lane.MASTER_FOLLOWER_LINK);
        // one minute inside the window: still trusted
        assertThat(FollowerFault.laneFor(signals(45, true, 25, 24, -1, SEARCHING, NO_TOKEN)))
                .isEqualTo(Lane.SENSOR_MASTER_LINK);
    }
}
