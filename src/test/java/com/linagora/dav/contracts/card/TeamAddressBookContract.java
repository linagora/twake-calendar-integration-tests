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

import static com.linagora.dav.CardDavClient.as;
import static com.linagora.dav.contracts.card.TeamAddressBookFixture.ACCESS_NOACCESS;
import static com.linagora.dav.contracts.card.TeamAddressBookFixture.ADDRESS_BOOK_MULTIGET;
import static com.linagora.dav.contracts.card.TeamAddressBookFixture.ADDRESS_BOOK_QUERY;
import static com.linagora.dav.contracts.card.TeamAddressBookFixture.ALL_LISTINGS;
import static com.linagora.dav.contracts.card.TeamAddressBookFixture.CONTACT_EMAIL;
import static com.linagora.dav.contracts.card.TeamAddressBookFixture.SYNC_COLLECTION;
import static com.linagora.dav.contracts.card.TeamAddressBookFixture.vcard;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.apache.http.HttpStatus.SC_CREATED;
import static org.apache.http.HttpStatus.SC_FORBIDDEN;
import static org.apache.http.HttpStatus.SC_MULTI_STATUS;
import static org.apache.http.HttpStatus.SC_NOT_FOUND;
import static org.apache.http.HttpStatus.SC_NO_CONTENT;
import static org.apache.http.HttpStatus.SC_OK;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.xmlunit.assertj3.XmlAssert;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.collect.Streams;
import com.linagora.dav.CardDavClient;
import com.linagora.dav.CardDavClient.Caller;
import com.linagora.dav.CardDavClient.DavResponse;
import com.linagora.dav.CardDavClient.DelegationRight;
import com.linagora.dav.DockerTwakeCalendarExtension;
import com.linagora.dav.OpenPaasUser;
import com.linagora.dav.TeamAddressBook;
import com.linagora.dav.TwakeCalendarProvisioningService;
import com.linagora.dav.contracts.card.TeamAddressBookFixture.BookUrl;

import io.netty.handler.codec.http.HttpHeaderNames;
import net.javacrumbs.jsonunit.core.Option;

/**
 * Team address books: the default address book {@code addressbooks/{id}/{id}} of a
 * {@code principals/team-addressbooks/{id}} principal, owned by a domain and reached by its members through
 * delegations or subscriptions when published. See esn-sabre {@code doc/TEAM-ADDRESSBOOK.md}.
 *
 * <p>Each test provisions its own domain, team address book and users: assertions only depend on these fixtures,
 * and listings are only checked for the presence or absence of the team address book.
 * A team address book has no address and cannot be authenticated as, hence no impersonation test.
 */
public abstract class TeamAddressBookContract {

    private Caller technicalUser;
    private TeamAddressBook teamAddressBook;
    private OpenPaasUser alice;
    private OpenPaasUser bob;
    private OpenPaasUser carol;

    private CardDavClient cardDavClient;
    private TwakeCalendarProvisioningService provisioningService;

    public abstract DockerTwakeCalendarExtension dockerExtension();

    @BeforeEach
    void setUp() {
        cardDavClient = new CardDavClient(dockerExtension().davHttpClient());
        provisioningService = dockerExtension().twakeCalendarProvisioningService();
        String domainName = "team-ab-" + UUID.randomUUID() + ".test";
        teamAddressBook = provisioningService.createTeamAddressBook("Sales partners " + UUID.randomUUID(), domainName).block();
        technicalUser = CardDavClient.withTechnicalToken(provisioningService.generateToken(teamAddressBook.domainId()));
        alice = provisioningService.createUser("alice_" + UUID.randomUUID(), domainName).block();
        bob = provisioningService.createUser("bob_" + UUID.randomUUID(), domainName).block();
        carol = provisioningService.createUser("carol_" + UUID.randomUUID(), domainName).block();
    }

    @Test
    void teamAddressBookPrincipalShouldExposeItsMetadata() {
        // When the domain's technical token reads the team's DAV principal
        String response = cardDavClient.propfind(technicalUser, "/" + teamAddressBook.principal(), 0, """
            <d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:carddav">
              <d:prop>
                <d:displayname/>
                <d:principal-URL/>
                <c:addressbook-home-set/>
              </d:prop>
            </d:propfind>""")
            .requireStatus(SC_MULTI_STATUS).body();

        // Then it exposes the team's name, principal URL and address book home
        String properties = "/d:multistatus/d:response/d:propstat[d:status='HTTP/1.1 200 OK']/d:prop";
        XmlAssert.assertThat(response)
            .withNamespaceContext(Map.of("d", "DAV:"))
            .valueByXPath(properties + "/d:displayname")
            .isEqualTo(teamAddressBook.displayName());
        XmlAssert.assertThat(response)
            .withNamespaceContext(Map.of("d", "DAV:"))
            .valueByXPath(properties + "/d:principal-URL/d:href")
            .isEqualTo("/" + teamAddressBook.principal() + "/");
        XmlAssert.assertThat(response)
            .withNamespaceContext(Map.of("d", "DAV:", "c", "urn:ietf:params:xml:ns:carddav"))
            .valueByXPath(properties + "/c:addressbook-home-set/d:href")
            .isEqualTo(teamAddressBook.homePath() + "/");
    }

