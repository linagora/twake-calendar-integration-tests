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

package com.linagora.dav.contracts.cal;

import static com.linagora.dav.CalendarAssert.assertThatCalendar;
import static com.linagora.dav.TestUtil.awaitEvery500Millis;
import static io.restassured.RestAssured.given;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.shaded.org.awaitility.core.ConditionFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.linagora.dav.AmqpTestHelper;
import com.linagora.dav.CalDavClient;
import com.linagora.dav.DockerTwakeCalendarExtension;
import com.linagora.dav.ITIPJsonBodyRequest;
import com.linagora.dav.OpenPaaSResource;
import com.linagora.dav.OpenPaasUser;

import io.restassured.RestAssured;
import net.javacrumbs.jsonunit.core.Option;

public abstract class ResourceAMQPMessageContract {

    private final ConditionFactory calmlyAwait = awaitEvery500Millis();
    private final ConditionFactory awaitAtMost = calmlyAwait.atMost(30, TimeUnit.SECONDS);

    private CalDavClient calDavClient;
    
    public abstract DockerTwakeCalendarExtension dockerExtension();

    @BeforeEach
    void setUp() {
        RestAssured.reset();
        calDavClient = new CalDavClient(dockerExtension().davHttpClient());
    }

    @Test
    void shouldReceiveMessageFromEventResourceCreatedExchange() throws IOException {
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "resource:calendar:event:created", "");

