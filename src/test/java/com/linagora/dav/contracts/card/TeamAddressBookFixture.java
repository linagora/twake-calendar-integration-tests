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

import java.nio.charset.StandardCharsets;

/** Shared request bodies and contact data for the team address book contracts. */
final class TeamAddressBookFixture {
    enum BookUrl {
        CANONICAL,
        DELEGATED
    }

    static final int ACCESS_NOACCESS = 4;
    static final String CONTACT_EMAIL = "partner@example.org";
    static final String ALL_LISTINGS = "personal=true&shared=true&subscribed=true";
    static final String ADDRESS_BOOK_QUERY = """
        <c:addressbook-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:carddav">
          <d:prop>
            <d:getetag/>
            <c:address-data/>
          </d:prop>
        </c:addressbook-query>""";
    static final String ADDRESS_BOOK_MULTIGET = """
        <c:addressbook-multiget xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:carddav">
          <d:prop>
            <d:getetag/>
            <c:address-data/>
          </d:prop>
          <d:href>%s</d:href>
        </c:addressbook-multiget>""";
    static final String SYNC_COLLECTION = """
        <d:sync-collection xmlns:d="DAV:">
          <d:sync-token/>
          <d:sync-level>1</d:sync-level>
          <d:prop>
            <d:getetag/>
          </d:prop>
        </d:sync-collection>""";

    private TeamAddressBookFixture() {
    }

    static byte[] vcard(String uid, String fullName) {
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
}
