package dev.starryeye.organization.ldap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.ldif.LDIFReader;
import dev.starryeye.organization.core.model.DirectorySnapshot;
import dev.starryeye.organization.core.port.DirectoryAccountSource.AccountState;
import dev.starryeye.organization.core.port.DirectoryReadException;
import dev.starryeye.organization.core.port.DirectoryUnavailableException;
import dev.starryeye.organization.ldap.fixture.EmbeddedLdapListener;
import dev.starryeye.organization.ldap.strategy.LdapMappingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.LdapContextSource;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 한 사람 읽기의 실패가 직원 id·DN 을 어디에도 남기지 않는다(설계 2026-11-29 F1~F3) — 던진 예외의 원인 사슬, 루트 로거가 받은 줄과 그 예외 본문,
 * 상한에 끊긴 뒤 늦게 끝나는 호출이 Reactor 에 흘리는 줄까지 본다.
 */
class LdapDirectoryAccountSourceLeakTest {

    private static final String BASE_DN = "dc=example,dc=com";
    private static final String BIND_DN = "cn=admin," + BASE_DN;
    private static final String BIND_PASSWORD = "adminpassword";
    private static final String 직원_ID = "zq7x4711";
    private static final String 직원_DN = "uid=" + 직원_ID + ",ou=people," + BASE_DN;

    private static final String LDIF = """
            dn: dc=example,dc=com
            objectClass: top
            objectClass: domain
            dc: example

            dn: ou=people,dc=example,dc=com
            objectClass: organizationalUnit
            ou: people
            """;

    private static final String 깨진_엔트리_LDIF = LDIF + """

            dn: uid=zq7x4711,ou=people,dc=example,dc=com
            objectClass: inetOrgPerson
            uid: zq7x4711
            cn: zq7x4711
            sn: zq7x4711
            userAccountControl: zzz
            """;

    private final List<InMemoryDirectoryServer> 서버들 = new ArrayList<>();
    private ListAppender<ILoggingEvent> 로그;

    @BeforeEach
    void 루트_로거에_단다() {
        로그 = new ListAppender<>();
        로그.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(로그);
    }

    @AfterEach
    void 떼고_서버를_내린다() {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(로그);
        로그.stop();
        서버들.forEach(서버 -> 서버.shutDown(true));
    }

