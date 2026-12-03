package dev.starryeye.organization.ldap;

import dev.starryeye.organization.core.port.DirectoryAccountSource.AccountState;
import dev.starryeye.organization.core.port.DirectoryReadException;
import dev.starryeye.organization.ldap.fixture.OpenLdapContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 한 사람 읽기({@link LdapDirectoryAccountSource})가 실제 OpenLDAP 에서도 같은 판정을 내는지 본다(설계 2026-12-03 §5 C4·C5, §1.1 P4·P5).
 * 실제 서버는 {@code (uid=kim)} 에 대소문자만 다른 엔트리를 둘 다 돌려주고, 틀린 비밀번호는 실제 서버 문구로 실패한다.
 */
@Testcontainers
class OpenLdapAccountReadContractTest {

    private static final Duration 초30 = Duration.ofSeconds(30);
    private static final String KIM_DN = "uid=kim,ou=people,dc=example,dc=com";
    private static final String 대문자_KIM_DN = "uid=Kim,ou=sub,ou=people,dc=example,dc=com";
    private static final String LEE_DN = "uid=lee,ou=people,dc=example,dc=com";

    @Container
    static final OpenLdapContainer LDAP = new OpenLdapContainer();

    @BeforeAll
    static void 시드를_넣는다() {
        LDAP.시드를_넣는다("""
                dn: dc=example,dc=com
                objectClass: dcObject
                objectClass: organization
                dc: example
                o: Example Corp

                dn: ou=people,dc=example,dc=com
                objectClass: organizationalUnit
                ou: people

                dn: ou=sub,ou=people,dc=example,dc=com
                objectClass: organizationalUnit
                ou: sub

                dn: ou=groups,dc=example,dc=com
                objectClass: organizationalUnit
                ou: groups

                dn: cn=G1,ou=groups,dc=example,dc=com
                objectClass: groupOfNames
                cn: G1
                description: 조직 1
                member: uid=kim,ou=people,dc=example,dc=com
                member: uid=lee,ou=people,dc=example,dc=com
                member: uid=Kim,ou=sub,ou=people,dc=example,dc=com

                dn: uid=kim,ou=people,dc=example,dc=com
                objectClass: inetOrgPerson
                uid: kim
                cn: kim
                sn: kim
                pwdAccountLockedTime: 000001010000Z

                dn: uid=lee,ou=people,dc=example,dc=com
                objectClass: inetOrgPerson
                uid: lee
                cn: lee
                sn: lee
                description: 직원

                dn: uid=Kim,ou=sub,ou=people,dc=example,dc=com
                objectClass: inetOrgPerson
                uid: Kim
                cn: Kim
                sn: Kim
                description: 직원

                """);
    }

    private static LdapDirectoryAccountSource 원천(LdapProperties properties) {
        return new LdapDirectoryAccountSource(
                List.of(OpenLdapSupport.템플릿(properties)), OpenLdapSupport.전략(properties));
    }

    private static LdapProperties 서비스_계정_설정() {
        return OpenLdapSupport.서비스_계정으로(LDAP, EmbeddedLdapSupport.이름기반());
    }

    @Test
    void 대소문자만_다른_두_엔트리는_요청_id_와_정확히_같은_쪽으로_판정한다() {
        // given — 서버는 (uid=kim) 에 kim(막힘)과 Kim(활성)을 둘 다 돌려준다(대소문자 무시)
        LdapDirectoryAccountSource source = 원천(서비스_계정_설정());

        // when
        AccountState 소문자 = source.accountState("kim", KIM_DN).block(초30);
        AccountState 대문자 = source.accountState("Kim", 대문자_KIM_DN).block(초30);

        // then
        assertThat(소문자).isEqualTo(AccountState.BLOCKED);
        assertThat(대문자).isEqualTo(AccountState.ACTIVE);
    }

    @Test
    void 활성과_없음을_가린다() {
        // given
        LdapDirectoryAccountSource source = 원천(서비스_계정_설정());

        // when
        AccountState 활성 = source.accountState("lee", LEE_DN).block(초30);
        AccountState 없음 = source.accountState("gone", "uid=gone,ou=people,dc=example,dc=com").block(초30);

        // then
        assertThat(활성).isEqualTo(AccountState.ACTIVE);
        assertThat(없음).isEqualTo(AccountState.ABSENT);
    }

    @Test
    void 틀린_비밀번호는_실제_서버_문구에서_결과_코드_49_를_읽는다() {
        // given — 서비스 계정 DN 에 비밀번호 "wrong-password"
        LdapProperties properties = 서비스_계정_설정();
        properties.setBindPassword("wrong-password");
        LdapDirectoryAccountSource source = 원천(properties);

        // when, then
        assertThatThrownBy(() -> source.accountState("lee", LEE_DN).block(초30))
                .isInstanceOf(DirectoryReadException.class)
                .hasMessage("디렉터리에서 직원을 읽지 못했습니다(AuthenticationException, LDAP 결과 코드 49)")
                .cause().isInstanceOf(LdapFailureSummary.class)
                .hasMessage("org.springframework.ldap.AuthenticationException (LDAP 결과 코드 49)");
    }
}
