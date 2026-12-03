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
import static org.apache.http.HttpStatus.SC_OK;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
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
import com.linagora.dav.OpenPaasUser;

import io.restassured.RestAssured;
import net.javacrumbs.jsonunit.core.Option;

public abstract class SearchAMQPMessageContract {

    private final ConditionFactory awaitAtMost = awaitEvery500Millis().atMost(30, TimeUnit.SECONDS);

    private CalDavClient calDavClient;

    public abstract DockerTwakeCalendarExtension dockerExtension();

    @BeforeEach
    void setUp() {
        RestAssured.reset();
        RestAssured.requestSpecification = dockerExtension().davRequestSpecification();
        calDavClient = new CalDavClient(dockerExtension().davHttpClient());
    }

    @Test
    void shouldReceiveMessageFromEventCreatedExchange() throws IOException {
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "calendar:event:created", "");

        OpenPaasUser testUser = dockerExtension().newTestUser();
        OpenPaasUser testUser2 = dockerExtension().newTestUser();

        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(testUser, eventUid, calendarData);

        String expected = """
            {
               "eventPath": "/calendars/{organizerId}/{organizerId}/{eventUid}.ics",
               "event": [
                 "vcalendar",
                 [
                   [
                     "version",
                     {},
                     "text",
                     "2.0"
                   ],
                   [
                     "prodid",
                     {},
                     "text",
                     "${json-unit.any-string}"
                   ]
                 ],
                 [
                   [
                     "vtimezone",
                     [
                       [
                         "tzid",
                         {},
                         "text",
                         "Asia/Ho_Chi_Minh"
                       ]
                     ],
                     [
                       [
                         "standard",
                         [
                           [
                             "tzoffsetfrom",
                             {},
                             "utc-offset",
                             "+07:00"
                           ],
                           [
                             "tzoffsetto",
                             {},
                             "utc-offset",
                             "+07:00"
                           ],
                           [
                             "tzname",
                             {},
                             "text",
                             "ICT"
                           ],
                           [
                             "dtstart",
                             {},
                             "date-time",
                             "1970-01-01T00:00:00"
                           ]
                         ],
                         []
                       ]
                     ]
                   ],
                   [
                     "vevent",
                     [
                       [
                         "uid",
                         {},
                         "text",
                         "{eventUid}"
                       ],
                       [
                         "sequence",
                         {},
                         "integer",
                         1
                       ],
                       [
                         "dtstart",
                         {
                           "tzid": "Asia/Ho_Chi_Minh"
                         },
                         "date-time",
                         "3025-04-11T10:00:00"
                       ],
                       [
                         "dtend",
                         {
                           "tzid": "Asia/Ho_Chi_Minh"
                         },
                         "date-time",
                         "3025-04-11T11:00:00"
                       ],
                       [
                         "summary",
                         {},
                         "text",
                         "Sprint planning #01"
                       ],
                       [
                         "location",
                         {},
                         "text",
                         "Twake Meeting Room"
                       ],
                       [
                         "description",
                         {},
                         "text",
                         "This is a meeting to discuss the sprint planning for the next week."
                       ],
                       [
                         "organizer",
                         {
                           "cn": "Van Tung TRAN"
                         },
                         "cal-address",
                         "mailto:{organizerEmail}"
                       ],
                       [
                         "attendee",
                         {
                           "partstat": "NEEDS-ACTION",
                           "cn": "Benoît TELLIER"
                         },
                         "cal-address",
                         "mailto:{attendeeEmail}"
                       ],
                       [
                         "dtstamp",
                         {},
                         "date-time",
                         "${json-unit.any-string}"
                       ]
                     ],
                     []
                   ]
                 ]
               ],
               "import": false,
               "etag": "${json-unit.any-string}"
            }
            """.replace("{organizerEmail}", testUser.email())
            .replace("{attendeeEmail}", testUser2.email())
            .replace("{organizerId}", testUser.id())
            .replace("{eventUid}", eventUid);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .anySatisfy(message -> assertThatJson(message.toString())
                    .when(Option.IGNORING_EXTRA_FIELDS)
                    .whenIgnoringPaths("etag")
                    .isEqualTo(expected)));
    }

    @Test
    void shouldReceiveMessageFromEventUpdatedExchange() throws IOException {
        dockerExtension().getChannel().queueDeclare(dockerExtension().queueName(), false, true, true, null);
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "calendar:event:updated", "");

        OpenPaasUser testUser = dockerExtension().newTestUser();
        OpenPaasUser testUser2 = dockerExtension().newTestUser();

        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(testUser, eventUid, calendarData);

        String updatedCalendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #02",
            "Twake Meeting Room 2",
            "This is a meeting to discuss the sprint planning for the next 2 weeks.",
            "30250411T150000",
            "30250411T160000");
        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.upsertCalendarEvent(testUser, eventUid, updatedCalendarData);

        String expected = """
            {
              "eventPath": "/calendars/{organizerId}/{organizerId}/{eventUid}.ics",
              "event": [
                "vcalendar",
                [
                  [
                    "version",
                    {},
                    "text",
                    "2.0"
                  ],
                  [
                    "prodid",
                    {},
                    "text",
                    "${json-unit.any-string}"
                  ]
                ],
                [
                  [
                    "vtimezone",
                    [
                      [
                        "tzid",
                        {},
                        "text",
                        "Asia/Ho_Chi_Minh"
                      ]
                    ],
                    [
                      [
                        "standard",
                        [
                          [
                            "tzoffsetfrom",
                            {},
                            "utc-offset",
                            "+07:00"
                          ],
                          [
                            "tzoffsetto",
                            {},
                            "utc-offset",
                            "+07:00"
                          ],
                          [
                            "tzname",
                            {},
                            "text",
                            "ICT"
                          ],
                          [
                            "dtstart",
                            {},
                            "date-time",
                            "1970-01-01T00:00:00"
                          ]
                        ],
                        []
                      ]
                    ]
                  ],
                  [
                    "vevent",
                    [
                      [
                        "uid",
                        {},
                        "text",
                        "{eventUid}"
                      ],
                      [
                        "sequence",
                        {},
                        "integer",
                        1
                      ],
                      [
                        "dtstart",
                        {
                          "tzid": "Asia/Ho_Chi_Minh"
                        },
                        "date-time",
                        "3025-04-11T15:00:00"
                      ],
                      [
                        "dtend",
                        {
                          "tzid": "Asia/Ho_Chi_Minh"
                        },
                        "date-time",
                        "3025-04-11T16:00:00"
                      ],
                      [
                        "summary",
                        {},
                        "text",
                        "Sprint planning #02"
                      ],
                      [
                        "location",
                        {},
                        "text",
                        "Twake Meeting Room 2"
                      ],
                      [
                        "description",
                        {},
                        "text",
                        "This is a meeting to discuss the sprint planning for the next 2 weeks."
                      ],
                      [
                        "organizer",
                        {
                          "cn": "Van Tung TRAN"
                        },
                        "cal-address",
                        "mailto:{organizerEmail}"
                      ],
                      [
                        "attendee",
                        {
                          "partstat": "NEEDS-ACTION",
                          "cn": "Benoît TELLIER"
                        },
                        "cal-address",
                        "mailto:{attendeeEmail}"
                      ],
                      [
                        "dtstamp",
                        {},
                        "date-time",
                        "${json-unit.any-string}"
                      ]
                    ],
                    []
                  ]
                ]
              ],
              "import": false,
              "old_event": [
                "vcalendar",
                [
                  [
                    "version",
                    {},
                    "text",
                    "2.0"
                  ],
                  [
                    "prodid",
                    {},
                    "text",
                    "${json-unit.any-string}"
                  ]
                ],
                [
                  [
                    "vtimezone",
                    [
                      [
                        "tzid",
                        {},
                        "text",
                        "Asia/Ho_Chi_Minh"
                      ]
                    ],
                    [
                      [
                        "standard",
                        [
                          [
                            "tzoffsetfrom",
                            {},
                            "utc-offset",
                            "+07:00"
                          ],
                          [
                            "tzoffsetto",
                            {},
                            "utc-offset",
                            "+07:00"
                          ],
                          [
                            "tzname",
                            {},
                            "text",
                            "ICT"
                          ],
                          [
                            "dtstart",
                            {},
                            "date-time",
                            "1970-01-01T00:00:00"
                          ]
                        ],
                        []
                      ]
                    ]
                  ],
                  [
                    "vevent",
                    [
                      [
                        "uid",
                        {},
                        "text",
                        "{eventUid}"
                      ],
                      [
                        "sequence",
                        {},
                        "integer",
                        1
                      ],
                      [
                        "dtstart",
                        {
                          "tzid": "Asia/Ho_Chi_Minh"
                        },
                        "date-time",
                        "3025-04-11T10:00:00"
                      ],
                      [
                        "dtend",
                        {
                          "tzid": "Asia/Ho_Chi_Minh"
                        },
                        "date-time",
                        "3025-04-11T11:00:00"
                      ],
                      [
                        "summary",
                        {},
                        "text",
                        "Sprint planning #01"
                      ],
                      [
                        "location",
                        {},
                        "text",
                        "Twake Meeting Room"
                      ],
                      [
                        "description",
                        {},
                        "text",
                        "This is a meeting to discuss the sprint planning for the next week."
                      ],
                      [
                        "organizer",
                        {
                          "cn": "Van Tung TRAN"
                        },
                        "cal-address",
                        "mailto:{organizerEmail}"
                      ],
                      [
                        "attendee",
                        {
                          "partstat": "NEEDS-ACTION",
                          "cn": "Benoît TELLIER",
                          "schedule-status": "${json-unit.ignore}"
                        },
                        "cal-address",
                        "mailto:{attendeeEmail}"
                      ],
                      [
                        "dtstamp",
                        {},
                        "date-time",
                        "${json-unit.any-string}"
                      ]
                    ],
                    []
                  ]
                ]
              ],
              "etag": "${json-unit.any-string}"
            }
            """.replace("{organizerEmail}", testUser.email())
            .replace("{attendeeEmail}", testUser2.email())
            .replace("{organizerId}", testUser.id())
            .replace("{eventUid}", eventUid);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .anySatisfy(message -> assertThatJson(message.toString())
                    .when(Option.IGNORING_EXTRA_FIELDS)
                    .whenIgnoringPaths("etag")
                    .isEqualTo(expected)));
    }

    @Test
    void shouldReceiveMessageFromEventDeletedExchange() throws IOException {
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "calendar:event:deleted", "");

        OpenPaasUser testUser = dockerExtension().newTestUser();
        OpenPaasUser testUser2 = dockerExtension().newTestUser();

        String eventUid = UUID.randomUUID().toString();
        String calendarData = generateCalendarData(
            eventUid,
            testUser.email(),
            testUser2.email(),
            "Sprint planning #01",
            "Twake Meeting Room",
            "This is a meeting to discuss the sprint planning for the next week.",
            "30250411T100000",
            "30250411T110000");
        calDavClient.upsertCalendarEvent(testUser, eventUid, calendarData);

        BlockingQueue<JsonNode> messages = listenToQueue();
        calDavClient.deleteCalendarEvent(testUser, eventUid);

        String expected = """
            {
              "eventPath": "/calendars/{organizerId}/{organizerId}/{eventUid}.ics",
              "event": [
                "vcalendar",
                [
                  [
                    "version",
                    {},
                    "text",
                    "2.0"
                  ],
                  [
                    "prodid",
                    {},
                    "text",
                    "${json-unit.any-string}"
                  ]
                ],
                [
                  [
                    "vtimezone",
                    [
                      [
                        "tzid",
                        {},
                        "text",
                        "Asia/Ho_Chi_Minh"
                      ]
                    ],
                    [
                      [
                        "standard",
                        [
                          [
                            "tzoffsetfrom",
                            {},
                            "utc-offset",
                            "+07:00"
                          ],
                          [
                            "tzoffsetto",
                            {},
                            "utc-offset",
                            "+07:00"
                          ],
                          [
                            "tzname",
                            {},
                            "text",
                            "ICT"
                          ],
                          [
                            "dtstart",
                            {},
                            "date-time",
                            "1970-01-01T00:00:00"
                          ]
                        ],
                        []
                      ]
                    ]
                  ],
                  [
                    "vevent",
                    [
                      [
                        "uid",
                        {},
                        "text",
                        "{eventUid}"
                      ],
                      [
                        "sequence",
                        {},
                        "integer",
                        1
                      ],
                      [
                        "dtstart",
                        {
                          "tzid": "Asia/Ho_Chi_Minh"
                        },
                        "date-time",
                        "3025-04-11T10:00:00"
                      ],
                      [
                        "dtend",
                        {
                          "tzid": "Asia/Ho_Chi_Minh"
                        },
                        "date-time",
                        "3025-04-11T11:00:00"
                      ],
                      [
                        "summary",
                        {},
                        "text",
                        "Sprint planning #01"
                      ],
                      [
                        "location",
                        {},
                        "text",
                        "Twake Meeting Room"
                      ],
                      [
                        "description",
                        {},
                        "text",
                        "This is a meeting to discuss the sprint planning for the next week."
                      ],
                      [
                        "organizer",
                        {
                          "cn": "Van Tung TRAN"
                        },
                        "cal-address",
                        "mailto:{organizerEmail}"
                      ],
                      [
                        "attendee",
                        {
                          "partstat": "NEEDS-ACTION",
                          "cn": "Benoît TELLIER",
                          "schedule-status": "${json-unit.ignore}"
                        },
                        "cal-address",
                        "mailto:{attendeeEmail}"
                      ],
                      [
                        "dtstamp",
                        {},
                        "date-time",
                        "${json-unit.any-string}"
                      ]
                    ],
                    []
                  ]
                ]
              ],
              "import": false
            }
            """.replace("{organizerEmail}", testUser.email())
            .replace("{attendeeEmail}", testUser2.email())
            .replace("{organizerId}", testUser.id())
            .replace("{eventUid}", eventUid);

        awaitAtMost.untilAsserted(() ->
            assertThat(messages)
                .anySatisfy(message -> assertThatJson(message.toString())
                    .when(Option.IGNORING_EXTRA_FIELDS)
                    .isEqualTo(expected)));
    }

    private BlockingQueue<JsonNode> listenToQueue() {
        return AmqpTestHelper.listenToQueue(dockerExtension().getChannel(), dockerExtension().queueName());
    }

    private BlockingQueue<JsonNode> listenToFreshQueue(String queuePrefix, String exchange) throws IOException {
        String queueName = queuePrefix + UUID.randomUUID();
        dockerExtension().getChannel().queueDeclare(queueName, false, true, true, null);
        dockerExtension().getChannel().queueBind(queueName, exchange, "");
        return AmqpTestHelper.listenToQueue(dockerExtension().getChannel(), queueName);
    }

    private String generateCalendarData(String eventUid, String organizerEmail, String attendeeEmail,
                                        String summary,
                                        String location,
                                        String description,
                                        String dtstart,
                                        String dtend) {

        return """
            BEGIN:VCALENDAR
            VERSION:2.0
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
            END:VEVENT
            END:VCALENDAR
            """.replace("{eventUid}", eventUid)
            .replace("{organizerEmail}", organizerEmail)
            .replace("{attendeeEmail}", attendeeEmail)
            .replace("{summary}", summary)
            .replace("{location}", location)
            .replace("{description}", description)
            .replace("{dtstart}", dtstart)
            .replace("{dtend}", dtend);
    }

    @ParameterizedTest
    @ValueSource(strings = {"event-", "../external/meeting-"})
    protected void itipRequestShouldPublishStoredEventPathInDefaultCalendar(String uidPrefix) throws Exception {
        // Given Cedric sends Bob an invitation whose UID may contain slashes.
        OpenPaasUser bob = dockerExtension().newTestUser();
        OpenPaasUser cedric = dockerExtension().newTestUser();
        String uid = uidPrefix + UUID.randomUUID();
        BlockingQueue<JsonNode> messages = listenToFreshQueue("itip-stored-path-", "calendar:event:request");

        // When the invitation is delivered to Bob's default calendar.
        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()),
            invitationRequest(uid, cedric, bob, "NEEDS-ACTION")).block();

        // Then the realtime notification points to the actual stored event and contains its contents.
        String expectedPrefix = "/calendars/" + bob.id() + "/" + bob.id() + "/";
        awaitAtMost.untilAsserted(() -> assertThat(messages).singleElement().satisfies(message -> {
            String eventPath = message.path("eventPath").asText();
            String rawEvent = message.path("rawEvent").asText();
            assertThat(eventPath).startsWith(expectedPrefix).endsWith(".ics");
            assertThat(rawEvent).contains("UID:" + uid);
            String stored = given()
                .header("Authorization", bob.impersonatedBasicAuth())
            .when()
                .get(eventPath)
            .then()
                .statusCode(SC_OK)
                .extract().asString();
            assertThatCalendar(rawEvent).isEqualTo(stored);
        }));
    }

    @Test
    protected void itipRequestShouldNotPublishAnEventThatWasNotStored() throws Exception {
        // Given an invitation update for Bob who already declined and has no local copy.
        OpenPaasUser bob = dockerExtension().newTestUser();
        OpenPaasUser cedric = dockerExtension().newTestUser();
        String uid = UUID.randomUUID().toString();
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "calendar:event:request", "");
        dockerExtension().getChannel().queueBind(dockerExtension().queueName(), "calendar:event:created", "");
        BlockingQueue<JsonNode> messages = listenToQueue();

        // When delivery processes the update without recreating the declined event.
        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()),
            invitationRequest(uid, cedric, bob, "DECLINED")).block();

        // Then no notification announces an event path that does not exist.
        assertThat(calDavClient.findFirstEventId(bob)).isEmpty();
        awaitAtMost.during(1, TimeUnit.SECONDS).untilAsserted(() -> assertThat(messages).isEmpty());
    }

    private String invitationRequest(String uid, OpenPaasUser organizer, OpenPaasUser attendee, String partStat) {
        String ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Twake Calendar//Integration tests//EN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:{uid}
            DTSTAMP:20350101T080000Z
            DTSTART:20350105T090000Z
            DTEND:20350105T100000Z
            SUMMARY:Meeting invitation
            ORGANIZER:mailto:{organizer}
            ATTENDEE;PARTSTAT={partStat}:mailto:{attendee}
            END:VEVENT
            END:VCALENDAR
            """.replace("{uid}", uid)
            .replace("{organizer}", organizer.email())
            .replace("{attendee}", attendee.email())
            .replace("{partStat}", partStat);
        return ITIPJsonBodyRequest.builder()
            .ical(ics)
            .sender(organizer.email())
            .recipient(attendee.email())
            .uid(uid)
            .method("REQUEST")
            .buildJson();
    }

    @Test
    protected void itipCancelShouldPublishDeletedMessage() throws Exception {
        OpenPaasUser bob = dockerExtension().newTestUser();
        OpenPaasUser cedric = dockerExtension().newTestUser();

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
            SUMMARY:Meeting from Cedric
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String bobCalendarUri = "/calendars/" + bob.id();
        String requestBody = ITIPJsonBodyRequest.builder()
            .ical(requestIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), requestBody).block();

        String deletedQueue = "test-itip-deleted-" + UUID.randomUUID();
        dockerExtension().getChannel().queueDeclare(deletedQueue, false, true, true, null);
        dockerExtension().getChannel().queueBind(deletedQueue, "calendar:event:deleted", "");
        BlockingQueue<JsonNode> deletedMessages = AmqpTestHelper.listenToQueue(dockerExtension().getChannel(), deletedQueue);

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
            SUMMARY:Meeting from Cedric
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
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), cancelBody).block();

        awaitAtMost.untilAsserted(() -> assertThat(deletedMessages).hasSize(1));
    }

    @Test
    protected void itipCancelShouldPublishSamePayloadToCancelAndDeleted() throws Exception {
        OpenPaasUser bob = dockerExtension().newTestUser();
        OpenPaasUser cedric = dockerExtension().newTestUser();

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
            SUMMARY:Meeting from Cedric
            ORGANIZER;CN=Cedric:mailto:%s
            ATTENDEE;CN=Bob;PARTSTAT=NEEDS-ACTION:mailto:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, cedric.email(), bob.email());

        String bobCalendarUri = "/calendars/" + bob.id();
        String requestBody = ITIPJsonBodyRequest.builder()
            .ical(requestIcs)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), requestBody).block();

        // Sabre 4.7 emits both exchanges for the same delete intent from the search indexer perspective.
        // This test keeps that behavior visible for the request/cancel investigation.
        BlockingQueue<JsonNode> cancelMessages = listenToFreshQueue("test-itip-cancel-", "calendar:event:cancel");
        BlockingQueue<JsonNode> deletedMessages = listenToFreshQueue("test-itip-deleted-", "calendar:event:deleted");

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
            SUMMARY:Meeting from Cedric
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
        calDavClient.sendITIPRequest(bob, URI.create(bobCalendarUri), cancelBody).block();

        awaitAtMost.untilAsserted(() -> {
            assertThat(cancelMessages).hasSize(1);
            assertThat(deletedMessages).hasSize(1);
        });

        assertThat(cancelMessages.peek()).isEqualTo(deletedMessages.peek());
    }

    @Test
    protected void itipRequestShouldPublishUpdatedMessage() throws Exception {
        OpenPaasUser bob = dockerExtension().newTestUser();
        OpenPaasUser cedric = dockerExtension().newTestUser();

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

        String updatedQueue = "test-itip-updated-inbox-" + UUID.randomUUID();
        dockerExtension().getChannel().queueDeclare(updatedQueue, false, true, true, null);
        dockerExtension().getChannel().queueBind(updatedQueue, "calendar:event:updated", "");
        BlockingQueue<JsonNode> updatedMessages = AmqpTestHelper.listenToQueue(dockerExtension().getChannel(), updatedQueue);

        String body = ITIPJsonBodyRequest.builder()
            .ical(ics)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()), body).block();

        awaitAtMost.untilAsserted(() -> assertThat(updatedMessages).hasSize(1));
    }

    @Test
    protected void itipRequestShouldPublishSamePayloadToRequestAndUpdated() throws Exception {
        OpenPaasUser bob = dockerExtension().newTestUser();
        OpenPaasUser cedric = dockerExtension().newTestUser();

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

        // Sabre 4.7 emits both exchanges for the same index intent from the search indexer perspective.
        // This test keeps that behavior visible for the request/cancel investigation.
        BlockingQueue<JsonNode> requestMessages = listenToFreshQueue("test-itip-request-", "calendar:event:request");
        BlockingQueue<JsonNode> updatedMessages = listenToFreshQueue("test-itip-updated-", "calendar:event:updated");

        String body = ITIPJsonBodyRequest.builder()
            .ical(ics)
            .sender(cedric.email())
            .recipient(bob.email())
            .uid(eventUid)
            .method("REQUEST")
            .buildJson();

        calDavClient.sendITIPRequest(bob, URI.create("/calendars/" + bob.id()), body).block();

        awaitAtMost.untilAsserted(() -> {
            assertThat(requestMessages).hasSize(1);
            assertThat(updatedMessages).hasSize(1);
        });

        assertThat(requestMessages.peek()).isEqualTo(updatedMessages.peek());
    }

    @Test
    protected void shouldNotPublishEventRequestWhenOrganizerSelfInvitedWithoutMailto() throws Exception {
        // GIVEN
        // Bind a fresh queue listening to calendar:event:request
        String testQueue = "test-no-mailto-" + UUID.randomUUID();
        dockerExtension().getChannel().queueDeclare(testQueue, false, true, true, null);
        dockerExtension().getChannel().queueBind(testQueue, "calendar:event:request", "");

        OpenPaasUser bob = dockerExtension().newTestUser();

        String eventUid = UUID.randomUUID().toString();

        // Calendar event missing `mailto:` in ATTENDEE
        String calendarData = """
            BEGIN:VCALENDAR
            VERSION:2.0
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
            UID:%s
            SEQUENCE:1
            DTSTART;TZID=Asia/Ho_Chi_Minh:30250411T100000
            DTEND;TZID=Asia/Ho_Chi_Minh:30250411T110000
            SUMMARY:Self invite without mailto
            ORGANIZER;CN=Bob Smith:mailto:%s
            ATTENDEE;PARTSTAT=ACCEPTED;RSVP=FALSE;ROLE=CHAIR;CUTYPE=INDIVIDUAL:%s
            END:VEVENT
            END:VCALENDAR
            """.formatted(eventUid, bob.email(), bob.email());

        // WHEN Bob creates the event
        calDavClient.upsertCalendarEvent(bob, eventUid, calendarData);

        // THEN: There should be NO message published to calendar:event:request
        awaitAtMost.during(1, TimeUnit.SECONDS).untilAsserted(() ->
            assertThat(dockerExtension().getChannel().messageCount(testQueue))
                .as("No AMQP message must be published for self-invite when ATTENDEE lacks mailto")
                .isZero());
    }
}
