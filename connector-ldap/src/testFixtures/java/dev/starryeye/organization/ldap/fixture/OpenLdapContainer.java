package dev.starryeye.organization.ldap.fixture;

import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPException;
import dev.starryeye.organization.core.fixture.Containers;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.AbstractWaitStrategy;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

/**
 * 실제 OpenLDAP(docker-compose 와 같은 이미지)을 띄우는 시험 픽스처(설계 2026-12-03 §4 O1~O3). 임베디드 서버가 흉내 내지 못하는 서버 쪽 의미 —
 * 스키마 검사, 서버 한도({@code size.prtotal}), 페이징 — 를 시험이 실제 서버로 본다.
 *
 * <p><b>인스턴스는 호출마다 새로 만든다.</b> {@link Containers} 처럼 클래스마다 {@code @Container static final} 필드에 담는다.
 *
 * <p><b>설정은 띄운 뒤 {@code execInContainer} 로 한다.</b> 이미지의 시드 디렉터리({@code LDAP_CUSTOM_LDIF_DIR})를 쓰지 않는다 — 시험이 만든 LDIF 를
 * 컨테이너에 복사해 관리자로 {@code ldapadd} 한다. {@code ldapadd} 가 실패하면 그 표준 오류를 실어 예외를 던진다.
 *
 * <p><b>"이 서버가 답하는지" 확인하고, 아니면 새 포트로 다시 띄운다.</b> 로그의 {@code ** Starting slapd **} 를 본 뒤 호스트에서 매핑 포트로 관리자
 * 바인드가 성공해야 준비된 것이다(같은 이유는 {@link Containers} 의 설명을 본다). 안 되면 {@link Containers#시작_시도} 번까지 새로 띄운다.
 *
 * <p>{@code olcDbNoSync} 는 시험이 데이터를 쓰는 시간을 줄이려 fsync 를 끈다. <b>시험 전용</b>이다 — 내구성을 버리므로 운영 설정으로 옮기지 않는다.
 */
public final class OpenLdapContainer extends GenericContainer<OpenLdapContainer> {

    /** docker-compose.yml 의 {@code openldap.image} 와 같은 문자열. 같은 시험 이미지로 시험한다. */
    public static final String IMAGE =
            "bitnamilegacy/openldap:2.6.10-debian-12-r4@sha256:966fd39ed25813890e9bd57dac56def163bbcfe64967e0bae59ab018d505bd93";

    public static final String BASE_DN = "dc=example,dc=com";
    public static final String ADMIN_DN = "cn=admin," + BASE_DN;
    public static final String ADMIN_PASSWORD = "adminpassword";
    public static final String SERVICE_DN = "cn=sync-reader,ou=system," + BASE_DN;
    public static final String SERVICE_PASSWORD = "sync-reader-password";

    private static final int LDAP_PORT = 1389;
    private static final Duration 시작_상한 = Duration.ofSeconds(60);

    public OpenLdapContainer() {
        super(이미지());
        withEnv("LDAP_ROOT", BASE_DN);
        withEnv("LDAP_ADMIN_USERNAME", "admin");
        withEnv("LDAP_ADMIN_PASSWORD", ADMIN_PASSWORD);
        withEnv("LDAP_SKIP_DEFAULT_TREE", "yes");
        withEnv("LDAP_CONFIGURE_PPOLICY", "yes");
        withExposedPorts(LDAP_PORT);
        waitingFor(new 슬랩드가_답한다());
        withStartupTimeout(시작_상한);
        withStartupAttempts(Containers.시작_시도);
    }

    private static DockerImageName 이미지() {
        // 태그와 digest 를 함께 받지 않으면 태그를 뺀다 — digest 가 같으니 같은 이미지다.
        try {
            return DockerImageName.parse(IMAGE);
        } catch (IllegalArgumentException e) {
            return DockerImageName.parse(IMAGE.replaceFirst(":[^:@/]+@", "@"));
        }
    }

    @Override
    protected void containerIsStarted(com.github.dockerjava.api.command.InspectContainerResponse containerInfo) {
        설정을_고친다("""
                dn: olcDatabase={2}mdb,cn=config
                changetype: modify
                replace: olcDbNoSync
                olcDbNoSync: TRUE
                """);
    }

    public String 접속_주소() {
        return "ldap://" + getHost() + ":" + getMappedPort(LDAP_PORT);
    }

