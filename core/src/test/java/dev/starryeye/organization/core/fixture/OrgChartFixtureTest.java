package dev.starryeye.organization.core.fixture;

import dev.starryeye.organization.core.model.MemberRef;
import dev.starryeye.organization.core.model.MemberType;
import dev.starryeye.organization.core.tuple.TupleMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 픽스처가 시나리오 문서 §2 의 형상을 실제로 만드는지 확인한다.
 *
 * <p>픽스처가 틀리면 그 위에 얹힌 E2E 전부가 엉뚱한 것을 검증한다. 그래서 픽스처 자체에
 * 테스트가 붙는다.
 */
class OrgChartFixtureTest {

    private final OrgChart chart = OrgChartFixture.오천명();

    /** 모양 시험이 도는 조직도들 — 원본(배수 1)과 키운 것(배수 3). 키워도 모양이 그대로여야 한다. */
    static Stream<Named<OrgChart>> 조직도들() {
        return Stream.of(
                Named.of("오천명", OrgChartFixture.오천명()),
                Named.of("배수(3)", OrgChartFixture.배수(3)));
    }

    @Test
    @DisplayName("규모가 임계값을 전부 넘긴다 — 페이징·배치·청크")
    void 임계값을_전부_넘긴다() {
        // given
        int 직원 = chart.snapshot().users().size();
        long 튜플 = chart.멤버십수() + chart.child간선수();

        System.out.println(OrgChartFixture.요약(chart));

        // then — 넘겨야 하는 것들 (시나리오 문서 §2)
        assertThat(직원).as("LDAP page-size 500 을 여러 번 넘겨야 한다").isGreaterThan(2_500);
        assertThat(튜플).as("OpenFGA write-batch-size 100 을 여러 번 넘겨야 한다").isGreaterThan(1_000);
        assertThat(chart.snapshot().groups()).hasSizeGreaterThan(300);
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("깊이가 부문마다 다르다 — 롤업 체인 길이가 흩어진다")
    void 깊이가_들쭉날쭉하다(OrgChart chart) {
        // given
        var l = chart.landmarks();

        // when — 각 대표 직원의 직속 조직에서 조상 체인을 잰다
        int 짧은체인 = 체인길이(chart, l.L3직속직원());
        int 긴체인 = 체인길이(chart, l.L6직속직원());

        // then — 균일 깊이면 이 둘이 같아져 짧은 체인 검증이 사라진다
        assertThat(짧은체인).isLessThan(긴체인);
        assertThat(체인길이(chart, l.L2직속직원())).isLessThan(짧은체인);
    }

    /** 대표 직원은 소속이 하나여야 한다 — 겸직이면 "체인 길이" 라는 말 자체가 성립하지 않는다. */
    private static int 체인길이(OrgChart chart, String userId) {
        return 1 + chart.조상들(chart.직속조직(userId)).size();
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("모든 중간 조직이 직속 직원과 하위 조직을 동시에 갖는다")
    void 중간조직은_직속과_자식을_모두_갖는다(OrgChart chart) {
        // given — 자식이 있는 조직들 (말단과 빈 조직 제외)
        var 중간조직 = chart.snapshot().groups().values().stream()
                .filter(group -> group.members().stream().anyMatch(m -> m.type() == MemberType.GROUP))
                .filter(group -> !group.id().startsWith("EMPTY_"))
                .toList();

        // then — 자식이 있으면서 직속 직원도 있어야 한다.
        // 한쪽만 있으면 그 조직의 member 에 direct_member 와 자식 롤업이 함께 기여하는
        // 경우가 만들어지지 않는다.
        assertThat(중간조직).isNotEmpty();
        assertThat(중간조직).allSatisfy(group ->
                assertThat(group.members()).anyMatch(m -> m.type() == MemberType.USER));
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("겸직 직원은 깊이가 다른 두 부문에 동시에 속한다")
    void 겸직은_깊이가_다른_두_부문에_걸친다(OrgChart chart) {
        // given
        String 겸직 = chart.landmarks().겸직직원();

        // when
        Set<String> 직속 = chart.직속조직들(겸직);

        // then — 두 조직, 그리고 조상 체인 길이가 서로 다르다
        assertThat(직속).hasSize(2);
        var 길이들 = 직속.stream().map(org -> chart.조상들(org).size()).distinct().toList();
        assertThat(길이들).as("같은 깊이끼리 걸치면 다중 경로 검증의 값이 떨어진다").hasSize(2);
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("대형 조직이 BatchCheck 청크(50)를 여러 번 넘긴다")
    void 대형조직이_청크를_넘긴다(OrgChart chart) {
        // given, when
        var 대형 = chart.snapshot().groups().get(chart.landmarks().대형조직());

        // then
        assertThat(대형.members()).hasSizeGreaterThan(50 * 5);
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("빈 조직이 있어 빈 델타 경로를 탄다")
    void 빈_조직이_있다(OrgChart chart) {
        // given, when, then
        assertThat(chart.landmarks().빈조직들()).isNotEmpty();
        assertThat(chart.landmarks().빈조직들()).allSatisfy(code ->
                assertThat(chart.snapshot().groups().get(code).members()).isEmpty());
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("조직도에 순환이 없어 TupleMapper 가 경고 없이 통과한다")
    void 순환이_없다(OrgChart chart) {
        // when
        var mapping = TupleMapper.toTuples(chart.snapshot());

        // then — 픽스처가 이미 깨져 있으면 시나리오가 무엇을 검증하는지 알 수 없다
        assertThat(mapping.warnings()).isEmpty();
        assertThat(mapping.tuples())
                .hasSize((int) (chart.멤버십수() + chart.child간선수()));
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("기대소속은 직속과 그 조상을 모두 담는다 — 롤업 검증의 기준")
    void 기대소속이_조상까지_담는다(OrgChart chart) {
        // given
        String 깊은직원 = chart.landmarks().L6직속직원();
        String 직속 = chart.직속조직(깊은직원);

        // when
        Set<String> 기대 = chart.기대소속(깊은직원);

        // then
        assertThat(기대).contains(직속);
        assertThat(기대).containsAll(chart.조상들(직속));
        assertThat(기대).contains(chart.landmarks().회사());
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("랜드마크가 각자의 용도에 실제로 쓸 수 있는 모양이다")
    void 랜드마크가_용도에_맞는다(OrgChart chart) {
        // given
        var l = chart.landmarks();

        // then — 이동할팀이 이미 목적지 아래에 있으면 그 시나리오는 아무것도 안 하고 통과한다.
        // 이런 랜드마크 결함은 시나리오 쪽 실패로 나타나서 원인을 찾는 데 시간이 든다.
        assertThat(chart.부모(l.이동할팀()))
                .as("이동할팀이 이미 목적지 아래면 이동 시나리오가 무의미해진다")
                .isNotEqualTo(l.이동목적지실());
        assertThat(l.이동목적지실()).isNotEqualTo(l.삭제할실());

        // 삭제할실은 계층이 끊기는 것을 보려는 것이므로 하위 조직이 있어야 한다
        assertThat(chart.자식조직들(l.삭제할실()))
                .as("하위 조직이 없으면 '고아가 된다' 를 볼 수 없다").isNotEmpty();

        // 멤버를 넣고 뺄 대상들은 실제로 멤버가 있어야 한다
        assertThat(chart.snapshot().groups().get(l.대상팀()).members()).isNotEmpty();
        assertThat(chart.snapshot().groups().get(l.대상파트()).members()).isNotEmpty();
    }

    @Test
    @DisplayName("두 번 만들어도 같은 조직도가 나온다 — 결정론적")
    void 결정론적이다() {
        // when
        var 다시 = OrgChartFixture.오천명();

        // then
        assertThat(다시.snapshot()).isEqualTo(chart.snapshot());
        assertThat(다시.landmarks()).isEqualTo(chart.landmarks());
    }

    @ParameterizedTest
    @MethodSource("조직도들")
    @DisplayName("깊이별 대표 직원은 모두 소속이 하나다 — 겸직이 섞이면 체인이 둘이 된다")
    void 대표직원은_소속이_하나다(OrgChart chart) {
        // given
        var l = chart.landmarks();

        // then — 겸직 직원과 겹치면 "가장 긴 롤업 체인" 같은 말이 성립하지 않는다
        assertThat(List.of(l.L2직속직원(), l.L3직속직원(), l.L4직속직원(),
                        l.L5직속직원(), l.L6직속직원()))
                .allSatisfy(userId -> assertThat(chart.직속조직들(userId)).hasSize(1));
    }

    @Test
    @DisplayName("모든 조직의 부모는 하나 이하다 — 다중 부모는 단위 테스트만 다룬다")
    void 부모는_하나_이하다() {
        // when — 조직마다 자신을 하위 조직으로 가진 조직 수를 센다
        var 부모수 = new java.util.HashMap<String, Integer>();
        chart.snapshot().groups().values().forEach(group -> group.members().stream()
                .filter(member -> member.type() == MemberType.GROUP)
                .forEach(member -> 부모수.merge(member.id(), 1, Integer::sum)));

        // then — 이 성질이 깨지면 스펙 §11 의 "다중 부모는 단위 테스트로만 확인" 을 고쳐야 한다
        assertThat(부모수.values()).allSatisfy(count -> assertThat(count).isEqualTo(1));
    }

    @Test
    @DisplayName("배수(1) 은 오천명() 과 같다")
    void 배수_1_은_오천명과_같다() {
        // given, when
        OrgChart 배수1 = OrgChartFixture.배수(1);
        OrgChart 오천명 = OrgChartFixture.오천명();

        // then
        assertThat(배수1.snapshot()).isEqualTo(오천명.snapshot());
        assertThat(배수1.landmarks()).isEqualTo(오천명.landmarks());
    }

    @Test
    @DisplayName("십만명() 은 직원이 10만 이상이고, 배수가 하나 작으면 10만 미만이다")
    void 십만명은_직원이_십만_이상이고_배수가_하나_작으면_미만이다() {
        // given, when
        int 십만명직원 = OrgChartFixture.십만명().snapshot().users().size();
        int 하나작은직원 = OrgChartFixture.배수(OrgChartFixture.십만명_배수 - 1).snapshot().users().size();

        // then
        assertThat(십만명직원).isGreaterThanOrEqualTo(100_000);
        assertThat(하나작은직원).isLessThan(100_000);
    }

    @Test
    @DisplayName("배수는 1 이상이어야 한다")
    void 배수는_1_이상이어야_한다() {
        // given, when, then
        assertThatThrownBy(() -> OrgChartFixture.배수(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OrgChartFixture.배수(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("오천명() 은 배수를 도입해도 한 바이트도 바뀌지 않는다 — 24개 시험 파일이 이 조직도에 기댄다")
    void 오천명은_바뀌지_않는다() {
        // given, when
        OrgChart 오천명 = OrgChartFixture.오천명();

        // then
        assertThat(오천명.snapshot().users()).hasSize(6124);
        assertThat(오천명.snapshot().groups()).hasSize(352);
        assertThat(오천명.멤버십수()).isEqualTo(6290);
        assertThat(오천명.child간선수()).isEqualTo(351);
        assertThat(지문(오천명)).isEqualTo("b2b8ff31bf00476b0c3d857809129eca43a3816ebe41889eb4c9e36ec8c5d50a");
    }

    /**
     * 정렬한 정본 글의 SHA-256 소문자 16진수. 스냅샷 맵의 순회 순서는 실행마다 달라 id 순으로 정렬한다.
     * 조직의 멤버들도 정렬한다 —
     * {@code DirectoryGroup} 이 멤버를 {@code Set.copyOf} 로 담아 순회 순서가 JVM 실행마다 달라지기 때문이다
     * (순서를 그대로 쓰면 같은 코드에서도 지문이 실행마다 바뀐다).
     */
    private static String 지문(OrgChart chart) {
        try {
            String 직원들 = chart.snapshot().users().values().stream()
                    .sorted(Comparator.comparing(user -> user.id()))
                    .map(Object::toString)
                    .collect(Collectors.joining("\n"));
            String 조직들 = chart.snapshot().groups().values().stream()
                    .sorted(Comparator.comparing(group -> group.id()))
                    .map(group -> group.id() + "|" + group.externalId() + "|" + group.displayName() + "|"
                            + group.members().stream()
                            .map(member -> member.type() + ":" + member.id())
                            .sorted()
                            .collect(Collectors.joining(",")))
                    .collect(Collectors.joining("\n"));
            String 정본 = 직원들 + "\n" + 조직들 + "\n" + chart.landmarks();
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(정본.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
