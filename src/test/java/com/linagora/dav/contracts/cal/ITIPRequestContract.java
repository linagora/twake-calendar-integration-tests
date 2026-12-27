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
import static com.linagora.dav.TestUtil.awaitAtMost;
import static com.linagora.dav.TestUtil.awaitEvery500Millis;
import static com.linagora.dav.contracts.cal.CalendarSharingContract.MAPPER;
import static io.restassured.RestAssured.given;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.AssertionsForInterfaceTypes.assertThat;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.linagora.dav.AmqpTestHelper;
import com.linagora.dav.CalDavClient;
import com.linagora.dav.CalDavClient.DelegationRight;
import com.linagora.dav.CalendarURL;
import com.linagora.dav.CalendarUtil;
import com.linagora.dav.DockerTwakeCalendarExtension;
import com.linagora.dav.ITIPJsonBodyRequest;
import com.linagora.dav.JsonCalendarEventData;
import com.linagora.dav.OpenPaasUser;
import com.linagora.dav.TestUtil;
import com.linagora.dav.XMLUtil;

import io.restassured.RestAssured;
import io.restassured.response.Response;
import net.fortuna.ical4j.model.Calendar;
import net.fortuna.ical4j.model.Parameter;
import net.fortuna.ical4j.model.Property;
import net.fortuna.ical4j.model.parameter.PartStat;
import net.fortuna.ical4j.model.property.Attendee;

public abstract class ITIPRequestContract {
    private static final DateTimeFormatter UTC_DATE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter LOCAL_DATE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");
    private static final ZoneId HO_CHI_MINH = ZoneId.of("Asia/Ho_Chi_Minh");

    public abstract DockerTwakeCalendarExtension extension();

    private CalDavClient calDavClient;

    private OpenPaasUser alice;
    private OpenPaasUser bob;
    private OpenPaasUser cedric;

    @BeforeEach
    void setUp() {
        RestAssured.reset();
        RestAssured.requestSpecification = extension().davRequestSpecification()
            .contentType("application/xml")
            .accept("application/xml");
        RestAssured.enableLoggingOfRequestAndResponseIfValidationFails();

        calDavClient = new CalDavClient(extension().davHttpClient());
        extension().twakeCalendarProvisioningService()
            .enableSharedCalendarModule()
            .block();

        alice = extension().newTestUser();
        bob = extension().newTestUser();
        cedric = extension().newTestUser();
    }

