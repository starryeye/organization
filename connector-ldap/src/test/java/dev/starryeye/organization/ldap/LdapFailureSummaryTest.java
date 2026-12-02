package dev.starryeye.organization.ldap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.naming.NoPermissionException;
import javax.naming.ldap.LdapName;
import java.io.PrintWriter;
import java.io.StringWriter;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 예외를 글자 없는 요약으로 바꾼다(설계 2026-11-29 F2) — 클래스 이름·LDAP 결과 코드·스택만 남고 원래 문구·remaining name·suppressed 는 하나도 옮기지 않는다.
 */
class LdapFailureSummaryTest {

    private static String 전체_글(Throwable e) {
        StringWriter writer = new StringWriter();
        e.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    @Test
    @DisplayName("문구는 클래스 이름과 결과 코드뿐이다")
    // 깨뜨릴 변경: 원래 문구·remaining name 을 옮기거나, 결과 코드를 원인 사슬에서 찾지 않거나, 원인 사슬을 요약으로 옮기지 않으면 이 시험이 깨진다
    void 문구는_클래스_이름과_결과_코드뿐이다() throws Exception {
        // given
        NoPermissionException 거절 = new NoPermissionException("[LDAP: error code 50 - emp7f3a denied]");
        거절.setRemainingName(new LdapName("uid=emp7f3a"));
        IllegalStateException 원래 = new IllegalStateException("emp7f3a", 거절);

        // when
        LdapFailureSummary 요약 = LdapFailureSummary.of(원래);

        // then
        assertThat(요약.getMessage()).isEqualTo("java.lang.IllegalStateException (LDAP 결과 코드 50)");
        assertThat(요약.getCause()).isInstanceOf(LdapFailureSummary.class);
        assertThat(요약.getCause().getMessage()).isEqualTo("javax.naming.NoPermissionException (LDAP 결과 코드 50)");
        assertThat(전체_글(요약)).doesNotContain("emp7f3a");
    }

    @Test
    @DisplayName("결과 코드가 없으면 클래스 이름뿐이다")
    // 깨뜨릴 변경: 코드가 없는데 빈 괄호나 0 을 붙이면 이 시험이 깨진다
    void 결과_코드가_없으면_클래스_이름뿐이다() {
        // given
        IllegalStateException 원래 = new IllegalStateException("emp7f3a");

        // when
        LdapFailureSummary 요약 = LdapFailureSummary.of(원래);

        // then
        assertThat(요약.getMessage()).isEqualTo("java.lang.IllegalStateException");
    }

    @Test
    @DisplayName("코드 모양이 아니면 적지 않는다")
    // 깨뜨릴 변경: 앞을 고정하지 않거나(^) 숫자를 세 자리로 끊지 않거나 숫자 아닌 글자를 받으면 이 시험이 깨진다
    void 코드_모양이_아니면_적지_않는다() {
        // given, when, then
        assertThat(LdapFailureSummary.resultCode(new RuntimeException("[LDAP: error code emp7 - x]"))).isEmpty();
        assertThat(LdapFailureSummary.resultCode(new RuntimeException("앞말 [LDAP: error code 50 - x]"))).isEmpty();
        assertThat(LdapFailureSummary.resultCode(new RuntimeException("[LDAP: error code 1234 - x]"))).isEmpty();
        assertThat(LdapFailureSummary.resultCode(new RuntimeException("[LDAP: error code 32]"))).hasValue(32);
    }

    @Test
    @DisplayName("스택은 원래 것이다")
    // 깨뜨릴 변경: 스택을 옮기지 않으면(요약을 만든 자리의 스택이 되면) 어디서 났는지를 잃어 이 시험이 깨진다
    void 스택은_원래_것이다() {
        // given
        IllegalStateException 원래 = new IllegalStateException("emp7f3a");

        // when
        LdapFailureSummary 요약 = LdapFailureSummary.of(원래);

        // then
        assertThat(요약.getStackTrace()).isEqualTo(원래.getStackTrace());
    }

    @Test
    @DisplayName("suppressed 는 버린다")
    // 깨뜨릴 변경: suppressed 를 켜고 옮기면(생성자의 enableSuppression=true) 이 시험이 깨진다
    void suppressed_는_버린다() {
        // given
        IllegalStateException 원래 = new IllegalStateException("닫는 중 실패");
        원래.addSuppressed(new RuntimeException("emp7f3a"));

        // when
        LdapFailureSummary 요약 = LdapFailureSummary.of(원래);

        // then
        assertThat(요약.getSuppressed()).isEmpty();
        assertThat(전체_글(요약)).doesNotContain("emp7f3a");
    }

    @Test
    @Timeout(10)
    @DisplayName("순환하는 원인에서 멈춘다")
    // 깨뜨릴 변경: 이미 옮긴 예외를 다시 만나도 따라가면 요약이 끝나지 않아(요청 스레드가 멈춘다) 이 시험이 깨진다
    void 순환하는_원인에서_멈춘다() {
        // given
        RuntimeException a = new RuntimeException("a emp7f3a");
        RuntimeException b = new RuntimeException("b emp7f3a");
        a.initCause(b);
        b.initCause(a);

        // when
        LdapFailureSummary 요약 = LdapFailureSummary.of(a);

        // then
        int 길이 = 0;
        for (Throwable t = 요약; t != null && 길이 < 100; t = t.getCause()) {
            길이++;
        }
        assertThat(길이).isEqualTo(2);
    }
}
