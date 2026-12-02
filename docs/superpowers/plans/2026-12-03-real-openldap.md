# 실제 OpenLDAP 시험과 10만 명 읽기 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 실제 OpenLDAP 컨테이너로 LDAP 읽기의 계약 시험을 돌린다. 10만 명 전체 읽기를 우리 어댑터를 거쳐 재고, 운영 문서에 OpenLDAP 서비스 계정 설정을 적는다.

**Architecture:**
- connector-ldap testFixtures 에 Testcontainers 픽스처 `OpenLdapContainer` 를 둔다. 이미지는 docker-compose 와 같은 digest 이고, 띄운 뒤 `execInContainer` 로 fsync 끄기·시드·서비스 계정·한도를 건다.
- 계약 시험은 connector-ldap `test` 에, 10만 명은 connector-ldap `@ScaleTest` 에 둔다. 모두 관리자가 아닌 서비스 계정으로 붙는다.
- 10만 명 조직도는 `OrgChartFixture` 를 배수로 키워 만든다.
- 제품 코드는 바꾸지 않는다.

**Tech Stack:** Java 17, Gradle 8.11.1, Testcontainers(기존 BOM), Spring LDAP 3.3.8/JNDI, UnboundID 7.0.1(비교용 임베디드 서버), JUnit 5, AssertJ, logback `ListAppender`.

**Spec:** `docs/superpowers/specs/2026-12-03-real-openldap-design.md`

## Global Constraints

- **이미지 문자열**은 docker-compose 와 같다: `bitnamilegacy/openldap:2.6.10-debian-12-r4@sha256:966fd39ed25813890e9bd57dac56def163bbcfe64967e0bae59ab018d505bd93`.
- **접속 값.**
  - 베이스 `dc=example,dc=com`
  - 관리자 `cn=admin,dc=example,dc=com` / `adminpassword`
  - 서비스 계정 `cn=sync-reader,ou=system,dc=example,dc=com` / `sync-reader-password`
  - 모두 시험 값이다.
- **서비스 계정의 한도 줄:** `olcLimits: dn.exact="cn=sync-reader,ou=system,dc=example,dc=com" size.prtotal=unlimited`.
- **fsync 끄기:** `olcDbNoSync: TRUE`. 시험 전용이고, 운영 문서에 권고로 옮기지 않는다.
- **시간은 단언하지 않는다.** 출력만 한다.
- **제품 코드(`src/main`)는 바꾸지 않는다.** 계약 시험이 실제 서버에서 제품 결함을 드러내면 고치지 말고 멈춰 보고한다(DONE_WITH_CONCERNS). 판정은 컨트롤러가 한다.
- **`OrgChartFixture.오천명()` 의 결과는 바뀌지 않는다**(Task 4 가 못박는다).
- **새 의존성은 없다.** Testcontainers 는 core testFixtures 를 거쳐 connector-ldap 시험·testFixtures 에 이미 있다. UnboundID 는 testFixtures 에 있다.
- **로그·예외 문구 규칙.** 새 로그와 예외 문구에 직원 id·DN 을 싣지 않는다. 시험의 `System.out` 출력에 싣는 것은 괜찮다.
- **시험 이름과 주석.** 시험 메서드 이름은 한국어로 짓고 `// given` `// when` `// then` 표지를 단다. 주변 코드처럼 Javadoc 은 한국어다.
- **Gradle 은 한 번에 하나만 돈다.** 과제에서는 클래스나 모듈 시험만 돌린다(`./gradlew :connector-ldap:test --tests '*X'`, `:core:test --tests '*X'`, `:connector-ldap:scaleTest --tests '*X'`). 전체 `test`·`scaleTest` 는 컨트롤러가 돌린다.
- **git 규칙.**
  - `git stash` 를 쓰지 않는다.
  - `git add -f .superpowers` 를 하지 않는다.
  - 셸 명령은 하나씩 돌린다. `&&` 와 `$(…)` 는 쓰지 않는다.
  - 커밋 끝 줄은 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` 다.
- **되돌림 증명.** 새 시험의 단언 하나하나에 대해, 지키는 코드를 되돌리면 그 단언이 실패하는 것을 본다. 출력 원문을 보고서에 붙이고, 되돌림은 원래대로 되돌린 뒤 커밋한다.

## Review Focus

시험이 직접 다루지 않지만 사람을 물 수 있는 것들이다. 위에서부터 가능성이 크다.

1. **macOS 에서 남의 프로그램이 같은 포트를 받는다.** 그러면 시험이 엉뚱한 서버와 말한다. 기다림 조건은 관리자 바인드가 성공해야 끝나고, 실패하면 컨테이너를 새 포트로 다시 띄운다(`Containers` 와 같은 모양). 리뷰는 기다림 조건이 포트 열림만 보지 않는지 본다.
2. **`ldapadd`·`ldapmodify` 가 실패하는 경우.** 조용히 넘어가면 빈 서버를 읽고, 다른 이유로 통과하는 시험이 된다. 종료 코드를 보고 stderr 를 문구에 싣는다. Task 1 의 `멤버_없는_groupOfNames_는_실제_서버가_거절한다` 가 이 길을 밟는다.
3. **10만 명 시험의 컨테이너가 남는 경우.** 시험이 실패해도 컨테이너는 내려가야 한다. try-with-resources 나 `@Container` 를 쓴다. 리뷰가 본다.
4. **10만 명에서 힙(기본 512MB)이 넘치는 경우.** Task 5 가 다룬다. 넘치면 `scaleTest` 힙을 올리고 크기를 기록한다.
5. **DIT 10만 명의 루트 설정이 어긋나는 경우.** `ldap.dit.root-dn` 이 렌더러의 루트(`ou=CORP`)와 다르면 0명을 읽는다. Task 5 는 `DitLdifRenderer.rootDn()` 으로 설정하고, 수 단언이 이것을 잡는다.

---

### Task 1: `OpenLdapContainer` 픽스처와 크기 한도

**Files:**
- Create: `connector-ldap/src/testFixtures/java/dev/starryeye/organization/ldap/fixture/OpenLdapContainer.java`
- Create: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapSupport.java`
- Create: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapContainerTest.java`

**Interfaces:**
- Produces (testFixtures, `dev.starryeye.organization.ldap.fixture`):
  - 클래스 `public final class OpenLdapContainer extends GenericContainer<OpenLdapContainer>`
  - 상수 `IMAGE`, `BASE_DN`, `ADMIN_DN`, `ADMIN_PASSWORD`, `SERVICE_DN`, `SERVICE_PASSWORD` — 값은 Global Constraints 의 것
  - `public OpenLdapContainer()`
  - `public String 접속_주소()` — `"ldap://" + getHost() + ":" + getMappedPort(1389)`
  - `public void 넣는다(String ldif)` — 관리자로 `ldapadd`
  - `public void 설정을_고친다(String ldif)` — `ldapmodify -Q -Y EXTERNAL -H ldapi:///`
  - `public void 시드를_넣는다(String ldif)` — 시드, `ou=system`, 서비스 계정, 한도 줄
  - `public String 읽기_계정을_더한다(String cn, String password)` — `ou=system` 아래 계정을 한도 줄 **없이** 더하고 DN 을 돌려준다. `시드를_넣는다` 뒤에만 부른다
