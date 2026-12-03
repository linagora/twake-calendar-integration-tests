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
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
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
import com.linagora.dav.OpenPaasUser;

import net.javacrumbs.jsonunit.core.Option;

public abstract class EmailAMQPMessageContract {

    public static final boolean NOT_COUNTER = false;
    public static final boolean COUNTER = true;
    private static final String BOOKER_EMAIL = "creator@example.org";
    private static final String PUBLIC_AGENDA_METADATA_HEADERS = """
        X-PUBLICLY-CREATED:true
        X-PUBLICLY-CREATOR:creator@example.org
        X-OPENPAAS-BOOKING-LINK:booking-link-id
        """;

    private final ConditionFactory calmlyAwait = awaitEvery500Millis();
    private final ConditionFactory awaitAtMost = calmlyAwait.atMost(30, TimeUnit.SECONDS);

    private CalDavClient calDavClient;
    private OpenPaasUser bob;
    private OpenPaasUser alice;

    public abstract DockerTwakeCalendarExtension dockerExtension();

    @BeforeEach
    void setUp() throws IOException {
        calDavClient = new CalDavClient(dockerExtension().davHttpClient());
        bob = dockerExtension().newTestUser();
        alice = dockerExtension().newTestUser();
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "calendar:event:notificationEmail:send", "");
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnEventCreation() {
        BlockingQueue<JsonNode> messages = listenToQueue();

        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);

        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning #01
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next week.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        String expected = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "REQUEST",
              "event": "${json-unit.any-string}",
              "calendarURI": "{organizerId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{attendeeEventId}.ics",
              "isNewEvent": true
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{eventUid}", eventUid)
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);
                }));
    }

    @Test
    public void shouldReceiveNotificationEmailMessageOnEventCreationWith1DVALARM() {
        BlockingQueue<JsonNode> messages = listenToQueue();

        String eventUid = UUID.randomUUID().toString();
        String calendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:{dtstart}
            DTEND;TZID=Asia/Ho_Chi_Minh:{dtend}
            SUMMARY:{summary}
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT={partStat};CN=Benoît TELLIER:mailto:{attendeeEmail}
            BEGIN:VALARM
            TRIGGER:-P1D
            ACTION:EMAIL
            ATTENDEE:mailto:{attendeeEmail}
            SUMMARY:{summary}
            DESCRIPTION:This is an automatic alarm sent by OpenPaas
            END:VALARM
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{summary}", "Sprint planning #01")
            .replace("{dtstart}", "30250411T100000")
            .replace("{dtend}", "30250411T110000")
            .replace("{partStat}", "NEEDS-ACTION");
        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> assertThat(message.path("event").asText()).contains("TRIGGER:-P1D")));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnEventUpdate() {
        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);

        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
        BlockingQueue<JsonNode> messages = listenToQueue();

        String updatedCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #02",
            "Twake Meeting Room 2",
            "This is a meeting to discuss the sprint planning for the next 2 weeks.",
            "30250411T150000",
            "30250411T160000");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            METHOD:REQUEST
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T150000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T160000
            SUMMARY:Sprint planning #02
            LOCATION:Twake Meeting Room 2
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next 2 weeks.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        String expected = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "REQUEST",
              "event": "${json-unit.any-string}",
              "calendarURI": "{organizerId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{attendeeEventId}.ics",
              "changes": {
                "summary": {
                  "previous": "Sprint planning #01",
                  "current": "Sprint planning #02"
                },
                "location": {
                  "previous": "Twake Meeting Room",
                  "current": "Twake Meeting Room 2"
                },
                "description": {
                  "previous": "This is a meeting to discuss the sprint planning for the next week.",
                  "current": "This is a meeting to discuss the sprint planning for the next 2 weeks."
                },
                "dtstart": {
                  "previous": {
                    "isAllDay": false,
                    "date": "3025-04-11 10:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Asia/Ho_Chi_Minh"
                  },
                  "current": {
                    "isAllDay": false,
                    "date": "3025-04-11 15:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Asia/Ho_Chi_Minh"
                  }
                },
                "dtend": {
                  "previous": {
                    "isAllDay": false,
                    "date": "3025-04-11 11:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Asia/Ho_Chi_Minh"
                  },
                  "current": {
                    "isAllDay": false,
                    "date": "3025-04-11 16:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Asia/Ho_Chi_Minh"
                  }
                }
              }
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{eventUid}", eventUid)
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);
                }));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnLocationUpdate() {
        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);
        BlockingQueue<JsonNode> messages = listenToQueue();

        String updatedCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room 2",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                    .inPath("changes")
                    .isEqualTo("""
                        {
                          "location": {
                            "previous": "Twake Meeting Room",
                            "current": "Twake Meeting Room 2"
                          }
                        }
                        """)));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnDescriptionUpdate() {
        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);
        BlockingQueue<JsonNode> messages = listenToQueue();

        String updatedCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next two weeks.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                    .inPath("changes")
                    .isEqualTo("""
                        {
                          "description": {
                            "previous": "This is a meeting to discuss the sprint planning for the next week.",
                            "current": "This is a meeting to discuss the sprint planning for the next two weeks."
                          }
                        }
                        """)));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnSummaryUpdate() {
        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);
        BlockingQueue<JsonNode> messages = listenToQueue();

        String updatedCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #02",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                    .inPath("changes")
                    .isEqualTo("""
                        {
                          "summary": {
                            "previous": "Sprint planning #01",
                            "current": "Sprint planning #02"
                          }
                        }
                        """)));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnEventCancel() {
        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);

        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
        BlockingQueue<JsonNode> messages = listenToQueue();

        calDavClient.deleteCalendarEvent(bob, eventUid);
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            METHOD:CANCEL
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
            DTSTAMP:20250710T030002Z
            SEQUENCE:2
            SUMMARY:Sprint planning #01
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        String expected = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "CANCEL",
              "event": "${json-unit.any-string}",
              "calendarURI": "{organizerId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{attendeeEventId}.ics"
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{eventUid}", eventUid)
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);
                }));
    }

    @Test
    void shouldReceiveCancelNotificationEmailMessageWhenOrganizerPutsCancelledStatus() {
        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);

        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
        URI attendeeEventUri = URI.create("/calendars/" + alice.id() + "/" + alice.id() + "/" + attendeeEventId + ".ics");
        BlockingQueue<JsonNode> messages = listenToQueue();

        String cancelledCalendarData = calendarData
            .replace("SEQUENCE:1", "SEQUENCE:2")
            .replace("END:VEVENT", "STATUS:CANCELLED\nEND:VEVENT");
        calDavClient.upsertCalendarEvent(bob, eventUid, cancelledCalendarData);

        awaitAtMost.untilAsserted(() -> assertThat(calDavClient.getCalendarEvent(alice, attendeeEventUri))
            .contains("STATUS:CANCELLED"));

        String expected = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "CANCEL",
              "event": "${json-unit.any-string}",
              "calendarURI": "{organizerId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{attendeeEventId}.ics"
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThat(message.path("event").asText())
                        .contains("METHOD:CANCEL");
                }));
    }

    @Test
    void shouldPreservePubliclyCreatedMetadataOnCancelNotificationEmailMessage() {
        String eventUid = UUID.randomUUID().toString();
        String calendarData = """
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
            SUMMARY:Publicly created meeting
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        // Given: attendee already has the accepted public agenda event clone.
        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);
        assertThat(calDavClient.getCalendarEvent(bob, URI.create("/calendars/" + bob.id() + "/" + bob.id() + "/" + eventUid + ".ics")))
            .contains("X-PUBLICLY-CREATED")
            .contains("X-PUBLICLY-CREATOR")
            .contains("X-OPENPAAS-BOOKING-LINK");
        awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent);
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When: organizer deletes the public agenda event.
        calDavClient.deleteCalendarEvent(bob, eventUid);

        // Then: the CANCEL notification payload still carries public agenda metadata.
        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText())
                    && "CANCEL".equals(message.path("method").asText()))
                .anySatisfy(this::assertPublicAgendaMetadataPreserved));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnEventReply() {
        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);

        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
        BlockingQueue<JsonNode> messages = listenToQueue();

        String updatedCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000",
            "ACCEPTED",
            NOT_COUNTER);
        calDavClient.upsertCalendarEvent(alice, attendeeEventId, updatedCalendarData);
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            METHOD:REPLY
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
            DTSTAMP:20250710T041802Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning #01
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        String expected = """
            {
              "senderEmail": "{attendeeEmail}",
              "recipientEmail": "{organizerEmail}",
              "method": "REPLY",
              "event": "${json-unit.any-string}",
              "calendarURI": "{attendeeId}",
              "eventPath": "/calendars/{organizerId}/{organizerId}/{eventUid}.ics"
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{eventUid}", eventUid)
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> bob.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);
                }));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnEventCounter() {
        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);

        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
        BlockingQueue<JsonNode> messages = listenToQueue();

        String updatedCalendarData = generateCounterCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T150000",
            "30250411T160000");
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            updatedCalendarData,
            alice.email(),
            bob.email(),
            eventUid,
            1);
        calDavClient.sendITIP(alice, attendeeEventId, counterRequest);
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            METHOD:COUNTER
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T150000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T160000
            SUMMARY:Sprint planning #01
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next w
             eek.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);
        String expectedOldEventIcs = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning #01
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next w
             eek.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER;SCHEDULE-STATUS=1.1:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        String expected = """
            {
              "senderEmail": "{attendeeEmail}",
              "recipientEmail": "{organizerEmail}",
              "method": "COUNTER",
              "event": "${json-unit.any-string}",
              "calendarURI": "{attendeeId}",
              "eventPath": "/calendars/{organizerId}/{organizerId}/{eventUid}.ics",
              "oldEvent": "${json-unit.any-string}"
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{eventUid}", eventUid)
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> bob.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);

                    assertThatCalendar(message.path("oldEvent").asText())
                        .ignoringParticipantScheduleStatus()
                        .isEqualTo(expectedOldEventIcs);
                }));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnEventCounterSentViaMethodOverride() {
        // Reproduces TCALENDAR-925: the imap.linagora.com web client submits a COUNTER as a POST
        // to the event URL carrying "X-Http-Method-Override: ITIP", not the raw ITIP verb.
        // The XHttpMethodOverridePlugin must expose the overridden method to downstream plugins so
        // that AMQPSchedulePlugin publishes the organizer notification. Without that, the COUNTER
        // silently falls into async buffering and is never published, so the organizer is never
        // notified of the proposed new time.
        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);

        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
        BlockingQueue<JsonNode> messages = listenToQueue();

        String updatedCalendarData = generateCounterCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T150000",
            "30250411T160000");
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            updatedCalendarData,
            alice.email(),
            bob.email(),
            eventUid,
            1);
        calDavClient.sendITIPViaMethodOverride(alice, attendeeEventId, counterRequest);
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            METHOD:COUNTER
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T150000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T160000
            SUMMARY:Sprint planning #01
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next w
             eek.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);
        String expectedOldEventIcs = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning #01
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a meeting to discuss the sprint planning for the next w
             eek.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER;SCHEDULE-STATUS=1.1:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        String expected = """
            {
              "senderEmail": "{attendeeEmail}",
              "recipientEmail": "{organizerEmail}",
              "method": "COUNTER",
              "event": "${json-unit.any-string}",
              "calendarURI": "{attendeeId}",
              "eventPath": "/calendars/{organizerId}/{organizerId}/{eventUid}.ics",
              "oldEvent": "${json-unit.any-string}"
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{eventUid}", eventUid)
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> bob.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);

                    assertThatCalendar(message.path("oldEvent").asText())
                        .ignoringParticipantScheduleStatus()
                        .isEqualTo(expectedOldEventIcs);
                }));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnEventCounterWithExternalRecipient() {
        String externalBobEmail = "bob-organizer-" + UUID.randomUUID() + "@external-domain.com";

        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning with external organizer
            LOCATION:Twake Meeting Room
            DESCRIPTION:Initial event created by Alice with external organizer Bob.
            ORGANIZER;CN=Bob External:mailto:{externalBobEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=Bob External:mailto:{externalBobEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Alice:mailto:{aliceEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{externalBobEmail}", externalBobEmail)
            .replace("{aliceEmail}", alice.email());
        calDavClient.upsertCalendarEvent(alice, eventUid, initialCalendarData);

        BlockingQueue<JsonNode> messages = listenToQueue();

        String counterCalendarData = """
            BEGIN:VCALENDAR
            VERSION:2.0
            METHOD:COUNTER
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250411T032032Z
            SEQUENCE:2
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T150000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T160000
            SUMMARY:Sprint planning with external organizer
            LOCATION:Twake Meeting Room
            DESCRIPTION:Alice proposes a new time to Bob.
            ORGANIZER;CN=Bob External:mailto:{externalBobEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=Bob External:mailto:{externalBobEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Alice:mailto:{aliceEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{externalBobEmail}", externalBobEmail)
            .replace("{aliceEmail}", alice.email());
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            counterCalendarData,
            alice.email(),
            externalBobEmail,
            eventUid,
            2);
        calDavClient.sendITIP(alice, eventUid, counterRequest);

        String expectedEventIcs = counterCalendarData;
        String expectedOldEventIcs = initialCalendarData;
        String expected = """
            {
              "senderEmail": "{attendeeEmail}",
              "recipientEmail": "{organizerEmail}",
              "method": "COUNTER",
              "event": "${json-unit.any-string}",
              "calendarURI": "{attendeeId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{eventUid}.ics",
              "oldEvent": "${json-unit.any-string}"
            }
            """.replace("{organizerEmail}", externalBobEmail)
            .replace("{attendeeEmail}", alice.email())
            .replace("{attendeeId}", alice.id())
            .replace("{eventUid}", eventUid);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> externalBobEmail.equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expected);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);

                    assertThatCalendar(message.path("oldEvent").asText())
                        .ignoringParticipantScheduleStatus()
                        .isEqualTo(expectedOldEventIcs);
                }));
    }

    @Test
    void shouldRejectCounterWhenRecipientIsAnotherUserThanTheOrganizer() {
        // Given: Bob organizes an event with Alice as attendee; Charlie is not involved.
        OpenPaasUser charlie = dockerExtension().newTestUser();
        String eventUid = UUID.randomUUID().toString();
        String attendeeEventId = inviteAliceToBobEvent(eventUid);
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When: Alice sends a COUNTER addressed to Charlie instead of Bob.
        String counterCalendarData = generateCounterCalendarData(eventUid, bob.email(), alice.email(),
            "Sprint planning #01", "Twake Meeting Room", "Counter proposal",
            "30250411T150000", "30250411T160000");
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            counterCalendarData,
            alice.email(),
            charlie.email(),
            eventUid,
            1);

        // Then: the COUNTER is forbidden and Charlie gets no notification email.
        assertThatThrownBy(() -> calDavClient.sendITIP(alice, attendeeEventId, counterRequest))
            .hasMessageContaining("Unexpected status code: 403");
        assertNoCounterNotification(messages, charlie.email());
    }

    @Test
    void shouldRejectCounterWhenRecipientIsAnExternalAddressThatIsNotTheOrganizer() {
        // Given: Bob organizes an event with Alice as attendee.
        String externalEmail = "not-the-organizer-" + UUID.randomUUID() + "@external-domain.com";
        String eventUid = UUID.randomUUID().toString();
        String attendeeEventId = inviteAliceToBobEvent(eventUid);
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When: Alice sends a COUNTER addressed to an arbitrary external address.
        String counterCalendarData = generateCounterCalendarData(eventUid, bob.email(), alice.email(),
            "Sprint planning #01", "Twake Meeting Room", "Counter proposal",
            "30250411T150000", "30250411T160000");
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            counterCalendarData,
            alice.email(),
            externalEmail,
            eventUid,
            1);

        // Then: the COUNTER is forbidden and the external address gets no notification email.
        assertThatThrownBy(() -> calDavClient.sendITIP(alice, attendeeEventId, counterRequest))
            .hasMessageContaining("Unexpected status code: 403");
        assertNoCounterNotification(messages, externalEmail);
    }

    @Test
    void shouldRejectCounterWhenSubmittedIcsForgesTheOrganizer() {
        // Given: Bob organizes an event with Alice as attendee; Charlie is not involved.
        OpenPaasUser charlie = dockerExtension().newTestUser();
        String eventUid = UUID.randomUUID().toString();
        String attendeeEventId = inviteAliceToBobEvent(eventUid);
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When: Alice sends a COUNTER to Charlie whose ICS claims Charlie as ORGANIZER.
        // The ORGANIZER of the submitted ICS is client-controlled: only stored copies count.
        String forgedCounterCalendarData = generateCounterCalendarData(eventUid, charlie.email(), alice.email(),
            "Sprint planning #01", "Twake Meeting Room", "Counter proposal",
            "30250411T150000", "30250411T160000");
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            forgedCounterCalendarData,
            alice.email(),
            charlie.email(),
            eventUid,
            1);

        // Then: the COUNTER is forbidden and Charlie gets no notification email.
        assertThatThrownBy(() -> calDavClient.sendITIP(alice, attendeeEventId, counterRequest))
            .hasMessageContaining("Unexpected status code: 403");
        assertNoCounterNotification(messages, charlie.email());
    }

    @Test
    void shouldRejectCounterWhenSenderHasNoStoredEventWithThatUid() {
        // Given: Alice has an event from Bob, but none with the UID she is about to counter.
        String attendeeEventId = inviteAliceToBobEvent(UUID.randomUUID().toString());
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When: Alice sends a COUNTER to Bob for an unknown UID, through the URL of her existing event.
        String unknownEventUid = UUID.randomUUID().toString();
        String counterCalendarData = generateCounterCalendarData(unknownEventUid, bob.email(), alice.email(),
            "Unknown meeting", "Twake Meeting Room", "Counter proposal",
            "30250411T150000", "30250411T160000");
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            counterCalendarData,
            alice.email(),
            bob.email(),
            unknownEventUid,
            1);

        // Then: the COUNTER is forbidden and Bob gets no notification email.
        assertThatThrownBy(() -> calDavClient.sendITIP(alice, attendeeEventId, counterRequest))
            .hasMessageContaining("Unexpected status code: 403");
        assertNoCounterNotification(messages, bob.email());
    }

    @Test
    void shouldRejectCounterWhenSenderPlantedAnEventOrganizedByAnInternalUser() {
        // Given: Alice writes into her own calendar an event claiming Charlie as organizer.
        // Charlie never organized it and has no copy of it.
        OpenPaasUser charlie = dockerExtension().newTestUser();
        String eventUid = UUID.randomUUID().toString();
        String plantedCalendarData = generateCalendarData(eventUid, charlie.email(), alice.email(),
            "Planted meeting", "Twake Meeting Room", "Charlie never organized this event",
            "30250411T100000", "30250411T110000");
        calDavClient.upsertCalendarEvent(alice, eventUid, plantedCalendarData);
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When: Alice sends a COUNTER on the planted event to Charlie.
        String counterCalendarData = generateCounterCalendarData(eventUid, charlie.email(), alice.email(),
            "Planted meeting", "Twake Meeting Room", "Counter proposal",
            "30250411T150000", "30250411T160000");
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            counterCalendarData,
            alice.email(),
            charlie.email(),
            eventUid,
            1);

        // Then: the COUNTER is forbidden and Charlie gets no notification email.
        assertThatThrownBy(() -> calDavClient.sendITIP(alice, eventUid, counterRequest))
            .hasMessageContaining("Unexpected status code: 403");
        assertNoCounterNotification(messages, charlie.email());
    }

    @Test
    void shouldRejectCounterWhenRecipientIsJustAnAttendeeOfTheEvent() {
        // Given: Bob organizes an event with both Alice and Charlie as attendees.
        OpenPaasUser charlie = dockerExtension().newTestUser();
        String eventUid = UUID.randomUUID().toString();
        String calendarData = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            CALSCALE:GREGORIAN
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Sprint planning #01
            ORGANIZER;CN=Bob:mailto:{bobEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Alice:mailto:{aliceEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Charlie:mailto:{charlieEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{bobEmail}", bob.email())
            .replace("{aliceEmail}", alice.email())
            .replace("{charlieEmail}", charlie.email());
        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);
        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
        awaitAtMost.until(() -> calDavClient.findFirstEventId(charlie), Optional::isPresent);
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When: Alice sends a COUNTER to Charlie, who holds a copy of the event but only as attendee.
        String counterCalendarData = generateCounterCalendarData(eventUid, bob.email(), alice.email(),
            "Sprint planning #01", "Twake Meeting Room", "Counter proposal",
            "30250411T150000", "30250411T160000");
        CalDavClient.CounterRequest counterRequest = new CalDavClient.CounterRequest(
            counterCalendarData,
            alice.email(),
            charlie.email(),
            eventUid,
            1);

        // Then: the COUNTER is forbidden and Charlie gets no notification email.
        assertThatThrownBy(() -> calDavClient.sendITIP(alice, attendeeEventId, counterRequest))
            .hasMessageContaining("Unexpected status code: 403");
        assertNoCounterNotification(messages, charlie.email());
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnRecurringEventWithExdate() {
        BlockingQueue<JsonNode> messages = listenToQueue();

        String eventUid = UUID.randomUUID().toString();

        // Create a recurring event with EXDATE
        String calendarData = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250401T090000Z
            SEQUENCE:0
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T090000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T100000
            RRULE:FREQ=WEEKLY;BYDAY=FR
            EXDATE;TZID=Asia/Ho_Chi_Minh:30250411T090000
            SUMMARY:Weekly meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email());

        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);

        String attendeeEventId = awaitAtMost
            .until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent)
            .get();

        // --- Expected ICS extracted for readability ---
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250401T090000Z
            SEQUENCE:0
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T090000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T100000
            RRULE:FREQ=WEEKLY;BYDAY=FR
            EXDATE;TZID=Asia/Ho_Chi_Minh:30250411T090000
            SUMMARY:Weekly meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        // --- Expected JSON ---
        String expectedJsonString = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "REQUEST",
              "event": "${json-unit.any-string}",
              "calendarURI": "{organizerId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{attendeeEventId}.ics",
              "isNewEvent": true
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{attendeeEventId}", attendeeEventId);
        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expectedJsonString);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);
                }));
    }

    @Test
    void shouldReceiveCancelMessageWhenRecurringEventOccurrenceIsExcluded() {
        String eventUid = UUID.randomUUID().toString();

        // Create a recurring event
        String initialCalendarData = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250401T090000Z
            SEQUENCE:0
            DTSTART;TZID=Asia/Ho_Chi_Minh:21250411T090000
            DTEND;TZID=Asia/Ho_Chi_Minh:21250411T100000
            RRULE:FREQ=WEEKLY;BYDAY=WE
            SUMMARY:Weekly meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email());

        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);

        String attendeeEventId = awaitAtMost
            .until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent)
            .get();
        BlockingQueue<JsonNode> messages = listenToQueue();

        // Update the event by adding an EXDATE (exclude one occurrence)
        String updatedCalendarData = initialCalendarData.replace("SUMMARY:Weekly meeting",
            "SUMMARY:Weekly meeting\nEXDATE;TZID=Asia/Ho_Chi_Minh:21250411T090000");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        // --- Expected CANCEL ICS ---
        String expectedCancelIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            CALSCALE:GREGORIAN
            METHOD:CANCEL
            BEGIN:VEVENT
            UID:{eventUid}
            SEQUENCE:0
            SUMMARY:Weekly meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER;SCHEDULE-STATUS=1.1:mailto:{attendeeEmail}
            DTSTART;TZID=Asia/Ho_Chi_Minh:21250411T090000
            DTEND;TZID=Asia/Ho_Chi_Minh:21250411T100000
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:21250411T090000
            STATUS:CANCELLED
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        String expectedJsonString = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "CANCEL",
              "event": "${json-unit.any-string}",
              "calendarURI": "{organizerId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{attendeeEventId}.ics"
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expectedJsonString);

                    assertThatCalendar(message.path("event").asText())
                        .ignoringParticipantScheduleStatus()
                        .ignoringProperties("DTEND") // https://github.com/linagora/esn-sabre/issues/305
                        .isEqualTo(expectedCancelIcs);
                }));
    }

    @Test
    void shouldReceiveNotificationEmailMessageOnRecurringEventOccurrenceUpdate() {
        String eventUid = UUID.randomUUID().toString();

        // Create recurring event (weekly on Tuesday 09:00–10:00)
        String initialCalendarData = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:20270918T090000Z
            SEQUENCE:0
            DTSTART;TZID=Europe/Paris:20270921T090000
            DTEND;TZID=Europe/Paris:20270921T100000
            RRULE:FREQ=WEEKLY;BYDAY=TU
            SUMMARY:Weekly meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email());

        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);

        String attendeeEventId = awaitAtMost
            .until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent)
            .get();

        // Override one occurrence (move from 21/09 09:00–10:00 → 22/09 14:00–15:00)
        String updatedOccurrenceData = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:20270918T090000Z
            SEQUENCE:1
            DTSTART;TZID=Europe/Paris:20270921T090000
            DTEND;TZID=Europe/Paris:20270921T100000
            RRULE:FREQ=WEEKLY;BYDAY=TU
            SUMMARY:Weekly meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:20270918T090000Z
            SEQUENCE:1
            DTSTART;TZID=Europe/Paris:20270922T140000
            DTEND;TZID=Europe/Paris:20270922T150000
            RECURRENCE-ID;TZID=Europe/Paris:20270921T090000
            SUMMARY:Weekly meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email());

        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedOccurrenceData);

        // --- Expected ICS for the updated occurrence ---
        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            CALSCALE:GREGORIAN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:20270918T090000Z
            SEQUENCE:1
            DTSTART;TZID=Europe/Paris:20270922T140000
            DTEND;TZID=Europe/Paris:20270922T150000
            RECURRENCE-ID;TZID=Europe/Paris:20270921T090000
            SUMMARY:Weekly meeting
            LOCATION:Paris office
            DESCRIPTION:Recurring test event
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{eventUid}", eventUid);

        // --- Expected JSON with changes ---
        String expectedJsonString = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "REQUEST",
              "event": "${json-unit.any-string}",
              "calendarURI": "{organizerId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{attendeeEventId}.ics",
              "changes": {
                "dtstart": {
                  "previous": {
                    "isAllDay": false,
                    "date": "2027-09-21 09:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Europe/Paris"
                  },
                  "current": {
                    "isAllDay": false,
                    "date": "2027-09-22 14:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Europe/Paris"
                  }
                },
                "dtend": {
                  "previous": {
                    "isAllDay": false,
                    "date": "2027-09-21 10:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Europe/Paris"
                  },
                  "current": {
                    "isAllDay": false,
                    "date": "2027-09-22 15:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Europe/Paris"
                  }
                }
              }
            }
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email())
            .replace("{organizerId}", bob.id())
            .replace("{attendeeId}", alice.id())
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() -> {
            assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expectedJsonString);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);
                });
        });
    }

    @Test
    void shouldNotSendNotificationEmailWhenImportSingleEvent() {
        OpenPaasUser organizer = bob;
        OpenPaasUser attendee = alice;

        String futureDtStart = "30250411T100000";
        String futureDtEnd = "30250411T110000";
        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            organizer.email(),
            attendee.email(),
            "Imported meeting",
            "Twake Meeting Room",
            "This event is imported.",
            futureDtStart,
            futureDtEnd);

        calDavClient.importCalendarEvent(organizer, eventUid, calendarData);

        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
    }

    @Test
    void shouldNotSendNotificationEmailWhenCreateSingleEventWithPastDtStart() {
        OpenPaasUser organizer = bob;
        OpenPaasUser attendee = alice;

        String pastDtStart = "20200101T100000";
        String pastDtEnd = "20200101T110000";
        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            organizer.email(),
            attendee.email(),
            "Past single meeting",
            "Twake Meeting Room",
            "This event starts in the past.",
            pastDtStart,
            pastDtEnd);

        calDavClient.upsertCalendarEvent(organizer, eventUid, calendarData);

        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
    }

    @Test
    void shouldNotSendNotificationEmailWhenCreateRecurringEventWithPastDtStartAndAllOccurrencesInPast() {
        OpenPaasUser organizer = bob;
        OpenPaasUser attendee = alice;

        String pastDtStart = "20200101T100000";
        String pastDtEnd = "20200101T110000";
        String eventUid = UUID.randomUUID().toString();
        String calendarData = """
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
            DTSTAMP:20200101T000000Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:{pastDtStart}
            DTEND;TZID=Asia/Ho_Chi_Minh:{pastDtEnd}
            RRULE:FREQ=DAILY;COUNT=3
            SUMMARY:Past recurring meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:All occurrences are in the past.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{pastDtStart}", pastDtStart)
            .replace("{pastDtEnd}", pastDtEnd)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email());

        calDavClient.upsertCalendarEvent(organizer, eventUid, calendarData);

        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
    }

    @Test
    protected void shouldNotSendNotificationEmailWhenOrganizerPartStatIsNeedsActionAndPubliclyCreatedWithInternalAttendee() throws IOException, InterruptedException {
        OpenPaasUser organizer = bob;
        OpenPaasUser attendee = alice;

        String eventUid = UUID.randomUUID().toString();
        String calendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email())
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, calendarData);

        // Nobody is told about a booking that is still awaiting the organizer's answer.
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
    }

    @Test
    protected void shouldNotSendNotificationEmailWhenOrganizerPartStatIsNeedsActionAndPubliclyCreatedWithExternalAttendee() {
        OpenPaasUser organizer = bob;
        String externalAttendeeEmail = "external-attendee-" + UUID.randomUUID() + "@external-domain.com";

        String eventUid = UUID.randomUUID().toString();
        String calendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting with external
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting with an external attendee.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=External Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", externalAttendeeEmail)
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, calendarData);

        // Nobody is told about a booking that is still awaiting the organizer's answer.
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
    }

    @Test
    protected void shouldOnlySendCancelNotificationEmailToBookerWhenOrganizerDeletesUnacceptedPubliclyCreatedEvent() {
        OpenPaasUser organizer = bob;
        OpenPaasUser internalAttendee = alice;
        String externalAttendeeEmail = "external-attendee-" + UUID.randomUUID() + "@external-domain.com";

        String eventUid = UUID.randomUUID().toString();
        String calendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Unaccepted public agenda booking
            LOCATION:Twake Meeting Room
            DESCRIPTION:This public agenda booking is not accepted by the organizer yet.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Internal Attendee:mailto:{internalAttendeeEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=External Attendee:mailto:{externalAttendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{internalAttendeeEmail}", internalAttendee.email())
            .replace("{externalAttendeeEmail}", externalAttendeeEmail)
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        // Given: a public agenda booking exists but the organizer attendee is still NEEDS-ACTION.
        calDavClient.upsertCalendarEvent(organizer, eventUid, calendarData);
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When: the organizer cancels the unaccepted booking.
        calDavClient.deleteCalendarEvent(organizer, eventUid);

        // Then: additional attendees should not receive cancellation emails for an unconfirmed booking.
        // The booker is always kept informed: it is their booking.
        assertBookerNotified(messages, "CANCEL");

        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> "CANCEL".equals(message.path("method").asText()))
                .filteredOn(message -> internalAttendee.email().equals(message.path("recipientEmail").asText())
                    || externalAttendeeEmail.equals(message.path("recipientEmail").asText()))
                .as("Unexpected cancellation email for public agenda additional attendees")
                .isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACCEPTED", "TENTATIVE"})
    protected void shouldSendNotificationEmailWhenOrganizerPartStatUpdatedFromNeedsActionToAcceptedWithInternalAttendee(String partStat) {
        OpenPaasUser organizer = bob;
        OpenPaasUser attendee = alice;

        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Organizer creates event with PARTSTAT=NEEDS-ACTION and X-PUBLICLY-CREATED:true
        String initialCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email())
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, initialCalendarData);

        // Nobody is told about a booking that is still awaiting the organizer's answer.
        calmlyAwait
            .during(1, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
        BlockingQueue<JsonNode> messages = listenToQueue();

        // WHEN: Organizer updates PARTSTAT to ACCEPTED or TENTATIVE
        String updatedCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:2
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT={partStat};RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email())
            .replace("{partStat}", partStat)
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, updatedCalendarData);
        String expectedInternalAttendeeNotification = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "REQUEST",
              "event": "${json-unit.any-string}",
              "calendarURI": "${json-unit.any-string}",
              "eventPath": "${json-unit.any-string}"
            }
            """.replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email());

        // THEN: A notification email should be sent to the internal attendee
        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> attendee.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expectedInternalAttendeeNotification);
                    assertPublicAgendaMetadataPreserved(message);
                }));

        assertBookerNotified(messages, "REQUEST");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACCEPTED", "TENTATIVE"})
    protected void shouldSendNotificationEmailWhenOrganizerPartStatUpdatedFromNeedsActionToAcceptedWithExternalAttendee(String partStat) {
        OpenPaasUser organizer = bob;
        String externalAttendeeEmail = "external-attendee-" + UUID.randomUUID() + "@external-domain.com";

        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Organizer creates event with PARTSTAT=NEEDS-ACTION and X-PUBLICLY-CREATED:true
        String initialCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting with external
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting with an external attendee.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=External Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", externalAttendeeEmail)
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, initialCalendarData);

        // Nobody is told about a booking that is still awaiting the organizer's answer.
        calmlyAwait
            .during(1, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
        BlockingQueue<JsonNode> messages = listenToQueue();

        // WHEN: Organizer updates PARTSTAT to ACCEPTED or TENTATIVE
        String updatedCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:2
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting with external
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting with an external attendee.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT={partStat};RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=External Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", externalAttendeeEmail)
            .replace("{partStat}", partStat)
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, updatedCalendarData);
        String expectedExternalAttendeeNotification = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "REQUEST",
              "event": "${json-unit.any-string}",
              "calendarURI": "${json-unit.any-string}",
              "eventPath": "${json-unit.regex}^/calendars/.*$"
            }
            """.replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", externalAttendeeEmail);

        // THEN: A notification email should be sent to the external attendee
        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> externalAttendeeEmail.equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expectedExternalAttendeeNotification);
                    assertPublicAgendaMetadataPreserved(message);
                }));

        assertBookerNotified(messages, "REQUEST");
    }

    @Test
    protected void shouldSendNotificationEmailWhenAcceptedAfterSetRecurringPubliclyCreated() {
        OpenPaasUser organizer = bob;
        OpenPaasUser attendee = alice;
        String eventUid = UUID.randomUUID().toString();
        String recurrenceRule = "RRULE:FREQ=DAILY;COUNT=3";

        String initialCalendarData = """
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
            SUMMARY:Publicly created recurring meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created recurring meeting.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email())
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, initialCalendarData);

        // Nobody is told about a booking that is still awaiting the organizer's answer.
        calmlyAwait
            .during(1, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());

        String recurringCalendarData = initialCalendarData
            .replace("SEQUENCE:1", "SEQUENCE:2")
            .replace("DTEND:30250411T110000Z", "DTEND:30250411T110000Z\n" + recurrenceRule);

        calDavClient.upsertCalendarEvent(organizer, eventUid, recurringCalendarData);

        // Nobody is told about a booking that is still awaiting the organizer's answer.
        calmlyAwait
            .during(1, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
        BlockingQueue<JsonNode> messages = listenToQueue();

        String acceptedCalendarData = recurringCalendarData
            .replace("SEQUENCE:2", "SEQUENCE:3")
            .replace("ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:" + organizer.email(),
                "ATTENDEE;PARTSTAT=ACCEPTED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:" + organizer.email());

        calDavClient.upsertCalendarEvent(organizer, eventUid, acceptedCalendarData);
        String expectedRecurringAcceptedNotification = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "REQUEST",
              "event": "${json-unit.any-string}",
              "calendarURI": "${json-unit.any-string}",
              "eventPath": "${json-unit.any-string}"
            }
            """.replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email());

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> attendee.email().equals(message.path("recipientEmail").asText()))
                .anySatisfy(message -> assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                    .isEqualTo(expectedRecurringAcceptedNotification)));

        assertBookerNotified(messages, "REQUEST");
    }

    @Test
    protected void shouldOnlySendNotificationEmailToBookerWhenOrganizerPartStatUpdatedFromNeedsActionToDeclinedWithInternalAttendee() throws InterruptedException, IOException {
        OpenPaasUser organizer = bob;
        OpenPaasUser attendee = alice;

        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Organizer creates event with PARTSTAT=NEEDS-ACTION and X-PUBLICLY-CREATED:true
        String initialCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email())
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, initialCalendarData);

        // Nobody is told about a booking that is still awaiting the organizer's answer.
        calmlyAwait
            .during(1, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
        BlockingQueue<JsonNode> messages = listenToQueue();

        // WHEN: Organizer updates PARTSTAT to DECLINED
        String updatedCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:2
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=DECLINED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email())
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, updatedCalendarData);

        // THEN: The booker is told their booking was refused...
        assertBookerNotified(messages, "REQUEST");

        // ...while the invited attendee never heard about the booking in the first place.
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> attendee.email().equals(message.path("recipientEmail").asText()))
                .as("Unexpected notification email for an attendee of an unaccepted public agenda booking")
                .isEmpty());
    }

    @Test
    protected void shouldOnlySendNotificationEmailToBookerWhenOrganizerPartStatUpdatedFromNeedsActionToDeclinedWithExternalAttendee() throws InterruptedException, IOException {
        OpenPaasUser organizer = bob;
        String externalAttendeeEmail = "external-attendee-" + UUID.randomUUID() + "@external-domain.com";

        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Organizer creates event with PARTSTAT=NEEDS-ACTION and X-PUBLICLY-CREATED:true
        String initialCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting with external
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting with an external attendee.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=External Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", externalAttendeeEmail)
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, initialCalendarData);

        // Nobody is told about a booking that is still awaiting the organizer's answer.
        calmlyAwait
            .during(1, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(dockerExtension().getChannel().basicGet(dockerExtension().queueName(), true)).isNull());
        BlockingQueue<JsonNode> messages = listenToQueue();

        // WHEN: Organizer updates PARTSTAT to DECLINED
        String updatedCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:2
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Publicly created meeting with external
            LOCATION:Twake Meeting Room
            DESCRIPTION:This is a publicly created meeting with an external attendee.
            ORGANIZER;CN=Organizer:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=DECLINED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=ACCEPTED;CN=creator:mailto:creator@example.org
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=External Attendee:mailto:{attendeeEmail}
            {xPubliclyCreated}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", externalAttendeeEmail)
            .replace("{xPubliclyCreated}", PUBLIC_AGENDA_METADATA_HEADERS);

        calDavClient.upsertCalendarEvent(organizer, eventUid, updatedCalendarData);

        // THEN: The booker is told their booking was refused...
        assertBookerNotified(messages, "REQUEST");

        // ...while the invited attendee never heard about the booking in the first place.
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> externalAttendeeEmail.equals(message.path("recipientEmail").asText()))
                .as("Unexpected notification email for an attendee of an unaccepted public agenda booking")
                .isEmpty());
    }

    @Test
    protected void shouldNotSendNotificationEmailWhenSingleEventVALARMTriggerIsUpdated() {
        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Bob creates a single event with Alice and an email VALARM
        String initialCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:VALARM update meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Bob invites Alice to verify VALARM-only updates.
            ORGANIZER;CN=Bob:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Alice:mailto:{attendeeEmail}
            BEGIN:VALARM
            TRIGGER:-PT15M
            ACTION:EMAIL
            ATTENDEE:mailto:{organizerEmail}
            SUMMARY:Test alarm
            DESCRIPTION:Event reminder
            END:VALARM
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email());
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);
        awaitAtMost.untilAsserted(() -> assertThat(messages)
            .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
            .hasSize(1));
        messages.clear();

        // WHEN: Bob only updates the VALARM trigger
        String updatedCalendarData = initialCalendarData.replace("TRIGGER:-PT15M", "TRIGGER:-PT30M");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        // THEN: Alice should not receive any notification email
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .as("Unexpected notification email for " + alice.email())
                .isEmpty());
    }

    @Test
    protected void shouldNotSendNotificationEmailWhenRecurringEventVALARMTriggerIsUpdated() {
        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Bob creates a recurring event with Alice and an email VALARM
        String initialCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            RRULE:FREQ=WEEKLY;COUNT=3
            SUMMARY:Recurring VALARM update meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Bob invites Alice to verify recurring VALARM-only updates.
            ORGANIZER;CN=Bob:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Alice:mailto:{attendeeEmail}
            BEGIN:VALARM
            TRIGGER:-PT15M
            ACTION:EMAIL
            ATTENDEE:mailto:{organizerEmail}
            SUMMARY:Test alarm
            DESCRIPTION:Event reminder
            END:VALARM
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email());
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);
        awaitAtMost.untilAsserted(() -> assertThat(messages)
            .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
            .hasSize(1));
        messages.clear();

        // WHEN: Bob only updates the VALARM trigger for the recurring event
        String updatedCalendarData = initialCalendarData.replace("TRIGGER:-PT15M", "TRIGGER:-PT30M");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        // THEN: Alice should not receive any notification email
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .as("Unexpected notification email for " + alice.email())
                .isEmpty());
    }

    @Test
    protected void shouldNotSendNotificationEmailWhenRecurringOccurrenceVALARMTriggerIsUpdated() {
        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Bob creates a recurring event with an overridden occurrence and Alice as attendee
        String initialCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            RRULE:FREQ=WEEKLY;COUNT=3
            SUMMARY:Recurring occurrence VALARM update meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Bob invites Alice to verify occurrence VALARM-only updates.
            ORGANIZER;CN=Bob:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Alice:mailto:{attendeeEmail}
            BEGIN:VALARM
            TRIGGER:-PT15M
            ACTION:EMAIL
            ATTENDEE:mailto:{organizerEmail}
            SUMMARY:Test alarm
            DESCRIPTION:Event reminder
            END:VALARM
            END:VEVENT
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:30250418T100000
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250418T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250418T110000
            SUMMARY:Recurring occurrence VALARM update meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Bob invites Alice to verify occurrence VALARM-only updates.
            ORGANIZER;CN=Bob:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Alice:mailto:{attendeeEmail}
            BEGIN:VALARM
            TRIGGER:-PT15M
            ACTION:EMAIL
            ATTENDEE:mailto:{organizerEmail}
            SUMMARY:Test alarm
            DESCRIPTION:Event reminder
            END:VALARM
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email());
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);
        awaitAtMost.untilAsserted(() -> assertThat(messages)
            .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
            .hasSizeGreaterThan(1));
        messages.clear();

        // WHEN: Bob only updates the VALARM trigger of the overridden occurrence
        String occurrenceValarm = """
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:30250418T100000
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250418T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250418T110000
            SUMMARY:Recurring occurrence VALARM update meeting
            LOCATION:Twake Meeting Room
            DESCRIPTION:Bob invites Alice to verify occurrence VALARM-only updates.
            ORGANIZER;CN=Bob:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Alice:mailto:{attendeeEmail}
            BEGIN:VALARM
            TRIGGER:-PT15M
            ACTION:EMAIL
            ATTENDEE:mailto:{organizerEmail}
            SUMMARY:Test alarm
            DESCRIPTION:Event reminder
            END:VALARM
            """.replace("{organizerEmail}", bob.email())
            .replace("{attendeeEmail}", alice.email());
        String updatedCalendarData = initialCalendarData.replace(occurrenceValarm,
            occurrenceValarm.replace("TRIGGER:-PT15M", "TRIGGER:-PT30M"));
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        // THEN: Alice should not receive any notification email
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .as("Unexpected notification email for " + alice.email())
                .isEmpty());
    }

    @Test
    protected void shouldNotSendNotificationEmailWhenCLASSIsUpdated() {
        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Bob creates a single event with Alice and public visibility
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Visibility update meeting",
            "Twake Meeting Room",
            "Visibility-only update.",
            "30250411T100000",
            "30250411T110000")
            .replace("DESCRIPTION:Visibility-only update.",
                "DESCRIPTION:Visibility-only update.\nCLASS:PUBLIC\nTRANSP:OPAQUE");
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);
        awaitAtMost.untilAsserted(() -> assertThat(messages)
            .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
            .hasSize(1));
        messages.clear();

        // WHEN: Bob only updates the event CLASS
        String updatedCalendarData = initialCalendarData.replace("CLASS:PUBLIC", "CLASS:PRIVATE");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        // THEN: Alice should not receive any notification email
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .as("Unexpected notification email for " + alice.email())
                .isEmpty());
    }

    @Test
    protected void shouldNotSendNotificationEmailWhenTRANSPIsUpdated() {
        String eventUid = UUID.randomUUID().toString();

        // GIVEN: Bob creates a single opaque event with Alice
        String initialCalendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Visibility update meeting",
            "Twake Meeting Room",
            "Visibility-only update.",
            "30250411T100000",
            "30250411T110000")
            .replace("DESCRIPTION:Visibility-only update.",
                "DESCRIPTION:Visibility-only update.\nCLASS:PUBLIC\nTRANSP:OPAQUE");
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(bob, eventUid, initialCalendarData);
        awaitAtMost.untilAsserted(() -> assertThat(messages)
            .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
            .hasSize(1));
        messages.clear();

        // WHEN: Bob only updates the event TRANSP
        String updatedCalendarData = initialCalendarData.replace("TRANSP:OPAQUE", "TRANSP:TRANSPARENT");
        calDavClient.upsertCalendarEvent(bob, eventUid, updatedCalendarData);

        // THEN: Alice should not receive any notification email
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> alice.email().equals(message.path("recipientEmail").asText()))
                .as("Unexpected notification email for " + alice.email())
                .isEmpty());
    }

    @Test
    void shouldReceiveNotificationEmailMessageWhenRecurringOverrideInstanceStartTimeIsUpdated() {
        OpenPaasUser organizer = bob;
        OpenPaasUser attendee = alice;

        String eventUid = UUID.randomUUID().toString();
        String initialCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            RRULE:FREQ=WEEKLY;COUNT=3
            SUMMARY:Recurring sprint planning
            LOCATION:Twake Meeting Room
            DESCRIPTION:Recurring event for sprint planning.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email());

        calDavClient.upsertCalendarEvent(organizer, eventUid, initialCalendarData);
        String attendeeEventId = awaitAtMost.until(() -> calDavClient.findFirstEventId(attendee), Optional::isPresent).get();
        BlockingQueue<JsonNode> messages = listenToQueue();

        String updatedCalendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            RRULE:FREQ=WEEKLY;COUNT=3
            SUMMARY:Recurring sprint planning
            LOCATION:Twake Meeting Room
            DESCRIPTION:Recurring event for sprint planning.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            BEGIN:VEVENT
            UID:{eventUid}
            DTSTAMP:30250411T022032Z
            SEQUENCE:2
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:30250418T100000
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250418T150000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250418T160000
            SUMMARY:Recurring sprint planning
            LOCATION:Twake Meeting Room
            DESCRIPTION:Recurring event for sprint planning.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email());

        calDavClient.upsertCalendarEvent(organizer, eventUid, updatedCalendarData);

        String expectedEventIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            CALSCALE:GREGORIAN
            METHOD:REQUEST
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:2
            RECURRENCE-ID;TZID=Asia/Ho_Chi_Minh:30250418T100000
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250418T150000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250418T160000
            SUMMARY:Recurring sprint planning
            LOCATION:Twake Meeting Room
            DESCRIPTION:Recurring event for sprint planning.
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Benoît TELLIER:mailto:{attendeeEmail}
            END:VEVENT
            END:VCALENDAR
            """.replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email())
            .replace("{eventUid}", eventUid);

        String expectedJsonString = """
            {
              "senderEmail": "{organizerEmail}",
              "recipientEmail": "{attendeeEmail}",
              "method": "REQUEST",
              "event": "${json-unit.any-string}",
              "calendarURI": "{organizerId}",
              "eventPath": "/calendars/{attendeeId}/{attendeeId}/{attendeeEventId}.ics",
              "changes": {
                "dtstart": {
                  "previous": {
                    "isAllDay": false,
                    "date": "3025-04-18 10:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Asia/Ho_Chi_Minh"
                  },
                  "current": {
                    "isAllDay": false,
                    "date": "3025-04-18 15:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Asia/Ho_Chi_Minh"
                  }
                },
                "dtend": {
                  "previous": {
                    "isAllDay": false,
                    "date": "3025-04-18 11:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Asia/Ho_Chi_Minh"
                  },
                  "current": {
                    "isAllDay": false,
                    "date": "3025-04-18 16:00:00.000000",
                    "timezone_type": 3,
                    "timezone": "Asia/Ho_Chi_Minh"
                  }
                }
              }
            }
            """.replace("{organizerEmail}", organizer.email())
            .replace("{attendeeEmail}", attendee.email())
            .replace("{organizerId}", organizer.id())
            .replace("{attendeeId}", attendee.id())
            .replace("{attendeeEventId}", attendeeEventId);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .filteredOn(message -> attendee.email().equals(message.path("recipientEmail").asText()) && message.has("changes"))
                .anySatisfy(message -> {
                    assertThatJson(message.toString())
                        .when(Option.IGNORING_EXTRA_FIELDS)
                        .isEqualTo(expectedJsonString);

                    assertThatCalendar(message.path("event").asText()).isEqualTo(expectedEventIcs);
                }));
    }

    private BlockingQueue<JsonNode> listenToQueue() {
        return AmqpTestHelper.listenToQueue(dockerExtension().getChannel(), dockerExtension().queueName());
    }

    // Bob organizes an event with Alice as attendee; returns the id of Alice's copy once delivered.
    private String inviteAliceToBobEvent(String eventUid) {
        String calendarData = generateCalendarData(
            eventUid,
            bob.email(),
            alice.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);

        return awaitAtMost.until(() -> calDavClient.findFirstEventId(alice), Optional::isPresent).get();
    }

    private void assertNoCounterNotification(BlockingQueue<JsonNode> messages, String recipientEmail) {
        calmlyAwait
            .during(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(messages)
                .filteredOn(message -> "COUNTER".equals(message.path("method").asText()))
                .filteredOn(message -> recipientEmail.equalsIgnoreCase(message.path("recipientEmail").asText()))
                .as("Unexpected COUNTER notification email for %s", recipientEmail)
                .isEmpty());
    }

    private void assertBookerNotified(BlockingQueue<JsonNode> messages, String method) {
        awaitAtMost.untilAsserted(() -> assertThat(messages)
            .filteredOn(message -> BOOKER_EMAIL.equals(message.path("recipientEmail").asText()))
            .as("Missing %s notification email for the booker of the public agenda booking", method)
            .anySatisfy(message -> assertThat(message.path("method").asText()).isEqualTo(method)));
    }

    private void assertPublicAgendaMetadataPreserved(JsonNode message) {
        assertThat(message.path("event").asText())
            .contains("X-PUBLICLY-CREATED")
            .contains("X-PUBLICLY-CREATOR")
            .contains("X-OPENPAAS-BOOKING-LINK");
    }

    private String generateCalendarData(String eventUid, String organizerEmail, String attendeeEmail,
                                        String summary,
                                        String location,
                                        String description,
                                        String dtstart,
                                        String dtend) {
        return generateCalendarData(eventUid, organizerEmail, attendeeEmail, summary, location, description, dtstart, dtend, "NEEDS-ACTION", NOT_COUNTER);
    }

    private String generateCounterCalendarData(String eventUid, String organizerEmail, String attendeeEmail,
                                               String summary,
                                               String location,
                                               String description,
                                               String dtstart,
                                               String dtend) {
        return generateCalendarData(eventUid, organizerEmail, attendeeEmail, summary, location, description, dtstart, dtend, "NEEDS-ACTION", COUNTER);
    }

    private String generateCalendarData(String eventUid, String organizerEmail, String attendeeEmail,
                                        String summary,
                                        String location,
                                        String description,
                                        String dtstart,
                                        String dtend,
                                        String partStat,
                                        boolean isCounter) {
        String calendarData = """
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
            DTSTAMP:30250411T022032Z
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:{dtstart}
            DTEND;TZID=Asia/Ho_Chi_Minh:{dtend}
            SUMMARY:{summary}
            LOCATION:{location}
            DESCRIPTION:{description}
            ORGANIZER;CN=Van Tung TRAN:mailto:{organizerEmail}
            ATTENDEE;PARTSTAT={partStat};CN=Benoît TELLIER:mailto:{attendeeEmail}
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
            .replace("{partStat}", partStat);

        if (isCounter) {
            calendarData = calendarData.replace("BEGIN:VCALENDAR", "BEGIN:VCALENDAR\nMETHOD:COUNTER");
        }
        return calendarData;
    }
}