    /** 관리자로 {@code ldapadd}. 실패하면 종료 코드와 표준 오류를 실어 {@link IllegalStateException} 을 던진다. */
    public void 넣는다(String ldif) {
        실행한다("ldapadd", "ldapadd -x -H ldap://localhost:" + LDAP_PORT
                + " -D '" + ADMIN_DN + "' -w '" + ADMIN_PASSWORD + "'", ldif);
    }

    /** 서버 설정({@code cn=config})을 {@code ldapmodify -Y EXTERNAL} 로 고친다. */
    public void 설정을_고친다(String ldif) {
        실행한다("ldapmodify", "ldapmodify -Q -Y EXTERNAL -H ldapi:///", ldif);
    }

    /**
     * 시드를 넣고, {@code ou=system} 아래에 서비스 계정을 만들어 페이징 합계 한도를 푼다. 계정이 {@code ou=people}·조직 루트 밖에 있어 직원으로
     * 읽히지 않는다. 시드는 베이스 엔트리를 품어야 한다.
     */
    public void 시드를_넣는다(String ldif) {
        넣는다(ldif);
        넣는다("""
                dn: ou=system,%1$s
                objectClass: organizationalUnit
                ou: system

                dn: %2$s
                objectClass: person
                cn: sync-reader
                sn: sync-reader
                userPassword: %3$s
                """.formatted(BASE_DN, SERVICE_DN, SERVICE_PASSWORD));
        설정을_고친다("""
                dn: olcDatabase={2}mdb,cn=config
                changetype: modify
                add: olcLimits
                olcLimits: dn.exact="%s" size.prtotal=unlimited
                """.formatted(SERVICE_DN));
    }

    /**
     * {@code ou=system} 아래에 계정을 한도 줄 <b>없이</b> 더하고 DN 을 돌려준다. 서버 기본 한도가 일반 계정에 어떻게 걸리는지 보는 시험이 쓴다.
     * {@link #시드를_넣는다} 뒤에만 부른다.
     */
    public String 읽기_계정을_더한다(String cn, String password) {
        String dn = "cn=" + cn + ",ou=system," + BASE_DN;
        넣는다("""
                dn: %1$s
                objectClass: person
                cn: %2$s
                sn: %2$s
                userPassword: %3$s
                """.formatted(dn, cn, password));
        return dn;
    }

    private void 실행한다(String 도구, String 명령, String ldif) {
        String 경로 = "/tmp/" + UUID.randomUUID() + ".ldif";
        String 내용 = ldif.endsWith("\n") ? ldif : ldif + "\n";
        copyFileToContainer(Transferable.of(내용.getBytes(StandardCharsets.UTF_8)), 경로);
        try {
            ExecResult 결과 = execInContainer("sh", "-c", 명령 + " -f " + 경로 + " > /dev/null");
            if (결과.getExitCode() != 0) {
                throw new IllegalStateException(도구 + " 가 실패했다(exit " + 결과.getExitCode() + "): " + 결과.getStderr());
            }
        } catch (IOException e) {
            throw new IllegalStateException(도구 + " 를 컨테이너에서 돌리지 못했다", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(도구 + " 를 기다리다 끊겼다", e);
        }
    }

    /** 로그에 {@code ** Starting slapd **} 가 나온 뒤, 호스트에서 매핑 포트로 관리자 바인드가 성공할 때까지 기다린다. */
    private static final class 슬랩드가_답한다 extends AbstractWaitStrategy {

        @Override
        protected void waitUntilReady() {
            Wait.forLogMessage(".*\\*\\* Starting slapd \\*\\*.*", 1)
                    .withStartupTimeout(startupTimeout)
                    .waitUntilReady(waitStrategyTarget);

            long 마감 = System.nanoTime() + startupTimeout.toNanos();
            String 호스트 = waitStrategyTarget.getHost();
            int 포트 = waitStrategyTarget.getMappedPort(LDAP_PORT);
            LDAPException 마지막 = null;
            while (System.nanoTime() < 마감) {
                try (LDAPConnection 연결 = new LDAPConnection(호스트, 포트, ADMIN_DN, ADMIN_PASSWORD)) {
                    return;
                } catch (LDAPException e) {
                    마지막 = e;
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("OpenLDAP 바인드를 기다리다 끊겼다", ie);
                    }
                }
            }
            throw new org.testcontainers.containers.ContainerLaunchException(
                    "OpenLDAP 에 관리자로 바인드하지 못했다: " + 호스트 + ":" + 포트, 마지막);
        }
    }
}