    @Test
    void itipRequestShouldResultInEventInDefaultCalendar() {
        // GIVEN Cedric and Bob, whose custom calendar must remain empty after the invitation
        String bobCustomCalendarId = UUID.randomUUID().toString();
        calDavClient.createNewCalendar(bob, bobCustomCalendarId, "Bob Custom Calendar", 2);
        String eventUid = "event-" + UUID.randomUUID();
        String ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting from Cedric
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        // WHEN sends an ITIP REQUEST to Bob
        String bobCalendarUri = "/calendars/" + bob.id();
        String body = ITIPJsonBodyRequest.builder()
            .ical(ics)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), body).block();

        Function<String, List<JsonNode>> bobEventsForUri = (uri) ->
            calDavClient.reportCalendarEvents(bob, uri,
                    Instant.parse("2025-09-01T00:00:00Z"),
                    Instant.parse("2025-11-01T00:00:00Z"))
                .collectList()
                .block();

        // THEN. Bob’s default calendar should have the event
        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();

        awaitAtMost.untilAsserted(() -> assertThat(bobEventsForUri.apply(bobDefaultCalendarUri))
            .anySatisfy(item -> {
                String json = item.toString();
                assertThat(json).contains(eventUid, "mailto:" + bob.email(), "Meeting from Cedric");
            }));

        // THEN. Bob’s custom calendar should remain empty
        String bobCustomCalendarUri = "/calendars/" + bob.id() + "/" + bobCustomCalendarId;
        List<JsonNode> customCalendarEvents = bobEventsForUri.apply(bobCustomCalendarUri);
        assertThat(customCalendarEvents).isEmpty();
    }

    @Test
    void itipUpdateShouldModifyEventInDefaultCalendar() {
        // GIVEN Cedric event with Bob
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Initial Meeting
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        calDavClient.upsertCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"), initialIcs);

        Function<String, List<JsonNode>> bobEventsForUri = uri -> calDavClient.reportCalendarEvents(
                bob, uri,
                Instant.parse("2025-09-01T00:00:00Z"),
                Instant.parse("2025-11-01T00:00:00Z"))
            .collectList()
            .block();

        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();

        // Ensure initial event is present
        List<JsonNode> beforeUpdate = bobEventsForUri.apply(bobDefaultCalendarUri);
        assertThat(beforeUpdate).anySatisfy(item -> {
            String json = item.toString();
            assertThat(json).contains(eventUid, "Initial Meeting");
        });

        // WHEN sends an update (change time and summary)
        String updatedIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251006T090000Z
            DTEND:20251006T100000Z
            SUMMARY:Updated Meeting
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String updatedBody = ITIPJsonBodyRequest.builder()
            .ical(updatedIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), updatedBody).block();

        // THEN Bob’s default calendar should be updated accordingly
        awaitAtMost.untilAsserted(() -> assertThat(bobEventsForUri.apply(bobDefaultCalendarUri))
            .anySatisfy(item -> {
                String json = item.toString();
                assertThat(json)
                    .contains(eventUid, "Updated Meeting")
                    .doesNotContain("Initial Meeting");
            }));
    }

    @Test
    protected void itipRequestWithoutOrganizerShouldStillUpdateEventInDefaultCalendar() {
        // GIVEN Bob already has an event
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Initial Meeting Without Organizer Update
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        calDavClient.upsertCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"), initialIcs);

        Function<String, List<JsonNode>> bobEventsForUri = uri -> calDavClient.reportCalendarEvents(
                bob, uri,
                Instant.parse("2025-09-01T00:00:00Z"),
                Instant.parse("2025-11-01T00:00:00Z"))
            .collectList()
            .block();

        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();
        assertThat(bobEventsForUri.apply(bobDefaultCalendarUri))
            .anySatisfy(item -> assertThat(item.toString())
                .contains("Initial Meeting Without Organizer Update"));

        // WHEN Cedric sends REQUEST update without ORGANIZER field
        String requestWithoutOrganizer = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080500Z
            DTSTART:20251006T090000Z
            DTEND:20251006T100000Z
            SUMMARY:Updated Meeting Without Organizer
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email());

        String requestBody = ITIPJsonBodyRequest.builder()
            .ical(requestWithoutOrganizer)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()), requestBody).block();

        // THEN Bob’s default calendar event should still be updated
        awaitAtMost.untilAsserted(() -> assertThat(bobEventsForUri.apply(bobDefaultCalendarUri))
            .anySatisfy(item -> {
                String json = item.toString();
                assertThat(json)
                    .contains(eventUid, "Updated Meeting Without Organizer")
                    .doesNotContain("Initial Meeting Without Organizer Update");
            }));
    }

    @Test
    protected void itipReplyWithoutOrganizerShouldStillUpdateOrganizerCalendarWithAttendeePartStat() {
        // GIVEN Cedric created an event with Bob
        String eventUid = "event-" + UUID.randomUUID();
        String organizerIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Reply Without Organizer Test
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        calDavClient.upsertCalendarEvent(cedric,
            URI.create("/calendars/" + cedric.id() + "/" + cedric.id() + "/" + eventUid + ".ics"),
            organizerIcs);

        Function<String, List<JsonNode>> cedricEventsForUri = uri ->
            calDavClient.reportCalendarEvents(cedric, uri,
                    Instant.parse("2025-09-01T00:00:00Z"),
                    Instant.parse("2025-11-01T00:00:00Z"))
                .collectList()
                .block();

        String cedricDefaultCalendarUri = "/calendars/" + cedric.id() + "/" + cedric.id();
        assertThat(cedricEventsForUri.apply(cedricDefaultCalendarUri))
            .anySatisfy(item -> assertThat(item.toString()).contains("NEEDS-ACTION"));

        // WHEN Bob sends REPLY without ORGANIZER field
        String replyWithoutOrganizer = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080500Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Reply Without Organizer Test
            ATTENDEE;CN=Bob;PARTSTAT=ACCEPTED:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email());

        String replyBody = ITIPJsonBodyRequest.builder()
            .ical(replyWithoutOrganizer)
            .sender(bob.email())
            .recipient(cedric.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();

        calDavClient.sendITIPRequest(cedric, URI.create("/calendars/" + cedric.id()), replyBody).block();

        // THEN Cedric’s default calendar event should still be updated with Bob's ACCEPTED status
        awaitAtMost.untilAsserted(() -> assertThat(cedricEventsForUri.apply(cedricDefaultCalendarUri))
            .anySatisfy(item -> {
                String json = item.toString();
                assertThat(json).contains(eventUid);
                assertThatJson(item)
                    .inPath("data[2][0][1]")
                    .isArray()
                    .anySatisfy(node -> assertThatJson(MAPPER.writeValueAsString(node))
                        .whenIgnoringPaths("[1].x-last-reply")
                        .isEqualTo("""
                              [
                              "attendee",
                              {
                                "cn": "Bob",
                                "partstat": "ACCEPTED",
                                "schedule-status": "${json-unit.ignore}"
                              },
                              "cal-address",
                              "mailto:%s"
                            ]""".formatted(bob.email())));
            }));
    }

    @Test
    protected void itipCancelWithoutOrganizerShouldStillCancelEventInDefaultCalendar() {
        // GIVEN Bob has an event from Cedric
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting To Be Cancelled Without Organizer
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String bobCalendarEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(bob, URI.create(bobCalendarEventUri), initialIcs);

        Function<String, List<JsonNode>> bobEventsForUri = uri ->
            calDavClient.reportCalendarEvents(bob, uri,
                    Instant.parse("2025-09-01T00:00:00Z"),
                    Instant.parse("2025-11-01T00:00:00Z"))
                .collectList()
                .block();

        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();
        assertThat(bobEventsForUri.apply(bobDefaultCalendarUri))
            .anySatisfy(item -> assertThat(item.toString())
                .contains("Meeting To Be Cancelled Without Organizer"));

        // WHEN Cedric sends CANCEL without ORGANIZER field
        String cancelWithoutOrganizer = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:CANCEL
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080100Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting To Be Cancelled Without Organizer
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            STATUS:CANCELLED
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email());

        String cancelBody = ITIPJsonBodyRequest.builder()
            .ical(cancelWithoutOrganizer)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("CANCEL")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()), cancelBody).block();

        // THEN Bob’s default calendar event should still be cancelled
        awaitAtMost.untilAsserted(() -> assertThat(bobEventsForUri.apply(bobDefaultCalendarUri))
            .filteredOn(item -> item.toString().contains(eventUid))
            .allSatisfy(item -> {
                String json = item.toString();
                assertThat(json).contains("CANCELLED");
                assertThatJson(item)
                    .inPath("data[2][0][1]")
                    .isArray()
                    .anySatisfy(node -> assertThatJson(MAPPER.writeValueAsString(node))
                        .isEqualTo("""
                              [
                              "attendee",
                              {
                                "cn": "Bob",
                                "partstat": "NEEDS-ACTION"
                              },
                              "cal-address",
                              "mailto:%s"
                            ]""".formatted(bob.email())));
            }));
    }

    @Test
    void itipCancelShouldRemoveEventFromDefaultCalendar() {
        // GIVEN Cedric an event with Bob
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting To Be Cancelled
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String bobCalendarEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(bob, URI.create(bobCalendarEventUri), initialIcs);

        Function<String, List<JsonNode>> bobEventsForUri = (uri) ->
            calDavClient.reportCalendarEvents(bob, uri,
                    Instant.parse("2025-09-01T00:00:00Z"),
                    Instant.parse("2025-11-01T00:00:00Z"))
                .collectList()
                .block();

        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();

        // Ensure event is present initially
        List<JsonNode> beforeCancel = bobEventsForUri.apply(bobDefaultCalendarUri);
        assertThat(beforeCancel).anySatisfy(item -> {
            String json = item.toString();
            assertThat(json).contains(eventUid, "Meeting To Be Cancelled");
        });

        // WHEN Cedric sends an ITIP CANCEL
        String cancelIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:CANCEL
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080100Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting To Be Cancelled
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            STATUS:CANCELLED
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String cancelBody = ITIPJsonBodyRequest.builder()
            .ical(cancelIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("CANCEL")
            .buildJson();
        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), cancelBody).block();

        // THEN Bob’s default calendar should reflect cancellation
        awaitAtMost.untilAsserted(() -> assertThat(bobEventsForUri.apply(bobDefaultCalendarUri))
            .filteredOn(item -> item.toString().contains(eventUid))
            .allSatisfy(item -> {
                String json = item.toString();
                assertThat(json).contains("CANCELLED");
            }));
    }

    @Test
    void itipReplyShouldUpdateOrganizerCalendarWithAttendeePartStat() {
        // GIVEN Cedric created an event with Bob
        String eventUid = "event-" + UUID.randomUUID();
        String ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting with Bob
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String organizerEventUri = "/calendars/" + cedric.id() + "/" + cedric.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(cedric, URI.create(organizerEventUri), ics);

        Function<String, List<JsonNode>> cedricEventsForUri = uri ->
            calDavClient.reportCalendarEvents(cedric, uri,
                    Instant.parse("2025-09-01T00:00:00Z"),
                    Instant.parse("2025-11-01T00:00:00Z"))
                .collectList()
                .block();

        // Ensure Cedric has the event
        String cedricDefaultCalendarUri = "/calendars/" + cedric.id() + "/" + cedric.id();
        List<JsonNode> beforeReply = cedricEventsForUri.apply(cedricDefaultCalendarUri);
        assertThat(beforeReply).anySatisfy(item -> {
            String json = item.toString();
            assertThat(json).contains(eventUid);
            assertThatJson(item)
                .inPath("data[2][0][1]")
                .isArray()
                .anySatisfy(node -> assertThatJson(MAPPER.writeValueAsString(node))
                    .isEqualTo("""
                          [
                          "attendee",
                          {
                            "cn": "Bob",
                            "partstat": "NEEDS-ACTION",
                            "schedule-status": "${json-unit.ignore}"
                          },
                          "cal-address",
                          "mailto:%s"
                        ]""".formatted(bob.email())));
        });

        // WHEN sends a REPLY (ACCEPTED)
        String replyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080500Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting with Bob
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=ACCEPTED:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String replyBody = ITIPJsonBodyRequest.builder()
            .ical(replyIcs)
            .sender(bob.email())
            .recipient(cedric.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();

        String cedricCalendarUri = "/calendars/" + cedric.id();
        calDavClient.sendITIPRequest(cedric, URI.create(cedricCalendarUri), replyBody).block();

        // THEN Cedric’s calendar should reflect Bob’s partstat = ACCEPTED
        awaitAtMost.untilAsserted(() -> assertThat(cedricEventsForUri.apply(cedricDefaultCalendarUri)).anySatisfy(item -> {
            String json = item.toString();
            assertThat(json).contains(eventUid);
            assertThatJson(item)
                .inPath("data[2][0][1]")
                .isArray()
                .anySatisfy(node -> assertThatJson(MAPPER.writeValueAsString(node))
                    .whenIgnoringPaths("[1].x-last-reply")
                    .isEqualTo("""
                          [
                          "attendee",
                          {
                            "cn": "Bob",
                            "partstat": "ACCEPTED",
                            "schedule-status": "${json-unit.ignore}"
                          },
                          "cal-address",
                          "mailto:%s"
                        ]""".formatted(bob.email())));
        }));
    }
    @Test
    void itipShouldPropagateAttendanceUpdatesToOtherAttendants() {
        // GIVEN Cedric created an event with Bob
        String eventUid = "event-" + UUID.randomUUID();
        String ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting with Bob
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email(), alice.email());

        String organizerEventUri = "/calendars/" + cedric.id() + "/" + cedric.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(cedric, URI.create(organizerEventUri), ics);

        Function<String, List<JsonNode>> cedricEventsForUri = uri ->
            calDavClient.reportCalendarEvents(cedric, uri,
                    Instant.parse("2025-09-01T00:00:00Z"),
                    Instant.parse("2025-11-01T00:00:00Z"))
                .collectList()
                .block();

        // Ensure Cedric has the event
        String cedricDefaultCalendarUri = "/calendars/" + cedric.id() + "/" + cedric.id();
        List<JsonNode> beforeReply = cedricEventsForUri.apply(cedricDefaultCalendarUri);
        assertThat(beforeReply).anySatisfy(item -> {
            String json = item.toString();
            assertThat(json).contains(eventUid);
            assertThatJson(item)
                .inPath("data[2][0][1]")
                .isArray()
                .anySatisfy(node -> assertThatJson(MAPPER.writeValueAsString(node))
                    .isEqualTo("""
                          [
                          "attendee",
                          {
                            "cn": "Bob",
                            "partstat": "NEEDS-ACTION",
                            "schedule-status": "${json-unit.ignore}"
                          },
                          "cal-address",
                          "mailto:%s"
                        ]""".formatted(bob.email())));
        });

        // WHEN sends a REPLY (ACCEPTED)
        String replyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080500Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting with Bob
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=ACCEPTED:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email(), alice.email());

        String replyBody = ITIPJsonBodyRequest.builder()
            .ical(replyIcs)
            .sender(bob.email())
            .recipient(cedric.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();

        String cedricCalendarUri = "/calendars/" + cedric.id();
        calDavClient.sendITIPRequest(cedric, URI.create(cedricCalendarUri), replyBody).block();

        // THEN Alice’s calendar should reflect Bob’s partstat = ACCEPTED
        String aliceDefaultCalendarUri = "/calendars/" + alice.id() + "/" + alice.id();
        Function<String, List<JsonNode>> aliceEventsForUri = uri ->
            calDavClient.reportCalendarEvents(alice, uri,
                    Instant.parse("2025-09-01T00:00:00Z"),
                    Instant.parse("2025-11-01T00:00:00Z"))
                .collectList()
                .block();
        awaitAtMost.untilAsserted(() -> assertThat(aliceEventsForUri.apply(aliceDefaultCalendarUri)).anySatisfy(item -> {
            String json = item.toString();
            assertThat(json).contains(eventUid);
            assertThatJson(item)
                .inPath("data[2][0][1]")
                .isArray()
                .anySatisfy(node -> assertThatJson(MAPPER.writeValueAsString(node))
                    .isEqualTo("""
                          [
                          "attendee",
                          {
                            "cn": "Bob",
                            "partstat": "ACCEPTED"
                          },
                          "cal-address",
                          "mailto:%s"
                        ]""".formatted(bob.email())));
        }));
    }

    @Test
    void itipCounterShouldAppearInOrganizerInbox() {
        // GIVEN Bob creates an event and invites Alice
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T080000Z
            DTSTART:30251005T090000Z
            DTEND:30251005T100000Z
            SUMMARY:Meeting proposed by Bob
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), alice.email());

        String organizerEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(bob, URI.create(organizerEventUri), initialIcs);

        // Ensure Alice has the event before she sends COUNTER
        String aliceDefaultCalendarUri = "/calendars/" + alice.id() + "/" + alice.id();
        awaitAtMost.untilAsserted(() -> {
            List<JsonNode> aliceEvents = calDavClient.reportCalendarEvents(
                    alice,
                    aliceDefaultCalendarUri,
                    Instant.parse("3025-09-01T00:00:00Z"),
                    Instant.parse("3025-11-01T00:00:00Z"))
                .collectList()
                .block();

            assertThat(aliceEvents).anySatisfy(item -> {
                String json = item.toString();
                assertThat(json).contains(eventUid, "mailto:" + alice.email(), "mailto:" + bob.email());
            });
        });

        // WHEN Alice sends an ITIP COUNTER to Bob with a proposed new time
        String counterIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:COUNTER
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T081000Z
            DTSTART:30251005T100000Z
            DTEND:30251005T110000Z
            SUMMARY:Meeting proposed by Bob - new proposal
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), alice.email());

        String counterBody = ITIPJsonBodyRequest.builder()
            .ical(counterIcs)
            .sender(alice.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("COUNTER")
            .buildJson();

        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(alice, URI.create(bobCalendarUri), counterBody).block();

        // THEN Bob's inbox should contain the COUNTER sent by Alice
        String bobInboxUri = "/calendars/" + bob.id() + "/inbox/";
        awaitAtMost.untilAsserted(() -> {
            List<JsonNode> bobInboxItems = calDavClient.reportCalendarEvents(
                    bob,
                    bobInboxUri,
                    Instant.parse("3025-09-01T00:00:00Z"),
                    Instant.parse("3025-11-01T00:00:00Z"))
                .collectList()
                .block();

            assertThat(bobInboxItems)
                .as("Bob should receive Alice's COUNTER proposal in inbox")
                .anySatisfy(item -> {
                    String json = item.toString();
                    assertThat(json).contains(eventUid, "\"COUNTER\"", "mailto:" + alice.email(), "mailto:" + bob.email());
                });
        });
    }

    @Test
    protected void itipREQUESTShouldFailWhenAuthenticatedUserDoesNotMatchPayloadRecipient() {
        // GIVEN payload recipient is Bob but authenticated user is Alice
        String eventUid = "event-" + UUID.randomUUID();
        String requestIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Request with invalid auth/recipient mapping
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String requestBody = ITIPJsonBodyRequest.builder()
            .ical(requestIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        // WHEN Alice sends REQUEST to Bob's calendar endpoint
        assertThatThrownBy(() -> calDavClient.sendITIPRequest(alice, URI.create("/calendars/" + bob.id()), requestBody).block())
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Unexpected status code: 403");

        // THEN request is rejected and Bob's calendar remains unchanged
        List<JsonNode> eventsAfter = calDavClient.reportCalendarEvents(bob,
                "/calendars/" + bob.id() + "/" + bob.id(),
                Instant.parse("2025-09-01T00:00:00Z"),
                Instant.parse("2025-11-01T00:00:00Z"))
            .collectList()
            .block();

        assertThat(eventsAfter.toString())
            .as("Request should be rejected and Bob's calendar should not contain uid %s", eventUid)
            .doesNotContain(eventUid);
    }

    @Test
    protected void itipCANCELShouldFailWhenAuthenticatedUserDoesNotMatchPayloadRecipient() {
        // GIVEN Bob has an existing event but authenticated user is not the payload recipient
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Cancelable Meeting
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());
        calDavClient.upsertCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"), initialIcs);

        String cancelIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:CANCEL
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T120000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Cancelable Meeting
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            STATUS:CANCELLED
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String cancelBody = ITIPJsonBodyRequest.builder()
            .ical(cancelIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("CANCEL")
            .buildJson();

        // WHEN Alice sends CANCEL targeting Bob's calendar
        assertThatThrownBy(() -> calDavClient.sendITIPRequest(alice, URI.create("/calendars/" + bob.id()), cancelBody).block())
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Unexpected status code: 403");

        // THEN cancellation is rejected and Bob's event is not cancelled
        String bobEvent = calDavClient.getCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"));
        assertThat(bobEvent)
            .contains("UID:" + eventUid)
            .contains("SUMMARY:Cancelable Meeting")
            .doesNotContain("STATUS:CANCELLED");
    }

    @Test
    protected void itipREPLYShouldFailWhenAuthenticatedUserDoesNotMatchPayloadRecipient() {
        // GIVEN Bob owns an event with Cedric as attendee but authenticated user is Alice
        String eventUid = "event-" + UUID.randomUUID();
        String organizerIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Reply authorization check
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Cedric;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), cedric.email());
        calDavClient.upsertCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"), organizerIcs);

        String replyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T090000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Reply authorization check
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Cedric;PARTSTAT=ACCEPTED:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), cedric.email());

        String replyBody = ITIPJsonBodyRequest.builder()
            .ical(replyIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();

        // WHEN Alice sends REPLY for Cedric to Bob's calendar
        assertThatThrownBy(() -> calDavClient.sendITIPRequest(alice, URI.create("/calendars/" + bob.id()), replyBody).block())
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Unexpected status code: 403");

        // THEN reply is rejected and attendee partstat stays unchanged
        String bobEvent = calDavClient.getCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"));
        assertThat(CalendarUtil.getAttendeePartStat(bobEvent, cedric.email())).isEqualTo(PartStat.NEEDS_ACTION);
    }

    @Test
    protected void itipCOUNTERShouldFailWhenAuthenticatedUserDoesNotMatchPayloadSender() {
        // GIVEN payload sender is Alice but authenticated user is Cedric
        String eventUid = "event-" + UUID.randomUUID();
        String organizerIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T080000Z
            DTSTART:30251005T090000Z
            DTEND:30251005T100000Z
            SUMMARY:Counter authorization check
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), alice.email());

        calDavClient.upsertCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"), organizerIcs);

        String counterIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:COUNTER
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T081000Z
            DTSTART:30251005T100000Z
            DTEND:30251005T110000Z
            SUMMARY:Counter authorization check - proposal
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), alice.email());

        String counterBody = ITIPJsonBodyRequest.builder()
            .ical(counterIcs)
            .sender(alice.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("COUNTER")
            .buildJson();

        // WHEN Cedric sends COUNTER on behalf of Alice without delegation
        assertThatThrownBy(() -> calDavClient.sendITIPRequest(cedric, URI.create("/calendars/" + bob.id()), counterBody).block())
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Unexpected status code: 403");

        // THEN counter is rejected and Bob's inbox does not receive COUNTER
        List<JsonNode> bobInboxItems = calDavClient.reportCalendarEvents(
                bob,
                "/calendars/" + bob.id() + "/inbox/",
                Instant.parse("3025-09-01T00:00:00Z"),
                Instant.parse("3025-11-01T00:00:00Z"))
            .collectList()
            .block();

        assertThat(bobInboxItems)
            .noneSatisfy(item -> assertThat(item.toString())
                .contains(eventUid)
                .contains("\"COUNTER\""));
    }

    @Test
    protected void itipCOUNTERShouldSucceedWhenAuthenticatedUserIsDelegatedByPayloadSender() {
        // GIVEN Bob invites Alice and Alice delegated READ_WRITE rights to Cedric
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T080000Z
            DTSTART:30251005T090000Z
            DTEND:30251005T100000Z
            SUMMARY:Delegated counter proposal
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), alice.email());

        calDavClient.upsertCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"), initialIcs);

        calDavClient.grantDelegation(alice, alice.id(), cedric, DelegationRight.READ_WRITE);

        String counterIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:COUNTER
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T081000Z
            DTSTART:30251005T100000Z
            DTEND:30251005T110000Z
            SUMMARY:Delegated counter proposal - new slot
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), alice.email());

        String counterBody = ITIPJsonBodyRequest.builder()
            .ical(counterIcs)
            .sender(alice.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("COUNTER")
            .buildJson();

        // WHEN Cedric sends COUNTER on behalf of Alice
        calDavClient.sendITIPRequest(cedric, URI.create("/calendars/" + bob.id()), counterBody).block();

        // THEN Bob receives delegated COUNTER in inbox
        awaitAtMost.untilAsserted(() -> {
            List<JsonNode> bobInboxItems = calDavClient.reportCalendarEvents(
                    bob,
                    "/calendars/" + bob.id() + "/inbox/",
                    Instant.parse("3025-09-01T00:00:00Z"),
                    Instant.parse("3025-11-01T00:00:00Z"))
                .collectList()
                .block();

            assertThat(bobInboxItems)
                .as("Bob should receive delegated COUNTER sent on behalf of Alice")
                .anySatisfy(item -> {
                    String json = item.toString();
                    assertThat(json).contains(eventUid, "\"COUNTER\"", "mailto:" + bob.email(), "mailto:" + alice.email());
                });
        });
    }

    @Test
    protected void itipCOUNTERShouldFailWhenAuthenticatedUserHasOnlyREADDelegationFromPayloadSender() {
        // GIVEN Bob invites Alice and Alice delegated only READ rights to Cedric
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T080000Z
            DTSTART:30251005T090000Z
            DTEND:30251005T100000Z
            SUMMARY:Read-only delegated counter proposal
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), alice.email());

        calDavClient.upsertCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"), initialIcs);
        calDavClient.grantDelegation(alice, alice.id(), cedric, DelegationRight.READ);

        String counterIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:COUNTER
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T081000Z
            DTSTART:30251005T100000Z
            DTEND:30251005T110000Z
            SUMMARY:Read-only delegated counter proposal - new slot
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), alice.email());

        String counterBody = ITIPJsonBodyRequest.builder()
            .ical(counterIcs)
            .sender(alice.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("COUNTER")
            .buildJson();

        // WHEN Cedric sends COUNTER on behalf of Alice with READ-only delegation
        assertThatThrownBy(() -> calDavClient.sendITIPRequest(cedric, URI.create("/calendars/" + bob.id()), counterBody).block())
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Unexpected status code: 403");

        // THEN Bob does not receive COUNTER in inbox
        List<JsonNode> bobInboxItems = calDavClient.reportCalendarEvents(
                bob,
                "/calendars/" + bob.id() + "/inbox/",
                Instant.parse("3025-09-01T00:00:00Z"),
                Instant.parse("3025-11-01T00:00:00Z"))
            .collectList()
            .block();

        assertThat(bobInboxItems)
            .noneSatisfy(item -> assertThat(item.toString())
                .contains(eventUid)
                .contains("\"COUNTER\""));
    }

    @Test
    void itipCounterShouldReturn400WhenProposedStartIsInThePast() {
        // GIVEN Bob invites Alice to an upcoming event
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobEventInvitingAlice(eventUid, """
            DTSTART:%s
            DTEND:%s""".formatted(utcDateTime(Duration.ofDays(1)), utcDateTime(Duration.ofDays(1).plusHours(1))));

        // WHEN Alice proposes a slot that is already past
        String counterIcs = counterIcs("""
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:%s
            DTSTART:%s
            DTEND:%s
            SUMMARY:Counter in the past
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            """.formatted(eventUid, utcDateTime(Duration.ZERO), utcDateTime(Duration.ofHours(-2)), utcDateTime(Duration.ofHours(-1)),
                bob.email(), alice.email()));

        // THEN the COUNTER is rejected and never reaches Bob
        assertCounterRejectedWith400(eventUid, counterIcs);
    }

    @Test
    void itipCounterShouldReturn400WhenProposedAllDayStartIsInThePast() {
        // GIVEN Bob invites Alice to an upcoming all-day event
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobEventInvitingAlice(eventUid, """
            DTSTART;VALUE=DATE:%s
            DTEND;VALUE=DATE:%s""".formatted(utcDate(1), utcDate(2)));

        // WHEN Alice proposes a day that is already past
        String counterIcs = counterIcs("""
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:%s
            DTSTART;VALUE=DATE:%s
            DTEND;VALUE=DATE:%s
            SUMMARY:All-day counter in the past
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            """.formatted(eventUid, utcDateTime(Duration.ZERO), utcDate(-1), utcDate(0), bob.email(), alice.email()));

        // THEN the COUNTER is rejected and never reaches Bob
        assertCounterRejectedWith400(eventUid, counterIcs);
    }

    @Test
    void itipCounterShouldBeDeliveredWhenProposedAllDayStartIsInTheFuture() {
        // GIVEN Bob invites Alice to an upcoming all-day event
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobEventInvitingAlice(eventUid, """
            DTSTART;VALUE=DATE:%s
            DTEND;VALUE=DATE:%s""".formatted(utcDate(1), utcDate(2)));

        // WHEN Alice proposes another upcoming day
        String counterIcs = counterIcs("""
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:%s
            DTSTART;VALUE=DATE:%s
            DTEND;VALUE=DATE:%s
            SUMMARY:All-day counter in the future
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            """.formatted(eventUid, utcDateTime(Duration.ZERO), utcDate(2), utcDate(3), bob.email(), alice.email()));

        // THEN the COUNTER is accepted and reaches Bob
        assertCounterDelivered(eventUid, counterIcs);
    }

    // Both this test and the server take "today" as the current UTC date. Should UTC midnight pass
    // between building the COUNTER and the server checking it, the proposed day becomes yesterday and
    // the server answers 400: a rare false failure, limited to a run around 00:00 UTC.
    @Test
    void itipCounterShouldBeDeliveredWhenProposedAllDayStartIsToday() {
        // GIVEN Bob invites Alice to an upcoming all-day event
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobEventInvitingAlice(eventUid, """
            DTSTART;VALUE=DATE:%s
            DTEND;VALUE=DATE:%s""".formatted(utcDate(1), utcDate(2)));

        // WHEN Alice proposes today: it has already begun, yet it is not over
        String counterIcs = counterIcs("""
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:%s
            DTSTART;VALUE=DATE:%s
            DTEND;VALUE=DATE:%s
            SUMMARY:All-day counter for today
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            """.formatted(eventUid, utcDateTime(Duration.ZERO), utcDate(0), utcDate(1), bob.email(), alice.email()));

        // THEN the COUNTER is accepted and reaches Bob
        assertCounterDelivered(eventUid, counterIcs);
    }

    @Test
    void itipCounterShouldReturn400WhenProposedOccurrenceStartIsInThePast() {
        // GIVEN Bob invites Alice to a daily recurring event which started a month ago
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobDailyEventInvitingAlice(eventUid);

        // WHEN Alice proposes, for yesterday's occurrence, a proposed slot that is already past
        String counterIcs = counterIcs(occurrenceCounter(eventUid, -1));

        // THEN the COUNTER is rejected and never reaches Bob
        assertCounterRejectedWith400(eventUid, counterIcs);
    }

    @Test
    void itipCounterShouldReturn400WhenOneOfProposedOccurrencesStartsInThePast() {
        // GIVEN Bob invites Alice to a daily recurring event which started a month ago
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobDailyEventInvitingAlice(eventUid);

        // WHEN Alice proposes new slots for two occurrences, tomorrow's one and yesterday's one
        String counterIcs = counterIcs(occurrenceCounter(eventUid, 1) + occurrenceCounter(eventUid, -1));

        // THEN the whole COUNTER is rejected and never reaches Bob
        assertCounterRejectedWith400(eventUid, counterIcs);
    }

    @Test
    void itipCounterShouldBeDeliveredWhenProposedOccurrenceStartIsInTheFuture() {
        // GIVEN Bob invites Alice to a daily recurring event which started a month ago
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobDailyEventInvitingAlice(eventUid);

        // WHEN Alice proposes an upcoming slot for yesterday's occurrence
        String counterIcs = counterIcs(occurrenceCounter(eventUid, 1));

        // THEN the COUNTER is accepted and reaches Bob
        assertCounterDelivered(eventUid, counterIcs);
    }

    @Test
    void itipCounterShouldBeDeliveredWhenItContainsRecurringMaster() {
        // GIVEN Bob invites Alice to a daily recurring event
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobDailyEventInvitingAlice(eventUid);

        // WHEN Alice proposes a new time for the whole series
        String counterIcs = counterIcs("""
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:%s
            DTSTART;TZID=Asia/Ho_Chi_Minh:%s
            DTEND;TZID=Asia/Ho_Chi_Minh:%s
            RRULE:FREQ=DAILY
            SEQUENCE:1
            SUMMARY:Series counter
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            """.formatted(eventUid, utcDateTime(Duration.ZERO), hoChiMinhDateTime(-30, 14), hoChiMinhDateTime(-30, 15),
                bob.email(), alice.email()));

        // THEN the COUNTER is not checked and reaches Bob
        assertCounterDelivered(eventUid, counterIcs);
    }

    @Test
    void itipCounterSentViaMethodOverrideShouldReturn400WhenProposedStartIsInThePast() {
        // GIVEN Bob invites Alice to an upcoming event
        String eventUid = "event-" + UUID.randomUUID();
        upsertBobEventInvitingAlice(eventUid, """
            DTSTART:%s
            DTEND:%s""".formatted(utcDateTime(Duration.ofDays(1)), utcDateTime(Duration.ofDays(1).plusHours(1))));
        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();

        // WHEN Alice proposes a past slot the way the web client does (POST + X-Http-Method-Override: ITIP)
        String counterIcs = counterIcs("""
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:%s
            DTSTART:%s
            DTEND:%s
            SUMMARY:Counter in the past
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            """.formatted(eventUid, utcDateTime(Duration.ZERO), utcDateTime(Duration.ofHours(-2)), utcDateTime(Duration.ofHours(-1)),
                bob.email(), alice.email()));
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(counterIcs, alice.email(), bob.email(), eventUid, 1);

        // THEN the COUNTER is rejected and never reaches Bob
        assertThatThrownBy(() -> calDavClient.sendITIPViaMethodOverride(alice, attendeeEventId, counterRequest))
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Unexpected status code: 400");
        assertNoCounterInBobInbox(eventUid);
    }

    @ParameterizedTest(name = "COUNTER sent {0}")
    @ValueSource(strings = {"with the ITIP verb", "via X-Http-Method-Override"})
    void itipCounterToExternalOrganizerShouldNeverPublishTheEventAtTheRequestPathAsOldMessage(String transport) throws IOException {
        // Given Bob keeps a meeting in his own calendar, which he shares with nobody
        String bobEventUid = "event-" + UUID.randomUUID();
        URI bobEventUri = URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + bobEventUid + ".ics");
        calDavClient.upsertCalendarEvent(bob, bobEventUri, """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T080000Z
            DTSTART:30251005T090000Z
            DTEND:30251005T100000Z
            SUMMARY:Bob confidential board meeting
            DESCRIPTION:Bob confidential acquisition agenda
            END:VEVENT
            END:VCALENDAR
            """.formatted(bobEventUid));

        // And Alice keeps her own copy of a meeting organized by an external address
        String externalOrganizer = "organizer-" + UUID.randomUUID() + "@external-organizer.invalid";
        String aliceEventUid = "event-" + UUID.randomUUID();
        calDavClient.upsertCalendarEvent(alice, URI.create("/calendars/" + alice.id() + "/" + alice.id() + "/" + aliceEventUid + ".ics"), """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:30251003T080000Z
            DTSTART:30251005T090000Z
            DTEND:30251005T100000Z
            SUMMARY:Alice external meeting
            ORGANIZER:mailto:%s
            ATTENDEE;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(aliceEventUid, externalOrganizer, alice.email()));

        String queueName = "itip-counter-old-message-" + UUID.randomUUID();
        extension().getChannel().queueDeclare(queueName, false, true, true, null);
        extension().getChannel().queueBind(queueName, "calendar:itip:localDelivery", "");
        BlockingQueue<JsonNode> localDeliveryMessages = AmqpTestHelper.listenToQueue(extension().getChannel(), queueName);

        // When Alice sends a COUNTER of her meeting to the external organizer on the path of Bob's event
        String counterBody = ITIPJsonBodyRequest.builder()
            .ical(counterIcs("""
                BEGIN:VEVENT
                UID:%s
                DTSTAMP:30251003T081000Z
                DTSTART:30251005T100000Z
                DTEND:30251005T110000Z
                SUMMARY:Alice external meeting
                ORGANIZER:mailto:%s
                ATTENDEE;PARTSTAT=NEEDS-ACTION:mailto:%s
                END:VEVENT
                """.formatted(aliceEventUid, externalOrganizer, alice.email())))
            .sender(alice.email())
            .recipient(externalOrganizer)
            .uid(aliceEventUid)
            .method("COUNTER")
            .buildJson();
        calDavClient.sendITIPRequest(alice, bobEventUri, counterBody, transport.startsWith("via")).block();

        // Then the COUNTER is published for the side service with Alice's own copy as the previous
        // revision, and never Bob's event, which Alice cannot read
        awaitAtMost.untilAsserted(() -> assertThat(localDeliveryMessages)
            .anySatisfy(message -> {
                assertThat(message.path("method").asText()).isEqualTo("COUNTER");
                assertThat(message.path("uid").asText()).isEqualTo(aliceEventUid);
                assertThat(message.toString())
                    .doesNotContain(bobEventUid)
                    .doesNotContain("Bob confidential board meeting")
                    .doesNotContain("Bob confidential acquisition agenda");
                assertThat(message.path("oldMessage").asText())
                    .contains("UID:" + aliceEventUid)
                    .contains("SUMMARY:Alice external meeting");
            }));
    }

    private void upsertBobEventInvitingAlice(String eventUid, String timeProperties) {
        String organizerIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:%s
            %s
            SUMMARY:Counter date check
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, utcDateTime(Duration.ZERO), timeProperties, bob.email(), alice.email());

        calDavClient.upsertCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics"), organizerIcs);
        awaitAliceCopy(eventUid);
    }

    // Sabre only accepts a COUNTER addressed to the organizer of the sender's stored copy of the event
    private void awaitAliceCopy(String eventUid) {
        awaitAtMost.untilAsserted(() -> assertThat(calDavClient.reportCalendarEvents(
                    alice,
                    "/calendars/" + alice.id() + "/" + alice.id(),
                    Instant.now().minus(Duration.ofDays(60)),
                    Instant.now().plus(Duration.ofDays(60)))
                .collectList()
                .block())
            .as("Alice should have her copy of Bob's event")
            .anySatisfy(item -> assertThat(item.toString()).contains(eventUid)));
    }

    // Daily at 10:00 Ho Chi Minh time, starting a month ago
    private void upsertBobDailyEventInvitingAlice(String eventUid) {
        upsertBobEventInvitingAlice(eventUid, """
            DTSTART;TZID=Asia/Ho_Chi_Minh:%s
            DTEND;TZID=Asia/Ho_Chi_Minh:%s
            RRULE:FREQ=DAILY""".formatted(hoChiMinhDateTime(-30, 10), hoChiMinhDateTime(-30, 11)));
    }

    // Moves the occurrence of yesterday (relative to today) from 10:00 to 14:00 of the given day, Ho Chi Minh time
    private String occurrenceCounter(String eventUid, int dayOffset) {
        return """
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:%s
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:%s
            DTSTART;TZID=Asia/Ho_Chi_Minh:%s
            DTEND;TZID=Asia/Ho_Chi_Minh:%s
            SEQUENCE:1
            SUMMARY:Occurrence counter
            ORGANIZER;CN=Bob:mailto:%s
            ATTENDEE;CN=Alice;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            """.formatted(eventUid, utcDateTime(Duration.ZERO), hoChiMinhDateTime(-1, 10),
            hoChiMinhDateTime(dayOffset, 14), hoChiMinhDateTime(dayOffset, 15),
            bob.email(), alice.email());
    }

    private static String utcDateTime(Duration offsetFromNow) {
        return UTC_DATE_TIME.format(Instant.now().plus(offsetFromNow));
    }

    private static String utcDate(int dayOffset) {
        return LocalDate.now(ZoneOffset.UTC).plusDays(dayOffset).format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    private static String hoChiMinhDateTime(int dayOffset, int hour) {
        return LocalDate.now(HO_CHI_MINH).plusDays(dayOffset).atTime(hour, 0).format(LOCAL_DATE_TIME);
    }

    private String counterIcs(String vevents) {
        return """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:COUNTER
            %sEND:VCALENDAR
            """.formatted(vevents);
    }

    private String counterBody(String eventUid, String counterIcs) {
        return ITIPJsonBodyRequest.builder()
            .ical(counterIcs)
            .sender(alice.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("COUNTER")
            .buildJson();
    }

    private void assertCounterRejectedWith400(String eventUid, String counterIcs) {
        assertThatThrownBy(() -> calDavClient.sendITIPRequest(alice, URI.create("/calendars/" + bob.id()), counterBody(eventUid, counterIcs)).block())
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Unexpected status code: 400");

        assertNoCounterInBobInbox(eventUid);
    }

    private void assertCounterDelivered(String eventUid, String counterIcs) {
        calDavClient.sendITIPRequest(alice, URI.create("/calendars/" + bob.id()), counterBody(eventUid, counterIcs)).block();

        awaitAtMost.untilAsserted(() -> assertThat(reportBobInbox())
            .as("Bob should receive Alice's COUNTER proposal in inbox")
            .anySatisfy(item -> assertThat(item.toString())
                .contains(eventUid, "\"COUNTER\"", "mailto:" + alice.email(), "mailto:" + bob.email())));
    }

    private void assertNoCounterInBobInbox(String eventUid) {
        assertThat(reportBobInbox())
            .noneSatisfy(item -> assertThat(item.toString())
                .contains(eventUid)
                .contains("\"COUNTER\""));
    }

    private List<JsonNode> reportBobInbox() {
        return calDavClient.reportCalendarEvents(
                bob,
                "/calendars/" + bob.id() + "/inbox/",
                Instant.now().minus(Duration.ofDays(60)),
                Instant.now().plus(Duration.ofDays(60)))
            .collectList()
            .block();
    }

    @Test
    protected void unauthenticatedITIPShouldReturn401AndNotCreateEvent() {
        OpenPaasUser owner = alice;
        OpenPaasUser attendee = bob;
        String uid = "unauth-itip-" + UUID.randomUUID();
        String payload = ITIPJsonBodyRequest.builder()
            .uid(uid)
            .sender(attendee.email())
            .recipient(owner.email())
            .method("REQUEST")
            .ical((("""
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//Linagora//Security IT//EN
                CALSCALE:GREGORIAN
                METHOD:REQUEST
                BEGIN:VEVENT
                UID:%s
                DTSTAMP:20300401T080000Z
                DTSTART:20300402T090000Z
                DTEND:20300402T100000Z
                SUMMARY:Unauthorized ITIP
                ORGANIZER:mailto:%s
                ATTENDEE:mailto:%s
                END:VEVENT
                END:VCALENDAR
                """).formatted(uid, attendee.email(), owner.email()))
                .replace("\n", "\r\n"))
            .buildJson();

        String ownerDefaultCalendarPath = "/calendars/" + owner.id() + "/" + owner.id();

        given()
            .contentType("application/json")
            .accept("application/json")
            .body(payload.getBytes(StandardCharsets.UTF_8))
        .when()
            .post("/itip")
        .then()
            .statusCode(401);
        Instant windowStart = Instant.parse("2030-01-01T00:00:00Z");
        Instant windowEnd = Instant.parse("2031-01-01T00:00:00Z");

        List<JsonNode> eventsAfter = calDavClient.reportCalendarEvents(owner, ownerDefaultCalendarPath, windowStart, windowEnd)
            .collectList()
            .block();

        assertThat(eventsAfter.toString())
            .as("Unauthorized ITIP request should not create the event with uid %s", uid)
            .doesNotContain(uid);
    }

    @Test
    void itipCancelShouldRemoveOnlyExceptionFromRecurringEvent() throws JsonProcessingException {
        // GIVEN Bob has an event with organizer Cedric
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:{eventUid}
            RRULE:FREQ=DAILY;COUNT=3
            DTSTAMP:20251002T100000Z
            DTSTART:20251003T090000Z
            DTEND:20251003T100000Z
            SUMMARY:Sprint planning
            ORGANIZER;CN=Cedric:mailto:{cedricEmail}
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:{bobEmail}
            END:VEVENT
            BEGIN:VEVENT
            UID:{eventUid}
            RECURRENCE-ID:20251004T090000Z
            DTSTAMP:20251002T100000Z
            DTSTART:20251004T100000Z
            DTEND:20251004T110000Z
            SUMMARY:Exception
            ORGANIZER;CN=Cedric:mailto:{cedricEmail}
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:{bobEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{cedricEmail}", cedric.email())
            .replace("{bobEmail}", bob.email());

        calDavClient.upsertCalendarEvent(bob, CalendarURL.from(bob.id()), eventUid, initialIcs);

        // Ensure event is present initially
        Response response = calDavClient.findEventsByTime(bob,
            CalendarURL.from(bob.id()),
            "20250110T000000",
            "20251210T000000");
        List<JsonCalendarEventData> result = JsonCalendarEventData.from(response.asString());

        assertThat(result).hasSize(3);
        assertThat(result.get(0).uid()).isEqualTo(eventUid);
        assertThat(result.get(0).summary().get()).isEqualTo("Sprint planning");
        assertThat(result.get(0).recurrenceId().get()).isEqualTo("2025-10-03T09:00:00Z");

        assertThat(result.get(1).uid()).isEqualTo(eventUid);
        assertThat(result.get(1).summary().get()).isEqualTo("Exception");
        assertThat(result.get(1).recurrenceId().get()).isEqualTo("2025-10-04T09:00:00Z");

        assertThat(result.get(2).uid()).isEqualTo(eventUid);
        assertThat(result.get(2).summary().get()).isEqualTo("Sprint planning");
        assertThat(result.get(2).recurrenceId().get()).isEqualTo("2025-10-05T09:00:00Z");

        // WHEN Cedric sends an ITIP CANCEL for the exception only
        String cancelIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:CANCEL
            BEGIN:VEVENT
            UID:%s
            RECURRENCE-ID:20251004T090000Z
            DTSTAMP:20251003T120000Z
            DTSTART:20251004T100000Z
            DTEND:20251004T110000Z
            SUMMARY:Exception
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            STATUS:CANCELLED
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String cancelBody = ITIPJsonBodyRequest.builder()
            .ical(cancelIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("CANCEL")
            .buildJson();
        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), cancelBody).block();

        // THEN Bob’s default calendar should reflect cancellation of the specific instance and keep the others
        awaitAtMost.untilAsserted(() -> {
            Response response2 = calDavClient.findEventsByTime(bob,
                CalendarURL.from(bob.id()),
                "20250110T000000",
                "20251210T000000");
            List<JsonCalendarEventData> result2 = JsonCalendarEventData.from(response2.asString());

            assertThat(result2).hasSize(2);
            assertThat(result2.get(0).uid()).isEqualTo(eventUid);
            assertThat(result2.get(0).summary().get()).isEqualTo("Sprint planning");
            assertThat(result2.get(0).recurrenceId().get()).isEqualTo("2025-10-03T09:00:00Z");

            assertThat(result2.get(1).uid()).isEqualTo(eventUid);
            assertThat(result2.get(1).summary().get()).isEqualTo("Sprint planning");
            assertThat(result2.get(1).recurrenceId().get()).isEqualTo("2025-10-05T09:00:00Z");
        });
    }

    @Test
    void itipCancelShouldRemoveInstancesFromRecurringEvent() throws JsonProcessingException {
        // GIVEN Bob has an event with organizer Cedric
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:{eventUid}
            RRULE:FREQ=DAILY;COUNT=4
            DTSTAMP;TZID=Asia/Ho_Chi_Minh:20251002T100000
            DTSTART;TZID=Asia/Ho_Chi_Minh:20251003T090000
            DTEND;TZID=Asia/Ho_Chi_Minh:20251003T100000
            SUMMARY:Sprint planning
            ORGANIZER;CN=Cedric:mailto:{cedricEmail}
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:{bobEmail}
            END:VEVENT
            BEGIN:VEVENT
            UID:{eventUid}
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:20251004T090000
            DTSTAMP;TZID=Asia/Ho_Chi_Minh:20251002T100000
            DTSTART;TZID=Asia/Ho_Chi_Minh:20251004T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:20251004T110000
            SUMMARY:Exception
            ORGANIZER;CN=Cedric:mailto:{cedricEmail}
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:{bobEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{cedricEmail}", cedric.email())
            .replace("{bobEmail}", bob.email());

        calDavClient.upsertCalendarEvent(bob, CalendarURL.from(bob.id()), eventUid, initialIcs);

        // Ensure event is present initially
        Response response = calDavClient.findEventsByTime(bob,
            CalendarURL.from(bob.id()),
            "20250110T000000",
            "20251210T000000");
        List<JsonCalendarEventData> result = JsonCalendarEventData.from(response.asString());

        assertThat(result).hasSize(4);
        assertThat(result.get(0).uid()).isEqualTo(eventUid);
        assertThat(result.get(0).summary().get()).isEqualTo("Sprint planning");
        assertThat(result.get(0).recurrenceId().get()).isEqualTo("2025-10-03T02:00:00Z");

        assertThat(result.get(1).uid()).isEqualTo(eventUid);
        assertThat(result.get(1).summary().get()).isEqualTo("Exception");
        assertThat(result.get(1).recurrenceId().get()).isEqualTo("2025-10-04T02:00:00Z");

        assertThat(result.get(2).uid()).isEqualTo(eventUid);
        assertThat(result.get(2).summary().get()).isEqualTo("Sprint planning");
        assertThat(result.get(2).recurrenceId().get()).isEqualTo("2025-10-05T02:00:00Z");

        assertThat(result.get(3).uid()).isEqualTo(eventUid);
        assertThat(result.get(3).summary().get()).isEqualTo("Sprint planning");
        assertThat(result.get(3).recurrenceId().get()).isEqualTo("2025-10-06T02:00:00Z");

        // WHEN Cedric sends an ITIP CANCEL for two instances (one in base event and one is exception)
        String cancelIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:CANCEL
            BEGIN:VEVENT
            UID:{eventUid}
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:20251003T090000
            DTSTAMP;TZID=Asia/Ho_Chi_Minh:20251003T120000
            DTSTART;TZID=Asia/Ho_Chi_Minh:20251003T090000
            DTEND;TZID=Asia/Ho_Chi_Minh:20251003T100000
            SUMMARY:Sprint planning
            ORGANIZER;CN=Cedric:mailto:{cedricEmail}
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:{bobEmail}
            STATUS:CANCELLED
            END:VEVENT
            BEGIN:VEVENT
            UID:{eventUid}
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:20251004T090000
            DTSTAMP;TZID=Asia/Ho_Chi_Minh:20251003T120000
            DTSTART;TZID=Asia/Ho_Chi_Minh:20251004T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:20251004T110000
            SUMMARY:Exception
            ORGANIZER;CN=Cedric:mailto:{cedricEmail}
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:{bobEmail}
            STATUS:CANCELLED
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{cedricEmail}", cedric.email())
            .replace("{bobEmail}", bob.email());

        String cancelBody = ITIPJsonBodyRequest.builder()
            .ical(cancelIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("CANCEL")
            .buildJson();
        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), cancelBody).block();

        // THEN Bob’s default calendar should reflect cancellation of the specific instances and keep the others
        awaitAtMost.untilAsserted(() -> {
            Response response2 = calDavClient.findEventsByTime(bob,
                CalendarURL.from(bob.id()),
                "20250110T000000",
                "20251210T000000");
            List<JsonCalendarEventData> result2 = JsonCalendarEventData.from(response2.asString());

            assertThat(result2).hasSize(2);
            assertThat(result2.get(0).uid()).isEqualTo(eventUid);
            assertThat(result2.get(0).summary().get()).isEqualTo("Sprint planning");
            assertThat(result2.get(0).recurrenceId().get()).isEqualTo("2025-10-05T02:00:00Z");

            assertThat(result2.get(1).uid()).isEqualTo(eventUid);
            assertThat(result2.get(1).summary().get()).isEqualTo("Sprint planning");
            assertThat(result2.get(1).recurrenceId().get()).isEqualTo("2025-10-06T02:00:00Z");
        });
    }

    @Test
    void shouldReceiveSingleItipRequestWhenInvitedToSpecificOccurrence() {
        // GIVEN Bob (organizer) creates a recurring event and invites Cedric to the second occurrence
        String eventUid = "event-" + UUID.randomUUID();
        createRecurringEvent(bob, eventUid);
        // WHEN the iTIP messages to Cedric’s inbox
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);

        // THEN Cedric’s inbox should contain exactly one iTIP REQUEST for occurrence #2
        String cedricInboxCollection = "/calendars/" + cedric.id() + "/inbox";
        List<String> hrefsFromPropfind = awaitCalendarEntries(cedric, cedricInboxCollection, 1);
        String calendarInboxEventIcs = calDavClient.getCalendarEvent(cedric, URI.create(hrefsFromPropfind.getFirst()));

        String expectedInboxIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.2.2//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            SEQUENCE:0
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email())
            .trim();

        assertThatCalendar(calendarInboxEventIcs)
            .isEqualTo(expectedInboxIcs);
    }

    @Test
    void shouldStoreSingleOccurrenceInDefaultCalendarWhenInvitedToSpecificOccurrence() {
        // GIVEN Bob invites Cedric only for the second occurrence
        String eventUid = "event-" + UUID.randomUUID();
        createRecurringEvent(bob, eventUid);
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);

        // WHEN Cedric checks his default calendar
        String cedricDefaultCalendar = "/calendars/" + cedric.id() + "/" + cedric.id();
        List<String> hrefsFromPropfind = awaitCalendarEntries(cedric, cedricDefaultCalendar, 1);

        String actualEventIcs = calDavClient.getCalendarEvent(cedric, URI.create(hrefsFromPropfind.getFirst()));

        // THEN Cedric’s calendar should contain only the invited occurrence, without recurrence rules
        String expectedCalendarIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.2.2//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            SEQUENCE:0
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email())
            .trim();

        // Assert equality (logical content, ignoring order or minor formatting)
        assertThatCalendar(actualEventIcs)
            .as("Cedric's calendar should contain only the invited occurrence (#2), no recurrence rule")
            .isEqualTo(expectedCalendarIcs);
    }

    @Test
    void shouldNotDuplicateEventInOrganizerCalendarAfterSingleOccurrenceReplyOfRecurrenceEvent() {
        // GIVEN Bob invites Cedric to the second occurrence
        String eventUid = "event-" + UUID.randomUUID();
        createRecurringEvent(bob, eventUid);
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);

        // WHEN Cedric accepts the invitation (sends REPLY)
        String cedricDefaultCalendar = "/calendars/" + cedric.id() + "/" + cedric.id();
        List<String> hrefs = awaitCalendarEntries(cedric, cedricDefaultCalendar, 1);
        String eventHref = hrefs.getFirst();
        String calendarEvent = calDavClient.getCalendarEvent(cedric, URI.create(eventHref));

        calDavClient.upsertCalendarEvent(cedric, URI.create(eventHref),
            calendarEvent.replace("PARTSTAT=NEEDS-ACTION", "PARTSTAT=ACCEPTED"));

        // THEN Bob receives one REPLY and his calendar reflects Cedric’s acceptance without duplication
        String bobInbox = "/calendars/" + bob.id() + "/inbox";
        List<String> hrefsFromPropfind = awaitCalendarEntries(bob, bobInbox, 1);
        String actualInboxIcs = calDavClient.getCalendarEvent(bob, URI.create(hrefsFromPropfind.getFirst()));

        String expectedReplyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.2.2//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:{UID}
            SEQUENCE:0
            DTSTAMP:20260320T081000Z
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            SUMMARY:Daily meeting
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=Cedric:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email())
            .trim();

        assertThatCalendar(actualInboxIcs)
            .as("Bob's inbox should contain a single REPLY iTIP for the invited occurrence")
            .isEqualTo(expectedReplyIcs);

        // Bob's default calendar should not duplicate events
        String bobDefaultCalendar = "/calendars/" + bob.id() + "/" + bob.id();
        List<String> bobCalendarHrefs = awaitCalendarEntries(bob, bobDefaultCalendar, 1);
        assertThat(bobCalendarHrefs)
            .as("Bob's calendar should not have duplicate or extra copies of the event")
            .hasSize(1);

        // Verify Bob’s event instance updated correctly (Cedric ACCEPTED)
        String bobCalendarHref = bobCalendarHrefs.getFirst();
        String bobCalendarEventIcs = calDavClient.getCalendarEvent(bob, URI.create(bobCalendarHref));

        Calendar actualBobCalendar = CalendarUtil.parseIcsAndSanitize(bobCalendarEventIcs);
        assertThat(actualBobCalendar.toString())
            .contains("ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED");
    }

    @Test
    protected void shouldNotDuplicateAttendeeWhenReplyUsesUppercaseMailtoScheme() {
        String eventUid = "event-" + UUID.randomUUID();
        String organizerEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";

        String organizerIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            SUMMARY:Daily meeting
            ORGANIZER;CN=Bob:MAILTO:%s
            ATTENDEE;CN=Cedric;PARTSTAT=NEEDS-ACTION:MAILTO:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), cedric.email());

        calDavClient.upsertCalendarEvent(bob, URI.create(organizerEventUri), organizerIcs);

        String replyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.2.2//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20260320T081000Z
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            SUMMARY:Daily meeting
            ORGANIZER;CN=Bob:MAILTO:%s
            ATTENDEE;CN=Cedric;PARTSTAT=ACCEPTED:MAILTO:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), cedric.email());

        String replyBody = ITIPJsonBodyRequest.builder()
            .ical(replyIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()), replyBody).block();

        List<String> bobCalendarHrefs = awaitCalendarEntries(bob, "/calendars/" + bob.id() + "/" + bob.id(), 1);
        String bobCalendarEventIcs = calDavClient.getCalendarEvent(bob, URI.create(bobCalendarHrefs.getFirst()));
        Calendar bobCalendar = CalendarUtil.parseIcsAndSanitize(bobCalendarEventIcs);

        List<Attendee> attendees = bobCalendar.getComponents().getFirst().getProperties(Property.ATTENDEE).stream()
            .map(Attendee.class::cast)
            .filter(attendee -> attendee.getValue().equalsIgnoreCase("MAILTO:" + cedric.email()))
            .toList();

        assertThat(attendees)
            .as("Bob's event should keep a single attendee for Cedric")
            .singleElement()
            .satisfies(attendee -> {
                assertThat(attendee.getParameter(Parameter.PARTSTAT)).isEqualTo(Optional.of(PartStat.ACCEPTED));
                assertThat(attendee.getValue()).isEqualToIgnoringCase("MAILTO:" + cedric.email());
            });
    }

    @Test
    void shouldBundleMultipleInvitedOccurrencesIntoSingleRecurringEventInAttendeeCalendar() {
        // GIVEN Bob creates a recurring daily event
        String eventUid = "event-" + UUID.randomUUID();
        String bobEventUri = createRecurringEvent(bob, eventUid);

        // WHEN Bob invites Cedric to occurrence #2
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);

        String cedricInbox = "/calendars/" + cedric.id() + "/inbox";
        List<String> initialInboxHrefs = awaitCalendarEntries(cedric, cedricInbox, 1);

        // AND Bob later invites Cedric to occurrence #3 (add Cedric only to occurrence #3, do not modify summary/location/description)
        String inviteForThirdOccurrence = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260324T090000
            DTEND;TZID=Europe/Paris:20260324T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260324T090000
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email());

        calDavClient.upsertCalendarEvent(bob, URI.create(bobEventUri), inviteForThirdOccurrence);

        // Cedric receives another REQUEST (for occurrence #3)
        List<String> hrefs = awaitCalendarEntries(cedric, cedricInbox, 2);

        String finalIcs = calDavClient.getCalendarEvent(cedric, newInboxItemUri(initialInboxHrefs, hrefs));

        // Assert: finalIcs contains the UID, both invited RECURRENCE-ID (#2, #3), and no duplicate events or VCALENDAR
        assertThat(finalIcs)
            .as("Cedric’s calendar should merge both invited occurrences (#2 and #3) into a single recurring event")
            .contains("UID:" + eventUid)
            .contains("METHOD:REQUEST")
            .contains("RECURRENCE-ID;TZID=Europe/Paris:20260323T090000")
            .contains("RECURRENCE-ID;TZID=Europe/Paris:20260324T090000");

        // Additional asserts: verify Cedric's default calendar content
        List<String> defaultCalendarHrefs = awaitCalendarEntries(cedric, "/calendars/" + cedric.id() + "/" + cedric.id(), 1);
        String cedricDefaultCalendarIcs = calDavClient.getCalendarEvent(cedric, URI.create(defaultCalendarHrefs.getFirst()));
        assertThat(cedricDefaultCalendarIcs)
            .as("Cedric's default calendar should have a merged event with both invited occurrences, no RRULE, and no duplication")
            .contains("UID:" + eventUid)
            .contains("RECURRENCE-ID;TZID=Europe/Paris:20260323T090000")
            .contains("RECURRENCE-ID;TZID=Europe/Paris:20260324T090000")
            .doesNotContain("RRULE");
    }

    @Test
    protected void shouldNotSendUpdateToUninvitedAttendeesWhenOrganizerModifiesOtherInstances() throws Exception {
        // GIVEN Bob invites Cedric only for occurrence #2
        String eventUid = "event-" + UUID.randomUUID();
        createRecurringEvent(bob, eventUid);
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);

        // Ensure Cedric received the invite for occurrence #2
        String cedricInbox = "/calendars/" + cedric.id() + "/inbox";
        awaitCalendarEntries(cedric, cedricInbox, 1);

        // WHEN Bob modifies occurrence #3 (unrelated to Cedric)
        String updateThirdOccurrence = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Daily meeting (updated third occurrence)
            LOCATION:Paris office
            DESCRIPTION:Updated recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            END:VEVENT
            
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260324T090000
            DTEND;TZID=Europe/Paris:20260324T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260324T090000
            SUMMARY:Updated instance (Day 3)
            LOCATION:Paris HQ
            DESCRIPTION:Bob modified only day 3
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            END:VEVENT
            
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email());

        String bobEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(bob, URI.create(bobEventUri), updateThirdOccurrence);

        // WHEN: Cedric checks inbox again after Bob’s modification
        // THEN Cedric should not receive any new iTIP messages
        awaitEvery500Millis().during(1, TimeUnit.SECONDS).untilAsserted(() -> {
            String cedricInboxResponseBody = given()
                .header("Authorization", cedric.impersonatedBasicAuth())
            .when()
                .request("PROPFIND", cedricInbox)
            .then()
                .statusCode(207)
                .extract().asString();
            List<String> hrefs = XMLUtil.extractCalendarHrefsFromPropfind(cedricInboxResponseBody);
            assertThat(hrefs)
                .as("No new ITIP should be received by uninvited attendee when organizer edits unrelated instance")
                .hasSize(1);
        });
    }

    @Test
    void shouldSendItipRequestWhenOrganizerUpdatesInvitedOccurrence() {
        // GIVEN Bob invites Cedric for occurrence #2
        String eventUid = "event-" + UUID.randomUUID();
        createRecurringEvent(bob, eventUid);
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);

        // Cedric should initially receive one ITIP REQUEST for occurrence #2
        String cedricInbox = "/calendars/" + cedric.id() + "/inbox";
        List<String> initialInboxHrefs = awaitCalendarEntries(cedric, cedricInbox, 1);

        // WHEN Bob updates the time and summary for that occurrence
        String bobEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        String updatedOccurrenceIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260323T100000
            DTEND;TZID=Europe/Paris:20260323T110000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Updated meeting with Cedric
            LOCATION:Paris office
            DESCRIPTION:Updated time and summary
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email());

        calDavClient.upsertCalendarEvent(bob, URI.create(bobEventUri), updatedOccurrenceIcs);

        // THEN Cedric receives an updated iTIP REQUEST for the modified occurrence
        List<String> inboxAfterUpdate = awaitCalendarEntries(cedric, cedricInbox, 2);
        assertThat(inboxAfterUpdate)
            .as("Cedric should receive an ITIP update for the modified occurrence")
            .hasSize(2);

        URI latestInboxUri = newInboxItemUri(initialInboxHrefs, inboxAfterUpdate);
        String actualInboxIcs = calDavClient.getCalendarEvent(cedric, latestInboxUri);
        String expectedInboxIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.2.2//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260323T100000
            DTEND;TZID=Europe/Paris:20260323T110000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Updated meeting with Cedric
            LOCATION:Paris office
            DESCRIPTION:Updated time and summary
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email())
            .trim();

        assertThatCalendar(actualInboxIcs)
            .as("Cedric should receive a proper REQUEST for the modified invited occurrence")
            .isEqualTo(expectedInboxIcs);

        // AND Cedric's calendar should reflect the updated time & summary
        String cedricDefaultCalendar = "/calendars/" + cedric.id() + "/" + cedric.id();
        List<String> defaultCalendarHrefs = awaitCalendarEntries(cedric, cedricDefaultCalendar, 1);
        assertThat(defaultCalendarHrefs)
            .as("Cedric’s calendar should have exactly one updated event instance")
            .hasSize(1);

        String cedricCalendarIcs = calDavClient.getCalendarEvent(cedric, URI.create(defaultCalendarHrefs.getFirst()));

        assertThat(cedricCalendarIcs)
            .contains("SUMMARY:Updated meeting with Cedric")
            .contains("DTSTART;TZID=Europe/Paris:20260323T100000")
            .contains("DTEND;TZID=Europe/Paris:20260323T110000");
    }

    @Test
    void shouldSendItipRequestWhenOrganizerUpdatesOnlyLocationOfInvitedOccurrence() {
        // GIVEN Bob invites Cedric for occurrence #2
        String eventUid = "event-" + UUID.randomUUID();
        createRecurringEvent(bob, eventUid);
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);

        // Ensure Cedric received the initial REQUEST for occurrence #2
        String cedricInbox = "/calendars/" + cedric.id() + "/inbox";
        List<String> initialInboxHrefs = awaitCalendarEntries(cedric, cedricInbox, 1);

        // WHEN Bob updates only the location for that occurrence
        String updateLocationIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting
            LOCATION:New Paris Office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email());

        String bobEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(bob, URI.create(bobEventUri), updateLocationIcs);

        // THEN Cedric receives an iTIP REQUEST reflecting the new location
        List<String> hrefsFromPropfind = awaitCalendarEntries(cedric, cedricInbox, 2);
        URI latestInboxUri = newInboxItemUri(initialInboxHrefs, hrefsFromPropfind);
        String updatedIcs = calDavClient.getCalendarEvent(cedric, latestInboxUri);

        assertThat(updatedIcs)
            .as("Cedric should receive REQUEST iTIP for the updated location")
            .contains("METHOD:REQUEST")
            .contains("LOCATION:New Paris Office")
            .contains("RECURRENCE-ID;TZID=Europe/Paris:20260323T090000")
            .doesNotContain("METHOD:CANCEL");
    }

    @Test
    void shouldSendCancelItipToAllAttendeesWhenOrganizerDeletesRecurringEvent() {
        // GIVEN Bob invites Cedric to an occurrence in a recurring event
        String eventUid = "event-" + UUID.randomUUID();
        createRecurringEvent(bob, eventUid);
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);

        // Cedric should receive the initial REQUEST for the recurrence
        String cedricInbox = "/calendars/" + cedric.id() + "/inbox";
        List<String> initialInboxHrefs = awaitCalendarEntries(cedric, cedricInbox, 1);

        // WHEN Bob deletes the entire recurring event
        String bobEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        calDavClient.deleteCalendarEvent(bob, URI.create(bobEventUri));

        // THEN Cedric receives an iTIP CANCEL (without RECURRENCE-ID)
        List<String> inboxHrefs = awaitCalendarEntries(cedric, cedricInbox, 2); // initial REQUEST + CANCEL
        URI latestInboxUri = newInboxItemUri(initialInboxHrefs, inboxHrefs);
        String cancelIcs = calDavClient.getCalendarEvent(cedric, latestInboxUri);

        assertThat(cancelIcs)
            .as("Cedric should receive a CANCEL iTIP for the entire recurrence (no RECURRENCE-ID)")
            .contains("METHOD:CANCEL")
            .contains("UID:" + eventUid)
            .doesNotContain("RECURRENCE-ID");

        // AND Cedric’s calendar marks related events as STATUS:CANCELLED
        List<String> cancelledHrefs = awaitCalendarEntries(cedric, "/calendars/" + cedric.id() + "/" + cedric.id(), 1);
        String ics = calDavClient.getCalendarEvent(cedric, URI.create(cancelledHrefs.getFirst()));
        assertThat(ics)
            .as("Recurrence instances should be marked as STATUS:CANCELLED after organizer cancellation")
            .contains("STATUS:CANCELLED");
    }

    @Test
    void shouldSendCancelItipToInvitedAttendeeWhenOrganizerDeletesSingleOccurrence() {
        // GIVEN Bob invites Cedric to occurrence #2
        String eventUid = "event-" + UUID.randomUUID();
        createRecurringEvent(bob, eventUid);
        inviteAttendeeForSecondOccurrence(bob, cedric, eventUid);
        List<String> initialInboxHrefs = awaitCalendarEntries(cedric, "/calendars/" + cedric.id() + "/inbox", 1);

        // WHEN Bob deletes that occurrence from his calendar
        String bobEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        String updateWithoutCedricOccurrence = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            EXDATE;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event (Cedric removed)
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email());

        calDavClient.upsertCalendarEvent(bob, URI.create(bobEventUri), updateWithoutCedricOccurrence);

        // THEN Cedric receives a CANCEL iTIP specifically for the deleted occurrence
        List<String> hrefs = awaitCalendarEntries(cedric, "/calendars/" + cedric.id() + "/inbox", 2);
        assertThat(hrefs)
            .as("Cedric should receive an ITIP CANCEL for the deleted occurrence")
            .hasSize(2);

        URI cancelUri = newInboxItemUri(initialInboxHrefs, hrefs);
        String cancelIcs = calDavClient.getCalendarEvent(cedric, cancelUri);

        assertThat(cancelIcs)
            .as("Cedric should receive a CANCEL iTIP only for the deleted instance (#2)")
            .contains("METHOD:CANCEL")
            .contains("UID:" + eventUid);
    }

    @Test
    void shouldSendRequestItipToAttendeesWhenOrganizerDeletesOneOfMultipleInvitedOccurrencesInRecurrenceEvent() {
        // GIVEN Bob invites Cedric for occurrence #2 and #3
        String eventUid = "event-" + UUID.randomUUID();
        String bobEventUri = createRecurringEvent(bob, eventUid);
        String inviteCedricForTwoOccurrencesIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            SEQUENCE:1
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            SEQUENCE:1
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting with Cedric (Day 2)
            LOCATION:Paris office
            DESCRIPTION:Occurrence #2
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            SEQUENCE:1
            DTSTART;TZID=Europe/Paris:20260324T090000
            DTEND;TZID=Europe/Paris:20260324T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260324T090000
            SUMMARY:Daily meeting with Cedric (Day 3)
            LOCATION:Paris office
            DESCRIPTION:Occurrence #3
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email());

        calDavClient.upsertCalendarEvent(bob, URI.create(bobEventUri), inviteCedricForTwoOccurrencesIcs);

        String cedricInbox = "/calendars/" + cedric.id() + "/inbox";
        List<String> initialInboxHrefs = awaitCalendarEntries(cedric, cedricInbox, 1);

        // WHEN Bob deletes only occurrence #2
        String updateIcsWithExdate = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            SEQUENCE:2
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            EXDATE;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Removed occurrence #2
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            SEQUENCE:1
            DTSTART;TZID=Europe/Paris:20260324T090000
            DTEND;TZID=Europe/Paris:20260324T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260324T090000
            SUMMARY:Daily meeting with Cedric (Day 3)
            LOCATION:Paris office
            DESCRIPTION:Occurrence #3
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{CEDRIC_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{CEDRIC_EMAIL}", cedric.email());

        calDavClient.upsertCalendarEvent(bob, URI.create(bobEventUri), updateIcsWithExdate);

        // THEN Cedric receives a REQUEST update reflecting only the remaining occurrence (#3)
        List<String> hrefs = awaitCalendarEntries(cedric, cedricInbox, 2); // 1 initial REQUEST + 1 update after deletion
        String cancelIcs = calDavClient.getCalendarEvent(cedric, newInboxItemUri(initialInboxHrefs, hrefs));

        assertThat(cancelIcs)
            .as("Cedric should receive a REQUEST iTIP update (remaining occurrence only, no CANCEL)")
            .contains("METHOD:REQUEST")
            .contains("RECURRENCE-ID;TZID=Europe/Paris:20260324T090000")
            .doesNotContain("RECURRENCE-ID;TZID=Europe/Paris:20260323T090000")
            .doesNotContain("RRULE");
    }

    @Test
    void itipCancelShouldRemoveEventWithAlarmFromDefaultCalendar() {
        // GIVEN Cedric an event with Bob (event has an alarm)
        String eventUid = "event-" + UUID.randomUUID();
        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080000Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting To Be Cancelled
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            BEGIN:VALARM
            TRIGGER:-PT10M
            ACTION:EMAIL
            ATTENDEE:mailto:%s
            SUMMARY:test alarm
            DESCRIPTION:This is an automatic alarm
            END:VALARM
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email(), bob.email());

        String bobCalendarEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(bob, URI.create(bobCalendarEventUri), initialIcs);

        Function<String, List<JsonNode>> bobEventsForUri = (uri) ->
            calDavClient.reportCalendarEvents(bob, uri,
                    Instant.parse("2025-09-01T00:00:00Z"),
                    Instant.parse("2025-11-01T00:00:00Z"))
                .collectList()
                .block();

        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();

        // Ensure event is present initially
        List<JsonNode> beforeCancel = bobEventsForUri.apply(bobDefaultCalendarUri);
        assertThat(beforeCancel).anySatisfy(item -> {
            String json = item.toString();
            assertThat(json).contains(eventUid, "Meeting To Be Cancelled");
        });

        // WHEN Cedric sends an ITIP CANCEL
        String cancelIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            METHOD:CANCEL
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251003T080100Z
            DTSTART:20251005T090000Z
            DTEND:20251005T100000Z
            SUMMARY:Meeting To Be Cancelled
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            STATUS:CANCELLED
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String cancelBody = ITIPJsonBodyRequest.builder()
            .ical(cancelIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("CANCEL")
            .buildJson();
        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), cancelBody).block();

        // THEN Bob’s default calendar should reflect cancellation
        awaitAtMost.untilAsserted(() -> assertThat(bobEventsForUri.apply(bobDefaultCalendarUri))
            .filteredOn(item -> item.toString().contains(eventUid))
            .allSatisfy(item -> {
                String json = item.toString();
                assertThat(json).contains("CANCELLED");
            }));
    }

    private String createRecurringEvent(OpenPaasUser organizer, String eventUid) {
        String masterIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{ORG_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{ORG_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{ORG_EMAIL}", organizer.email());

        String eventUri = "/calendars/" + organizer.id() + "/" + organizer.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(organizer, URI.create(eventUri), masterIcs);
        return eventUri;
    }

    private void inviteAttendeeForSecondOccurrence(OpenPaasUser organizer, OpenPaasUser attendee, String eventUid) {
        String eventUri = "/calendars/" + organizer.id() + "/" + organizer.id() + "/" + eventUid + ".ics";
        String inviteIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{ORG_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{ORG_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260323T090000
            DTEND;TZID=Europe/Paris:20260323T100000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Bob:mailto:{ORG_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{ORG_EMAIL}
            ATTENDEE;CN=Cedric;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{ATTENDEE_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{ORG_EMAIL}", organizer.email())
            .replace("{ATTENDEE_EMAIL}", attendee.email());

        calDavClient.upsertCalendarEvent(organizer, URI.create(eventUri), inviteIcs);
    }

    private URI newInboxItemUri(List<String> initialHrefs, List<String> currentHrefs) {
        // PROPFIND response order does not indicate when an inbox item was created.
        List<String> newHrefs = currentHrefs.stream()
            .filter(href -> !initialHrefs.contains(href))
            .toList();
        assertThat(newHrefs)
            .as("Expected exactly one new iTIP inbox message")
            .hasSize(1);
        return URI.create(newHrefs.getFirst());
    }

    private List<String> awaitCalendarEntries(OpenPaasUser attendee, String collectionPath, int expectedCount) {
        return TestUtil.awaitCalendarEntries(extension().davRequestSpecification(), attendee, collectionPath, expectedCount);
    }

    @Test
    void itipRequestWithDuplicatedStatusShouldBeAccepted() throws JsonProcessingException {
        // GIVEN a Yahoo-like ITIP REQUEST containing duplicated STATUS lines
        String eventUid = "event-" + UUID.randomUUID();
        String ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Yahoo Inc.//Yahoo Calendar//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251024T032242Z
            DTSTART;TZID=Etc/GMT:20251025T110000
            DTEND;TZID=Etc/GMT:20251025T120000
            SUMMARY:Test from yahoo calendar
            DESCRIPTION:from yahoo
            CLASS:PUBLIC
            PRIORITY:0
            SEQUENCE:0
            STATUS:CONFIRMED
            STATUS:TENTATIVE
            ORGANIZER;CN=Shi Karen;SENT-BY="mailto:k@yahoo.com.vn":mailto:k@yahoo.com.vn
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION;ROLE=REQ-PARTICIPANT;RSVP=TRUE:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email());

        String body = ITIPJsonBodyRequest.builder()
            .ical(ics)
            .sender("k@yahoo.com.vn")
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), body).block();

        // THEN the event should appear in Bob’s inbox and default calendar
        String bobInboxUri = "/calendars/" + bob.id() + "/inbox";
        List<String> inboxHrefs = awaitCalendarEntries(bob, bobInboxUri, 1);
        assertThat(inboxHrefs)
            .as("Expected one ITIP REQUEST in Bob's inbox")
            .hasSize(1);

        String inboxIcs = calDavClient.getCalendarEvent(bob, URI.create(inboxHrefs.getFirst()));
        assertThat(inboxIcs)
            .as("Inbox ICS should contain valid Yahoo event despite duplicate STATUS")
            .contains("UID:" + eventUid)
            .contains("SUMMARY:Test from yahoo calendar");

        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();
        List<String> calendarHrefs = awaitCalendarEntries(bob, bobDefaultCalendarUri, 1);
        assertThat(calendarHrefs)
            .as("Expected the event to be stored in default calendar")
            .hasSize(1);

        String calendarIcs = calDavClient.getCalendarEvent(bob, URI.create(calendarHrefs.getFirst()));
        assertThat(calendarIcs)
            .as("Calendar ICS should contain UID and summary even with duplicated STATUS")
            .contains("UID:" + eventUid)
            .contains("SUMMARY:Test from yahoo calendar");

        // AND verify that REPORT API can still list the event normally
        Response reportResponse = calDavClient.findEventsByTime(bob,
            CalendarURL.from(bob.id()),
            "20250101T000000",
            "20251231T000000");
        List<JsonCalendarEventData> reportEvents = JsonCalendarEventData.from(reportResponse.asString());

        assertThat(reportEvents)
            .as("REPORT API should return the event even when ICS has duplicated STATUS")
            .anySatisfy(event -> {
                assertThat(event.uid()).isEqualTo(eventUid);
                assertThat(event.summary().orElse("")).contains("Test from yahoo calendar");
            });
    }

    @Test
    void itipCancelWithDuplicatedStatusShouldBeAccepted() {
        // GIVEN an existing Yahoo-like event previously sent by organizer
        String eventUid = "event-" + UUID.randomUUID();

        // Step 1: send initial REQUEST to create the event
        String requestIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Yahoo Inc.//Yahoo Calendar//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251024T032242Z
            DTSTART;TZID=Etc/GMT:20251025T110000
            DTEND;TZID=Etc/GMT:20251025T120000
            SUMMARY:Yahoo meeting to be cancelled
            DESCRIPTION:from yahoo
            CLASS:PUBLIC
            PRIORITY:0
            SEQUENCE:0
            STATUS:CONFIRMED
            STATUS:TENTATIVE
            ORGANIZER;CN=Shi Karen;SENT-BY="mailto:k@yahoo.com.vn":mailto:k@yahoo.com.vn
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION;ROLE=REQ-PARTICIPANT;RSVP=TRUE:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email());

        String requestBody = ITIPJsonBodyRequest.builder()
            .ical(requestIcs)
            .sender("k@yahoo.com.vn")
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), requestBody).block();
        String bobInboxUri = "/calendars/" + bob.id() + "/inbox";
        List<String> initialInboxHrefs = awaitCalendarEntries(bob, bobInboxUri, 1);

        // Verify the event exists initially
        List<String> initialHrefs = awaitCalendarEntries(bob, "/calendars/" + bob.id() + "/" + bob.id(), 1);
        String initialCalendarIcs = calDavClient.getCalendarEvent(bob, URI.create(initialHrefs.getFirst()));
        assertThat(initialCalendarIcs)
            .as("Initial event should be stored in Bob's calendar")
            .contains("SUMMARY:Yahoo meeting to be cancelled")
            .contains("UID:" + eventUid);

        // WHEN Yahoo sends CANCEL with duplicated STATUS
        String cancelIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Yahoo Inc.//Yahoo Calendar//EN
            CALSCALE:GREGORIAN
            METHOD:CANCEL
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251024T050000Z
            DTSTART;TZID=Etc/GMT:20251025T110000
            DTEND;TZID=Etc/GMT:20251025T120000
            SUMMARY:Yahoo meeting to be cancelled
            DESCRIPTION:cancelled from yahoo
            CLASS:PUBLIC
            PRIORITY:0
            SEQUENCE:1
            STATUS:CANCELLED
            STATUS:TENTATIVE
            ORGANIZER;CN=Shi Karen;SENT-BY="mailto:k@yahoo.com.vn":mailto:k@yahoo.com.vn
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION;ROLE=REQ-PARTICIPANT;RSVP=TRUE:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email());

        String cancelBody = ITIPJsonBodyRequest.builder()
            .ical(cancelIcs)
            .sender("k@yahoo.com.vn")
            .recipient(bob.email())
            .uid(eventUid)
            .method("CANCEL")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), cancelBody).block();

        // THEN Bob’s inbox should receive the CANCEL iTIP
        List<String> inboxHrefs = awaitCalendarEntries(bob, bobInboxUri, 2); // REQUEST + CANCEL
        String cancelInboxIcs = calDavClient.getCalendarEvent(bob, newInboxItemUri(initialInboxHrefs, inboxHrefs));

        assertThat(cancelInboxIcs)
            .as("Inbox should contain Yahoo CANCEL even with duplicated STATUS")
            .contains("METHOD:CANCEL")
            .contains("UID:" + eventUid)
            .contains("SUMMARY:Yahoo meeting to be cancelled");

        // AND the cancelled event should be removed from Bob's default calendar
        String bobDefaultCalendarURI =  "/calendars/" + bob.id() + "/" + bob.id();
        List<String> calendarUri = awaitCalendarEntries(bob, bobDefaultCalendarURI, 1);
        String calendarEvent = calDavClient.getCalendarEvent(bob, URI.create(calendarUri.getLast()));

        assertThat(calendarEvent)
            .contains("STATUS:CANCELLED");
    }

    @Test
    void itipUpdateWithDuplicatedStatusShouldBeAccepted() throws JsonProcessingException {
        // GIVEN: Yahoo-like organizer sends initial event
        String eventUid = "event-" + UUID.randomUUID();

        String initialIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Yahoo Inc.//Yahoo Calendar//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251024T032242Z
            DTSTART;TZID=Etc/GMT:20251025T110000
            DTEND;TZID=Etc/GMT:20251025T120000
            SUMMARY:Yahoo meeting update test
            DESCRIPTION:Initial description
            CLASS:PUBLIC
            PRIORITY:0
            SEQUENCE:0
            STATUS:CONFIRMED
            STATUS:TENTATIVE
            ORGANIZER;CN=Shi Karen;SENT-BY="mailto:k@yahoo.com.vn":mailto:k@yahoo.com.vn
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION;ROLE=REQ-PARTICIPANT;RSVP=TRUE:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email());

        String requestBody = ITIPJsonBodyRequest.builder()
            .ical(initialIcs)
            .sender("k@yahoo.com.vn")
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        String bobCalendarUri = "/calendars/" + bob.id();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), requestBody).block();
        String bobInboxUri = "/calendars/" + bob.id() + "/inbox";
        List<String> initialInboxHrefs = awaitCalendarEntries(bob, bobInboxUri, 1);

        // Verify event exists before update
        List<String> beforeUpdate = awaitCalendarEntries(bob, "/calendars/" + bob.id() + "/" + bob.id(), 1);
        String calendarBefore = calDavClient.getCalendarEvent(bob, URI.create(beforeUpdate.getFirst()));
        assertThat(calendarBefore)
            .contains("SUMMARY:Yahoo meeting update test")
            .contains("DESCRIPTION:Initial description");

        // WHEN: Yahoo sends updated iTIP (duplicate STATUS + new description)
        String updateIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Yahoo Inc.//Yahoo Calendar//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251024T050000Z
            DTSTART;TZID=Etc/GMT:20251025T110000
            DTEND;TZID=Etc/GMT:20251025T120000
            SUMMARY:Yahoo meeting update test
            DESCRIPTION:Updated description from yahoo
            CLASS:PUBLIC
            PRIORITY:0
            SEQUENCE:1
            STATUS:CONFIRMED
            STATUS:CONFIRMED
            ORGANIZER;CN=Shi Karen;SENT-BY="mailto:k@yahoo.com.vn":mailto:k@yahoo.com.vn
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION;ROLE=REQ-PARTICIPANT;RSVP=TRUE:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email());

        String updateBody = ITIPJsonBodyRequest.builder()
            .ical(updateIcs)
            .sender("k@yahoo.com.vn")
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), updateBody).block();

        // THEN: Inbox should have both original and updated REQUESTs
        List<String> inboxHrefs = awaitCalendarEntries(bob, bobInboxUri, 2);
        String updatedInboxIcs = calDavClient.getCalendarEvent(bob, newInboxItemUri(initialInboxHrefs, inboxHrefs));

        assertThat(updatedInboxIcs)
            .as("Yahoo duplicated STATUS should still allow update REQUEST")
            .contains("METHOD:REQUEST")
            .contains("UID:" + eventUid)
            .contains("Updated description from yahoo");

        // AND: Default calendar should contain updated description
        List<String> afterUpdate = awaitCalendarEntries(bob, "/calendars/" + bob.id() + "/" + bob.id(), 1);
        String updatedCalendarIcs = calDavClient.getCalendarEvent(bob, URI.create(afterUpdate.getFirst()));

        assertThat(updatedCalendarIcs)
            .as("Default calendar should have updated description after Yahoo duplicated STATUS update")
            .contains("DESCRIPTION:Updated description from yahoo")
            .contains("SUMMARY:Yahoo meeting update test");

        // AND verify via PROPFIND that updated event exists and matches expected content
        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();
        List<String> propfindHrefs = awaitCalendarEntries(bob, bobDefaultCalendarUri, 1);
        String propfindIcs = calDavClient.getCalendarEvent(bob, URI.create(propfindHrefs.getFirst()));

        assertThat(propfindIcs)
            .as("PROPFIND should return the updated Yahoo event after duplicated STATUS update")
            .contains("UID:" + eventUid)
            .contains("SUMMARY:Yahoo meeting update test")
            .contains("DESCRIPTION:Updated description from yahoo");
    }

    @Test
    void shouldUpdateOverrideAndMasterPartstatIndependentlyOnSeparateReplies() {
        // GIVEN Bob invites Alice to a recurring event with one override
        String eventUid = "event-" + UUID.randomUUID();
        String organizerEventUri = "/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics";

        String organizerIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Daily meeting with Alice
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Alice;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{ALICE_EMAIL}
            END:VEVENT
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260320T080000Z
            DTSTART;TZID=Europe/Paris:20260323T100000
            DTEND;TZID=Europe/Paris:20260323T110000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting with Alice (override)
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Bob;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Alice;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:{ALICE_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{ALICE_EMAIL}", alice.email());

        calDavClient.upsertCalendarEvent(bob, URI.create(organizerEventUri), organizerIcs);

        String bobDefaultCalendarUri = "/calendars/" + bob.id() + "/" + bob.id();

        // WHEN Alice sends ITIP REPLY for the override with PARTSTAT=ACCEPTED
        String overrideReplyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.2.2//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T090000Z
            DTSTART;TZID=Europe/Paris:20260323T100000
            DTEND;TZID=Europe/Paris:20260323T110000
            RECURRENCE-ID;TZID=Europe/Paris:20260323T090000
            SUMMARY:Daily meeting with Alice (override)
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Alice;PARTSTAT=ACCEPTED:mailto:{ALICE_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{ALICE_EMAIL}", alice.email());

        String overrideReplyBody = ITIPJsonBodyRequest.builder()
            .ical(overrideReplyIcs)
            .sender(alice.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();

        String aliceCalendarEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice),
                Optional::isPresent)
            .orElseThrow(() -> new AssertionError("Expected event id to be present"));
        String aliceCalendarEventUri = "/calendars/" + alice.id() + "/" + alice.id() + "/" + aliceCalendarEventId + ".ics";
        awaitAtMost.untilAsserted(() -> assertThat(calDavClient.getCalendarEvent(alice, URI.create(aliceCalendarEventUri)))
            .contains("UID:" + eventUid));

        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()), overrideReplyBody).block();

        // THEN only the override PARTSTAT is updated
        awaitAtMost.untilAsserted(() -> {
            List<String> hrefs = awaitCalendarEntries(bob, bobDefaultCalendarUri, 1);
            String calendarIcs = calDavClient.getCalendarEvent(bob, URI.create(hrefs.getFirst()));
            Map<String, PartStat> partStats = CalendarUtil.getRecurringAttendeePartStats(calendarIcs, alice.email());

            assertThat(partStats).hasSize(2);
            assertThat(partStats)
                .containsEntry(CalendarUtil.MASTER_RECURRENCE_KEY, PartStat.NEEDS_ACTION)
                .containsEntry("20260323T090000", PartStat.ACCEPTED);
        });

        // WHEN Alice sends ITIP REPLY for the master with PARTSTAT=TENTATIVE
        String masterReplyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.2.2//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:{UID}
            DTSTAMP:20260321T100000Z
            DTSTART;TZID=Europe/Paris:20260322T090000
            DTEND;TZID=Europe/Paris:20260322T100000
            SUMMARY:Daily meeting with Alice
            ORGANIZER;CN=Bob:mailto:{BOB_EMAIL}
            ATTENDEE;CN=Alice;PARTSTAT=TENTATIVE:mailto:{ALICE_EMAIL}
            END:VEVENT
            END:VCALENDAR
            """
            .replace("{UID}", eventUid)
            .replace("{BOB_EMAIL}", bob.email())
            .replace("{ALICE_EMAIL}", alice.email());

        String masterReplyBody = ITIPJsonBodyRequest.builder()
            .ical(masterReplyIcs)
            .sender(alice.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()), masterReplyBody).block();

        // THEN only the master PARTSTAT is updated
        awaitAtMost.untilAsserted(() -> {
            List<String> hrefs = awaitCalendarEntries(bob, bobDefaultCalendarUri, 1);
            String calendarIcs = calDavClient.getCalendarEvent(bob, URI.create(hrefs.getFirst()));
            Map<String, PartStat> partStats = CalendarUtil.getRecurringAttendeePartStats(calendarIcs, alice.email());

            assertThat(partStats).hasSize(2);
            assertThat(partStats)
                .containsEntry(CalendarUtil.MASTER_RECURRENCE_KEY, PartStat.TENTATIVE)
                .containsEntry("20260323T090000", PartStat.ACCEPTED);
        });
    }

    // All parameterized RECURRENCE-ID representations below correspond to the same instant as Paris 2025-12-29 22:00
    private static Stream<Arguments> recurrenceIdTestCases() {
        return Stream.of(
            Arguments.of(
                "RECURRENCE-ID with TZID Asia/Ho_Chi_Minh",
                "DTSTART;TZID=Asia/Ho_Chi_Minh:20251230T040000",
                "DTEND;TZID=Asia/Ho_Chi_Minh:20251230T050000",
                "RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:20251230T040000"),
            Arguments.of(
                "RECURRENCE-ID in UTC",
                "DTSTART:20251229T210000Z",
                "DTEND:20251229T220000Z",
                "RECURRENCE-ID:20251229T210000Z"),
            Arguments.of(
                "RECURRENCE-ID with TZID Europe/Moscow",
                "DTSTART;TZID=Europe/Moscow:20251230T000000",
                "DTEND;TZID=Europe/Moscow:20251230T010000",
                "RECURRENCE-ID;TZID=Europe/Moscow:20251230T000000"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("recurrenceIdTestCases")
    void shouldHandleReplyWithRecurrenceIdInDifferentTimezone(String caseName,
                                                              String replyDtstart,
                                                              String replyDtend,
                                                              String recurrenceIdProp) {
        // GIVEN organizer (Cedric, Europe/Paris) creates a recurring event
        String eventUid = "event-" + UUID.randomUUID();

        String organizerIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example Corp.//CalDAV Client//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251229T080000Z
            DTSTART;TZID=Europe/Paris:20251229T220000
            DTEND;TZID=Europe/Paris:20251229T230000
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Morning sync Paris time
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String organizerEventUri = "/calendars/" + cedric.id() + "/" + cedric.id() + "/" + eventUid + ".ics";
        calDavClient.upsertCalendarEvent(cedric, URI.create(organizerEventUri), organizerIcs);

        // WHEN Bob replies using a parameterized RECURRENCE-ID representation referring to the same instant as Paris 2025-12-29 22:00
        String replyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.2.2//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
            BEGIN:VEVENT
            UID:%s
            DTSTAMP:20251230T170000Z
            {REPLY_DTSTART}
            {REPLY_DTEND}
            {RECURRENCE_ID_LINE}
            SUMMARY:Morning sync Paris time
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=ACCEPTED:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email())
            .replace("{REPLY_DTSTART}", replyDtstart)
            .replace("{REPLY_DTEND}", replyDtend)
            .replace("{RECURRENCE_ID_LINE}", recurrenceIdProp);

        String replyBody = ITIPJsonBodyRequest.builder()
            .ical(replyIcs)
            .sender(bob.email())
            .recipient(cedric.email())
            .uid(eventUid)
            .method("REPLY")
            .buildJson();

        String cedricCalendarUri = "/calendars/" + cedric.id();
        calDavClient.sendITIPRequest(cedric, URI.create(cedricCalendarUri), replyBody).block();

        // Each parameterized representation should map back to the same instant as the organizer's local time (Paris 22:00).
        String cedricInboxUri = "/calendars/" + cedric.id() + "/inbox";
        String cedricDefaultCalendarUri = "/calendars/" + cedric.id() + "/" + cedric.id();

        List<String> inboxHrefs = awaitCalendarEntries(cedric, cedricInboxUri, 1);

        assertThat(calDavClient.getCalendarEvent(cedric, URI.create(inboxHrefs.getFirst())))
            .as("Check iTIP REPLY content")
            .contains("METHOD:REPLY")
            .contains(eventUid)
            .contains("Bob")
            .contains("ACCEPTED");

        // Verify Cedric’s calendar reflects updated participant status
        List<String> calendarHrefs = awaitCalendarEntries(cedric, cedricDefaultCalendarUri, 1);
        String calendarIc = calDavClient.getCalendarEvent(cedric, URI.create(calendarHrefs.getLast()));

        // The RECURRENCE-ID should match the original event's local Paris time (22:00),
        // even if Bob replied using a Vietnam time equivalent.
        String expectedCalendarIcs = """
                BEGIN:VCALENDAR
                VERSION:2.0
                CALSCALE:GREGORIAN
                BEGIN:VEVENT
                UID:{EVENT_UID}
                DTSTART;TZID=Europe/Paris:20251229T220000
                DTEND;TZID=Europe/Paris:20251229T230000
                RRULE:FREQ=DAILY;COUNT=3
                SUMMARY:Morning sync Paris time
                ORGANIZER;CN=Cedric:mailto:{ORG_EMAIL}
                ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:{ATTENDEE_EMAIL}
                END:VEVENT
                BEGIN:VEVENT
                UID:{EVENT_UID}
                DTSTAMP:20251229T080000Z
                DTSTART;TZID=Europe/Paris:20251229T220000
                DTEND;TZID=Europe/Paris:20251229T230000
                SUMMARY:Morning sync Paris time
                ORGANIZER;CN=Cedric:mailto:{ORG_EMAIL}
                ATTENDEE;CN=Bob;PARTSTAT=ACCEPTED:mailto:{ATTENDEE_EMAIL}
                RECURRENCE-ID;TZID=Europe/Paris:20251229T220000
                END:VEVENT
                END:VCALENDAR
                """.replace("{ORG_EMAIL}", cedric.email())
                .replace("{ATTENDEE_EMAIL}", bob.email())
                .replace("{EVENT_UID}", eventUid);

        assertThatCalendar(calendarIc)
            .ignoringParticipantScheduleStatus()
            .isEqualTo(expectedCalendarIcs);
    }
}
