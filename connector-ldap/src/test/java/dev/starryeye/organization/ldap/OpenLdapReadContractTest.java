package dev.starryeye.organization.ldap;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldif.LDIFReader;
import dev.starryeye.organization.core.model.DirectorySnapshot;
import dev.starryeye.organization.ldap.fixture.EmbeddedLdapListener;
import dev.starryeye.organization.ldap.fixture.OpenLdapContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 두 전략의 읽기가 실제 OpenLDAP 에서 임베디드 서버와 같은 그림을 내는지 본다(설계 2026-12-03 §5 C1·C2·C3. C7 은 {@code OpenLdapHiddenLockAttributeTest} 다).
 * 임베디드 서버는 관대해서 쪽마다 새 커넥션 같은 결함을 가렸다(2026-09-07, bae27c6) — 같은 시드를 두 서버에 넣고 그림을 견준다.
 *
 * <p>시드는 두 트리다. groupOfNames 트리({@code ou=people}·{@code ou=groups})와 DIT 트리({@code ou=company})가 서로의 검색 베이스 밖에 있다.
 */
@Testcontainers
class OpenLdapReadContractTest {

    private static final String UUID_꼴 = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    @Container
    static final OpenLdapContainer LDAP = new OpenLdapContainer();

    @BeforeAll
    static void 시드를_넣는다() {
        LDAP.시드를_넣는다(시드());
    }

    private static String 시드() {
        return """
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

                dn: cn=G1,ou=groups,dc=example,dc=com
                objectClass: groupOfNames
                cn: G1
                description: 조직 1
                member: uid=u1,ou=people,dc=example,dc=com
                member: uid=u2,ou=people,dc=example,dc=com
                member: cn=G2,ou=groups,dc=example,dc=com

                dn: cn=G2,ou=groups,dc=example,dc=com
                objectClass: groupOfNames
                cn: G2
                description: 조직 2
                member: uid=u3,ou=people,dc=example,dc=com

                dn: cn=G3,ou=groups,dc=example,dc=com
                objectClass: groupOfNames
                cn: G3
                description: 조직 3
                member: uid=u4,ou=people,dc=example,dc=com
                member: uid=u5,ou=people,dc=example,dc=com

                dn: ou=company,dc=example,dc=com
                objectClass: organizationalUnit
                ou: company
                description: 회사

                dn: ou=A,ou=company,dc=example,dc=com
                objectClass: organizationalUnit
                ou: A
                description: 조직 A

                dn: ou=B,ou=A,ou=company,dc=example,dc=com
                objectClass: organizationalUnit
                ou: B
                description: 조직 B

                dn: ou=C,ou=company,dc=example,dc=com
                objectClass: organizationalUnit
                ou: C
                description: 조직 C

                """
                + 사람("u1", "ou=people", null)
                + 사람("u2", "ou=people", "000001010000Z")
                + 사람("u3", "ou=people", "20261201000000Z")
                + 사람("u4", "ou=people", null)
                + 사람("u5", "ou=people", null)
                + 사람("d1", "ou=A,ou=company", null)
                + 사람("d2", "ou=B,ou=A,ou=company", "000001010000Z")
                + 사람("d3", "ou=C,ou=company", null)
                + 사람("d4", "ou=B,ou=A,ou=company", null)
                + 사람("d5", "ou=C,ou=company", null);
    }

    private static String 사람(String uid, String 부모, String 잠금) {
        return """
                dn: uid=%1$s,%2$s,dc=example,dc=com
                objectClass: inetOrgPerson
                uid: %1$s
                cn: %1$s
                sn: %1$s
                displayName: 직원 %1$s
                mail: %1$s@example.com
                %3$s

                """.formatted(uid, 부모, 잠금 == null ? "description: 직원" : "pwdAccountLockedTime: " + 잠금);
    }

    private static LdapProperties 실제_설정(LdapProperties properties) {
        OpenLdapSupport.서비스_계정으로(LDAP, properties);
        properties.setPageSize(2);
        return properties;
    }

    private static DirectorySnapshot 읽는다(LdapProperties properties) {
        return new LdapDirectorySnapshotSource(
                OpenLdapSupport.템플릿(properties), OpenLdapSupport.전략(properties), properties)
                .fetchAll().block(Duration.ofMinutes(1));
    }

