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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.apache.commons.lang3.StringUtils;
import org.bson.Document;
import org.bson.types.ObjectId;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.reactivestreams.client.MongoClient;
import com.mongodb.reactivestreams.client.MongoClients;
import com.mongodb.reactivestreams.client.MongoCollection;
import com.mongodb.reactivestreams.client.MongoDatabase;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

public class TwakeCalendarProvisioningService {
    public static final String PASSWORD = "secret";
    public static final String DEFAULT_DOMAIN = "open-paas.org";

    public enum TeamCalendarRole {
        VIEWER("\"dav:read\": true"),
        MEMBER("\"dav:read-write\": true"),
        MANAGER("\"dav:administration\": true");

        private final String davRight;

        TeamCalendarRole(String davRight) {
            this.davRight = davRight;
        }
    }

    private static final TechnicalTokenService technicalTokenService = new TechnicalTokenService.Impl("technicalTokenSecret", Duration.ofSeconds(3600));
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final MongoDatabase database;
    private final HttpClient httpClient;
    private final HttpClient davHttpClient;
    // The shared-calendar flag is constant for this test environment.
    private final Mono<Void> sharedCalendarModuleInitialization = Mono.defer(this::initializeSharedCalendarModule).cache();

    public TwakeCalendarProvisioningService(String mongoUri, String calendarSideServiceUri, String sabreDavUri) {
        MongoClient mongoClient = MongoClients.create(mongoUri);
        database = mongoClient.getDatabase("esn_docker");

        httpClient = HttpClient.create()
            .baseUrl(calendarSideServiceUri);
        davHttpClient = HttpClient.create()
            .baseUrl(sabreDavUri);
    }

    public Document openPaasDomain() {
        return createDomainIfNotExists(DEFAULT_DOMAIN);
    }

    public Document createDomainIfNotExists(String domainName) {
        MongoCollection<Document> domains = database.getCollection("domains");

        Document filter = new Document("name", domainName);

        return Mono.from(domains.find(filter).first())
            .switchIfEmpty(Mono.defer(() -> {
                Document newDomain = new Document("_id", new ObjectId())
                    .append("timestamp", new Document()
                        .append("creation", new Date()))
                    .append("hostnames", List.of())
                    .append("name", domainName)
                    .append("company_name", domainName)
                    .append("administrators", List.of());

                return Mono.from(domains.insertOne(newDomain))
                    .thenReturn(newDomain);
            }))
            .block();
    }

    public Mono<OpenPaasUser> createUser() {
        return createUserWithoutDefaultCalendar()
            .flatMap(this::provisionPersonalDefaultCalendar);
    }

    public Mono<OpenPaasUser> createUserWithoutDefaultCalendar() {
        String usernameLocalPart = "user_" + UUID.randomUUID();
        return createUserInUsersRepository(usernameLocalPart + "@" + DEFAULT_DOMAIN)
            .then(createUserInMongo(usernameLocalPart, DEFAULT_DOMAIN));
    }

    public Mono<OpenPaasUser> createUser(String localPart) {
        return createUserInMongo(localPart, DEFAULT_DOMAIN)
            .flatMap(this::provisionPersonalDefaultCalendar);
    }

    public Mono<OpenPaasUser> createUser(String localPart, String domainName) {
        return createUserInMongo(localPart, domainName)
            .flatMap(this::provisionPersonalDefaultCalendar);
    }

    public Mono<OpenPaaSResource> createResource(String name, String description, OpenPaasUser admin) {
        return createResource(name, description, admin, DEFAULT_DOMAIN);
    }