    @ParameterizedTest
    @ValueSource(strings = {"shared=true", "public=true&personal=true&shared=true"})
    void sharedFilterShouldListTheTeamAddressBookOfAMember(String query) {
        // Given Alice is granted read access to the team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When Alice lists the address books shared with her
        Optional<JsonNode> copy = cardDavClient.findAddressBookBySource(alice, teamAddressBook.sourceHref(), query);

        // Then her copy points to the canonical team address book, with its name, type and her access
        assertThat(copy).hasValueSatisfying(book ->
            assertThatJson(book.toString())
                .when(Option.IGNORING_EXTRA_FIELDS)
                .isEqualTo("""
                    {
                      "openpaas:source": "${source}",
                      "dav:name": "${displayName}",
                      "type": "team",
                      "dav:share-access": 2
                    }
                    """
                    .replace("${source}", teamAddressBook.sourceHref())
                    .replace("${displayName}", teamAddressBook.displayName())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"personal=true", "personal=true&shared=true"})
    void personalFilterShouldIncludeOwnBooksAndTeamDelegation(String query) {
        // Given Alice is granted read access to the team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When Alice lists her personal address books, optionally including shared ones
        JsonNode response = cardDavClient.getAddressBooks(as(alice), "/addressbooks/" + alice.id(), query)
            .requireStatus(SC_OK).json();
        List<JsonNode> books = Streams.stream(response.path("_embedded").path("dav:addressbook").elements()).toList();

        // Then her own address books and her copy of the team address book are listed, the copy once
        assertThat(books)
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .contains("/addressbooks/" + alice.id() + "/contacts.json", "/addressbooks/" + alice.id() + "/collected.json");
        assertThat(books)
            .filteredOn(book -> teamAddressBook.sourceHref().equals(book.path("openpaas:source").asText()))
            .hasSize(1);
    }

    @Test
    void publicFilterShouldTakePrecedenceOverPersonalForTeamDelegations() {
        // Given Alice has a delegation to the private team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.findAddressBookBySource(alice, teamAddressBook.sourceHref(), "personal=true"))
            .isPresent();

        // When Alice requests public and personal books together
        JsonNode response = cardDavClient.getAddressBooks(as(alice), "/addressbooks/" + alice.id(), "public=true&personal=true")
            .requireStatus(SC_OK).json();

        // Then the private team delegation is excluded
        assertThat(Streams.stream(response.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("openpaas:source").asText())
            .doesNotContain(teamAddressBook.sourceHref());
    }

    @Test
    void mobileClientShouldKeepTheTeamAddressBookName() {
        // Given Alice is a reader of the team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        CardDavClient mobileClient = new CardDavClient(dockerExtension().davHttpClient()
            .headers(headers -> headers.set(HttpHeaderNames.USER_AGENT, "DAVdroid/1.10.1.1-ose")));

        // When DAVdroid reads the delegated address book's display name
        String response = mobileClient.propfind(as(alice), delegatedBookPath(alice), 0, """
            <d:propfind xmlns:d="DAV:">
              <d:prop><d:displayname/><d:resourcetype/></d:prop>
            </d:propfind>""")
            .requireStatus(SC_MULTI_STATUS).body();

        // Then its name has no team owner suffix
        XmlAssert.assertThat(response)
            .withNamespaceContext(Map.of("d", "DAV:"))
            .valueByXPath("/d:multistatus/d:response/d:propstat[d:status='HTTP/1.1 200 OK']/d:prop/d:displayname")
            .isEqualTo(teamAddressBook.displayName());
    }

    @Test
    void mobileClientShouldKeepTheRenamedTeamAddressBookName() {
        // Given the source is renamed after Alice receives a delegation
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String newName = "Key accounts " + UUID.randomUUID();
        assertThat(cardDavClient.renameAddressBook(technicalUser, teamAddressBook.path(), newName))
            .isEqualTo(SC_NO_CONTENT);
        CardDavClient mobileClient = new CardDavClient(dockerExtension().davHttpClient()
            .headers(headers -> headers.set(HttpHeaderNames.USER_AGENT, "DAVdroid/1.10.1.1-ose")));

        // When DAVdroid reads the delegated address book's display name
        String response = mobileClient.propfind(as(alice), delegatedBookPath(alice), 0, """
            <d:propfind xmlns:d="DAV:">
              <d:prop><d:displayname/><d:resourcetype/></d:prop>
            </d:propfind>""")
            .requireStatus(SC_MULTI_STATUS).body();

        // Then only the new name is returned
        XmlAssert.assertThat(response)
            .withNamespaceContext(Map.of("d", "DAV:"))
            .valueByXPath("/d:multistatus/d:response/d:propstat[d:status='HTTP/1.1 200 OK']/d:prop/d:displayname")
            .isEqualTo(newName);
    }

    @Test
    void unrelatedUserOfTheDomainShouldNeitherDiscoverNorReadTheTeamAddressBook() {
        // Given the team address book holds a contact and is shared with Alice only
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When Bob, from the same domain, lists his address books, Then the team address book is absent
        assertThat(cardDavClient.getAddressBooks(as(bob), "/addressbooks/" + bob.id(), ALL_LISTINGS)
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());

        // And Bob cannot read its contacts
        List.of(
            cardDavClient.getContacts(as(bob), teamAddressBook.path()),
            cardDavClient.getContact(as(bob), teamAddressBook.path(), uid),
            cardDavClient.report(as(bob), teamAddressBook.path(), ADDRESS_BOOK_QUERY),
            cardDavClient.report(as(bob), teamAddressBook.path(), ADDRESS_BOOK_MULTIGET.formatted(teamAddressBook.path() + "/" + uid + ".vcf")),
            cardDavClient.report(as(bob), teamAddressBook.path(), SYNC_COLLECTION))
            .forEach(response -> {
                assertThat(response.statusCode())
                    .as("read response: %s", response.body())
                    .isEqualTo(SC_FORBIDDEN);
                // DAV errors may echo the href, but must not disclose contact data.
                assertThat(response.body())
                    .doesNotContain("BEGIN:VCARD", CONTACT_EMAIL);
            });
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void readerShouldGetContact(BookUrl url) {
        // Given Alice is a reader of a team address book containing a contact
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When Alice reads the contact through either URL, Then its vCard is returned
        assertThat(cardDavClient.getContact(as(alice), bookPath(url), uid)
            .requireStatus(SC_OK).body())
            .contains("BEGIN:VCARD", "UID:" + uid);
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void readerShouldListContactsThroughJson(BookUrl url) {
        // Given Alice is a reader of a team address book containing a contact
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String bookPath = bookPath(url);

        // When Alice lists its contacts through either URL
        JsonNode response = cardDavClient.getContacts(as(alice), bookPath).requireStatus(SC_OK).json();

        // Then the listed contact contains its jCard data
        assertThat(Streams.stream(response.path("_embedded").path("dav:item").elements()))
            .filteredOn(contact -> (bookPath + "/" + uid + ".vcf").equals(contact.path("_links").path("self").path("href").asText()))
            .singleElement()
            .satisfies(contact -> {
                JsonNode data = contact.path("data");
                assertThat(data.path(0).asText())
                    .isEqualTo("vcard");
                assertThat(Streams.stream(data.path(1).elements()))
                    .filteredOn(property -> "uid".equals(property.path(0).asText()))
                    .singleElement()
                    .satisfies(property ->
                        assertThat(property.path(3).asText())
                            .isEqualTo(uid));
            });
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void readerShouldReadContactsThroughQueryAndMultiget(BookUrl url) {
        // Given Alice is a reader of a team address book containing a contact
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String bookPath = bookPath(url);

        // When Alice queries or fetches the contact, Then its vCard is returned
        List.of(ADDRESS_BOOK_QUERY, ADDRESS_BOOK_MULTIGET.formatted(bookPath + "/" + uid + ".vcf"))
            .forEach(body -> {
                DavResponse response = cardDavClient.report(as(alice), bookPath, body).requireStatus(SC_MULTI_STATUS);
                String resource = "/d:multistatus/d:response[d:href='" + bookPath + "/" + uid + ".vcf']";
                String properties = resource + "/d:propstat[d:status='HTTP/1.1 200 OK']/d:prop";
                XmlAssert.assertThat(response.body())
                    .withNamespaceContext(Map.of("d", "DAV:", "c", "urn:ietf:params:xml:ns:carddav"))
                    .nodesByXPath(properties + "/c:address-data")
                    .extractingText()
                    .as("contact returned by REPORT %s", body)
                    .singleElement()
                    .asString()
                    .contains("BEGIN:VCARD", "UID:" + uid);
            });
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void readerShouldSyncContacts(BookUrl url) {
        // Given Alice is a reader of a team address book containing a contact
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String bookPath = bookPath(url);

        // When Alice syncs the address book through either URL
        String response = cardDavClient.report(as(alice), bookPath, SYNC_COLLECTION)
            .requireStatus(SC_MULTI_STATUS).body();

        // Then the contact is returned with a readable ETag
        String resource = "/d:multistatus/d:response[d:href='" + bookPath + "/" + uid + ".vcf']";
        XmlAssert.assertThat(response)
            .withNamespaceContext(Map.of("d", "DAV:"))
            .nodesByXPath(resource + "/d:propstat[d:status='HTTP/1.1 200 OK']/d:prop/d:getetag")
            .extractingText()
            .singleElement()
            .asString()
            .isNotBlank();
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void readerShouldNotCreateUpdateOrDeleteContacts(BookUrl url) {
        // Given the team address book holds a contact and Alice is a reader
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String bookPath = bookPath(url);
        String newUid = UUID.randomUUID().toString();

        // When Alice creates, updates or deletes a contact, Then she is refused
        assertThat(cardDavClient.upsertContact(as(alice), bookPath, newUid, vcard(newUid, "Intruder")))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.upsertContact(as(alice), bookPath, uid, vcard(uid, "Renamed")))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.deleteContact(as(alice), bookPath, uid))
            .isEqualTo(SC_FORBIDDEN);

        // And the team address book is left unchanged
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid)
            .requireStatus(SC_OK).body())
            .contains("FN:Partner")
            .doesNotContain("Renamed");
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), newUid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void writerShouldCreateContactsInTheTeamAddressBook(BookUrl url) {
        // Given Alice is a writer of the team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String uid = UUID.randomUUID().toString();

        // When Alice creates a contact through either URL
        assertThat(cardDavClient.upsertContact(as(alice), bookPath(url), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);

        // Then the contact is stored in the canonical address book
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid)
            .requireStatus(SC_OK).body())
            .contains("UID:" + uid, "FN:Partner");
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void writerShouldUpdateContactsInTheTeamAddressBook(BookUrl url) {
        // Given Alice is a writer, and Carol can read an existing contact
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), carol, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String carolCopy = delegatedBookPath(carol);

        // When Alice updates the contact through either URL
        assertThat(cardDavClient.upsertContact(as(alice), bookPath(url), uid, vcard(uid, "Partner Updated")))
            .isEqualTo(SC_NO_CONTENT);

        // Then both the source and Carol's copy expose the updated data
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid)
            .requireStatus(SC_OK).body())
            .contains("FN:Partner Updated");
        assertThat(cardDavClient.getContact(as(carol), carolCopy, uid)
            .requireStatus(SC_OK).body())
            .contains("FN:Partner Updated");
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void writerShouldDeleteContactsFromTheTeamAddressBook(BookUrl url) {
        // Given Alice is a writer, and Carol can read an existing contact
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), carol, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String carolCopy = delegatedBookPath(carol);

