# 즉시 회수 뒤처리 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** LDAP 한 사람 읽기의 어떤 예외·로그(INFO 이상)에도 직원 id·DN 이 없게 하고, 정규화 충돌 때문에 활성인 사람을 거두지 않게 하며, 틀린 기록을 바로잡는다.

**Architecture:** `LdapDirectoryAccountSource` 가 블로킹 호출 안에서 예외를 잡아 글자 없는 요약(`LdapFailureSummary`)으로 바꿔 값으로 돌려준다. 원래 예외는 그 호출 밖으로 나가지 않는다. `SingleAccountRead` 는 id 검색이 활성을 못 고르면 현재상태의 DN 도 읽어 합쳐 판정한다. 유스케이스는 빈 답을 오류로 바꾼다.

**Tech Stack:** Java 17, Spring LDAP 3.3.8(JNDI), Reactor 3.7.19, UnboundID 임베디드 LDAP, JUnit5·AssertJ·Awaitility, logback(시험 로그 잡기), Testcontainers(종단).

**Spec:** `docs/superpowers/specs/2026-11-29-revocation-followup-design.md` (앞 설계: `docs/superpowers/specs/2026-11-28-immediate-revocation-design.md`)

## Global Constraints

- 요약 예외의 메시지는 `<원래 클래스 전체 이름>` 이고, LDAP 결과 코드가 있으면 뒤에 ` (LDAP 결과 코드 N)` 을 붙인다. 예: `org.springframework.ldap.NoPermissionException (LDAP 결과 코드 50)`. 원래 메시지·`remaining name`·suppressed 는 하나도 옮기지 않는다.
- 결과 코드는 메시지가 정규식 `^\[LDAP: error code (\d{1,3})[^0-9]` 에 맞을 때만 그 숫자다. 자신부터 원인 아래로 첫 일치를 쓴다. 맞지 않으면 적지 않는다.
- `DirectoryReadException` 의 문구는 `디렉터리에서 직원을 읽지 못했습니다(<원래 단순 클래스명>, LDAP 결과 코드 N)`, 코드가 없으면 `디렉터리에서 직원을 읽지 못했습니다(<원래 단순 클래스명>)`.
- 일시 장애 판정(Spring LDAP `CommunicationException`·`ServiceUnavailableException`, 주소 상한의 `TimeoutException`)과 WARN 세 줄의 문구, 10초·30초 상한, 응답의 상태·`detail`·`Retry-After` 는 바꾸지 않는다. 새 지표·설정은 없다.
- DN 다시 읽기는 **id 검색이 활성을 고르지 못했고** `externalId` 가 검색 베이스 아래일 때만 한다. 결과는 id 검색의 것과 **합친다**. 32 는 "DN 에서 고른 것이 없다" 일 뿐 id 검색의 결과를 버리지 않는다. 엔트리 없이 참조만 받으면 `DirectoryDataException` 이다.
- 로그에 값이 없다는 시험은 **루트 로거**가 받은 줄의 문구와 **예외 본문**(`ThrowableProxyUtil.asString`)을 함께 본다.
- 시험 메서드 이름·`@DisplayName` 은 한국어, 몸통은 `// given` / `// when` / `// then`. 새 시험의 `@Test` 위에 `// 깨뜨릴 변경: …` 한 줄을 단다. 벽시계 시각을 단언하지 않는다.
- **새 시험은 모두 지키는 코드를 되돌린 채 실패하는 것을 보고**(아래 과제마다 무엇을 되돌리는지 적었다) 원래대로 돌린 뒤 통과를 본다. 두 출력을 보고에 남긴다.
- Gradle 은 한 번에 하나만. 과제 시험은 클래스 단위로만. 전체 `cleanTest test`·`cleanScaleTest scaleTest` 는 메인 세션이 머지 전에 돌린다.
- `git stash` 를 쓰지 않는다. git 명령은 `&&`·`$(...)` 없이 하나씩. 커밋 메시지 끝은 빈 줄 뒤 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