- Produces (test, `dev.starryeye.organization.ldap`, 클래스 `final class OpenLdapSupport`):
  - `static LdapProperties 서비스_계정으로(OpenLdapContainer ldap, LdapProperties properties)` — urls·baseDn·bindDn·bindPassword 를 채우고, 재시도 대기는 `retryMinBackoff` 10ms·`retryMaxBackoff` 50ms 로 둔다. 같은 객체를 돌려준다
  - `static LdapTemplate 템플릿(LdapProperties properties)` — `new LdapConfig().ldapContextSource(properties)` → `afterPropertiesSet()` → `LdapTemplates.configured(…)`. 운영과 같은 결선이다
  - `static LdapMappingStrategy 전략(LdapProperties properties)` — `"dit".equalsIgnoreCase(properties.getStrategy())` 면 `new DitStrategy(properties, Clock.systemUTC(), SkippedEntryObserver.NOOP)`, 아니면 `GroupOfNamesStrategy` 를 같은 인자로 만든다

**픽스처 규칙:**
- **환경.** docker-compose 와 같은 값(`LDAP_ROOT`, `LDAP_ADMIN_USERNAME=admin`, `LDAP_ADMIN_PASSWORD`, `LDAP_SKIP_DEFAULT_TREE=yes`)에 `LDAP_CONFIGURE_PPOLICY=yes` 를 더한다. `LDAP_CUSTOM_LDIF_DIR` 은 주지 않는다. 노출 포트는 1389 다.
- **이미지 참조.** `DockerImageName.parse(IMAGE)` 가 태그와 digest 를 함께 받지 않으면, 태그를 뺀 `bitnamilegacy/openldap@sha256:966f…` 로 띄운다. digest 가 같으니 같은 이미지다. `IMAGE` 상수는 docker-compose 문자열 그대로 둔다.
- **기다림.** 로그 `** Starting slapd **` 를 본 뒤 `getHost()`·매핑 포트로 관리자 바인드(UnboundID `LDAPConnection`)가 성공해야 끝난다. 실패는 시작 실패다.
  - 시작 상한 60초.
  - 시작 시도 `Containers.시작_시도`(3).
- **`containerIsStarted`.** 다음을 `설정을_고친다` 로 건다.
  ```
  dn: olcDatabase={2}mdb,cn=config
  changetype: modify
  replace: olcDbNoSync
  olcDbNoSync: TRUE
  ```
- **`넣는다`·`설정을_고친다`.**
  - LDIF 를 `copyFileToContainer(Transferable.of(바이트), "/tmp/<UUID>.ldif")` 로 복사한다.
  - `execInContainer("sh", "-c", "<명령> -f <경로> > /dev/null")` 로 돌린다.
  - 종료 코드가 0 이 아니면 `IllegalStateException("ldapadd 가 실패했다(exit N): " + stderr)` 를 던진다. `ldapmodify` 도 같은 모양이다.
  - `ldapadd` 는 컨테이너 안에서 `-x -H ldap://localhost:1389 -D <관리자> -w <비밀번호>` 로 붙는다.
- **`시드를_넣는다`.** `넣는다(ldif)` 뒤에 `ou=system`(organizationalUnit)과 서비스 계정을 넣는다. 서비스 계정은 objectClass `person`, `cn`·`sn`·`userPassword` 를 갖는다. 그다음 `설정을_고친다` 로 `add: olcLimits` 한도 줄을 건다.