    public Mono<OpenPaaSResource> createResource(String name, String description, OpenPaasUser admin, String domainName) {
        createDomainIfNotExists(domainName);

        return httpClient.headers(headers -> headers.add(HttpHeaderNames.CONTENT_TYPE, "application/json"))
            .post()
            .uri("/domains/" + domainName + "/resources")
            .send(Mono.just(Unpooled.wrappedBuffer(OBJECT_MAPPER.createObjectNode()
                .put("name", name)
                .put("description", description)
                .put("icon", "home")
                .put("creator", admin.email())
                .set("administrators", OBJECT_MAPPER.createArrayNode()
                    .add(OBJECT_MAPPER.createObjectNode()
                        .put("email", admin.email())))
                .toString().getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> responseContent.asString(StandardCharsets.UTF_8)
                .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                .flatMap(responseBody -> {
                    if (response.status().code() == 201) {
                        String resourceId = StringUtils.substringAfterLast(response.responseHeaders().get(HttpHeaderNames.LOCATION), "/");
                        return getResource(domainName, resourceId);
                    }
                    return Mono.error(new RuntimeException("Failed to create resource through webadmin:"
                        + response.status().code() + " " + responseBody));
                }));
    }

    public Mono<OpenPaaSTeamCalendar> createTeamCalendar(String name, String displayName) {
        return createTeamCalendar(name, displayName, DEFAULT_DOMAIN);
    }

    public Mono<OpenPaaSTeamCalendar> createTeamCalendar(String name, String displayName, String domainName) {
        createDomainIfNotExists(domainName);
        return httpClient.headers(headers -> headers.add(HttpHeaderNames.CONTENT_TYPE, "application/json"))
            .post()
            .uri("/domains/" + domainName + "/team-calendars")
            .send(Mono.just(Unpooled.wrappedBuffer(OBJECT_MAPPER.createObjectNode()
                .put("name", name)
                .put("displayName", displayName)
                .toString().getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> responseContent.asString(StandardCharsets.UTF_8)
                .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                .flatMap(responseBody -> {
                    if (response.status().code() == 201) {
                        return parseTeamCalendar(responseBody);
                    }
                    return Mono.error(new RuntimeException("Failed to create team calendar through webadmin:"
                        + response.status().code() + " " + responseBody));
                }));
    }

    private Mono<OpenPaaSTeamCalendar> parseTeamCalendar(String responseBody) {
        return Mono.fromCallable(() -> OBJECT_MAPPER.readTree(responseBody))
            .map(json -> new OpenPaaSTeamCalendar(
                json.path("id").asText(),
                json.path("name").asText(),
                json.path("displayName").asText(),
                json.path("domainName").asText()));
    }

    public Mono<Void> addTeamCalendarMember(OpenPaaSTeamCalendar teamCalendar, OpenPaasUser user, TeamCalendarRole role) {
        String payload = """
            {
              "share": {
                "set": [
                  {
                    "dav:href": "mailto:%s",
                    %s
                  }
                ],
                "remove": []
              }
            }
            """.formatted(user.email(), role.davRight);

        return httpClient.headers(headers -> headers.add(HttpHeaderNames.CONTENT_TYPE, "application/json")
                .add(HttpHeaderNames.ACCEPT, "application/json, text/plain, */*"))
            .post()
            .uri("/domains/" + teamCalendar.domainName() + "/team-calendars/" + teamCalendar.id() + "/members/invitee")
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 204) {
                    return Mono.empty();
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(responseBody -> Mono.error(new RuntimeException("Failed to add team calendar member through webadmin:"
                        + response.status().code() + " " + responseBody)));
            });
    }

    /**
     * Temporarily provisions a team address book by inserting its {@code team_addressbooks} document,
     * then accessing its home with a technical token to create the address book.
     * TODO: replace this direct provisioning with a call to twake-calendar-side-service's WebAdmin API
     * once a team address book provisioning endpoint is available.
     */
    public Mono<TeamAddressBook> createTeamAddressBook(String displayName, String domainName) {
        ObjectId domainId = createDomainIfNotExists(domainName).getObjectId("_id");
        TeamAddressBook teamAddressBook = new TeamAddressBook(
            new ObjectId().toHexString(), displayName, domainId.toHexString(), domainName);

        return Mono.from(database.getCollection("team_addressbooks").insertOne(new Document("_id", new ObjectId(teamAddressBook.id()))
                .append("displayName", displayName)
                .append("domainId", domainId)))
            .then(firstAccess(teamAddressBook))
            .thenReturn(teamAddressBook);
    }

    /** Removes the {@code team_addressbooks} document, the last step of the deletion of a team address book. */
    public Mono<Void> deleteTeamAddressBookDocument(TeamAddressBook teamAddressBook) {
        return Mono.from(database.getCollection("team_addressbooks")
                .deleteOne(Filters.eq("_id", new ObjectId(teamAddressBook.id()))))
            .then();
    }

    private Mono<Void> firstAccess(TeamAddressBook teamAddressBook) {
        String technicalToken = generateToken(teamAddressBook.domainId());
        return davHttpClient.headers(headers -> headers.add(TestUtil.TWAKE_CALENDAR_TOKEN_HEADER, technicalToken)
                .add(HttpHeaderNames.ACCEPT, "application/json"))
            .get()
            .uri(teamAddressBook.homePath() + ".json?personal=true")
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 200) {
                    return Mono.<Void>empty();
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(responseBody -> Mono.error(new RuntimeException("Failed to create team address book "
                        + teamAddressBook.id() + ": " + response.status().code() + " " + responseBody)));
            });
    }