- **원인이 순환하는 예외.** 요약이 무한 루프에 빠지면 요청 스레드가 멈춘다 — 과제 1 의 `순환하는_원인에서_멈춘다`.
- **막힌 사람을 다른 OU 로 옮긴 직후의 회수.** 현재상태의 DN 은 옛 자리라 32 다. id 검색이 찾은 막힘을 잃고 "없음" 이 되면 안 된다 — 과제 2 의 `막힌_엔트리를_옮겨_DN_이_없어도_BLOCKED`.
- **현재상태의 DN 이 이제 다른 사람의 것.** 그 사람이 활성이어도 요청한 사람의 판정에 끼면 안 된다 — 과제 2 의 `DN_이_다른_사람의_것이면_id_검색의_막힘이_그대로다`.
- **상한에 끊긴 뒤 늦게 끝나는 호출.** 로그가 호출이 끝난 뒤에 나온다. 걸쇠만 기다리는 시험은 놓친다(200번 중 32번만 봤다) — 과제 1 의 시험은 스레드 스택으로 기다린다.
- **지운 퇴사자의 정상 길이 끝까지 되는지.** 앞 슬라이드의 종단 시험은 잠근 사람만 봤다. 엔트리를 지운 사람(`디렉터리에 없음`)은 종단으로 본 적이 없다 — 과제 3.

---

### Task 1: connector-ldap — 예외를 글자 없는 요약으로 (F1~F3, F6)

