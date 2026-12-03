package dev.starryeye.organization.ldap;

import dev.starryeye.organization.core.model.DirectorySnapshot;
import dev.starryeye.organization.ldap.fixture.OpenLdapContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 서비스 계정이 {@code pwdAccountLockedTime} 을 읽을 권한이 없으면 서버는 그 속성을 오류 없이 빼고 보낸다. 잠긴 사람이 활성으로 읽힌다 —
 * 재활성 가드의 전제("속성 없이 온다", 13 §3.12)를 실제 서버로 본다(설계 2026-12-03 §5 C7). 서버 설정(ACL)을 바꾸므로 자기 컨테이너를 쓴다.
 */
@Testcontainers
class OpenLdapHiddenLockAttributeTest {

    @Container
    static final OpenLdapContainer LDAP = new OpenLdapContainer();

    @BeforeAll
    static void 시드를_넣고_잠금_속성을_가린다() {
        LDAP.시드를_넣는다("""
                dn: dc=example,dc=com
                objectClass: dcObject
                objectClass: organization
                dc: example
                o: Example Corp

                dn: ou=people,dc=example,dc=com
                objectClass: organizationalUnit
                ou: people

                dn: ou=groups,dc=example,dc=com
                objectClass: organizationalUnit
                ou: groups

                dn: uid=u1,ou=people,dc=example,dc=com
                objectClass: inetOrgPerson
                uid: u1
                cn: u1
                sn: u1
                pwdAccountLockedTime: 000001010000Z

                dn: uid=u2,ou=people,dc=example,dc=com
                objectClass: inetOrgPerson
                uid: u2
                cn: u2
                sn: u2

                dn: cn=G1,ou=groups,dc=example,dc=com
                objectClass: groupOfNames
                cn: G1
                member: uid=u1,ou=people,dc=example,dc=com
                member: uid=u2,ou=people,dc=example,dc=com
                """);
        LDAP.설정을_고친다("""
                dn: olcDatabase={2}mdb,cn=config
                changetype: modify
                add: olcAccess
                olcAccess: {0}to attrs=pwdAccountLockedTime by dn.exact="%s" none by * read
                olcAccess: {1}to * by * read
                """.formatted(OpenLdapContainer.SERVICE_DN));
    }

    @Test
    void 잠금_속성을_못_읽으면_잠긴_사람이_오류_없이_활성으로_읽힌다() {
        // given — 이름기반(), groupOfNames, 서비스 계정
        LdapProperties properties = OpenLdapSupport.서비스_계정으로(LDAP, EmbeddedLdapSupport.이름기반());
        LdapDirectorySnapshotSource source = new LdapDirectorySnapshotSource(
                OpenLdapSupport.템플릿(properties), OpenLdapSupport.전략(properties), properties);

        // when
        DirectorySnapshot snapshot = source.fetchAll().block(Duration.ofMinutes(1));

        // then — 재활성 가드의 전제(13 §3.12 의 "속성 없이 온다")를 실제 서버에서 본다
        assertThat(snapshot.users().get("u1").active()).isTrue();
    }
}
