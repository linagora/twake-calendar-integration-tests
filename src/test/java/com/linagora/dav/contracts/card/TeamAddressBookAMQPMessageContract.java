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
import static com.linagora.dav.TestUtil.awaitEvery500Millis;
import static com.linagora.dav.contracts.card.TeamAddressBookFixture.vcard;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.apache.http.HttpStatus.SC_CREATED;
import static org.apache.http.HttpStatus.SC_MULTI_STATUS;
import static org.apache.http.HttpStatus.SC_NO_CONTENT;
import static org.apache.http.HttpStatus.SC_OK;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.shaded.org.awaitility.core.ConditionFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.linagora.dav.AmqpTestHelper;
import com.linagora.dav.CardDavClient;
import com.linagora.dav.CardDavClient.Caller;
import com.linagora.dav.CardDavClient.DelegationRight;
import com.linagora.dav.DockerTwakeCalendarExtension;
import com.linagora.dav.OpenPaasUser;
import com.linagora.dav.TeamAddressBook;
import com.linagora.dav.TwakeCalendarProvisioningService;
import com.rabbitmq.client.Channel;

import net.javacrumbs.jsonunit.core.Option;

/** AMQP notifications for team contacts, the address book and its copies. */
public abstract class TeamAddressBookAMQPMessageContract {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Pattern SYNC_TOKEN = Pattern.compile("http://sabre\\.io/ns/sync/(\\d+)");
    private static final String TECHNICAL_PRINCIPAL = "principals/technicalUser";
    private static final String CONTACT_CREATED = "sabre:contact:created";
    private static final String CONTACT_UPDATED = "sabre:contact:updated";
    private static final String CONTACT_DELETED = "sabre:contact:deleted";
    private static final String ADDRESS_BOOK_DELETED = "sabre:addressbook:deleted";
    private static final String SUBSCRIPTION_DELETED = "sabre:addressbook:subscription:deleted";

    private final ConditionFactory awaitAtMost = awaitEvery500Millis().atMost(30, TimeUnit.SECONDS);