**Files:**
- Create: `connector-ldap/src/main/java/dev/starryeye/organization/ldap/LdapFailureSummary.java`
- Modify: `connector-ldap/src/main/java/dev/starryeye/organization/ldap/LdapDirectoryAccountSource.java`
- Modify: `core/src/main/java/dev/starryeye/organization/core/port/DirectoryAccountSource.java` (Javadoc 만 — 두 예외의 문구와 원인에 직원 id·DN 을 싣지 않는다는 계약)
- Create: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/LdapFailureSummaryTest.java`
- Create: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/LdapDirectoryAccountSourceLeakTest.java`
- Test: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/LdapDirectoryAccountSourceTest.java` (원인을 보던 단언 둘만 고친다)

**Interfaces:**
- Produces:
  - `final class LdapFailureSummary extends RuntimeException` (패키지 전용). `static LdapFailureSummary of(Throwable original)`, `static OptionalInt resultCode(Throwable original)`. 스택은 원래 것을 복사하고, 원인 사슬도 같은 꼴로 옮긴다. suppressed 는 끈다(생성자의 `enableSuppression=false`).
  - `DirectoryReadException`·`DirectoryUnavailableException` 의 원인은 늘 `LdapFailureSummary` 다.

- [ ] **Step 1: Write the failing tests**
  - `LdapFailureSummaryTest`:
    - `문구는_클래스_이름과_결과_코드뿐이다` — `javax.naming.NoPermissionException("[LDAP: error code 50 - emp7f3a denied]")` 에 `setRemainingName(new LdapName("uid=emp7f3a"))` 를 하고 `IllegalStateException("emp7f3a", 그것)` 으로 감싼다. `of(…).getMessage()` 는 `java.lang.IllegalStateException (LDAP 결과 코드 50)`, 원인의 메시지는 `javax.naming.NoPermissionException (LDAP 결과 코드 50)`, `printStackTrace` 전체 글에 `emp7f3a` 가 없다.
    - `결과_코드가_없으면_클래스_이름뿐이다` — `IllegalStateException("emp7f3a")` → `java.lang.IllegalStateException`.
    - `코드_모양이_아니면_적지_않는다` — `[LDAP: error code emp7 - x]`, `앞말 [LDAP: error code 50 - x]`, `[LDAP: error code 1234 - x]` 셋 다 `resultCode` 가 비었다. `[LDAP: error code 32]` 는 32 다.
    - `스택은_원래_것이다` — `getStackTrace()` 가 같다.
    - `suppressed_는_버린다` — `addSuppressed(new RuntimeException("emp7f3a"))` 한 예외의 요약은 `getSuppressed()` 가 비었고 글에 `emp7f3a` 가 없다.
    - `순환하는_원인에서_멈춘다` — `a.initCause(b); b.initCause(a)` 의 요약이 끝나고 사슬 길이가 2다.
  - `LdapDirectoryAccountSourceLeakTest` (직원 id 는 `zq7x4711`, DN 은 `uid=zq7x4711,ou=people,dc=example,dc=com`. 서버·설정 만들기는 `LdapDirectoryAccountSourceTest` 를 따른다. `@BeforeEach` 에서 **루트 로거**에 `ListAppender` 를 단다):
    - `DN_다시_읽기가_실패해도_예외와_로그에_직원_값이_없다` — `@ParameterizedTest` 로 결과 50·11·1. 엔트리는 없고, 서버가 base 범위 검색에만 그 코드로 답한다. 던진 것은 `DirectoryReadException` 이고, 스택 전체 글에 `zq7x4711` 이 없으며 `(LDAP 결과 코드 <코드>)` 가 있다. 루트 로거가 받은 INFO 이상 줄(예외 본문 포함)에도 없다.
    - `바쁨_503_의_원인에도_직원_값이_없다` — 서버가 base 범위 검색에만 결과 51 로 답한다. 던진 것은 `DirectoryUnavailableException` 이고 원인이 `LdapFailureSummary` 이며, 스택 전체 글에 `zq7x4711` 이 없다.
    - `매퍼의_데이터_오류에도_직원_값이_없다` — 엔트리에 `userAccountControl: zzz`. 스택 전체 글에 `zq7x4711` 이 없고 `DirectoryDataException` 이 있다.
    - `상한에_끊긴_호출이_늦게_실패해도_로그에_직원_값이_없다` — 전략 대역의 `readAccount` 가 자기 스레드를 적어 두고 막혀 있다가 인터럽트되면 `IllegalStateException("remaining name 'uid=zq7x4711,ou=people'")` 을 던진다. 주소 상한 30ms. 부름이 `DirectoryUnavailableException` 으로 끝난 뒤, **그 스레드의 스택에서 클래스 이름이 `reactor.core.publisher.FluxSubscribeOnCallable` 로 시작하는 프레임이 사라질 때까지** Awaitility 로 기다리고 나서 루트 로거의 모든 줄(예외 본문 포함)에 `zq7x4711` 이 없음을 본다. 걸쇠만 기다리지 않는다.
- [ ] **Step 2: Run tests to verify they fail**
  Run: `./gradlew :connector-ldap:test --tests '*LdapDirectoryAccountSourceLeakTest'`
  Expected: 여섯(매개변수 셋 + 셋) 모두 FAIL — 고치기 전 코드가 되돌린 코드다. `LdapFailureSummary` 가 아직 없으므로 이 단계에서는 빈 껍데기 클래스만 먼저 두어 컴파일되게 하고, `LdapFailureSummaryTest` 는 Step 3 과 함께 더한다.
- [ ] **Step 3: Implement**
  - `Mono.fromCallable` 안에서 `strategy.readAccount` 를 부르고 `catch (Exception e)` 로 잡아 **값**(패키지 전용 record: 상태 또는 실패. 실패는 일시인가·원래 단순 클래스명·결과 코드·요약을 갖는다)으로 돌려준다. `Error` 는 잡지 않는다. 일시 장애 판정은 요약으로 바꾸기 전에 원래 예외로 한다.
  - 상태가 null 이면 빈 `Mono` 로 흘린다(과제 3 이 그것을 오류로 바꾼다).
  - `timeout(주소당)`·`timeout(전체)` 의 `TimeoutException` 도 요약으로 바꿔 원인에 단다.
  - 클래스 Javadoc 의 "JNDI 의 막힌 호출은 끊기지 않는다" 문단을 바꾼다: 상한에 닿으면 Reactor 가 그 스레드를 인터럽트해, 검색·바인드 응답을 기다리던 호출은 풀린다(JDK 17 에서 확인, 접속 중은 확인하지 못했다 — `ldap.connect-timeout` 이 상한이다). `ldap.read-timeout` 이 주소 상한보다 짧을 때의 500 은 그대로 적는다.
  - `LdapDirectoryAccountSourceTest` 의 `hasCauseInstanceOf` 둘을 문구 단언으로 바꾼다: 인증 거절은 `디렉터리에서 직원을 읽지 못했습니다(AuthenticationException, LDAP 결과 코드 49)`, 베이스 없음은 `디렉터리에서 직원을 읽지 못했습니다(NameNotFoundException, LDAP 결과 코드 32)`. 원인은 `LdapFailureSummary` 다.
- [ ] **Step 4: Run tests to verify they pass**
  Run: `./gradlew :connector-ldap:test --tests '*LdapFailureSummaryTest' --tests '*LdapDirectoryAccountSourceLeakTest' --tests '*LdapDirectoryAccountSourceTest'`
  Expected: PASS. 이어서 되돌려 보기 넷 — ① 값 대신 던지기(`상한에_끊긴…` 이 실패), ② 요약 대신 원래 예외를 원인으로 달기(매개변수 셋·503·데이터 오류가 실패), ③ 순환 검사 빼기, ④ suppressed 켜고 옮기기 — 를 하나씩 해 보고 되돌린다.
- [ ] **Step 5: Commit** — `fix: LDAP 한 사람 읽기의 예외를 블로킹 호출 안에서 글자 없는 요약으로 바꿔 값으로 돌려준다 — 500 의 ERROR 와 Reactor 의 dropped ERROR 에 직원 DN 이 남지 않는다 (즉시 회수 뒤처리)`

### Task 2: connector-ldap — 활성을 못 찾으면 현재상태의 DN 도 함께 판정 (F4)

**Files:**
- Modify: `connector-ldap/src/main/java/dev/starryeye/organization/ldap/strategy/SingleAccountRead.java` (`읽는다`)
- Test: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/GroupOfNamesReadAccountTest.java`, `DitReadAccountTest.java`, `ReadAccountReferralTest.java`

