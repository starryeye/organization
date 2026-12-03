package dev.starryeye.organization.ldap;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.starryeye.organization.core.model.DirectorySnapshot;
import dev.starryeye.organization.ldap.fixture.OpenLdapContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 실제 OpenLDAP 컨테이너가 임베디드 서버가 보여 주지 못하는 서버 쪽 의미를 지키는지 본다(설계 2026-12-03 §1.1 P1·P2·P7).
 *
 * <p>일반 계정은 서버의 페이징 합계 한도({@code size.prtotal}, 기본 500)에 걸려 500명에서 코드 4 로 끊긴다. 서비스 계정은 그 줄을 풀어 둔다 —
 * 운영이 거는 설정이다.
 */
@Testcontainers
class OpenLdapContainerTest {

    private static final int 직원_수 = 600;

    @Container
    static final OpenLdapContainer LDAP = new OpenLdapContainer();

    @BeforeAll
    static void 시드를_넣는다() {
        LDAP.시드를_넣는다(시드());
    }

    private static String 시드() {
        StringBuilder ldif = new StringBuilder("""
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

                """);
        for (int i = 0; i < 직원_수; i++) {
            String uid = "u%03d".formatted(i);
            ldif.append("""
                    dn: uid=%1$s,ou=people,dc=example,dc=com
                    objectClass: inetOrgPerson
                    uid: %1$s
                    cn: %1$s
                    sn: %1$s
                    displayName: 직원 %1$s
                    mail: %1$s@example.com

                    """.formatted(uid));
        }
        String members = IntStream.range(0, 직원_수)
                .mapToObj(i -> "member: uid=u%03d,ou=people,dc=example,dc=com".formatted(i))
                .collect(Collectors.joining("\n"));
        ldif.append("""
                dn: cn=G1,ou=groups,dc=example,dc=com
                objectClass: groupOfNames
                cn: G1
                description: 조직 1
                %s
                """.formatted(members));
        return ldif.toString();
    }

    private static LdapProperties 설정() {
        LdapProperties properties = OpenLdapSupport.서비스_계정으로(LDAP, EmbeddedLdapSupport.이름기반());
        properties.setPageSize(100);
        return properties;
    }

    private static LdapDirectorySnapshotSource 읽기(LdapProperties properties) {
        return new LdapDirectorySnapshotSource(
                OpenLdapSupport.템플릿(properties), OpenLdapSupport.전략(properties), properties);
    }

    @Test
    void 도커_컴포즈와_같은_이미지다() throws IOException {
        // when
        String compose = Files.readString(Path.of("../docker-compose.yml"));

        // then
        assertThat(compose).contains("image: " + OpenLdapContainer.IMAGE);
    }

    @Test
    void 서비스_계정은_페이징으로_500명을_넘겨_다_읽는다() {
        // given
        LdapProperties properties = 설정();

        // when
        DirectorySnapshot snapshot = 읽기(properties).fetchAll().block(Duration.ofMinutes(1));

        // then
        assertThat(snapshot.users()).hasSize(직원_수);
    }

    @Test
    void 한도를_풀지_않은_계정은_500명에서_크게_실패한다() {
        // given
        String dn = LDAP.읽기_계정을_더한다("plain-reader", "plain-reader-password");
        LdapProperties properties = 설정();
        properties.setBindDn(dn);
        properties.setBindPassword("plain-reader-password");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Logger logger = (Logger) LoggerFactory.getLogger(LdapDirectorySnapshotSource.class);
        logger.addAppender(appender);
        try {
            LdapDirectorySnapshotSource source = 읽기(properties);

            // when, then
            assertThatThrownBy(() -> source.fetchAll().block(Duration.ofMinutes(1)))
                    .isInstanceOf(org.springframework.ldap.SizeLimitExceededException.class);
            assertThat(appender.list).noneMatch(e -> e.getFormattedMessage().contains("재시도"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void 멤버_없는_groupOfNames_는_실제_서버가_거절한다() {
        // when, then — 2026-09-07(bae27c6)에 임베디드 서버가 가린 스키마
        assertThatThrownBy(() -> LDAP.넣는다("""
                dn: cn=EMPTY,ou=groups,dc=example,dc=com
                objectClass: groupOfNames
                cn: EMPTY
                """))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("(65)");
    }
}
