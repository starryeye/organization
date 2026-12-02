package dev.starryeye.organization.ldap;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LDAP 한 사람 읽기가 던진 예외의 글자 없는 요약(설계 2026-11-29 F2). JNDI 예외는 문구와 {@code remaining name} 에 직원 DN 을 싣고, 매퍼의 데이터
 * 오류 문구에도 DN 이 있다 — 그래서 원래 예외를 원인으로 두지 않고 이것을 둔다.
 *
 * <p>남는 것은 원래 클래스의 전체 이름, LDAP 결과 코드(있으면), 스택뿐이다. 원인 사슬도 같은 꼴로 옮기고, suppressed 는 버린다
 * ({@code enableSuppression=false}). 순환하는 사슬은 이미 옮긴 예외에서 멈춘다.
 *
 * <p>결과 코드는 JNDI 문구의 앞머리 {@code [LDAP: error code N} 에서 숫자만 읽는다. 그 모양이 아니면 적지 않는다.
 */
final class LdapFailureSummary extends RuntimeException {

    private static final Pattern 결과_코드_모양 = Pattern.compile("^\\[LDAP: error code (\\d{1,3})[^0-9]");

    private LdapFailureSummary(String message, Throwable cause, StackTraceElement[] stack) {
        super(message, cause, false, true);
        setStackTrace(stack);
    }

    static LdapFailureSummary of(Throwable original) {
        return 옮긴다(original, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    /** 자신부터 원인 아래로 내려가며 첫 일치의 결과 코드. 없으면 비어 있다. */
    static OptionalInt resultCode(Throwable original) {
        Set<Throwable> 본것 = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = original; t != null && 본것.add(t); t = t.getCause()) {
            String message = t.getMessage();
            if (message != null) {
                Matcher matcher = 결과_코드_모양.matcher(message);
                if (matcher.find()) {
                    return OptionalInt.of(Integer.parseInt(matcher.group(1)));
                }
            }
        }
        return OptionalInt.empty();
    }

    private static LdapFailureSummary 옮긴다(Throwable t, Set<Throwable> 옮긴것) {
        옮긴것.add(t);
        Throwable 원인 = t.getCause();
        LdapFailureSummary 옮긴_원인 = 원인 == null || 옮긴것.contains(원인) ? null : 옮긴다(원인, 옮긴것);
        OptionalInt 코드 = resultCode(t);
        String message = t.getClass().getName() + (코드.isPresent() ? " (LDAP 결과 코드 " + 코드.getAsInt() + ")" : "");
        return new LdapFailureSummary(message, 옮긴_원인, t.getStackTrace());
    }
}