**Interfaces:**
- Consumes: 없음. `읽는다` 의 시그니처는 바꾸지 않는다.

- [ ] **Step 1: Write the failing tests** — 두 전략 시험의 LDIF 에 활성 `uid=c d`(uid 값 `c d`)와 영구 잠금 `uid=c_d` 를, `ReadAccountReferralTest` 의 두 OU 에 영구 잠금 `uid=blk` 를 더한다. 앞의 셋은 두 전략 모두에, 뒤의 둘은 `ReadAccountReferralTest` 에 groupOfNames·DIT 각각 둔다.
  - `정규화_충돌이면_현재상태의_활성_엔트리를_보아_ACTIVE` — `readAccount("c_d", dn("c d"))` → `ACTIVE`.
  - `막힌_엔트리를_옮겨_DN_이_없어도_BLOCKED` (Review Focus) — `readAccount("lee", <베이스 아래의 없는 DN>)` → `BLOCKED`.
  - `DN_이_다른_사람의_것이면_id_검색의_막힘이_그대로다` (Review Focus) — `readAccount("lee", dn("kim"))` → `BLOCKED`.
  - `막힌_사람의_DN_읽기가_참조만_받으면_데이터_오류다` — `DN읽기에_참조` 를 켜고 `readAccount("blk", blk 의 DN)` → `DirectoryDataException`.
  - `활성을_찾으면_DN_을_읽지_않는다` — `DN읽기에_참조` 를 켜고 `readAccount("other", other 의 DN)` → `ACTIVE`(DN 을 읽었다면 데이터 오류다).
- [ ] **Step 2: Run tests to verify they fail**
  Run: `./gradlew :connector-ldap:test --tests '*ReadAccountTest' --tests '*ReadAccountReferralTest'`
  Expected: `정규화_충돌…`(`BLOCKED` 가 나옴)과 `막힌_사람의_DN_읽기가_참조만…`(예외 없음)이 FAIL. 나머지 셋은 지금도 통과한다 — Step 4 의 되돌려 보기가 힘을 보인다.
- [ ] **Step 3: Implement** — 조건을 "id 검색에서 고른 것 가운데 활성이 없고 `아래인가(externalId, …)`" 로 바꾼다. DN 에서 고른 것을 id 검색의 것에 더한다. `NameNotFoundException` 은 아무것도 더하지 않는다(지금처럼 `List.of()` 로 덮지 않는다). 주석과 클래스 Javadoc 에 F4 의 까닭을 적는다.
- [ ] **Step 4: Run tests to verify they pass** — Step 2 의 명령에 `--tests '*SingleAccountRead*'` 를 더해 PASS. 되돌려 보기 넷: ① 조건을 `고른것.isEmpty()` 로(충돌·참조 시험 실패) ② 32 에서 `List.of()` 로 덮기(`옮겨…` 실패) ③ DN 결과에서 id 일치를 빼기(`다른_사람의_것…` 실패) ④ 늘 DN 을 읽기(`활성을_찾으면…` 실패).
- [ ] **Step 5: Commit** — `fix: 한 사람 읽기가 활성을 못 찾으면 현재상태의 DN 도 읽어 함께 판정한다 — 정규화 충돌에서 활성인 사람을 거두지 않는다 (즉시 회수 뒤처리)`