        OpenPaasUser testUser = dockerExtension().newTestUser();
        OpenPaasUser testUser2 = dockerExtension().newTestUser();
        OpenPaaSResource resource = dockerExtension().twakeCalendarProvisioningService()
            .createResource("projector", "This is a projector", testUser)
            .block();

        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000",
            resource.id());
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(testUser, eventUid, calendarData);

        String resourceEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(resource.id(), testUser), Optional::isPresent).get();
        // The organizer sent PARTSTAT=TENTATIVE for the resource: the resource's copy keeps its own answer,
        // NEEDS-ACTION until its administrators answer (esn-sabre #912)
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VTIMEZONE
            TZID:Asia/Ho_Chi_Minh
            BEGIN:STANDARD
            TZOFFSETFROM:+0700
            TZOFFSETTO:+0700
            TZNAME:ICT
            DTSTART:19700101T000000
            END:STANDARD
            END:VTIMEZONE
            BEGIN:VEVENT
            UID:{eventUid}
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning #01
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next week.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=TRUE;ROLE=REQ-PARTICIPANT;CUTYPE=RESOURCE;CN=projector:mailto:{resourceId}@open-paas.org
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", testUser.email())
            .replace("{attendeeEmail}", testUser2.email())
            .replace("{resourceId}", resource.id());

        String expected = """
            {
              "resourceId" : "{resourceId}",
              "eventId" : "{resourceEventId}.ics",
              "eventPath" : "/calendars/{resourceId}/{resourceId}/{resourceEventId}.ics",
              "ics" : "${json-unit.any-string}",
              "etag" : "${json-unit.any-string}"
            }
            """
            .replace("{resourceId}", resource.id())
            .replace("{eventUid}", eventUid)
            .replace("{resourceEventId}", resourceEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> resource.id().equals(message.path("resourceId").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("ics").asText())
                        .ignoringParticipantScheduleStatus()
                        .isEqualTo(expectedEventIcs);
                }));
    }

    @Test
    void shouldReceiveMessageFromEventResourceAcceptExchange() throws IOException {
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "resource:calendar:event:accepted", "");

        OpenPaasUser testUser = dockerExtension().newTestUser();
        OpenPaasUser testUser2 = dockerExtension().newTestUser();
        OpenPaasUser resourceAdmin = dockerExtension().newTestUser();
        OpenPaaSResource resource = dockerExtension().twakeCalendarProvisioningService()
            .createResource("projector", "This is a projector", resourceAdmin)
            .block();

        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000",
            resource.id());
        calDavClient.upsertCalendarEvent(testUser, eventUid, calendarData);

        String resourceEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(resource.id(), testUser), Optional::isPresent).get();

        String token = dockerExtension().twakeCalendarProvisioningService().generateToken();

        String updatedCalendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000",
            resource.id(),
            "ACCEPTED");
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(resource.id(), resourceEventId, updatedCalendarData, token);

        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VTIMEZONE
            TZID:Asia/Ho_Chi_Minh
            BEGIN:STANDARD
            TZOFFSETFROM:+0700
            TZOFFSETTO:+0700
            TZNAME:ICT
            DTSTART:19700101T000000
            END:STANDARD
            END:VTIMEZONE
            BEGIN:VEVENT
            UID:{eventUid}
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning #01
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next week.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=TENTATIVE;RSVP=TRUE;ROLE=REQ-PARTICIPANT;CUTYPE=RESOURCE;CN=projector:mailto:{resourceId}@open-paas.org
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", testUser.email())
            .replace("{attendeeEmail}", testUser2.email())
            .replace("{resourceId}", resource.id());

        String expected = """
            {
              "resourceId" : "{resourceId}",
              "eventId" : "{eventUid}",
              "eventPath" : "/calendars/{resourceId}/{resourceId}/{resourceEventId}.ics",
              "ics" : "${json-unit.any-string}",
              "etag" : "${json-unit.any-string}"
            }
            """
            .replace("{resourceId}", resource.id())
            .replace("{eventUid}", eventUid)
            .replace("{resourceEventId}", resourceEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> resource.id().equals(message.path("resourceId").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("ics").asText())
                        .ignoringParticipantScheduleStatus()
                        .ignoringAttendeePartStat(resource.id() + "@open-paas.org") // https://github.com/linagora/twake-calendar-integration-tests/issues/182
                        .isEqualTo(expectedEventIcs);
                }));
    }

    @Test
    void shouldReceiveMessageFromEventResourceDeclineExchange() throws IOException {
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "resource:calendar:event:declined", "");

        OpenPaasUser testUser = dockerExtension().newTestUser();
        OpenPaasUser testUser2 = dockerExtension().newTestUser();
        OpenPaasUser resourceAdmin = dockerExtension().newTestUser();
        OpenPaaSResource resource = dockerExtension().twakeCalendarProvisioningService()
            .createResource("projector", "This is a projector", resourceAdmin)
            .block();

        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000",
            resource.id());
        calDavClient.upsertCalendarEvent(testUser, eventUid, calendarData);

        String resourceEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(resource.id(), testUser), Optional::isPresent).get();

        String token = dockerExtension().twakeCalendarProvisioningService().generateToken();

        String updatedCalendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000",
            resource.id(),
            "DECLINED");
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(resource.id(), resourceEventId, updatedCalendarData, token);

        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VTIMEZONE
            TZID:Asia/Ho_Chi_Minh
            BEGIN:STANDARD
            TZOFFSETFROM:+0700
            TZOFFSETTO:+0700
            TZNAME:ICT
            DTSTART:19700101T000000
            END:STANDARD
            END:VTIMEZONE
            BEGIN:VEVENT
            UID:{eventUid}
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning #01
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next week.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=TENTATIVE;RSVP=TRUE;ROLE=REQ-PARTICIPANT;CUTYPE=RESOURCE;CN=projector:mailto:{resourceId}@open-paas.org
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", testUser.email())
            .replace("{attendeeEmail}", testUser2.email())
            .replace("{resourceId}", resource.id());

        String expected = """
            {
              "resourceId" : "{resourceId}",
              "eventId" : "{eventUid}",
              "eventPath" : "/calendars/{resourceId}/{resourceId}/{resourceEventId}.ics",
              "ics" : "${json-unit.any-string}",
              "etag" : "${json-unit.any-string}"
            }
            """
            .replace("{resourceId}", resource.id())
            .replace("{eventUid}", eventUid)
            .replace("{resourceEventId}", resourceEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> resource.id().equals(message.path("resourceId").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("ics").asText())
                        .ignoringParticipantScheduleStatus()
                        .ignoringAttendeePartStat(resource.id() + "@open-paas.org") // https://github.com/linagora/twake-calendar-integration-tests/issues/182
                        .isEqualTo(expectedEventIcs);
                }));
    }

    @ParameterizedTest(name = "forged REPLY sent {0}")
    @ValueSource(strings = {"through POST /itip", "with the ITIP verb"})
    void forgedReplyInTheResourceNameShouldNotPublishAcceptedWhileTheResourceHasNotAnswered(String transport) throws IOException {
        String queueName = "forged-resource-reply-" + UUID.randomUUID();
        dockerExtension().getChannel().queueDeclare(queueName, false, true, true, null);
        dockerExtension().getChannel().queueBind(queueName, "resource:calendar:event:accepted", "");
        dockerExtension().getChannel().queueBind(queueName, "resource:calendar:event:declined", "");
        BlockingQueue<JsonNode> messages = AmqpTestHelper.listenToQueue(dockerExtension().getChannel(), queueName);

        // Given an organizer, who is not an administrator of the projector, books it
        OpenPaasUser organizer = dockerExtension().newTestUser();
        OpenPaasUser attendee = dockerExtension().newTestUser();
        OpenPaasUser resourceAdmin = dockerExtension().newTestUser();
        OpenPaaSResource resource = dockerExtension().twakeCalendarProvisioningService()
            .createResource("projector", "This is a projector", resourceAdmin)
            .block();
        String eventUid = UUID.randomUUID().toString();
        calDavClient.upsertCalendarEvent(organizer, eventUid, generateCalendarData(
            eventUid,
            organizer.email(),
            attendee.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000",
            resource.id(),
            "NEEDS-ACTION"));
        awaitAtMost.until(() -> calDavClient.findFirstEventId(resource.id(), organizer), Optional::isPresent);

        // When the organizer forges a REPLY in the projector's name, accepting the booking
        String resourceAddress = resource.id() + "@open-paas.org";
        String forgedReply = ITIPJsonBodyRequest.builder()
            .ical(generateCalendarData(
                eventUid,
                organizer.email(),
                attendee.email(),
                "Sprint planning #01",
                "Twake Meeting Room",
                "This is a meeting to discuss the sprint planning for the next week.",
                "30250411T100000",
                "30250411T110000",
                resource.id(),
                "ACCEPTED")
                .replace("CALSCALE:GREGORIAN", "CALSCALE:GREGORIAN\nMETHOD:REPLY"))
            .sender(resourceAddress)
            .recipient(organizer.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();
        if (transport.equals("through POST /itip")) {
            given(dockerExtension().davRequestSpecification())
                .header("Authorization", organizer.impersonatedBasicAuth())
                .contentType("application/json")
                .accept("application/json")
                .body(forgedReply.getBytes(StandardCharsets.UTF_8))
            .when()
                .post("/itip")
            .then()
                .statusCode(204);
        } else {
            calDavClient.sendITIPRequest(organizer, URI.create("/calendars/" + organizer.id()), forgedReply).block();
        }

        // Then no acceptance is published in the projector's name: its own copy still awaits its administrators
        calmlyAwait.during(3, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .noneSatisfy(message -> assertThat(message.path("resourceId").asText()).isEqualTo(resource.id())));
    }

    private BlockingQueue<JsonNode> listenToQueue() {
        return AmqpTestHelper.listenToQueue(dockerExtension().getChannel(), dockerExtension().queueName());
    }

    private String generateCalendarData(String eventUid, String organizerEmail, String attendeeEmail,
                                        String summary,
                                        String location,
                                        String description,
                                        String dtstart,
                                        String dtend,
                                        String resourceId) {
        return generateCalendarData(eventUid, organizerEmail, attendeeEmail, summary, location, description, dtstart, dtend, resourceId, "TENTATIVE");
    }

    private String generateCalendarData(String eventUid, String organizerEmail, String attendeeEmail,
                                        String summary,
                                        String location,
                                        String description,
                                        String dtstart,
                                        String dtend,
                                        String resourceId,
                                        String partStat) {

        return """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VTIMEZONE
            TZID:Asia/Ho_Chi_Minh
            BEGIN:STANDARD
            TZOFFSETFROM:+0700
            TZOFFSETTO:+0700
            TZNAME:ICT
            DTSTART:19700101T000000
            END:STANDARD
            END:VTIMEZONE
            BEGIN:VEVENT
            UID:{eventUid}
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:{dtstart}
            DTEND;TZID=Asia/Ho_Chi_Minh:{dtend}
            SUMMARY:{summary}
            LOCATION:{location}
            DESCRIPTION:{description}
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT={partStat};RSVP=TRUE;ROLE=REQ-PARTICIPANT;CUTYPE=RESOURCE;CN=projector:mailto:{resourceId}@open-paas.org
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizerEmail)
            .replace("{attendeeEmail}", attendeeEmail)
            .replace("{summary}", summary)
            .replace("{location}", location)
            .replace("{description}", description)
            .replace("{dtstart}", dtstart)
            .replace("{dtend}", dtend)
            .replace("{partStat}", partStat)
            .replace("{resourceId}", resourceId);
    }
}