- [ ] **Step 1: 시험을 쓴다 (`OpenLdapContainerTest`, `@Testcontainers`, `@Container static final OpenLdapContainer LDAP`)**

  `@BeforeAll` 에서 `LDAP.시드를_넣는다(시드)` 를 부른다.
  - 시드: 베이스(`domain`), `ou=people`, `ou=groups`, 직원 `uid=u000…u599`(inetOrgPerson, `cn`·`sn`·`displayName`·`mail`), 그룹 `cn=G1`(600명 모두 member). 시험이 만든다.
  - 설정: `서비스_계정으로(LDAP, EmbeddedLdapSupport.이름기반())`, `setPageSize(100)`.

  ```java
  @Test void 도커_컴포즈와_같은_이미지다() {
      // when
      String compose = Files.readString(Path.of("../docker-compose.yml"));
      // then
      assertThat(compose).contains("image: " + OpenLdapContainer.IMAGE);
  }

  @Test void 서비스_계정은_페이징으로_500명을_넘겨_다_읽는다() {
      // when — new LdapDirectorySnapshotSource(템플릿(p), 전략(p), p).fetchAll().block(Duration.ofMinutes(1))
      // then
      assertThat(snapshot.users()).hasSize(600);
  }

  @Test void 한도를_풀지_않은_계정은_500명에서_크게_실패한다() {
      // given — String dn = LDAP.읽기_계정을_더한다("plain-reader", "plain-reader-password"); 설정의 bindDn·bindPassword 를 그 계정으로
      //         ListAppender 를 LdapDirectorySnapshotSource 로거에 단다
      // when, then
      assertThatThrownBy(() -> source.fetchAll().block(Duration.ofMinutes(1)))
              .isInstanceOf(org.springframework.ldap.SizeLimitExceededException.class);
      assertThat(appender.list).noneMatch(e -> e.getFormattedMessage().contains("재시도"));
  }

  @Test void 멤버_없는_groupOfNames_는_실제_서버가_거절한다() {
      // when, then — 2026-09-07(bae27c6)에 임베디드 서버가 가린 스키마
      assertThatThrownBy(() -> LDAP.넣는다("""
              dn: cn=EMPTY,ou=groups,dc=example,dc=com
              objectClass: groupOfNames
              cn: EMPTY
              """))
              .isInstanceOf(IllegalStateException.class)
              .hasMessageContaining("(65)");
  }
  ```

- [ ] **Step 2: 픽스처 없이 컴파일 실패를 본다**

  Run: `./gradlew :connector-ldap:test --tests '*OpenLdapContainerTest'`
  Expected: 컴파일 실패(`OpenLdapContainer` 가 없다).

- [ ] **Step 3: `OpenLdapContainer` 와 `OpenLdapSupport` 를 위 규칙대로 쓴다**

- [ ] **Step 4: 시험이 통과하는 것을 본다**

  Run: `./gradlew :connector-ldap:test --tests '*OpenLdapContainerTest'`
  Expected: 4개 PASS.

- [ ] **Step 5: 되돌려 본다 (각각 따로 돌리고 원래대로 되돌린다)**

  | 되돌림 | 실패해야 할 시험 |
  |---|---|
  | `IMAGE` 의 digest 한 글자를 바꾼다 | `도커_컴포즈와_같은_이미지다` |
  | `시드를_넣는다` 에서 한도 줄을 뺀다 | `서비스_계정은_페이징으로_500명을_넘겨_다_읽는다`(`SizeLimitExceededException`) |
  | `LdapTemplates.configured` 의 `setIgnoreSizeLimitExceededException(false)` 를 `true` 로 바꾼다 | `한도를_풀지_않은_계정은_500명에서_크게_실패한다`(잘린 그림으로 성공) |
  | `넣는다` 가 종료 코드를 보지 않는다 | `멤버_없는_groupOfNames_는_실제_서버가_거절한다` |

  `재시도` 단언은 `LdapDirectorySnapshotSource.다시_읽어도_같은가` 에서 `SizeLimitExceededException` 줄을 빼서 본다. WARN 이 생겨 실패해야 한다.

- [ ] **Step 6: 커밋**

  ```bash
  git add connector-ldap/src/testFixtures/java/dev/starryeye/organization/ldap/fixture/OpenLdapContainer.java connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapSupport.java connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapContainerTest.java
  git commit -m "test: 실제 OpenLDAP 컨테이너 픽스처 — 서비스 계정은 size.prtotal 을 풀어야 500명을 넘겨 읽고, 풀지 않으면 코드 4 로 크게 실패한다 (실제 OpenLDAP)"
  ```

---

### Task 2: 읽기 계약 (C1·C2·C3·C7)

**Files:**
- Create: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapReadContractTest.java`
- Create: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapHiddenLockAttributeTest.java`

**Interfaces:**
- Consumes: Task 1 의 `OpenLdapContainer`(`시드를_넣는다`, `설정을_고친다`, 상수)와 `OpenLdapSupport` 세 메서드, `EmbeddedLdapSupport.이름기반()`(public static), `EmbeddedLdapListener.리스너(String)`·`접속_주소(InMemoryDirectoryServer)`.

