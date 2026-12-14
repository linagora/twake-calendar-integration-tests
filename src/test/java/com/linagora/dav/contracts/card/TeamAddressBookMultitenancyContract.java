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
import java.util.UUID;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.collect.Streams;
import com.linagora.dav.CardDavClient;
import com.linagora.dav.CardDavClient.Caller;
import com.linagora.dav.CardDavClient.DelegationRight;
import com.linagora.dav.DockerTwakeCalendarExtension;
import com.linagora.dav.OpenPaasUser;
import com.linagora.dav.TeamAddressBook;
import com.linagora.dav.TwakeCalendarProvisioningService;

import net.javacrumbs.jsonunit.core.Option;

/** Domain boundaries for discovery, delegation and public subscriptions. */
public abstract class TeamAddressBookMultitenancyContract {

    private Caller technicalUser;
    private TeamAddressBook teamAddressBook;
    private OpenPaasUser alice;
    private OpenPaasUser foreignUser;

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
        foreignUser = provisioningService.createUser("user_" + UUID.randomUUID(), "foreign-" + UUID.randomUUID() + ".test").block();
    }

    @Test
    void technicalTokenOfAnotherDomainShouldNotManageTheTeamAddressBookNorItsSharing() {
        // Given a technical token of another domain
        String foreignDomainId = provisioningService.createDomainIfNotExists("foreign-" + UUID.randomUUID() + ".test")
            .getObjectId("_id").toHexString();
        Caller foreignTechnicalUser = CardDavClient.withTechnicalToken(provisioningService.generateToken(foreignDomainId));

        // When it shares, renames or deletes the team address book, Then it is refused
        assertThat(cardDavClient.grantDelegation(foreignTechnicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.renameAddressBook(foreignTechnicalUser, teamAddressBook.path(), "Hijacked"))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.deleteAddressBook(foreignTechnicalUser, teamAddressBook.path()).statusCode())
            .isEqualTo(SC_FORBIDDEN);

        // And neither the name nor sharing has changed
        assertThat(cardDavClient.getAddressBooks(as(alice), "/addressbooks/" + alice.id(), "shared=true")
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
        JsonNode response = cardDavClient.getAddressBooks(technicalUser, teamAddressBook.homePath(), "personal=true")
            .requireStatus(SC_OK).json();
        JsonNode book = Streams.stream(response.path("_embedded").path("dav:addressbook").elements())
            .filter(candidate -> teamAddressBook.sourceHref().equals(candidate.path("_links").path("self").path("href").asText()))
            .findFirst().orElseThrow();
        assertThatJson(book.toString())
            .when(Option.IGNORING_EXTRA_FIELDS)
            .isEqualTo("""
                {"dav:name": "${displayName}"}
                """.replace("${displayName}", teamAddressBook.displayName()));
    }

    @Test
    void technicalTokenOfAnotherDomainShouldNotReadTheTeamAddressBook() {
        // Given a technical token of another domain
        String foreignDomainId = provisioningService.createDomainIfNotExists("foreign-" + UUID.randomUUID() + ".test")
            .getObjectId("_id").toHexString();
        Caller foreignTechnicalUser = CardDavClient.withTechnicalToken(provisioningService.generateToken(foreignDomainId));

        // When it reads the team address book or its home, Then it is refused
        assertThat(cardDavClient.getContacts(foreignTechnicalUser, teamAddressBook.path()).statusCode())
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getAddressBooks(foreignTechnicalUser, teamAddressBook.homePath(), "personal=true&shared=true").statusCode())
            .isEqualTo(SC_FORBIDDEN);
    }

    @Test
    void technicalTokenShouldNotShareWithCrossDomainUser() {
        // When a technical token of the domain shares the team address book with that user, Then it is refused
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), foreignUser, DelegationRight.READ.getValue()))
            .isEqualTo(SC_FORBIDDEN);

        // And that user gets no copy of it
        assertThat(cardDavClient.getAddressBooks(as(foreignUser), "/addressbooks/" + foreignUser.id(), ALL_LISTINGS)
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
    }

    @Test
    void sharingAdministratorShouldNotShareWithAUserOfAnotherDomain() {
        // Given Alice administrates the sharing of the team address book, and a user of another domain
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.ADMIN.getValue()))
            .isEqualTo(SC_NO_CONTENT);

        String delegatedPath = cardDavClient.findAddressBookBySource(alice, teamAddressBook.sourceHref(), "shared=true")
            .map(book -> StringUtils.removeEnd(book.path("_links").path("self").path("href").asText(), ".json"))
            .orElseThrow();

        // When Alice shares it with that user, Then she is refused
        assertThat(cardDavClient.grantDelegation(as(alice), delegatedPath, foreignUser, DelegationRight.READ.getValue()))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getAddressBooks(as(foreignUser), "/addressbooks/" + foreignUser.id(), ALL_LISTINGS)
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void userOfAnotherDomainShouldNotReadTheTeamAddressBook(boolean published) {
        // Given a team address book containing a contact, private or published
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        if (published) {
            assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
                .isEqualTo(SC_NO_CONTENT);
        }

        // When a user from another domain reads it, Then every read API refuses access without disclosing contact data
        List.of(
            cardDavClient.getContacts(as(foreignUser), teamAddressBook.path()),
            cardDavClient.getContact(as(foreignUser), teamAddressBook.path(), uid),
            cardDavClient.report(as(foreignUser), teamAddressBook.path(), ADDRESS_BOOK_QUERY),
            cardDavClient.report(as(foreignUser), teamAddressBook.path(), ADDRESS_BOOK_MULTIGET.formatted(teamAddressBook.path() + "/" + uid + ".vcf")),
            cardDavClient.report(as(foreignUser), teamAddressBook.path(), SYNC_COLLECTION))
            .forEach(response -> {
                assertThat(response.statusCode())
                    .as("read response: %s", response.body())
                    .isEqualTo(SC_FORBIDDEN);
                assertThat(response.body())
                    .doesNotContain("BEGIN:VCARD", CONTACT_EMAIL);
            });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void userOfAnotherDomainShouldNotDiscoverTheTeamAddressBook(boolean published) {
        // Given a private or published team address book
        if (published) {
            assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
                .isEqualTo(SC_NO_CONTENT);
        }

        // When a user from another domain lists address books, Then neither listing exposes the team address book
        assertThat(cardDavClient.getAddressBooks(as(foreignUser), "/addressbooks/" + foreignUser.id(), ALL_LISTINGS + "&public=true")
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
        assertThat(cardDavClient.getAddressBooks(as(foreignUser), teamAddressBook.homePath(), "personal=true&shared=true&public=true").statusCode())
            .isEqualTo(SC_FORBIDDEN);

        // And neither the address book homes nor principal discovery disclose it
        assertThat(cardDavClient.propfind(as(foreignUser), "/addressbooks/", 1, "")
            .requireStatus(SC_MULTI_STATUS).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
        assertThat(cardDavClient.propfind(as(foreignUser), "/" + teamAddressBook.principal(), 0, "").statusCode())
            .isIn(SC_FORBIDDEN, SC_NOT_FOUND);
        assertThat(cardDavClient.searchPrincipals(as(foreignUser), teamAddressBook.displayName())
            .requireStatus(SC_MULTI_STATUS).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
    }

    @Test
    void foreignUserShouldNotSubscribeToThePublishedTeamAddressBook() {
        // Given a public team address book and a user from another domain
        assertThat(cardDavClient.setPublishStatus(technicalUser, teamAddressBook.path(), true))
            .isEqualTo(SC_NO_CONTENT);

        // When that user subscribes, Then access is refused and no copy is listed
        assertThat(cardDavClient.subscribeToAddressBook(foreignUser, "team-sub", teamAddressBook.sourceHref(), "Team subscription"))
            .isEqualTo(SC_FORBIDDEN);
        assertThat(cardDavClient.getAddressBooks(as(foreignUser), "/addressbooks/" + foreignUser.id(), "subscribed=true")
            .requireStatus(SC_OK).body())
            .doesNotContain(teamAddressBook.id(), teamAddressBook.displayName());
    }
}