    /** 같은 시드를 임베디드 서버에 넣고, 접속(주소·관리자 자격)만 바꾼 설정으로 읽는다. 설정의 나머지는 호출자가 정한 그대로다. */
    private static DirectorySnapshot 임베디드로_읽는다(LdapProperties properties) throws Exception {
        InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(OpenLdapContainer.BASE_DN);
        config.setSchema(null);
        config.addAdditionalBindCredentials(OpenLdapContainer.ADMIN_DN, OpenLdapContainer.ADMIN_PASSWORD);
        config.setListenerConfigs(EmbeddedLdapListener.리스너("contract"));
        InMemoryDirectoryServer server = new InMemoryDirectoryServer(config);
        server.importFromLDIF(true, new LDIFReader(new ByteArrayInputStream(시드().getBytes(StandardCharsets.UTF_8))));
        server.startListening();
        try {
            properties.setUrls(List.of(EmbeddedLdapListener.접속_주소(server)));
            properties.setBaseDn(OpenLdapContainer.BASE_DN);
            properties.setBindDn(OpenLdapContainer.ADMIN_DN);
            properties.setBindPassword(OpenLdapContainer.ADMIN_PASSWORD);
            properties.setPageSize(2);
            properties.setRetryMinBackoff(Duration.ofMillis(10));
            properties.setRetryMaxBackoff(Duration.ofMillis(50));
            return 읽는다(properties);
        } finally {
            server.shutDown(true);
        }
    }

    private static LdapProperties dit_설정(LdapProperties properties) {
        properties.setStrategy("dit");
        properties.getDit().setRootDn("ou=company");
        return properties;
    }

    @Test
    void groupOfNames_를_임베디드_서버와_같은_그림으로_읽는다() throws Exception {
        // given — 이름기반(), pageSize 2. OpenLDAP 은 서비스 계정, 임베디드는 관리자
        LdapProperties 실제_설정 = 실제_설정(EmbeddedLdapSupport.이름기반());

        // when
        DirectorySnapshot 실제 = 읽는다(실제_설정);
        DirectorySnapshot 임베디드 = 임베디드로_읽는다(EmbeddedLdapSupport.이름기반());

        // then
        assertThat(실제).isEqualTo(임베디드);
        assertThat(실제.users()).hasSize(5);
        assertThat(실제.groups()).hasSize(3);
    }

    @Test
    void DIT_를_임베디드_서버와_같은_그림으로_읽는다() throws Exception {
        // given — 이름기반(), setStrategy("dit"), getDit().setRootDn("ou=company"), pageSize 2
        LdapProperties 실제_설정 = 실제_설정(dit_설정(EmbeddedLdapSupport.이름기반()));

        // when
        DirectorySnapshot 실제 = 읽는다(실제_설정);
        DirectorySnapshot 임베디드 = 임베디드로_읽는다(dit_설정(EmbeddedLdapSupport.이름기반()));

        // then
        assertThat(실제).isEqualTo(임베디드);
        assertThat(실제.users()).hasSize(5);
    }

    @Test
    void 기본_id_는_서버가_만든_entryUUID_이고_다시_읽어도_같다() {
        // given — 운영 기본값(entryUUID), pageSize 2, groupOfNames
        LdapProperties properties = 실제_설정(new LdapProperties());

        // when
        DirectorySnapshot 첫째 = 읽는다(properties);
        DirectorySnapshot 둘째 = 읽는다(properties);

        // then
        assertThat(첫째.users().keySet()).hasSize(5).allMatch(id -> id.matches(UUID_꼴));
        assertThat(첫째.groups().keySet()).hasSize(3).allMatch(id -> id.matches(UUID_꼴));
        assertThat(둘째).isEqualTo(첫째);
    }

    @Test
    void ppolicy_영구_잠금만_비활성이다() {
        // given — 이름기반(), groupOfNames, 서비스 계정
        LdapProperties properties = 실제_설정(EmbeddedLdapSupport.이름기반());

        // when
        DirectorySnapshot snapshot = 읽는다(properties);

        // then
        assertThat(snapshot.users().get("u2").active()).isFalse();
        assertThat(snapshot.users().get("u3").active()).as("시각 값은 일시 잠금이라 활성").isTrue();
        assertThat(snapshot.users().get("u1").active()).as("속성이 없으면 활성").isTrue();
    }
}