        // When Alice deletes the contact through either URL
        assertThat(cardDavClient.deleteContact(as(alice), bookPath(url), uid))
            .isEqualTo(SC_NO_CONTENT);

        // Then the contact is gone from the source and Carol's copy
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
        assertThat(cardDavClient.getContact(as(carol), carolCopy, uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
    }

    @ParameterizedTest
    @EnumSource(value = DelegationRight.class, names = {"READ", "READ_WRITE"})
    void readersAndWritersShouldNotManageSharing(DelegationRight right) {
        // Given Alice is a reader or a writer of the team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, right.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When Alice shares the team address book through either URL, Then she is refused
        assertThat(cardDavClient.grantDelegation(as(alice), teamAddressBook.path(), carol, DelegationRight.READ.getValue()))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.grantDelegation(as(alice), delegatedBookPath(alice), carol, DelegationRight.READ.getValue()))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getAddressBooks(as(carol), "/addressbooks/" + carol.id(), "shared=true")
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
    }

    @ParameterizedTest
    @EnumSource(value = DelegationRight.class, names = {"READ", "READ_WRITE"})
    void readersAndWritersShouldNotPublishTheTeamAddressBook(DelegationRight right) {
        // Given Alice is a reader or a writer of the team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, right.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When she publishes it through either URL, Then she is refused
        assertThat(cardDavClient.setPublishStatus(as(alice), teamAddressBook.path(), true))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.setPublishStatus(as(alice), delegatedBookPath(alice), true))
            .isEqualTo(SC_FORBIDDEN);
    }

    @ParameterizedTest
    @EnumSource(value = DelegationRight.class, names = {"READ", "READ_WRITE"})
    void readersAndWritersShouldNotRaiseTheirOwnAccess(DelegationRight right) {
        // Given Alice is a reader or a writer of the team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, right.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When she grants herself administrator access, Then she is refused and her access is unchanged
        assertThat(cardDavClient.grantDelegation(as(alice), teamAddressBook.path(), alice, DelegationRight.ADMIN.getValue()))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.findAddressBookBySource(alice, teamAddressBook.sourceHref(), "shared=true")
            .orElseThrow().path("dav:share-access").asInt())
            .isEqualTo(right.getValue());
    }

    @Test
    void technicalTokenShouldGrantChangeAndRevokeDelegation() {
        // When the technical token grants Alice read access, Then her copy is read-only
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.findAddressBookBySource(alice, teamAddressBook.sourceHref(), "shared=true")
            .orElseThrow().path("dav:share-access").asInt())
            .isEqualTo(DelegationRight.READ.getValue());

        // When Alice becomes an administrator, Then her copy reflects that access
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.ADMIN.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.findAddressBookBySource(alice, teamAddressBook.sourceHref(), "shared=true")
            .orElseThrow().path("dav:share-access").asInt())
            .isEqualTo(DelegationRight.ADMIN.getValue());

        // When her access is revoked, Then her copy is no longer listed
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, ACCESS_NOACCESS))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.getAddressBooks(as(alice), "/addressbooks/" + alice.id(), "shared=true")
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void sharingAdministratorShouldGrantChangeAndRevokeAccess(BookUrl url) {
        // Given Alice administrates the sharing of the team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.ADMIN.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String bookPath = bookPath(url);

        // When Alice grants Carol read access, Then Carol gets a reader copy
        assertThat(cardDavClient.grantDelegation(as(alice), bookPath, carol, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.findAddressBookBySource(carol, teamAddressBook.sourceHref(), "shared=true")
            .orElseThrow().path("dav:share-access").asInt())
            .isEqualTo(DelegationRight.READ.getValue());

        // When Alice upgrades Carol to a writer, Then Carol's copy is writable
        assertThat(cardDavClient.grantDelegation(as(alice), bookPath, carol, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.findAddressBookBySource(carol, teamAddressBook.sourceHref(), "shared=true")
            .orElseThrow().path("dav:share-access").asInt())
            .isEqualTo(DelegationRight.READ_WRITE.getValue());

        // When Alice revokes Carol, Then Carol no longer has a copy
        assertThat(cardDavClient.grantDelegation(as(alice), bookPath, carol, ACCESS_NOACCESS))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.getAddressBooks(as(carol), "/addressbooks/" + carol.id(), ALL_LISTINGS)
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
    }

    @Test
    void downgradingAWriterToAReaderShouldRemoveWriteAccess() {
        // Given Alice is a writer of the team address book, which holds a contact
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When she is downgraded to a reader
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // Then she still reads the contact but can no longer write it, through any URL
        assertThat(cardDavClient.findAddressBookBySource(alice, teamAddressBook.sourceHref(), "shared=true")
            .orElseThrow().path("dav:share-access").asInt())
            .isEqualTo(DelegationRight.READ.getValue());
        for (BookUrl url : BookUrl.values()) {
            String bookPath = bookPath(url);
            assertThat(cardDavClient.getContact(as(alice), bookPath, uid)
                .requireStatus(SC_OK).body())
                .contains("FN:Partner");
            assertThat(cardDavClient.upsertContact(as(alice), bookPath, uid, vcard(uid, "Renamed")))
                .isEqualTo(SC_FORBIDDEN);
            assertThat(cardDavClient.deleteContact(as(alice), bookPath, uid))
                .isEqualTo(SC_FORBIDDEN);
        }
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid)
            .requireStatus(SC_OK).body())
            .contains("FN:Partner")
            .doesNotContain("Renamed");
    }

    @Test
    void revokingAccessShouldRemoveDiscoveryAndAccessThroughPreviouslyKnownUrls() {
        // Given Alice has access to a contact and knows both URLs
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String formerCopy = delegatedBookPath(alice);
        cardDavClient.getContact(as(alice), formerCopy, uid).requireStatus(SC_OK);

        // When her access is revoked
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, ACCESS_NOACCESS))
            .isEqualTo(SC_NO_CONTENT);

        // Then she no longer discovers the book or reads the contact through either URL
        assertThat(cardDavClient.getAddressBooks(as(alice), "/addressbooks/" + alice.id(), ALL_LISTINGS)
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName(), formerCopy);
        assertThat(cardDavClient.getContact(as(alice), teamAddressBook.path(), uid).statusCode())
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getContact(as(alice), formerCopy, uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
    }

    @Test
    void revokingAccessShouldRemoveWriteAccess() {
        // Given Alice is a writer of a team address book containing a contact
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When her access is revoked
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, ACCESS_NOACCESS))
            .isEqualTo(SC_NO_CONTENT);

        // Then she cannot update the contact and its data is unchanged
        assertThat(cardDavClient.upsertContact(as(alice), teamAddressBook.path(), uid, vcard(uid, "Renamed")))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid)
            .requireStatus(SC_OK).body())
            .contains("FN:Partner")
            .doesNotContain("Renamed");
    }

    @Test
    void teamAddressBookHomeShouldExposeSourceUrlDisplayNameAndType() {
        // Given the team address book provisioned by its document and a first access
        // When its home is listed with a technical token of its domain
        JsonNode response = cardDavClient.getAddressBooks(technicalUser, teamAddressBook.homePath(), "personal=true")
            .requireStatus(SC_OK).json();
        JsonNode book = Streams.stream(response.path("_embedded").path("dav:addressbook").elements())
            .filter(candidate -> teamAddressBook.sourceHref().equals(candidate.path("_links").path("self").path("href").asText()))
            .findFirst().orElseThrow();

        // Then it holds the team address book, named after its display name
        assertThatJson(book.toString())
            .when(Option.IGNORING_EXTRA_FIELDS)
            .isEqualTo("""
                {
                  "_links": {"self": {"href": "${href}"}},
                  "dav:name": "${displayName}",
                  "type": "team"
                }
                """
                .replace("${href}", teamAddressBook.sourceHref())
                .replace("${displayName}", teamAddressBook.displayName()));
    }

    @Test
    void teamAddressBookHomeShouldHidePrivateBooksFromUnrelatedUsers() {
        // When Bob, from the same domain without a delegation, reads the team home
        JsonNode response = cardDavClient.getAddressBooks(as(bob), teamAddressBook.homePath(), "personal=true&shared=true")
            .requireStatus(SC_OK).json();

        // Then the home is readable, but its private address book is not listed
        assertThat(Streams.stream(response.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .doesNotContain(teamAddressBook.sourceHref());
    }

    @Test
    void teamAddressBookHomeShouldHidePrivateBooksFromUnrelatedUsersThroughDav() {
        // When Bob reads the team home through DAV without a delegation
        String response = cardDavClient.propfind(as(bob), teamAddressBook.homePath(), 1, "")
            .requireStatus(SC_MULTI_STATUS).body();

        // Then the home is readable, but its private address book is not listed
        XmlAssert.assertThat(response)
            .withNamespaceContext(Map.of("d", "DAV:"))
            .nodesByXPath("/d:multistatus/d:response/d:href")
            .extractingText()
            .doesNotContain(teamAddressBook.path(), teamAddressBook.path() + "/");
    }

    @ParameterizedTest
    @EnumSource(DelegationRight.class)
    void delegatedUserShouldDiscoverThePrivateTeamAddressBookInItsHome(DelegationRight right) {
        // Given Alice is delegated access to the private team address book
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, right.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When Alice reads the home through JSON and DAV, Then both expose the team address book
        JsonNode books = cardDavClient.getAddressBooks(as(alice), teamAddressBook.homePath(), "personal=true")
            .requireStatus(SC_OK).json();
        assertThat(Streams.stream(books.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .contains(teamAddressBook.sourceHref());
        XmlAssert.assertThat(cardDavClient.propfind(as(alice), teamAddressBook.homePath(), 1, "")
            .requireStatus(SC_MULTI_STATUS).body())
            .withNamespaceContext(Map.of("d", "DAV:"))
            .nodesByXPath("/d:multistatus/d:response/d:href")
            .extractingText()
            .containsAnyOf(teamAddressBook.path(), teamAddressBook.path() + "/");
    }

    @Test
    void revokingDelegationShouldHideThePrivateTeamAddressBookFromItsHome() {
        // Given Alice can discover the private team address book through her delegation
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        JsonNode initialBooks = cardDavClient.getAddressBooks(as(alice), teamAddressBook.homePath(), "personal=true")
            .requireStatus(SC_OK).json();
        assertThat(Streams.stream(initialBooks.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .contains(teamAddressBook.sourceHref());

        // When the technical token revokes her delegation
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, ACCESS_NOACCESS))
            .isEqualTo(SC_NO_CONTENT);

        // Then the home stays readable, but neither API lists the private address book
        JsonNode books = cardDavClient.getAddressBooks(as(alice), teamAddressBook.homePath(), "personal=true")
            .requireStatus(SC_OK).json();
        assertThat(Streams.stream(books.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .doesNotContain(teamAddressBook.sourceHref());
        XmlAssert.assertThat(cardDavClient.propfind(as(alice), teamAddressBook.homePath(), 1, "")
            .requireStatus(SC_MULTI_STATUS).body())
            .withNamespaceContext(Map.of("d", "DAV:"))
            .nodesByXPath("/d:multistatus/d:response/d:href")
            .extractingText()
            .doesNotContain(teamAddressBook.path(), teamAddressBook.path() + "/");
    }

    @Test
    void unpublishingShouldHideTheTeamAddressBookFromItsHome() {
        // Given Bob can discover the published team address book without a delegation
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
            .isEqualTo(SC_NO_CONTENT);
        JsonNode initialBooks = cardDavClient.getAddressBooks(as(bob), teamAddressBook.homePath(), "public=true")
            .requireStatus(SC_OK).json();
        assertThat(Streams.stream(initialBooks.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .contains(teamAddressBook.sourceHref());
        XmlAssert.assertThat(cardDavClient.propfind(as(bob), teamAddressBook.homePath(), 1, "")
            .requireStatus(SC_MULTI_STATUS).body())
            .withNamespaceContext(Map.of("d", "DAV:"))
            .nodesByXPath("/d:multistatus/d:response/d:href")
            .extractingText()
            .containsAnyOf(teamAddressBook.path(), teamAddressBook.path() + "/");

        // When the technical token unpublishes the team address book
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), false))
            .isEqualTo(SC_NO_CONTENT);

        // Then the home stays readable, but neither API lists the private address book
        JsonNode books = cardDavClient.getAddressBooks(as(bob), teamAddressBook.homePath(), "public=true")
            .requireStatus(SC_OK).json();
        assertThat(Streams.stream(books.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .doesNotContain(teamAddressBook.sourceHref());
        XmlAssert.assertThat(cardDavClient.propfind(as(bob), teamAddressBook.homePath(), 1, "")
            .requireStatus(SC_MULTI_STATUS).body())
            .withNamespaceContext(Map.of("d", "DAV:"))
            .nodesByXPath("/d:multistatus/d:response/d:href")
            .extractingText()
            .doesNotContain(teamAddressBook.path(), teamAddressBook.path() + "/");
    }

    @Test
    void technicalTokenShouldRenameTheSourceAddressBook() {
        // When the technical token renames the source address book
        String newName = "Key accounts " + UUID.randomUUID();
        assertThat(cardDavClient.renameAddressBook(technicalUser, teamAddressBook.path(), newName))
            .isEqualTo(SC_NO_CONTENT);

        // Then the source keeps its URL and exposes the new name
        JsonNode response = cardDavClient.getAddressBooks(technicalUser, teamAddressBook.homePath(), "personal=true")
            .requireStatus(SC_OK).json();
        JsonNode book = Streams.stream(response.path("_embedded").path("dav:addressbook").elements())
            .filter(candidate -> teamAddressBook.sourceHref().equals(candidate.path("_links").path("self").path("href").asText()))
            .findFirst().orElseThrow();
        assertThatJson(book.toString())
            .when(Option.IGNORING_EXTRA_FIELDS)
            .isEqualTo("""
                {
                  "_links": {"self": {"href": "${href}"}},
                  "dav:name": "${displayName}"
                }
                """
                .replace("${href}", teamAddressBook.sourceHref())
                .replace("${displayName}", newName));
    }

    @Test
    void deletingThePublishedAddressBookShouldRemoveSubscriptionsAndTheirReadAccess() {
        // Given Bob can read a contact through his subscription to a public team address book
        String uid = givenBobSubscribedToPublicTeamAddressBook();
        String subscriptionPath = "/addressbooks/" + bob.id() + "/team-sub";
        cardDavClient.getContact(as(bob), subscriptionPath, uid).requireStatus(SC_OK);

        // When the source book and its provisioning document are deleted
        assertThat(cardDavClient.deleteAddressBook(technicalUser, teamAddressBook.path()).statusCode())
            .isEqualTo(SC_NO_CONTENT);
        provisioningService.deleteTeamAddressBookDocument(teamAddressBook).block();

        // Then the subscription disappears and both URLs are inaccessible
        assertThat(cardDavClient.getAddressBooks(as(bob), "/addressbooks/" + bob.id(), ALL_LISTINGS)
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName(), subscriptionPath);
        assertThat(cardDavClient.getContact(as(bob), subscriptionPath, uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
        assertThat(cardDavClient.getContact(as(bob), teamAddressBook.path(), uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
    }

    @Test
    void deletingTheTeamAddressBookShouldRemoveItsCopiesAndMakeItsUrlsInaccessible() {
        // Given the team address book holds a contact and is shared with Alice
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String formerCopy = delegatedBookPath(alice);

        // When the side service deletes it: the address book with a technical token, then its document
        assertThat(cardDavClient.deleteAddressBook(technicalUser, teamAddressBook.path()).statusCode())
            .isEqualTo(SC_NO_CONTENT);
        provisioningService.deleteTeamAddressBookDocument(teamAddressBook).block();

        // Then Alice no longer discovers it
        assertThat(cardDavClient.getAddressBooks(as(alice), "/addressbooks/" + alice.id(), ALL_LISTINGS)
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName(), formerCopy);
        // And neither its canonical URL nor the former copy of Alice answer anymore
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
        assertThat(cardDavClient.getContact(as(alice), teamAddressBook.path(), uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
        assertThat(cardDavClient.getContact(as(alice), formerCopy, uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
    }

    @Test
    void teamAddressBookShouldBePrivateByDefault() {
        // Given a team address book with a contact, and Bob has no delegation
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);

        // When Bob reads the contact, Then access is refused
        assertThat(cardDavClient.getContact(as(bob), teamAddressBook.path(), uid).statusCode())
            .isEqualTo(SC_FORBIDDEN);
    }

    @Test
    void userShouldNotSubscribeToThePrivateTeamAddressBook() {
        // When Bob subscribes to a private team address book, Then access is refused
        assertThat(cardDavClient.subscribeToAddressBook(bob, "team-sub", teamAddressBook.sourceHref(), "Team subscription"))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getAddressBooks(as(bob), "/addressbooks/" + bob.id(), "subscribed=true")
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
    }

    @Test
    void technicalTokenShouldPublishTheTeamAddressBook() {
        // Given a team address book with a contact, and Bob has no delegation
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);

        // When a technical token publishes the book
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
            .isEqualTo(SC_NO_CONTENT);

        // Then Bob can read the contact without a delegation
        assertThat(cardDavClient.getContact(as(bob), teamAddressBook.path(), uid)
            .requireStatus(SC_OK).body())
            .contains("UID:" + uid);
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void sharingAdministratorShouldPublishTheTeamAddressBook(BookUrl url) {
        // Given Alice administers sharing, and Bob has no delegation
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.ADMIN.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String bookPath = bookPath(url);

        // When Alice publishes the book
        assertThat(cardDavClient.setPublishStatus(as(alice), bookPath, true))
            .isEqualTo(SC_NO_CONTENT);

        // Then Bob can read the contact without a delegation
        assertThat(cardDavClient.getContact(as(bob), teamAddressBook.path(), uid)
            .requireStatus(SC_OK).body())
            .contains("UID:" + uid);
    }

    @ParameterizedTest
    @EnumSource(BookUrl.class)
    void sharingAdministratorShouldUnpublishTheTeamAddressBook(BookUrl url) {
        // Given Alice administers sharing of a public team address book
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.ADMIN.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
            .isEqualTo(SC_NO_CONTENT);
        cardDavClient.getContact(as(bob), teamAddressBook.path(), uid).requireStatus(SC_OK);

        // When Alice unpublishes the book
        assertThat(cardDavClient.setPublishStatus(as(alice), bookPath(url), false))
            .isEqualTo(SC_NO_CONTENT);

        // Then Bob loses public access
        assertThat(cardDavClient.getContact(as(bob), teamAddressBook.path(), uid).statusCode())
            .isEqualTo(SC_FORBIDDEN);
    }

    @Test
    void unpublishingShouldPreserveDelegatedAccess() {
        // Given Alice is a reader of a public team address book
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String delegatedPath = delegatedBookPath(alice);
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
            .isEqualTo(SC_NO_CONTENT);

        // When the book is unpublished
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), false))
            .isEqualTo(SC_NO_CONTENT);

        // Then Alice retains access through her delegation
        assertThat(cardDavClient.getContact(as(alice), delegatedPath, uid)
            .requireStatus(SC_OK).body())
            .contains("UID:" + uid);
    }

    @Test
    void userShouldDiscoverThePublishedTeamAddressBook() {
        // Given a public team address book, and Bob has no delegation
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
            .isEqualTo(SC_NO_CONTENT);

        // When Bob lists the public books of the team home
        JsonNode books = cardDavClient.getAddressBooks(as(bob), teamAddressBook.homePath(), "public=true")
            .requireStatus(SC_OK).json();

        // Then he discovers the team address book
        assertThat(Streams.stream(books.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .contains(teamAddressBook.sourceHref());
    }

    @Test
    void userShouldSubscribeToThePublishedTeamAddressBook() {
        // Given a public team address book containing a contact, and Bob has no delegation
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
            .isEqualTo(SC_NO_CONTENT);

        // When Bob subscribes to it
        assertThat(cardDavClient.subscribeToAddressBook(bob, "team-sub", teamAddressBook.sourceHref(), "Team subscription"))
            .isEqualTo(SC_CREATED);

        // Then his subscription is listed and lets him read the contact
        assertThat(cardDavClient.findAddressBookBySource(bob, teamAddressBook.sourceHref(), "subscribed=true"))
            .isPresent();
        assertThat(cardDavClient.getContact(as(bob), "/addressbooks/" + bob.id() + "/team-sub", uid)
            .requireStatus(SC_OK).body())
            .contains("UID:" + uid);
    }

    @Test
    void subscriberShouldNotCreateUpdateOrDeleteContacts() {
        // Given Bob subscribes to a public team address book containing a contact
        String uid = givenBobSubscribedToPublicTeamAddressBook();
        String newUid = UUID.randomUUID().toString();
        String subscriptionPath = "/addressbooks/" + bob.id() + "/team-sub";

        // When Bob creates, updates or deletes a contact through his subscription, Then he is refused
        assertThat(cardDavClient.upsertContact(as(bob), subscriptionPath, newUid, vcard(newUid, "New contact")))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.upsertContact(as(bob), subscriptionPath, uid, vcard(uid, "Renamed")))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.deleteContact(as(bob), subscriptionPath, uid))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid)
            .requireStatus(SC_OK).body())
            .contains("FN:Partner");
        assertThat(cardDavClient.getContact(technicalUser, teamAddressBook.path(), newUid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
    }

    @Test
    void readingASubscriptionShouldNotProvisionExtraAddressBooksInTheTeamHome() {
        // Given Bob subscribes to a public team address book containing a contact
        String uid = givenBobSubscribedToPublicTeamAddressBook();

        // When Bob reads the contact through his subscription
        cardDavClient.getContact(as(bob), "/addressbooks/" + bob.id() + "/team-sub", uid).requireStatus(SC_OK);

        // Then the team home still contains only its canonical address book
        JsonNode books = cardDavClient.getAddressBooks(technicalUser, teamAddressBook.homePath(), "personal=true")
            .requireStatus(SC_OK).json();
        assertThat(Streams.stream(books.path("_embedded").path("dav:addressbook").elements()))
            .extracting(book -> book.path("_links").path("self").path("href").asText())
            .containsExactly(teamAddressBook.sourceHref());
    }

    @Test
    void unpublishingShouldRemoveSubscriptionsAndTheirReadAccess() {
        // Given Bob can read a contact through his subscription to a public team address book
        String uid = givenBobSubscribedToPublicTeamAddressBook();
        String formerSubscription = "/addressbooks/" + bob.id() + "/team-sub";
        cardDavClient.getContact(as(bob), formerSubscription, uid).requireStatus(SC_OK);

        // When the technical token unpublishes the book
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), false))
            .isEqualTo(SC_NO_CONTENT);

        // Then Bob no longer lists the subscription or reads the contact through either URL
        assertThat(cardDavClient.getAddressBooks(as(bob), "/addressbooks/" + bob.id(), ALL_LISTINGS)
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName(), formerSubscription);
        assertThat(cardDavClient.getContact(as(bob), teamAddressBook.path(), uid).statusCode())
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getContact(as(bob), formerSubscription, uid).statusCode())
            .isEqualTo(SC_NOT_FOUND);
    }

    @Test
    void emailLookupShouldFindTeamContactsThroughDelegation() {
        // Given the team address book holds a contact and Alice is a reader
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        // When Alice looks up the email of that contact across her address books
        JsonNode response = cardDavClient.getContactsByEmail(alice, CONTACT_EMAIL)
            .requireStatus(SC_OK).json();

        // Then the contact is found through her copy
        assertThat(Streams.stream(response.path("_embedded").path("dav:item").elements())
            .map(book -> book.path("_links").path("self").path("href").asText()))
            .containsExactly(delegatedBookPath(alice) + "/" + uid + ".vcf");
    }

    private String givenBobSubscribedToPublicTeamAddressBook() {
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.subscribeToAddressBook(bob, "team-sub", teamAddressBook.sourceHref(), "Team subscription"))
            .isEqualTo(SC_CREATED);
        return uid;
    }

    private String bookPath(BookUrl url) {
        return switch (url) {
            case CANONICAL -> teamAddressBook.path();
            case DELEGATED -> delegatedBookPath(alice);
        };
    }

    private String delegatedBookPath(OpenPaasUser user) {
        return cardDavClient.findAddressBookBySource(user, teamAddressBook.sourceHref(), "shared=true")
            .map(book -> StringUtils.removeEnd(book.path("_links").path("self").path("href").asText(), ".json"))
            .orElseThrow(() -> new AssertionError("No delegated team address book for " + user.email()));
    }
}