**시드(`OpenLdapReadContractTest` 가 문자열로 둔다).** 두 트리를 한 시드에 둔다. 두 전략의 검색 베이스가 서로의 트리를 보지 않는다.
- **groupOfNames 트리.**
  - `ou=people` 에 `uid=u1…u5`. `u2` 는 `pwdAccountLockedTime: 000001010000Z`, `u3` 는 `pwdAccountLockedTime: 20261201000000Z` 다.
  - `ou=groups` 에 `G1`(member `u1`, `u2`, `cn=G2,ou=groups,…`), `G2`(`u3`), `G3`(`u4`, `u5`). `description` 을 둔다.
- **DIT 트리.** `ou=company` 아래 `ou=A`, `ou=B,ou=A`, `ou=C` 와 직원 `uid=d1…d5` 를 그 OU 들에 나눠 둔다. `d2` 는 영구 잠금이다. OU 마다 `description` 을 둔다.

- [ ] **Step 1: 시험을 쓴다 (`OpenLdapReadContractTest`, 컨테이너 하나, `@BeforeAll` 에 시드)**

  비교용 임베디드 서버를 쓰는 시험이 있다. 같은 시드를 `InMemoryDirectoryServer` 에 넣는다. 설정은 다음과 같다.
  - `setSchema(null)`. ppolicy 속성이 기본 스키마에 없기 때문이다.
  - 관리자 자격 `ADMIN_DN`/`ADMIN_PASSWORD`, `EmbeddedLdapListener.리스너("contract")`.
  - 템플릿은 `OpenLdapSupport.템플릿` 에 URL·bind 만 바꾼 설정으로 만든다.

  ```java
  @Test void groupOfNames_를_임베디드_서버와_같은_그림으로_읽는다() {
      // given — 이름기반(), pageSize 2. OpenLDAP 은 서비스 계정, 임베디드는 관리자
      // when — 양쪽 LdapDirectorySnapshotSource.fetchAll().block()
      // then
      assertThat(실제).isEqualTo(임베디드);
      assertThat(실제.users()).hasSize(5);
      assertThat(실제.groups()).hasSize(3);
  }

  @Test void DIT_를_임베디드_서버와_같은_그림으로_읽는다() {
      // given — 이름기반(), setStrategy("dit"), getDit().setRootDn("ou=company"), pageSize 2
      // then
      assertThat(실제).isEqualTo(임베디드);
      assertThat(실제.users()).hasSize(5);
  }

  @Test void 기본_id_는_서버가_만든_entryUUID_이고_다시_읽어도_같다() {
      // given — new LdapProperties()(운영 기본값, entryUUID), pageSize 2, groupOfNames
      // when — 두 번 읽는다
      // then
      assertThat(첫째.users().keySet()).hasSize(5).allMatch(id -> id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
      assertThat(첫째.groups().keySet()).hasSize(3).allMatch(id -> id.matches(UUID_꼴));
      assertThat(둘째).isEqualTo(첫째);
  }

  @Test void ppolicy_영구_잠금만_비활성이다() {
      // given — 이름기반(), groupOfNames, 서비스 계정
      // then
      assertThat(snapshot.users().get("u2").active()).isFalse();
      assertThat(snapshot.users().get("u3").active()).as("시각 값은 일시 잠금이라 활성").isTrue();
      assertThat(snapshot.users().get("u1").active()).as("속성이 없으면 활성").isTrue();
  }
  ```

- [ ] **Step 2: 시험을 쓴다 (`OpenLdapHiddenLockAttributeTest`, 자기 컨테이너)**

  - **시드.** `ou=people` 에 `u1`(영구 잠금)·`u2`, `ou=groups` 에 `G1`(member `u1`, `u2`).
  - **ACL.** `시드를_넣는다` 뒤 `설정을_고친다` 로 건다.
    ```
    dn: olcDatabase={2}mdb,cn=config
    changetype: modify
    add: olcAccess
    olcAccess: {0}to attrs=pwdAccountLockedTime by dn.exact="cn=sync-reader,ou=system,dc=example,dc=com" none by * read
    olcAccess: {1}to * by * read
    ```

  ```java
  @Test void 잠금_속성을_못_읽으면_잠긴_사람이_오류_없이_활성으로_읽힌다() {
      // given — 이름기반(), groupOfNames, 서비스 계정
      // when
      DirectorySnapshot snapshot = source.fetchAll().block(Duration.ofMinutes(1));
      // then — 재활성 가드의 전제(13 §3.12 의 "속성 없이 온다")를 실제 서버에서 본다
      assertThat(snapshot.users().get("u1").active()).isTrue();
  }
  ```

- [ ] **Step 3: 두 클래스를 돌린다**

  Run: `./gradlew :connector-ldap:test --tests '*OpenLdapReadContractTest' --tests '*OpenLdapHiddenLockAttributeTest'`
  Expected: 5개 PASS. 실패하면 서버가 임베디드와 다르게 읽은 것이다. 시험을 고치지 말고 그림의 차이를 보고서에 적어 DONE_WITH_CONCERNS 로 멈춘다.

