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

import static com.linagora.dav.CalendarAssert.assertThatCalendar;
import static com.linagora.dav.TestUtil.awaitEvery500Millis;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.shaded.org.awaitility.core.ConditionFactory;
import org.xmlunit.assertj3.XmlAssert;

import com.linagora.dav.CalDavClient;
import com.linagora.dav.DockerTwakeCalendarExtensionV4_7;
import com.linagora.dav.DockerTwakeCalendarSetup.DockerService;
import com.linagora.dav.OpenPaasUser;
import com.linagora.dav.XMLUtil;
import com.linagora.dav.contracts.cal.CalDavContract;
import com.mongodb.reactivestreams.client.MongoClient;
import com.mongodb.reactivestreams.client.MongoClients;

import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import reactor.core.publisher.Flux;

/**
 * Smoke tests of esn-sabre on a MongoDB cluster of 3 shards (docker-twake-calendar-sharded-mongo.yml), with
 * sabre.calendarobjects sharded on { calendarid: "hashed" } and sabre.cards on
 * { addressbookid: "hashed" }. Each test covers a kind of query on these collections; the contracts
 * cover the behaviour itself.
 */
class SabreV4ShardedMongoSmokeTest {
    private static final List<String> SHARDS = List.of("shard1", "shard2", "shard3");

    @RegisterExtension
    static DockerTwakeCalendarExtensionV4_7 dockerExtension = DockerTwakeCalendarExtensionV4_7.withShardedMongo();

    private final ConditionFactory awaitAtMost = awaitEvery500Millis().atMost(30, TimeUnit.SECONDS);

    private CalDavClient calDavClient;
    private OpenPaasUser alice;
    private OpenPaasUser bob;
    private RequestSpecification asAlice;

    @BeforeEach
    void setUp() {
        RestAssured.reset();
        RestAssured.requestSpecification = dockerExtension.davRequestSpecification()
            .contentType("application/xml")
            .accept("application/xml");
        RestAssured.enableLoggingOfRequestAndResponseIfValidationFails();

        alice = dockerExtension.newTestUser();
        bob = dockerExtension.newTestUser();
        asAlice = given().header("Authorization", alice.impersonatedBasicAuth());
        calDavClient = new CalDavClient(dockerExtension.davHttpClient());
    }

    @Test
    void eventShouldBeCreatedReadUpdatedAndDeleted() {
        String eventPath = "/calendars/" + alice.id() + "/" + alice.id() + "/standup.ics";
        String ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:standup
            DTSTAMP:20250205T170516Z
            DTSTART:20250214T100000Z
            DTEND:20250214T101500Z
            SUMMARY:Standup
            END:VEVENT
            END:VCALENDAR
            """.replace("\n", "\r\n");
        String updatedIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:standup
            DTSTAMP:20250205T170516Z
            DTSTART:20250214T110000Z
            DTEND:20250214T111500Z
            SUMMARY:Standup, one hour later
            SEQUENCE:1
            END:VEVENT
            END:VCALENDAR
            """.replace("\n", "\r\n");

        // WHEN Alice creates an event
        given(asAlice)
            .contentType("text/calendar; charset=utf-8")
            .body(ics.getBytes(StandardCharsets.UTF_8))
        .when()
            .put(eventPath)
        .then()
            .statusCode(201);

        // THEN she reads it as uploaded
        String createdEvent = given(asAlice)
            .accept("*/*")
        .when()
            .get(eventPath)
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(createdEvent).isEqualTo(ics);

        // WHEN she updates it
        given(asAlice)
            .contentType("text/calendar; charset=utf-8")
            .body(updatedIcs.getBytes(StandardCharsets.UTF_8))
        .when()
            .put(eventPath)
        .then()
            .statusCode(204);

        // THEN she reads the new version
        String updatedEvent = given(asAlice)
            .accept("*/*")
        .when()
            .get(eventPath)
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(updatedEvent).isEqualTo(updatedIcs);

        // WHEN she deletes it
        given(asAlice)
        .when()
            .delete(eventPath)
        .then()
            .statusCode(204);

        // THEN it is gone
        given(asAlice)
            .accept("*/*")
        .when()
            .get(eventPath)
        .then()
            .statusCode(404);
    }

