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

package com.linagora.dav.sabrev4_7;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.linagora.dav.DockerTwakeCalendarExtensionV4_7;
import com.linagora.dav.DockerTwakeCalendarSetup.DockerService;
import com.linagora.dav.OpenPaasUser;
import com.mongodb.reactivestreams.client.MongoClient;
import com.mongodb.reactivestreams.client.MongoClients;

import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import reactor.core.publisher.Flux;

/**
 * The default environment runs MongoDB as a cluster of 3 shards (docker-twake-calendar-sharded-mongo.yml), with
 * sabre.calendarobjects sharded on { calendarid: "hashed" } and sabre.cards on { addressbookid: "hashed" }, so
 * that the contracts run on it. This test checks that the data really is spread over the 3 shards.
 */
class SabreV4ShardedMongoSmokeTest {
    private static final List<String> SHARDS = List.of("shard1", "shard2", "shard3");

    @RegisterExtension
    static DockerTwakeCalendarExtensionV4_7 dockerExtension = new DockerTwakeCalendarExtensionV4_7();

    private OpenPaasUser alice;
    private RequestSpecification asAlice;

    @BeforeEach
    void setUp() {
        RestAssured.reset();
        RestAssured.requestSpecification = dockerExtension.davRequestSpecification()
            .contentType("application/xml")
            .accept("application/xml");
        RestAssured.enableLoggingOfRequestAndResponseIfValidationFails();

        alice = dockerExtension.newTestUser();
        asAlice = given().header("Authorization", alice.impersonatedBasicAuth());
    }

    @Test
    void eventsShouldBeSpreadOverTheThreeShards() {
        // GIVEN 30 calendars, each holding one event: the hash of each new calendar id picks a shard, so that all of
        // them land on at most 2 of the 3 shards with a chance of 3 x (2/3)^30
        for (int i = 0; i < 30; i++) {
            given(asAlice)
                .body("""
                    <C:mkcalendar xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                     <D:set>
                       <D:prop>
                         <D:displayname>Spread</D:displayname>
                       </D:prop>
                     </D:set>
                    </C:mkcalendar>
                    """.getBytes(StandardCharsets.UTF_8))
            .when()
                .request("MKCALENDAR", "/calendars/" + alice.id() + "/spread-" + i)
            .then()
                .statusCode(201);
            given(asAlice)
                .contentType("text/calendar; charset=utf-8")
                .body("""
                    BEGIN:VCALENDAR
                    VERSION:2.0
                    PRODID:-//Sabre//Sabre VObject 4.1.3//EN
                    BEGIN:VEVENT
                    UID:spread
                    DTSTAMP:20250205T170516Z
                    DTSTART:20250214T100000Z
                    DTEND:20250214T110000Z
                    SUMMARY:Spread
                    END:VEVENT
                    END:VCALENDAR
                    """.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8))
            .when()
                .put("/calendars/" + alice.id() + "/spread-" + i + "/spread.ics")
            .then()
                .statusCode(201);
        }

        // WHEN mongos reports how sabre.calendarobjects is distributed
        Map<String, Long> ownedEvents = ownedDocumentsPerShard("sabre.calendarobjects");

        // THEN every shard owns some events
        assertThat(ownedEvents)
            .containsOnlyKeys(SHARDS)
            .allSatisfy((shard, owned) -> assertThat(owned).as(shard).isPositive());
    }

    @Test
    void contactsShouldBeSpreadOverTheThreeShards() {
        // GIVEN 30 address books, each holding one contact: the hash of each new address book id picks a shard, so
        // that all of them land on at most 2 of the 3 shards with a chance of 3 x (2/3)^30
        for (int i = 0; i < 30; i++) {
            given(asAlice)
                .body("""
                    <d:mkcol xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav">
                      <d:set>
                        <d:prop>
                          <d:resourcetype>
                            <d:collection/>
                            <card:addressbook/>
                          </d:resourcetype>
                          <d:displayname>Spread</d:displayname>
                        </d:prop>
                      </d:set>
                    </d:mkcol>
                    """.getBytes(StandardCharsets.UTF_8))
            .when()
                .request("MKCOL", "/addressbooks/" + alice.id() + "/spread-" + i)
            .then()
                .statusCode(201);
            given(asAlice)
                .contentType("text/vcard; charset=utf-8")
                .body("""
                    BEGIN:VCARD
                    VERSION:3.0
                    FN:Spread
                    UID:spread
                    END:VCARD
                    """.getBytes(StandardCharsets.UTF_8))
            .when()
                .put("/addressbooks/" + alice.id() + "/spread-" + i + "/spread.vcf")
            .then()
                .statusCode(201);
        }

        // WHEN mongos reports how sabre.cards is distributed
        Map<String, Long> ownedContacts = ownedDocumentsPerShard("sabre.cards");

        // THEN every shard owns some contacts
        assertThat(ownedContacts)
            .containsOnlyKeys(SHARDS)
            .allSatisfy((shard, owned) -> assertThat(owned).as(shard).isPositive());
    }

    private Map<String, Long> ownedDocumentsPerShard(String namespace) {
        String mongoUri = dockerExtension.getDockerTwakeCalendarSetupSingleton()
            .getServiceUri(DockerService.MONGO, "mongodb").toString();
        try (MongoClient mongo = MongoClients.create(mongoUri)) {
            Document distribution = Flux.from(mongo.getDatabase("admin").aggregate(List.of(
                    new Document("$shardedDataDistribution", new Document()),
                    new Document("$match", new Document("ns", namespace)))))
                .blockFirst();
            assertThat(distribution).as("data distribution of " + namespace).isNotNull();
            return distribution.getList("shards", Document.class).stream()
                .collect(Collectors.toMap(
                    shard -> shard.getString("shardName"),
                    shard -> ((Number) shard.get("numOwnedDocuments")).longValue()));
        }
    }
}