    private Caller technicalUser;
    private TeamAddressBook teamAddressBook;
    private OpenPaasUser alice;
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
        carol = provisioningService.createUser("carol_" + UUID.randomUUID(), domainName).block();
    }

    @Test
    void teamAddressBookDeletionShouldPublishSourceAndDelegatedCopyMessages() throws IOException {
        // Given the team address book is shared with Alice and Carol, with separate queues for source and copy deletions
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), carol, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String teamPath = teamAddressBook.path().substring(1);
        String aliceCopy = delegatedBookPath(alice).substring(1);
        String carolCopy = delegatedBookPath(carol).substring(1);
        BlockingQueue<JsonNode> addressBookMessages = listenToFreshQueue(ADDRESS_BOOK_DELETED);
        BlockingQueue<JsonNode> subscriptionMessages = listenToFreshQueue(SUBSCRIPTION_DELETED);

        // When the team address book is deleted
        assertThat(cardDavClient.deleteAddressBook(technicalUser, teamAddressBook.path()).statusCode())
            .isEqualTo(SC_NO_CONTENT);
        provisioningService.deleteTeamAddressBookDocument(teamAddressBook).block();

        // Then the source deletion is published on the address book exchange, owned by the team principal
        List<JsonNode> sourceMessages = awaitMessages(addressBookMessages, 1, teamPath::equals);
        assertThatJson(OBJECT_MAPPER.valueToTree(sourceMessages).toString())
            .when(Option.IGNORING_EXTRA_FIELDS)
            .isEqualTo("""
                [{"path": "${teamPath}", "owner": "${owner}"}]
                """
                .replace("${teamPath}", teamPath)
                .replace("${owner}", teamAddressBook.principal()));

        // And each delegated copy deletion is published on the subscription exchange
        List<JsonNode> copyMessages = awaitMessages(subscriptionMessages, 2, List.of(aliceCopy, carolCopy)::contains);
        assertThatJson(OBJECT_MAPPER.valueToTree(copyMessages).toString())
            .when(Option.IGNORING_ARRAY_ORDER, Option.IGNORING_EXTRA_FIELDS)
            .isEqualTo("""
                [
                  {"path": "${aliceCopy}"},
                  {"path": "${carolCopy}"}
                ]
                """
                .replace("${aliceCopy}", aliceCopy)
                .replace("${carolCopy}", carolCopy));
    }

    @Test
    void teamContactCreationWithTechnicalTokenShouldPublishSourceAndDelegatedCopyMessages() throws IOException {
        // Given the team address book is shared with Alice, and a queue listening to the created contacts
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        BlockingQueue<JsonNode> queue = listenToFreshQueue(CONTACT_CREATED);
        String uid = UUID.randomUUID().toString();

        // When a technical token creates a contact in the team address book
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);

        // Then one message identifies the team address book and its owner, one the copy of Alice and its source
        List<JsonNode> messages = awaitMessages(queue, 2, path -> path.endsWith("/" + uid + ".vcf"));
        ObjectNode[] expectedMessages = teamAndCopyMessages(
            uid, vcard(uid, "Partner"), List.of(alice), syncToken(), etag(uid));
        assertExactMessages(messages, TECHNICAL_PRINCIPAL, expectedMessages);
    }

    @Test
    void teamContactCreationThroughDelegationShouldPublishSourceAndDelegatedCopyMessages() throws IOException {
        // Given Alice is a writer and Carol a reader of the team address book, and a queue listening to the created contacts
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), carol, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        BlockingQueue<JsonNode> queue = listenToFreshQueue(CONTACT_CREATED);
        String uid = UUID.randomUUID().toString();

        // When Alice creates a contact through her copy
        assertThat(cardDavClient.upsertContact(as(alice), delegatedBookPath(alice), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);

        // Then one message identifies the team address book and its owner, then one each copy and its source
        List<JsonNode> messages = awaitMessages(queue, 3, path -> path.endsWith("/" + uid + ".vcf"));
        ObjectNode[] expectedMessages = teamAndCopyMessages(
            uid, vcard(uid, "Partner"), List.of(alice, carol), syncToken(), etag(uid));
        assertExactMessages(messages, "principals/users/" + alice.id(), expectedMessages);
    }

    @Test
    void teamContactUpdateThroughCanonicalUrlShouldPublishMessagesWithOldCardData() throws IOException {
        // Given the team address book holds a contact, Alice is a writer and Carol a reader, and a queue listening to the updated contacts
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), carol, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        BlockingQueue<JsonNode> queue = listenToFreshQueue(CONTACT_UPDATED);

        // When Alice updates the contact through the canonical URL
        assertThat(cardDavClient.upsertContact(as(alice), teamAddressBook.path(), uid, vcard(uid, "Partner Updated")))
            .isEqualTo(SC_NO_CONTENT);

        // Then the messages carry the new and the old card data, the current sync token and the new etag
        long tokenAfterUpdate = syncToken();
        List<JsonNode> messages = awaitMessages(queue, 3, path -> path.endsWith("/" + uid + ".vcf"));
        ObjectNode[] expectedMessages = teamAndCopyMessages(
            uid, vcard(uid, "Partner Updated"), List.of(alice, carol), tokenAfterUpdate, etag(uid));
        String oldCardData = new String(vcard(uid, "Partner"), StandardCharsets.UTF_8);
        for (ObjectNode message : expectedMessages) {
            message.put("oldcarddata", oldCardData);
        }
        assertExactMessages(messages, "principals/users/" + alice.id(), expectedMessages);
    }

    @Test
    void teamContactDeletionThroughDelegationShouldPublishSourceAndDelegatedCopyMessages() throws IOException {
        // Given the team address book holds a contact, Alice is a writer and Carol a reader, and a queue listening to the deleted contacts
        String uid = UUID.randomUUID().toString();
        assertThat(cardDavClient.upsertContact(technicalUser, teamAddressBook.path(), uid, vcard(uid, "Partner")))
            .isEqualTo(SC_CREATED);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), alice, DelegationRight.READ_WRITE.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        assertThat(cardDavClient.grantDelegation(technicalUser, teamAddressBook.path(), carol, DelegationRight.READ.getValue()))
            .isEqualTo(SC_NO_CONTENT);
        String etagBeforeDeletion = etag(uid);
        BlockingQueue<JsonNode> queue = listenToFreshQueue(CONTACT_DELETED);

        // When Alice deletes the contact through her copy
        assertThat(cardDavClient.deleteContact(as(alice), delegatedBookPath(alice), uid))
            .isEqualTo(SC_NO_CONTENT);

        // Then the messages carry the deleted card data and etag, and the sync token following the deletion
        List<JsonNode> messages = awaitMessages(queue, 3, path -> path.endsWith("/" + uid + ".vcf"));
        ObjectNode[] expectedMessages = teamAndCopyMessages(
            uid, vcard(uid, "Partner"), List.of(alice, carol), syncToken(), etagBeforeDeletion);
        assertExactMessages(messages, "principals/users/" + alice.id(), expectedMessages);
    }

    private String delegatedBookPath(OpenPaasUser user) {
        return cardDavClient.findAddressBookBySource(user, teamAddressBook.sourceHref(), "shared=true")
            .map(book -> StringUtils.removeEnd(book.path("_links").path("self").path("href").asText(), ".json"))
            .orElseThrow(() -> new AssertionError("No delegated team address book for " + user.email()));
    }

    private ObjectNode[] teamAndCopyMessages(String uid, byte[] vcard, List<OpenPaasUser> members, long syncToken, String etag) {
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(cardMessage(teamAddressBook.cardMessagePath(uid), teamAddressBook.principal(), vcard, syncToken, etag));
        for (OpenPaasUser member : members) {
            String copyCardPath = delegatedBookPath(member).substring(1) + "/" + uid + ".vcf";
            ObjectNode copyMessage = cardMessage(copyCardPath, "principals/users/" + member.id(), vcard, syncToken, etag);
            copyMessage.put("sourcePath", teamAddressBook.cardMessagePath(uid));
            messages.add(copyMessage);
        }
        return messages.toArray(ObjectNode[]::new);
    }

    private ObjectNode cardMessage(String path, String owner, byte[] vcard, long syncToken, String etag) {
        return OBJECT_MAPPER.createObjectNode()
            .put("path", path)
            .put("owner", owner)
            .put("carddata", new String(vcard, StandardCharsets.UTF_8))
            .put("syncToken", syncToken)
            .put("etag", etag);
    }

    private void assertExactMessages(List<JsonNode> actual, String connectedUser, ObjectNode... expected) {
        ArrayNode expectedMessages = OBJECT_MAPPER.createArrayNode();
        Arrays.stream(expected)
            .map(message -> message.deepCopy().put("connectedUser", connectedUser))
            .forEach(expectedMessages::add);
        assertThatJson(OBJECT_MAPPER.valueToTree(actual).toString())
            .when(Option.IGNORING_ARRAY_ORDER)
            .isEqualTo(expectedMessages.toString());
    }

    private long syncToken() {
        String response = cardDavClient.propfind(technicalUser, teamAddressBook.path(), 0, """
                <d:propfind xmlns:d="DAV:">
                  <d:prop>
                    <d:sync-token/>
                  </d:prop>
                </d:propfind>
                """)
            .requireStatus(SC_MULTI_STATUS).body();

        Matcher matcher = SYNC_TOKEN.matcher(response);
        assertThat(matcher.find())
            .as("sync token in %s", response)
            .isTrue();
        return Long.parseLong(matcher.group(1));
    }

    private String etag(String uid) {
        return cardDavClient.getContact(technicalUser, teamAddressBook.path(), uid)
            .requireStatus(SC_OK).headers().get("ETag");
    }

    private BlockingQueue<JsonNode> listenToFreshQueue(String exchange) throws IOException {
        Channel channel = dockerExtension().getChannel();
        String queue = channel.queueDeclare().getQueue();
        channel.queueBind(queue, exchange, "");
        return AmqpTestHelper.listenToQueue(channel, queue);
    }

    private List<JsonNode> awaitMessages(BlockingQueue<JsonNode> queue, int expectedCount, Predicate<String> pathFilter) {
        // Exchanges are shared within the JVM, so only inspect messages belonging to this test.
        return awaitAtMost.until(
            () -> queue.stream()
                .filter(message -> pathFilter.test(message.path("path").asText()))
                .toList(),
            messages -> messages.size() == expectedCount);
    }
}