    private Mono<OpenPaaSResource> getResource(String domainName, String resourceId) {
        return httpClient.headers(headers -> headers.add(HttpHeaderNames.ACCEPT, "application/json"))
            .get()
            .uri("/domains/" + domainName + "/resources/" + resourceId)
            .responseSingle((response, responseContent) -> responseContent.asString(StandardCharsets.UTF_8)
                .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                .flatMap(responseBody -> {
                    if (response.status().code() == 200) {
                        return parseResource(responseBody);
                    }
                    return Mono.error(new RuntimeException("Failed to get resource through webadmin:"
                        + response.status().code() + " " + responseBody));
                }));
    }

    private Mono<OpenPaaSResource> parseResource(String responseBody) {
        return Mono.fromCallable(() -> OBJECT_MAPPER.readTree(responseBody))
            .map(json -> new OpenPaaSResource(
                json.path("id").asText(),
                json.path("name").asText(),
                json.path("description").asText()));
    }

    public String generateToken() {
        return generateToken(openPaasDomain().get("_id").toString());
    }

    public String generateToken(String domainId) {
        return technicalTokenService.generate(domainId)
            .map(TechnicalTokenService.JwtToken::value)
            .block();
    }

    public Mono<Void> createUserInUsersRepository(String username) {
        String requestBody = String.format("{\"password\":\"%s\"}", PASSWORD);
        return httpClient.put()
            .uri("/users/" + username)
            .send(Mono.just(Unpooled.wrappedBuffer(requestBody.getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 204) {
                    return Mono.empty();
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException(errorBody)));
            });
    }

    private Mono<OpenPaasUser> createUserInMongo(String localPart, String domainName) {
        Document domainDoc = createDomainIfNotExists(domainName);
        ObjectId domainId = domainDoc.getObjectId("_id");
        String email = localPart + "@" + domainName;

        // Generate the ID locally so the inserted fixture does not need to be read back.
        Document userToSave = new Document("_id", new ObjectId())
            .append("firstname", "User_" + localPart)
            .append("lastname", "User_" + localPart)
            .append("password", PASSWORD)
            .append("domains", List.of(new Document("domain_id", domainId)))
            .append("accounts", List.of(new Document()
                .append("type", "email")
                .append("emails", List.of(email))));

        return Mono.from(database.getCollection("users").insertOne(userToSave))
            .thenReturn(userToSave)
            .map(OpenPaasUser::fromDocument);
    }

    private Mono<OpenPaasUser> provisionPersonalDefaultCalendar(OpenPaasUser user) {
        return davHttpClient.headers(user::impersonatedBasicAuth)
            .request(HttpMethod.valueOf("PROPFIND"))
            .uri("/calendars/" + user.id())
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 207) {
                    return Mono.just(user);
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(responseBody -> Mono.error(new RuntimeException("Failed to provision personal default calendar for user "
                        + user.email() + ": " + response.status().code() + " " + responseBody)));
            });
    }

    public Mono<Void> enableSharedCalendarModule() {
        return sharedCalendarModuleInitialization;
    }

    private Mono<Void> initializeSharedCalendarModule() {
        ObjectId domainId = openPaasDomain().getObjectId("_id");

        List<Document> newConfigurations = List.of(new Document("name", "features").append("value", new Document("isSharingCalendarEnabled", true)));

        Document newModule = new Document("configurations", newConfigurations)
            .append("name", "linagora.esn.calendar");

        var collection = database.getCollection("configurations");

        return Mono.from(collection.updateOne(
                Filters.and(
                    Filters.eq("domain_id", domainId),
                    Filters.eq("user_id", null),
                    Filters.elemMatch("modules", Filters.eq("name", "linagora.esn.calendar"))),
                Updates.set("modules.$.configurations", newConfigurations)))
            .flatMap(result -> {
                if (result.getMatchedCount() == 0) {
                    return Mono.from(collection.updateOne(
                        Filters.and(
                            Filters.eq("domain_id", domainId),
                            Filters.eq("user_id", null)),
                        Updates.push("modules", newModule),
                        new UpdateOptions().upsert(true)));
                } else {
                    return Mono.empty();
                }
            })
            .then();
    }
}