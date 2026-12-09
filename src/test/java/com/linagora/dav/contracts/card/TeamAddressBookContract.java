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

package com.linagora.dav.contracts.card;

import static com.linagora.dav.TestUtil.TWAKE_CALENDAR_TOKEN_HEADER;
import static com.linagora.dav.TestUtil.awaitEvery500Millis;
import static io.restassured.RestAssured.given;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.apache.http.HttpStatus.SC_CREATED;
import static org.apache.http.HttpStatus.SC_FORBIDDEN;
import static org.apache.http.HttpStatus.SC_METHOD_NOT_ALLOWED;
import static org.apache.http.HttpStatus.SC_MULTI_STATUS;
import static org.apache.http.HttpStatus.SC_NOT_FOUND;
import static org.apache.http.HttpStatus.SC_NO_CONTENT;
import static org.apache.http.HttpStatus.SC_OK;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.shaded.org.awaitility.core.ConditionFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.Streams;
import com.linagora.dav.CardDavClient.DelegationRight;
import com.linagora.dav.DockerTwakeCalendarExtension;
import com.linagora.dav.OpenPaaSTeamAddressBook;
import com.linagora.dav.OpenPaasUser;
import com.linagora.dav.TwakeCalendarProvisioningService;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;

import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import net.javacrumbs.jsonunit.core.Option;

/**
 * Team address books: the single address book {@code addressbooks/{id}/{id}} of a
 * {@code principals/team-addressbooks/{id}} principal, owned by a domain and reached by its members through
 * delegations. See esn-sabre {@code doc/TEAM-ADDRESSBOOK.md}.
 *
 * <p>Each test provisions its own domain, team address book and users: assertions only depend on these fixtures,
 * and listings are only checked for the presence or absence of the team address book.
 * A team address book has no address and cannot be authenticated as, hence no impersonation test.
 */
public abstract class TeamAddressBookContract {

    /** The URL a member reaches the team address book through. */
    enum BookUrl {
        CANONICAL,
        DELEGATED
    }

    /** Who sends a request: a fresh request specification carrying its credentials. */
    @FunctionalInterface
    interface Caller {
        RequestSpecification request();
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Pattern SYNC_TOKEN = Pattern.compile("http://sabre\\.io/ns/sync/(\\d+)");
    private static final int ACCESS_NOACCESS = 4;
    private static final String TEAM_TYPE = "team";
    private static final String CONTACT_EMAIL = "partner@example.org";
    private static final String TECHNICAL_PRINCIPAL = "principals/technicalUser";
    private static final String ALL_LISTINGS = "personal=true&shared=true&subscribed=true";
    private static final String CONTACT_CREATED = "sabre:contact:created";
    private static final String CONTACT_UPDATED = "sabre:contact:updated";
    private static final String CONTACT_DELETED = "sabre:contact:deleted";
    private static final String ADDRESS_BOOK_DELETED = "sabre:addressbook:deleted";
    private static final String SUBSCRIPTION_DELETED = "sabre:addressbook:subscription:deleted";

    private final ConditionFactory awaitAtMost = awaitEvery500Millis().atMost(30, TimeUnit.SECONDS);

    private String domainName;
    private Caller technicalUser;
    private OpenPaaSTeamAddressBook teamAddressBook;

    public abstract DockerTwakeCalendarExtension dockerExtension();

    @BeforeEach
    void setUp() {
        RestAssured.reset();
        RestAssured.requestSpecification = dockerExtension().davRequestSpecification();
        RestAssured.enableLoggingOfRequestAndResponseIfValidationFails();

        domainName = "team-ab-" + UUID.randomUUID() + ".test";
        teamAddressBook = provisioning().createTeamAddressBook("Sales partners " + UUID.randomUUID(), domainName).block();
        technicalUser = technicalUserOf(teamAddressBook.domainId());
    }

    // Discovery

    @Test
    void sharedFilterShouldListTheTeamAddressBookOfAMember() {
        // Given Alice is granted read access to the team address book
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ);

        // When Alice lists the address books shared with her
        Optional<JsonNode> copy = teamCopyListedFor(alice, "shared=true");

        // Then her copy points to the canonical team address book, with its name, type and her access
        assertThat(copy).hasValueSatisfying(book -> {
            assertThat(book.path("openpaas:source").asText()).isEqualTo(teamAddressBook.sourceHref());
            assertThat(book.path("dav:name").asText()).isEqualTo(teamAddressBook.displayName());
            assertThat(book.path("type").asText()).isEqualTo(TEAM_TYPE);
            assertThat(book.path("dav:share-access").asInt()).isEqualTo(DelegationRight.READ.getValue());
        });
    }

    @Test
    void acceptedInviteStatusFilterShouldListTheTeamAddressBookOfAMember() {
        // Given Alice is granted read access: team address book delegations are accepted on creation
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ);

