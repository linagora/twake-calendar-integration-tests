# Decisions

Decisions taken on twake-calendar-integration-tests, oldest first. Append only: a decision that changes gets a new entry that replaces the old one and cites it. Entry format: the `twake-decisions` skill of [linagora/twake-guidelines](https://github.com/linagora/twake-guidelines/blob/main/skills/twake-decisions/SKILL.md).

Categories: UX, UI, Product, Architecture, Infra, Tech.

## 2026-11-24, [Product] A resource's participation status is never taken from the organizer

- Decision: the copy of an event delivered to a resource keeps the resource's own PARTSTAT (NEEDS-ACTION on creation) whatever the organizer wrote for it; only the resource side (its administrators, or the side service's auto-accept through the technical token) sets it. The contracts assert NEEDS-ACTION in the resource's copy and in the `resource:calendar:event:created` message when the organizer sends another value.
- Decided by: Benoit Tellier, [linagora/esn-sabre#912](https://github.com/linagora/esn-sabre/issues/912), fixed by [linagora/esn-sabre#913](https://github.com/linagora/esn-sabre/pull/913)
- Why: an organizer who is not an administrator of a room could otherwise book it, or turn an administrator's decline back into an acceptance, by writing PARTSTAT=ACCEPTED for it.
- Scope: CalDAV scheduling of resources (CalDavContract, ResourceAMQPMessageContract).

## 2026-11-24, [Product] A calendar share request carrying an owner access level answers 400

- Decision: a share request that grants a sharee an owner access level (`<D:shared-owner/>` or `<D:not-shared/>` in an XML `share-resource`) answers 400, whether the owner or a delegated administrator sends it, and creates no calendar instance. A sharee only ever holds read, read-write, administration, free/busy or no access. The contract asserts the 400, the unchanged calendar lists, and that the same route still shares at `<D:read/>`.
- Decided by: Benoit Tellier, [linagora/esn-sabre#911](https://github.com/linagora/esn-sabre/pull/911)
- Why: a sharee instance stored at an owner level acted as a second owner instance: full owner ACL, and deleting it destroyed the whole calendar.
- Scope: CalDAV calendar sharing (CalDavDelegationContract).

## 2026-11-24, [Product] A sync token the server never issued is refused

- Decision: a `sync-collection` REPORT whose token is above the collection's current one, or is not a number, answers 403 with the `DAV:valid-sync-token` precondition, on calendars and on address books alike. The contracts assert it for tokens `999999`, `abc` and `-1`.
- Decided by: Benoit Tellier, [linagora/esn-sabre#911](https://github.com/linagora/esn-sabre/pull/911)
- Why: the server used to answer such a token "nothing changed" (calendars) or "everything since 0" (address books), so a client holding a token from a restored database or another collection was told it was up to date and missed changes. Clients must restart a full sync on this 403 (RFC 6578 section 3.2).
- Scope: WebDAV sync of calendars and address books (CalDavContract, CardDavContract).

## 2026-11-24, [Product] A multiget answers 404 per unknown href

- Decision: a `calendar-multiget` or `addressbook-multiget` returns a response with a 404 status for each href that names no resource, its collection missing included, next to the responses of the found ones; the report never fails as a whole for it.
- Decided by: Benoit Tellier, [linagora/esn-sabre#911](https://github.com/linagora/esn-sabre/pull/911)
- Why: RFC 4791 section 7.9 and RFC 6352 section 8.7. Before, an unknown href got no response at all, so a syncing client could not tell a deleted object from a dropped answer, and an href of a deleted collection failed the whole report with 404. Clients must read the 404 response as "this object is gone".
- Scope: CalDAV and CardDAV multiget REPORTs (CalDavContract, CardDavContract).

## 2026-11-27, [Product] Default directory ACLs follow current domain membership

- Decision: the default domain-members ACL grants member privileges to the domain principal instead of enumerating users, so saving and restoring it follows current membership while administrator privileges follow the current role.
- Decided by: repository owner, Codex chat, 2026-11-27, accepting [the review of esn-sabre#933](https://github.com/linagora/esn-sabre/pull/933#discussion_r4711464819).
- Why: a fixed list of user ACEs excludes future members and grows with the domain's user count.
- Scope: esn-sabre group address books, DOMAIN-MEMBERS.md and DomainAddressBookContract; explicit user grants remain individual grants.

## 2026-11-30, [Product] JSON directory ACLs report member read access

- Decision: JSON PROPFIND of the domain-members address book reports an ordinary member's read grant whether it is assigned directly or through the domain principal.
- Decided by: repository owner, Codex chat, 2026-11-30, requesting a contract test that passes before esn-sabre#933 and fails with it.
- Why: a readable directory must not return an empty ACL to its member merely because the grant uses domain membership.
- Scope: DomainAddressBookContract and esn-sabre JSON CardDAV ACL filtering.

## 2026-12-03, [Product] A contact is found by any of its emails

- Decision: `?email=` on a contact listing finds a contact by any of its EMAIL properties, not only the preferred one. The match ignores case and a leading `mailto:`. The contract asserts both emails of a two-email contact, and a `mailto:` email looked up bare. This replaces the "preferred email only" rule of [linagora/esn-sabre#578](https://github.com/linagora/esn-sabre/issues/578).
- Decided by: repository owner, [linagora/esn-sabre#958](https://github.com/linagora/esn-sabre/issues/958), fixed by [linagora/esn-sabre#959](https://github.com/linagora/esn-sabre/pull/959)
- Why: Twake Mail asks whether an address is already a contact before collecting it. A contact whose matching email is not the preferred one, or is stored as `mailto:`, was not found, so a duplicate got collected.
- Scope: CardDAV JSON contact lookup by email, on one address book and across all the address books of a user (CardAddressBookListingContract, CardAggregatedListingContract).

## 2026-12-09, [Tech] Team address books are provisioned through their MongoDB document and a technical token

- Decision: TeamAddressBookContract creates a team address book the way esn-sabre documents the side service must: it inserts the `team_addressbooks` document (`_id`, `displayName`, `domainId`) in the ESN database, then lists its home with a technical token of its domain, which creates `addressbooks/{id}/{id}`. Members are granted, changed and revoked through the `dav:share-resource` JSON route with a technical token (`dav:share-access` 2, 3, 5, and 4 to revoke). Deletion is `DELETE /addressbooks/{id}/{id}` with a technical token, then removal of the document. Each test uses its own domain, so listings are only checked for the presence or absence of its team address book. No test authenticates as the team principal: a team address book has no address and cannot be impersonated.
- Decided by: proposed by the pull request closing [#465](https://github.com/linagora/twake-calendar-integration-tests/issues/465), which leaves the provisioning approach open, pending maintainer review.
- Why: the side service has no team address book API yet ([twake-calendar-side-service#1680](https://github.com/linagora/twake-calendar-side-service/issues/1680)); team calendars are provisioned through its webadmin, which should replace the MongoDB insertion once such a route exists. The contract depends on [linagora/esn-sabre#994](https://github.com/linagora/esn-sabre/pull/994), and fails against esn-sabre images without it.
- Scope: TeamAddressBookContract, TwakeCalendarProvisioningService.createTeamAddressBook.