- [ ] **Step 4: 되돌려 본다**

  | 되돌림 | 실패해야 할 시험 |
  |---|---|
  | `PagedLdapSearch.search` 의 페이징 갈래에서 `paged.search(…)` 를 바깥 `template.search(…)` 로 바꾼다(쪽마다 새 커넥션) | 임베디드 비교 둘. 실제 서버가 쿠키를 거절한다 |
  | `AccountStatus` 의 영구 잠금 판정이 늘 false 를 돌려준다 | `ppolicy_영구_잠금만_비활성이다` |
  | `GroupOfNamesStrategy` 의 직원 요청 속성에서 식별 속성을 뺀다 | `기본_id_는_서버가_만든_entryUUID_이고_다시_읽어도_같다` |
  | 시험에서 ACL 줄을 걸지 않는다 | `잠금_속성을_못_읽으면_잠긴_사람이_오류_없이_활성으로_읽힌다` |

  첫 되돌림을 임베디드 쪽만으로 돌리면 통과하는지도 한 번 본다. `bae27c6` 가 말한 관대함의 증거로 보고서에 적는다.

- [ ] **Step 5: 커밋**

  ```bash
  git add connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapReadContractTest.java connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapHiddenLockAttributeTest.java
  git commit -m "test: 실제 OpenLDAP 읽기 계약 — 두 전략이 임베디드 서버와 같은 그림, entryUUID id, ppolicy 영구 잠금, 가려진 잠금 속성은 활성 (실제 OpenLDAP)"
  ```

---

### Task 3: 한 사람 읽기 계약 (C4·C5)