        // When Alice lists her accepted delegations, Then her copy of the team address book is listed
        assertThat(teamCopyListedFor(alice, "shared=true&inviteStatus=2")).isPresent();
    }

    @Test
    void personalFilterShouldListTheTeamAddressBookNextToTheOwnBooksOfAMember() {
        // Given Alice is granted read access to the team address book
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ);

        // When Alice lists her personal address books along with the ones shared with her
        List<JsonNode> books = addressBooksListedFor(alice, "personal=true&shared=true");

        // Then her own address books and her copy of the team address book are listed, the copy once
        assertThat(books).extracting(this::selfHref)
            .contains("/addressbooks/" + alice.id() + "/contacts.json", "/addressbooks/" + alice.id() + "/collected.json");
        assertThat(books).filteredOn(this::isTeamCopy).hasSize(1);
    }

    @Test
    void unrelatedUserOfTheDomainShouldNeitherDiscoverNorReadTheTeamAddressBook() {
        // Given the team address book holds a contact and is shared with Alice only
        String uid = givenTeamContact();
        grant(newDomainUser(), DelegationRight.READ);
        OpenPaasUser bob = newDomainUser();

        // When Bob, from the same domain, lists his address books, Then the team address book is absent
        assertThat(teamCopyListedFor(bob, ALL_LISTINGS)).isEmpty();

        // And Bob reads neither its contacts nor its home
        assertReadsRefused(as(bob), teamAddressBook.path(), uid, SC_FORBIDDEN);
        assertThat(listingStatus(as(bob), teamAddressBook.homePath())).isEqualTo(SC_FORBIDDEN);
    }

    // Permissions and delegation

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void readerShouldReadContactsThroughEveryApi(BookUrl url) {
        // Given the team address book holds a contact and Alice is a reader
        String uid = givenTeamContact();
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ);

        // When Alice reads it, Then the JSON API, GET, addressbook-query, addressbook-multiget and sync-collection return the contact
        assertReadsGranted(as(alice), bookPath(url, alice), uid);
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void readerShouldNotCreateUpdateNorDeleteContacts(BookUrl url) {
        // Given the team address book holds a contact and Alice is a reader
        String uid = givenTeamContact();
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ);
        String bookPath = bookPath(url, alice);
        String newUid = UUID.randomUUID().toString();

        // When Alice creates, updates or deletes a contact, Then she is refused
        assertThat(putCard(as(alice), bookPath, newUid, vcard(newUid, "Intruder"))).isEqualTo(SC_FORBIDDEN);
        assertThat(putCard(as(alice), bookPath, uid, vcard(uid, "Renamed"))).isEqualTo(SC_FORBIDDEN);
        assertThat(deleteCard(as(alice), bookPath, uid)).isEqualTo(SC_FORBIDDEN);

        // And the team address book is left unchanged
        assertThat(teamCard(uid)).contains("FN:Partner").doesNotContain("Renamed");
        assertThat(cardStatus(technicalUser, teamAddressBook.path(), newUid)).isEqualTo(SC_NOT_FOUND);
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void writerShouldCreateUpdateAndDeleteContactsOfTheTeamAddressBook(BookUrl url) {
        // Given Alice is a writer and Carol a reader of the team address book
        OpenPaasUser alice = newDomainUser();
        OpenPaasUser carol = newDomainUser();
        grant(alice, DelegationRight.READ_WRITE);
        grant(carol, DelegationRight.READ);
        String bookPath = bookPath(url, alice);
        String carolCopy = mirrorPathOf(carol);
        String uid = UUID.randomUUID().toString();

        // When Alice creates a contact, Then it is stored in the team address book and Carol reads it through her copy
        assertThat(putCard(as(alice), bookPath, uid, vcard(uid, "Partner"))).isEqualTo(SC_CREATED);
        assertThat(teamCard(uid)).contains("FN:Partner");
        assertThat(readCard(as(carol), carolCopy, uid)).contains("FN:Partner");

        // When Alice updates it, Then the team address book and Carol see the update
        assertThat(putCard(as(alice), bookPath, uid, vcard(uid, "Partner Updated"))).isEqualTo(SC_NO_CONTENT);
        assertThat(teamCard(uid)).contains("FN:Partner Updated");
        assertThat(readCard(as(carol), carolCopy, uid)).contains("FN:Partner Updated");

        // When Alice deletes it, Then it is gone from the team address book and from Carol's copy
        assertThat(deleteCard(as(alice), bookPath, uid)).isEqualTo(SC_NO_CONTENT);
        assertThat(cardStatus(technicalUser, teamAddressBook.path(), uid)).isEqualTo(SC_NOT_FOUND);
        assertThat(cardStatus(as(carol), carolCopy, uid)).isEqualTo(SC_NOT_FOUND);
    }

    @ParameterizedTest
    @EnumSource(value = DelegationRight.class, names = {"READ", "READ_WRITE"})
    void readersAndWritersShouldNotManageSharing(DelegationRight right) {
        // Given Alice is a reader or a writer of the team address book
        OpenPaasUser alice = newDomainUser();
        OpenPaasUser carol = newDomainUser();
        grant(alice, right);

        // When Alice shares the team address book with Carol, through its canonical URL or her copy, Then she is refused
        assertThat(share(as(alice), teamAddressBook.path(), carol, DelegationRight.READ.getValue())).isEqualTo(SC_FORBIDDEN);
        assertThat(share(as(alice), mirrorPathOf(alice), carol, DelegationRight.READ.getValue())).isEqualTo(SC_FORBIDDEN);
        assertThat(teamCopyListedFor(carol, "shared=true")).isEmpty();

        // And Alice cannot raise her own access either
        assertThat(share(as(alice), teamAddressBook.path(), alice, DelegationRight.ADMIN.getValue())).isEqualTo(SC_FORBIDDEN);
        assertThat(shareAccessOf(alice)).isEqualTo(right.getValue());
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void sharingAdministratorShouldGrantChangeAndRevokeAccess(BookUrl url) {
        // Given Alice administrates the sharing of the team address book
        OpenPaasUser alice = newDomainUser();
        OpenPaasUser carol = newDomainUser();
        grant(alice, DelegationRight.ADMIN);
        String bookPath = bookPath(url, alice);

        // When Alice grants Carol read access, Then Carol gets a reader copy
        assertThat(share(as(alice), bookPath, carol, DelegationRight.READ.getValue())).isEqualTo(SC_NO_CONTENT);
        assertThat(shareAccessOf(carol)).isEqualTo(DelegationRight.READ.getValue());

        // When Alice upgrades Carol to a writer, Then Carol's copy is writable
        assertThat(share(as(alice), bookPath, carol, DelegationRight.READ_WRITE.getValue())).isEqualTo(SC_NO_CONTENT);
        assertThat(shareAccessOf(carol)).isEqualTo(DelegationRight.READ_WRITE.getValue());

        // When Alice revokes Carol, Then Carol no longer has a copy
        assertThat(share(as(alice), bookPath, carol, ACCESS_NOACCESS)).isEqualTo(SC_NO_CONTENT);
        assertThat(teamCopyListedFor(carol, ALL_LISTINGS)).isEmpty();
    }

    @Test
    void downgradingAWriterToAReaderShouldRemoveWriteAccess() {
        // Given Alice is a writer of the team address book, which holds a contact
        String uid = givenTeamContact();
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ_WRITE);

        // When she is downgraded to a reader
        grant(alice, DelegationRight.READ);

        // Then she still reads the contact but can no longer write it, through any URL
        assertThat(shareAccessOf(alice)).isEqualTo(DelegationRight.READ.getValue());
        Arrays.stream(BookUrl.values())
            .map(url -> bookPath(url, alice))
            .forEach(bookPath -> {
                assertThat(readCard(as(alice), bookPath, uid)).contains("FN:Partner");
                assertThat(putCard(as(alice), bookPath, uid, vcard(uid, "Renamed"))).isEqualTo(SC_FORBIDDEN);
                assertThat(deleteCard(as(alice), bookPath, uid)).isEqualTo(SC_FORBIDDEN);
            });
        assertThat(teamCard(uid)).contains("FN:Partner").doesNotContain("Renamed");
    }

    @Test
    void revokingAccessShouldRemoveDiscoveryAndAccessThroughPreviouslyKnownUrls() {
        // Given Alice is a writer of the team address book, which holds a contact, and knows its URLs
        String uid = givenTeamContact();
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ_WRITE);
        String formerCopy = mirrorPathOf(alice);

        // When her access is revoked
        assertThat(share(technicalUser, teamAddressBook.path(), alice, ACCESS_NOACCESS)).isEqualTo(SC_NO_CONTENT);

        // Then she no longer discovers it
        assertThat(teamCopyListedFor(alice, ALL_LISTINGS)).isEmpty();
        // And the canonical URL refuses her, while her former copy no longer exists
        assertReadsRefused(as(alice), teamAddressBook.path(), uid, SC_FORBIDDEN);
        assertReadsRefused(as(alice), formerCopy, uid, SC_NOT_FOUND);
        assertThat(putCard(as(alice), teamAddressBook.path(), uid, vcard(uid, "Renamed"))).isEqualTo(SC_FORBIDDEN);
        assertThat(teamCard(uid)).doesNotContain("Renamed");
    }

    @Test
    void membersShouldNotRenameNorDeleteTheTeamAddressBook() {
        // Given Alice administrates the sharing of the team address book
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.ADMIN);

        // When she renames or deletes the team address book, Then she is refused
        assertThat(rename(as(alice), teamAddressBook.path(), "Mine")).isEqualTo(SC_FORBIDDEN);
        assertThat(as(alice).request().delete(teamAddressBook.path()).statusCode()).isEqualTo(SC_FORBIDDEN);

        // And the team address book keeps its name
        assertThat(teamAddressBookListedByItsHome().path("dav:name").asText()).isEqualTo(teamAddressBook.displayName());
    }

    // Domain isolation and technical tokens

    @Test
    void technicalTokenOfTheDomainShouldManageSharing() {
        // Given a user of the domain of the team address book
        OpenPaasUser alice = newDomainUser();

        // When a technical token of that domain grants, changes then revokes her access, Then each step applies
        assertThat(share(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue())).isEqualTo(SC_NO_CONTENT);
        assertThat(shareAccessOf(alice)).isEqualTo(DelegationRight.READ.getValue());
        assertThat(share(technicalUser, teamAddressBook.path(), alice, DelegationRight.ADMIN.getValue())).isEqualTo(SC_NO_CONTENT);
        assertThat(shareAccessOf(alice)).isEqualTo(DelegationRight.ADMIN.getValue());
        assertThat(share(technicalUser, teamAddressBook.path(), alice, ACCESS_NOACCESS)).isEqualTo(SC_NO_CONTENT);
        assertThat(teamCopyListedFor(alice, "shared=true")).isEmpty();
    }

    @Test
    void technicalTokenOfAnotherDomainShouldNotManageTheTeamAddressBookNorItsSharing() {
        // Given a technical token of another domain
        String foreignDomainId = provisioning().createDomainIfNotExists("foreign-" + UUID.randomUUID() + ".test")
            .getObjectId("_id").toHexString();
        Caller foreignTechnicalUser = technicalUserOf(foreignDomainId);
        OpenPaasUser alice = newDomainUser();

        // When it reads, shares, renames or deletes the team address book, Then it is refused
        assertThat(listingStatus(foreignTechnicalUser, teamAddressBook.homePath())).isEqualTo(SC_FORBIDDEN);
        assertThat(contactsStatus(foreignTechnicalUser, teamAddressBook.path())).isEqualTo(SC_FORBIDDEN);
        assertThat(share(foreignTechnicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue())).isEqualTo(SC_FORBIDDEN);
        assertThat(rename(foreignTechnicalUser, teamAddressBook.path(), "Hijacked")).isEqualTo(SC_FORBIDDEN);
        assertThat(foreignTechnicalUser.request().delete(teamAddressBook.path()).statusCode()).isEqualTo(SC_FORBIDDEN);

        // And the team address book is untouched
        assertThat(teamCopyListedFor(alice, "shared=true")).isEmpty();
        assertThat(teamAddressBookListedByItsHome().path("dav:name").asText()).isEqualTo(teamAddressBook.displayName());
    }

    @Test
    void sharingWithAUserOfAnotherDomainShouldBeRejected() {
        // Given a user of another domain
        OpenPaasUser foreignUser = newForeignUser();

        // When a technical token of the domain shares the team address book with that user, Then it is refused
        assertThat(share(technicalUser, teamAddressBook.path(), foreignUser, DelegationRight.READ.getValue())).isEqualTo(SC_FORBIDDEN);

        // And that user gets no copy of it
        assertThat(teamCopyListedFor(foreignUser, ALL_LISTINGS)).isEmpty();
    }

    @Test
    void sharingAdministratorShouldNotShareWithAUserOfAnotherDomain() {
        // Given Alice administrates the sharing of the team address book, and a user of another domain
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.ADMIN);
        OpenPaasUser foreignUser = newForeignUser();

        // When Alice shares it with that user, Then she is refused
        assertThat(share(as(alice), mirrorPathOf(alice), foreignUser, DelegationRight.READ.getValue())).isEqualTo(SC_FORBIDDEN);
        assertThat(teamCopyListedFor(foreignUser, ALL_LISTINGS)).isEmpty();
    }

    @Test
    void userOfAnotherDomainShouldNeitherReadNorDiscoverTheTeamAddressBook() {
        // Given the team address book holds a contact, and a user of another domain
        String uid = givenTeamContact();
        OpenPaasUser foreignUser = newForeignUser();

        // When that user reads its contacts or its home, Then it is refused
        assertReadsRefused(as(foreignUser), teamAddressBook.path(), uid, SC_FORBIDDEN);
        assertThat(listingStatus(as(foreignUser), teamAddressBook.homePath())).isEqualTo(SC_FORBIDDEN);

        // And neither the address book homes, nor its principal, nor a principal search disclose it
        assertThat(propfindBody(as(foreignUser), "/addressbooks/")).doesNotContain(teamAddressBook.id());
        assertThat(as(foreignUser).request()
                .header("Depth", "0")
                .request("PROPFIND", "/" + teamAddressBook.principal())
                .statusCode())
            .isIn(SC_FORBIDDEN, SC_NOT_FOUND);
        assertThat(principalSearchBody(as(foreignUser), teamAddressBook.displayName()))
            .doesNotContain(teamAddressBook.id())
            .doesNotContain(teamAddressBook.displayName());
    }

    // Book lifecycle

    @Test
    void teamAddressBookShouldBeCreatedOnFirstAccessAfterItsDisplayName() {
        // Given the team address book provisioned by its document and a first access

        // When its home is listed with a technical token of its domain
        JsonNode book = teamAddressBookListedByItsHome();

        // Then it holds the team address book, named after its display name
        assertThat(selfHref(book)).isEqualTo(teamAddressBook.sourceHref());
        assertThat(book.path("dav:name").asText()).isEqualTo(teamAddressBook.displayName());
        assertThat(book.path("type").asText()).isEqualTo(TEAM_TYPE);
    }

    @Test
    void teamAddressBookHomeShouldRefuseAnotherAddressBook() {
        // When a technical token creates a second address book in the home of the team address book
        int status = technicalUser.request()
            .contentType(ContentType.JSON)
            .body("""
                {"id": "other", "dav:name": "Other"}
                """)
            .post(teamAddressBook.homePath() + ".json")
            .statusCode();

        // Then it is refused, and the home still only holds the team address book
        assertThat(status).isEqualTo(SC_FORBIDDEN);
        assertThat(addressBooksOfTheTeamHome()).hasSize(1);
    }

    @Test
    void technicalTokenShouldRenameTheTeamAddressBook() {
        // Given Alice is a reader of the team address book
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ);
        String newName = "Key accounts " + UUID.randomUUID();

        // When a technical token renames it
        assertThat(rename(technicalUser, teamAddressBook.path(), newName)).isEqualTo(SC_NO_CONTENT);

        // Then the team address book and the copy of Alice carry the new name
        assertThat(teamAddressBookListedByItsHome().path("dav:name").asText()).isEqualTo(newName);
        assertThat(teamCopyListedFor(alice, "shared=true")).hasValueSatisfying(copy ->
            assertThat(copy.path("dav:name").asText()).isEqualTo(newName));
    }

    @Test
    void teamAddressBookShouldNotBePublished() {
        // Given Alice administrates the sharing of the team address book, and Bob is another user of the domain
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.ADMIN);
        OpenPaasUser bob = newDomainUser();

        // When the technical token or Alice publishes it to the domain, Then it is refused
        assertThat(publish(technicalUser, teamAddressBook.path())).isEqualTo(SC_METHOD_NOT_ALLOWED);
        assertThat(publish(as(alice), mirrorPathOf(alice))).isEqualTo(SC_METHOD_NOT_ALLOWED);

        // And Bob still cannot read it
        assertThat(contactsStatus(as(bob), teamAddressBook.path())).isEqualTo(SC_FORBIDDEN);
    }

    @Test
    void deletingTheTeamAddressBookShouldRemoveItsCopiesAndMakeItsUrlsInaccessible() {
        // Given the team address book holds a contact and is shared with Alice
        String uid = givenTeamContact();
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ_WRITE);
        String formerCopy = mirrorPathOf(alice);

        // When the side service deletes it: the address book with a technical token, then its document
        deleteTeamAddressBook();

        // Then Alice no longer discovers it
        assertThat(teamCopyListedFor(alice, ALL_LISTINGS)).isEmpty();
        // And neither its canonical URL nor the former copy of Alice answer anymore
        assertThat(cardStatus(technicalUser, teamAddressBook.path(), uid)).isEqualTo(SC_NOT_FOUND);
        assertThat(cardStatus(as(alice), teamAddressBook.path(), uid)).isEqualTo(SC_NOT_FOUND);
        assertThat(cardStatus(as(alice), formerCopy, uid)).isEqualTo(SC_NOT_FOUND);
    }

    @Test
    void deletingTheTeamAddressBookShouldPublishItsDeletionAndTheDeletionOfEachCopy() throws IOException {
        // Given the team address book is shared with Alice and Carol, and a queue listening to address book deletions
        OpenPaasUser alice = newDomainUser();
        OpenPaasUser carol = newDomainUser();
        grant(alice, DelegationRight.READ);
        grant(carol, DelegationRight.READ_WRITE);
        String teamPath = teamAddressBook.path().substring(1);
        String aliceCopy = mirrorPathOf(alice).substring(1);
        String carolCopy = mirrorPathOf(carol).substring(1);
        String queue = newQueueBoundTo(ADDRESS_BOOK_DELETED, SUBSCRIPTION_DELETED);

        // When the team address book is deleted
        deleteTeamAddressBook();

        // Then its deletion is published, owned by the team principal, and so is the deletion of each copy
        List<String> messages = awaitMessages(queue, 3, List.of(teamPath, aliceCopy, carolCopy)::contains);
        assertThatJson("[" + String.join(",", messages) + "]")
            .when(Option.IGNORING_ARRAY_ORDER, Option.IGNORING_EXTRA_FIELDS)
            .isEqualTo("""
                [
                  {"path": "%s", "owner": "%s"},
                  {"path": "%s"},
                  {"path": "%s"}
                ]
                """.formatted(teamPath, teamAddressBook.principal(), aliceCopy, carolCopy));
    }

    // Contact notifications

    @Test
    void creatingAContactWithATechnicalTokenShouldPublishMessagesForTheTeamAddressBookAndEachCopy() throws IOException {
        // Given the team address book is shared with Alice, and a queue listening to the created contacts
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ);
        String queue = newQueueBoundTo(CONTACT_CREATED);
        String uid = UUID.randomUUID().toString();

        // When a technical token creates a contact in the team address book
        assertThat(putCard(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner"))).isEqualTo(SC_CREATED);

        // Then one message identifies the team address book and its owner, one the copy of Alice and its source
        assertExactMessages(awaitMessagesOfCard(queue, uid, 2), TECHNICAL_PRINCIPAL,
            teamAndCopyMessages(uid, vcard(uid, "Partner"), List.of(alice), syncToken(), etag(uid)));
    }

    @Test
    void creatingAContactThroughACopyShouldPublishMessagesForTheTeamAddressBookAndEveryCopy() throws IOException {
        // Given Alice is a writer and Carol a reader of the team address book, and a queue listening to the created contacts
        OpenPaasUser alice = newDomainUser();
        OpenPaasUser carol = newDomainUser();
        grant(alice, DelegationRight.READ_WRITE);
        grant(carol, DelegationRight.READ);
        String queue = newQueueBoundTo(CONTACT_CREATED);
        String uid = UUID.randomUUID().toString();

        // When Alice creates a contact through her copy
        assertThat(putCard(as(alice), mirrorPathOf(alice), uid, vcard(uid, "Partner"))).isEqualTo(SC_CREATED);

        // Then one message identifies the team address book and its owner, then one each copy and its source
        assertExactMessages(awaitMessagesOfCard(queue, uid, 3), userPrincipal(alice),
            teamAndCopyMessages(uid, vcard(uid, "Partner"), List.of(alice, carol), syncToken(), etag(uid)));
    }

    @Test
    void updatingAContactThroughTheCanonicalUrlShouldPublishMessagesWithTheOldCardData() throws IOException {
        // Given the team address book holds a contact, Alice is a writer and Carol a reader, and a queue listening to the updated contacts
        String uid = givenTeamContact();
        OpenPaasUser alice = newDomainUser();
        OpenPaasUser carol = newDomainUser();
        grant(alice, DelegationRight.READ_WRITE);
        grant(carol, DelegationRight.READ);
        long tokenBeforeUpdate = syncToken();
        String queue = newQueueBoundTo(CONTACT_UPDATED);

        // When Alice updates the contact through the canonical URL
        assertThat(putCard(as(alice), teamAddressBook.path(), uid, vcard(uid, "Partner Updated"))).isEqualTo(SC_NO_CONTENT);

        // Then the messages carry the new and the old card data, a higher sync token and the new etag
        long tokenAfterUpdate = syncToken();
        assertThat(tokenAfterUpdate).isGreaterThan(tokenBeforeUpdate);
        assertExactMessages(awaitMessagesOfCard(queue, uid, 3), userPrincipal(alice),
            withOldCardData(vcard(uid, "Partner"),
                teamAndCopyMessages(uid, vcard(uid, "Partner Updated"), List.of(alice, carol), tokenAfterUpdate, etag(uid))));
    }

    @Test
    void deletingAContactThroughACopyShouldPublishMessagesForTheTeamAddressBookAndEveryCopy() throws IOException {
        // Given the team address book holds a contact, Alice is a writer and Carol a reader, and a queue listening to the deleted contacts
        String uid = givenTeamContact();
        OpenPaasUser alice = newDomainUser();
        OpenPaasUser carol = newDomainUser();
        grant(alice, DelegationRight.READ_WRITE);
        grant(carol, DelegationRight.READ);
        String etagBeforeDeletion = etag(uid);
        String queue = newQueueBoundTo(CONTACT_DELETED);

        // When Alice deletes the contact through her copy
        assertThat(deleteCard(as(alice), mirrorPathOf(alice), uid)).isEqualTo(SC_NO_CONTENT);

        // Then the messages carry the deleted card data and etag, and the sync token following the deletion
        assertExactMessages(awaitMessagesOfCard(queue, uid, 3), userPrincipal(alice),
            teamAndCopyMessages(uid, vcard(uid, "Partner"), List.of(alice, carol), syncToken(), etagBeforeDeletion));
    }

    // Aggregation

    @Test
    void contactLookupByEmailShouldFindTheContactsOfTheTeamAddressBookThroughTheCopy() {
        // Given the team address book holds a contact and Alice is a reader
        String uid = givenTeamContact();
        OpenPaasUser alice = newDomainUser();
        grant(alice, DelegationRight.READ);

        // When Alice looks up the email of that contact across her address books
        JsonNode response = as(alice).request()
            .accept(ContentType.JSON)
            .get("/contacts/" + alice.id() + ".json?email=" + CONTACT_EMAIL)
        .then()
            .statusCode(SC_OK)
            .extract().as(JsonNode.class);

        // Then the contact is found through her copy
        assertThat(Streams.stream(response.path("_embedded").path("dav:item").elements()).map(this::selfHref))
            .containsExactly(mirrorPathOf(alice) + "/" + uid + ".vcf");
    }

    // Fixtures

    private TwakeCalendarProvisioningService provisioning() {
        return dockerExtension().twakeCalendarProvisioningService();
    }

    private OpenPaasUser newDomainUser() {
        return provisioning().createUser("user_" + UUID.randomUUID(), domainName).block();
    }

    private OpenPaasUser newForeignUser() {
        return provisioning().createUser("user_" + UUID.randomUUID(), "foreign-" + UUID.randomUUID() + ".test").block();
    }

    private Caller as(OpenPaasUser user) {
        return () -> given().header("Authorization", user.impersonatedBasicAuth());
    }

    private Caller technicalUserOf(String domainId) {
        String token = provisioning().generateToken(domainId);
        return () -> given().header(TWAKE_CALENDAR_TOKEN_HEADER, token);
    }

    private String userPrincipal(OpenPaasUser user) {
        return "principals/users/" + user.id();
    }

    private void grant(OpenPaasUser user, DelegationRight right) {
        assertThat(share(technicalUser, teamAddressBook.path(), user, right.getValue()))
            .as("granting %s to %s", right, user.email())
            .isEqualTo(SC_NO_CONTENT);
    }

    private String givenTeamContact() {
        String uid = UUID.randomUUID().toString();
        assertThat(putCard(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner"))).isEqualTo(SC_CREATED);
        return uid;
    }

    private void deleteTeamAddressBook() {
        assertThat(technicalUser.request().delete(teamAddressBook.path()).statusCode()).isEqualTo(SC_NO_CONTENT);
        provisioning().deleteTeamAddressBookDocument(teamAddressBook).block();
    }

    /** The shape {@link ContactAMQPMessageContract} asserts byte for byte in AMQP messages. */
    private byte[] vcard(String uid, String fullName) {
        return """
            BEGIN:VCARD
            VERSION:3.0
            PRODID:-//Sabre//Sabre VObject 4.1.3//EN
            UID:%s
            FN:%s
            EMAIL;TYPE=Work:%s
            END:VCARD
            """.formatted(uid, fullName, CONTACT_EMAIL).getBytes(StandardCharsets.UTF_8);
    }

    // Sharing

    private int share(Caller caller, String bookPath, OpenPaasUser sharee, int access) {
        return caller.request()
            .contentType(ContentType.JSON)
            .body("""
                {
                  "dav:share-resource": {
                    "dav:sharee": [
                      {"dav:href": "mailto:%s", "dav:share-access": %d}
                    ]
                  }
                }
                """.formatted(sharee.email(), access))
            .post(bookPath + ".json")
            .statusCode();
    }

    private int publish(Caller caller, String bookPath) {
        return caller.request()
            .contentType(ContentType.JSON)
            .body("""
                {"dav:publish-addressbook": {"privilege": "{DAV:}read"}}
                """)
            .post(bookPath + ".json")
            .statusCode();
    }

    private int rename(Caller caller, String bookPath, String newName) {
        return caller.request()
            .contentType(ContentType.JSON)
            .body(OBJECT_MAPPER.createObjectNode().put("dav:name", newName).toString())
            .request("PROPPATCH", bookPath + ".json")
            .statusCode();
    }

    private int shareAccessOf(OpenPaasUser user) {
        return teamCopyListedFor(user, "shared=true")
            .map(copy -> copy.path("dav:share-access").asInt())
            .orElseThrow(() -> new AssertionError("No copy of the team address book for " + user.email()));
    }

    // Listings

    private List<JsonNode> addressBooksListedFor(OpenPaasUser user, String query) {
        return addressBooks(as(user), "/addressbooks/" + user.id(), query);
    }

    private List<JsonNode> addressBooksOfTheTeamHome() {
        return addressBooks(technicalUser, teamAddressBook.homePath(), "personal=true");
    }

    private JsonNode teamAddressBookListedByItsHome() {
        List<JsonNode> books = addressBooksOfTheTeamHome();
        assertThat(books).hasSize(1);
        return books.getFirst();
    }

    private List<JsonNode> addressBooks(Caller caller, String homePath, String query) {
        JsonNode response = caller.request()
            .accept(ContentType.JSON)
            .get(homePath + ".json?" + query)
        .then()
            .statusCode(SC_OK)
            .extract().as(JsonNode.class);
        return Streams.stream(response.path("_embedded").path("dav:addressbook").elements()).toList();
    }

    private int listingStatus(Caller caller, String homePath) {
        return caller.request()
            .accept(ContentType.JSON)
            .get(homePath + ".json?personal=true&shared=true")
            .statusCode();
    }

    private Optional<JsonNode> teamCopyListedFor(OpenPaasUser user, String query) {
        List<JsonNode> copies = addressBooksListedFor(user, query).stream()
            .filter(this::isTeamCopy)
            .toList();
        assertThat(copies).as("copies of the team address book listed for %s with %s", user.email(), query)
            .hasSizeLessThanOrEqualTo(1);
        return copies.stream().findFirst();
    }

    private boolean isTeamCopy(JsonNode book) {
        return teamAddressBook.sourceHref().equals(book.path("openpaas:source").asText());
    }

    private String selfHref(JsonNode node) {
        return node.path("_links").path("self").path("href").asText();
    }

    private String mirrorPathOf(OpenPaasUser user) {
        return teamCopyListedFor(user, "shared=true")
            .map(copy -> StringUtils.removeEnd(selfHref(copy), ".json"))
            .orElseThrow(() -> new AssertionError("No copy of the team address book for " + user.email()));
    }

    private String bookPath(BookUrl url, OpenPaasUser member) {
        return switch (url) {
            case CANONICAL -> teamAddressBook.path();
            case DELEGATED -> mirrorPathOf(member);
        };
    }

    private String propfindBody(Caller caller, String path) {
        return caller.request()
            .header("Depth", "1")
            .request("PROPFIND", path)
            .asString();
    }

    private String principalSearchBody(Caller caller, String displayName) {
        return caller.request()
            .header("Depth", "0")
            .contentType("application/xml")
            .body("""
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
                </d:principal-property-search>""".formatted(displayName))
            .request("REPORT", "/principals/")
            .asString();
    }

    // Cards

    private int putCard(Caller caller, String bookPath, String uid, byte[] vcard) {
        return caller.request()
            .contentType("text/vcard; charset=utf-8")
            .body(vcard)
            .put(cardPath(bookPath, uid))
            .statusCode();
    }

    private int deleteCard(Caller caller, String bookPath, String uid) {
        return caller.request().delete(cardPath(bookPath, uid)).statusCode();
    }

    private int cardStatus(Caller caller, String bookPath, String uid) {
        return caller.request().get(cardPath(bookPath, uid)).statusCode();
    }

    private String readCard(Caller caller, String bookPath, String uid) {
        return caller.request()
            .get(cardPath(bookPath, uid))
        .then()
            .statusCode(SC_OK)
            .extract().asString();
    }

    private String teamCard(String uid) {
        return readCard(technicalUser, teamAddressBook.path(), uid);
    }

    private String cardPath(String bookPath, String uid) {
        return bookPath + "/" + uid + ".vcf";
    }

    private int contactsStatus(Caller caller, String bookPath) {
        return caller.request()
            .accept(ContentType.JSON)
            .get(bookPath + ".json?limit=100&offset=0&sort=fn")
            .statusCode();
    }

    // Read APIs: JSON contact listing, GET, addressbook-query, addressbook-multiget, sync-collection

    private record ReadApi(String name, int successStatus, ReadRequest request) { }

    @FunctionalInterface
    private interface ReadRequest {
        Response send(Caller caller, String bookPath, String uid);
    }

    private Stream<ReadApi> readApis() {
        return Stream.of(
            new ReadApi("JSON contact listing", SC_OK, (caller, bookPath, uid) -> caller.request()
                .accept(ContentType.JSON)
                .get(bookPath + ".json?limit=100&offset=0&sort=fn")),
            new ReadApi("GET", SC_OK, (caller, bookPath, uid) -> caller.request()
                .get(cardPath(bookPath, uid))),
            new ReadApi("addressbook-query", SC_MULTI_STATUS, (caller, bookPath, uid) -> report(caller, bookPath, """
                <c:addressbook-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:carddav">
                  <d:prop>
                    <d:getetag/>
                    <c:address-data/>
                  </d:prop>
                </c:addressbook-query>""")),
            new ReadApi("addressbook-multiget", SC_MULTI_STATUS, (caller, bookPath, uid) -> report(caller, bookPath, """
                <c:addressbook-multiget xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:carddav">
                  <d:prop>
                    <d:getetag/>
                    <c:address-data/>
                  </d:prop>
                  <d:href>%s</d:href>
                </c:addressbook-multiget>""".formatted(cardPath(bookPath, uid)))),
            new ReadApi("sync-collection", SC_MULTI_STATUS, (caller, bookPath, uid) -> report(caller, bookPath, """
                <d:sync-collection xmlns:d="DAV:">
                  <d:sync-token/>
                  <d:sync-level>1</d:sync-level>
                  <d:prop>
                    <d:getetag/>
                  </d:prop>
                </d:sync-collection>""")));
    }

    private Response report(Caller caller, String bookPath, String body) {
        return caller.request()
            .header("Depth", "1")
            .contentType("application/xml")
            .body(body)
            .request("REPORT", bookPath);
    }

    private void assertReadsGranted(Caller caller, String bookPath, String uid) {
        readApis().forEach(api -> {
            Response response =api.request().send(caller, bookPath, uid);
            assertThat(response.statusCode()).as("status of %s on %s", api.name(), bookPath).isEqualTo(api.successStatus());
            assertThat(response.asString()).as("body of %s on %s", api.name(), bookPath).contains(uid);
        });
    }

    private void assertReadsRefused(Caller caller, String bookPath, String uid, int expectedStatus) {
        readApis().forEach(api -> {
            Response response =api.request().send(caller, bookPath, uid);
            assertThat(response.statusCode()).as("status of %s on %s", api.name(), bookPath).isEqualTo(expectedStatus);
            assertThat(response.asString()).as("body of %s on %s", api.name(), bookPath).doesNotContain(uid);
        });
    }

    // AMQP

    private ObjectNode[] teamAndCopyMessages(String uid, byte[] vcard, List<OpenPaasUser> members, long syncToken, String etag) {
        Stream<ObjectNode> teamMessage = Stream.of(cardMessage(teamAddressBook.cardMessagePath(uid), teamAddressBook.principal(), vcard, syncToken, etag));
        Stream<ObjectNode> copyMessages = members.stream()
            .map(member -> cardMessage(mirrorPathOf(member).substring(1) + "/" + uid + ".vcf", userPrincipal(member), vcard, syncToken, etag)
                .put("sourcePath", teamAddressBook.cardMessagePath(uid)));
        return Stream.concat(teamMessage, copyMessages).toArray(ObjectNode[]::new);
    }

    private ObjectNode cardMessage(String path, String owner, byte[] vcard, long syncToken, String etag) {
        return OBJECT_MAPPER.createObjectNode()
            .put("path", path)
            .put("owner", owner)
            .put("carddata", new String(vcard, StandardCharsets.UTF_8))
            .put("syncToken", syncToken)
            .put("etag", etag);
    }

    private ObjectNode[] withOldCardData(byte[] oldVcard, ObjectNode... messages) {
        return Arrays.stream(messages)
            .map(message -> message.put("oldcarddata", new String(oldVcard, StandardCharsets.UTF_8)))
            .toArray(ObjectNode[]::new);
    }

    private void assertExactMessages(List<String> actual, String connectedUser, ObjectNode... expected) {
        ArrayNode expectedMessages = OBJECT_MAPPER.createArrayNode();
        Arrays.stream(expected)
            .map(message -> message.deepCopy().put("connectedUser", connectedUser))
            .forEach(expectedMessages::add);
        assertThatJson("[" + String.join(",", actual) + "]")
            .when(Option.IGNORING_ARRAY_ORDER)
            .isEqualTo(expectedMessages.toString());
    }

    private long syncToken() {
        String response = technicalUser.request()
            .header("Depth", "0")
            .contentType("application/xml")
            .body("""
                <d:propfind xmlns:d="DAV:">
                  <d:prop>
                    <d:sync-token/>
                  </d:prop>
                </d:propfind>
                """)
            .request("PROPFIND", teamAddressBook.path())
        .then()
            .statusCode(SC_MULTI_STATUS)
            .extract().asString();

        Matcher matcher = SYNC_TOKEN.matcher(response);
        assertThat(matcher.find()).as("sync token in %s", response).isTrue();
        return Long.parseLong(matcher.group(1));
    }

    private String etag(String uid) {
        return technicalUser.request()
            .get(cardPath(teamAddressBook.path(), uid))
        .then()
            .statusCode(SC_OK)
            .extract().header("ETag");
    }

    private String newQueueBoundTo(String... exchanges) throws IOException {
        Channel channel = dockerExtension().getChannel();
        String queue = channel.queueDeclare().getQueue();
        for (String exchange : exchanges) {
            channel.queueBind(queue, exchange, "");
        }
        return queue;
    }

    /**
     * Tests of the same JVM share the exchanges, hence the filtering on the card.
     */
    private List<String> awaitMessagesOfCard(String queue, String uid, int expectedCount) {
        return awaitMessages(queue, expectedCount, path -> path.endsWith("/" + uid + ".vcf"));
    }

    private List<String> awaitMessages(String queue, int expectedCount, Predicate<String> pathFilter) {
        List<String> messages = new ArrayList<>();
        awaitAtMost.untilAsserted(() -> {
            GetResponse delivery;
            while ((delivery = dockerExtension().getChannel().basicGet(queue, true)) != null) {
                String body = new String(delivery.getBody(), StandardCharsets.UTF_8);
                if (pathFilter.test(OBJECT_MAPPER.readTree(body).path("path").asText())) {
                    messages.add(body);
                }
            }
            assertThat(messages).hasSize(expectedCount);
        });
        return messages;
    }
}