    @Test
    void timeRangeReportShouldOnlyListEventsOfTheRange() {
        // GIVEN Alice has an event in February and another in March
        given(asAlice)
            .contentType("text/calendar; charset=utf-8")
            .body("""
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//Sabre//Sabre VObject 4.1.3//EN
                BEGIN:VEVENT
                UID:in-range
                DTSTAMP:20250205T170516Z
                DTSTART:20250214T100000Z
                DTEND:20250214T110000Z
                SUMMARY:In the range
                END:VEVENT
                END:VCALENDAR
                """.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8))
        .when()
            .put("/calendars/" + alice.id() + "/" + alice.id() + "/in-range.ics")
        .then()
            .statusCode(201);
        given(asAlice)
            .contentType("text/calendar; charset=utf-8")
            .body("""
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//Sabre//Sabre VObject 4.1.3//EN
                BEGIN:VEVENT
                UID:out-of-range
                DTSTAMP:20250205T170516Z
                DTSTART:20250314T100000Z
                DTEND:20250314T110000Z
                SUMMARY:Out of the range
                END:VEVENT
                END:VCALENDAR
                """.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8))
        .when()
            .put("/calendars/" + alice.id() + "/" + alice.id() + "/out-of-range.ics")
        .then()
            .statusCode(201);

        // WHEN Alice queries the time range of February
        String responseBody = given(asAlice)
            .header("Depth", "1")
            .body("""
                <c:calendar-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                  <d:prop>
                    <d:getetag/>
                  </d:prop>
                  <c:filter>
                    <c:comp-filter name="VCALENDAR">
                      <c:comp-filter name="VEVENT">
                        <c:time-range start="20250201T000000Z" end="20250228T000000Z"/>
                      </c:comp-filter>
                    </c:comp-filter>
                  </c:filter>
                </c:calendar-query>
                """)
        .when()
            .request("REPORT", "/calendars/" + alice.id() + "/" + alice.id())
        .then()
            .statusCode(207)
            .extract().asString();

        // THEN only the February event is listed
        XmlAssert.assertThat(responseBody)
            .and("""
                <?xml version="1.0"?>
                <d:multistatus xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns" xmlns:cal="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/" xmlns:card="urn:ietf:params:xml:ns:carddav">
                  <d:response>
                    <d:href>/calendars/{aliceId}/{aliceId}/in-range.ics</d:href>
                    <d:propstat>
                      <d:prop>
                        <d:getetag>"ignored"</d:getetag>
                      </d:prop>
                      <d:status>HTTP/1.1 200 OK</d:status>
                    </d:propstat>
                  </d:response>
                </d:multistatus>
                """.replace("{aliceId}", alice.id()))
            .ignoreWhitespace()
            .withDifferenceEvaluator(CalDavContract.DIFFERENCE_EVALUATOR)
            .areSimilar();
    }

    @Test
    void syncCollectionShouldReportAddedEvent() {
        // GIVEN Alice adds an event to her calendar
        given(asAlice)
            .contentType("text/calendar; charset=utf-8")
            .body("""
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//Sabre//Sabre VObject 4.1.3//EN
                BEGIN:VEVENT
                UID:synced
                DTSTAMP:20250205T170516Z
                DTSTART:20250214T100000Z
                DTEND:20250214T110000Z
                SUMMARY:Synced
                END:VEVENT
                END:VCALENDAR
                """.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8))
        .when()
            .put("/calendars/" + alice.id() + "/" + alice.id() + "/synced.ics")
        .then()
            .statusCode(201);

        // WHEN Alice syncs the calendar from its initial sync token
        String responseBody = given(asAlice)
            .header("Depth", "0")
            .body("""
                <?xml version="1.0" encoding="utf-8" ?>
                <d:sync-collection xmlns:d="DAV:">
                  <d:sync-token>http://sabre.io/ns/sync/1</d:sync-token>
                  <d:sync-level>1</d:sync-level>
                  <d:prop>
                    <d:getetag/>
                  </d:prop>
                </d:sync-collection>
                """)
        .when()
            .request("REPORT", "/calendars/" + alice.id() + "/" + alice.id())
        .then()
            .statusCode(207)
            .extract().asString();

        // THEN the sync reports the new event and the next sync token
        XmlAssert.assertThat(responseBody)
            .and("""
                <?xml version="1.0"?>
                <d:multistatus xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns" xmlns:cal="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/" xmlns:card="urn:ietf:params:xml:ns:carddav">
                  <d:response>
                    <d:href>/calendars/{aliceId}/{aliceId}/synced.ics</d:href>
                    <d:propstat>
                      <d:prop>
                        <d:getetag>"ignored"</d:getetag>
                      </d:prop>
                      <d:status>HTTP/1.1 200 OK</d:status>
                    </d:propstat>
                  </d:response>
                  <d:sync-token>http://sabre.io/ns/sync/2</d:sync-token>
                </d:multistatus>
                """.replace("{aliceId}", alice.id()))
            .ignoreWhitespace()
            .withDifferenceEvaluator(CalDavContract.DIFFERENCE_EVALUATOR)
            .areSimilar();
    }

    @Test
    void organizerShouldSeeTheAcceptanceOfTheInvitedAttendee() {
        // GIVEN Alice invites Bob: the iTIP delivery looks Bob's copy up by UID
        String eventUid = UUID.randomUUID().toString();
        String invitation = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART:30250411T100000Z
            DTEND:30250411T110000Z
            SUMMARY:Sprint planning
            ORGANIZER:mailto:{alice}
            ATTENDEE;PARTSTAT=NEEDS-ACTION:mailto:{bob}
            ATTENDEE;PARTSTAT=ACCEPTED;ROLE=CHAIR:mailto:{alice}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid).replace("{alice}", alice.email()).replace("{bob}", bob.email());
        calDavClient.upsertCalendarEvent(alice, eventUid, invitation);
        String bobEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(bob), Optional::isPresent).get();

        // WHEN Bob accepts in his copy
        String acceptance = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART:30250411T100000Z
            DTEND:30250411T110000Z
            SUMMARY:Sprint planning
            ORGANIZER:mailto:{alice}
            ATTENDEE;PARTSTAT=ACCEPTED:mailto:{bob}
            ATTENDEE;PARTSTAT=ACCEPTED;ROLE=CHAIR:mailto:{alice}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid).replace("{alice}", alice.email()).replace("{bob}", bob.email());
        calDavClient.upsertCalendarEvent(bob, bobEventId, acceptance);

        // THEN the reply reaches Alice's copy, again looked up by UID
        awaitAtMost.untilAsserted(() -> {
            String responseBody = given(asAlice)
                .header("Depth", "1")
                .body("""
                    <c:calendar-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                      <d:prop>
                        <c:calendar-data/>
                      </d:prop>
                      <c:filter>
                        <c:comp-filter name="VCALENDAR">
                          <c:comp-filter name="VEVENT">
                            <c:prop-filter name="UID">
                              <c:text-match collation="i;octet">{eventUid}</c:text-match>
                            </c:prop-filter>
                          </c:comp-filter>
                        </c:comp-filter>
                      </c:filter>
                    </c:calendar-query>
                    """.replace("{eventUid}", eventUid))
            .when()
                .request("REPORT", "/calendars/" + alice.id() + "/" + alice.id())
            .then()
                .statusCode(207)
                .extract().asString();

            assertThatCalendar(XMLUtil.extractByXPath(responseBody, "//cal:calendar-data",
                Map.of("cal", "urn:ietf:params:xml:ns:caldav")))
                .ignoringParticipantScheduleStatus()
                .isEqualTo(acceptance);
        });
    }

    @Test
    void contactShouldBeCreatedReadUpdatedAndDeleted() {
        String contactPath = "/addressbooks/" + alice.id() + "/contacts/john.vcf";
        String vcard = """
            BEGIN:VCARD
            VERSION:3.0
            FN:John Doe
            N:Doe;John;;;
            EMAIL:john.doe@example.com
            UID:john
            END:VCARD
            """;
        String updatedVcard = """
            BEGIN:VCARD
            VERSION:3.0
            FN:John Smith
            N:Smith;John;;;
            EMAIL:john.smith@example.com
            UID:john
            END:VCARD
            """;

        // WHEN Alice creates a contact
        given(asAlice)
            .contentType("text/vcard; charset=utf-8")
            .body(vcard.getBytes(StandardCharsets.UTF_8))
        .when()
            .put(contactPath)
        .then()
            .statusCode(201);

        // THEN she reads it as uploaded
        String createdContact = given(asAlice)
            .accept("*/*")
        .when()
            .get(contactPath)
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(createdContact).isEqualTo(vcard);

        // WHEN she updates it
        given(asAlice)
            .contentType("text/vcard; charset=utf-8")
            .body(updatedVcard.getBytes(StandardCharsets.UTF_8))
        .when()
            .put(contactPath)
        .then()
            .statusCode(204);

        // THEN she reads the new version
        String updatedContact = given(asAlice)
            .accept("*/*")
        .when()
            .get(contactPath)
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(updatedContact).isEqualTo(updatedVcard);

        // WHEN she deletes it
        given(asAlice)
        .when()
            .delete(contactPath)
        .then()
            .statusCode(204);

        // THEN it is gone
        given(asAlice)
            .accept("*/*")
        .when()
            .get(contactPath)
        .then()
            .statusCode(404);
    }

    @Test
    void contactListingShouldPaginateInFullNameOrder() {
        // GIVEN Alice has 3 contacts
        Map.of("charlie", """
                BEGIN:VCARD
                VERSION:3.0
                FN:Charlie Brown
                UID:charlie
                END:VCARD
                """, "anna", """
                BEGIN:VCARD
                VERSION:3.0
                FN:Anna Zed
                UID:anna
                END:VCARD
                """, "bob", """
                BEGIN:VCARD
                VERSION:3.0
                FN:Bob Marley
                UID:bob
                END:VCARD
                """).forEach((uid, vcard) -> given(asAlice)
                .contentType("text/vcard; charset=utf-8")
                .body(vcard.getBytes(StandardCharsets.UTF_8))
            .when()
                .put("/addressbooks/" + alice.id() + "/contacts/" + uid + ".vcf")
            .then()
                .statusCode(201));

        // WHEN Alice lists them 2 by 2, following the next cursor
        JsonPath firstPage = given(asAlice)
            .contentType(ContentType.JSON)
            .accept(ContentType.JSON)
            .queryParams(Map.of("sort", "fn", "limit", 2))
            .get("/addressbooks/" + alice.id() + "/contacts")
            .then()
            .statusCode(200)
            .extract().jsonPath();
        JsonPath secondPage = given(asAlice)
            .contentType(ContentType.JSON)
            .accept(ContentType.JSON)
            .queryParams(Map.of("sort", "fn", "limit", 2, "after", firstPage.getString("next")))
            .get("/addressbooks/" + alice.id() + "/contacts")
            .then()
            .statusCode(200)
            .extract().jsonPath();

        String contacts = "/addressbooks/" + alice.id() + "/contacts/";
        // THEN the pages hold the contacts in full name order, and the last page links to no next one
        assertThat(firstPage.getList("_embedded.'dav:item'._links.self.href", String.class))
            .containsExactly(contacts + "anna.vcf", contacts + "bob.vcf");
        assertThat(secondPage.getList("_embedded.'dav:item'._links.self.href", String.class))
            .containsExactly(contacts + "charlie.vcf");
        assertThat(secondPage.getString("next")).isNull();
    }

    @Test
    void eventsAndContactsShouldBeSpreadOverTheThreeShards() {
        // GIVEN 30 calendars and 30 address books, each holding one item: the hash of each new calendar or address
        // book id picks a shard, so that all of them land on at most 2 of the 3 shards with a chance of 3 x (2/3)^30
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

        // WHEN mongos reports how the sabre collections are distributed
        // THEN every shard owns some events and some contacts
        assertThat(ownedDocumentsPerShard("sabre.calendarobjects"))
            .containsOnlyKeys(SHARDS)
            .allSatisfy((shard, owned) -> assertThat(owned).as(shard).isPositive());
        assertThat(ownedDocumentsPerShard("sabre.cards"))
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
