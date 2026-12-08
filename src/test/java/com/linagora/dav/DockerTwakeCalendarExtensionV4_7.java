/********************************************************************
 *  As a subpart of Twake Mail, this file is edited by Linagora.    *
 *                                                                  *
 *  https://twake-mail.com/                                         *
 *  https://linagora.com                                            *
 *                                                                  *
 *  This file is subject to The Affero Gnu Public License           *
 *  version 3.                                                      *
 *                                                                  *
 *  https://www.gnu.org/licenses/agpl-3.0.en.html                   *
 *                                                                  *
 *  This program is distributed in the hope that it will be         *
 *  useful, but WITHOUT ANY WARRANTY; without even the implied      *
 *  warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR         *
 *  PURPOSE. See the GNU Affero General Public License for          *
 *  more details.                                                   *
 ********************************************************************/

package com.linagora.dav;

import static com.linagora.dav.DockerTwakeCalendarSetup.SABRE_V4_7;

import java.util.List;
import java.util.Map;

public class DockerTwakeCalendarExtensionV4_7 extends DockerTwakeCalendarExtension {

    private static final boolean PRINCIPAL_PRIVACY_DISABLED = false;
    private static final boolean PRINCIPAL_PRIVACY_ENABLED = true;

    private static DockerTwakeCalendarSetup defaultDockerTwakeCalendarSetup;

    private final DockerTwakeCalendarSetup dockerTwakeCalendarSetup;

    public DockerTwakeCalendarExtensionV4_7() {
        this(PRINCIPAL_PRIVACY_DISABLED);
    }

    public DockerTwakeCalendarExtensionV4_7(boolean principalPrivacy) {
        if (principalPrivacy) {
            dockerTwakeCalendarSetup = new DockerTwakeCalendarSetup(
                SABRE_V4_7, Map.of("PRINCIPAL_PRIVACY", principalPrivacy));
            dockerTwakeCalendarSetup.start();
        } else {
            dockerTwakeCalendarSetup = defaultDockerTwakeCalendarSetup();
        }
    }

    public static DockerTwakeCalendarExtensionV4_7 withPrincipalPrivacy() {
        return new DockerTwakeCalendarExtensionV4_7(PRINCIPAL_PRIVACY_ENABLED);
    }

    public static DockerTwakeCalendarExtensionV4_7 withSabreSettings(Map<String, ?> settings) {
        return new DockerTwakeCalendarExtensionV4_7(new DockerTwakeCalendarSetup(SABRE_V4_7, settings));
    }

    public static DockerTwakeCalendarExtensionV4_7 withSabreEnvironment(Map<String, String> environment) {
        return new DockerTwakeCalendarExtensionV4_7(new DockerTwakeCalendarSetup(SABRE_V4_7, Map.of(), environment));
    }

    /** MongoDB as a cluster of 3 shards behind mongos, see docker-twake-calendar-sharded-mongo.yml. */
    public static DockerTwakeCalendarExtensionV4_7 withShardedMongo() {
        return new DockerTwakeCalendarExtensionV4_7(new DockerTwakeCalendarSetup(SABRE_V4_7, Map.of(), Map.of(),
            List.of("/docker-twake-calendar-sharded-mongo.yml")));
    }

    private DockerTwakeCalendarExtensionV4_7(DockerTwakeCalendarSetup setup) {
        dockerTwakeCalendarSetup = setup;
        dockerTwakeCalendarSetup.start();
    }

    @Override
    DockerTwakeCalendarSetup setup() {
        return dockerTwakeCalendarSetup;
    }

    private static synchronized DockerTwakeCalendarSetup defaultDockerTwakeCalendarSetup() {
        if (defaultDockerTwakeCalendarSetup == null) {
            defaultDockerTwakeCalendarSetup = new DockerTwakeCalendarSetup(SABRE_V4_7);
            defaultDockerTwakeCalendarSetup.start();
        }
        return defaultDockerTwakeCalendarSetup;
    }
}