**Files:**
- Create: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapAccountReadContractTest.java`

**Interfaces:**
- Consumes: Task 1 의 `OpenLdapContainer`·`OpenLdapSupport`, `LdapDirectoryAccountSource(List<LdapTemplate>, LdapMappingStrategy)`, `DirectoryAccountSource.AccountState`, `LdapFailureSummary`(같은 패키지).

**시드.**
- `ou=people` 에 `uid=kim`(영구 잠금)과 `uid=lee` 를 둔다.
- `ou=sub,ou=people` 에 `uid=Kim`(활성)을 둔다.
- `ou=groups` 에 `G1`(member 셋)을 둔다.
- 설정은 `이름기반()` 이다.

- [ ] **Step 1: 시험을 쓴다**

  ```java
  @Test void 대소문자만_다른_두_엔트리는_요청_id_와_정확히_같은_쪽으로_판정한다() {
      // then — 서버는 (uid=kim) 에 둘 다 돌려준다(대소문자 무시)
      assertThat(source.accountState("kim", "uid=kim,ou=people,dc=example,dc=com").block(초30)).isEqualTo(BLOCKED);
      assertThat(source.accountState("Kim", "uid=Kim,ou=sub,ou=people,dc=example,dc=com").block(초30)).isEqualTo(ACTIVE);
  }

  @Test void 활성과_없음을_가린다() {
      assertThat(source.accountState("lee", "uid=lee,ou=people,dc=example,dc=com").block(초30)).isEqualTo(ACTIVE);
      assertThat(source.accountState("gone", "uid=gone,ou=people,dc=example,dc=com").block(초30)).isEqualTo(ABSENT);
  }

  @Test void 틀린_비밀번호는_실제_서버_문구에서_결과_코드_49_를_읽는다() {
      // given — 서비스 계정 DN 에 비밀번호 "wrong-password"
      // when, then
      assertThatThrownBy(() -> source.accountState("lee", "uid=lee,ou=people,dc=example,dc=com").block(초30))
              .isInstanceOf(DirectoryReadException.class)
              .hasMessage("디렉터리에서 직원을 읽지 못했습니다(AuthenticationException, LDAP 결과 코드 49)")
              .cause().isInstanceOf(LdapFailureSummary.class)
              .hasMessage("org.springframework.ldap.AuthenticationException (LDAP 결과 코드 49)");
  }
  ```

- [ ] **Step 2: 돌린다**

  Run: `./gradlew :connector-ldap:test --tests '*OpenLdapAccountReadContractTest'`
  Expected: 3개 PASS. 실패하면 Task 2 Step 3 과 같이 멈춰 보고한다.

- [ ] **Step 3: 되돌려 본다**

  | 되돌림 | 실패해야 할 시험 |
  |---|---|
  | `SingleAccountRead` 의 정확 일치(`c.id().equals(employeeId)`)를 `equalsIgnoreCase` 로 바꾼다 | 첫째(`kim` 이 ACTIVE 로) |
  | DN 다시 읽기의 `NameNotFoundException` → 없음 변환을 뺀다 | 둘째의 `gone` |
  | `LdapFailureSummary` 의 결과 코드 정규식이 맞지 않게 바꾼다(예: `error code` → `error kode`) | 셋째 |

- [ ] **Step 4: 커밋**

  ```bash
  git add connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapAccountReadContractTest.java
  git commit -m "test: 실제 OpenLDAP 한 사람 읽기 계약 — 대소문자만 다른 두 엔트리, 활성·막힘·없음, 실제 서버 문구의 결과 코드 49 (실제 OpenLDAP)"
  ```

---

### Task 4: `OrgChartFixture.배수` 와 `십만명()`

**Files:**
- Modify: `core/src/testFixtures/java/dev/starryeye/organization/core/fixture/OrgChartFixture.java`
- Modify: `core/src/test/java/dev/starryeye/organization/core/fixture/OrgChartFixtureTest.java`

**Interfaces:**
- Produces:
  - `public static OrgChart 배수(int k)` — k ≥ 1. 아니면 `IllegalArgumentException`
  - `public static OrgChart 십만명()` — `배수(십만명_배수)`
  - `public static final int 십만명_배수` — 직원이 100,000 이상이 되는 가장 작은 k. 계산으로는 23(직원 = 1,658 + 4,466k)이고, 시험이 정한다
  - `오천명()` 은 `배수(1)` 이다

**규칙.**
- 층마다 조직 수(`l3`·`l4`·`l5`·`l6`)와 겸직 수(166)를 k 배로 늘린다.
- 직속 인원, 대형 조직 1,600, 빈 조직 5, 회사 직속 8, 부문 직속 10, `겸직_시작번호` 는 그대로 둔다.
- 랜드마크 코드는 그대로다. k ≥ 1 이면 모두 존재한다.

- [ ] **Step 1: 바꾸기 전에 지문 시험을 쓰고, 지금 코드에서 값을 잰다**

  ```java
  @Test void 오천명은_바뀌지_않는다() {
      OrgChart chart = OrgChartFixture.오천명();
      assertThat(chart.snapshot().users()).hasSize(직원수);          // 잰 값
      assertThat(chart.snapshot().groups()).hasSize(조직수);         // 잰 값
      assertThat(chart.멤버십수()).isEqualTo(멤버십수);              // 잰 값
      assertThat(chart.child간선수()).isEqualTo(간선수);             // 잰 값
      assertThat(지문(chart)).isEqualTo("<잰 SHA-256 16진수>");
  }
  ```

  `지문(chart)` 은 정렬한 정본 글의 SHA-256 소문자 16진수다. 스냅샷 맵의 순회 순서는 실행마다 달라 정렬한다.
  - 직원은 id 순으로 `DirectoryUser.toString()` 한 줄씩 쓴다.
  - 조직은 id 순으로 `id|externalId|displayName|멤버들` 한 줄씩 쓴다. 멤버들은 `members()` 의 순회 순서를 그대로 `type:id` 로 쉼표로 잇는다.
  - 마지막 줄은 `landmarks().toString()` 이다.

  잴 때는 자리 채움 값으로 한 번 돌려, 실패 메시지에서 실제 값을 옮긴다.
  - Run: `./gradlew :core:test --tests '*OrgChartFixtureTest'`
  - Expected: 지금 코드에서 PASS.
  - 같은 명령을 한 번 더 돌려도 PASS 여야 한다. 실행마다 같은 지문이라는 뜻이다.

- [ ] **Step 2: 새 시험을 쓴다**

  ```java
  @Test void 배수_1_은_오천명과_같다() {
      assertThat(OrgChartFixture.배수(1).snapshot()).isEqualTo(OrgChartFixture.오천명().snapshot());
      assertThat(OrgChartFixture.배수(1).landmarks()).isEqualTo(OrgChartFixture.오천명().landmarks());
  }

  @Test void 십만명은_직원이_십만_이상이고_배수가_하나_작으면_미만이다() {
      assertThat(OrgChartFixture.십만명().snapshot().users().size()).isGreaterThanOrEqualTo(100_000);
      assertThat(OrgChartFixture.배수(OrgChartFixture.십만명_배수 - 1).snapshot().users().size()).isLessThan(100_000);
  }
  ```

  기존 모양 시험(`깊이가_들쭉날쭉하다`, `중간조직은_직속과_자식을_모두_갖는다`, `겸직은_깊이가_다른_두_부문에_걸친다`, `대형조직이_청크를_넘긴다`, `빈_조직이_있다`, `순환이_없다`, `기대소속이_조상까지_담는다`, `랜드마크가_용도에_맞는다`, `대표직원은_소속이_하나다`)를 `@ParameterizedTest` + `@MethodSource` 로 바꾼다. 대상은 `오천명()` 과 `배수(3)` 둘이다. `임계값을_전부_넘긴다`·`결정론적이다` 는 그대로 둔다.

- [ ] **Step 3: 컴파일 실패를 본다**

  Run: `./gradlew :core:test --tests '*OrgChartFixtureTest'`
  Expected: 컴파일 실패(`배수` 가 없다).

- [ ] **Step 4: `배수(int k)`·`십만명()`·`십만명_배수` 를 규칙대로 쓴다**

  `가지설계` 의 층 수에 k 를 곱한다. `겸직수` 는 인스턴스 값(166×k)이다.

- [ ] **Step 5: 돌린다**

  Run: `./gradlew :core:test --tests '*OrgChartFixtureTest'`
  Expected: 모두 PASS. `오천명은_바뀌지_않는다` 도 PASS(지문 그대로)다.

- [ ] **Step 6: 되돌려 본다**

  | 되돌림 | 실패해야 할 시험 |
  |---|---|
  | `겸직수` 의 기본 166 을 167 로 바꾼다 | `오천명은_바뀌지_않는다` |
  | `십만명_배수` 를 24 로 바꾼다 | `십만명은_직원이_…` 의 둘째 줄 |
  | 대형 조직 인원에도 k 를 곱한다 | `배수(3)` 쪽 모양 시험이 실패하는지 본다. 실패하지 않으면 그대로 적는다 — 모양 시험의 범위다 |

- [ ] **Step 7: 커밋**

  ```bash
  git add core/src/testFixtures/java/dev/starryeye/organization/core/fixture/OrgChartFixture.java core/src/test/java/dev/starryeye/organization/core/fixture/OrgChartFixtureTest.java
  git commit -m "test: 조직도 픽스처를 배수로 키운다 — 십만명()(배수 23), 오천명()은 지문으로 못박는다 (실제 OpenLDAP)"
  ```

---

### Task 5: 10만 명 읽기 규모 시험

**Files:**
- Create: `connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapScaleReadTest.java`
- Modify(넘칠 때만): `connector-ldap/build.gradle`

**Interfaces:**
- Consumes: Task 1 의 `OpenLdapContainer`·`OpenLdapSupport`, Task 4 의 `OrgChartFixture.십만명()`, `LdifRenderer(String baseDn)`, `DitLdifRenderer(String baseDn, String 루트조직)`·`rootDn()`, `OrgChartEditor.편집한다(chart).겸직을_모두_푼다().완성()`, `@ScaleTest`(core testFixtures), `LdapDirectoryAccountSource`.

**규칙.**
- 시험 메서드 둘은 각자 `try (var ldap = new OpenLdapContainer()) { ldap.start(); … }` 로 자기 컨테이너를 띄우고 내린다.
  - `groupOfNames_10만명을_읽는다`
  - `DIT_10만명을_읽는다` — 겸직을 푼 조직도, `DitLdifRenderer(BASE_DN, chart.landmarks().회사())`, `setStrategy("dit")`, `getDit().setRootDn(renderer.rootDn())`
- 설정은 운영 기본값 `new LdapProperties()` 에 `서비스_계정으로` 만 더한다. id 는 `entryUUID`, 쪽은 500 이다.
- 읽기 `LdapDirectorySnapshotSource.fetchAll().block(Duration.ofMinutes(10))` 를 세 번 잇달아 한다. 매번 단언한다.
  - 직원 수 = 조직도 직원 수
  - 조직 수 = 조직도 조직 수
  - 사람 소속 수(`MemberType.USER` 멤버 합) = `chart.멤버십수()`
  - 하위 조직 수(`MemberType.GROUP` 멤버 합) = `chart.child간선수()`
- 출력 꼴은 아래와 같다. 힙은 스냅샷을 쥔 채 `System.gc()` 뒤 `totalMemory - freeMemory` 이고, `maxMemory` 도 적는다.
  ```
  === OpenLDAP 10만 명 읽기 (<전략>) ===
  조직도: 직원 N / 조직 M / 소속 X / 하위 조직 Y
  적재 S초 (LDIF Z MB)
  읽기 1: a초 / 힙 h MB (최대 m MB)
  읽기 2: …
  읽기 3: …
  한 사람 읽기: t ms
  ```
- 한 사람 읽기는 마지막 스냅샷의 직원 하나(id 순 첫째)로 `accountState(user.id(), user.externalId())` 를 부른다. `ACTIVE` 인지 단언하고 시간만 출력한다.

- [ ] **Step 1: 시험을 쓴다** (위 규칙 그대로)

- [ ] **Step 2: 돌린다**

  Run: `./gradlew :connector-ldap:scaleTest --tests '*OpenLdapScaleReadTest'`
  Expected: 2개 PASS. 출력 두 덩이의 원문을 보고서에 그대로 옮긴다(`build/test-results` 의 XML 의 system-out 또는 콘솔).
  - **`OutOfMemoryError` 면** `connector-ldap/build.gradle` 에 `tasks.named('scaleTest') { maxHeapSize = '1g' }` 를 더한다. 모자라면 2g 로 올리고, 필요한 크기를 보고서에 적는다.
  - **수가 맞지 않으면** 시험을 고치지 말고 차이를 적어 DONE_WITH_CONCERNS 로 멈춘다.

- [ ] **Step 3: 되돌려 본다**

  `PagedLdapSearch.search` 가 첫 쪽만 읽게 바꾼다(`hasMore = false`). 두 시험이 수 단언에서 실패해야 한다.

- [ ] **Step 4: 커밋**

  ```bash
  git add connector-ldap/src/test/java/dev/starryeye/organization/ldap/OpenLdapScaleReadTest.java
  git commit -m "test: 실제 OpenLDAP 10만 명 읽기 규모 시험 — 두 전략, 세 번 읽어 수를 단언하고 시간·힙·한 사람 읽기를 출력한다 (실제 OpenLDAP)"
  ```
  (`build.gradle` 을 바꿨으면 함께 넣는다.)

---

### Task 6: 문서

**Files:**
- Modify:
  - `docs/onboarding/13-한계와-알려진-문제.md`
  - `docs/onboarding/11-운영.md`
  - `docs/onboarding/12-장애와-복구.md`
  - `docs/onboarding/05-LDAP-동기화.md`
  - `docs/onboarding/14-개발-가이드.md`
  - `docs/onboarding/15-결정-색인.md`
  - `docker-compose.yml`(주석만)
  - `README.md`(해당 문구가 있으면)

**Interfaces:**
- Consumes: Task 5 보고서의 출력 두 덩이(컨트롤러가 디스패치에 붙인다), 설계 §1.1 의 P1~P8, 이 계획의 클래스 이름.

**바꿀 것.**
- [ ] **Step 1: 13.**
  - **§5.1.** 무엇·영향·우회·상태를 잰 값으로 고친다. 전략별로 세 번의 초, 힙, 적재, 한 사람 읽기를 적고, 서버 몫(P8 약 1초)을 견준다. 환경은 노트북 Docker·네트워크 지연 없음·MDB 전부 메모리다. 상태는 "일부 확인(설계 2026-12-03) — 실제 AD·네트워크 너머는 확인하지 못함" 이다. 끝 표의 `10만 명 LDAP 읽기 시간` 줄도 맞춘다.
  - **§4.6.** "확인하지 못함" 목록의 "실제 AD·OpenLDAP 의 대소문자 무시 일치" 를 "실제 AD 의 대소문자 무시 일치(OpenLDAP 은 확인함 — `OpenLdapAccountReadContractTest`)" 로 고친다.
  - **§3.12.** "속성 없이 온다(가정)" 에 "OpenLDAP 에서는 ACL 로 가린 속성이 오류 없이 빠지는 것을 확인함(`OpenLdapHiddenLockAttributeTest`), AD 는 확인하지 못함" 을 더한다.
- [ ] **Step 2: 11.**
  - **`ldap.bind-dn` 줄(설정 표)과 운영 값 표.** OpenLDAP 이면 그 계정에 한도 줄(Global Constraints 의 꼴, DN 은 배포의 계정)이 있어야 한다고 적는다. 없으면 500명을 넘는 디렉터리에서 매 회차가 결과 코드 4 로 `FAILED` 다. 관리자(rootdn)에는 한도가 없다. AD 는 해당하지 않는다(쪽 한도 `MaxPageSize` 만 있고 페이징이 넘는다).
  - **인프라 표의 OpenLDAP 줄**("수동 검증 전용(자동 시험은 임베디드…)")을 고친다. 같은 이미지(digest)를 자동 시험의 `OpenLdapContainer` 가 띄운다.
  - **"확인하지 못함" 목록의 대소문자 줄**을 §4.6 과 같게 고친다.
- [ ] **Step 3: 12.** LDAP 실패 증상 절에 새 항목을 둔다. 증상은 "모든 회차가 크기 한도(결과 코드 4, `SizeLimitExceededException`)로 `FAILED`, 서비스 계정, OpenLDAP, 직원 500명 이상" 이다. 원인은 P1, 고치는 법은 P2 의 한 줄이다. 다시 읽지 않는 실패라 다음 정각에도 같다.
- [ ] **Step 4: 05.** 결과 코드 표의 `SizeLimitExceededException | 4 — 크기 한도` 줄에 OpenLDAP 서비스 계정의 기본 한도(500)를 덧붙이고 11 로 잇는다.
- [ ] **Step 5: 14.**
  - **§3.5.** 다음 절 "실제 OpenLDAP" 을 더한다. 적을 것은 다음과 같다.
    - `OpenLdapContainer` 가 하는 일: 이미지·fsync 끄기·서비스 계정·한도.
    - 시험 네 클래스와 무엇을 보는지, 규모 시험 `OpenLdapScaleReadTest`.
    - 임베디드와 나눈 몫: 서버의 의미는 실제 서버, AD 흉내는 임베디드.
    - 이미지를 바꿀 때 두 자리를 함께 바꾼다.
  - **시험 구조 표**(LDAP 읽기 줄)와 **컨테이너 이미지 줄**, **§3.5 첫 문단**("실제 OpenLDAP 으로 확인하는 일은 `docker-compose` 가 맡는다"), **로컬 인프라 표의 OpenLDAP 줄**("사람이 직접 훑어 보는 용도(자동 시험은 임베디드 서버를 쓴다)")을 고친다.
- [ ] **Step 6: 15.** 새 절을 둔다. 설계 2026-12-03 의 결정 표(O1~O9)와 받아들인 한계(설계 §6)를 다른 절과 같은 꼴로 적는다. 소유자는 "진행"(2026-12-03)이라고만 했고 결정은 모두 그 추천이다.
- [ ] **Step 7: docker-compose.yml 주석.** "자동화 테스트는 임베디드 UnboundID LDAP 서버를 쓴다" 를 고친다. 계약 시험·규모 시험이 같은 이미지를 `OpenLdapContainer` 로 띄우고, 이미지를 바꾸면 그 상수도 함께 바꾼다(시험이 같은 문자열인지 본다).
- [ ] **Step 8: 남은 문구를 찾는다.** `README.md` 와 `docs/onboarding/` 에서 `임베디드`·`OpenLDAP`·`수동 검증` 을 찾아 "자동 시험은 임베디드만" 이라는 뜻이 남은 곳을 고친다. 찾은 자리와 고친 것을 보고서에 적는다.
- [ ] **Step 9: 머리의 기준 커밋.** 고친 온보딩 문서의 머리를 `기준 커밋: <Task 5 의 커밋> (real-openldap, main 에 머지됨)` 으로 바꾼다.
- [ ] **Step 10: 커밋**

  ```bash
  git add docs/onboarding docker-compose.yml README.md
  git commit -m "docs: 실제 OpenLDAP 시험과 10만 명 읽기 — 13 §5.1 잰 값, OpenLDAP 서비스 계정의 size.prtotal 한도(11·12·05), 시험 구조(14), 결정 색인(15) (실제 OpenLDAP)"
  ```
