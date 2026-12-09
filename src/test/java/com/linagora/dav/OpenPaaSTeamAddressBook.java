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

/**
 * A team address book: the single address book {@code addressbooks/{id}/{id}} of the principal
 * {@code principals/team-addressbooks/{id}}, which belongs to a domain and not to a user.
 */
public record OpenPaaSTeamAddressBook(String id, String displayName, String domainId, String domainName) {

    public String principal() {
        return "principals/team-addressbooks/" + id;
    }

    /** The home of the team principal, {@code /addressbooks/{id}}. */
    public String homePath() {
        return "/addressbooks/" + id;
    }

    /** The canonical URL of the team address book, {@code /addressbooks/{id}/{id}}. */
    public String path() {
        return homePath() + "/" + id;
    }

    /** The {@code openpaas:source} the copies of the sharees point to. */
    public String sourceHref() {
        return path() + ".json";
    }

    /** The path of a card of the team address book, as published in AMQP messages. */
    public String cardMessagePath(String uid) {
        return path().substring(1) + "/" + uid + ".vcf";
    }
}