### Task 3: core·app-ldap — 빈 답은 오류, 종단 두 길 (F5)

**Files:**
- Modify: `core/src/main/java/dev/starryeye/organization/core/usecase/ImmediateRevocationUseCase.java` (`start`)
- Test: `core/src/test/java/dev/starryeye/organization/core/usecase/ImmediateRevocationUseCaseTest.java`
- Test: `app-ldap/src/test/java/dev/starryeye/organization/ldap/app/LdapImmediateRevocationEndToEndTest.java`

**Interfaces:**
- Consumes: 과제 1 의 요약 문구(`NoPermissionException (LDAP 결과 코드 50)`).

- [ ] **Step 1: Write the failing tests**
  - `ImmediateRevocationUseCaseTest.디렉터리가_답하지_않으면_DirectoryReadException_이고_실행_기록이_없다` — 대역이 빈 `Mono` 를 낸다. `DirectoryReadException`, 메시지 `디렉터리가 계정 상태를 답하지 않았습니다`. 실행 기록 0, `lock.acquired` 0, `appliedDeltas` 비었음.
  - `LdapImmediateRevocationEndToEndTest` 에 둘을 잇는다. 서버 설정에 가로채기 하나를 더한다: 켜는 깃발(`AtomicBoolean`)이 서 있고 검색 범위가 base 이며 베이스 DN 이 `uid=park,ou=people,dc=example,dc=com` 이면 결과 50 으로 답한다.
    - `@Order(5) 지운_퇴사자의_DN_읽기가_거절되면_500이고_로그에_DN_이_없다` — LDAP 에서 park 엔트리를 지우고 깃발을 세운다. 루트 로거에 `ListAppender` 를 단다. `즉시_회수를_건다("park")` → 500, `detail` 은 `디렉터리에서 직원을 읽지 못했습니다 — 서버 로그를 확인하세요`. 잡은 줄 가운데 `즉시 회수의 디렉터리 읽기가 실패했다` 가 **한 줄** 있고 그 예외 본문에 `NoPermissionException (LDAP 결과 코드 50)` 이 있다. INFO 이상의 어느 줄(예외 본문 포함)에도 `uid=park` 이 없다. park 의 Check 는 참 그대로다. 끝에 깃발을 내리고 appender 를 뗀다(`finally`).
    - `@Order(6) 지운_퇴사자는_디렉터리에_없음으로_거둔다` (Review Focus) — 깃발을 내린 채 `park` 을 부른다 → 202. 끝난 기록은 `SUCCEEDED`, 메시지 `즉시 회수 — 디렉터리에 없음`, `deletedCount` 1. park 의 Check 가 거짓이다.
- [ ] **Step 2: Run tests to verify they fail**
  Run: `./gradlew :core:test --tests '*ImmediateRevocationUseCaseTest'`
  Expected: 새 시험 FAIL(빈 채로 끝나 예외가 없다). 종단 `@Order(5)` 는 과제 1 이 이미 들어와 통과한다 — Step 4 의 되돌려 보기가 힘을 보인다.
- [ ] **Step 3: Implement** — `accounts.accountState(…)` 뒤에 `.switchIfEmpty(Mono.error(() -> new DirectoryReadException("디렉터리가 계정 상태를 답하지 않았습니다", null)))` 를 건다. 404 의 `switchIfEmpty` 와 섞이지 않게 `flatMap` 안에 둔다.
- [ ] **Step 4: Run tests to verify they pass**
  Run: `./gradlew :core:test --tests '*ImmediateRevocationUseCaseTest'`
  이어서: `./gradlew :app-ldap:test --tests '*LdapImmediateRevocationEndToEndTest'`
  Expected: PASS. 되돌려 보기: `LdapDirectoryAccountSource` 에서 요약 대신 원래 예외를 원인으로 달면 종단 `@Order(5)` 가 실패한다(되돌린다).
- [ ] **Step 5: Commit** — `fix: 디렉터리가 빈 답을 내면 즉시 회수를 오류로 끝낸다, 지운 퇴사자의 두 길(읽기 거절·없음)을 종단으로 본다 (즉시 회수 뒤처리)`

