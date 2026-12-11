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

import static com.linagora.dav.TestUtil.TWAKE_CALENDAR_TOKEN_HEADER;
import static io.restassured.RestAssured.given;
import static org.apache.http.HttpStatus.SC_OK;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpStatus;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.Streams;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.ByteBufMono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientResponse;

public class CardDavClient {

    public enum DelegationRight {
        READ(2),
        READ_WRITE(3),
        ADMIN(5);

        private final int value;

        DelegationRight(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }
    }

    public enum PublicRight {
        READ("{DAV:}read"),
        READ_WRITE("{DAV:}write");

        private final String value;

        PublicRight(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }
    }

    private static final String CONTENT_TYPE_VCARD = "application/vcard+json";
    private static final String ACCEPT_VCARD_JSON = "application/json, text/plain, */*";
    private static final String ADDRESS_BOOK_PATH = "/addressbooks/%s/%s/%s.vcf";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final HttpClient client;

    public CardDavClient(HttpClient client) {
        this.client = client;
    }

    public void upsertContact(OpenPaasUser openPaasUser, String addressBook, String vcardUid, byte[] vcardPayload) {
        upsertContact(openPaasUser, openPaasUser.id(), addressBook, vcardUid, vcardPayload);
    }

    public void upsertContact(OpenPaasUser openPaasUser, String baseId, String addressBook, String vcardUid, byte[] vcardPayload) {
        client.headers(headers -> openPaasUser.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_VCARD)
                .add(HttpHeaderNames.ACCEPT, ACCEPT_VCARD_JSON))
            .put()
            .uri(String.format(ADDRESS_BOOK_PATH, baseId, addressBook, vcardUid))
            .send(Mono.just(Unpooled.wrappedBuffer(vcardPayload)))
            .responseSingle((response, byteBufMono) ->
                handleContactUpsertResponse(response, byteBufMono, openPaasUser, addressBook, vcardUid))
            .block();
    }

    public void deleteContact(OpenPaasUser openPaasUser, String addressBookId, String vcardUid) {
        deleteContact(openPaasUser, openPaasUser.id(), addressBookId, vcardUid);
    }

    public void deleteContact(OpenPaasUser openPaasUser, String baseId, String addressBookId, String vcardUid) {
        String uri = String.format("/addressbooks/%s/%s/%s.vcf", baseId, addressBookId, vcardUid);
        client.headers(headers -> openPaasUser.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.ACCEPT, "application/vcard+json"))
            .delete()
            .uri(uri)
            .responseSingle((response, buf) -> {
                if (response.status().code() == 204) {
                    return Mono.empty();
                }
                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException(
                        "Unexpected status code: %d when deleting contact %s in address book %s for user %s\n%s"
                            .formatted(response.status().code(), vcardUid, addressBookId, openPaasUser.id(), errorBody))));
            }).block();
    }

    public String getContacts(OpenPaasUser openPaasUser, String baseId, String addressBookId) {
        String uri = String.format("/addressbooks/%s/%s?limit=100&offset=0&sort=fn",
            baseId, addressBookId);
        return client.headers(headers -> openPaasUser.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=UTF-8")
                .add(HttpHeaderNames.ACCEPT, "application/json, text/plain, */*"))
            .get()
            .uri(uri)
            .responseSingle((response, buf) -> {
                if (response.status().code() == 200) {
                    return buf.asString(StandardCharsets.UTF_8);
                }
                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException(
                        "Unexpected status code: %d when fetching contacts in address book %s for user %s\n%s"
                            .formatted(response.status().code(), addressBookId, openPaasUser.id(), errorBody))));
            }).block();
    }

    public String getContactsXML(OpenPaasUser openPaasUser, String baseId, String addressBookId) {
        String payload = """
            <?xml version="1.0" encoding="utf-8" ?>
            <C:addressbook-query xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:carddav">
              <D:prop>
                <D:getetag/>
                <C:address-data/>
              </D:prop>
            </C:addressbook-query>
            """;
        return getContactsXML(openPaasUser, baseId, addressBookId, payload);
    }

    public String getContactsXML(OpenPaasUser openPaasUser, String baseId, String addressBookId, String payload) {
        String uri = String.format("/addressbooks/%s/%s",
            baseId, addressBookId);
        return client.headers(headers -> openPaasUser.impersonatedBasicAuth(headers)
                .add("Depth", 1))
            .request(HttpMethod.valueOf("REPORT"))
            .uri(uri)
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, buf) -> {
                if (response.status().code() == 207) {
                    return buf.asString(StandardCharsets.UTF_8);
                }
                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException(
                        "Unexpected status code: %d when fetching contacts in address book %s for user %s\n%s"
                            .formatted(response.status().code(), addressBookId, openPaasUser.id(), errorBody))));
            }).block();
    }

    public String getAddressBooks(OpenPaasUser openPaaSUser) {
        String uri = AddressBookURL.URL_PATH_PREFIX + "/" + openPaaSUser.id()
            + "?personal=true&contactsCount=true&inviteStatus=2&shared=true&subscribed=true";
        return client.headers(headers -> openPaaSUser.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.ACCEPT, ACCEPT_VCARD_JSON))
            .request(HttpMethod.GET)
            .uri(uri)
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == HttpStatus.SC_OK) {
                    return responseContent.asString(StandardCharsets.UTF_8);
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException("""
                        Unexpected status code: %d when getting address books of user '%s'
                        %s
                        """.formatted(response.status().code(), openPaaSUser.id(), errorBody))));
            }).block();
    }

    public Flux<AddressBookURL> findUserAddressBooks(OpenPaasUser openPaaSUser) {
        String uri = AddressBookURL.URL_PATH_PREFIX + "/" + openPaaSUser.id()
            + "?personal=true&contactsCount=true&inviteStatus=2&shared=true&&subscribed=true";
        return client.headers(headers -> openPaaSUser.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.ACCEPT, "application/vcard+json"))
            .request(HttpMethod.GET)
            .uri(uri)
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == HttpStatus.SC_OK) {
                    return responseContent.asString(StandardCharsets.UTF_8).map(this::extractURLsFromResponse);
                } else {
                    return responseContent.asString(StandardCharsets.UTF_8)
                        .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                        .flatMap(errorBody -> Mono.error(new RuntimeException("""
                            Unexpected status code: %d when finding user address books for user '%s'
                            %s
                            """.formatted(response.status().code(), openPaaSUser.id(), errorBody))));
                }
            }).flatMapMany(Flux::fromIterable);
    }

    public Optional<AddressBookURL> findSubscribedAddressBook(OpenPaasUser user, String sourceUserId, String sourceAddressBookId) {
        String source = new AddressBookURL(sourceUserId, sourceAddressBookId).asUri() + ".json";
        JsonNode response = given()
            .header("Authorization", user.impersonatedBasicAuth())
            .queryParam("inviteStatus", 2)
            .queryParam("personal", true)
            .queryParam("shared", true)
            .queryParam("subscribed", true)
        .when()
            .get("/addressbooks/" + user.id())
        .then()
            .statusCode(SC_OK)
            .extract().as(JsonNode.class);

        List<AddressBookURL> subscriptions = Streams.stream(response.path("_embedded").path("dav:addressbook").elements())
            .filter(book -> source.equals(book.path("openpaas:source").asText()))
            .map(book -> parseHref(book.path("_links").path("self").path("href").asText()))
            .toList();
        if (subscriptions.size() > 1) {
            throw new IllegalStateException("Expected at most one subscribed address book for source %s and user %s, but found %d"
                .formatted(source, user.email(), subscriptions.size()));
        }
        return subscriptions.stream().findFirst();
    }

    public String getAddressBookName(OpenPaasUser user, AddressBookURL addressBook) {
        String selfHref = addressBook.asUri() + ".json";
        JsonNode response = given()
            .header("Authorization", user.impersonatedBasicAuth())
            .queryParam("personal", true)
            .queryParam("shared", true)
            .queryParam("subscribed", true)
        .when()
            .get("/addressbooks/" + user.id())
        .then()
            .statusCode(SC_OK)
            .extract().as(JsonNode.class);

        return Streams.stream(response.path("_embedded").path("dav:addressbook").elements())
            .filter(book -> selfHref.equals(book.path("_links").path("self").path("href").asText()))
            .map(book -> book.path("dav:name").asText())
            .findAny()
            .orElseThrow(() -> new IllegalStateException("Address book %s not found for user %s".formatted(selfHref, user.email())));
    }

    public void createAddressBook(OpenPaasUser user, String addressBook) {
        createAddressBook(user, UUID.randomUUID().toString(), addressBook);
    }

    public void createAddressBook(OpenPaasUser user, String addressBookId, String addressBook) {
        String payload = """
            {
                "id": "{id}",
                "dav:name": "{addressBook}",
                "dav:acl": [
                    "dav:read",
                    "dav:write"
                ],
                "type": "user"
            }
            """.replace("{id}", addressBookId)
            .replace("{addressBook}", addressBook);

        client.headers(headers -> user.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=UTF-8")
                .add(HttpHeaderNames.ACCEPT, "application/json, text/plain, */*"))
            .request(HttpMethod.POST)
            .uri("/addressbooks/" + user.id())
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 201) {
                    return Mono.empty();
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException("""
                        Unexpected status code: %d when creating address book '%s'
                        %s
                        """.formatted(response.status().code(), addressBook, errorBody))));
            }).block();
    }

    public void renameAddressBook(OpenPaasUser user, String baseId, String addressBookId, String newName) {
        String payload = """
            {
                "dav:name": "{newName}"
            }
            """.replace("{newName}", newName);

        updateAddressBookProperties(user, baseId, addressBookId, payload, "renaming");
    }

    /**
     * @param state {@code enabled} or {@code disabled}, only applies to group address books
     */
    public void updateAddressBookState(OpenPaasUser user, String baseId, String addressBookId, String state) {
        String payload = """
            {
                "state": "{state}"
            }
            """.replace("{state}", state);

        updateAddressBookProperties(user, baseId, addressBookId, payload, "updating the state of");
    }

    private void updateAddressBookProperties(OpenPaasUser user, String baseId, String addressBookId, String payload, String action) {
        client.headers(headers -> user.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=UTF-8")
                .add(HttpHeaderNames.ACCEPT, "application/json, text/plain, */*"))
            .request(HttpMethod.valueOf("PROPPATCH"))
            .uri("/addressbooks/" + baseId + "/" + addressBookId)
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 204) {
                    return Mono.empty();
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException("""
                        Unexpected status code: %d when %s address book '%s' of base '%s'
                        %s
                        """.formatted(response.status().code(), action, addressBookId, baseId, errorBody))));
            }).block();
    }

    public void deleteAddressBook(OpenPaasUser openPaasUser, String addressBookId) {
        deleteAddressBook(openPaasUser, openPaasUser.id(), addressBookId);
    }

    public void deleteAddressBook(OpenPaasUser openPaasUser, String baseId, String addressBookId) {
        String uri = String.format("/addressbooks/%s/%s", baseId, addressBookId);
        client.headers(headers -> openPaasUser.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.ACCEPT, "application/vcard+json"))
            .delete()
            .uri(uri)
            .responseSingle((response, buf) -> {
                if (response.status().code() == 204) {
                    return Mono.empty();
                }
                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException(
                        "Unexpected status code: %d when deleting address book %s for user %s\n%s"
                            .formatted(response.status().code(), addressBookId, openPaasUser.id(), errorBody))));
            }).block();
    }

    public void deleteAddressBook(String baseId, String addressBookId, String technicalToken) {
        String uri = String.format("/addressbooks/%s/%s", baseId, addressBookId);
        client.headers(headers -> headers.add(TWAKE_CALENDAR_TOKEN_HEADER, technicalToken)
                .add(HttpHeaderNames.ACCEPT, "application/vcard+json"))
            .delete()
            .uri(uri)
            .responseSingle((response, buf) -> {
                if (response.status().code() == 204 || response.status().code() == 404) {
                    return Mono.empty();
                }
                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException(
                        "Unexpected status code: %d when deleting address book %s with baseId %s\n%s"
                            .formatted(response.status().code(), addressBookId, baseId, errorBody))));
            }).block();
    }

    public void grantDelegation(OpenPaasUser user, String addressBookId, OpenPaasUser delegatedUser, DelegationRight right) {
        grantDelegation(user, user.id(), addressBookId, delegatedUser, right);
    }

    public void grantDelegation(OpenPaasUser user, String baseId, String addressBookId, OpenPaasUser delegatedUser, DelegationRight right) {
        String uri = "/addressbooks/" + baseId + "/" + addressBookId;

        String payload = """
            {
                "dav:share-resource": {
                    "dav:sharee": [
                        {
                            "dav:href": "mailto:{email}",
                            "dav:share-access": {right}
                        },
                        {
                            "dav:href": "principals/users/{userId}",
                            "dav:share-access": 1
                        }
                    ]
                }
            }
            """.replace("{userId}", user.id())
            .replace("{email}", delegatedUser.email())
            .replace("{right}", String.valueOf(right.getValue()));

        sendDelegationRequest(user, uri, payload);
    }

    public void revokeDelegation(OpenPaasUser user, String addressBookId, OpenPaasUser delegatedUser) {
        String uri = "/addressbooks/" + user.id() + "/" + addressBookId;

        String payload = """
            {
                "dav:share-resource": {
                    "dav:sharee": [
                        {
                            "dav:href": "mailto:{email}",
                            "dav:share-access": 4
                        },
                        {
                            "dav:href": "principals/users/{userId}",
                            "dav:share-access": 1
                        }
                    ]
                }
            }
            """.replace("{userId}", user.id())
            .replace("{email}", delegatedUser.email());

        sendDelegationRequest(user, uri, payload);
    }

    public void grantDomainBookDelegation(OpenPaasUser user, String baseId, String addressBookId, OpenPaasUser delegatedUser, DelegationRight right) {
        String uri = "/addressbooks/" + baseId + "/" + addressBookId;

        String payload = """
            {
                "dav:share-resource": {
                    "dav:sharee": [
                        {
                            "dav:href": "mailto:{email}",
                            "dav:share-access": {right}
                        }
                    ]
                }
            }
            """.replace("{email}", delegatedUser.email())
            .replace("{right}", String.valueOf(right.getValue()));

        sendDelegationRequest(user, uri, payload);
    }

    public void setPublicRight(OpenPaasUser user, String baseId, String addressBookId, PublicRight right) {
        String uri = "/addressbooks/" + baseId + "/" + addressBookId;

        String payload = """
            {
                "dav:publish-addressbook": {
                    "privilege": "{publicRight}"
                }
            }
            """.replace("{publicRight}", right.getValue());

        sendPublicRightRequest(user, uri, payload);
    }

    public void setHiddenPublicRight(OpenPaasUser user, String baseId, String addressBookId) {
        String uri = "/addressbooks/" + baseId + "/" + addressBookId;

        String payload = """
            {
                "dav:unpublish-addressbook": true
            }
            """;

        sendPublicRightRequest(user, uri, payload);
    }

    public void setDomainAddressBookPublicRightReadWrite(OpenPaasUser user, String baseId, String addressBookId) {
        String payload = """
            {
                "dav:group-addressbook": {
                    "privileges": [
                        "{DAV:}write"
                    ]
                }
            }
            """;

        setDomainAddressBookPublicRight(user, baseId, addressBookId, payload);
    }

    public void setDomainAddressBookPublicRight(OpenPaasUser user, String baseId, String addressBookId, String payload) {
        String uri = "/addressbooks/" + baseId + "/" + addressBookId;
        sendPublicRightRequest(user, uri, payload);
    }

    public void subscribe(OpenPaasUser user, String baseId, String originalAddressBook, String copiedAddressBookName) {
        String payload = """
            {
                "id": "{id}",
                "dav:name": "{copiedAddressBook}",
                "carddav:description": "",
                "dav:acl": [
                    "dav:read",
                    "dav:write"
                ],
                "type": "subscription",
                "openpaas:source": {
                    "_links": {
                        "self": {
                            "href": "{uri}"
                        }
                    }
                }
            }
            """.replace("{id}", UUID.randomUUID().toString())
            .replace("{copiedAddressBook}", copiedAddressBookName)
            .replace("{uri}", "/addressbooks/" + baseId + "/" + originalAddressBook + ".json");

        client.headers(headers -> user.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=UTF-8")
                .add(HttpHeaderNames.ACCEPT, "application/json, text/plain, */*"))
            .request(HttpMethod.POST)
            .uri("/addressbooks/" + user.id())
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 201) {
                    return Mono.empty();
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException("""
                        Unexpected status code: %d when sending sharing request for address book '%s'
                        %s
                        """.formatted(response.status().code(), originalAddressBook, errorBody))));
            }).block();
    }

    private Mono<Void> handleContactUpsertResponse(HttpClientResponse response, ByteBufMono responseContent, OpenPaasUser openPaasUser, String addressBook, String vcardUid) {
        return switch (response.status().code()) {
            case 201, 204 -> Mono.empty();
            default -> responseBodyAsString(responseContent)
                .flatMap(responseBody ->
                    Mono.error(new RuntimeException("""
                                Unexpected status code: %d when creating contact for homeBaseId %s and addressBook %s and vcardUid: %s
                                %s
                                """.formatted(response.status().code(), openPaasUser.id(), addressBook, vcardUid, responseBody))));
        };
    }

    private Mono<String> responseBodyAsString(ByteBufMono byteBufMono) {
        return byteBufMono.asString(StandardCharsets.UTF_8)
            .switchIfEmpty(Mono.just(StringUtils.EMPTY));
    }

    private void sendDelegationRequest(OpenPaasUser user, String uri, String payload) {
        client.headers(headers -> user.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=UTF-8")
                .add(HttpHeaderNames.ACCEPT, "application/json, text/plain, */*"))
            .request(HttpMethod.POST)
            .uri(uri)
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 204) {
                    return Mono.empty();
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException("""
                        Unexpected status code: %d when delegating address book '%s'
                        %s
                        """.formatted(response.status().code(), uri, errorBody))));
            }).block();
    }

    private void sendPublicRightRequest(OpenPaasUser user, String uri, String payload) {
        client.headers(headers -> user.impersonatedBasicAuth(headers)
                .add(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=UTF-8")
                .add(HttpHeaderNames.ACCEPT, "application/json, text/plain, */*"))
            .request(HttpMethod.POST)
            .uri(uri)
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle((response, responseContent) -> {
                if (response.status().code() == 204) {
                    return Mono.empty();
                }
                return responseContent.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(errorBody -> Mono.error(new RuntimeException("""
                        Unexpected status code: %d when set public right for address book '%s'
                        %s
                        """.formatted(response.status().code(), uri, errorBody))));
            }).block();
    }

    private List<AddressBookURL> extractURLsFromResponse(String json) {
        try {
            JsonNode node = OBJECT_MAPPER.readTree(json);
            ArrayNode calendars = (ArrayNode) node.path("_embedded").path("dav:addressbook");
            return Streams.stream(calendars.elements())
                .map(calendarNode -> calendarNode.path("_links").path("self").path("href").asText())
                .filter(href -> !href.isEmpty())
                .map(this::parseHref)
                .toList();
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse calendar list JSON", e);
        }
    }

    private AddressBookURL parseHref(String href) {
        String[] parts = href.split("/");
        if (parts.length != 4) {
            throw new RuntimeException("Found an invalid calendar href in JSON response: " + href);
        }
        String userId = parts[2];
        String bookIdWithExt = parts[3];
        String bookId = bookIdWithExt.replace(".json", "");
        return new AddressBookURL(userId, bookId);
    }

    public void createDomainMembersAddressBook(String domainId, String technicalToken) {
        String uri = "/addressbooks/" + domainId;
        byte[] payload = """
            {
                "id": "domain-members",
                "dav:name": "Domain Members",
                "carddav:description": "Address book contains all domain members",
                "dav:acl": [ "{DAV:}read" ],
                "type": "group"
            }
            """.getBytes(StandardCharsets.UTF_8);

        client.headers(headers -> headers
                .add(TWAKE_CALENDAR_TOKEN_HEADER, technicalToken)
                .add(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=UTF-8")
                .add(HttpHeaderNames.ACCEPT, "application/json"))
            .post()
            .uri(uri)
            .send(Mono.fromCallable(() -> Unpooled.wrappedBuffer(payload)))
            .responseSingle((response, buf) -> {
                int status = response.status().code();
                if (status == 201) {
                    return Mono.empty();
                }

                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(""))
                    .flatMap(body -> {
                        if (body.contains("already exists")) {
                            return Mono.empty();
                        }
                        return Mono.error(new RuntimeException("""
                            Failed to create `domain-members` address book for domain %s
                            HTTP %d
                            %s
                            """.formatted(domainId, status, body)));
                    });
            })
            .then()
            .block();
    }

    public void upsertDomainMemberContact(String domainId,
                                          String vcardUid,
                                          byte[] vcardPayload,
                                          String technicalToken) {
        String uri = String.format("/addressbooks/%s/domain-members/%s.vcf", domainId, vcardUid);
        client.headers(headers -> headers
                .add(TWAKE_CALENDAR_TOKEN_HEADER, technicalToken)
                .add(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_VCARD)
                .add(HttpHeaderNames.ACCEPT, ACCEPT_VCARD_JSON))
            .put()
            .uri(uri)
            .send(Mono.just(Unpooled.wrappedBuffer(vcardPayload)))
            .responseSingle((response, buf) -> {
                int status = response.status().code();

                if (status == 201 || status == 204) {
                    return Mono.empty();
                }

                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(body -> Mono.error(new RuntimeException("""
                        Unexpected status code: %d when upserting domain-member contact
                        Domain: %s
                        UID: %s
                        Response: %s
                        """.formatted(status, domainId, vcardUid, body))));
            })
            .block();
    }

    public void deleteContactDomainMembers(String domainId, String vcardUid, String technicalToken) {
        String uri = String.format(ADDRESS_BOOK_PATH, domainId, "domain-members", vcardUid);
        client.headers(headers -> headers
                .add(TWAKE_CALENDAR_TOKEN_HEADER, technicalToken)
                .add(HttpHeaderNames.ACCEPT, ACCEPT_VCARD_JSON))
            .delete()
            .uri(uri)
            .responseSingle((response, buf) -> {
                int statusCode = response.status().code();
                if (statusCode == 204) {
                    return Mono.empty();
                }

                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(""))
                    .flatMap(body -> {
                        if (statusCode == 404 && body.contains("Card not found")) {
                            return Mono.empty();
                        }
                        return Mono.error(new RuntimeException(String.format(
                            "Unexpected status code: %d when deleting domain-member contact\nDomain: %s\nUID: %s\nResponse: %s",
                            statusCode, domainId, vcardUid, body)));
                    });
            })
            .block();
    }

    public void createDomainAddressBook(String domainId, String technicalToken) {
        createDomainAddressBook(domainId, technicalToken, "[ \"{DAV:}read\" ]", "enabled");
    }

    /**
     * @param membersRightJson JSON array of the privileges granted to the domain members, e.g. {@code [ "{DAV:}read" ]}
     * @param state {@code enabled} or {@code disabled}
     */
    public void createDomainAddressBook(String domainId, String technicalToken, String membersRightJson, String state) {
        String uri = "/addressbooks/" + domainId;
        byte[] payload = """
            {
                "id": "dab",
                "dav:name": "Domain address book",
                "carddav:description": "Domain address book",
                "dav:acl": %s,
                "type": "group",
                "state": "%s"
            }
            """.formatted(membersRightJson, state).getBytes(StandardCharsets.UTF_8);

        client.headers(headers -> headers
                .add(TWAKE_CALENDAR_TOKEN_HEADER, technicalToken)
                .add(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=UTF-8")
                .add(HttpHeaderNames.ACCEPT, "application/json"))
            .post()
            .uri(uri)
            .send(Mono.fromCallable(() -> Unpooled.wrappedBuffer(payload)))
            .responseSingle((response, buf) -> {
                int status = response.status().code();
                if (status == 201) {
                    return Mono.empty();
                }

                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(""))
                    .flatMap(body -> {
                        if (body.contains("already exists")) {
                            return Mono.empty();
                        }
                        return Mono.error(new RuntimeException("""
                            Failed to create address book for domain %s
                            HTTP %d
                            %s
                            """.formatted(domainId, status, body)));
                    });
            })
            .then()
            .block();
    }

    public void upsertDomainContact(String domainId,
                                    String vcardUid,
                                    byte[] vcardPayload,
                                    String technicalToken) {
        String uri = String.format("/addressbooks/%s/dab/%s.vcf", domainId, vcardUid);
        client.headers(headers -> headers
                .add(TWAKE_CALENDAR_TOKEN_HEADER, technicalToken)
                .add(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_VCARD)
                .add(HttpHeaderNames.ACCEPT, ACCEPT_VCARD_JSON))
            .put()
            .uri(uri)
            .send(Mono.just(Unpooled.wrappedBuffer(vcardPayload)))
            .responseSingle((response, buf) -> {
                int status = response.status().code();

                if (status == 201 || status == 204) {
                    return Mono.empty();
                }

                return buf.asString(StandardCharsets.UTF_8)
                    .switchIfEmpty(Mono.just(StringUtils.EMPTY))
                    .flatMap(body -> Mono.error(new RuntimeException("""
                        Unexpected status code: %d when upserting domain-member contact
                        Domain: %s
                        UID: %s
                        Response: %s
                        """.formatted(status, domainId, vcardUid, body))));
            }).block();
    }

    /** Authentication applied to a fresh request on this client's configured server. */
    @FunctionalInterface
    public interface Caller {
        void authenticate(HttpHeaders headers);
    }

    public static Caller as(OpenPaasUser user) {
        return user::impersonatedBasicAuth;
    }

    public static Caller withTechnicalToken(String token) {
        return headers -> headers.set(TWAKE_CALENDAR_TOKEN_HEADER, token);
    }

    /** A fully consumed response, including failure bodies for permission assertions. */
    public record DavResponse(int statusCode, String body, HttpHeaders headers) {
        public DavResponse requireStatus(int expected) {
            if (statusCode != expected) {
                throw new IllegalStateException("Expected HTTP " + expected + " but got " + statusCode + "\n" + body);
            }
            return this;
        }

        public JsonNode json() {
            try {
                return OBJECT_MAPPER.readTree(body);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("Invalid JSON response: " + body, e);
            }
        }
    }

    private Mono<DavResponse> readResponse(HttpClientResponse response, ByteBufMono content) {
        return content.asString(StandardCharsets.UTF_8)
            .defaultIfEmpty("")
            .map(body -> new DavResponse(response.status().code(), body, response.responseHeaders().copy()));
    }

    public int grantDelegation(Caller caller, String bookPath, OpenPaasUser sharee, int access) {
        ObjectNode payload = OBJECT_MAPPER.createObjectNode();
        payload.putObject("dav:share-resource").putArray("dav:sharee")
            .addObject().put("dav:href", "mailto:" + sharee.email()).put("dav:share-access", access);

        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.CONTENT_TYPE, "application/json");
                headers.set(HttpHeaderNames.ACCEPT, "application/json");
            })
            .post()
            .uri(bookPath + ".json")
            .send(Mono.just(Unpooled.wrappedBuffer(payload.toString().getBytes(StandardCharsets.UTF_8))))
            .responseSingle(this::readResponse)
            .block().statusCode();
    }

    public int setPublishStatus(Caller caller, String bookPath, boolean published) {
        ObjectNode payload = OBJECT_MAPPER.createObjectNode();
        if (published) {
            payload.putObject("dav:publish-addressbook").put("privilege", "{DAV:}read");
        } else {
            payload.put("dav:unpublish-addressbook", true);
        }

        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.CONTENT_TYPE, "application/json");
                headers.set(HttpHeaderNames.ACCEPT, "application/json");
            })
            .post()
            .uri(bookPath + ".json")
            .send(Mono.just(Unpooled.wrappedBuffer(payload.toString().getBytes(StandardCharsets.UTF_8))))
            .responseSingle(this::readResponse)
            .block().statusCode();
    }

    public int renameAddressBook(Caller caller, String bookPath, String newName) {
        String payload = OBJECT_MAPPER.createObjectNode().put("dav:name", newName).toString();
        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.CONTENT_TYPE, "application/json");
                headers.set(HttpHeaderNames.ACCEPT, "application/json");
            })
            .request(HttpMethod.valueOf("PROPPATCH"))
            .uri(bookPath + ".json")
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle(this::readResponse)
            .block().statusCode();
    }

    public DavResponse getAddressBooks(Caller caller, String homePath, String query) {
        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.ACCEPT, "application/json");
            })
            .get()
            .uri(homePath + ".json?" + query)
            .responseSingle(this::readResponse)
            .block();
    }

    public Optional<JsonNode> findAddressBookBySource(OpenPaasUser user, String sourceHref, String query) {
        JsonNode response = getAddressBooks(as(user), "/addressbooks/" + user.id(), query).requireStatus(SC_OK).json();
        List<JsonNode> books = Streams.stream(response.path("_embedded").path("dav:addressbook").elements())
            .filter(book -> sourceHref.equals(book.path("openpaas:source").asText()))
            .toList();
        if (books.size() > 1) {
            throw new IllegalStateException("Expected at most one address book for source %s and user %s, but found %d"
                .formatted(sourceHref, user.email(), books.size()));
        }
        return books.stream().findFirst();
    }

    public int upsertContact(Caller caller, String bookPath, String uid, byte[] vcard) {
        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.CONTENT_TYPE, "text/vcard; charset=utf-8");
            })
            .put()
            .uri(bookPath + "/" + uid + ".vcf")
            .send(Mono.just(Unpooled.wrappedBuffer(vcard)))
            .responseSingle(this::readResponse)
            .block().statusCode();
    }

    public int deleteContact(Caller caller, String bookPath, String uid) {
        return client.headers(caller::authenticate)
            .delete()
            .uri(bookPath + "/" + uid + ".vcf")
            .responseSingle(this::readResponse)
            .block().statusCode();
    }

    public DavResponse getContact(Caller caller, String bookPath, String uid) {
        return client.headers(caller::authenticate)
            .get()
            .uri(bookPath + "/" + uid + ".vcf")
            .responseSingle(this::readResponse)
            .block();
    }

    public DavResponse getContacts(Caller caller, String bookPath) {
        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.ACCEPT, "application/json");
            })
            .get()
            .uri(bookPath + ".json?limit=100&offset=0&sort=fn")
            .responseSingle(this::readResponse)
            .block();
    }

    public DavResponse report(Caller caller, String bookPath, String body) {
        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.CONTENT_TYPE, "application/xml");
                headers.set("Depth", 1);
            })
            .request(HttpMethod.valueOf("REPORT"))
            .uri(bookPath)
            .send(Mono.just(Unpooled.wrappedBuffer(body.getBytes(StandardCharsets.UTF_8))))
            .responseSingle(this::readResponse)
            .block();
    }

    public int subscribeToAddressBook(OpenPaasUser user, String subscriptionId, String sourceHref, String displayName) {
        ObjectNode payload = OBJECT_MAPPER.createObjectNode()
            .put("id", subscriptionId)
            .put("dav:name", displayName);
        payload.putObject("openpaas:source").putObject("_links").putObject("self").put("href", sourceHref);

        return client.headers(headers -> user.impersonatedBasicAuth(headers)
                .set(HttpHeaderNames.CONTENT_TYPE, "application/json")
                .set(HttpHeaderNames.ACCEPT, "application/json"))
            .post()
            .uri("/addressbooks/" + user.id() + ".json")
            .send(Mono.just(Unpooled.wrappedBuffer(payload.toString().getBytes(StandardCharsets.UTF_8))))
            .responseSingle(this::readResponse)
            .block().statusCode();
    }

    public DavResponse deleteAddressBook(Caller caller, String bookPath) {
        return client.headers(caller::authenticate)
            .delete()
            .uri(bookPath)
            .responseSingle(this::readResponse)
            .block();
    }

    public DavResponse createAddressBook(Caller caller, String homePath, String id, String name) {
        String payload = OBJECT_MAPPER.createObjectNode().put("id", id).put("dav:name", name).toString();
        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.CONTENT_TYPE, "application/json");
                headers.set(HttpHeaderNames.ACCEPT, "application/json");
            })
            .post()
            .uri(homePath + ".json")
            .send(Mono.just(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8))))
            .responseSingle(this::readResponse)
            .block();
    }

    public DavResponse getContactsByEmail(OpenPaasUser user, String email) {
        String query = java.net.URLEncoder.encode(email, StandardCharsets.UTF_8);
        return client.headers(headers -> user.impersonatedBasicAuth(headers)
                .set(HttpHeaderNames.ACCEPT, "application/json"))
            .get()
            .uri("/contacts/" + user.id() + ".json?email=" + query)
            .responseSingle(this::readResponse)
            .block();
    }

    public DavResponse propfind(Caller caller, String path, int depth, String body) {
        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.CONTENT_TYPE, "application/xml");
                headers.set("Depth", depth);
            })
            .request(HttpMethod.valueOf("PROPFIND"))
            .uri(path)
            .send(Mono.just(Unpooled.wrappedBuffer(body.getBytes(StandardCharsets.UTF_8))))
            .responseSingle(this::readResponse)
            .block();
    }

    public DavResponse searchPrincipals(Caller caller, String displayName) {
        String body = """
            <d:principal-property-search xmlns:d="DAV:">
              <d:property-search>
                <d:prop>
                  <d:displayname/>
                </d:prop>
                <d:match>%s</d:match>
              </d:property-search>
              <d:prop>
                <d:displayname/>
              </d:prop>
            </d:principal-property-search>""".formatted(displayName);
        return client.headers(headers -> {
                caller.authenticate(headers);
                headers.set(HttpHeaderNames.CONTENT_TYPE, "application/xml");
                headers.set("Depth", 0);
            })
            .request(HttpMethod.valueOf("REPORT"))
            .uri("/principals/")
            .send(Mono.just(Unpooled.wrappedBuffer(body.getBytes(StandardCharsets.UTF_8))))
            .responseSingle(this::readResponse)
            .block();
    }
}
