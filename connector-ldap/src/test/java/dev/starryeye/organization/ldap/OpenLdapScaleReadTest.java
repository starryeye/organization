package dev.starryeye.organization.ldap;

import dev.starryeye.organization.core.fixture.OrgChart;
import dev.starryeye.organization.core.fixture.OrgChartEditor;
import dev.starryeye.organization.core.fixture.OrgChartFixture;
import dev.starryeye.organization.core.fixture.ScaleTest;
import dev.starryeye.organization.core.model.DirectorySnapshot;
import dev.starryeye.organization.core.model.DirectoryUser;
import dev.starryeye.organization.core.model.MemberType;
import dev.starryeye.organization.core.port.DirectoryAccountSource.AccountState;
import dev.starryeye.organization.ldap.fixture.DitLdifRenderer;
import dev.starryeye.organization.ldap.fixture.LdifRenderer;
import dev.starryeye.organization.ldap.fixture.OpenLdapContainer;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 10만 명 조직도를 실제 OpenLDAP 에 올리고 우리 어댑터로 전원 읽기를 세 번 잇달아 해, 수가 조직도와 같은지 보고 시간·힙을 출력한다
 * (설계 2026-12-03 §4 O5·O7, §1.1 P7·P8). 시간은 단언하지 않는다 — 출력만 하며, 온보딩 문서 13 §5.1 에 옮길 값이다.
 *
 * <p>설정은 운영 기본값에 서비스 계정만 더했다(id 는 {@code entryUUID}, 쪽은 500).
 */
@ScaleTest
class OpenLdapScaleReadTest {

    private static final int 읽기_횟수 = 3;
    private static final double MB = 1024.0 * 1024.0;

    @Test
    void groupOfNames_10만명을_읽는다() {
        try (var ldap = new OpenLdapContainer()) {
            ldap.start();

            // given — 조직도와 LDIF 는 적재 도우미 안에만 산다. 돌아오면 숫자만 남아 힙에 잡히지 않는다
            적재 적재 = 적재한다(false, ldap);
            LdapProperties properties = OpenLdapSupport.서비스_계정으로(ldap, new LdapProperties());

            // when, then
            읽고_단언하고_출력한다("groupOfNames", 적재, properties);
        }
    }

    @Test
    void DIT_10만명을_읽는다() {
        try (var ldap = new OpenLdapContainer()) {
            ldap.start();

            // given — 겸직을 푼 조직도(DIT 는 엔트리마다 부모가 하나다)
            적재 적재 = 적재한다(true, ldap);
            LdapProperties properties = OpenLdapSupport.서비스_계정으로(ldap, new LdapProperties());
            properties.setStrategy("dit");
            properties.getDit().setRootDn(적재.rootDn());

            // when, then
            읽고_단언하고_출력한다("DIT", 적재, properties);
        }
    }

    /** 적재가 끝난 뒤 남기는 값. 조직도 자체는 들고 있지 않는다. */
    private record 적재(long 직원, long 조직, long 소속, long 하위조직, double 적재초, double ldifMb, String rootDn) {
    }

    /** 조직도를 만들어 LDIF 로 올린다. 호출이 끝나면 조직도와 LDIF 문자열은 도달할 수 없다. */
    private static 적재 적재한다(boolean dit, OpenLdapContainer ldap) {
        OrgChart chart = dit
                ? OrgChartEditor.편집한다(OrgChartFixture.십만명()).겸직을_모두_푼다().완성()
                : OrgChartFixture.십만명();
        String rootDn = null;
        String ldif;
        if (dit) {
            DitLdifRenderer renderer = new DitLdifRenderer(OpenLdapContainer.BASE_DN, chart.landmarks().회사());
            rootDn = renderer.rootDn();
            ldif = renderer.render(chart);
        } else {
            ldif = new LdifRenderer(OpenLdapContainer.BASE_DN).render(chart);
        }
        double ldifMb = ldif.getBytes(StandardCharsets.UTF_8).length / MB;

        long 시작 = System.nanoTime();
        ldap.시드를_넣는다(ldif);
        double 적재초 = (System.nanoTime() - 시작) / 1e9;

        return new 적재(chart.snapshot().users().size(), chart.snapshot().groups().size(),
                chart.멤버십수(), chart.child간선수(), 적재초, ldifMb, rootDn);
    }

    private static void 읽고_단언하고_출력한다(String 전략, 적재 적재, LdapProperties properties) {
        StringBuilder 출력 = new StringBuilder();
        출력.append("=== OpenLDAP 10만 명 읽기 (%s) ===%n".formatted(전략));
        출력.append("조직도: 직원 %d / 조직 %d / 소속 %d / 하위 조직 %d%n"
                .formatted(적재.직원(), 적재.조직(), 적재.소속(), 적재.하위조직()));
        출력.append("적재 %.1f초 (LDIF %.1f MB)%n".formatted(적재.적재초(), 적재.ldifMb()));

        LdapDirectorySnapshotSource source = new LdapDirectorySnapshotSource(
                OpenLdapSupport.템플릿(properties), OpenLdapSupport.전략(properties), properties);
        DirectorySnapshot 마지막 = null;
        for (int i = 1; i <= 읽기_횟수; i++) {
            마지막 = null;
            long 시작 = System.nanoTime();
            DirectorySnapshot 읽음 = source.fetchAll().block(Duration.ofMinutes(10));
            double 읽기초 = (System.nanoTime() - 시작) / 1e9;
            마지막 = 읽음;

            System.gc();
            Runtime runtime = Runtime.getRuntime();
            double 힙 = (runtime.totalMemory() - runtime.freeMemory()) / MB;
            double 최대 = runtime.maxMemory() / MB;
            출력.append("읽기 %d: %.1f초 / 힙 %.0f MB (최대 %.0f MB)%n".formatted(i, 읽기초, 힙, 최대));

            // 네 수를 한꺼번에 본다 — 하나가 틀려도 나머지가 가려지지 않는다
            int 회차 = i;
            SoftAssertions soft = new SoftAssertions();
            soft.assertThat((long) 읽음.users().size()).as("읽기 %d 직원 수", 회차).isEqualTo(적재.직원());
            soft.assertThat((long) 읽음.groups().size()).as("읽기 %d 조직 수", 회차).isEqualTo(적재.조직());
            soft.assertThat(멤버_수(읽음, MemberType.USER)).as("읽기 %d 사람 소속 수", 회차).isEqualTo(적재.소속());
            soft.assertThat(멤버_수(읽음, MemberType.GROUP)).as("읽기 %d 하위 조직 수", 회차).isEqualTo(적재.하위조직());
            soft.assertAll();
        }

        DirectoryUser 첫째 = 마지막.users().values().stream()
                .min((a, b) -> a.id().compareTo(b.id()))
                .orElseThrow();
        LdapDirectoryAccountSource accounts = new LdapDirectoryAccountSource(
                List.of(OpenLdapSupport.템플릿(properties)), OpenLdapSupport.전략(properties));
        long 한사람시작 = System.nanoTime();
        AccountState 상태 = accounts.accountState(첫째.id(), 첫째.externalId()).block(Duration.ofMinutes(1));
        long 한사람ms = (System.nanoTime() - 한사람시작) / 1_000_000;
        출력.append("한 사람 읽기: %d ms%n".formatted(한사람ms));

        System.out.print(출력);
        assertThat(상태).isEqualTo(AccountState.ACTIVE);
    }

    private static long 멤버_수(DirectorySnapshot snapshot, MemberType type) {
        return snapshot.groups().values().stream()
                .flatMap(group -> group.members().stream())
                .filter(member -> member.type() == type)
                .count();
    }
}