    /** 루트 로거가 받은 줄마다 문구와 예외 본문을 이은 글. 모든_수준이 거짓이면 INFO 이상만, 참이면 DEBUG 까지 모두. */
    private List<String> 줄들(boolean 모든_수준) {
        return new ArrayList<>(로그.list).stream()
                .filter(event -> 모든_수준 || event.getLevel().isGreaterOrEqual(Level.INFO))
                .map(event -> event.getFormattedMessage()
                        + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy())))
                .toList();
    }

    private static String 전체_글(Throwable e) {
        StringWriter writer = new StringWriter();
        e.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    @ParameterizedTest(name = "DN 다시 읽기가 결과 {0} 으로 거절돼도")
    @CsvSource({"50, NoPermissionException", "11, LimitExceededException", "1, UncategorizedLdapException"})
    @DisplayName("DN 다시 읽기가 실패해도 예외와 로그에 직원 값이 없다")
    // 깨뜨릴 변경: 원래 예외를 원인으로 달거나(JNDI 의 remaining name 에 DN 이 있다) 결과 코드를 문구에서 빼면 이 시험이 깨진다
    void DN_다시_읽기가_실패해도_예외와_로그에_직원_값이_없다(int 결과_코드, String 단순_이름) throws Exception {
        // given — 엔트리는 없고, 서버가 base 범위 검색에만 그 코드로 답한다
        var 서버 = 서버(LDIF, new 기본_검색만_거절한다(ResultCode.valueOf(결과_코드)));
        var source = 원천(서버, Duration.ofSeconds(30), Duration.ofSeconds(10));

        // when, then
        assertThatThrownBy(() -> source.accountState(직원_ID, 직원_DN).block(Duration.ofSeconds(30)))
                .isInstanceOf(DirectoryReadException.class)
                .satisfies(e -> assertThat(전체_글(e)).doesNotContain(직원_ID))
                .hasMessage("디렉터리에서 직원을 읽지 못했습니다(" + 단순_이름 + ", LDAP 결과 코드 " + 결과_코드 + ")")
                .satisfies(e -> assertThat(전체_글(e)).contains("(LDAP 결과 코드 " + 결과_코드 + ")"));
        assertThat(줄들(false)).allSatisfy(줄 -> assertThat(줄).doesNotContain(직원_ID));
    }

    @Test
    @DisplayName("바쁨 503 의 원인에도 직원 값이 없다")
    // 깨뜨릴 변경: DirectoryUnavailableException 의 원인을 요약 대신 원래 예외로 두면(JNDI 의 remaining name 에 DN 이 있다, 클래스 이름·결과 코드 단언도) 이 시험이 깨진다
    void 바쁨_503_의_원인에도_직원_값이_없다() throws Exception {
        // given — 서버가 base 범위 검색에만 결과 51(BUSY)로 답한다
        var 서버 = 서버(LDIF, new 기본_검색만_거절한다(ResultCode.BUSY));
        var source = 원천(서버, Duration.ofSeconds(30), Duration.ofSeconds(10));

        // when, then
        assertThatThrownBy(() -> source.accountState(직원_ID, 직원_DN).block(Duration.ofSeconds(30)))
                .isInstanceOf(DirectoryUnavailableException.class)
                .hasCauseInstanceOf(LdapFailureSummary.class)
                .satisfies(e -> assertThat(전체_글(e)).doesNotContain(직원_ID))
                .satisfies(e -> assertThat(전체_글(e))
                        .contains("org.springframework.ldap.ServiceUnavailableException (LDAP 결과 코드 51)"));
        assertThat(줄들(false)).allSatisfy(줄 -> assertThat(줄).doesNotContain(직원_ID));
    }

    @Test
    @DisplayName("매퍼의 데이터 오류에도 직원 값이 없다")
    // 깨뜨릴 변경: 매퍼의 DirectoryDataException(문구에 직원 DN 이 있다)을 요약하지 않고 원인으로 달면 이 시험이 깨진다
    void 매퍼의_데이터_오류에도_직원_값이_없다() throws Exception {
        // given — 엔트리의 userAccountControl 이 정수가 아니라 매퍼가 데이터 오류를 낸다
        var 서버 = 서버(깨진_엔트리_LDIF);
        var source = 원천(서버, Duration.ofSeconds(30), Duration.ofSeconds(10));

        // when, then
        assertThatThrownBy(() -> source.accountState(직원_ID, 직원_DN).block(Duration.ofSeconds(30)))
                .isInstanceOf(DirectoryReadException.class)
                .satisfies(e -> assertThat(전체_글(e)).doesNotContain(직원_ID).contains("DirectoryDataException"));
        assertThat(줄들(false)).allSatisfy(줄 -> assertThat(줄).doesNotContain(직원_ID));
    }

    @Test
    @DisplayName("상한에 끊긴 호출이 늦게 실패해도 로그에 직원 값이 없다")
    // 깨뜨릴 변경: 블로킹 호출 안에서 잡지 않고 던지면 Reactor 가 늦은 예외를 dropped ERROR 로 남겨(문구에 DN) 이 시험이 깨진다
    void 상한에_끊긴_호출이_늦게_실패해도_로그에_직원_값이_없다() throws Exception {
        // given — 대역의 호출이 막혀 있다가 인터럽트되면 DN 이 든 예외를 던진다. 주소 상한은 짧다
        var 대역 = new 막혔다가_실패한다();
        var source = new LdapDirectoryAccountSource(Collections.singletonList((LdapTemplate) null), 대역,
                Duration.ofSeconds(10), Duration.ofSeconds(1));

        // when
        assertThatThrownBy(() -> source.accountState(직원_ID, 직원_DN).block(Duration.ofSeconds(30)))
                .isInstanceOf(DirectoryUnavailableException.class);

        // then — Reactor 가 늦은 결과를 흘리는 때는 호출이 끝난 뒤 스택에서 FluxSubscribeOnCallable 이 빠질 때다. 걸쇠만 기다리지 않는다
        assertThat(대역.들어옴.await(10, TimeUnit.SECONDS)).isTrue();
        Thread 스레드 = 대역.스레드.get();
        await().atMost(Duration.ofSeconds(10)).until(() -> Arrays.stream(스레드.getStackTrace())
                .noneMatch(frame -> frame.getClassName().startsWith("reactor.core.publisher.FluxSubscribeOnCallable")));
        assertThat(줄들(true)).allSatisfy(줄 -> assertThat(줄).doesNotContain(직원_ID));
    }

    private static LdapProperties 설정(InMemoryDirectoryServer 서버) {
        var properties = EmbeddedLdapSupport.이름기반();
        properties.setUrls(List.of(EmbeddedLdapListener.접속_주소(서버)));
        properties.setBindDn(BIND_DN);
        properties.setBindPassword(BIND_PASSWORD);
        properties.getGroupOfNames().setUserSearchBase("ou=people");
        properties.getGroupOfNames().setUserFilter("(objectClass=inetOrgPerson)");
        return properties;
    }

    /** 운영과 같이 {@link LdapConfig} 가 시작 주소별 템플릿을 만든다. */
    private static LdapDirectoryAccountSource 원천(InMemoryDirectoryServer 서버, Duration 전체, Duration 주소당) throws Exception {
        LdapProperties properties = 설정(서버);
        LdapConfig config = new LdapConfig();
        LdapContextSource contextSource = config.ldapContextSource(properties);
        contextSource.afterPropertiesSet();
        LdapTemplate 첫_템플릿 = config.ldapTemplate(contextSource);
        LdapMappingStrategy strategy = config.ldapMappingStrategy(properties, Clock.systemUTC(),
                new org.springframework.beans.factory.support.StaticListableBeanFactory()
                        .getBeanProvider(dev.starryeye.organization.ldap.strategy.SkippedEntryObserver.class));
        return new LdapDirectoryAccountSource(LdapConfig.시작_주소별_템플릿(properties, 첫_템플릿), strategy, 전체, 주소당);
    }

    private InMemoryDirectoryServer 서버(String ldif, InMemoryOperationInterceptor... 가로채기) throws Exception {
        InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(BASE_DN);
        config.addAdditionalBindCredentials(BIND_DN, BIND_PASSWORD);
        config.setListenerConfigs(EmbeddedLdapListener.리스너("test"));
        config.setSchema(null);
        for (InMemoryOperationInterceptor 가로챈다 : 가로채기) {
            config.addInMemoryOperationInterceptor(가로챈다);
        }
        var server = new InMemoryDirectoryServer(config);
        server.importFromLDIF(true, new LDIFReader(new ByteArrayInputStream(ldif.getBytes(StandardCharsets.UTF_8))));
        server.startListening();
        서버들.add(server);
        return server;
    }

    /** base 범위 검색(DN 다시 읽기)에만 정해진 결과 코드로 답한다. 직원 id 검색은 그대로 지난다. */
    private static final class 기본_검색만_거절한다 extends InMemoryOperationInterceptor {

        private final ResultCode 코드;

        기본_검색만_거절한다(ResultCode 코드) {
            this.코드 = 코드;
        }

        @Override
        public void processSearchRequest(InMemoryInterceptedSearchRequest request) throws LDAPException {
            if (request.getRequest().getScope().equals(SearchScope.BASE)) {
                throw new LDAPException(코드, "시험");
            }
        }
    }

    /** 자기 스레드를 적어 두고 막혀 있다가 인터럽트되면 DN 이 든 예외를 던지는 전략 대역. */
    private static final class 막혔다가_실패한다 implements LdapMappingStrategy {

        final AtomicReference<Thread> 스레드 = new AtomicReference<>();
        final CountDownLatch 들어옴 = new CountDownLatch(1);

        @Override
        public DirectorySnapshot read(LdapTemplate template) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AccountState readAccount(LdapTemplate template, String employeeId, String externalId) {
            스레드.set(Thread.currentThread());
            들어옴.countDown();
            try {
                new CountDownLatch(1).await();
                return null;
            } catch (InterruptedException e) {
                throw new IllegalStateException("remaining name 'uid=" + employeeId + ",ou=people'", e);
            }
        }
    }
}