### Task 4: 문서 — 온보딩과 앞 설계의 틀린 기록

**Files:**
- Modify: `docs/onboarding/05-LDAP-동기화.md` §12.1 (~:1232 DN 다시 읽기의 조건과 합치기, ~:1234, ~:1235, ~:1236)
- Modify: `docs/onboarding/12-장애와-복구.md` §4.8 (~:436 — ERROR 에 남는 것은 클래스·LDAP 결과 코드·스택뿐이라는 것과, 막힘이 확인돼도 DN 읽기가 실패하면 500 이라는 것)
- Modify: `docs/onboarding/13-한계와-알려진-문제.md` §4.6 (~:404)
- Modify: `docs/onboarding/15-결정-색인.md` (~:35·:112 목록, ~:568 V3 행, ~:590 구현 중 정해진 것, ~:640-652 바뀐 결정 표)
- Modify: `docs/superpowers/specs/2026-11-28-immediate-revocation-design.md` (§5.2, §9, §11, §13)

**Interfaces:**
- Consumes: 과제 1~3 의 이름·문구. 코드와 다르면 코드가 맞다.

- [ ] **Step 1: 기준 커밋을 정한다**
  Run: `git log --oneline -1 -- core/src/main connector-ldap/src/main app-ldap/src/main`
  고친 온보딩 문서의 머리를 `기준 커밋: <해시7> (revocation-followup, main 에 머지됨)` 으로 올린다. 고치지 않은 문서는 두고.
- [ ] **Step 2: 온보딩을 고친다**
  - 05: DN 다시 읽기의 조건은 "id 검색이 활성을 고르지 못했고 DN 이 베이스 아래" 이고 두 결과를 합친다. 32 는 더할 것이 없을 뿐이다. "이 경로의 로그·예외 메시지에는…" 문장의 범위를 **LDAP 한 사람 읽기**로 좁히고, 예외는 어댑터에서 클래스 이름·결과 코드·스택만 남긴 요약으로 바뀐다고 적는다.
  - 13: "막힌 호출이 `ldap.read-timeout` 까지 남는다" 를 지우고 설계 R5 대로 적는다. 한계 둘을 더한다 — 락 안의 쓰기가 거절된 줄을 적는 WARN 에는 직원 id 가 있다(모든 회차 공통), `org.springframework.ldap` 을 DEBUG 로 켜면 검색 필터에 직원 id 가 보인다. 진단 문구를 잃는다는 것도 적는다(설계 §9).
  - 15: F1~F6 묶음을 즉시 회수 절 아래에 두고, 설계 목록에 2026-11-29 줄을, 바뀐 결정 표에 V3 의 조건과 T5-2(라이브러리 문구)를 적는다.
- [ ] **Step 3: 앞 설계를 고친다** — 설계 §7 의 "앞 설계 문서" 목록 일곱을 그대로 반영한다. 지우지 않고 바로잡되, §13 끝에 `### 13.6 바로잡음 (2026-11-29)` 을 두어 무엇이 왜 틀렸는지와 새 설계로 가는 링크를 적는다.
- [ ] **Step 4: 검증**
  Run: `grep -rn 'read-timeout.*남는다' docs/onboarding docs/superpowers/specs/2026-11-28-immediate-revocation-design.md connector-ldap/src/main`
  Expected: 바로잡음(13.6)과 새 설계의 인용 말고는 없다.
  이어서: 고친 문서의 앵커가 실제 제목과 맞는지 본다(앞 슬라이드의 과제 8 처럼 스크립트로 전부).
- [ ] **Step 5: Commit** — `docs: 즉시 회수의 로그·정규화 충돌·끊긴 호출을 현재 동작으로 고치고 앞 설계의 틀린 기록을 바로잡는다 (즉시 회수 뒤처리)`

---

마무리(메인 세션): 전체 `cleanTest test` → `cleanScaleTest scaleTest`, 최종 리뷰와 수정, 설계 문서의 결과 절. **작업 공간을 지우기 전에 미룬 작은 것을 설계에 모두 옮긴다.** 보고에 적는 검증 주장은 출력이나 파일을 열어 확인한 것만 쓴다. 푸시는 사용자의 말을 기다린다.
