# organization

LDAP / SCIM 디렉터리의 조직·직원 관계를 [OpenFGA](https://openfga.dev) 튜플로 동기화하는 서버.

권한 부여 자체를 하지 않는다. 인가 판단은 애플리케이션들이 OpenFGA에 직접 묻는다. 이 서버가 하는 일은
디렉터리(누가 어느 조직 소속인가)를 읽어 OpenFGA가 이해하는 관계로 옮기고, 그 상태를 DynamoDB에
보관하는 것뿐이다.

- 설계: [docs/superpowers/specs/2026-08-14-organization-sync-design.md](docs/superpowers/specs/2026-08-14-organization-sync-design.md)
- 구현 계획: [docs/superpowers/plans/](docs/superpowers/plans/)

## 왜 이런 서버가 필요한가

조직도는 여러 시스템이 각자의 방식으로 들고 있다. 어떤 곳은 LDAP, 어떤 곳은 SCIM을 지원하는 IdP를
쓴다. 이 서버는 그 차이를 흡수해서 하위 시스템들이 "이 사람이 이 조직(과 그 상위 조직들)에 속하는가"
라는 질문 하나만 OpenFGA에 던지면 되게 만든다.

LDAP와 SCIM은 성격이 정반대라 같은 코드로 다룰 수 없다.

- **LDAP은 pull 모델이다.** 서버가 주기적으로 전체를 읽어온다. 무엇이 바뀌었는지는 LDAP 자신도
  알려주지 않는다. 그래서 이번에 읽은 전체 상태를 **직전 스냅샷과 diff**해서 델타를 직접 계산한다.
- **SCIM은 push 모델이다.** IdP가 변경 건별로 요청을 보낸다. 델타가 이미 주어진 셈이라 diff가
  필요 없다.

두 커넥터는 이 차이만 흡수하고, 그 이후의 파이프라인(`TupleDelta` → OpenFGA 쓰기 → DynamoDB 반영)은
완전히 공유한다.

## 스냅샷이 왜 있는가

OpenFGA에는 지금 어떤 튜플이 있는지 물어볼 수 있는 read API가 있지만, 이 서버는 평소에 그것을 **쓰지
않는다** — 재적재의 장부 훑기와, 기준선을 믿을 수 없는 LDAP 회차(지난 회차가 기록 전에 멈춘 뒤, 스냅샷이 아직 없는 첫 회차 — 아래 "재적재·수동 동기화")만 예외다. 동기화의 diff는 "LDAP에서
방금 읽은 것"과 "직전 sync가 실제로 OpenFGA에 반영했다고 기록해 둔 것"(스냅샷)을 비교해서 계산된다.

이 결정은 파이프라인 전체를 단순하게 만든다.

1. 새 델타를 **OpenFGA에 먼저 적용**한다.
2. **실제로 성공한 튜플만** 새 스냅샷으로 커밋한다. 실패한 튜플은 새 스냅샷에 들어가지 않는다.
3. 다음 sync는 그 스냅샷을 기준으로 diff를 다시 계산하므로, 실패했던 튜플이 자동으로 다시 델타에
   잡힌다.

재시도 큐도, 실패 상태를 추적하는 별도 상태머신도 필요 없는 이유가 이것이다. 대가로 **드리프트를
감지할 수 없다** — 누군가 OpenFGA를 이 서버를 거치지 않고 직접 고치면 스냅샷과 실제가 어긋나도
알 방법이 없다. 이걸 되돌리는 수단이 `rebuild`(아래 관리 API 참고)다 — 재적재는 장부를 Read로 훑어 조직도가
요구하지 않는 줄을 지우므로, 스냅샷에 없는 찌꺼기까지 치운다.

현재상태(`DirectoryStateRepository`)와 스냅샷은 서로 다른 것을 기록한다는 점도 중요하다.
현재상태는 "LDAP/SCIM에서 읽은 사실 그대로", 스냅샷은 "OpenFGA에 실제로 반영된 것"이다. 부분
실패가 나면 둘이 갈린다.

**최신 스냅샷은 기간과 상관없이 남는다.** 스냅샷은 `dynamodb.snapshot-retention-days`(기본 7일) 동안 보관하고, 매일 정리 작업이
지난 것을 지운다 — 다만 **최신 포인터가 가리키는 스냅샷은 건너뛴다.** 새 스냅샷은 변경이 있고 끝까지 간 회차만 만들므로, 삭제 가드
중단이나 LDAP 장애가 보존 기간보다 길게 이어져도 비교 기준이 사라지지 않는다. 스냅샷에는 테이블 TTL 을 쓰지 않는다.
기준선을 온전히 읽지 못하면(포인터가 가리키는 스냅샷의 메타가 없거나, 묶음이 빠졌거나 풀리지 않거나, 튜플 수가 다르면) 빈 기준선으로
넘어가지 않고 그 회차를 FAILED 로 끝낸다 — `POST /admin/sync/rebuild` 로 복구한다 — 재적재는 기준선 스냅샷을 읽지 않는다.
포인터 줄이 **아예 없으면**(첫 회차이거나 테이블을 다시 만들었거나 다른 테이블을 가리킨다) 빈 기준선으로 비교하지 않는다 — 비교하면 store 에 이미 있는 줄을
영원히 지우지 않는다. app-ldap 은 이것을 기준선을 믿을 수 없는 회차로 보고 장부를 훑어 맞춘다(아래 "기록 전에 멈춘 동기화는 다음 회차가 훑어 맞춘다").

**결과를 모르는 줄은 따로 적는다(불확실 줄, 설계 2026-10-20 §3).** 위 2번의 "실제로 성공한 튜플" 에는 구멍이 하나 있다 — 쓰기·지우기 묶음이 일시 오류로 재시도를
다 써 실패하면, OpenFGA 가 커밋하고 응답만 잃었는지 거절했는지 알 수 없다. 반영됐다고 치면 쓰이지 않은 줄이 영원히 빠지고, 안 됐다고 치면 쓰인 줄이 기준선에 없어
그 사람이 나중에 빠져도 지울 대상으로 잡히지 않는다. 그래서 거절(400)과 보내지 않음은 확정된 실패로 두고, 보냈는데 결과를 모르는 줄은 스냅샷의 **U 칸**에 따로 적는다
(확실히 있는 줄은 B 칸). 다음 회차는 U 의 줄이 목표에 있으면 쓰고 없으면 지운다 — 이미 있는 줄 쓰기·없는 줄 지우기를 무시하는 옵션 덕에 다시 보내도 안전하다.
OpenFGA Read 를 쓰지 않고, 비용은 U 의 줄 수에 비례한다. U 는 B 와 같은 압축 묶음으로 따로 저장하고(메타에 수를 적고 같은 무결성 검사를 한다), 삭제 가드의 기준 수는
B 와 U 를 합친 수다(한 사람 즉시 회수가 포인터 줄에 남긴 표시가 있으면 B′·U′ 의 합 — 아래 "퇴사 처리"). U 칸이 없는 스냅샷은 U 가 빈 것으로 읽는다. 실제 OpenFGA 가 커밋하고 응답을 잃는 경우는 재현하지 않았다 — 가짜 writer 로 불확실 실패를 만들어 고정했다.

**스냅샷 본문은 압축 묶음이다.** 튜플을 한 줄에 하나씩 적어 gzip 으로 압축하고, 350KB 이하 묶음 아이템(`SNAPSHOT#<id>` 파티션의
`CHUNK#0000`, `CHUNK#0001`, …)으로 나눈다. 메타는 튜플 수와 묶음 수를 갖는다. 튜플 15만 줄이면 아이템 15만 개(쓰기 약 15만 WCU)가
묶음 열몇 개(약 6천 WCU — UUID 아이디 규모 테스트에서 압축본 6.0MB·묶음 18개)가 된다. 묶음은 하나씩 차례로 PutItem 으로 보낸다 — 한 파티션의 쓰기 한도(초당 1,000)에 걸리면 SDK 재시도가
받는다. 이 형식 전에 저장한 스냅샷(튜플 한 줄이 아이템 하나)은 묶음 수가 없어 기준선으로 읽지 않는다. 운영 배포 전이라 이관하지 않는다 —
`POST /admin/sync/rebuild` 로 새 스냅샷을 남기거나 테이블을 다시 만든다. 옛 형식 줄은 보관 기한이 지나면 정리 작업이 함께 지운다.
설계: `docs/superpowers/specs/2026-10-09-bulk-paths-design.md`.

## 인가 모델

```
type group
  relations
    define direct_member: [user]
    define child: [group]
    define member: direct_member or member from child
```

`direct_member`와 `child`를 분리해 두었기 때문에 `member`는 조직 계층을 따라 **롤업**된다.
어떤 직원이 하위 조직에만 직접 속해 있어도, 그 상위 조직들의 `member`로도 인정된다. 예를 들어
`kim`이 `DEV002`(백엔드팀)의 직접 멤버이고 `DEV002`가 `DEV001`(개발본부)의 하위 조직이면,
`Check(user:kim, member, group:DEV001)`은 `kim`을 `DEV001`에 명시적으로 넣지 않아도 참이다.
이것이 이 인가 모델이 존재하는 이유다. (읽기 쉽도록 이름으로 적었다 — 실제 튜플의 `user:`·`group:` 뒤에는 아래의 불변 id가 온다.)

**`child`(하위 조직 연결)의 원천은 둘이다.** 디렉터리가 준 하위 조직 — LDAP 은 디렉터리의 계층, SCIM 은 IdP 가 조직의 멤버로 보낸 하위 조직 — 과
운영자가 지정한 연결(SCIM 배포만 — 아래 SCIM 절의 "조직 계층은 지정으로")이다. 둘 다 같은 `child(하위, 상위)` 튜플이 되고, 같은 쌍이면 한 줄이며,
한쪽 원천이 사라져도 다른 쪽이 남아 있으면 튜플은 남는다. 문서대로라면 IdP 가 그룹 안의 그룹을 보내지 않는 배포(Entra·Okta)에서는 지정이 롤업의 유일한 원천이다.

**조직명은 튜플에 절대 넣지 않는다.** 조직명은 개편 때마다 바뀌지만 튜플은 그 시점의 사실을
영구히 기록하는 것이 아니라 지금 참인 관계를 표현하는 것이라, 이름이 바뀔 때마다 튜플을 다시
쓰는 것은 사고를 부른다. 튜플의 식별자는 **직원의 불변 id와 조직의 불변 id뿐**이다. 조직명은 DynamoDB의
현재상태에만 보관되고, 조회가 필요하면 거기서 가져온다.

**불변 id는 이름에서 만들지 않는다.** SCIM은 이 서버가 직원·조직 POST 때 발급하는 UUID(기본은 무작위 v4 — IdP 가 정하지 않는다. `sync.id-from-external-id=true` 로 켜면 IdP 의 영구 식별자인 `externalId` 에서 정한 UUIDv5 이고, 이름이 아니라 그 식별자에서 만든다), LDAP은 디렉터리
서버가 엔트리마다 만들어 두는 `entryUUID`(AD는 `objectGUID`)다. 계정명이나 조직명이 바뀌어도 id는 그대로라 튜플이 바뀌지 않고, 지운 직원의 이름을 새 입사자가
쓰더라도 옛 id로 남은 권한을 물려받지 않는다. 대신 **권한을 묻는 앱은 로그인한 사용자를 우리 id로 바꿔야 한다** — 아래 "조회 API"의
정확 조회(`/admin/employees/lookup`·`/admin/organizations/lookup`)로 찾는다. 튜플이 UUID 라 OpenFGA 를 직접 열어 보면 읽기 어렵다 — 누구의 튜플인지는 관리 API 로 본다.

튜플을 다루는 OpenFGA 호출은 세 가지뿐이다. 쓰기는 Write(쓰기·지우기), 판단은 Check·BatchCheck(점 조회), 그리고
**Read(목록 읽기)는 장부 훑기에서만** 쓴다(`RelationTupleScanner`) — 재적재와, 기준선을 믿을 수 없는 LDAP 회차(지난 회차가 기록 전에 멈춘 뒤, 스냅샷이 아직 없는 첫 회차)다. ListObjects는 쓰지 않는다.
`storeId`/`modelId`도 `authz-openfga` 밖의 코드는 다루지 않는다 — 설정에는 store 이름만 있고, 나머지는
런타임에 해석한다.

**store(장부) 번호는 한 번 만들어지면 바뀌지 않는다.** 재적재도 store를 지우고 다시 만들지 않는다. 다른
앱은 store를 이름으로 찾아도, 번호를 설정에 적어 두어도 된다. 빈 OpenFGA에 인스턴스 둘이 동시에 처음 떠 같은
이름 store를 둘 만들면, 둘 다 먼저 만들어진 쪽을 쓰고 늦게 만든 쪽이 자기 것을 지운다. 오래전부터 같은
이름이 둘이면 어느 쪽이 진짜인지 모르므로 멈추고 알린다.

## 구조

| 모듈 | 책임 |
|---|---|
| `core` | 도메인 모델, 포트, 유스케이스, 튜플 변환·비교, 삭제 가드·재활성 가드 |
| `storage-dynamodb` | 현재상태·조회, 스냅샷, 실행이력, 변경 이력, 작업·쓰기 락, 하루 1회 표지, 유일 값 표지판, 책갈피 저장소와 기동 때 테이블 검사 |
| `authz-openfga` | store 해석, 인가 모델 등록, 멱등 튜플 쓰기 |
| `connector-ldap` | groupOfNames / DIT 두 매핑 전략 |
| `connector-scim` | SCIM 2.0 엔드포인트 |
| `admin-api` | 관리 조회 API(직원·조직·변경 이력·정확 조회)와 관리 API 예외 처리기 — 두 앱이 함께 쓴다 |
| `web-security` | 두 앱의 리소스 서버 보안 — 경로별 범위, 표면에 맞춘 401·403·503, 행위자 웹 필터(아래 "인증") |
| `app-ldap` | LDAP 동기화 인스턴스 (8081) |
| `app-scim` | SCIM 수신 인스턴스 (8082) — 조직 계층 지정 API(아래 "관리 API")도 여기에 있다 |
| `app-auth` | 인가 서버 (9000) — client credentials 로 JWT 를 발급한다. 이 앱만 서블릿(Spring MVC)이다 |

의존 방향은 항상 `app-*` → 어댑터(`storage-dynamodb`/`authz-openfga`/`connector-*`/`web-security`) → `core`다.
`core`는 스프링 컨텍스트도, 어떤 구체 어댑터도 모른다. `app-auth` 는 어느 모듈에도 기대지 않는다.

## 로컬 실행

```bash
docker compose up -d
# bootRun 은 앱이 도는 동안 돌아오지 않는다 — 아래 둘은 터미널을 따로 열어 하나씩 띄운다
./gradlew :app-auth:bootRun   # 터미널 1 — 인가 서버(9000). 토큰을 받으려면 떠 있어야 한다(아래 "인증")
./gradlew :app-ldap:bootRun   # 터미널 2
```

아래 예의 `TOKEN=$(curl … | jq -r .access_token)` 줄은 `jq` 로 응답 JSON 에서 토큰을 꺼낸다 — `jq` 가 없으면 응답의
`access_token` 값을 손으로 옮긴다.

`docker-compose.yml`은 OpenFGA, DynamoDB Local, (손으로 훑어 보는 용도의) OpenLDAP을 띄운다. 로컬 `application.yml` 은
`openfga.create-store: true` 라 app-ldap을 띄우면 시작 시점에 OpenFGA store를 만들고 인가 모델을 쓴다(모델은 최신과 내용이 다를 때만 쓴다).
두 앱은 app-auth 없이도 뜬다 — 키 목록은 첫 토큰을 볼 때 받는다. 그때 app-auth 가 없으면 503 이다.

**로컬 OpenFGA 는 사전 공유 키 `local-openfga-key` 로 뜬다**(`OPENFGA_AUTHN_METHOD: preshared`). 두 앱의 로컬 `application.yml` 이 같은 키(`openfga.api-token`)를
싣고, 키 없는 호출은 401 이다(`/healthz` 는 열려 있다). 키 없이 띄워 둔 컨테이너가 있으면 다시 만들고 앱도 다시 띄운다 — 메모리 저장소라 장부가
비므로, 스냅샷이 빈 장부와 어긋나지 않게 DynamoDB Local 도 함께 만든다(`docker compose up -d --force-recreate openfga dynamodb-local`).
키 모드에서 플레이그라운드(3000)가 되는지는 확인하지 않았다.

DynamoDB 테이블은 기동 때 늘 확인하고, 없을 때 `dynamodb.create-table-on-startup` 이 켜져 있어야만 만든다. 이 값은 로컬
`application.yml` 만 `true` 이고 클래스 기본값과 `application-prod.yml` 은 `false` 다 — **운영에서는 앱이 테이블·store 를 만들지 않는다.**
이름 오타가 빈 테이블·store 를 새로 만들어 쓰기가 엉뚱한 곳으로 가지 않게, 없으면 기동을 멈춘다(아래 "운영 배포").

**이 브랜치는 키 레이아웃을 바꾼다** — 멤버십 아이템이 GSI1 키를 잃고, 대신 멤버 쪽 파티션에
`BELONGS_TO#` 줄이 새로 생긴다(`2026-09-16-strong-membership-lookup-design.md`). 그래서 기존에
쓰던 테이블은 반드시 다시 만들어야 한다 — 비우지 않은 테이블을 그대로 쓰면, 이미 있던 멤버십은
전부 `BELONGS_TO#` 줄이 없는 채로 남고, 그 멤버에 대한 역참조(`findGroupIdsContaining`)는 빈
결과만 돌려주며, 그 상태에서 일어나는 삭제는 조용히 권한을 남긴다.

**S-1(SCIM 목록·필터)도 키를 바꾼다** — GSI1 정렬키가 소문자가 되고(`userName`·조직명을 대소문자 없이 찾기 위해)
`externalId` 로 찾는 GSI3 가 생기고, 테이블 TTL(`expiresAt`)이 켜진다. 이 TTL 은 책갈피 전용이 아니다 — 이 속성을 쓰는 아이템은
다섯이다: 페이지 책갈피, 동기화 실행 이력, 쓰기 락, 변경 이력(감사), 하루 1회 표지(튜플 스냅샷은 TTL 을 쓰지 않는다 — 위 "스냅샷이 왜 있는가").
기존 테이블은 다시 만들어야 한다.

**⑥-3(관리자 표시명 검색)도 키를 바꾼다** — GSI2 의 정렬키가 직원 META 에만 쓰는 소문자 표시명(`displayNameKey`)이 되고, 조직은 GSI2 에
실리지 않는다(`2026-10-08-audit-finish-design.md`). 기존 테이블은 다시 만들어야 한다. 기동 때 모양 검사가 늘 돌므로(`create-table-on-startup` 과
상관없다) GSI2 가 옛 모양(정렬키 `displayName`)이거나 없는 테이블에서 서버가 "테이블을 다시 만들어야 한다" 며 기동을 멈춘다.

**운영 준비(직원 응답의 `externalId`)는 GSI2 프로젝션을 바꾼다** — GSI2 가 `externalId` 도 싣는다(`2026-10-27-ops-readiness-design.md` §11).
프로젝션이 옛 셋인 테이블은 기동 때 멈춘다. 다시 만든다.

**②-a(유일 값 표지판)는 SCIM 테이블에 줄을 더한다** — 직원 `userName`·조직 `externalId` 의 유일성을 `UNIQUE#USERNAME`·`UNIQUE#GROUP_EXTERNAL_ID`
표지판 줄로 지킨다(`2026-10-14-unique-markers-design.md`). 테이블·GSI 정의는 바뀌지 않는다. 표지판 없이 저장된 직원·조직은 중복을 막지 못하므로,
기존 SCIM 테이블은 비우고(테이블을 다시 만들거나 `mode=wipe`) IdP 에서 전체 재프로비저닝한다. LDAP 테이블은 그대로다.

**테이블만 다시 만들고 OpenFGA store 는 두면(app-ldap) 첫 동기화가 장부를 훑어 맞춘다**(설계 `docs/superpowers/specs/2026-10-20-revocation-convergence-design.md` §4).
스냅샷 포인터가 없으면 기준선이 없는 것이라 빈 기준선으로 비교하지 않는다 — 있어야 할 줄을 쓰고 장부를 Read 로 훑어 나머지를 지우며, 실행 기록 메시지에 "기준선 없음(첫 회차
또는 새 테이블) — 장부를 훑어 맞춤"이 남는다. store 에 있던 목표 밖의 줄이 지워진다는 뜻이라 삭제 가드(훑은 장부의 30% 또는 지울 줄 5,000)가 걸릴 수 있다 — 실행 기록의 멈춤 내역(`guardHold`)을 확인한 뒤
`POST /admin/sync/full?force=true&maxDeletes=N`(N 은 내역의 `lines.total` 에 작은 여유를 둔 줄 수, 아래 "강제 실행은 확인한 수까지만")으로 넘긴다. 빈 store 의 첫 설치는 결과가 같고 Read 가 더 든다(10만 명이면 약 1,100번, 추정 2초). 첫 적재의 부여도 이력에 남는다.
단, 새 테이블 옆에 줄이 이미 있던 store 에서는 그 줄도 부여로 남고(중복 무시로 써 이미 있던 줄과 가를 수 없다), 첫 적재가 중간에 멈추면 다음 회차는 "기록 중" 경로를 타 쓴 줄을
이력에 남기지 않으므로 처음 부여 이력 일부가 빠진다. app-scim 은 스냅샷이 비교 기준이 아니라 해당하지 않는다.

직접 만든 AWS 테이블이라면 다음을 갖춰야 한다: GSI1(파티션키 `GSI1PK`, 정렬키 `GSI1SK`, 프로젝션 `ALL`),
GSI2(파티션키 `GSI1PK`, 정렬키 `displayNameKey`, 프로젝션 `INCLUDE` — `userName`·`displayName`·`active`·`externalId`), GSI3(파티션키
`externalId`, 정렬키 `PK`, 프로젝션 `KEYS_ONLY`), 그리고 `expiresAt` 속성에 켠 TTL. 기동 때 모양 검사가 GSI1·2·3 의 키, GSI2 프로젝션, TTL(`expiresAt` 에
ENABLED 또는 ENABLING)을 보고 다르면 다른 점을 모두 적어 "테이블을 다시 만들어야 한다" 며 멈춘다.

| 서비스 | 주소 |
|---|---|
| OpenFGA | http://localhost:8080 (플레이그라운드 http://localhost:3000) — 사전 공유 키 `local-openfga-key` |
| DynamoDB Local | http://localhost:8000 |
| OpenLDAP | ldap://localhost:1389 |
| app-auth | http://localhost:9000 — 발급자 `http://localhost:9000` |
| app-ldap | http://localhost:8081 |
| app-scim | http://localhost:8082 |

**시드 생성기.** 손으로 띄워 두드려 볼 5,000명 조직도(`OrgChartFixture.오천명()`)를 파일로 만든다. 자동화 테스트는 이 파일 없이 돈다. 만든 파일은 git 에 넣지 않는다.

```bash
# LDAP — docker/ldap/scale-groupofnames/scale.ldif 와 docker/ldap/scale-dit/scale.ldif(겸직을 푼 DIT)를 만든다
./gradlew :connector-ldap:generateScaleSeed
LDAP_SEED_DIR=./docker/ldap/scale-groupofnames docker compose up -d   # DIT 는 ./docker/ldap/scale-dit + ldap.strategy=dit
./gradlew :app-auth:bootRun   # 터미널 1 — bootRun 은 돌아오지 않으므로 앱마다 터미널을 따로 연다
./gradlew :app-ldap:bootRun   # 터미널 2
# 터미널 3 — jq 로 응답에서 토큰을 꺼낸다
TOKEN=$(curl -s -u ops:ops-secret -d grant_type=client_credentials http://localhost:9000/oauth2/token | jq -r .access_token)
curl -XPOST -H "Authorization: Bearer $TOKEN" localhost:8081/admin/sync/full

# SCIM — docker/scim/initial-sync.ndjson(IdP 의 최초 싱크 요청, 한 줄에 요청 하나)을 만들고 순차로 쏜다
./gradlew :connector-scim:generateScimSeed
docker compose up -d openfga dynamodb-local
./gradlew :app-auth:bootRun            # 터미널 1
./gradlew :app-scim:bootRun            # 터미널 2
python3 docker/scim/replay.py          # 터미널 3 — 기본 http://localhost:8082 — 첫 인자로 바꾼다. POST 응답의 id 로 뒤 요청의 경로·멤버를 바꿔 보낸다
# replay.py 는 IdP 처럼 app-auth 에서 scim-idp 로 토큰을 받아 싣는다 — AUTH_TOKEN_URL·SCIM_CLIENT_ID·SCIM_CLIENT_SECRET 로 바꾼다
```

## 인증

호출자는 모두 기계(IdP, 운영 도구, 권한을 묻는 앱, Prometheus)라 사람 로그인이 없다. 인가 서버 `app-auth`(Spring Authorization Server)가
**client credentials** 로 서명된 JWT 를 발급하고, 두 앱은 OAuth2 리소스 서버로 그 토큰을 그 자리에서 검증한다 — 서명(`jwk-set-uri` 의 키)·발급자
(`issuer-uri`)·만료를 보고 `aud` 는 보지 않는다. 기동 때 인가 서버에 묻지 않는다. 표준(RFC 6749·6750·7519)이라 회사 IdP 를 인가 서버로 쓸 수도
있지만 시험하지 않았다. 설계: `docs/superpowers/specs/2026-10-28-auth-design.md`.

**범위와 경로.** 권한은 토큰의 `scope` 클레임에서 `SCOPE_<범위>` 로 만든다. 위에서부터 처음 맞는 규칙이다. 범위 하나가 다른 범위를 품지 않는다 —
클라이언트에 필요한 범위를 모두 준다.

| 경로 | 범위 |
|---|---|
| `/scim/v2/**` — 발견(`ServiceProviderConfig`·`Schemas`·`ResourceTypes`) 포함 | `scim` |
| `GET /admin/employees/lookup`·`GET /admin/organizations/lookup` | `directory.lookup` 또는 `admin.read` |
| 그 밖의 `GET /admin/**` — 조회·변경 이력·실행 기록 | `admin.read` |
| `POST /admin/sync/**` | `admin.sync`. `force=true`·`mode=wipe` 는 `admin.destructive` 도 |
| `PUT`·`DELETE /admin/organizations/{orgCode}/parent` — 조직의 지정 상위(app-scim) | `admin.hierarchy` |
| `/actuator/health`·`/actuator/health/liveness`·`/actuator/health/readiness` | 없음 — 상태만. 세부는 `actuator` 가 있을 때만 |
| 그 밖의 `/actuator/**`(`info`·`metrics`·`prometheus`) | `actuator` |
| 나머지 | 거절 — 토큰이 통과하면 403, 없으면 401 |

`admin.hierarchy` 는 계층을 바꾸는 범위다 — 하위 조직 전체의 롤업 권한이 생기거나 사라지므로 읽기·동기화와 가른다. 지정할 조직의 `orgCode` 를 찾으려면
`admin.read` 도 필요하다(위처럼 범위 하나가 다른 범위를 품지 않는다). app-ldap 에는 이 경로가 없어 범위가 있어도 404 다.

**로컬 클라이언트.** `auth-server.yml` 의 prod 가 아닌 프로필에만 있다(운영 클라이언트는 아래 "운영 배포"). 비밀은 `<id>-secret` 이다.
발급자를 `https://` 로 바꾸면 이 클라이언트들로는 app-auth 가 뜨지 않는다(아래 "운영 배포"의 app-auth).

| 클라이언트 | 범위 | 토큰 수명 | 누가 |
|---|---|---|---|
| `scim-idp` | `scim` | 60분 | IdP — `replay.py` 가 쓴다 |
| `ops` | `admin.read admin.sync` | 10분 | 운영 도구 |
| `ops-break-glass` | `admin.read admin.sync admin.destructive` | 10분 | 비상 — `force=true`·`mode=wipe` |
| `org-chart` | `admin.read admin.hierarchy` | 10분 | 조직도 도구·스크립트 — 조직의 지정 상위를 두고 없앤다(app-scim, 아래 "조직 계층 지정") |
| `asking-app` | `directory.lookup` | 10분 | 권한을 묻는 앱 — 정확 조회 둘만 |
| `prometheus` | `actuator` | 10분 | 스크레이프 |

**토큰 받기.**

```bash
curl -u ops:ops-secret -d grant_type=client_credentials http://localhost:9000/oauth2/token   # 응답 JSON 의 access_token
TOKEN=$(curl -s -u ops:ops-secret -d grant_type=client_credentials http://localhost:9000/oauth2/token | jq -r .access_token)   # jq 로 토큰만 꺼낸다
curl -H "Authorization: Bearer $TOKEN" 'localhost:8081/admin/sync/runs?limit=5'
```

- `-u` 는 `client_secret_basic` 이다. 폼 값(`client_id`·`client_secret`)으로 보내는 `client_secret_post` 도 받는다.
- `scope` 를 보내지 않으면 등록된 범위를 모두 받는다(RFC 6749 §3.3 — 범위 칸이 없는 IdP 화면을 위해서다). `-d scope=admin.read` 로 좁힐 수 있다.
  등록되지 않은 범위는 400 `invalid_scope`, 틀린 비밀은 401 `invalid_client` 다.
- 토큰의 `sub` 는 클라이언트 id 다. 그 토큰으로 일으킨 변경은 행위자 `client:<sub>` 로 남는다(아래 "변경 이력"의 `cause.actor`, 실행 기록의 `requestedBy`).
  운영자마다 클라이언트를 따로 주면 사람 단위로 남는다.
- app-auth 가 받는 것은 토큰(`/oauth2/token`), 키 목록(`/oauth2/jwks`), 메타데이터(`/.well-known/oauth-authorization-server`), `/actuator/health/**` 뿐이고
  나머지(인가 코드·디바이스·토큰 조회·폐기 끝점 포함)는 403 이다. 세 끝점에 그 끝점이 받지 않는 메서드로 오면(토큰은 `POST`, 키 목록·메타데이터는
  `GET` 만 받는다) 401 이다. 거절한 요청도 세션을 만들지 않는다. 메타데이터에 `authorization_endpoint` 가 남는 것은 Spring Authorization Server 가 그 칸을
  요구해서이고 그 끝점도 403 이다. 발급 기록을 남기지 않으므로 토큰 하나만 무효로 할 수 없다 — 무효화는 키 교체다(아래 "운영 배포").

**거절.** 보안 필터의 거절은 그 표면의 오류 형식으로 나간다 — `/scim/v2/**` 는 SCIM Error(`application/scim+json`, `status` 는 문자열), `/admin/**` 는
problem details(`type` about:blank, `title` 상태 문구, `status`, `detail` — `instance` 는 싣지 않는다. 관리 API 처리기의 오류에는 있다, 아래 "관리 API"),
그 밖(actuator 등)은 본문이 없다. 토큰 내용과 검증 실패의 세부(만료 시각 등)는 머리·본문 어디에도 싣지 않는다.

| 경우 | 상태 | `WWW-Authenticate` | `detail` |
|---|---|---|---|
| 토큰 없음 | 401 | `Bearer` | `인증이 필요하다` |
| 토큰을 받지 않음 — 서명·발급자·만료·꼴 | 401 | `Bearer error="invalid_token"` | `인증이 필요하다` |
| 범위 없음(규칙 밖의 경로 포함) | 403 | `Bearer error="insufficient_scope"` | `이 요청에 필요한 범위가 없다` |
| `force=true`·`mode=wipe` 에 `admin.destructive` 없음 — 컨트롤러가 회차·락을 만들기 전에 본다 | 403 | `Bearer error="insufficient_scope"` | `force=true은 admin.destructive 범위가 필요하다`(`mode=wipe은 …`) |
| 키 목록(`jwk-set-uri`)을 받지 못함 — 연결 2초·전체 5초(연결 포함) 초과, 2xx 아님, 키 목록이 아닌 본문 | 503 + `Retry-After: 10` | 없음 | `일시 장애 — 잠시 뒤 다시 시도한다` |

- `force`·`mode` 는 스프링이 바꾼 값으로 본다 — `force=yes`·`force=1`·`mode=WIPE` 도 같은 판정이라 쿼리 모양으로 우회하지 못한다.
- 키 목록 장애는 토큰 탓이 아니라 503 이다 — 401 `invalid_token` 은 멀쩡한 토큰을 버리라는 뜻이라 IdP 가 자격 문제로 읽는다. 키 목록을 받지 못한 원인이
  아닌 토큰 실패(JWE 꼴 등)는 모두 401 이다. 키 목록은 받아 둔 것을 쓰고 모르는 `kid` 를 볼 때만 다시 받으므로, app-auth 가 내려가도 받아 둔 인스턴스는
  이미 발급된 토큰을 만료까지 받는다 — 새 토큰을 받지 못할 뿐이다.

**IdP 에 붙이기(SCIM).** IdP 가 닿는 https 주소가 필요하고 SCIM 주소는 app-scim 의 `/scim/v2` 다(Entra 는 끝에 `?aadOptscim062020` — 아래 SCIM 절).
실제 Entra·Okta 로 붙여 보지는 않았다 — 근거는 IdP 문서다(설계 §11).

- **Entra ID — client credentials.** 프로비저닝 인증 방식으로 OAuth2 client credentials 를 고르고, 토큰 엔드포인트 `https://<app-auth>/oauth2/token` 과
  그 IdP 용 클라이언트(범위 `scim`)의 id·비밀을 적는다. 범위 칸이 있으면 `scim`, 없거나 비워 두면 등록된 범위를 모두 받는다. 토큰 수명은 60분을 권한다.
- **Okta — 붙여 넣는 토큰.** HTTP Header 인증은 토큰 하나를 붙여 넣는다. 그 IdP 용 클라이언트만 수명을 길게(예: `access-token-time-to-live: 180d`) 주고,
  운영자가 그 IdP 용 클라이언트의 id·비밀로 운영 app-auth 에서 한 번 받아 붙여 넣는다 —
  `curl -s -u '<IdP 클라이언트 id>:<비밀>' -d grant_type=client_credentials https://<app-auth>/oauth2/token | jq -r .access_token`(위 토큰 받기의
  `ops:ops-secret`·`localhost` 는 로컬 개발 클라이언트다). 만료 전에 다시 받아 바꿔 넣는다. **수명이 365일을 넘는 클라이언트 설정은 기동을 멈춘다**(RFC 7644 §7 —
  bearer 토큰의 수명은 유한해야 한다). 로컬 app-auth 는 기동마다 키를 새로 만들므로 다시 띄우면 붙여 넣은 토큰도 무효가 된다 — 두 앱의 인스턴스마다
  새 키의 토큰을 처음 볼 때다(아래 "키 교체").

**Prometheus.** `/actuator/prometheus` 는 `actuator` 범위가 필요하다. 스크레이프 설정의 `oauth2` 가 client credentials 로 토큰을 받아 싣는다. 같은 범위로
`/actuator/health` 의 세부도 보인다.

```yaml
scrape_configs:
  - job_name: organization
    metrics_path: /actuator/prometheus
    oauth2:
      client_id: prometheus
      client_secret_file: /etc/prometheus/secrets/organization-prometheus   # 평문 비밀. app-auth 에는 {bcrypt} 해시
      token_url: https://<app-auth>/oauth2/token
      scopes: [actuator]
    static_configs:
      - targets: ['<app-scim>:8082']   # app-ldap 이면 8081
```

## 운영 배포

`application-prod.yml`(prod 프로필)이 로컬과 다른 값을 준다. **설정 실수는 기동 때 멈춘다** — 엉뚱한 테이블·store 에 조용히 붙거나 틀린 비밀번호로
바인드하지 않는다(설계 `docs/superpowers/specs/2026-10-27-ops-readiness-design.md`).

**prod 프로필은 로컬 `application.yml` 위에 얹힌다** — `application-prod.yml` 이 덮지 않는 값(`dynamodb.endpoint: http://localhost:8000`, `openfga.api-url`,
`ldap.urls`·`base-dn`·`bind-dn` 등)은 로컬 값 그대로다. 실제 AWS 에서는 `dynamodb.endpoint` 를 빈 값으로 덮어쓴다(예: `--dynamodb.endpoint=`) — 값이 있으면 그
주소에 가짜 자격증명(`local`)으로 붙는다(`DynamoDbConfig`). 나머지는 환경마다 적는다.

| 설정 | 클래스 기본값 | 로컬 `application.yml` | `application-prod.yml` | 뜻 |
|---|---|---|---|---|
| `dynamodb.table-name` | 없음 | `organization`(app-ldap)·`organization-scim`(app-scim) | 로컬 값 | 비면 기동을 멈춘다 |
| `dynamodb.create-table-on-startup` | `false` | `true` | `false` | 테이블이 없을 때 만든다. 꺼져 있으면 `DynamoDB 테이블 <name> 이 없다 — 처음 설치라면 dynamodb.create-table-on-startup=true 로 한 번 띄우거나 미리 만든다` 로 멈춘다 |
| `dynamodb.require-protection` | `false` | `false` | `true` | 만들 때 삭제 보호와 PITR 을 켠다(PITR 은 2분 안에서 다시 시도하고, 못 켜면 `테이블은 만들었으나 PITR 을 켜지 못했다 — 콘솔·CLI 로 켠 뒤 다시 띄운다`). 있는 테이블은 둘 다 켜져 있어야 하고, 아니면 꺼진 것을 적어 멈춘다 |
| `dynamodb.api-call-attempt-timeout` | 10초 | — | — | SDK 시도 한 번의 한도 — 매달린 연결을 끊는다 |
| `dynamodb.api-call-timeout` | 60초 | — | — | SDK 재시도를 포함한 호출 하나의 한도 |
| `openfga.store-name` | 없음 | `organization`·`organization-scim` | 로컬 값 | 비면 기동을 멈춘다 |
| `openfga.create-store` | `false` | `true` | `false` | store 가 없을 때 만든다. 꺼져 있으면 `OpenFGA store <name> 이 없다 — 처음 설치라면 openfga.create-store=true 로 한 번 띄운다` 로 멈춘다. OpenFGA 에 닿지 않아 확인하지 못했으면 경고만 남기고 뜬다 |
| `ldap.strategy`(app-ldap) | `group-of-names` | `group-of-names` | — | `group-of-names`·`dit`(대소문자 무시) 밖이면 오타도 멈춘다 |
| `ldap.bind-password`(app-ldap) | 없음 | `adminpassword` | `${LDAP_BIND_PASSWORD}` | 환경 변수로 받는다. 바인드 DN 이 있는데 비었거나 풀리지 않은 자리표시자면 멈춘다 — 오류 문구에 값을 싣지 않는다 |
| `ldap.require-tls`(app-ldap) | `false` | — | `true` | `ldap.urls` 의 주소가 하나라도 `ldaps://` 가 아니면 멈춘다. StartTLS 는 지원하지 않는다 |
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | 없음 | `http://localhost:9000` | `${AUTH_ISSUER_URI}` | 인가 서버의 발급자 — 토큰의 `iss` 와 같아야 한다(다르면 모든 토큰이 401). 없거나 비면 멈춘다(로컬도) |
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | 없음 | `http://localhost:9000/oauth2/jwks` | `${AUTH_JWK_SET_URI}` | 서명 키 목록 주소. 없거나 비면 멈춘다(로컬도) |
| `auth.require-https` | `false` | — | `true` | 위 둘이 `https://` 가 아니면 멈춘다 — 평문 키 목록은 중간자가 자기 키를 내밀어 아무 토큰이나 위조하게 한다 |
| `openfga.api-token` | 없음 | `local-openfga-key` | `${OPENFGA_API_TOKEN}` | OpenFGA 사전 공유 키 — 모든 호출에 `Authorization: Bearer` 로 싣는다. 눈에 보이는 ASCII 만 받는다(끝에 줄바꿈이 붙어도 멈춘다). 기동 때 OpenFGA 가 401·403 이면 멈춘다 |
| `openfga.require-api-token` | `false` | — | `true` | 키가 비었거나 풀리지 않은 자리표시자면 `openfga.require-api-token 인데 openfga.api-token 이 비었거나 풀리지 않은 자리표시자다 — 환경 변수 OPENFGA_API_TOKEN 을 준다` 로 멈춘다 |
| `openfga.require-tls` | `false` | — | `true` | `openfga.api-url` 이 `https://` 가 아니면 멈춘다 — 키가 평문으로 다니지 않는다 |
| `sync.id-from-external-id`(app-scim) | `false` | — | — | SCIM POST 의 `id` 를 `externalId` 에서 정한다(UUIDv5). 운영 권장은 IdP 가 `externalId` 에 영구 식별자(Entra `objectId`)를 싣는지 확인한 뒤 `true` — 위 SCIM 절. 값의 성질은 서버가 판정하지 못해 prod 검사는 없다 |

- **PITR 로 복원한 테이블**이면 기동 때 WARN 을 한 번 남긴다: `PITR 로 복원한 테이블이다 — 장부보다 낡은 기준선일 수 있어 재적재를 권한다(SCIM 은 mode=tuples)`. 자동으로 재적재하지는 않는다.
- **PITR 복원과 SCIM `id`.** 복원 시점 뒤에 발급한 `id` 는 복원본에 없다. `sync.id-from-external-id=true` 면 IdP 가 프로비저닝을 다시 시작할 때 POST 한 리소스가 **같은 `id`** 를 받는다(복원본에 있는 것은 IdP 가 `externalId` 로 찾아 PATCH — 이름이 바뀌었어도 POST 하면 409 라 갈라지지 않는다). 약속은 "같은 `id`" 까지다 — 복원 시점 뒤의 소속은 IdP 가 멤버십을 다시 보낸 뒤에야 조직도와 맞는다. 그래서 복원 시점 뒤에 지운·바꾼 것을 고치고, IdP 가 멤버십까지 다시 보냈는지 확인한 뒤 **맨 마지막에 `mode=tuples`** 를 건다(먼저 걸면 아직 멤버십이 없는 줄을 지운다). 꺼져 있으면 새 `id` 를 받는다. 프로비저닝을 다시 시작했을 때 Entra 가 이미 있는 조직의 멤버를 다시 보내는지는 확인하지 않았다.
- **`ldaps://` 는 JVM 트러스트스토어로 연다.** 사설 CA 가 서명한 인증서면 `-Djavax.net.ssl.trustStore=<트러스트스토어 파일>` 로 넘긴다.
- **두 앱이 같은 테이블·store 를 쓰는 것을 막는 실행 시점 검사는 없다.** 이름을 서로 다르게 적는 것은 배포의 몫이다(아래 SCIM 절).
- **cron·기한의 기본값은 속성 클래스(`SyncProperties`·`ScimSyncProperties`)에만 있다** — yml 에는 덮어쓸 때만 적는다. `-` 는 그 작업을 끈다. 하루 1회 작업의
  창 규칙은 아래 "여러 대 띄우기".

**IAM 권한.** 앱이 부르는 DynamoDB API 다. GSI 를 Query 하므로 리소스에 테이블과 그 인덱스(`table/<이름>/index/*`)를 함께 준다.

| 언제 | 권한 |
|---|---|
| 늘 — 읽기·쓰기 | `GetItem`·`PutItem`·`UpdateItem`·`DeleteItem`·`Query`·`BatchGetItem`·`BatchWriteItem` |
| 늘 — 기동 검사·헬스 | `DescribeTable`·`DescribeTimeToLive` |
| `require-protection` 일 때 | `DescribeContinuousBackups` |
| 처음 생성할 때만(`create-table-on-startup=true`) | `CreateTable`·`UpdateTimeToLive`, `require-protection` 이면 `UpdateContinuousBackups` 도 |

**헬스와 프로브.** 두 앱 모두 `management.endpoint.health.probes.enabled: true` 다. `/actuator/health/liveness`·`/actuator/health/readiness` 는 부트 기본
구성 그대로라 외부 의존(OpenFGA·DynamoDB·LDAP)을 보지 않는다 — 그 장애로 인스턴스가 재시작되지 않게 한다. 외부 의존은 `/actuator/health` 가 본다(아래 "관리 API").
세 경로는 토큰 없이 열려 있고 상태만 낸다. 세부(`show-details: when-authorized`)는 `actuator` 범위가 있는 토큰에만 보인다(`management.endpoint.health.roles:
SCOPE_actuator` — 범위가 다른 토큰도 상태만 받는다). 주소·테이블 이름·예외 문구를 공개하지 않는다. app-auth 는 헬스(프로브 포함)만 내고 인증 없이 열려 있다.

**app-auth(인가 서버).** 설정 파일 이름이 `auth-server.yml`·`auth-server-prod.yml` 이다(`spring.config.name=auth-server` — 같은 JVM 에서 도는 시험에서
다른 앱의 `application.yml` 과 겹치지 않게). **바깥 설정도 `auth-server*.yml` 이어야 읽힌다** — `application*.yml` 은 어디에 두든 아무 말 없이 무시된다.
환경 변수로 줘도 된다. 개발 클라이언트는 prod 프로필에서 빠지므로 운영 클라이언트는 운영 설정이 준다. 서명 키를 고정하고 발급 기록을 남기지 않으므로
상태가 없다 — 같은 키를 주면 여러 대로 띄울 수 있다(`kid` 가 공개 키의 지문이라 같다).

| 설정 | 로컬 `auth-server.yml` | `auth-server-prod.yml` | 뜻 |
|---|---|---|---|
| `auth.signing-key` | 없음 — 기동마다 RSA 2048 을 만든다(재시작하면 그 전 토큰은 모두 무효가 된다 — 두 앱의 인스턴스마다 새 `kid` 를 처음 볼 때, 아래 "키 교체") | `${AUTH_SIGNING_KEY}` | RSA 개인 키, PKCS#8 PEM(`-----BEGIN PRIVATE KEY-----` — 예: `openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048`. PKCS#1 이면 `openssl pkcs8 -topk8 -nocrypt` 로 바꾼다). 읽히지 않거나 2048비트보다 짧으면 멈춘다 |
| `auth.require-signing-key` | `false` | `true` | 키가 비었거나 풀리지 않은 자리표시자면 멈춘다 |
| `spring.security.oauth2.authorizationserver.issuer` | `http://localhost:9000` | `${AUTH_ISSUER}` | 발급자. 두 앱의 `issuer-uri`(`AUTH_ISSUER_URI`)와 같은 값이고, 키 목록은 `<발급자>/oauth2/jwks`(`AUTH_JWK_SET_URI`)다 |
| `auth.require-https` | `false` | `true` | 발급자가 `https://` 가 아니면 멈춘다 |
| `auth.require-hashed-secrets` | `false` | `true` | `{bcrypt}` 해시가 아닌 클라이언트 비밀이 있으면 멈춘다 — 평문은 클라이언트(IdP·운영 도구) 쪽에만 둔다 |
| `spring.security.oauth2.authorizationserver.client.<이름>.*` | 개발 클라이언트 여섯(`{noop}` 비밀, 위 "인증") | 없음 — 운영 설정이 준다 | 아래 예. 토큰 수명이 365일을 넘으면 멈춘다(로컬도). 발급자가 `https://` 면 `{bcrypt}` 가 아닌 비밀도 멈춘다(아래) |

```yaml
spring:
  security:
    oauth2:
      authorizationserver:
        client:
          scim-idp:
            registration:
              client-id: scim-idp
              client-secret: "{bcrypt}<bcrypt 해시>"
              client-authentication-methods: client_secret_basic, client_secret_post   # 없으면 부트가 기동을 멈춘다
              authorization-grant-types: client_credentials
              scopes: scim
            token:
              access-token-time-to-live: 60m   # 반드시 적는다 — 빠뜨리면 부트 기본 5분이다. 그 밖의 클라이언트는 10m
```

- **bcrypt 해시 만들기.** `htpasswd -bnBC 10 "" '<비밀>' | tr -d ':\n'` 이 `$2y$10$…` 를 낸다. 앞에 `{bcrypt}` 를 붙여 `client-secret` 에 넣는다
  (`"{bcrypt}$2y$10$…"`). 스프링의 `BCryptPasswordEncoder` 는 `$2y$` 를 받는다 — app-auth 의 시험 설정(`auth-server-test.yml`)이 이 방법으로 만든
  해시로 토큰을 받는다. `-b` 는 비밀을 명령줄로 받으므로 셸 기록에 남는다 — 기록에서 지운다. `htpasswd` 는 Apache 의 도구다(macOS 기본,
  리눅스는 `apache2-utils`·`httpd-tools`).
- **발급자가 `https://` 면 `{bcrypt}` 가 아닌 비밀로는 뜨지 않는다** — `auth.require-hashed-secrets` 와 상관없이(`ClientSettingsCheck`).
  프로필 이름이 `prod` 가 아니면(예 `production`) 개발 클라이언트(공개 `{noop}` 비밀, `ops-break-glass` 는 `admin.destructive` 까지, `org-chart` 는 `admin.hierarchy` 까지)가 그대로 남는다.
  거기에 발급자만 부트의 속성·환경 변수(`SPRING_SECURITY_OAUTH2_AUTHORIZATIONSERVER_ISSUER`)로 https 를 주면 그 클라이언트들이 진짜 토큰을 낸다 — 그래서
  `발급자가 https:// 인데 클라이언트 <id> 의 비밀이 {bcrypt} 해시가 아니다 — {noop} 비밀(개발 클라이언트)은 http 발급자(로컬)에서만 받는다` 로 멈춘다.
  스킴은 대소문자를 가리지 않는다(`HTTPS://` 도 같다).

**https.** 비밀이 다니는 새 경로는 prod 에서 https 여야 한다 — app-auth 의 발급자, 두 앱의 `issuer-uri`·`jwk-set-uri`(둘 다 `auth.require-https`), 키를
싣는 `openfga.api-url`(`openfga.require-tls`). 아니면 기동을 멈춘다. 검사는 주소의 모양만 본다 — app-auth 도 TLS 를 직접 열지 않으므로
(`server.ssl` 설정이 없다) 발급자 주소의 https 는 앞단(로드밸런서 등)이 끝낸다.

**OpenFGA 키를 켜는 순서.** OpenFGA 서버에 사전 공유 키를 켜는 순간 키 없이 Check 하던 권한을 묻는 앱은 모두 401 이다. 그래서 키를 먼저 나눠 준다.

1. 키를 정한다 — 이 배포의 앱(app-ldap 이나 app-scim)용 하나와 권한을 묻는 앱마다 하나. OpenFGA 는 키를 여럿 받는다(`OPENFGA_AUTHN_PRESHARED_KEYS`).
2. 클라이언트에 먼저 싣는다 — 이 배포의 앱은 `OPENFGA_API_TOKEN`, 권한을 묻는 앱은 각자의 설정.
3. OpenFGA 서버에 키를 켠다(`OPENFGA_AUTHN_METHOD: preshared`).

사전 공유 키는 익명 호출만 막는다 — 맞는 키는 어느 것이든 OpenFGA API 전부(쓰기 포함)를 연다. 장부 쓰기를 이 서버로만 좁히는 것은 범위 밖이다. `/healthz` 는 키
없이 열려 있다. 실행 중에 OpenFGA 가 401·403 을 주면(서버의 키를 바꿨다 등) 일시 장애가 아니라 다시
보내지 않는다. SCIM 쓰기는 대개 500 이다 — 먼저 부르는 Check 가 실패하고 분류기가 일시 장애로 보지 않는다. Check 없이 지우는 연산(조직 삭제, 멤버만
빼는 PATCH)은 쓰기 배치가 실패로 끝나 부분 실패 503 + `Retry-After` 일 수 있다. 관리 API 의 직원 상세·조직 멤버 목록은 200 이고 그 줄의 `openFgaCheck` 가
`null` 이다(Check 실패를 줄마다 WARN 으로 남기고 삼킨다). OpenFGA 서버를 다른 팀과 함께 쓰면 서버의 인증을
켜고 끄는 것은 이 저장소가 정할 수 없다.

**키 교체 = 전부 무효화.** 서명 키는 하나다. `AUTH_SIGNING_KEY` 를 바꿔 app-auth 를 다시 띄우면 그 전에 발급한 토큰은 모두 무효가 된다 — 토큰 하나만
무효로 하는 길은 없다. 붙여 넣은 토큰(Okta)이 샜을 때의 처방이 이것이다. 한 배포에 커넥터가 하나라 다시 붙여 넣을 IdP 도 하나다.

- **무효가 되는 때는 인스턴스마다 다르다.** 두 앱은 받아 둔 키 목록을 쓰다가 모르는 `kid` 의 토큰을 볼 때만 다시 받는다. 그래서 옛 토큰은 그 인스턴스가
  새 키의 토큰을 처음 받을 때까지 통한다. client credentials 클라이언트가 곧 새 토큰을 가져오므로 대개 금방이지만, 새 토큰이 아직 오지 않은 인스턴스에서는
  붙여 넣은 긴 수명 토큰도 계속 통한다. 곧바로 끊으려면 아래 순서로 두 앱의 인스턴스도 다시 띄운다 — 키 목록은 메모리에만 있다.
- **client credentials 클라이언트는 다음 토큰부터 새 키다.** 401 을 받으면 토큰을 다시 받는 클라이언트(`replay.py`)는 곧바로 낫고, 만료에만 새로 받는
  클라이언트는 들고 있던 토큰의 남은 수명(길면 10분, IdP 60분)만큼 401 일 수 있다. 붙여 넣은 토큰만 운영자가 다시 받아 붙여 넣는다.
- app-auth 가 여러 대면 한꺼번에 바꾼다 — 키가 섞여 도는 동안은 키 목록이 인스턴스마다 달라진다.

**샌 토큰을 곧바로 끊는 순서.** 보안 절차다 — 순서가 바뀌면 끊기지 않는다.

1. app-auth 의 모든 인스턴스를 새 `AUTH_SIGNING_KEY` 로 다시 띄운다.
2. app-auth 가 새 키만 내는지 본다 — `curl -s https://<app-auth>/oauth2/jwks | jq -r '.keys[].kid'` 가 새 `kid`(기동 로그의 `kid=`) 하나뿐이어야 한다.
   앞단이 여러 대에 나눠 보내면 여러 번 불러 본다.
3. **그 뒤에** 두 앱(app-ldap 이나 app-scim)의 인스턴스를 모두 다시 띄운다. 비어 뜬 인스턴스는 다음 토큰 때 그때의 키 목록을 받는다. app-auth 가 아직 옛 키를
   내는 동안 먼저 다시 띄우면 옛 키 목록을 다시 받아 두므로, 샌 토큰이 그 인스턴스에서 새 `kid` 의 토큰이 올 때까지 계속 통한다.
4. 붙여 넣는 토큰을 쓰는 IdP 에 새 토큰을 받아 넣는다.

## 관리 API

**두 앱의 `/admin/sync`는 표면이 다르다.** `app-ldap`은 언제든 LDAP을 다시 읽어올 수 있어
전체 동기화가 성립하지만, SCIM은 push 모델이라 "전체를 다시 달라"고 말할 상대가 없다. 그래서
`app-scim`에는 `full`이 없고 재적재와 이력 조회만 있다.

**app-ldap**

| 요청 | 설명 |
|---|---|
| `POST /admin/sync/full` | 전체 동기화를 건다 — 202 + 실행 기록(`runId`, `RUNNING`) |
| `POST /admin/sync/full?force=true&maxDeletes=N&maxReactivations=M` | 강제로 건다 — 가드를 건너뛰지 않고 준 수의 가드를 비율 없이 상한으로 본다. `maxDeletes=N` 은 삭제 가드(허용할 지울 줄 수, 1 이상, 멈춘 회차의 `guardHold.lines.total` 에 작은 여유를 둔 수), `maxReactivations=M` 은 재활성 가드(허용할 재활성 직원 수, 1 이상, `reactivationHold.count` 에 작은 여유를 둔 수)다. 둘 중 하나 이상이 온다. `admin.destructive` 범위가 더 있어야 한다(아래 "강제 실행은 확인한 수까지만") |
| `POST /admin/sync/rebuild` | 재적재를 건다 — LDAP을 다시 읽어 장부와 현재상태를 맞춘다(아래 "재적재·수동 동기화") — 가드에 걸리면 `?force=true&maxDeletes=N&maxReactivations=M`(하나 이상. 기록의 `trigger` 가 `FORCED_REBUILD`, `admin.destructive` 범위) |
| `POST /admin/sync/revocations` 본문 `{"employeeId":"<직원 id>"}` | 한 사람 즉시 회수 — 디렉터리에서 이미 막혔거나 없는 직원 한 명의 권한 줄만 다음 정각을 기다리지 않고 지운다. 202 + 실행 기록. 400(`employeeId` 없음), 404(현재상태에 없음), 409(디렉터리에서 활성 / 다른 회차가 락을 쥠), 503 + `Retry-After`(디렉터리 일시 장애), 500(그 밖의 읽기 실패). `admin.sync` 범위(아래 "퇴사 처리 — 한 사람 즉시 회수") |
| `GET /admin/sync/runs?limit=20` | 최근 실행 이력 — 멈춤 내역(`guardHold`)·재활성 보류 내역(`reactivationHold`)은 싣지 않는다 |
| `GET /admin/sync/runs/{runId}` | 실행 기록 하나 — 건 작업의 결과를 여기서 본다. 삭제 가드가 멈춘 회차면 멈춤 내역 `guardHold` 를, 재활성 가드가 보류한 회차면 재활성 보류 내역 `reactivationHold` 를 싣는다(아래). 없으면 404 |

**app-scim**

| 요청 | 설명 |
|---|---|
| `POST /admin/sync/rebuild?mode=tuples` | 재적재를 건다 — **현재상태(DynamoDB)가 요구하는 튜플을 전부 쓰고, 장부를 훑어 요구하지 않는 줄을 지운다.** 조직도는 건드리지 않는다 — 지정 연결도 그대로 두고 튜플에 싣는다 |
| `POST /admin/sync/rebuild?mode=wipe&confirm=<테이블명>` | 장부를 비운 뒤 **조직도까지 전부 지운다**(지정한 조직 계층도). 되돌릴 수 없다 — `admin.destructive` 범위가 더 있어야 한다. 아래 경고 참고 |
| `PUT /admin/organizations/{orgCode}/parent` | 조직의 지정 상위를 본문 `{"parentOrgCode": "<상위 orgCode>"}` 로 둔다 — 204. 이미 있으면 바꾼다. `admin.hierarchy` 범위. 아래 "조직 계층 지정" |
| `DELETE /admin/organizations/{orgCode}/parent` | 조직의 지정 상위를 없앤다 — 204. `admin.hierarchy` 범위 |
| `GET /admin/sync/runs?limit=20` | 최근 실행 이력 (재적재 + 하루 1회 아카이빙) |
| `GET /admin/sync/runs/{runId}` | 실행 기록 하나. 없으면 404 |

**실행 기록 목록(`runs`)과 app-ldap 의 `sync_last_success` 는 이번 달·지난달(UTC, 시작 시각 기준) 파티션만 읽는다.**
단건(`runs/{runId}`)은 다르다 — 실행 id 가 `<UTC 시작 시각>-<UUID>` 라서 id 에서 키를 다시 만들어 아이템 하나를 읽으므로,
`dynamodb.syncrun-retention-days`(기본 30일) 안의 기록이면 몇 달 전 것도 찾는다. 모양이 다른 id 는 404 다.

**실행 기록의 `requestedBy` 는 그 회차를 건 행위자다** — 관리 API 로 걸면 `client:<sub>`, 예약 LDAP 동기화는 `system:scheduler`, SCIM 아카이빙은
`system:archive`. 이 칸이 생기기 전의 기록에는 없다.

**삭제 가드가 멈춘 LDAP 회차의 단건 기록에는 멈춤 내역 `guardHold` 가 있다**(설계 `docs/superpowers/specs/2026-11-20-guard-hold-detail-design.md` §3.1). 지우려던 줄 전체를 한 번 훑어
줄 셋(`lines` — 직원 소속 `direct_member`, 하위 조직 연결 `child`, 그 밖, 합 `total`), 직원 갈래 셋(`users` — 그림에서 사라짐 `gone`, 비활성 `inactive`, 남아 있고 활성인데 소속 줄을 잃음
`losingMembership`), 조직 갈래 둘(`groups` — 사라짐 `gone`, 상위를 잃음 `losingParent`)로 센다. 갈래마다 서로 다른 id 의 수(`count`)와 사전순 앞 10개(`sample`)다.

```json
"guardHold": {
  "lines":  { "total": 12000, "directMember": 11800, "child": 200, "other": 0 },
  "users":  { "gone": { "count": 9500, "sample": ["E00001", "E00002", "…"] },
              "inactive": { "count": 30, "sample": ["…"] },
              "losingMembership": { "count": 2000, "sample": ["…"] } },
  "groups": { "gone": { "count": 150, "sample": ["G-SALES", "…"] },
              "losingParent": { "count": 20, "sample": ["…"] } }
}
```

`lines.total` 은 메시지의 "삭제 대상 N건"과 같은 **줄** 수다 — 디렉터리가 세는 엔트리 수와 맞춰 볼 것은 `users`·`groups` 의 `count` 다(한 직원의 소속 줄 셋은 1명이다).
사라진 직원·조직이 크면 검색 베이스·필터 실수나 큰 퇴사, 비활성이 크면 정책·시계, 소속을 잃는 활성 직원이 크면 개편이다. 예의 id(직원은 employeeId, 조직은 orgCode)는
`GET /admin/employees/{employeeId}`·`GET /admin/organizations/{orgCode}` 로 바로 찾아본다. 내역은 단건 조회에만 싣고 목록(`GET /admin/sync/runs`)에는 싣지 않는다 — 멈춘 배포는 매시
`ABORTED` 를 쌓는다. 같은 수가 WARN `삭제 가드 내역: 지울 줄 N건(소속 a·하위 조직 연결 b·그 밖 c) — …` 로도 남는다(id 는 없다). app-scim 에는 가드가 없어 칸이 늘 없다.

**재활성 가드가 재활성을 보류한 LDAP 회차의 단건 기록에는 보류 내역 `reactivationHold` 가 있다**(설계 `docs/superpowers/specs/2026-11-24-reactivation-guard-design.md` §3.4). 보류한 직원의 수(`count` — 서로 다른 직원 id)와 사전순 앞 10개(`sample`)다. 모양은 `guardHold` 의 갈래와 같다. 단건 조회에만 싣고 목록에는 싣지 않으며, 한 회차에 `guardHold` 와 함께 있을 수 있다(앞의 것은 지우려던 것, 이것은 비활성 그대로 둔 재활성 직원이다). 같은 수가 WARN `재활성 가드 발동: …` 로도 남는다(id 는 없다). app-scim 에는 없다.

```json
"reactivationHold": { "count": 2000, "sample": ["E00107", "E00108", "…"] }
```

`GET /actuator/health`는 두 앱 공통이며 DynamoDB(DescribeTable) / OpenFGA 상태를 포함한다. OpenFGA 는 캐시한 store 번호를 `GetStore` 로 실제로 묻는다 —
OpenFGA 가 죽거나 store 가 지워진 뒤에도 UP 으로 보이지 않는다(아직 해석 전이면 이름으로 찾기만 하고 만들지 않는다). 둘 다 2초 안에 답이 없으면 DOWN 이다.
app-ldap 은 LDAP 연결까지 함께 본다 — 이 앱의 파이프라인이 거기서 시작하기 때문이다. 프로브(liveness·readiness)는 이것들을 보지 않는다(위 "운영 배포").

**관리 API 의 오류는 RFC 9457 problem details(`application/problem+json`)다** — `type`(about:blank)·`title`·`status`·`detail`·`instance`(요청 경로 — 스프링이 채운다) 등을 싣는다. `/admin/sync`·
조회·변경 이력 모두 같다. 판정은 표의 위에서부터다(원인 사슬을 따라 본다). 보안 필터의 401·403·503 은 이 처리기를 거치지 않고 직접 나간다 —
칸은 `type`·`title`·`status`·`detail` 이고 `instance` 는 없다(위 "인증").

| 상태 | 언제 | `detail` |
|---|---|---|
| 400·404 | 요청이 틀렸다(검색 키가 없거나 둘 이상, 조회·변경 이력의 `limit` 범위 밖 — `/admin/sync/runs` 의 `limit` 은 거절하지 않고 1~100 으로 맞춘다, 깨진 커서, app-ldap 의 `force=true` 에 `maxDeletes`·`maxReactivations` 가 하나도 없거나 준 수가 1 미만 — `force=true 에는 maxDeletes(허용할 지울 줄 수) 또는 maxReactivations(허용할 재활성 직원 수)가 1 이상으로 함께 와야 합니다`, `force` 없이 온 수 — `maxDeletes·maxReactivations 는 force=true 와 함께만 씁니다`, app-ldap 재적재의 `mode`, app-scim 의 모르는 `mode`·틀린 `confirm`, 형식이 틀린 파라미터), 없는 직원·조직·실행 기록, 정확 조회에 일치하는 것이 없다. 지정 API 는 본문 오류, 없는 조직·상위 조직, 순환 판정이 조직 1만 개를 넘은 경우(아래 "조직 계층 지정") | 그 사유 |
| 403 + `WWW-Authenticate` | `force=true`·`mode=wipe` 에 `admin.destructive` 범위가 없다 — 회차·락을 만들기 전이고, 두 수의 400 보다도 먼저다(정수로 읽히지 않는 수의 스프링 400 만 그보다 앞선다) | `force=true은 admin.destructive 범위가 필요하다`·`mode=wipe은 admin.destructive 범위가 필요하다` |
| 409 | 락 경합 — 다른 작업이 락을 쥐고 있다. 정확 조회에 여럿이 일치한다 | app-ldap 은 `다른 동기화·재적재가 진행 중입니다`, app-scim 은 쥔 쪽의 용도(`다른 작업이 변경 락을 쥐고 있습니다(WRITE)` 등). 정확 조회는 `<N>명이 일치한다 — externalId 로 찾는다`·`<N>개가 일치한다`. 지정 API 는 순환이다 — **락 경합은 409 가 아니라 503 이다**(아래 "조직 계층 지정") |
| 503 + `Retry-After` | 일시 장애 — SCIM 과 같은 분류기(아래 SCIM "오류 응답")가 다시 보내면 나을 수 있다고 본 DynamoDB·OpenFGA 실패. 지정 API 는 락 경합·리스 상실·부분 실패도 여기다 | `일시 장애 — 잠시 뒤 다시 시도한다`. 지정 API 의 락 경합·부분 실패는 그 사유 |
| 500 | 그 밖 | `내부 오류` — 예외 문구는 로그로만 가고 응답에 싣지 않는다 |

### 재적재·수동 동기화 (두 앱 공통)

**요청은 곧바로 답하고 작업은 따로 돈다.** `POST /admin/sync/rebuild`(두 앱)와 `POST /admin/sync/full`(app-ldap)은
겹치는 작업이 없으면 실행 기록을 열고 **202 Accepted**와 그 기록(`runId`, `status: RUNNING`)을 곧바로 돌려준다.
결과는 `GET /admin/sync/runs/{runId}`로 본다 — `status`가 `RUNNING`에서 `SUCCEEDED`·`PARTIAL`·`FAILED`·`ABORTED`(삭제
가드에 걸림 — 비활성 회수만 반영했을 수 있다, 또는 재적재 중이라 건너뛴 아카이빙) 중 하나로 바뀐다. 작업은 앱 안에서 요청과 따로 돌아, 앞단 프록시가 연결을 끊어도 멈추지 않는다. 겹치면 곧바로 **409**다 —
두 앱 모두 DynamoDB 작업 락 하나로 클러스터 전체에서 한 번에 하나만 돈다(아래 "여러 대 띄우기").

**재적재는 장부를 버리지 않는다.** 순서는 이렇다.

1. 있어야 할 줄을 먼저 다 읽는다(app-ldap은 LDAP 전체, app-scim은 DynamoDB 현재상태 — 직원 아이디를 GSI1 로 훑고 직원은
   BatchGet(100명씩, 강한 일관성)으로, 조직은 조직마다 파티션을 읽는다). 여기서 실패하면 장부에 아무것도 하지 않고 `FAILED`다.
2. 있어야 할 줄을 전부 쓴다. 이미 있는 줄은 OpenFGA가 무시한다.
3. 장부를 Read로 훑어 있어야 할 줄에 없는 것을 지운다 — 스냅샷에 없는 찌꺼기(중단으로 못 지운 줄, 직접 써 넣은
   줄)까지 지운다.
4. 새 스냅샷에는 장부에 실제로 있다고 볼 줄(훑을 때 장부에 있던 있어야 할 줄 + 지우지 못한 줄)을 담는다. 다시 쓰기가 실패한 줄도 장부에
   있으면 담는다 — 빼면 그 사람이 나중에 빠져도 지울 기준이 없다. 지우지 못한 줄은 다음 동기화가 다시 지운다.

그래서 **인가 공백이 없다** — 재적재 동안에도 권한 질의는 정상으로 답하고, **장부 번호(storeId)도 바뀌지 않는다.**
전에는 store를 지우고 다시 만들어 그동안 모든 질의가 false였고 번호가 바뀌었다. 장부는 이 서버만 쓴다는 전제다 —
다른 앱이 이 장부에 직접 쓴 줄은 재적재가 지운다.

**기한이 있다.** `sync.job-timeout`(기본 30분, 두 앱)을 넘기면 남은 일을 멈추고 `FAILED`("기한 초과 — 30분")로
기록한 뒤 락·가드를 푼다. OpenFGA 쓰기 배치가 **3번 연달아 한 줄도 반영되지 못하면**(배치마다 재시도한 뒤에도) 남은 배치를 보내지
않고 `FAILED`로 끝낸다 — OpenFGA가 죽은 채로 배치 1,100개를 하나하나 재시도하며 락을 쥐지 않는다. 드문 실패 한두
건은 지금처럼 `PARTIAL`이다. 멈춰도 이미 나간 쓰기는 되돌리지 않는다. 차단기로 멈추면 그때까지 나간 쓰기로 새 스냅샷을
남긴 뒤 `FAILED`로 기록한다(LDAP 기준선이 장부를 따라간다 — 결과를 모르는 줄은 스냅샷의 U 칸에 따로 적는다). 그때 현재상태까지 디렉터리대로 교체한 회차(app-ldap — 비교 경로, 재적재·훑어 맞추기의
지우기 단계)는 메시지 끝에 ` — 현재상태는 디렉터리대로 교체했다` 가 붙는다 — `FAILED` 만 보고 현재상태도 못 바꿨다고 읽지 않게 한다. 기한·서버 종료로 멈추면(재적재가 쓰기 단계에서 차단기로 멈춰도)
새 스냅샷을 남기지 않는다 — app-ldap 은 "기록 중" 표시가 남아 다음 동기화가 장부를 훑어 맞추고(아래), app-scim 은 필요하면 재적재를 다시 건다.

OpenFGA가 요청 내용을 거절하면(400 — 없는 타입, 너무 긴 아이디 등) 다시 보내도 같으므로 재시도하지 않는다. 대신 그 배치를 반씩(대상 — 옮겨 가는 직원·하위 조직 — 경계로, 한 대상까지 좁혀도 거절되면 줄 단위로)
쪼개 다시 보내 나쁜 줄만 실패로 남기고 나머지는 반영한다(나쁜 줄 하나가 100줄을 끌고 가지 않는다). 다만 그 줄이 앞 단계에서 실패했으면 같은 회차의
뒤 단계 쓰기는 보내지 않는다 — 지우기는 보낸다(아래 "쓰기는 세 단계로 나가고 단계는 겹치지 않는다").

**서버가 내려가면** 도는 작업을 멈추고 락을 푼 뒤 `FAILED`("서버 종료로 중단")로 기록한다(최대 10초 기다린다).
강제로 죽으면(kill -9, 정전) 그 기록은 `RUNNING`으로 남고 락은 TTL(30초) 뒤 풀린다. 다음에 락을 잡은 작업이 시작하면서 그 기록을
`FAILED`("비정상 종료로 중단")로 닫는다 — 락을 쥐었으니 같은 앱의 남은 `RUNNING`은 죽은 작업이다. 락을 잡지 않는 SCIM 아카이빙 기록은 이 규칙으로 닫지 않는다.
대신 누구든(동기화·재적재·아카이빙) 시작할 때 시작한 지 `sync.job-timeout` + 10분이 지난 `RUNNING` 을 종류와 상관없이 "비정상 종료로 중단(기한 + 10분 경과)"으로
닫는다 — 작업은 기한을 넘기면 스스로 끝나므로 그 뒤에도 `RUNNING` 이면 죽은 것이다. 둘 다 이번 달·지난달 두 파티션(위 실행 기록 읽기 설명의 목록과 같은 범위)의 `RUNNING` 전부를 본다.
닫기는 아직 RUNNING 일 때만 한다 — 방금 끝난 실행의 결과를 덮어쓰지 않는다. 락을 푼 뒤에 하는 일(app-scim 재적재의 스냅샷 저장 —
10만 명이면 몇 초, 압축 묶음 열몇 개)은 이 멈춤과 기한 밖이다. 서버가 그 사이 내려가면 DynamoDB 클라이언트가 닫히며 저장이 실패하고 기록은
`RUNNING`으로 남는다 — 강제로 죽은 경우처럼 다음 락 작업이 "비정상 종료로 중단"으로 닫는다.

**app-ldap 재적재는 모드가 하나다.** 옛 `mode=snapshot`·`mode=store`를 합쳤다 — 위 방식이 스냅샷에 없는 줄까지
치우면서 인가 공백도 없다. `mode`를 주면 400이다. 기준선 스냅샷이 깨졌어도 재적재는 스냅샷을 읽지 않으므로 이것으로
복구한다.

**기록 전에 멈춘 동기화와 기준선이 없는 첫 회차는 훑어 맞춘다.** app-ldap 동기화는 OpenFGA에 쓰기 직전 스냅샷 포인터에 "기록 중" 표시를 남기고,
스냅샷 저장이 그것을 지운다. 표시가 남아 있으면(저장 실패·강제 종료·기한 초과·서버 종료·재적재 중단) 지난 회차가 쓴 뒤·기록 전에 멈춘 것이라
스냅샷을 믿을 수 없다. 포인터 줄이 아예 없는 회차(첫 회차, 새 테이블)도 비교할 기준선이 없다. 그래서 다음 동기화는 스냅샷 비교 대신 재적재와 같은 청소(있어야 할 줄을 쓰고,
장부를 훑어 나머지를 지움)를 한 번 하고, 실행 기록에 "기준선 의심(지난 회차가 기록 전에 멈춤) — 장부를 훑어 맞춤" 또는 "기준선 없음(첫 회차 또는 새 테이블) — 장부를 훑어 맞춤"을
남긴다. 그 사이 되돌려진 사람의 권한이 영원히 남거나 빠지는 일을 막는다. 두 경우의 차이는 이력 하나다 — 기준선 의심 회차는 종류가 `LEDGER_ALIGNMENT` 이고 쓴 줄을 남기지
않으며, 기준선 없음 회차는 종류가 `SYNC` 그대로이고 첫 적재의 부여(쓴 줄)도 남긴다.

**삭제 가드는 훑어 맞추기와 재적재에도 걸린다.** 지울 줄이 훑은 장부의 30% 또는 5,000줄(`sync.deletion-guard` 의 `threshold-ratio`·`max-deletes`)을 넘으면 지우지 않고 `ABORTED`다 —
검색 베이스·필터 실수로 디렉터리의 큰 부분이 빠진 그림이 장부를 크게 지우는 것을 막는다(사람 소속이 하나도 없는 그림은 그 전에 데이터 오류로 멈춘다 — LDAP 절). 사람이 실행 기록의 멈춤 내역을 확인한 뒤 `POST /admin/sync/full?force=true&maxDeletes=N` 또는
`POST /admin/sync/rebuild?force=true&maxDeletes=N`로 넘긴다(아래 "강제 실행은 확인한 수까지만"). 훑어 맞추기가 가드에 걸려 하나도 반영하지 못했다면 "기록 중" 표시가 남아 다음 회차도 다시 확인한다 — 기준선 없는 첫 회차가 통째로 걸리면 스냅샷이
없으니 다음 회차도 장부를 다시 훑는다. 있어야 할 줄은 가드를 보기 전에 이미 썼으므로 그 수는 기록의 쓴 수(`writtenCount`)에 남는다. 비활성 회수만 일부 반영했다면 스냅샷을 남겨 표시가
지워지고, 다음 회차는 비교 경로로 간다 — 그 회차가 받는 판정은 아래 "가드에 걸려도 디렉터리가 막은 계정의 회수는 먼저 반영한다" 끝에 있다.

**재활성 가드는 막혀 있던 계정이 한꺼번에 활성으로 읽히는 사고를 막는다**(설계 `docs/superpowers/specs/2026-11-24-reactivation-guard-design.md`). 동기화 계정이 `userAccountControl`·`accountExpires`(OpenLDAP 이면 `pwdAccountLockedTime`)를 못 읽게 되면 속성이 없는 계정은 활성으로 읽히므로 막힌 계정이 모두 활성이 되고, 다음 회차가 그 직원들의 `direct_member` 를 다시 쓴다 — 오류가 없고 `SUCCEEDED` 인 채 권한이 돌아온다. 앱 시계가 뒤로 가거나 한 OU 의 접근 제어만 바뀌어도 일부가 같다.

- **직전에 막혀 있던 직원을 안다.** LDAP 이 저장하는 스냅샷에 그 회차 그림의 비활성 소속 줄 I 가 함께 있다(묶음 `INACTIVE#`, 메타 `inactiveCount`·`inactiveChunkCount`, 비면 없다). 직전 I 의 직원 가운데 이번 그림에 있고 활성인 직원이 **재활성**이다. 원인은 해석하지 않고 상태의 변화만 본다.
- **판정은 삭제 가드와 같은 모양이다.** 기준 수(I 의 서로 다른 직원 수)가 `min-baseline` 이상이고 재활성/기준이 `threshold-ratio` 를 **넘거나**, 재활성 수가 `max-reactivations` 를 **넘으면** 걸린다(같으면 통과). 상한이 `0` 이하면 상한을 보지 않는다. 속성을 통째로 못 읽는 사고는 비율이 100% 라 기준이 10명 이상이면 걸리고, 한 OU 만 뒤집히는 일부는 상한이 잡는다.

| 설정 | 기본 | 뜻 |
|---|---|---|
| `sync.reactivation-guard.enabled` | `true` | 끄면 보지 않는다 |
| `sync.reactivation-guard.threshold-ratio` | `0.3` | 재활성 ÷ 직전 비활성 소속 직원 수가 이 값을 넘으면 걸린다 |
| `sync.reactivation-guard.min-baseline` | `10` | 기준 수가 이 값 미만이면 비율을 보지 않는다(상한은 본다) |
| `sync.reactivation-guard.max-reactivations` | `100` | 재활성 직원 수가 이 값을 넘으면 걸린다. `0` 이하면 끈다 |

기본값은 실제 배포의 재활성 빈도를 잰 값이 아니다. 값 검사는 두지 않는다(삭제 가드 설정에도 없다).

- **걸리면 재활성 전부를 보류한다.** 그 직원들을 비활성으로 되돌린 그림(그림′)으로 회차를 진행한다 — 매핑·삭제 가드·멈춤 내역·현재상태 교체·스냅샷 I 가 모두 그림′ 을 본다. 그 직원의 줄은 쓰지 않고 현재상태는 비활성 그대로이며 감사 이력 줄도 없다. 나머지 변경(새 입사자 등)은 평소대로 반영한다. 삭제 가드는 그림′ 위에서 지금 규칙대로 본다 — 둘 다 걸릴 수 있다. 관리 API 에서 그 직원들은 비활성이고 `openFgaCheck` 도 거짓이다(디렉터리와 다르게 보이는 것이 맞는 상태다).
- **보류한 회차는 `ABORTED` 다.** 경로의 결론이 `SUCCEEDED`·`PARTIAL`(변경 없음 포함)이면 `ABORTED` 로 바꾸고 `ABORTED`·`FAILED` 는 그대로 둔다. 메시지 앞에 `재활성 가드 발동 — 직원 N명의 재활성을 보류(비활성 그대로 둠) / ` 와 `재활성 대상 N명(직전 비활성 소속 직원 M명의 X%)이 임계치 30.0%를·상한 100명을·임계치 30.0%와 상한 100명을 초과했습니다. 강제 실행하려면 실행 기록의 reactivationHold 를 확인한 뒤 force=true 와 maxReactivations(허용할 재활성 직원 수)로 재요청하세요` 가 붙는다. 실행 기록에 `reactivationHold` 가 남는다(위 "관리 API").
- **직전 스냅샷이 있는 LDAP 회차 전부에서 본다** — 비교 경로, "기록 중" 표시가 남은 훑어 맞추기, 재적재. 기록 중 회차와 재적재는 스냅샷이 없거나 깨졌으면(`SnapshotIntegrityException`) 보지 않고 넘어가고(WARN `직전 스냅샷이 온전하지 않아 재활성 가드를 보지 않는다: …`), 그 밖의 읽기 오류(DynamoDB 일시 장애 등)면 쓰기 전에 회차가 `FAILED` 다 — 기록 중 회차는 기록 중 표시가 남아 다음 정각이 같은 길로 다시 보고, 재적재는 표시가 없으니 그냥 `FAILED` 라 사람이 다시 건다. 포인터가 없는 회차(첫 적재·새 테이블)는 보지 않는다. SCIM 은 범위 밖이다(요청마다 `active` 를 명시한다).
- **풀리는 길.** 읽기 문제(서비스 계정 권한, 시계)면 고치면 다음 회차가 그 직원들을 다시 비활성으로 읽어 재활성이 0 이 되고 저절로 풀린다 — 그동안 권한이 없는 것이 맞다. 정말 다시 켰다면(대량 재고용, 계약 연장) 위 `force=true&maxReactivations=M` 으로 넘긴다. 같은 회차에 `guardHold` 도 있고 메시지가 훑어 맞추기·재적재의 전부 보류라면 `maxDeletes` 와 `maxReactivations` 를 **함께** 준다 — 이 길은 가드를 보기 전에 있어야 할 줄을 이미 다 쓰고 스냅샷을 남기지 않아, 재활성만 넘기면 다음 회차가 같은 직원을 다시 재활성으로 세어 방금 나간 줄을 비활성 회수로 지울 수 있다.
- **막지 못하는 것.** 문턱 아래의 뒤집힘(막힌 계정 1,000명 가운데 한 OU 의 30명, 3%·30명), 직전 스냅샷에 소속이 없던 비활성 직원, 스냅샷이 없는 회차. 보류하는 동안 새로 막힌 계정도 활성으로 읽혀 회수 신호가 끊긴다 — 이 가드가 막는 것은 "이미 막혀 있던 사람의 권한이 돌아오는 것"뿐이고, 그 신호는 마지막 성공 경보(아래)다. 저장은 I 만큼 는다(막힌 계정 2만 명·소속 1.5개면 본문의 약 20%, 어림이고 재지 않았다). 10만 명 규모와 실제 AD 로 보지 않았다.

**가드에 걸려도 디렉터리가 막은 계정의 회수는 먼저 반영한다**(설계 2026-10-20 §5). 큰 개편 하나로 가드가 걸려도 퇴사 회수가 `force` 할 때까지 멈추지 않게 한다. 지울 줄
전체가 가드를 넘으면 그 가운데 **비활성으로 생긴 지우기** — 이번 회차의 디렉터리 그림에 여전히 있고 소속도 그대로인데 막힌(`active=false`) 직원의 `direct_member` 줄 —
만 떼어 같은 가드(같은 기준 수·임계치·상한)로 다시 본다. 그것이 가드 안이면 **그 지우기만** 반영한다. 부여, 나머지 지우기, 현재상태 교체는 보류한다 — 부여만 반영하면 이동자가
옛 소속과 새 소속을 함께 갖는다. 실행 기록은 `ABORTED` 이고 메시지는 "삭제 가드 발동 — 비활성 회수 N건만 반영하고 나머지 지우기 M건·쓰기 K건은 보류" 뒤에 " / " 와 전체 지우기의
초과 문구가 붙는다. **일부 반영하는 동안 현재상태는 회차 전 그대로다** — 관리 API 의 직원 `active` 에는 막힌 직원이 활성으로 보이고, 실제 판정은 `openFgaCheck`(Check 결과)가
보여 준다. **다음 회차는 같은 판정을 받지 않는다.** 스냅샷은 지운 회수를 뺀 장부라, 다음 회차는 남은 지우기를 줄어든 기준 수에 대어 가드를 다시 본다 — 그사이 새로 막힌 계정이
없으면 비활성 부분이 비어 대개 전부 보류(`ABORTED`, 아무것도 반영하지 않음)이고, 새로 막힌 계정이 있으면 그 회수만 다시 반영한다. 남은 비율이 임계 아래로, 남은 줄 수가 상한 아래로 내려가면 `force` 없이
나머지가 그대로 반영된다(코드로 따진 것이고 시험하지 않았다). 사람이 내역을 확인해 `force=true&maxDeletes=N` 으로 넘기면 나머지가 반영된다. 비활성 부분도 가드를 넘으면(시계 오류나
잘못된 정책으로 대량 비활성) 지금처럼 하나도 반영하지 않는다. 훑어 맞추기·재적재는 가드를 보기 전에 있어야 할 줄을 이미 다 썼으므로 보류할 쓰기가 없고, 그 경로에서 가드가
걸리면 이동자가 옛·새 소속을 함께 가질 수 있다. 판정의 `accountExpires` 는 앱 시계를 쓴다.

**강제 실행은 확인한 수까지만 넘긴다**(설계 `docs/superpowers/specs/2026-11-20-guard-hold-detail-design.md` §3.2, `docs/superpowers/specs/2026-11-24-reactivation-guard-design.md` §3.5). `force=true` 는 허용할 지울 **줄** 수 `maxDeletes=N`(삭제 가드) 또는 허용할 재활성 **직원** 수 `maxReactivations=M`(재활성 가드)과 함께만 받는다(각각 1 이상, 하나 이상이면 된다) —
둘 다 없거나 준 수가 1 미만이면 400 `force=true 에는 maxDeletes(허용할 지울 줄 수) 또는 maxReactivations(허용할 재활성 직원 수)가 1 이상으로 함께 와야 합니다`, `force` 없이 수가 오면 400 `maxDeletes·maxReactivations 는 force=true 와 함께만 씁니다` 다.
검사 순서는 범위(`admin.destructive` 403) → 두 수(400) → 재적재의 `mode`(400)이고, 정수로 읽히지 않는 수는 스프링의 변환 400 이라 403 보다도 앞선다. 강제 회차(`FORCED`·`FORCED_REBUILD`)는 가드를
건너뛰지 않는다 — 준 수의 가드를 **비율 없이 그 수를 상한으로** 본다(삭제 가드는 N, 재활성 가드는 M). 주지 않은 가드는 설정대로다. 재활성 가드는 M 명까지 통과하고 M+1 명부터 보류한다. 설정에서 가드를 꺼 두었어도 본다. 비교 경로와 훑어 맞추기·재적재 모두 같다. 지울 줄이 N 을 넘으면(확인한 뒤 디렉터리가 더
망가졌다) 강제 회차도 `ABORTED` 이고 상한 문구와 새 멈춤 내역이 남는다 — 비활성 회수만 떼어 N 안이면 그것만 반영한다. 강제 재적재도 N 을 넘으면 장부의 후보를 지우지 않는다. N 은 멈춘 회차의
`guardHold.lines.total` 에, M 은 `reactivationHold.count` 에 작은 여유(몇 %)를 둔다 — 딱 맞추면 그 사이 퇴사 몇 건으로도 다시 멈춘다.

```
# 멈춘 회차의 guardHold.lines.total 이 12000 이었다 — 몇 % 여유를 두어 12500. admin.destructive 범위의 토큰(로컬 ops-break-glass)
curl -X POST -H "Authorization: Bearer $TOKEN" 'http://localhost:8081/admin/sync/full?force=true&maxDeletes=12500'
# 재활성 보류 내역 reactivationHold.count 가 2000 이었고 예의 직원을 디렉터리에서 "정말 다시 켰다"고 확인했다 — 작은 여유를 두어 2050
curl -X POST -H "Authorization: Bearer $TOKEN" 'http://localhost:8081/admin/sync/full?force=true&maxReactivations=2050'
# 같은 회차에 두 내역이 있고 메시지가 장부 맞추기(기준선 의심·기준선 없음)이거나 재적재의 전부 보류면 두 수를 함께 준다
curl -X POST -H "Authorization: Bearer $TOKEN" 'http://localhost:8081/admin/sync/full?force=true&maxDeletes=12500&maxReactivations=2050'
```

결론을 낸 강제 회차는 메시지 앞에 준 수의 꼴 — `강제 실행 — 지울 줄 허용 N건`, `강제 실행 — 재활성 허용 M명`, 둘 다면 `강제 실행 — 지울 줄 허용 N건·재활성 허용 M명` — 이 붙는다(예 `강제 실행 — 지울 줄 허용 12500건 / 기준선 없음(첫 회차 또는 새 테이블) — 장부를 훑어 맞춤 / …`, 변경 없음도
`강제 실행 — 지울 줄 허용 12500건 / 변경 없음`). 감사 기록을 못 쓴 줄이 있으면 그 메모가 맨 앞에 온다(`감사 기록 N건 실패 / 강제 실행 — …`). 예외로 끝난 강제 회차는 결론이 없어
허용 수가 남지 않는다 — 트리거와 `requestedBy` 는 남는다.
app-scim `mode=tuples`는 조직도가 비었는데 장부에 줄이 있으면 지우지 않고 `FAILED`다("조직도가 비어 있다 — 장부를 비우려면 mode=wipe").

### 퇴사 처리 — 한 사람 즉시 회수 (app-ldap)

퇴사·계정 차단처럼 한 사람의 권한을 지금 거둬야 할 때, 다음 정각(최악 약 1시간 + 회차 시간)을 기다리지 않고 요청 하나로 몇 초 안에 그 사람의 `direct_member` 줄을 지운다. **자동이 아니다 — 누가 불러야 빠르다.**

1. **디렉터리에서 먼저 막는다**(계정 잠금·만료, 엔트리 삭제). 디렉터리에서 활성인 직원은 거두지 않는다 — 409 가 온다. 디렉터리를 거슬러 지우면 다음 회차가 다시 쓰고 원천이 둘로 갈린다.
2. **요청한다.**

   ```
   curl -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     -d '{"employeeId": "<직원 id>"}' localhost:8081/admin/sync/revocations
   ```

   202 와 실행 기록(`runId`)을 받는다. 락을 잡기 전에 차례로 본다 — 400(본문이 없거나 `{}` 이거나 `employeeId` 가 공백), 404(현재상태에 없음 — id 오타), LDAP 에서 그 사람 한 명 읽기(주소마다 한 번씩, 한 주소 10초·전체 30초), 409(활성), 503·500(읽기 실패 — 503 은 연결 실패·서버 바쁨·상한 초과 같은 일시 장애 신호뿐이고 그 밖은 모르는 종류까지 500). 하나라도 걸리면 실행 기록도 락도 없다. 다른 동기화·재적재가 락을 쥐고 있으면 409 `다른 동기화·재적재가 진행 중입니다`.
3. **결과를 본다.** `GET /admin/sync/runs/{runId}` — 메시지 앞머리는 `즉시 회수 — 디렉터리에서 막힘` 또는 `즉시 회수 — 디렉터리에 없음`, 거둘 줄이 없으면 `즉시 회수 — 장부에 거둘 줄이 없습니다`(`SUCCEEDED`), 일부가 거절·불확실이면 `PARTIAL`(다음 동기화가 다시 시도한다). 응답·메시지에 직원 id 는 싣지 않는다. 지운 줄은 감사 이력에 원인 `REVOCATION` 의 회수로 남는다.

**어떻게 안전한가.** 거둘 줄은 현재상태의 소속에서 후보를 뽑아 OpenFGA `Check` 로 실제로 있는 것만 고른다. 지우기 전에 스냅샷 포인터 줄에 "즉시 회수 표시"(`revokedUnknown`, 지운 뒤 `revokedGone`)를 적는다. 다음 정각 회차는 기준선을 `B′ = B − gone − unknown`, `U′ = (U − gone) ∪ unknown` 으로 반영해 비교하므로, 회수 뒤 디렉터리에서 다시 풀린 사람의 줄은 다시 쓰이고, 결과를 모르던 줄만 한 번 더 지워진다. 새 스냅샷 저장이 표시를 지운다. 표시는 두 칸 원소의 UTF-8 바이트 합 256KB 를 넘지 않는다 — 넘으면 `FAILED` `즉시 회수 표시가 한도(256KB)를 넘습니다 — 다음 동기화가 기준선을 새로 남긴 뒤 다시 거세요. 여럿이면 디렉터리에서 막은 뒤 POST /admin/sync/full 을 쓰세요`(아무것도 지우지 않는다).

**알아 둘 것.** 한 사람만 거둔다 — 여럿이면 디렉터리에서 모두 막은 뒤 `POST /admin/sync/full`. 현재상태는 바꾸지 않아 다음 정각까지 관리 API 의 직원 상세가 옛 활성·소속을 보인다(권한은 이미 없다). 현재상태가 장부보다 뒤처졌으면 후보를 놓칠 수 있다 — 다음 회차가 지우고, 급하면 `full` 이 비상 경로다. `sync.last.success` 는 이 회차를 세지 않는다(세면 전체 동기화가 멈춘 동안에도 이 요청 하나가 신선도 경보를 끈다). 새 지표·설정은 없고 `sync.duration{trigger="REVOCATION"}` 계열이 저절로 생긴다. 정각과 겹쳐 락을 쥐고 있으면 그 시간 스케줄 회차는 기록 없이 건너뛴다(작업은 보통 1초 안이다). 실제 AD 의 `objectGUID` 이진 필터·10만 명 규모의 다음 회차 비용은 확인하지 못했다. 설계: `docs/superpowers/specs/2026-11-28-immediate-revocation-design.md`, 온보딩 [05 — 12.1](docs/onboarding/05-LDAP-동기화.md#121-한-사람-즉시-회수)·[11 — 퇴사 처리](docs/onboarding/11-운영.md#10-퇴사-처리--한-사람-즉시-회수).

### app-scim 재적재를 부를 때 알아야 할 것

**재적재가 도는 동안 SCIM 변경 요청은 503(`Retry-After: 60`)이다.** IdP는 503을 재시도 신호로 보므로
프로비저닝이 유실되지 않고, 재시도 시점에는 재적재가 끝난 상태 위에서 처리된다. 조회
(SCIM GET, 관리자 조회 API)는 그대로 통과한다 — 무슨 일이 벌어지는지 들여다보는 것이 그
순간 가장 필요한 일이기 때문이다. 재적재끼리 겹치면 두 번째 요청이 409로 거절된다.
(두 경로 모두 같은 전역 락을 쓰기 때문이다 — 락을 못 잡았을 때 SCIM 쓰기와 재적재가 서로
다르게 반응하는 이유는 아래 "app-scim 여러 대 띄우기" 절 참고.) 쓰기를 막는 이유는 장부 훑기가 도중에 들어온
정당한 줄을 '있어야 할 줄에 없는 줄'로 잘못 지우지 않게 하려는 것이다.

**튜플 스냅샷은 락을 푼 뒤 저장한다.** `mode=tuples`는 장부(OpenFGA)를 맞춘 뒤 락을 먼저 풀고 스냅샷을 저장한다 — 10만 명이면
저장에 몇 초가 걸리는데(압축 묶음 열몇 개 — 위 "스냅샷이 왜 있는가"), 그동안 SCIM 쓰기가 받아진다(SCIM 쓰기는 이 스냅샷을 읽지 않는다). `FAILED`의 사유가
"장부는 맞췄다 — 스냅샷 저장 실패: …"이면 튜플은 맞았고 스냅샷만 못 남겼다는 뜻이다. 재적재를 다시 돌릴 필요는 없다 — 다음 재적재나
하루 1회 아카이빙(`sync.archive-cron`, 기본 새벽 3~8시 창에서 성공할 때까지 매시)이 새 스냅샷을 남긴다.

**막 만든 직원·조직의 권한을 지우지 않는다.** 재적재는 직원·조직을 GSI(최종 일관성)로 훑는다. 락 직전에 만든 대상이 아직 GSI 에 없어도
장부(OpenFGA)에 그 대상의 줄이 있으므로, 지우기 전에 본 테이블에서 강한 일관성으로 다시 읽어 조직도에 넣는다. `mode=wipe` 도 같은 방법으로
남은 대상을 찾아 지운다. 장부에 줄이 없는 새 대상(비활성이거나 어느 조직에도 없는 직원, 멤버 없는 조직)은 권한이 없어 빠져도 권한은 바뀌지
않는다 — `wipe` 는 유일 값 표지판의 주인도 다시 읽어 지우므로, 남을 수 있는 것은 `externalId` 없는 빈 조직뿐이다.

### ⚠️ `mode=wipe`는 되돌릴 수 없다

`wipe`는 OpenFGA뿐 아니라 **DynamoDB의 직원·조직을 전부 지운다.** SCIM 배포에서 DynamoDB는
조직도의 **유일한 사본**이다. 스냅샷에는 튜플의 식별자만 있어 이름·이메일·계정명·재직 여부를
복원할 수 없다.

**실행 뒤 반드시 IdP 콘솔에서 전체 재프로비저닝을 걸어야 조직도가 돌아온다**(Okta의 Force
Sync, Entra의 프로비저닝 재시작). 그 절차는 이 API 밖에 있고, 우리가 시작할 수 없다. 잊거나
실패하면 조직도가 빈 채로 남는다.

그래서 `confirm`에 DynamoDB 테이블명을 그대로 적어야 실행된다. 불리언 플래그는 손가락이
미끄러지면 눌리지만, 테이블명은 관리자가 자기가 무엇을 지우는지 찾아보게 만든다. 테이블명은 비밀이 아니므로 막는 것은 범위다 —
`admin.sync` 에 더해 `admin.destructive` 가 있는 토큰(로컬 `ops-break-glass`)이어야 하고, 없으면 확인값을 보기 전에 403 이다.

지우는 순서는 **장부 먼저, 조직도 나중**이다. 장부 청소가 한 줄이라도 실패하면 조직도를 건드리지 않고
`FAILED`로 끝난다 — 다시 실행하면 남은 줄부터 지운다. 순서를 뒤집으면 조직도가 사라진 채 낡은 권한만
살아남는다 — 지워진 사람들의 권한만 남는 셈이라 최악이다.

**감사 이력은 지우지 않는다.** 스냅샷과 실행 이력은 그대로 남는다. 사고 뒤에 무슨 일이
있었는지 볼 유일한 기록이기 때문이다.

**운영자가 지정한 조직 계층(`PUT …/parent`)은 모두 지워진다.** wipe 가 조직을 지우기 때문이다. IdP 가 다시 프로비저닝하면 조직의 `orgCode`(서버가 발급한 UUID)가
새로 발급되므로 옛 `orgCode` 에 걸린 지정은 뜻이 없다(`mode=tuples` 는 지정을 그대로 둔다). `sync.id-from-external-id=true` 면 재프로비저닝이 같은 `orgCode` 를 다시 만든다 — 지정 스크립트를 다시 돌리면 같은 `orgCode` 로 걸린다(지정 자체는 여전히 지워진다). 그래서 **IdP 재프로비저닝이 끝난 다음 지정을 다시 건다** — 그때까지
롤업이 없다. 순서는 아래 "조직 계층 지정"의 2·3 이다.

`sync.cron`으로 지정한 주기(기본 매시 정각)마다 전체 동기화가 자동으로도 돈다. LDAP이 사람 소속이 하나도 없는 그림(예: 필터가 아무도
고르지 못해 0건)을 주면 데이터 오류로 `FAILED` 이고 `force` 로도 넘기지 못한다(LDAP 절). 일부가 크게 빠진 그림은 삭제 가드가 `ABORTED`로 막고,
사람이 멈춤 내역을 확인한 뒤 `force=true&maxDeletes=N` 으로 넘길 수 있다. 막혀 있던 계정이 한꺼번에 활성으로 읽히면 재활성 가드가 보류하고(`reactivationHold`), `force=true&maxReactivations=M` 으로 넘긴다.

### 조직 계층 지정 (app-scim)

Entra·Okta 로 붙인 SCIM 배포는 IdP 가 조직을 평평하게만 보내 `child` 튜플이 없다(아래 SCIM 절의 "조직 계층은 지정으로"). 운영자가 조직마다 상위 조직 하나를
정해 그 계층을 채운다. **app-scim 에만 있다.** 설계: `docs/superpowers/specs/2026-11-04-scim-org-hierarchy-design.md`.

| 요청 | 결과 |
|---|---|
| `PUT /admin/organizations/{orgCode}/parent` `{"parentOrgCode": "P"}` | 204. 지정 상위를 P 로 둔다. 이미 다른 상위가 있으면 바꾼다 — 옛 연결 지우기와 새 연결 쓰기가 한 요청이라 중간 상태가 없다 |
| 같은 P 로 다시 PUT | 204. 지정은 그대로고 바뀐 것이 없으면 이력도 없다. 줄이 OpenFGA 에 있으면 **락 없이** 끝난다(읽기 셋과 Check 하나). 줄이 없으면(어긋남) 락 안에서 쓴다 |
| `DELETE /admin/organizations/{orgCode}/parent` | 204. 지정이 없었으면 아무것도 하지 않고 204 다 — 락 없이 끝난다(읽기 둘) |
| 본문이 없거나 `parentOrgCode` 가 문자열이 아니거나 공백뿐이다 | 400 `parentOrgCode 가 필요하다` |
| `orgCode` 의 조직이 없다(PUT·DELETE) | 404 `조직이 없다: <orgCode>` |
| `parentOrgCode` 의 조직이 없다 | 404 `상위 조직이 없다: <parentOrgCode>` |
| 순환이다 — P 가 그 조직 자신이거나 그 조직의 하위다. 같은 P 의 지정이 이미 있어도 보류 중이면 같다 | 409 `<parentOrgCode> 를 <orgCode> 의 상위로 두면 순환이 된다`. 아무것도 바꾸지 않는다 |
| 순환을 판정하느라 펼친 조직이 1만 개를 넘었다 | 400 — 다시 보내도 같다 |
| 락을 제때 못 잡았다, 리스를 잃었다, OpenFGA·DynamoDB 가 일시 실패했다, 튜플 일부만 반영됐다 | 503 + `Retry-After`. 지정은 저장하지 않았다 — **같은 요청을 성공할 때까지 다시 보낸다**(아래). 일부만 반영됐으면 503 을 내기 전에 그 요청이 쓴 새 연결 줄을 지운다. 다시 보내면 남은 줄만 반영한다 |
| 토큰 없음 / `admin.hierarchy` 없음 | 401 / 403(위 "인증") |

오류 본문은 이 API 의 다른 오류처럼 problem details 다. 503 의 `detail` 은 락 경합이면 쥔 쪽을 가리키는 사유(`다른 작업이 변경 락을 쥐고 있습니다(WRITE)` 등)이고,
일부 반영이면 `일부 튜플 적용에 실패했다 — 잠시 뒤 다시 보낸다: <orgCode>`, 그 밖의 일시 장애는 `일시 장애 — 잠시 뒤 다시 시도한다` 다. `Retry-After` 는
SCIM 쓰기와 같은 값이다 — 쥔 쪽이 다른 SCIM 쓰기·지정 요청이면 2초, 재적재·동기화면 60초, 그 밖은 10초.

**503 이면 같은 요청을 성공할 때까지 다시 보낸다.** 503 은 지정을 저장하지 않았다는 뜻이지 장부가 그대로라는 뜻이 아니다. 조직 C 의 지정이 A 였고 `PUT C→B` 가
옛 연결 `child(C,A)` 는 지웠는데 새 연결 `child(C,B)` 쓰기에 실패했으면, 저장된 값은 A 인데 장부에는 둘 다 없다 — **옛 연결이 지워졌을 수 있다. 권한이 빠진 쪽이다.**
옛 연결을 되살리지는 않는다. 같은 요청(`PUT C→B`)을 다시 보내면 새 연결을 쓰고 지정을 저장한다. 다른 값(`PUT C→D`)이나 `DELETE` 를 보내도 그 값으로 맞는다.
**다른 값을 걸어도 줄이 남지 않는다.** 일부만 반영돼 503 을 낼 때는 그 전에 그 요청이 쓴(또는 결과를 모르는) 새 연결 줄을 "없으면 무시" 로 지운다 — 저장된 옛 지정이
요구하지 않는 줄이라 그대로 두면 다른 값을 건 뒤 지울 후보에 들지 않고 재적재(`mode=tuples`)까지 남는다(설계 2026-11-11 U3). 옛 연결 지우기의 결과를 모르는 줄은 저장된 옛 지정이 요구하므로 지우지 않고,
같은 상위로 다시 건 요청은 지울 줄이 없다. 지우지 못했으면 — 되지우기가 실패했거나, 줄을 쓴 뒤 저장에서 실패하거나 리스를 잃어 지우는 자리에 닿지 못했으면 —
`scim.writes.unsourced` 가 오르고 WARN 이 그 조직을 남긴다(아래 SCIM 절의 지표). 그러니 스크립트는 503 이면 `Retry-After` 뒤에 **같은 요청**을 다시 보내고, 끝내 성공하지 못하면
`mode=tuples` 로 장부를 저장된 지정에 맞춘다.

**락 경합이 409 가 아니라 503 인 까닭.** 이 API 의 `POST /admin/sync/**` 는 락 경합을 409 로 낸다 — 그것은 작업을 시작하는 요청이라 "이미 다른 작업이 돈다" 는 뜻이다.
지정은 SCIM 쓰기와 같은 락·OpenFGA Check 기준선·diff·이력을 거치는 **쓰기 요청**이고, 거기서 락 예외는 대기 초과·리스 상실까지 묶은 "잠시 뒤 다시" 다.
409 는 순환(영구 거절)이 쓴다 — 락 경합까지 409 면 스크립트가 고쳐야 할 요청과 다시 보낼 요청을 가르지 못한다. 규칙은 하나다: 쓰기 요청은 503, 작업 시작은 409.
판정은 락 안에서 한다(바뀐 것 없음만 락 앞에서 본다) — 존재 확인·순환 판정·쓰기 사이에 다른 SCIM 쓰기가 끼지 않는다.

**운영자가 쓰는 순서.**

1. 조직도의 원천(HRIS 내보내기 등)에서 (하위, 상위) 쌍을 얻는다. 이 서버는 원천을 읽지 않는다 — 조직도와 IdP 그룹을 짝짓는 것은 운영자의 몫이고, 짝이 틀리면 권한이 틀린다.
2. 각 조직의 `orgCode` 를 찾는다 — `GET /admin/organizations/lookup?externalId=`(Entra 는 `objectId` 를 `externalId` 로 보낸다 — 매핑을 바꿨다면 그 값), 또는
   `GET /admin/organizations?displayName=`(Okta 는 조직에 `externalId` 를 보내지 않는다 — 접두사 검색이라 이름이 더 긴 조직도 함께 나오므로 이름이 정확히 같은 줄을 고른다).
3. 조직마다 `PUT …/parent` 를 부른다. 뿌리 조직(상위가 없다)은 `DELETE …/parent` 로 지정이 없게 한다.
4. 멱등이라 매일 전체를 다시 걸어도 상태는 바뀐 것만 움직인다. 바뀐 것이 없는 요청(같은 상위로 다시 건 PUT, 지정이 없는 조직의 DELETE)은 전역 쓰기 락을 잡지 않는다 —
   락 없이 읽기 셋(DELETE 는 둘)과 Check 하나(PUT)로 204 라 IdP 쓰기와 줄을 서지 않는다. 줄이 빠졌으면 Check 가 거짓이라 락 안에서 고친다. 그래서 먼저 비교해 같은 값을 건너뛸 까닭이 없다 —
   건너뛰면 빠진 줄 복구도 건너뛴다. 다만 동시에 많이 보내지 말고 차례로(또는 작은 동시성으로) 보낸다. 락이 더는 요청을 한 줄로 세워 늦추지 않아, 한꺼번에 보내면 그 Check 가
   IdP 쓰기와 같은 OpenFGA 에 몰린다([설계](docs/superpowers/specs/2026-11-13-lockless-noop-assignment-design.md) §3.5). 반영되지 않는 지정(순환 등)은 409 로 드러난다. `mode=wipe` 뒤에는 IdP 재프로비저닝이 끝난 다음 `orgCode` 를 다시 찾아 건다.

```bash
# 로컬 예 — org-chart(admin.read admin.hierarchy)로 토큰을 받는다. 운영은 운영 설정이 준 클라이언트와 https 주소다
TOKEN=$(curl -s -u org-chart:org-chart-secret -d grant_type=client_credentials http://localhost:9000/oauth2/token | jq -r .access_token)
# 하위(팀)와 상위(본부)의 orgCode — IdP 가 externalId 를 보내면 정확 조회, 아니면 표시명 검색
TEAM=$(curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8082/admin/organizations/lookup?externalId=<팀 그룹의 objectId>' | jq -r .orgCode)
DIV=$(curl -s -G -H "Authorization: Bearer $TOKEN" --data-urlencode 'displayName=개발본부' localhost:8082/admin/organizations | jq -r '.items[0].orgCode')
# 팀의 상위를 본부로 — 204
curl -i -X PUT -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d "{\"parentOrgCode\":\"$DIV\"}" "localhost:8082/admin/organizations/$TEAM/parent"
# 지정을 없앤다 — 204
curl -i -X DELETE -H "Authorization: Bearer $TOKEN" "localhost:8082/admin/organizations/$TEAM/parent"
```

스크립트 자체는 제공하지 않는다 — 원천이 회사마다 다르다. 한 조직에 지정 상위는 하나다(조직도는 나무다). 상위를 여럿 두는 매트릭스 조직은 지정으로 못 하고, 표준대로 중첩 그룹을 보내는 SCIM 클라이언트로는 표현된다.

**조직 상세에서 본다.** `GET /admin/organizations/{orgCode}` 의 `assignedParentOrgCode` 는 운영자가 이 조직에 지정한 상위의 `orgCode` 이고, 지정이 없으면 `null` 이다
(칸은 늘 있다). 상위 계층(`ancestors`)·직속 하위 조직(`childOrganizations`)과 직원 상세의 상위 계층은 IdP 가 보낸 연결과 지정 연결의 합집합이다. 줄마다 `openFgaCheck` 는
실제 판정이라, 재적재가 순환 때문에 자른 지정 연결은 거기서 false 로 보인다(아래 SCIM 절의 "중첩 조직과 순환").

**이력.** 지정 요청은 변경 이력에 원인 `HIERARCHY_REQUEST`, 행위자 `client:<sub>` 로 남는다(아래 "변경 이력"). 기록은 하위 조직의 이력에 간다 — 속성 `assignedParent`
(`before`·`after` 는 상위의 `orgCode`, 없으면 `null`)가 남고 튜플 부여·회수도 함께 남는다. 바뀐 것이 없는 요청은 기록하지 않는다. 지정 요청은 `SyncRun` 도 남기지 않는다 — SCIM 쓰기와 같다.

### 조회 API

`admin-api` 모듈이 두 앱(`app-ldap`, `app-scim`) 모두에 공유 코드로 배선돼 있다. 읽기 전용이고
현재상태(DynamoDB)와 OpenFGA의 실제 판정을 나란히 보여준다. `admin.read` 범위가 있어야 하고, 정확 조회 둘만 `directory.lookup` 으로도 열린다(위 "인증").

| 요청 | 설명 |
|---|---|
| `GET /admin/employees/lookup?userName=` 또는 `?externalId=` | 직원 정확 조회 — 하나면 200(`employeeId`·`userName`·`displayName`·`active`·`externalId`), 없으면 404, 여럿이면 409(수만). 권한을 묻는 앱이 우리 id를 얻는 길 |
| `GET /admin/organizations/lookup?externalId=` | 조직 정확 조회 — 하나면 200(`orgCode`·`displayName`·`externalId`), 없으면 404, 여럿이면 409 |
| `GET /admin/employees?userName=` | 계정명 접두사로 직원 검색 |
| `GET /admin/employees?displayName=` | 표시명 접두사로 직원 검색 |
| `GET /admin/employees?externalId=` | `externalId`가 정확히 같은 직원 검색 |
| `GET /admin/employees/{employeeId}` | 직원 상세 — 직속 소속과 상위 계층 전부(지정 연결 포함), 각 줄에 실제 판정 포함 |
| `GET /admin/organizations?displayName=` | 표시명 접두사로 조직 검색 |
| `GET /admin/organizations?externalId=` | `externalId`가 정확히 같은 조직 검색 |
| `GET /admin/organizations/{orgCode}` | 조직 상세 — 지정 상위(`assignedParentOrgCode`, 없으면 `null`), 상위 계층, 직속 하위 조직, 직속 소속 직원 첫 페이지. 계층은 IdP 연결과 지정 연결을 합친다("조직 계층 지정") |
| `GET /admin/organizations/{orgCode}/members` | 조직의 직속 소속 직원 목록 (커서 페이징) |
| `GET /admin/employees/{employeeId}/history` | 직원의 변경 이력 — 최신순, `limit`(기본 20, 최대 100)·`cursor`. 아래 "변경 이력" |
| `GET /admin/organizations/{orgCode}/history` | 조직의 변경 이력 — 같은 규칙 |

검색은 `?cursor=`로 이어 읽고, `?limit=`(기본 20, 최대 100)로 페이지 크기를 조절한다.
직원 검색은 `userName`·`displayName`·`externalId` 중 **정확히 하나**를, 조직 검색은 `displayName`·`externalId` 중
**정확히 하나**를 줘야 한다. 없거나 둘 이상이면 400이다.

**조직 멤버 목록의 커서.** `GET /admin/organizations/{orgCode}/members` 의 `cursor` 는 불투명 문자열이다 — 응답의 `nextCursor` 를 그대로 다음
요청의 `?cursor=` 에 넘긴다. 직원 아이디 순으로 조직 파티션에서 한 쪽(`limit`, 기본 20)씩만 읽고, 쪽 사이에 멤버가 바뀌어도 이미 준 직원을 다시 주거나
그대로 있는 직원을 건너뛰지 않는다. `nextCursor` 는 저장소(DynamoDB)가 다음 쪽이 있을 수 있다고 알릴 때만 온다 — 마지막 쪽이 정확히 `limit` 명으로
끝나면 `items` 가 빈 쪽이 한 번 더 오고, 거기서 `nextCursor` 가 null 이다. 다른 조직·다른 검색이 발급한 커서, 형식이 깨진 커서, 이 조직의 직원
멤버 키가 아닌 값으로 고친 커서(정렬키가 DynamoDB 한도인 1024바이트를 넘는 것 포함)는 400 이다. 커서에 서명하지는 않으므로 같은 조직 안의 다른 위치로
고친 커서는 그 위치부터 읽는다. **조직 상세는 멤버 첫 쪽만 읽는다** — 조직 파티션 전체를 읽지 않으므로 멤버가 10만 명인 조직도 멤버는 쪽 크기(20명)만큼만 읽는다.
직원·조직 검색의 `cursor` 도 같다 — 다른 검색이 발급한 커서, 이번 검색어(접두사) 밖을 가리키는 커서(검색어를 바꾼 채 다시 보낸 경우 등), 이 검색의 키가 아닌 값으로 고친 커서는 400 이다.

**식별자 셋.** 직원에는 이름이 다른 세 값이 붙는다.

- `employeeId` — **불변 id**. 실제로 OpenFGA 튜플(`user:{employeeId}`)에 실리는 값이다. SCIM은 서버가 발급한 UUID, LDAP은
  `entryUUID`(AD는 `objectGUID`)이고, 이름이 바뀌어도 변하지 않는다
- `userName` — 원본 계정명. SCIM은 IdP가 보낸 `userName`, LDAP은 `user-login-attribute`(기본 `uid`)의 값을 정규화하지 않고
  그대로 싣는다
- `displayName` — 사람이 읽는 이름

직원 검색과 상세 응답에는 `externalId` 도 실린다 — LDAP 은 서버가 준 절대 DN, SCIM 은 IdP 가 보낸 값이고 없으면 null 이다. 표시명 검색은 GSI2
프로젝션에서 바로 싣는다(위 "로컬 실행"의 GSI2 모양). 조직 멤버 목록의 줄에는 없다.

조직도 같다. `orgCode`가 불변 id이고 튜플의 `group:{orgCode}`에 실린다. 조직에는 `userName`이 없고 `displayName`이 이름이다.

예를 들어 SCIM으로 `userName: "gd.hong"`, `displayName: "홍길동"`인 사용자를 만들면 서버가 `id`를 발급해 돌려준다.
`employeeId`와 튜플은 그 값이다.

```
employeeId   3f6c1d52-8a0e-4b7d-9c21-5e0f7a4d2b18     → 튜플 user:3f6c1d52-8a0e-4b7d-9c21-5e0f7a4d2b18
userName     gd.hong
displayName  홍길동
```

`/admin/employees/3f6c1d52-8a0e-4b7d-9c21-5e0f7a4d2b18`(경로에는 `employeeId`)로 상세를 조회하면 `userName`과
`displayName`을 함께 볼 수 있다.

**권한을 묻는 앱은 로그인한 사용자를 우리 id로 바꿔야 한다.** 토큰의 사용자 식별과 `employeeId`를 자동으로 잇지는 않는다.
앱이 아는 값으로 정확 조회를 한 번 해 `employeeId`를 얻는다. `directory.lookup` 범위만 가진 클라이언트(로컬 `asking-app`)로 부른다 — 이 범위는
검색·상세·이력을 열지 않는다.

- `GET /admin/employees/lookup?userName=gd.hong` — 계정명이 대소문자를 빼고 정확히 같은 직원
- `GET /admin/employees/lookup?externalId=<IdP의 사용자 id>` — 대소문자까지 정확히 같은 직원. SCIM이면 IdP가 보낸 `externalId`(Okta의 사용자 id, Entra에서
  `objectId`를 `externalId`로 매핑했다면 그 값)이고, LDAP이면 서버가 준 절대 DN이다. **LDAP은 관리 API가 보여 주는 DN을 그대로 쓴다** — 저장된
  값은 서버가 준 DN을 `LdapName`으로 다시 쓴 문자열이라, 앱이 따로 적은 표기(공백·이스케이프·대소문자)는 맞지 않을 수 있다

둘 중 정확히 하나를 준다(아니면 400). 하나면 200 이고 비활성 직원도 그대로 준다 — 앱이 `active` 를 본다. 없으면 404 `일치하는 직원이 없다`, 여럿이면 409
`<N>명이 일치한다 — externalId 로 찾는다` 이고 목록은 싣지 않는다 — LDAP 의 `userName` 은 유일하지 않을 수 있고, 직원 `externalId` 는 어느 쪽도 유일하게
지키지 않는다. 조직은 `GET /admin/organizations/lookup?externalId=` 로 `orgCode` 를 얻는다 — 404 `일치하는 조직이 없다`, 409 `<N>개가 일치한다`(SCIM 은 조직
`externalId` 를 유일하게 지키므로 LDAP 에서만 날 수 있다). SCIM 배포의 `orgCode` 는 서버가 발급한 UUID 라 `mode=wipe` 뒤에 바뀐다(`sync.id-from-external-id=true` 면 같은 `externalId` 로 다시 프로비저닝된 조직은 같은 `orgCode` 를 받는다) — 바뀌었을 수 있으면 다시 찾는다.
그다음 `Check(user:<employeeId>, member, group:<orgCode>)`로 묻는다.

요청마다 전원을 읽지 않는다 — 인덱스 한 번이다. `externalId` 는 GSI3 후보를 본 테이블에서 다시 읽고(아래 `?externalId=` 와 같다 — 방금 만든 리소스는 잠깐 404),
`userName` 은 GSI1 에서 바로 읽으므로 방금 바뀐 값(`active`·`displayName`, 계정명 변경)이 잠깐(보통 1초 미만) 늦게 보일 수 있다 — 계정명을 넘겨받은
직원이 잠깐 409 일 수 있다. app-scim 의 `GET /scim/v2/Users?filter=…` 도 찾을 수 있지만 `scim` 범위는 쓰기도 열므로 권한을 묻는 앱에는 주지 않는다.

**`?externalId=`는 정확히 일치만 찾고 한 페이지로 끝난다**(`nextCursor`는 null). 같은 `externalId`를 가진 리소스가 둘이면 줄이 여럿 온다 —
SCIM 조직의 `externalId`는 겹치면 409지만(아래 SCIM 절) 직원의 `externalId`는 겹침을 막지 않는다. 이 조회는 GSI3(`externalId`)로
후보를 찾은 뒤 본 테이블에서 다시 확인한다. GSI는 읽기가 조금 늦게 따라오므로, **방금 만든 리소스는 잠깐(보통 1초 미만) 나오지
않을 수 있다.**

**검색은 접두사만 지원한다.** `displayName=홍`은 "홍"으로 시작하는 이름을 찾을 뿐, 부분일치나
전문 검색은 지원하지 않는다(`externalId`만 정확히 일치다). 조직 id(`orgCode`) 자체의 접두사 검색도 없다 — 조직은
표시명 접두사나 `externalId`로 찾고, 정확한 id를 안다면 `/admin/organizations/{orgCode}`로 바로 조회한다.
세 검색(`userName`·직원 `displayName`·조직 `displayName`) 모두 대소문자를 가리지 않는다 — `displayName=KIM` 이 `Kim Chulsoo` 를 찾는다. 결과의 값은 저장한 그대로다.

**`shouldHaveAccess`와 `openFgaCheck`가 갈리면.** 직원 상세(`paths`)의 각 줄은
`shouldHaveAccess`(현재상태가 요구하는 값)와 `openFgaCheck`(OpenFGA에 실제로 Check해 받은
판정)를 함께 싣는다. 조직 멤버 목록의 줄에는 `shouldHaveAccess`가 없고 `active`와
`openFgaCheck`가 있다 — 직속 멤버로 이미 걸러진 목록이라 파생값이 곧 `active`다. 이 둘이
다르면 어긋난 것이다.

어긋남은 SCIM/LDAP 쓰기 경로의 동시성 결함 등으로 상태와 실제 인가 튜플이 갈린 것이다 —
이 API는 그것을 **감지**할 뿐 고치지 않는다. 대응은 배포마다 다르다.

- **app-ldap** — `POST /admin/sync/rebuild`로 재적재해 튜플을 상태와 다시 맞춘다. 다음
  `sync.cron` 주기의 전체 동기화는 이것을 고치지 못한다 — 기준선이 있으면 디렉터리를 스냅샷과만 비교하므로, 장부만 스냅샷과 갈린 줄은 델타에 잡히지 않는다
  ("기록 중" 표시가 남았거나 포인터가 없는 회차만 장부를 훑는다).
- **app-scim** — `POST /admin/sync/rebuild?mode=tuples`로 재적재한다.
  현재상태가 요구하는 튜플을 전부 쓰고 장부를 훑어 요구하지 않는 줄을 지우므로, 튜플 쪽 어긋남은 무엇이든 사라진다.
  조직도는 건드리지 않는다.

**조직도 자체가 틀렸다면 재적재로 고쳐지지 않는다.** `mode=tuples`는 "상태가 진실"이라는
전제로 돌기 때문에, 상태가 틀렸으면 틀린 채로 다시 밀 뿐이다. 그 경우는 IdP 쪽에서 다시
push하게 하거나, 최후 수단으로 `mode=wipe` 뒤 전체 재프로비저닝을 해야 한다.

`openFgaCheck`가 `null`이면 Check 호출 자체가 실패한 것이지 판정이 false라는 뜻이 아니다 —
이때도 응답은 200이고 해당 칸만 비어 있다.

**순환은 드리프트가 아니다.** 저장된 계층에 순환이 있으면 `TupleMapper`가 간선 하나를 일부러
버리므로 파생값과 실제가 갈린다. 그 줄에는 `"cycle": true`가 붙고, 카운터도
`authz_drift_detected`가 아니라 `authz_cycle_divergence`로 간다. 재적재해도 같은 간선이 또
버려지므로 재적재의 근거가 될 수 없다 — 고쳐야 할 것은 조직도 쪽의 순환이다. SCIM 이면 버려진 간선이 보류 목록에 남는다(SCIM 절의
"중첩 조직과 순환").

**검색·상세·멤버 목록·이력은 `admin.read` 범위다.** 조직도와 소속, 이름·이메일을 그대로 보여 주므로 그 범위는 운영 도구에만 준다. 권한을 묻는 앱에는
정확 조회 둘만 여는 `directory.lookup` 을 준다.

### 변경 이력(감사 로그)

직원·조직마다 "언제, 무엇 때문에, 무엇이 바뀌었나" 를 남긴다(설계 `docs/superpowers/specs/2026-10-10-audit-log-design.md`).

```json
{"items":[{"at":"2026-10-10T03:00:00.123Z",
  "cause":{"source":"SCIM","kind":"SCIM_REQUEST","id":"4bf92f3577b34da6a3ce929d0e0e4736","actor":"client:scim-idp"},
  "created":false,"deleted":false,
  "attributes":[{"name":"displayName","before":"김철수","after":"김철수2"}],
  "joined":[],"left":[],"granted":[],"revoked":[]}],
 "nextCursor":null}
```

- **한 줄은 대상 하나 × 사건 하나다.** 사건은 동기화·재적재 회차 하나, 또는 SCIM 요청 하나다.
- **원인(`cause`).**
  - `source` 는 `LDAP`·`SCIM` 이다.
  - `kind` 는 `SYNC`·`REBUILD`·`LEDGER_ALIGNMENT`(지난 회차가 장부·스냅샷을 기록하다 멈춘 뒤의 동기화. 기준선이 없어 훑어 맞춘 첫 회차는 `SYNC` 그대로다)·`SCIM_REQUEST`·
    `HIERARCHY_REQUEST`(관리 API 의 지정 요청 — `source` 는 `SCIM`) 다.
  - `id` 는 회차면 `GET /admin/sync/runs/{runId}` 의 `runId`(단건 조회, 보관 기간 안이면 찾는다), SCIM 요청·지정 요청이면 로그의 traceId 다.
  - `actor` 는 변경을 일으킨 쪽이다 — 토큰으로 온 요청(SCIM 쓰기, 지정 요청, 관리 API 로 건 회차)은 `client:<sub>`(`sub` 는 클라이언트 id), 예약 LDAP 동기화는
    `system:scheduler`, SCIM 아카이빙과 그 남은 회수 지우기는 `system:archive`. 찾지 못하면 `system:unknown` 이고 WARN 을 남긴다 — 이 칸이 생기기 전의 줄도 이 값이다.
- **조직도 변경.**
  - `created`·`deleted`.
  - 바뀐 속성(`attributes`): 직원은 `externalId`·`userName`·`displayName`·`email`·`active`·`name.*`, 조직은 `externalId`·`displayName`·`assignedParent`.
    `assignedParent` 는 운영자가 지정한 상위(`orgCode`)의 이전·이후다 — 없으면 `null`. 지정 요청이 하위 조직의 이력에 남기고, IdP 가 조직을 지워 지정 연결이 사라지면
    그 SCIM 요청이 연결마다 하위 조직의 이력에 `assignedParent` P → `null` 로 남긴다(지운 조직 자신의 지정 상위는 지운 조직의 줄에).
  - 들어간·나간 조직(`joined`·`left`).
  - 조직 줄만 멤버 들어옴·나감(`membersAdded`·`membersRemoved` — `count` 와 `items`).
- **권한 변경.** 이 대상이 user 쪽인 튜플 중 실제로 쓴 것(`granted`)과 지운 것(`revoked`)이다.
- **남기지 않는 것.**
  - 재적재·장부 맞추기가 "쓴" 튜플. 중복 무시로 써서 이미 있던 줄과 가를 수 없다. 지운 줄은 남긴다. 기준선 없는 첫 회차만 첫 적재의 부여 이력을 잃지 않으려고 쓴 줄도 남긴다(새 테이블 옆에 줄이 있던 store 면 그 줄도 부여로 남는다).
  - 아카이빙의 비교와 스냅샷. 상태를 바꾸지 않는다. 다만 남은 회수 복구가 지운 줄은 `revoked` 로 남는다(원인은 `SCIM_REQUEST`, 행위자는 `system:archive`).
- **보관.**
  - 보관 기간은 `dynamodb.audit-retention-days`(기본 30일)다. 늘리려면 `dynamodb.syncrun-retention-days` 와 함께 늘린다.
  - 테이블 TTL 이 지우므로, 기한이 막 지난 줄이 며칠 보일 수 있다.
  - 지운 직원·조직의 이력도 그동안 보인다. `wipe` 도 이력을 지우지 않는다.
  - 기록이 없는 아이디는 404 가 아니라 빈 목록이다.
- **실패한 회차·요청도 남긴다.**
  - 회차·요청이 실패하거나 멈춰도 그때까지 실제로 한 변경(쓰고 지운 튜플, 바꾼 조직도)을 그 회차·요청을 원인으로 남긴다.
  - 멈춤에는 기한(`sync.job-timeout`)·서버 종료·리스 상실, SCIM 의 503 이 든다.
  - 회차가 어떻게 끝났는지(`FAILED` 등)는 `GET /admin/sync/runs/{runId}`(그 `runId`, 보관 기간 안)에 있다.
- **빠질 수 있다.**
  - 이력은 회차·요청이 끝난 뒤, 락을 반납한 뒤에 쓴다.
  - 쓰기가 끝내 실패해도 동기화·SCIM 요청은 실패하지 않는다. 대신 셋이 남는다.
    - ERROR 로그.
    - 지표 `audit.write.failures`.
    - 회차 메시지 앞의 `감사 기록 N건 실패`.
  - 반납 뒤 이력을 쓰는 동안 회차는 RUNNING 이다(큰 회차는 시간이 든다). 그 사이 서버가 내려가면 남은 줄이 빠지고 `감사 기록 N건 실패` 도 남지 않을 수 있다. 서버 종료로 멈춘 큰 회차는 종료 대기(10초) 안에 이력을 다 쓰지 못할 수 있고, 그러면 회차 기록은 "비정상 종료로 중단" 으로 닫힌다.
  - 서버 프로세스가 회차·요청 도중에 죽으면 그때까지 모은 변경이 남지 않는다. 회차 기록은 RUNNING 으로 남았다가 다음 락 작업이 "비정상 종료로 중단" 으로 닫는다.
  - OpenFGA 가 반영하고 응답을 잃은 쓰기 묶음은 반영됐는지 몰라 남지 않는다. 직원·조직 하나의 저장이 도중에 실패해 쓰다 만 부분도 남지 않는다. 한 변경이 실패해 동시에 쓰던 다른 변경이 취소되면, 이미 반영된 그 변경도 남지 않을 수 있다.
- **SCIM 의 확인 없는 지우기.** 조직 멤버 빼기와 조직 삭제는 줄을 확인 없이 지운다. 그래서 비활성 직원처럼 원래 없던 줄도 `revoked` 에 나올 수 있다.
- **큰 조직.** 10만 명 조직이 한 회차에 통째로 바뀐 줄(초기 적재·`wipe`)은 응답 하나가 수 MB 다.
- **다음 쪽.** 쪽이 `limit` 줄로 차면 `nextCursor` 를 준다. 그래서 마지막 쪽 뒤에 빈 쪽이 하나 올 수 있다.
- **`admin.read` 범위다.** 이력에는 이전 값(이름·이메일 등)이 담긴다 — `directory.lookup` 으로는 읽지 못한다.

## LDAP

**id 는 엔트리의 불변 값이다.** 식별 속성(groupOfNames 의 `user-id-attribute`·`group-id-attribute`, DIT 의 `user-id-attribute`·
`group-id-attribute`(OU))의 기본값은 `entryUUID` 다(RFC 4530). OpenLDAP·389DS·UnboundID 가 엔트리마다 만들어 두고 이름이 바뀌어도
그대로 둔다. 이 값이 튜플의 `user:`·`group:` 뒤에 실린다.

**AD 는 `objectGUID` 로 설정한다.** `user-login-attribute` 도 `sAMAccountName` 으로 바꾼다.

```yaml
ldap:
  group-of-names:            # DIT 는 dit: — 이름이 같다
    user-id-attribute: objectGUID
    group-id-attribute: objectGUID
    user-login-attribute: sAMAccountName
```

식별 속성 이름이 `objectGUID`(대소문자 무시)면 이진 속성으로 자동으로 선언하고(JNDI `java.naming.ldap.attributes.binary` — 따로 설정하지
않는다) 16바이트를 표준 GUID 문자열로 바꾼다. 소문자이고 앞 세 묶음은 바이트 순서를 뒤집는다(리틀 엔디언). AD 도구(`Get-ADUser`)가
보여 주는 값과 같다. 16바이트가 아니면 데이터 오류다. 이진 선언과, `member` 를 이름을 대 요청할 때의 `member;range=` 동작은 임베디드 서버로 볼 수
없어 **실제 AD 에서는 확인하지 못했다.**

**이름 기반(`uid`/`cn`/`ou`/`employeeNumber`) id 도 설정으로 쓸 수 있지만 개명이 삭제+생성이다.** 이름이 바뀌면 새 id 의 직원·조직이
생기고 옛 것의 튜플은 지워진다. DIT 에서 OU 하나를 개명하면 그 아래 직원 전원의 튜플이 지워졌다가 다시 쓰이고, 큰 조직을 개명하면 지울
줄이 장부의 30% 또는 5,000줄을 넘어 삭제 가드가 그 회차를 `ABORTED` 로 멈춘다 — 그동안 디렉터리가 막았다고 명시한 계정의 회수는 먼저 반영되지만(위 "가드에 걸려도 디렉터리가 막은 계정의 회수는 먼저 반영한다"),
엔트리가 사라져서 생기는 퇴사 지우기와 새 id 의 부여는 `force=true&maxDeletes=N` 으로 넘길 때까지 보류된다. 대소문자만 바꿔도(`JKim` →
`jkim`) 새 사람이다. `entryUUID`·`objectGUID` 에서는 개명해도 같은 id 라서 이런 일이 없다(큰 조직 개명이 삭제 가드에 걸리지 않는 것을
e2e 로 확인했다).

**`userName` 은 `user-login-attribute`(기본 `uid`)의 원본 값이다.** 정규화하지 않는다 — `uid: hong gd` 는 `hong gd` 그대로다. 그 속성이
없으면 식별 값으로 대신한다. 표시명은 이렇게 채운다 — 직원은 `user-name-attribute`(기본 `displayName`) → `cn` → `userName`, 조직은
`group-name-attribute`(기본 `description`) → DN 의 첫 RDN 값(`cn`/`ou`)이다. 보통의 엔트리는 이 사슬에서 이름이 나오므로 UUID 가 표시명으로
보이지 않는다. 다만 `userName` 은 로그인 속성이 없으면 id 로 대신하므로, 로그인 속성·표시명 속성·`cn` 이 모두 없는 직원 엔트리는 UUID 가 그대로
표시명이 된다. `externalId` 는 두 전략 모두 서버가 준 절대 DN 이다.

**긴 표시명·계정명은 색인 키만 잘라 저장한다**(설계 2026-10-20 §7). 조직 표시명의 기본 속성(`group-name-attribute`)이 자유 서술인 `description` 이라 길 수 있다. 이 값을 소문자로 바꿔 색인 정렬키에 넣는데,
실제 DynamoDB 는 1024바이트를 넘는 정렬키를 거절한다. 예전에는 상태 교체가 통째로 실패해 매 회차가 `FAILED` 였고(스냅샷은 먼저 저장되므로 다음 회차도 같은 자리에서 실패했다) 관리 API 의 현재상태가
멈췄다. 이제 저장소가 현재상태를 쓸 때 색인 정렬키(GSI1SK — 직원 `userName`·조직 `displayName`, GSI2SK — 직원 `displayName`)에만 소문자 값을 UTF-8 1024바이트 이하로 코드 포인트 경계에서
잘라 넣는다(`Keys.indexKeyForWrite`). 원래 값은 속성에 그대로 있다. 읽기는 바뀌지 않는다 — 한도를 넘는 조회 키는 DynamoDB 를 부르지 않고 없음이라 긴 값은 이름으로 정확히 찾히지 않을 뿐,
목록·정렬·짧은 접두어 검색에는 나온다. SCIM 은 같은 한도를 넘는 값을 core 가 먼저 400 으로 거절하므로 이 자름은 LDAP 값에만 일어난다. `externalId`(LDAP 은 DN)는 GSI3 의 파티션키라
자르지 않는다 — DN 이 1024바이트를 넘으면 그 엔트리는 건너뛴다(아래 "일부 엔트리는 건너뛰고").

**어떤 엔트리를 직원·조직으로 읽을지는 필터로 정한다.** 필터 전체(RFC 4515)를 설정 하나로 받아 그대로 서버에 보낸다 — 우리가 해석하지 않는다.

| 설정 | 기본값 |
|---|---|
| `ldap.group-of-names.user-filter` | `(objectClass=inetOrgPerson)` |
| `ldap.group-of-names.group-filter` | `(objectClass=groupOfNames)` |
| `ldap.dit.org-unit-filter` | `(objectClass=organizationalUnit)` |
| `ldap.dit.user-filter` | `(objectClass=inetOrgPerson)` |

AD 는 사람을 `(&(objectCategory=person)(objectClass=user))`, 그룹을 `(objectClass=group)` 으로 바꾼다. DIT 에서 `CN=Users` 같은 기본
컨테이너(OU 가 아니다)도 조직으로 읽으려면 조직 필터를 `(|(objectClass=organizationalUnit)(&(objectClass=container)(cn=Users)))` 로 둔다.
맨 `(objectClass=container)` 를 더하면 `root-dn` 이 도메인 루트일 때 `CN=System`·GPO 같은 시스템 컨테이너까지 조직이 된다 — 읽을 컨테이너를 이름으로 고른다.

```yaml
ldap:
  group-of-names:            # DIT 는 dit: — user-filter 가 같은 이름이고, 그룹 대신 org-unit-filter 가 있다
    user-filter: "(&(objectCategory=person)(objectClass=user))"
    group-filter: "(objectClass=group)"
```

**`(objectClass=user)` 만 쓰면 컴퓨터 계정이 직원이 된다.** AD 에서 `computer` 는 `user` 의 하위 클래스라 서버 계정(gMSA 포함)이 모두 걸린다.
사람만 고르려면 `objectCategory=person` 을 함께 건다. 임베디드 서버는 `objectCategory` 의 값을 글자 그대로 비교하는데 실제 AD 는 클래스 이름을 스키마
DN 으로 풀어 비교하므로, 이 필터는 **실제 AD 에서는 확인하지 못했다.**

옛 `user-object-class`·`group-object-class`·`org-unit-object-class` 설정은 없어졌고 받아 주지 않는다. Spring 은 모르는 설정 이름을 조용히 무시하므로,
옛 이름이 설정에 남아 있으면 오류 없이 기본 필터가 쓰여 읽으려던 엔트리를 읽지 못한다. 문법이 틀린 필터(괄호 짝이 안 맞는 등)는 JNDI 가 서버에 보내기 전에
거절하고, 다시 읽어도 같으므로 재시도하지 않는다.

**AD 의 기본 그룹 소속도 더한다(groupOfNames).** AD 는 사용자의 기본 그룹(대개 Domain Users)을 그 그룹의 `member` 에 적지 않고 사용자의
`primaryGroupID`(그룹의 RID)로만 표현한다(MS-ADA3). 그래서 관리자가 어떤 그룹을 사용자의 기본 그룹으로 바꾸면 `member` 만 보는 동기화가 그 조직 권한을
지운다. 직원 검색이 `primaryGroupID` 를, 그룹 검색이 `objectSid` 를 함께 요청하고, 그룹 SID 의 마지막 하위 권한(RID, MS-DTYP §2.4.2.2)이 직원의
`primaryGroupID` 와 같으면 그 직원을 그 조직의 멤버로 더한다. 설정은 없고 늘 켜져 있다 — `objectSid` 는 설정과 상관없이 늘 이진 속성으로 선언한다(`objectGUID` 는 식별 속성 설정이 그 이름을 쓸 때만 선언한다).
두 속성이 없는 디렉터리(OpenLDAP)에서는 아무 일도 없다.

- **직원과 그룹은 한 도메인 안에서 검색해야 한다.** RID 는 한 도메인 안에서만 유일하고 우리는 RID 만 맞춘다(도메인 SID 는 보지 않는다). 글로벌 카탈로그(포트
  3268)는 여러 도메인의 엔트리를 referral 없이 한꺼번에 돌려주므로 다른 도메인의 같은 RID 가 맞아 버린다 — 도메인 컨트롤러의 LDAP 포트(389/636)에, 그 도메인 안의
  검색 베이스로 읽는다. 같은 RID 의 그룹이 둘이면 데이터 오류로 멈추지만, 다른 도메인의 직원이 이 도메인 그룹의 RID 를 가리키는 것은 막지 못한다.
- 기본 그룹이 그룹 검색 범위 안에 있으면 **전원이 그 조직의 멤버가 된다.** Domain Users 를 읽는 범위에 두면 모든 직원이 그 조직과 그 상위의 구성원이다 — AD 가
  말하는 소속과 같다. 원치 않으면 그 그룹을 `group-search-base`·`group-filter` 밖에 둔다. 읽지 않은 그룹을 가리키는 `primaryGroupID` 는 아무 소속도 더하지 않는다.
- `primaryGroupID` 가 정수가 아니거나, `objectSid` 가 SID 형식이 아니거나, 같은 RID 의 그룹이 둘이면 데이터 오류다(아래 재시도 없는 실패). 식별 속성이 없는 엔트리는 다른 값을 읽지
  않는다. id 가 겹쳐 건너뛰는 엔트리는 값을 이미 읽은 뒤에 가려내므로, 그 엔트리의 `primaryGroupID`·`objectSid` 가 표준 밖이어도 읽기가 실패한다.
- DIT 에는 없다 — DIT 의 소속은 부모 OU 로 정한다.
- 이진 선언과 RID 해석은 임베디드 서버에 합성한 SID 로만 보았다 — **실제 AD 에서는 확인하지 못했다.**

**검색은 쓰는 속성만 이름을 대 요청한다.** 운영 속성인 `entryUUID` 는 이름을 대야 오기도 하고, AD 사용자 하나에는 `memberOf`·
`proxyAddresses`·`thumbnailPhoto` 등이 10~20KB 붙어 10만 명이면 한 회차에 1~2GB 였다(추정). 요청하는 속성은 직원의 식별·로그인·표시명·메일
속성과 `cn`, 계정 상태(`userAccountControl`·`accountExpires`·`pwdAccountLockedTime`), 이름 속성, 그룹의 식별·이름·멤버 속성, OU 의 식별·이름 속성이다.
groupOfNames 는 직원 검색에 `primaryGroupID` 를, 그룹 검색에 `objectSid` 를 더한다. DIT 전략도 엔트리
원본이 아니라 필요한 값만 담은 작은 레코드를 들고 간다. 줄어든 양은 추정이다 — 임베디드 서버는 속성이 몇 개뿐이라 AD 크기를 재지 못한다.

**디렉터리가 막은 계정은 비활성으로 읽는다.** AD 속성 둘과 OpenLDAP ppolicy 속성 하나, 다음 셋 중 하나라도 해당하면 그 직원은 `active=false` 다 — 소속은
남고 권한 튜플만 사라진다(SCIM 의 비활성과 같다). 다시 풀면 다음 동기화에서 권한이 돌아온다.

| 속성 | 막힘 |
|---|---|
| `userAccountControl` | 비활성화 비트(`0x2`)가 켜짐. 여러 플래그가 더해진 값(`66050` 등)도 비트로 본다 |
| `accountExpires` | 동기화 시각 이전이거나 **같은 시각**. `0` 과 `9223372036854775807` 은 "만료 없음" 이다 |
| `pwdAccountLockedTime` (ppolicy) | `000001010000Z` — 관리자만 풀 수 있는 영구 잠금. 다른 값은 잠긴 시각(일시 잠금)이라 **활성**이다 |

- 속성이 없는 디렉터리에서는 전원 활성이다 — AD 의 둘은 OpenLDAP 에, ppolicy 는 AD 에 없다.
- AD 두 속성의 값이 정수가 아니면(공백이 섞여도) 그 회차는 실패하고, 오류에 그 엔트리의 DN 이 실린다.
- 동기화 계정이 세 속성을 읽을 수 있어야 한다 — 못 읽으면 막힌 계정이 활성으로 읽힌다. 한꺼번에 많이 그렇게 읽히면 재활성 가드가 보류한다(위 "재활성 가드는 …"). `pwdAccountLockedTime` 은 운영 속성이라 이름을 대 요청한다.
- ppolicy 는 표준 영구 잠금 값만 본다. `pwdLockoutDuration: 0` 정책 아래의 다른 값(사실상 영구)은 정책 엔트리를 읽어야 알 수 있어 일시 잠금(활성)으로 읽는다.
- 막힌 직후부터 다음 동기화까지는 권한이 남는다. LDAP은 주기 동기화다 — 한 사람은 `POST /admin/sync/revocations` 로 앞당긴다(위 "퇴사 처리").

**회수 목표는 "다음 정각 + 회차 시간"이다.** `sync.cron` 기본값이 매시 정각(`0 0 * * * *`)이라, 디렉터리가 막은 계정은 다음 정각 동기화가 읽고 그 회차의 OpenFGA 쓰기가 끝날 때
권한이 사라진다(설계 2026-10-20 §8). 더 빨리 필요하면 한 사람은 디렉터리에서 막은 뒤 `POST /admin/sync/revocations`(위 "퇴사 처리 — 한 사람 즉시 회수"), 여럿이면 `POST /admin/sync/full` 이 비상 경로다. 증분 읽기는 없다. 주기를 바꾸려면 `sync.cron` 을 덮어쓴다(`-` 는 끈다).

**매시 한 번의 비용은 회차의 모양에 따라 다르다.** 변경이 없어도 "디렉터리 전체 읽기"만 드는 것이 아니다. **10만 명 전체 읽기는 실제 OpenLDAP 에서 노트북·루프백으로 어댑터를 거쳐 약 2~3초 걸렸다**([온보딩 13 — 5.1](docs/onboarding/13-한계와-알려진-문제.md#51-10만-명-ldap-전체-읽기-시간)). 실제 AD 나 네트워크를 건넌 읽기와 한 회차 전체 시간은 재지 않았고, 아래는 코드를 읽어 센 것이다.

- **변경 없는 회차.** OpenFGA 를 부르지 않고 상태·스냅샷 쓰기도 0번이다(실행 이력과 락 쓰기만 남는다). 읽기는 디렉터리 전체, 직전 스냅샷(10만 명 규모에서 압축본 약 6MB·묶음 18개),
  현재상태 교체가 비교하려고 읽는 모든 직원·조직의 META(GSI1 의 고정 파티션 둘), 조직마다 멤버 Query 한 번이다.
- **변경 있는 회차.** 위에 더해 바뀐 줄의 OpenFGA 쓰기·지우기와 바뀐 직원·조직의 상태 쓰기가 들고, **스냅샷 한 벌을 통째로 새로 저장한다** — 한 줄만 바뀌어도 같은 크기(약 6MB·묶음 18개)다.
  스냅샷 보관 7일(`dynamodb.snapshot-retention-days`)에 매시 변경이 있으면 최대 약 168벌, 약 1GB 가 쌓인다.
- **삭제 가드가 통째로 막고 있는 동안.** 기준선 없는 첫 회차나 "기록 중" 표시가 남은 회차가 가드에 통째로 막히면 스냅샷이 남지 않아 다음 회차도 같은 훑어 맞추기 길을 탄다. 그 회차마다 있어야 할 줄
  전체를 다시 쓰고(10만 명 규모 약 1,100 묶음) 장부를 처음부터 훑는다. 사람이 `force=true&maxDeletes=N` 으로 넘기기 전까지 매시 반복이다 — 하루 한 번이던 때의 24배다. 기준선이 있는 비교 경로에서 막히면 쓰기 없이
  첫 항목만큼 든다.

**읽기 재시도 창은 설정 셋이다.** 일시 실패는 `ldap.max-retries`(기본 5번)만큼, 첫 대기 `ldap.retry-min-backoff`(기본 10초)에서 두 배씩 늘려 `ldap.retry-max-backoff`(기본 2분)에서
멈추며 처음부터 다시 읽는다. 대기만 합쳐 약 2~6분이라(10·20·40·80·120초에 Reactor 기본 지터 ±50% 가 붙어 140~345초 사이로 달라지고 평균은 약 4분) 도메인 컨트롤러 재부팅을 버틴다 — 시도마다 응답 대기(`ldap.read-timeout`)가 더해져도 작업 기한(`sync.job-timeout` 30분) 안이다.
이전에는 3번·약 40초 안이라 재부팅을 버티지 못하고 그 회차가 FAILED 였다. 재시도를 타는 시험은 `application-test.yml` 에서 이 둘을 밀리초로 줄인다.

**마지막 성공 시각을 게이지로 낸다.** `sync.last.success`(Micrometer 이름. Prometheus 이름 `sync_last_success{source="LDAP"}`)는 디렉터리 그림을 받아들여 반영까지 마친 마지막 LDAP 회차가
끝난 시각(epoch 초)이다. 회차의 종류는 동기화·장부 맞추기·재적재이고, 끝난 상태가 `SUCCEEDED` 나 `PARTIAL` 이어야 센다. `PARTIAL` 을 넣는 까닭: 영구히 거절되는 줄 하나가 있으면 매 회차가
`PARTIAL` 이지만 회수는 계속 나가는데, 그것을 멈춤으로 울리면 경보가 늘 울린다. `ABORTED`(삭제 가드·재활성 가드가 걸린 회차, 일부 반영 포함)와 `FAILED` 는 세지 않는다 — 그 동안이 경보가 울려야 하는
때다. 재활성 가드의 보류가 이어지는 동안도 그 회차들이 `ABORTED` 라 이 값이 멈춘다 — 속성을 못 읽는 동안은 새로 막힌 계정도 활성으로 읽혀 회수 신호가 끊긴 것이므로 이 경보가 울리는 것이 사정과 맞다(재활성 가드 전용 지표는 없다 — `sync.guard.aborted` 가 두 원인으로 오르고 원인은 실행 기록의 `guardHold`·`reactivationHold` 가 가른다). 값은 실행 이력(DynamoDB)에서 읽어 어느 인스턴스를 보든·재시작을 넘어서도 같고, 1분마다 갱신한다. **성공한 회차가 이력에 없거나(처음 뜬 직후, 보관 기간 `dynamodb.syncrun-retention-days`
를 지났을 때) 이력을 읽지 못하면 NaN 이다** — 지난 값을 쥐고 있으면 이력이 끊긴 동안 "방금 성공"으로 보이기 때문이다.

```promql
# 마지막 성공이 2.5시간보다 낡았다 — 매시 정각 주기라 한 번 거른 것은 넘기고 두 번 연달아 거르면 울린다(경보 규칙의 for: 5m)
# 모든 인스턴스가 같은 값을 내므로 max 로 하나로 모은다
time() - max(sync_last_success{source="LDAP"}) > 2.5 * 3600

# 값이 없다(NaN 이거나 계열이 사라짐) — 90분 넘게 이어질 때 울린다(경보 규칙의 for: 90m)
absent(max(sync_last_success{source="LDAP"}) > 0)
```

임계가 2시간이 아니라 2.5시간인 까닭: 한 번 거른 뒤의 성공 회차는 앞 성공보다 늦게 끝날 수 있다(변경이 있는 회차, LDAP 재시도 최대 약 6분, 작업 기한 `sync.job-timeout` 30분). 2시간에 `for: 5m` 이면 이 폭 때문에
거른 회차가 하나뿐이어도 울릴 수 있다 — 2.5시간은 작업 기한까지 늦어진 한 회차를 넘긴다. NaN 과의 비교는 늘 거짓이라 첫 식은 값이 없을 때 조용해진다 — 둘째 식이 그 빈자리를 막는다(`> 0` 이 NaN 을 걸러
벡터가 비면 `absent` 가 1 이 된다). `for` 는 새로 뜬 인스턴스가 첫 정각 동기화를 치르기 전에 울리지 않을 만큼 길게 둔다.

**일부 엔트리는 건너뛰고, 아무도 남지 않으면 실패한다.** 엔트리 하나 때문에 10만 명 회차가 멈추지 않는다. 다음은 건너뛰거나 따로 세고, 회차마다 검색별로 건수와
예시 DN(다섯 개까지)을 **경고 한 줄**로 남긴다 — 엔트리마다 한 줄을 남기지 않는다.

- 식별 속성이 없거나 비어 있는 엔트리(직원·그룹·OU) — 건너뛴다. 사번처럼 일부 엔트리에만 있는 속성을 id 로 쓰면 생긴다.
- 정규화한 id 가 직원 500·조직 250바이트, 절대 DN 이 1024바이트를 넘는 엔트리 — 건너뛴다(id 는 쓰면 OpenFGA `user`·`object` 칸과 DynamoDB 키가 거절하는 값이고, DN 은 SCIM 이 `externalId` 에 거는 것과 같은 1024바이트 한도를 쓴다 — 한 값에 한 한도). 정규화한 직후에 재고, 나머지 속성(계정 상태, `primaryGroupID`·`objectSid`, `member`)은 읽지 않는다.
- 정규화 뒤 같은 id — 먼저 읽은 쪽을 두고 나머지를 건너뛴다. 식별 속성이 없는 엔트리는 다른 값을 읽지 않지만, 건너뛰는 쪽의 값은 이미 읽은 뒤라 그 엔트리의 계정 상태(groupOfNames 는 `primaryGroupID`·`objectSid` 도)가 표준 밖이면 읽기가 실패한다.
- DIT 에서 부모 조직을 찾지 못한 직원 — 직원으로는 적재하되 소속이 없다.
- groupOfNames 에서 그룹의 `member` 값이 읽은 직원도 조직도 아닌 것(컴퓨터·연락처, 위에서 건너뛴 엔트리를 가리키는 값) — 값마다가 아니라 요약 한 줄이다. 이것으로는 멈추지 않는다.

**실패는 아무도 남지 않을 때뿐이다**(데이터 오류 — 재시도 없음, `force` 로도 넘기지 못한다).

- 직원 검색이 엔트리를 받았는데 건너뛰고 나니 남은 직원이 0명, 그룹(OU) 검색이 엔트리를 받았는데 남은 조직이 0개.
- **그림에 사람 소속이 하나도 없다**(두 전략 공통) — 조직의 직원 멤버 가운데 읽은 직원을 가리키는 것이 0이다. 검색이 0건이어도 걸린다. RFC 4511 에서 0건
  검색은 오류가 아니라 성공이라(베이스·필터가 틀려도, 읽을 권한이 없어도 0건과 성공 코드가 온다) 표준 신호로는 가를 수 없고, 그 그림을 받으면 장부의 모든 사람이
  "디렉터리에서 사라진" 것이 되기 때문이다. 오류에 직원 수·조직 수와 비어 있는 쪽의 단서가 실린다. DIT 에서 부모 조직을 가진 직원이 0명인 것도 여기 든다 —
  `root-dn` 아래 컨테이너가 OU 가 아닌 경우(AD 의 `CN=Users`)이고, `org-unit-filter` 에 그 컨테이너를 더해 답한다(위 권장값).

일부만 빠지는 경우는 막지 않는다 — 이미 적재된 장부가 있으면 삭제 가드(30% 또는 5,000줄)가 큰 빠짐을 막고, 첫 적재에서는 경고 한 줄과 지표가 신호다.

건너뛴 수는 카운터 `sync.entries.skipped`(Prometheus `sync_entries_skipped_total{search,reason}`)로도 나온다. `search` 는 `user`·`group`·`member`, `reason` 은 `missing_id`·`duplicate_id`·`over_limit`·`parent_not_found`·`unmatched_member` 다.
경고에 N건이면 이 카운터가 N 오른다(읽기마다 센다 — 재시도·재적재도 센다). 일어날 수 있는 여덟 계열을 기동 때 0 으로 만들어 두므로 `increase()` 가 첫 빠짐을 놓치지 않는다. 경보 예:

```promql
# 직원·조직이 회차에서 빠졌다 — 그 사람(조직)의 권한이 지금 없다. 매시 되풀이되므로 고칠 때까지 울린다
sum(increase(sync_entries_skipped_total{reason=~"missing_id|duplicate_id|over_limit"}[2h])) > 0

# 소속 없이 적재된 직원(DIT) — 조직 권한이 없다
sum(increase(sync_entries_skipped_total{reason="parent_not_found"}[2h])) > 0
```

`unmatched_member` 는 AD 에서 그룹에 컴퓨터·연락처가 들어 있으면 늘 0 이 아니라서 위 예에서 뺐다. 평소 수를 본 뒤 그보다 크게 늘 때 거는 것이 맞다.
영구히 빠지는 엔트리(식별 속성이 없는 서비스 계정 등)가 있는 배포는 첫 식이 늘 울린다 — 그런 엔트리는 직원 검색 필터에서 빼는 것이 맞다.

**다시 읽어도 결과가 같은 실패는 재시도하지 않는다.** 데이터나 설정을 고쳐야 하는 문제라 곧바로 실패로 기록된다.

- 데이터·설정 오류 — 정수가 아닌 계정 상태 값이나 `primaryGroupID`, 16바이트가 아닌 `objectGUID`, SID 형식이 아닌 `objectSid`, 같은 RID 의 그룹 둘, 해석할 수 없는 DN,
  멤버가 하나도 대조되지 않는 설정, 아무도 남지 않는 읽기·사람 소속이 없는 그림(위).
- 요청 자체가 틀렸다는 LDAP 결과 코드(RFC 4511) — 49 인증 실패(비밀번호 오류·잠긴 서비스 계정), 50 권한 없음, 32 없는 이름(검색 베이스 오타), 34 DN 문법,
  4 크기 한도 — 와 서버에 보내기 전에 거절된 필터 문법.

그 밖은 — 모르는 종류까지 — 연결 끊김, 서버 busy·unavailable, 응답 시간 초과 같은 일시적 실패로 보고 설정한 횟수(`ldap.max-retries`)만큼 다시 읽는다.

**referral 은 따라가지 않되 경고한다.** 검색 범위가 자식 도메인이나 위임된 서브트리를 걸치면 서버가 그 부분을 검색 결과 참조(referral, RFC 4511 §4.5.3)로 돌려준다.
따라가지 않는다 — 다른 DC 의 주소·자격 증명·DNS 가 필요하고, AD 도메인 루트에서는 DNS 파티션 같은 엉뚱한 영역까지 읽는다. 대신 조용히 넘기지 않는다 — 검색마다 경고 한 줄
(검색 베이스, 필터, JNDI 가 준 메시지)을 남기고, 그때까지 받은 엔트리와 다음 페이지는 그대로 읽는다. 엔트리를 받은 검색은 실패로 만들지 않는다 — AD 에서 도메인 루트를 검색 베이스로 쓰면
참조가 늘 온다. **참조를 만났는데 엔트리를 하나도 받지 못한 검색은 실패한다**(데이터 오류, 재시도 없음) — 검색 베이스 자체가 참조, 대개 이 DC 의 이름 공간 밖(다른 도메인)을
가리킨다. 오류에 검색 베이스·필터·JNDI 메시지가 실린다. 빈 결과로 읽으면 전원이 빠진 회차가 되기 때문이다. 이 경고가 보이면 그 부분의 직원은 이번 회차에 없는 것과 같다 — 검색 베이스를 한 도메인 안, 위임되지 않은 서브트리로 좁힌다. 큰 빠짐은 이미 적재된 장부가 있을 때 삭제 가드가
막는다. 임베디드 서버로는 검색 요청 단계에서 참조를 끼워 시험했고, **실제 AD 에서는 확인하지 못했다.**

**헬스 프로브는 인증이 실패한 뒤 30분 동안 바인드하지 않는다.** `GET /actuator/health` 의 LDAP 항목은 바인드로 확인한다. 비밀번호가 틀린 채 프로브가 몇 초마다 바인드하면
AD 의 잠금 기준(관찰 창 15~30분 안에 여러 번 실패)에 닿아 서비스 계정이 잠기고 동기화까지 멈춘다. 그래서 인증 실패를 받으면 30분 동안은 바인드하지 않고 기억한 오류로 DOWN 을
답하며, 30분이 지나면 한 번 다시 바인드한다 — 비밀번호를 고쳤으면 재시작 없이 UP 으로 돌아온다. 인증이 아닌 실패(연결 끊김 등)는 매번 다시 확인한다. 30분은 상수다.
쉬는 것은 프로브뿐이다 — 정기 동기화와 수동 동기화는 그때마다 한 번 바인드한다. 프로브는 `ldap.urls` 목록 하나로 한 번 바인드한다 — 주소마다 따로 바인드하지 않는다
(그러면 틀린 비밀번호가 DC 수만큼 쌓인다). 바인드는 한 번에 하나다 — 진행 중인 바인드가 있으면 새로 바인드하지 않고, 그 사이에 온 프로브는 그 바인드를 기다린다. 프로브의
상한(2초)은 기다림만 끝내고 바인드를 끊지 않으므로, 상한 뒤에 온 인증 실패도 30분 쉼을 건다. 2초보다 오래 걸린 바인드는 다음 주소에 붙었어도 DOWN 이다 — 앞 주소가 답하지
않는다는 신호다.

**OpenFGA 에 쓰는 순서.** 조직을 옮기는 직원과 하위 조직의 상위 변경은 LDAP 동기화에서도 생긴다. 두 앱이 같은 어댑터를 쓰므로 쓰기는 세 단계(조직의 상위 연결 지우기 → 직원 줄 → 조직의 상위 연결 쓰기)로 나가며,
규칙과 한계는 아래 SCIM 절 "app-scim 여러 대 띄우기(동시성 제어)" 의 "쓰기는 세 단계로 나가고 단계는 겹치지 않는다" 에 있다. 세 단계의 보장은 쓰기 한 번(`apply`) 안의
것이다 — 재적재와, 기록 전에 멈춘 뒤·기준선이 없는 첫 회차의 동기화는 있어야 할 줄을 먼저 다 쓰고 나서 장부의 나머지를 지우므로(위 "재적재는 장부를 버리지 않는다"), 그 사이에는 조직을 옮기는
직원이 옛 조직과 새 조직의 권한을 함께 갖는다. 인가 공백을 두지 않으려고 고른 틈이다.

**연결·응답에 타임아웃이 있다.** `ldap.connect-timeout`(기본 10초)과 `ldap.read-timeout`(기본 150초)이다. **인증(bind) 응답
대기는 connect-timeout 이 끊는다** — bindDn 을 쓰는 컨텍스트 생성은 곧 동기 bind 라, JNDI LDAP provider 가 그 응답을
read-timeout 이 아니라 connect-timeout 으로 재기 때문이다. **인증 이후 응답(예: 페이징 중 다음 페이지) 대기는 read-timeout
이 끊는다.** 어느 쪽이든 죽은 연결에 물리면 타임아웃으로 실패하고, 일시 장애로 보고 `ldap.max-retries` 만큼 처음부터 다시
읽는다 — 그래도 안 되면 그 회차는 FAILED 이고 다음 회차는 정상으로 돈다. 읽기 기본값은 AD 가 검색 하나에 허용하는 최대 시간
(120초, `MaxQueryDuration`)보다 길게 잡았다. 한 페이지 응답이 이보다 오래 걸리는 디렉터리라면 늘린다.

**페이징 응답 컨트롤이 없으면 회차를 멈춘다.** 페이징(`ldap.page-size`, 기본 500)은 paged results 컨트롤(RFC 2696)을 critical 로 보낸다. 표준을 지키는
서버는 응답에 컨트롤을 붙이거나 오류로 답한다(RFC 4511 §4.1.11). 컨트롤 없이 답하는 서버·프록시를 만나면 받은 목록이 전부인지 알 수 없으므로 그 회차는
재시도 없이 FAILED(데이터 오류)다 — 전에는 같은 요청을 작업 기한까지 끝없이 되풀이하며 같은 엔트리를 쌓았다. 그런 서버라면 `ldap.page-size=0` 으로 페이징을 끈다.

**이름은 표준 속성에서 읽는다** — `givenName`→이름, `sn`→성, `generationQualifier`→접미(Jr. 등), AD 의 `middleName`→중간
이름. 속성이 없으면 빈칸이다. admin 직원 상세(`GET /admin/employees/{employeeId}`)의 `name` 에 나온다.

## SCIM

SCIM은 push 모델이라 LDAP처럼 전체를 읽어 diff하지 않는다. IdP가 보내는 요청은 항상 리소스
하나의 변경이므로, 그 **영향 범위만 담은 최소 스냅샷**을 변경 전후로 각각 만들어 튜플로 바꾼 뒤
그 둘을 diff한다.

지원 엔드포인트:

| 리소스 | POST | GET (단건) | GET (목록·필터) | PUT | PATCH | DELETE |
|---|---|---|---|---|---|---|
| `/scim/v2/Users` | O | O | O | O | O | O |
| `/scim/v2/Groups` | O | O | O | O | O | O |
| `/scim/v2/ServiceProviderConfig` | - | O | - | - | - | - |
| `/scim/v2/Schemas` | - | - | O (목록만, filter 403) | - | - | - |
| `/scim/v2/Schemas/{URN}` | - | O | - | - | - | - |
| `/scim/v2/ResourceTypes` | - | - | O (목록만, filter 403) | - | - | - |
| `/scim/v2/ResourceTypes/{이름}` | - | O | - | - | - | - |

`/Schemas`·`/ResourceTypes` 는 RFC 7644 §4 의 발견 엔드포인트다. 목록은 ListResponse 이고, 단건의 URN·이름은 대소문자를 가리지 않으며 모르면 404 다.
`filter` 를 붙이면 403 이고 GET 외의 메서드는 405 다. 스키마에는 응답이 실제로 저장하고 돌려주는 속성만 싣는다.
발견 엔드포인트도 `scim` 범위 토큰이 있어야 한다 — RFC 7644 §2 는 익명을 허용해도 된다고 할 뿐이고, IdP 는 같은 토큰으로 발견도 부른다.
`ServiceProviderConfig` 의 `authenticationSchemes` 는 `oauthbearertoken` 하나다(RFC 7643 §5).

목록·필터 조회(RFC 7644 §3.4.2)와, 같은 조회를 본문으로 보내는 `POST /scim/v2/Users/.search`·`/Groups/.search` 를
지원한다. 같은 경로의 GET(`GET /scim/v2/Users/.search`)은 아이디가 `.search` 인 단건 조회로 읽혀 405 가 아니라 404 다.

| | 지원 범위 |
|---|---|
| `filter` | `eq` 와 `and` 만. 직원은 `id`·`userName`·`externalId`, 조직은 `id`·`displayName`·`externalId` 중 하나의 `eq` 가 있어야 한다(`and` 뒤에는 직원 `displayName`·`active` 도 온다). 그 밖은 400 `invalidFilter` — 문구에 싣는 입력 조각은 각각 앞 100자에 `…` 를 붙여 자른다 |
| 대소문자 | `userName`·조직 `displayName`·직원 `displayName`(`and` 뒤) 은 가리지 않는다(RFC 7643 `caseExact=false`) — `Kim` 이 있으면 `kim` 생성은 409 다. `id`·`externalId` 는 가린다 |
| `startIndex`·`count` | `count` 기본값·상한 100 |
| `sortBy`·`sortOrder` | 직원 `userName`, 조직 `displayName` 만 |
| `attributes`·`excludedAttributes` | 리소스를 돌려주는 모든 응답. 조직에서 `members` 를 빼면 멤버를 읽지 않는다 |

**`userName`·조직 `externalId` 의 유일성은 표지판 줄로 지킨다.** 쓰기 락 안에서, OpenFGA 쓰기 전에 그 값의 표지판을 조건부로 차지한다. 그래서 응답을
잃은 POST 를 IdP 가 곧바로 다시 보내도 409 다 — 최종 일관성 GSI 를 보지 않는다.
다른 쓰기가 차지하고 아직 저장하지 않은 값은 503(Retry-After 2초)이다 — 락을 일찍 반납했거나(리스 확인 실패 등) 표지판 놓기가 실패해 새 표지판이 남은 경우에, 그 표지판이 30초(`dynamodb.lock-ttl`)가 될 때까지다. 같은 직원·조직의 PUT·PATCH·DELETE 재시도는 곧바로 통과하고, POST 재시도는 새 아이디라 기다린다. 다른 서버가 멈췄다가 리스 만료 뒤 늦게 커밋하는 좁은 틈은 막지 못한다(쓰기 락의 커밋 틈과 같다).
값이 1024바이트를 넘으면 400 `invalidValue` 다.

**값의 한도.** 클라이언트가 보낸 값이 DynamoDB 키가 되는 자리는 길이를 본다(UTF-8 바이트). `userName`·`displayName`(직원·조직)은 소문자로 만든 뒤 1024바이트,
`externalId` 는 값 그대로 1024바이트, 조직에 넣는 멤버 아이디는 500바이트(OpenFGA 튜플 `user` 칸이 512바이트다)이고, 넘으면 400 `invalidValue` 다. 표지판을 차지하기도 OpenFGA 를 쓰기도 전에
거절하므로 요청은 아무것도 남기지 않는다. 빼는 멤버는 보지 않는다 — 없는 값을 빼는 PATCH 는 204 다. DynamoDB 키 한도(파티션키 2048·정렬키 1024바이트, 접두어 포함)를 넘는
경로 아이디·필터 값으로 찾으면 DynamoDB 를 부르지 않고 없음이다 — 404 이거나 빈 목록(`totalResults` 0)이고, 관리 API 도 같다. LDAP 에서 온 식별 값·DN 은 길이가 한도를 넘으면 그 엔트리를 건너뛰고, 표시명·계정명은 막지 않는다(LDAP 절 "긴 표시명·계정명은 색인 키만 잘라 저장한다"). 설계:
`docs/superpowers/specs/2026-10-17-scim-standard-rest-design.md`.

필터 없는 목록은 IdP 가 페이지를 순서대로 부른다는 점을 이용해, 다음 페이지를 이어 읽을 위치를 DynamoDB 에 15분
동안 책갈피로 둔다 — 직원이 10만 명이어도 페이지마다 100건만 읽는다. `totalResults` 는 가져오기 첫 페이지에서 센
값이다. 서버 루트 조회(`GET /scim/v2?filter=`)는 501 이다. 설계: `docs/superpowers/specs/2026-09-25-scim-list-filter-design.md`.

**멤버를 싣는 조직 응답은 흘려 쓴다.** `members` 가 응답에 남는 조직 응답 — `GET /Groups/{id}`, `GET /Groups`·`POST /Groups/.search` 의 목록,
POST·PUT 의 응답, `attributes` 를 붙인 PATCH 의 응답 — 은 본문을 `Content-Length` 없이 청크로 보낸다. 멤버를 DynamoDB 에서 한 쪽씩 읽는 대로
JSON 으로 써 내보내고 메모리에 모으지 않으므로, 10만 명 조직 하나가 힙을 조직 크기만큼 차지하지 않는다. 클라이언트가 덜 받으면 많아야 DynamoDB 한 쪽 앞서 읽고 멈춘다.
읽는 양은 그대로 조직 전체다 — 멤버 전체를 달라는 요청이기 때문이다. Okta 가 그룹을 연결·푸시할 때 보내는 파라미터 없는 `GET /Groups/{id}` 와
`excludedAttributes` 없는 `filter=displayName eq` 가 이 길이다. `excludedAttributes=members`(Entra 는 늘 붙인다)나 `members` 를 뺀 `attributes`
를 붙이면 멤버 줄을 읽지 않고 이름표만 한 번에 보낸다. JSON 값은 예전과 같고 필드 순서만 다르다 — `members` 가 맨 뒤이고, 목록은 `itemsPerPage`
가 맨 끝이다(실제로 쓴 조직 수 — 목록을 만든 뒤 지워진 조직은 건너뛴다). 멤버는 하위 조직이 먼저, 그다음 직원이고 각각 아이디 순이다. 조직 헤더를
먼저 읽으므로 없는 조직의 404 와 이 단계의 저장소 장애(503)는 첫 바이트 전에 나간다. **첫 바이트가 나간 뒤 저장소가 실패하면 상태 코드를 바꿀 수 없어 연결이
끊긴다** — 닫는 괄호를 쓰지 않으므로 완결된 200 JSON 은 나가지 않고, IdP 에는 네트워크 오류로 보인다. 설계: `docs/superpowers/specs/2026-10-06-read-paths-design.md`.

**거절하는 조회 모양.** 위 표 밖의 필터는 400 `invalidFilter` 다. "표준이 정한 신호만 받는다" 는 원칙에 따른 알려진 제한이고, 다음 IdP 요청이 여기에 걸린다.

- `manager` 필터 — Entra 의 참조 확인 `filter=id eq "a" and manager eq "b"`. `manager` 를 PATCH path 로 보내는 요청은 받아서 버려 200 이지만(아래) 이 필터는 여전히 400 이다.
- 이메일 매칭 — Entra 의 `filter=emails[type eq "work"].value eq "x"`.
- `co` 연산자 — Ping 의 관리자 필터 `email Co "…"`.
- JumpCloud 가 재연결 때 이메일로 하는 조회(요청 모양은 확인하지 못했다).

IdP 의 매칭 속성은 `userName` 이나 `externalId` 를 쓴다.

적용하는 PATCH는 다음이 전부다. 저장하지 않는 직원 속성은 이 표 밖이지만 받아서 버린다(아래 "우리가 저장하는 직원 속성은").

| 대상 | `path` | 지원 `op` |
|---|---|---|
| Group | `members` | `add` / `replace` / `remove` — `value` 가 없으면 전원 빼기(RFC 7644 §3.5.2.2), **`value` 가 있으면 400 `invalidValue`** |
| Group | `members[value eq "..."]` | `remove` — 값은 큰따옴표 JSON 문자열(이스케이프 풀림). 작은따옴표로 감싸면 400 `invalidFilter`. 토큰 사이 공백은 한 칸 |
| Group | `displayName` | `replace` / `add` |
| Group | `externalId` | `replace` / `add` / `remove`(비움) — PUT 과 같은 중복 판정이라 다른 조직과 겹치면 409 `uniqueness` |
| Group | (path 없음) | `replace` / `add` — `displayName`·`externalId` 는 바꾸고, `members` 는 `add` 면 추가·`replace` 면 교체(RFC 7644 §3.5.2.1·§3.5.2.3) |
| User | `userName` | `replace` / `add`(null·빈 문자열·공백만이면 400 `invalidValue`) (`remove` 는 400 `mutability` — 필수 속성) |
| User | `displayName` / `externalId` / `active` | `replace` / `add` / `remove`(비움. `active` 는 "없음" = 활성) |
| User | `name`, `name.givenName`·`familyName`·`middleName`·`formatted`·`honorificPrefix`·`honorificSuffix` | `replace` / `add`(`name` 은 준 하위 속성만 바꿈) / `remove` |
| User | `emails` | `replace` / `add`(목록 중 primary, 없으면 첫째를 이메일로) / `remove`(비움) |
| User | `emails[type eq "work"]` / `emails[type eq "work"].value` | `add` / `replace`(이메일이 없으면 400 `noTarget`) / `remove`(비움) |
| User | (path 없음) | `replace` / `add` — 위 속성 전부를 병합 |

조직 PATCH 는 `path` 와 경로 없는 값의 키 모두 코어 Group URN 접두(`urn:ietf:params:scim:schemas:core:2.0:Group:`, 대소문자 무시)를 붙여도
받는다 — `…:Group:displayName` 은 `displayName` 과 같다. 표에 없는 조직 path 는 400 `invalidPath` 다. 직원의 표 밖 path 는 RFC 가
정의한 속성이면 받아서 버리고 RFC 에 없는 것만 400 이다.

**조직 PATCH 는 `attributes` 가 없으면 성공 시 `204 No Content` 다**(본문 없음). RFC 7644 §3.5.2 가 허용하고, Entra 는 조직 PATCH 에
멤버 전체를 담아 돌려주는 것을 권하지 않으며 Okta 도 204 를 받는다. `attributes` 를 붙이면 RFC 가 MUST 로 정한 대로 200 과 요청한
속성을 돌려준다. PUT 과 직원 PATCH 는 200 과 리소스다. **조직 PUT 은 전체 교체라 본문에 `members` 가 없으면 빈 목록과 같다 — 멤버를 모두 뺀다.**

**Microsoft Entra ID 로 연결할 때는 SCIM 테넌트 URL 끝에 `?aadOptscim062020` 을 반드시 붙인다.** 이 옵션이 없으면 Entra 는 멤버
한 명을 `{"op":"Remove","path":"members","value":[{"value":"…"}]}` 로 빼는데, RFC 7644 로 읽으면 이것은 "멤버 전원 삭제" 이고
`value` 는 remove 에 정의되지 않은 칸이다. 추측하지 않고 400 `invalidValue` 로 거절한다 — 그 멤버는 빠지지 않고 Entra 프로비저닝
로그에 실패로 남는다. 옵션을 켜면 Entra 는 `members[value eq "…"]` 로 보낸다(Okta 는 원래 이 모양이다). 이 옵션은 비활성화·경로
없는 PATCH 의 모양도 표준으로 바꾸는데, 그 모양들은 이미 받는다. 설계: `docs/superpowers/specs/2026-09-26-group-member-patch-design.md`.
요청 하나의 연산은 모두 반영되거나 모두 거절된다 — 값 붙은 remove 가 섞인 요청은 같은 요청의 add 도 반영되지 않는다.

**조직 멤버 변경의 비용.** 멤버 추가·빼기와 이름 변경은 조직 크기와 무관하게 요청에 나온 멤버만 읽고 쓴다. 전체 교체(`replace
members`, 경로 없는 `members`, `PUT`)는 저장된 멤버 아이디를 한 번 훑고 바뀐 멤버만 처리한다. 조직 PATCH·PUT 은 요청에 나온(전체
교체는 바뀐) 멤버의 권한만 OpenFGA 와 맞춰 본다 — 조직 전원을 맞추려면 `POST /admin/sync/rebuild?mode=tuples` 다. 요청 본문은
WebFlux 기본 한도(256KB, 멤버 약 7천 명)를 넘으면 받지 못하고 413 이다(아래 "오류 응답").

**요청 형식.**

- 본문의 속성 이름은 대소문자를 가리지 않는다(RFC 7643 §2.1) — `"Members"`·`"Active"`·`"Filter"` 도 읽는다. `op`·`path`·PATCH 값 객체의 키도 같다. 같은 속성이
  대소문자만 달리 두 번 오면 어느 값이 쓰이는지는 정하지 않았다. 응답의 속성 이름은 RFC 표기 그대로다.
- PATCH 의 `active` 는 JSON boolean 이나 문자열 `"true"`/`"false"`(대소문자 무관 — Entra 가 문자열로 보낸다는 문서 근거가 있다)만 받는다. 그 밖(`"yes"`·`"1"`·`" true"`)은 400
  `invalidValue` 이고 비활성화하지 않는다. POST·PUT 본문의 `active` 가 `"yes"` 처럼 boolean 으로 읽히지 않는 문자열이어도 400 이다.
- 직원·조직 POST 의 201 에는 `Location` 헤더가 붙는다. 값은 본문 `meta.location` 과 같은 상대 경로(`/scim/v2/Users/<id>`, `/scim/v2/Groups/<id>`)다(RFC 7644 §3.3).
- 직원·조직 응답의 `meta` 에는 `created`·`lastModified` 가 있다(RFC 7643 §3.1, ISO-8601 UTC). 처음 만들면 둘이 같고, `lastModified` 는 저장하는 속성이
  실제로 바뀔 때만 움직인다 — 같은 값을 다시 보내면 그대로다. 조직은 멤버만 바뀌어도(하위 조직이 지워져도) 움직인다. 직원의 소속 변경은 직원의 변경이
  아니다(User `groups` 를 내보내지 않는다). 이 기능 전에 만든 아이템에는 `created` 가 없고 다음 변경 시각이 생성 시각으로 들어간다 — 운영 배포 전이라
  이관하지 않는다(테이블을 다시 만든다). `meta.lastModified` 로 거르는 필터는 받지 않는다(400). 설계: `docs/superpowers/specs/2026-10-09-updated-at-export-design.md`.

**`id` 는 서버가 발급한다**(RFC 7643 §3.1). 직원·조직 POST 마다 후보 UUID(소문자 하이픈)를 만들고, 락 안에서 그 후보를 확인해 정한 `id` 를 응답으로 돌려주며,
요청 본문의 `id` 는 무시한다. IdP 는 이 `id` 를 저장해 PATCH·PUT·DELETE 의 경로와 조직의 `members[].value` 에 쓴다. PUT 도 경로의 `id` 가
기준이다. 이 `id` 가 곧 `employeeId`·`orgCode` 이고 튜플에 실린다. 그래서 지운 직원과 같은 `userName` 으로 다시 만들어도 새 `id` 라 옛 `id` 로
남은 권한을 물려받지 않고(기본), 이름을 바꾼 직원의 옛 `userName` 을 새 입사자가 쓸 수 있다. **IdP 는 아직 받지 못한 `id` 를 알 수 없다** — 그래서
실제로는 자기가 만들어 `id` 를 받은 리소스만 가리키고, 조직도 직원도 먼저 만든 뒤에 멤버를 PATCH 하는 순서가 된다(서버가 모르는 `id` 를 멤버로
받으면 막지는 않는다 — 멤버 줄만 저장하고, 그 직원이 실제로 있기 전에는 튜플을 만들지 않는다. 아래 `members[].value` 문단). 조직의 `externalId`(IdP 가 정하는 값)는 기본(꺼짐)에서는 속성으로만
남고 id 를 만들지 않는다.

**`sync.id-from-external-id`(app-scim, 기본 `false`) — 복구 뒤에도 같은 `id` 를 받게 하는 설정.** 후보는 `ScimIds` 가 만든다. 꺼져 있거나 `externalId` 가 없으면(null·빈 값·공백뿐)
무작위 UUID(v4) — 지금까지와 같다. 켜면 `externalId` 가 있는 POST 의 후보는 RFC 9562 이름 기반 UUID(v5)다 — 고정 네임스페이스(`628efe45-04dd-4c33-82e2-f2d612044e98`, 영구 고정:
바꾸면 이후의 모든 후보가 달라진다)에 이름 `"User:" + externalId`(조직은 `"Group:" + externalId`, UTF-8, 대소문자 그대로)를 얹는다. IdP 가 같은 리소스를 다시 POST 하면
같은 `id` 가 나온다. **최종 `id` 는 락 안에서 정한다** — 후보 `id` 가 비어 있으면 그대로 쓴다. 이미 있고 같은 `externalId` 면 **409 `uniqueness`**(`같은 externalId 의 직원이 이미 있다: <id>`,
조직은 `…조직이…`)이고 아무것도 쓰지 않는다 — IdP 는 `externalId` 로 찾아 PATCH 해야 한다(Entra 는 매칭 속성 `externalId` 를 우선순위 1 로 두면 처음부터 그렇게 한다).
이미 있지만 `externalId` 가 다르면(만든 뒤 바뀜) 무작위 UUID 로 만들고 INFO 로그 한 줄을 남긴다(값은 싣지 않는다). 무작위 후보도 같은 검사를 지난다(POST 마다 GetItem 하나).
**`externalId` 가 IdP 의 영구 식별자일 때만 켠다.** Entra 는 직원 매핑 `objectId` → `externalId`(기본 `mailNickname` 은 바뀌고 다시 쓰일 수 있다 — 켠 채 wipe 하면 같은 별명을 받은
새 사람이 옛사람의 `id` 를 받는다), 조직은 기본이 `objectId` 라 대부분 그대로, Okta 는 앱이 Okta 사용자 id 를 `externalId` 로 싣는 경우에만(조직 Group Push 는 싣지 않는다). 서버는
값의 성질을 판정하지 못한다. 켜면 기동 때 INFO 한 줄을 남긴다. 켜기 전에 만든 리소스는 무작위 `id` 그대로이고 이관하지 않는다. `externalId` 가 없는 리소스는 보존되지 않는다.
벤더 동작은 문서 근거이고 실제 테넌트로 확인하지 않았다. LDAP 은 바뀌지 않는다(디렉터리의 `entryUUID`). 설계: `docs/superpowers/specs/2026-11-05-scim-id-durability-design.md`.

**`userName` 은 POST·PUT·PATCH 모두에서 대소문자를 무시하고 유일하다**(RFC 7643 `uniqueness: server`, `caseExact: false`). 겹치면
409 `uniqueness` 다. **조직은 `externalId` 가 비어 있지 않고 다른 조직과 같으면 409 `uniqueness` 다** — POST 는 물론, `externalId` 를 바꾸는
PUT 도 같다(PATCH 도 같다 — path `externalId` 와 경로 없는 값의 `externalId` 키 모두. remove 는 비운다). RFC 핵심 스키마에서 `id` 말고는 유일한 속성이 없으므로 이것은 우리 규칙이다. `externalId` 가 있는 조직이면 응답을 잃은 POST 를 IdP 가 재시도해 같은 조직이
둘 생기고 멤버가 갈리는 것을 막는다. `externalId` 는 대소문자를 가리고(`caseExact: true`), 비어 있으면 판정하지 않으며, `externalId` 를 일부러 겹치게
보내는 IdP 설정이면 409 가 난다. 직원의 `externalId` 는 중복을 확인하지 않는다. 두 확인 모두 전역 쓰기 락 안에서 표지판 줄을 조건부로 차지해
판정한다 — GSI 를 보지 않으므로 방금 저장된 직원·조직과도 겹치지 않는다(위 "`userName`·조직 `externalId` 의 유일성은 표지판 줄로 지킨다" 문단).
설계: `docs/superpowers/specs/2026-09-28-scim-write-lock-design.md`, `docs/superpowers/specs/2026-10-04-immutable-identifiers-design.md`, `docs/superpowers/specs/2026-10-14-unique-markers-design.md`.

**`externalId` 없는 조직 POST 는 재시도를 막지 못한다.** Okta 식으로 `externalId` 없이 조직을 만들고(서버가 새 `id` 를 발급한다) IdP 가 응답을 잃어
같은 POST 를 재시도하면 같은 이름의 조직이 둘 생길 수 있다. 조직 `displayName` 은 겹쳐도 되는 속성(RFC 7643 §8.7.1 Group 스키마, `uniqueness: none`)이고 POST 는
멱등이 아니라서 표준에 막을 신호가 없다 — 이름으로 막으면 이름이 같은 정상 조직도 막힌다. 응답을 잃은 쪽이 재시도 찌꺼기이고 멤버가 없다(Okta 는 빈 조직을 만들고 PATCH 로
채운다). 관리 API `GET /admin/organizations?displayName=…` 로 같은 이름의 조직을 찾고(접두사 검색이라 이름이 더 긴 조직도 함께 나온다) 조직 상세로 멤버 없는 쪽을 가려낸다. IdP 가 조직 `externalId` 를
보낼 수 있으면 매핑한다 — 그러면 재시도가 409 로 막힌다.

**경로 없는(path 없이 값 객체를 보내는) add/replace 도 같은 규칙으로 푼다.** 값 객체의 키 하나하나를
`path`로 봐서 위 표와 똑같이 해석한다 — `name.givenName`, `emails[type eq "work"].value`, 코어 스키마
URN 접두(`urn:ietf:params:scim:schemas:core:2.0:User:`, 대소문자 무시)까지 그대로 받는다. 다른 점은 하나다 — RFC 에 없는 키(오타, 커스텀 확장 키)는
조용히 무시한다. `invalidPath` 400 은 **path 형식에서만** 난다.

**우리가 저장하는 직원 속성은** `userName`, `displayName`, `externalId`, `active`, `name`(여섯 칸), 이메일 하나(`type: "work"`)
뿐이다. 이 속성들은 적용할 수 있는 모양이면 엄격하게 적용한다(예: `userName` remove·빈 값은 400). 이메일의 다른 모양(work 가 아닌 type, 필터 없는 `emails.value`, `.display`)은 아래처럼 받아서 버린다. 나머지는 RFC 가 정의했는지로 가른다.

- **RFC 7643 이 정의했지만 저장하지 않는 속성은 path 로 와도, 경로 없는 값으로 와도 받아서 버린다**(직원 PATCH 는 200 이다). 코어 User 의
  `title`·`phoneNumbers`·`addresses`·`nickName`·work 가 아닌 이메일 등, enterprise 확장(`urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:`)의
  `department`·`employeeNumber`·`manager` 등이다. 거절하지 않는 까닭은 PATCH 가 원자적이라(RFC 7644 §3.5.2) 이 속성 하나를 400 으로 거절하면 같은 요청의
  `active=false` 까지 반영되지 않아 퇴사자 권한이 남기 때문이다. 그래서 IdP 매핑에 이 속성들이 남아 있어도 같은 요청의 비활성화를 막지 않는다. 대신 응답에는 "반영되지 않았다" 는 흔적이 없다 —
  아래 메트릭으로 본다. PATCH 의 연산이 모두 이런 속성이면(예: Entra 의 `manager`) 락을 잡지 않고 지금 모습을 200 으로 돌려준다 — 저장하는 속성이 하나라도 섞이면(같은 값 포함) 락 안에서 처리한다.
- **RFC 에 없는 path 는 400 `invalidPath` 다** — 오타(`name.givenNmae`), 커스텀 확장(`urn:…:extension:<이름>:2.0:User:…`), URN 없는 enterprise 이름(`department`).
  커스텀 확장을 path 로 보내는 테넌트는 그 요청 전체가 실패하므로, Entra 는 `aadOptscim062020` 을 켜거나 커스텀 확장 매핑을 뺀다. 같은 키가 경로 없는 값으로 오면 무시한다.
- **이메일은 `emails`, `emails[type eq "work"]`, `emails[type eq "work"].value` 만 적용한다.** `emails[primary eq true].value` 처럼 저장된 이메일을 고르는 다른 필터나 필터 없는
  `emails.value` 는 적용하지 못해 받아서 버린다 — 그 모양으로 보내는 IdP 는 이메일 갱신이 조용히 빠진다(메트릭 `attribute=emails` 로 보인다).
- **받아서 버린 속성은 `scim_patch_ignored_total{attribute}` 로 본다**(Micrometer 이름 `scim.patch.ignored`). 태그는 RFC 이름(`phoneNumbers`, `manager`)이나 `other`(표에 없는
  경로 없는 값의 키)뿐이고 요청 문자열은 태그가 되지 않는다. 한 요청에서 이름마다 한 번 센다. 로그는 직원 PATCH 한 건에 DEBUG 한 줄이고 아이디와 속성 이름만 남는다 —
  값(전화번호·주소)은 개인정보라 남기지 않는다. WARN 이 아닌 까닭은 IdP 가 갱신마다 같은 연산을 다시 보낼 수 있어서다.

`members[].value`는 IdP 가 받은 `id` 다. 지금도 `IdNormalizer` 를 거치지만 UUID 에는 바꿀 글자가 없어 그대로다.
`members[].type`은 RFC 7643에서 선택 필드라 없을 수 있는데, 그때는 User로 단정하지 않고
현재상태에서 조직 → 직원 순으로 찾아 판정한다 — 조직 id 와 직원 id 는 네임스페이스가
달라 겹칠 수 있어서, 잘못 단정하면 IdP가 조직을 중첩하려던 요청이 엉뚱한 직원 소속 튜플이
된다. 판정은 요청에서 `type` 없는 아이디를 모아 **한 번에**(BatchGet, 키 100개씩) 한다 — 1,000명이어도 읽기는 스무 번
안팎이다. 조직도 직원도 없는 아이디는 직원으로 본다(IdP 는 받은 `id` 로만 가리키므로 정상 흐름에서는 생기지 않는다). **있는 직원으로 판정되면
로그가 없다**(Entra·Okta 의 정상 경로). 조직으로 추정했거나 없는 아이디가 있으면 요청당 경고 한 줄로, 몇 명인지와 아이디 앞
10개를 남긴다.

**중첩 조직과 순환.** 조직 A 의 멤버로 조직 B 를 넣는 연결이 순환을 닫으면(B 가 A 자신이거나 A 의 상위 조직이면) 그 연결의
멤버십은 저장하지만 OpenFGA 튜플은 쓰지 않고 **보류 목록**(`CYCLE_CUT` 파티션)에 적는다. 연결마다 경고 로그가 한 줄 남는다. 순환 검사는
새 연결의 부모에서 **위로** 올라가며 튜플 그래프 — 멤버 줄의 하위 조직 연결과 운영자의 지정 연결에서 "보류 목록 중 OpenFGA 에 없는 줄"을 뺀 것 —
를 본다. **먼저 저장된 연결이 이긴다.** 새 연결이 순환을 닫으면 새 연결이 보류되고, 조직 id 순서와는 상관이 없다. 이 규칙은 지정 연결에도 같다.

- **IdP 가 보낸 연결이 지정 연결과 순환을 닫으면** 그 IdP 연결이 보류된다 — 먼저 저장된 지정이 이긴다.
- **관리 API 의 지정은 보류하지 않고 거절한다.** 순환을 닫으면 409 이고 아무것도 바꾸지 않는다(자기 자신을 상위로 지정하는 것도 순환이다). 이미 같은 상위로 지정돼
  있어도 그 연결이 보류 중이면 409 다 — 409 는 늘 "이 요청 뒤에도 그 상위가 순환 때문에 반영되지 않는다" 이다(아래 "조직 계층은 지정으로", 관리 API 절의 "조직 계층 지정").
- **재적재가 지정 연결을 자를 수 있다.** 재적재는 보류 목록을 처음부터 다시 정하므로 순환을 끊는 DFS 가 IdP 연결 대신 지정 연결을 자를 수도 있다. 자른 지정 연결은 IdP 연결과
  똑같이 보류 목록에 들어가고, 순환이 풀리면 돌아온다.

하위 조직 연결을 지운 요청(조직 PATCH·PUT 의 하위 조직 빼기, 조직 삭제)과 지정을 옮기거나 없앤 요청(`PUT`·`DELETE …/parent`)은 커밋한 뒤 같은 락 안에서 보류 목록을 다시 본다. 순환이
풀린 연결은 튜플을 쓰고 목록에서 뺀다(INFO 로그) — 본부 ⊃ A ⊃ B 에서 B 를 A 위로 올리는 개편이 `PATCH B add A` → `PATCH A
remove B` 순서로 와도 둘째 요청 뒤에 롤업이 돌아온다. **원천이 없는 보류 줄은 지운다 — 원천은 상위 조직의 멤버 줄 또는 하위 조직의 지정 연결이다.** 다시 보기가 실패해도 원래 요청은 성공하고,
목록은 다음 지우기 요청이나 재적재가 다시 본다. SCIM 재적재(`mode=tuples`)는 보류 목록을 처음부터 다시 정한다 — 어느 연결이
남을지가 바뀔 수 있다. `mode=wipe` 는 목록도 비운다. 순환을 검사하려고 펼친 조직이 1만 개를 넘는 요청(조직 계층이 너무 큼)은
400 `invalidValue` 다(관리 API 의 지정은 400). 설계: `docs/superpowers/specs/2026-10-03-read-cost-org-graph-design.md`,
`docs/superpowers/specs/2026-11-04-scim-org-hierarchy-design.md`.

**오류 응답.** 모든 오류는 SCIM Error(`schemas`·`status`·`scimType`·`detail`, RFC 7644 §3.12)로 나간다 — 라우트 밖 요청과 Content-Type
불일치처럼 WebFlux 가 정한 오류도 같다. IdP 가 재시도할지 고쳐 보낼지는 상태 코드가 정한다.

| 상태 | 언제 | IdP 는 |
|---|---|---|
| 400 (`invalidSyntax`·`invalidPath`·`invalidValue`·`invalidFilter`·`noTarget`·`mutability`) | 요청이 틀렸다 | 고쳐 보낸다 |
| 401 + `WWW-Authenticate` | 토큰이 없거나 받지 않았다(서명·발급자·만료) — 위 "인증" | 토큰을 다시 받는다 |
| 403 | `/Schemas`·`/ResourceTypes` 에 `filter` 를 붙였다(RFC 7644 §4). 토큰에 `scim` 범위가 없다(`WWW-Authenticate` 를 단다) | — |
| 404 | 없는 리소스·경로 | — |
| 405 + `Allow` | 경로가 받지 않는 메서드(`Allow` 는 그 경로가 받는 메서드, 이름순) | — |
| 409 `uniqueness` | `userName`·조직 `externalId` 가 겹친다 | — |
| 413 | 본문이 한도(기본 256KB, `spring.codec.max-in-memory-size`)를 넘었다 | 멤버를 PATCH 로 나눠 보낸다 |
| 415 | Content-Type 이 `application/scim+json`·`application/json` 이 아니다 | — |
| 501 | 지원하지 않는 기능 — Bulk, `/Me`, 서버 루트 조회 | — |
| 503 + `Retry-After` | 일시 장애 — 다른 SCIM 쓰기가 락을 쥐고 있다(2초), 다른 쓰기가 같은 `userName`·조직 `externalId` 의 표지판을 차지하고 아직 저장하지 않았다(2초), 재적재가 락을 쥐고 있다(60초), OpenFGA·DynamoDB 의 일시 장애(아래 분류)·리스 상실·쓰기 차단·부분 실패(10초), 토큰을 검증할 키 목록을 받지 못했다(10초 — 위 "인증") | `Retry-After` 뒤에 같은 요청을 다시 보낸다 |
| 500 | 일시 장애로 분류되지 않는 예외 — 우리 버그, 또는 사람이 고칠 상태(같은 이름 store 가 둘 등). OpenFGA·DynamoDB 오류여도 아래 분류에 들지 않으면 500 이다 | 로그를 본다 |

`noTarget` 은 값 경로 필터가 가리킨 값이 없을 때와, `path` 없는 `remove` 일 때(무엇을 지울지 가리키지 않았다, RFC 7644 §3.5.2.2)다.
`Retry-After` 는 정수 초(RFC 9110 §10.2.3)로 올림하며 최소 1초다. 429 는 쓰지 않는다 — HTTP 에서 429 는 속도 제한이다. 503 의 `detail` 은 우리가
쓴 문구뿐이다. OpenFGA 서버 메시지·라이브러리 예외 문자열·락을 쥔 쪽의 용도 같은 내부 원인은 응답으로 내보내지 않고 서버 로그에만 남긴다.

**500 은 분류되지 않은 예외에만 남는다.** 재시도하면 낫는 실패는 503, 요청이 틀렸으면 4xx 이고, 어느 쪽도 아닌 예외만 500 과 ERROR 로그다 — 대개 버그지만,
같은 이름 store 가 둘이라 멈춘 것처럼 다시 보내도 같은 OpenFGA·DynamoDB 오류도 여기 온다. 이 분류기는 관리 API 도 함께 쓴다. 튜플 일부만
반영된 **부분 실패도 503** 이다 — 상태는 이미 커밋됐지만 IdP 가 같은 요청을 다시 보내면 같은 최종 상태를 목표로 다시 계산해 나머지를 반영한다.
**조직 쪽 쓰기**(조직 POST·PUT·PATCH, 지정 두기·없애기)에는 규칙이 하나 더 있다(설계 2026-11-11 U1) — 커밋에 닿으면, 그 요청이 썼거나 결과를 모르는 부여 줄 가운데
**커밋한 뒤의 상태가 요구하지 않는 줄**을 "없으면 무시" 로 지운 뒤 503 을 낸다. 저장하지 않은 것의 줄은 원천이 없어 하루 아카이빙도 다음 쓰기도 지우지 못하기 때문이다.
결과에 실패가 없으면 지우지 않는다. 이 규칙을 따르는 것은 셋이다.
**저장하지 못한 새 조직 POST** 는 조직을 저장하지 않으므로 그 요청이 쓴 줄과 결과를 모르는 줄을 모두 지운다 — 상위 조직 쪽 `child` 도 든다(재시도가 같은 `id`·다른 멤버로 와도 줄이 새지 않게).
**기존 조직 PUT·PATCH 의 결과를 모르는 넣기**는 멤버로 저장하지 않고, 이름표와 반영된 멤버를 저장한 뒤 그 줄을 지운다 — 같은 요청을 다시 보내면 그 멤버를 저장하고 줄을 쓴다.
원래 멤버, 결과를 모르는 빼기(멤버로 남는다), 상위 연결의 줄은 저장된 상태가 요구하므로 지우지 않는다. **지정 실패**는 지정을 저장하지 않고 그 요청이 쓴 새 연결 줄을 지운다(위 "조직 계층 지정").
지우기 직전에 리스를 확인한다 — 잃었으면 지우지 않고 리스 상실 WARN `변경 락 리스를 잃었다: 쓰기 직전 리스 재확인 실패` 와 503 이다. 지운 줄은 그 요청의 변경 이력에 회수로 남는다.
**오류로 끝난 요청(차단기 중단·리스 상실·쓰기 오류·커밋 오류)과 되지우기에 실패한 요청은 센다** — 줄을 남겼을 수 있으면 `scim.writes.unsourced` 가 하나 오르고
WARN 이 조직 id 를 남긴다(아래 "app-scim 여러 대 띄우기" 의 지표). 같은 요청이 다시 와 성공하지 않으면 그 줄은 `mode=tuples` 까지 남는다. `sync.id-from-external-id=true` 에서는 되지우지 못한 새 조직 POST 가
같은 id 의 재시도에서 빠진 멤버의 롤업 권한을 `mode=tuples` 까지 남긴다 — 그 요청도 센다. 다만
IdP 가 503 과 `Retry-After` 를 어떻게 다루는지는 문서·추정이다(Entra 는 개별 오류를 다음 주기에 재시도한다고 문서화했고, Okta 의 5xx 반응은 문서에 없다).
AWS SDK(`SdkClientException`·스로틀링·5xx·SDK 가 재시도 가능하다고 표시한 것)와
OpenFGA SDK(`FgaError.isRetryable()` — 429, 501 을 뺀 5xx)의 예외는 각 SDK 가 정한 재시도 분류를 따라 알아본다. 그 밖에 원인 사슬에
I/O 실패·시간 초과가 있으면(Jackson 해석 실패는 빼고) 일시 장애다 — OpenFGA SDK 가 감싼 네트워크 실패가 여기서 잡힌다. 조건 실패·검증 오류·OpenFGA 가 요청 내용을
거절한 것(400)·인증 오류·store 없음·응답 해석 실패는 다시 보내도 같으므로 일시 장애가 아니다. 영구히 거절되는 튜플이 섞인 부분 실패도 지금은 503 이라 IdP 가 되풀이할 수 있다(서버 발급 UUID 아래에서는
OpenFGA 가 거절할 아이디가 거의 없다). 설계: `docs/superpowers/specs/2026-10-05-scim-error-signals-design.md`.

**회수 의도는 저장하고, 남은 줄은 하루 아카이빙이 지운다**(설계 2026-10-20 §6). 직원의 `active` 는 OpenFGA 단계가 어떻게 끝나든 — 실패가 담겨 오든, Check·쓰기가 오류로 끝나든, 차단기가 서든 —
요청한 값을 저장하고 응답은 그대로 503 이다. 예전에는 일부라도 실패하면 `active` 를 이전 값(활성)으로 되돌려, IdP 가 재시도하지 않으면 회수 의도가 시스템 어디에도 남지 않았다. 재시도의 델타는
저장된 `active` 가 아니라 Check 로 나오므로 되돌릴 근거가 없다. 직원 DELETE 가 일부 실패하면 레코드와 지우지 못한 소속을 남기되 직원은 **비활성으로 저장**한다. 저장하지 않는 경우는 넷이다 —
락을 못 잡았거나 리스를 잃은 경우(다른 인스턴스의 저장을 덮을 수 있다), 요청 계산이 던진 4xx, 아직 저장된 적 없는 직원(POST)이 실패한 경우(레코드를 만들지 않는 규칙은 그대로다), 커밋에 닿은
뒤의 오류(커밋이 이미 저장했거나 — 직원 삭제면 지웠을 수 있다 — 저장하다 실패한 것이라 다시 쓰면 지운 직원을 되살리거나 이력이 겹친다). 조직의 멤버
빼기는 그대로 IdP 재시도에 맡긴다.

**IdP 가 다시 보내지 않을 수 있다.** 비활성으로 저장하면, 재시도 전에 대상을 다시 읽어 차이만 보내는 IdP 는 이미 비활성인 것을 보고 다시 보내지 않을 수 있다(Entra 가 그렇게 동작한다고 알려져
있지만 확인하지 않았다). 그래서 하루 아카이빙(`SnapshotArchiveUseCase`)이 IdP 재시도를 대신한다 — 상태가 요구하지 않는데 장부에 남은 직원 줄(`direct_member`)을 찾으면, 그 직원마다 차례로
락 안에서 SCIM 쓰기와 같은 길(락·리스·Check 기준선·이력)로 **지우기만** 한다. 빠진 줄은 다시 쓰지 않는다 — 비교가 락 밖의 낡을 수 있는 상태로 한 것이라, 직원 삭제가 OpenFGA 에서는 끝났는데
DynamoDB 커밋이 실패한 경우처럼 쓰면 지운 직원의 권한이 되살아난다. 비교와 복구 사이에 바뀐 직원은 락 안의 Check 가 다시 보고, 그새 지워진 직원은 건너뛴다. 한 명이 실패해도 나머지는 이어서 하고
실패한 직원은 다음 날 다시 잡힌다. 아카이빙 기록(`trigger=ARCHIVE`)의 메시지는 "어긋난 직원 N명 다시 맞춤(실패 M명)" 이고, 남은 줄이 잡힌 직원이 없으면 메시지가 없다. 기록의
`writtenCount` 는 스냅샷에 담은 줄 수(OpenFGA 에 쓴 수가 아니다. 저장하지 못했으면 0), `deletedCount`·`failureCount` 는 복구가 지운·지우지 못한 줄 수다. 어긋남의 수는 비교가 끝나는 즉시 내고, 스냅샷
저장과 복구는 서로를 막지 않는다 — 저장이 실패해도 복구는 하고 기록은 `FAILED` 다. 복구의 이력은
`SCIM_REQUEST` 이고 원인 id 는 아카이빙 스케줄러의 traceId, 행위자는 `system:archive` 다. 그러므로 **IdP 재시도 없이 회수가 끝나는 것은 다음 아카이빙 때**다(`sync.archive-cron`, 기본 새벽 3~8시 창에서
성공할 때까지 매시 — 두 날의 비교 간격은 길면 약 29.5시간, 아래 경보 절). 조직 연결 줄(`child`)의
어긋남은 지표로만 내고, 멤버 줄이 없는 고아 튜플은 여전히 재적재 몫이다.

SCIM push 요청은 `SyncRun`에 기록하지 않는다. 요청 단위로 남기면 이력이 금방 폭증한다. 이력으로
남는 것은 하루 1회 도는 아카이빙 배치(`trigger=ARCHIVE`)뿐이다.

실행:

```bash
./gradlew :app-scim:bootRun
```

포트는 8082다. **LDAP 인스턴스와 같은 DynamoDB 테이블·OpenFGA store를 동시에 쓰지 않는다** —
한 조직도는 하나의 소스로만 동기화한다는 것이 이 서버의 전제다. 두 이름에는 클래스 기본값이 없고(빠뜨리면 기동을 멈춘다), app-scim의
`application.yml` 은 app-ldap(`organization`)과 겹치지 않게 `dynamodb.table-name: organization-scim`, `openfga.store-name:
organization-scim`을 적는다. 다른 이름을 쓰려면 설정으로 덮어쓰되, app-ldap이 쓰는
테이블·store와는 항상 다르게 유지해야 한다 — 같은 이름을 막는 실행 시점 검사는 없다.

### 조직 계층은 지정으로

**Entra·Okta 는 그룹 안의 그룹을 보내지 않는다.** `child` 튜플 — 하위 조직 소속이 상위 조직의 `member` 가 되는 롤업 — 은 IdP 가 조직의 멤버로 조직을 넣어 보내야
생긴다(IdP 쪽 `child` 는 조직 멤버 가운데 GROUP 타입에서만 나온다 — 원천은 둘이고, 하나가 운영자의 지정이다). 그런데 문서가 말하는 두 IdP 의 동작은 이렇다.

- **Entra ID** 는 앱에 할당한 그룹의 직속 멤버인 사용자만 읽어 프로비저닝한다고 적는다 —
  [Microsoft Learn 의 Databricks SCIM 문서](https://learn.microsoft.com/en-us/azure/databricks/admin/users-groups/scim/aad)와
  [Snowflake 문서](https://docs.snowflake.com/en/user-guide/scim-azure.html).
- **Okta** 그룹에는 중첩이 없고 Group Push 는 평평한 멤버십만 보낸다.

**실제 Entra·Okta 테넌트로 확인하지 않았다.** 근거는 IdP 문서이고(설계 2026-11-04 §1.1·§12), 종단 시험의 IdP 는 시험이 보내는 SCIM 요청이다.
문서대로라면 이 둘로 붙인 배포에는 `child` 튜플이 하나도 없다 — "하위 조직 소속이면 상위 조직의 member" 라는 약속이 거짓이 되고, 하위 조직에만 속한 직원에게 상위 조직 Check 는 늘 false 다.

**그래서 계층은 운영자가 지정 API 로 준다.** 조직마다 상위 조직 하나를 `PUT /admin/organizations/{orgCode}/parent` 로 지정하고(관리 API 절의 "조직 계층 지정"),
그 연결을 **지정 연결**이라 부른다. 표준대로 그룹 안의 그룹을 보내는 SCIM 클라이언트는 그대로 된다 — 둘이 섞인다.

- **계층 = IdP 가 보낸 하위 조직 멤버 ∪ 지정 연결.** 같은 `child` 튜플이다. 같은 쌍이면 한 줄이고, 한쪽이 빠져도 다른 쪽이 남아 있으면 튜플은 남는다 —
  지정을 없애도 IdP 가 같은 쌍을 멤버로 보냈으면 줄은 남고, IdP 가 멤버에서 빼도 지정이 받치면 줄은 남는다(멤버 행은 지우고 튜플은 그대로이므로 회수도 아니다).
- **지정은 IdP 의 것이 아니다.** 조직의 멤버 행과 따로 저장한다(조직 파티션의 `ASSIGNED_PARENT` 줄, 상위 쪽 역색인은 `ASSIGNED_CHILD#<하위>`). 그래서 `GET /Groups` 의
  `members` 에 나오지 않고, 조직의 `meta.lastModified` 를 움직이지 않고, IdP 의 PUT(멤버 전체 교체)·PATCH 가 바꾸거나 지우지 못한다 — IdP 가 자기 그룹을
  다시 써도 섞어 둔 연결이 조용히 사라지지 않는다.
- **IdP 가 조직을 지우면** 그 조직이 끼인 지정 연결 — 그 조직의 지정 상위, 그 조직을 상위로 지정한 하위 조직들과의 연결 — 의 튜플을 함께 지우고 지정도 지운다. 없는
  조직을 거쳐 롤업이 남지 않는다. 하위 조직들은 지정 상위가 없어진다 — 다시 붙이는 것은 운영자의 다음 지정이다. 튜플을 일부만 지웠으면 못 지운 줄의 지정은 남기고
  조직도 남긴 채 503 이라, IdP 가 같은 DELETE 를 다시 보내면 남은 줄을 마저 지운다.
- **재적재(`mode=tuples`)와 아카이빙은 지정 연결을 있어야 할 튜플에 싣는다.** 지정은 조직도의 일부라 재적재가 건드리지 않는다. `mode=wipe` 는 조직과 함께 지정도 모두
  지운다 — IdP 재프로비저닝으로 `orgCode` 가 바뀌므로 그 뒤에 다시 건다(위 "⚠️ `mode=wipe`는 되돌릴 수 없다").
- **순환은 먼저 저장된 연결이 이긴다.** 지정 API 는 순환을 닫는 지정을 409 로 거절하고, IdP 가 보낸 연결이 닫으면 보류한다(위 "중첩 조직과 순환", 관리 API 절의 "조직 계층 지정").
- **지정은 SCIM 쓰기와 같은 길로 반영한다.** 같은 변경 락, OpenFGA Check 기준선, diff, 변경 이력이다. 동시에 온 SCIM 쓰기와 순서가 섞이지 않는다(아래 "app-scim 여러 대 띄우기").

LDAP 배포는 그대로다 — 계층을 디렉터리가 준다. 배포 하나엔 커넥터 하나라 지정 API 는 app-scim 에만 둔다.

### 여러 대 띄우기 — 작업은 한 번에 하나, 하루 한 번 작업은 한 번만

**두 앱 모두 여러 대를 띄울 수 있다.** 동기화·재적재는 DynamoDB 조건부 쓰기 락 하나(`LOCK#MUTATION`, 앱마다 테이블이 다르다)를 잡은
인스턴스 하나만 돈다. `sync.cron` 주기마다 여러 대가 같은 초에 불러도 한 대만 돌고, 나머지는 로그만 남기고 건너뛴다. 관리 API는 곧바로 409다.
작업 동안 리스를 `dynamodb.lock-renew-interval`마다 갱신한다. 남이 가져간 것이 확인되면(토큰 조건 실패) 곧바로, 일시 오류가 마지막 성공에서 주기 두 번 넘게 이어지면 그때 멈추고 `FAILED`로 남긴다.

app-ldap 은 작업 락을 지표로 센다(`SyncMetrics`, 태그 없음 — 설계 `docs/superpowers/specs/2026-11-20-guard-hold-detail-design.md` §3.3). 카운터 둘은 기동 때 0 으로 만들어 두므로 `increase()` 가 첫 값을 놓치지 않는다.

| 지표 | 종류 | 의미 |
|---|---|---|
| `sync.lock.wait` | Timer | 동기화·재적재의 작업 락 획득이 성공하거나 포기하기까지 걸린 시간 |
| `sync.lock.contended` | Counter | 다른 쪽(다른 인스턴스, 또는 같은 인스턴스의 다른 작업)이 쥐고 있어 조건 실패로 밀린 획득. DynamoDB 장애 같은 다른 획득 오류는 경합이 아니다(기다린 시간만 남는다). **둘 이상 띄운 배포는 매시 (인스턴스 수 − 1)만큼 오르는 것이 정상이다** — 정각에 모든 대의 스케줄러가 깨고 한 대만 돈다. 수동 `POST /admin/sync/full` 이 같은 인스턴스의 정기 회차에 막혀 409 를 받는 것도 여기에 더해진다 |
| `sync.lock.lease_lost` | Counter | 회차 도중 리스를 잃었다 — 회차는 `FAILED`("작업 도중 락 리스를 잃었습니다")이고 WARN `작업 락 리스를 잃었다: <사유>` 가 남는다 |

```promql
# app-ldap 작업 락 리스를 잃었다 — 두 인스턴스가 겹쳤을 수 있다. 경합(contended)이 아니라 이것에 건다
increase(sync_lock_lease_lost_total[1h]) > 0
```

**하루 한 번 작업(app-scim 아카이빙·만료 스냅샷 정리, app-ldap 만료 스냅샷 정리)은 `DAILY#<작업>#<날짜>` 표지를 먼저 잡은 인스턴스만
돈다**(날짜는 UTC, 표지는 사흘 뒤 TTL로 사라진다). 표지는 잡음(`CLAIMED`)과 완료(`DONE`) 둘이다.

- **성공해야 `DONE` 이다.** 그날의 나머지 시도는 표지를 보고 건너뛴다. 정리는 오류 없이 끝나면, 아카이빙은 `SUCCEEDED` 여야 성공이다.
- **실패하면 표지를 푼다** — 오류, 아카이빙의 `FAILED`·`ABORTED`. 잡은 인스턴스가 죽으면 풀 주체가 없으므로 임대(잡은 때 + `sync.job-timeout` + 5분)가 끝난 뒤 다시 잡힌다.
- **그래서 cron 은 하루 창 안에서 매시 시도한다.** 기본값은 app-ldap `sync.purge-cron` `0 0 4-8 * * *`, app-scim `sync.archive-cron` `0 0 3-8 * * *`·`sync.purge-cron` `0 0 4-8 * * *` 이다.
- **창은 UTC 자정을 넘지 않아야 한다.** 표지의 날짜가 UTC 라 그래야 한 창이 한 날로 묶인다. cron 은 서버 시간대로 돌고, 기본 창은 서버가 UTC 든 KST 든(KST 03~08시는 전날
  UTC 18~23시) 이 조건을 지킨다. 다른 시간대에서 창을 바꿀 때 지킨다 — 어겨도 정확성은 깨지지 않고 창이 두 날로 갈려 하루에 두 번 돌 수 있을 뿐이다.
- **아카이빙에는 기한이 있다**(`sync.job-timeout`, 30분). 넘으면 `FAILED`("기한 초과 — 30분")이고 다음 정각에 다시 돈다. 정리에는 기한이 없다.

아카이빙은 재적재가 락을 쥐고 있으면 `ABORTED`("재적재 중이라 건너뜀")로 남기고 다음 정각에 다시 본다 — 재적재 도중의 잠깐 어긋난 장부를 "실제"로 찍지 않기 위해서다.
락은 들여다보기만 한다(잡으면 그동안 SCIM 쓰기가 503이다).

### app-scim 여러 대 띄우기(동시성 제어)

**`app-scim`은 여러 인스턴스를 액티브-액티브로 띄울 수 있다.** IdP가 여러 인스턴스로 요청을
분산해도 안전하도록, SCIM 쓰기 하나(`createUser`/`changeUser`/`removeUser`/`createGroup`/`changeGroup`/`removeGroup`)와
관리 API 의 지정 요청(`assignParent`/`clearParent`), 재적재(`POST /admin/sync/rebuild`)는 **같은 DynamoDB 조건부 쓰기 전역 락(`LOCK#MUTATION`)**을 잡은 뒤에만
진행한다(지정 요청 가운데 바뀐 것이 없는 것은 락 앞의 읽기만으로 끝나 락을 잡지 않는다). 인스턴스가 몇 대든, 그리고 그 인스턴스가 SCIM 쓰기든 재적재든, 서로 겹치지 않고
직렬화된다 — 인메모리 락(예전의 `MutationGate`)은 인스턴스 하나 안에서만 유효해 여러 대를
띄우는 순간 조용히 뚫렸는데, 이 락은 저장소를 공유하므로 그렇지 않다.

**쓰기 요청의 판단은 전부 락 안에서 일어난다.** 직원·조직을 읽고, 존재를 확인하고, `userName`·조직 `externalId` 중복을 확인하는 일을 모두 락을
잡은 뒤에 한다 — 동시에 온 PATCH 가 서로의 변경을 지우거나(비활성화가 되돌려져 퇴사자 권한이 되살아나는 것 포함) 방금 지운 직원을
되살리지 않는다. 단, 연산이 모두 저장하지 않는 속성인 직원 PATCH 는 우리 상태에 아무 말도 하지 않으므로 락 없이 지금 모습을 돌려준다(위 SCIM 절).
직원 삭제는 소속 조직의 이름표만 읽고 그 직원의 줄만 지운다 — 조직 크기와 무관하다.

**락을 못 잡았을 때의 동작은 두 경로가 다르다 — 의도적인 비대칭이다.**

| | 락을 못 잡았을 때 |
|---|---|
| SCIM 쓰기(관리 API 의 지정 요청도 같다) | 서버 안에서 온 순서대로 줄을 서고, 차례가 된 요청 하나만 락을 시도한다. 다른 서버가 쥐었으면 짧고 무작위한 간격(10ms 에서 두 배씩 100ms 까지, full jitter)으로 다시 시도한다. `lock-acquire-timeout` 안에 못 잡으면 503. 쥔 쪽이 재적재·동기화면 다시 시도하지 않고 바로 503(`Retry-After` 60초) |
| 재적재 | 재시도 없이 즉시 409 |

SCIM 쓰기는 기계(IdP)가 자주 보내고 밀리초 단위로 짧게 쥐는 락과 경합하므로, 잠깐 기다려보는
편이 IdP에게 불필요한 503 재시도를 덜 시킨다. 재적재는 사람이 실행하고 드물며, 무엇보다
장부 전체를 훑어 지우는 작업이라 — 무엇이 돌고 있는지 모른 채 뒤에서
조용히 대기하는 대신 즉시 409로 "지금 다른 작업이 돈다, 확인하고 다시 실행하라"고 알리는
편이 낫다. 이 비대칭은 실수가 아니라 결정이다.

**같은 서버의 SCIM 쓰기는 줄을 선다(설계 2026-10-07 §3).** 앞 요청이 락을 반납하면 줄의 다음 요청이 곧바로 시도한다 — 예전처럼 200ms 고정 간격으로
다시 두드리느라 락이 비는 시간이 없고, 먼저 온 요청이 먼저 잡는다. DynamoDB 락 항목을 두드리는 것은 서버마다 많아야 하나다. 서버끼리는 순서를
보장하지 않는다. 전역 락 하나라 쓰기 처리량의 상한(락을 쥐는 시간의 역수)은 서버 수와 무관하다.

락 관련 설정 세 개(`dynamodb` 아래):

| 설정 | 의미 |
|---|---|
| `dynamodb.lock-ttl` (기본 30초) | 락 리스 길이. SCIM 쓰기 p99보다 한참 길어야 한다 — 짧으면 아직 일하는 중인데 만료돼 다른 인스턴스가 가져간다. 두 경로 모두에 적용된다. 만료는 각 서버의 시계로 판단하므로 서버 시계를 NTP 로 맞춘다 — 어긋남은 TTL − 2×갱신 주기(기본 10초)보다 작아야 한다 — 그보다 크면 남의 락을 가져갈 수 있다 |
| `dynamodb.lock-acquire-timeout` (기본 3초) | **SCIM 쓰기 경로(관리 API 의 지정 요청 포함)에만 적용된다.** 락 획득 대기 한도 — 서버 안 줄에서 기다린 시간과 다른 서버와 겨룬 시간이 모두 든다. 넘으면 503을 돌려주고(`Retry-After` 는 쥔 쪽이 SCIM 쓰기면 2초, 재적재·동기화면 재시도 없이 바로 60초) IdP가 재시도한다(재시도 시점에는 락이 풀린 상태 위에서 처리된다). 획득 시도 하나는 `min(남은 한도, 1초)`(하한 200ms)에서 끊는다 — 스로틀로 매달린 시도 하나가 한도를 다 먹지 않게. 끊긴 시도는 결과를 모르므로 기다리지 않고 같은 토큰으로 다시 시도하고(서버에서 잡혔으면 그대로 다시 얻는다), 결과를 모르는 시도를 남긴 채 포기하면 그 토큰으로 반납을 한 번 보낸다. 끊긴 시도로 한도에 닿았거나 저장소 오류로 포기하면 쥔 쪽을 모르므로 `Retry-After` 는 기본 10초다. 재적재는 이 설정을 전혀 보지 않는다 — 재시도 자체가 없어 즉시 409다 |
| `dynamodb.lock-renew-interval` (기본 10초) | 락을 쥔 동안 리스를 갱신하는 주기 — SCIM 쓰기·재적재·동기화 모두. TTL보다 충분히 짧아야 한다. 갱신이 일시 오류(스로틀·네트워크)로 실패하면 짧게 쉬며 다시 시도하고, 마지막으로 성공한 갱신을 보낸 때에서 주기 두 번 안에 성공하지 못할 때만 멈춘다(만료가 보낸 때 + TTL 이라 TTL 전 여유는 늘 TTL − 2×주기다). 남이 가져간 것이 확인되면(토큰 조건 실패) 곧바로 멈춘다 |

**큰 변경도 락을 지키며 끝까지 간다.** 10만 명 조직 삭제처럼 오래 걸리는 SCIM 쓰기는 락을 쥔 동안 리스를 `lock-renew-interval`마다
갱신해 TTL(30초)을 넘겨도 끝난다. 그동안 다른 SCIM 쓰기는 503이고 IdP가 재시도한다. OpenFGA 쓰기 직전과 DynamoDB 커밋 직전에 리스를 늘
다시 확인하고(바뀐 튜플이 없어도), 확인이 실패하면 저장하지 않고 503이다 — 오래 멈춘 요청이 다른 인스턴스가 저장한 비활성화를 덮지 않는다.
IdP가 연결을 끊어도 그 변경은 커밋까지 마치고 락을 반납한다. 락 획득 응답을 잃어 SDK가 같은 요청을 다시 보내도 자기 락에 막히지 않는다.

**조직 삭제는 계산하지 않는다.** 조직 파티션을 한 번 읽어 멤버를 얻고, 상위 조직과 지정 연결(그 조직의 지정 상위, 그 조직을 상위로 지정한 하위 조직들)은 아이디만 읽는다. 그 조직을 언급하는 튜플을 Check 없이
"없으면 무시"로 지우고, DynamoDB는 묶어서(25개씩) 지우며 조직 META를 맨 마지막에 지운다 — 중간에 멈춰도 IdP의 DELETE 재시도가 남은 것을
마저 지운다. 일부만 지웠으면 줄을 지운 지정 연결의 아이템만 지우고 못 지운 것은 남긴다 — 재시도가 그것을 다시 읽어 남은 줄을 지운다. 멤버 전원 빼기·빈 교체도 빠지는 멤버는 Check·직원 읽기 없이 지운다.

**OpenFGA 요청은 동시에 보내되, 쓰기는 같은 단계 안에서만 동시에 보낸다.** Check·Write 묶음을 `openfga.request-concurrency`(기본 4)만큼 동시에 보낸다 —
Check 에는 단계가 없고, 쓰기 묶음만 아래 단계를 지킨다. 재적재·LDAP
동기화도 함께 빨라진다. OpenFGA가 버거우면 낮춘다. 차단기로 멈출 때 이미 나간 묶음은 결과를
기다려 세고 아직 안 나간 묶음만 보내지 않는다 — 락을 반납한 뒤에 늦게 떨어지는 쓰기가 없다. DynamoDB 묶음 요청(BatchGet·BatchWrite)은
처리 못 한 키를 다시 보내되 첫 요청을 포함해 5번까지 보내고(다시 보내기 4번, 100ms부터 두 배씩 쉰다), 그래도 남으면 실패한다.

**쓰기는 세 단계로 나가고 단계는 겹치지 않는다.** ① 조직의 상위 연결(`child`) 지우기, ② 직원 줄 — 한 직원의 지우기와 쓰기(옮기기·추가·빼기)를 같은 Write 요청에
담고, 한 요청에는 한도(`openfga.write-batch-size`, 100)까지 여러 직원이 들어간다, ③ 조직의 상위 연결 쓰기 순서다. 앞 단계의 묶음이 모두 끝난 뒤에야 다음 단계가 나간다. 인가 모델이 단조라서, 어느 시점에 멈춰도 앞 상태나 뒤 상태 어느 쪽도 주지 않는
권한을 가진 사람이 없다 — ①이 끝나면 조직 그래프는 (앞 ∩ 뒤)이고, ② 동안 각 직원은 줄이 모두 앞이거나 모두 뒤라 권한이 앞 이하이거나 뒤 이하이며, ③에서는 모든 직원이 이미 뒤에 있고 그래프는 뒤를
향해 자라기만 한다. 한 요청은 OpenFGA 가 원자적으로 반영하므로 조직을 옮기는 직원은 옛 조직에서 새 조직으로 한 번에 넘어간다(권한 공백도, 두 조직 동시 권한도 없다).
직원 한 명의 변경이 한도보다 많으면 그 직원만 여러 요청으로 나누는데, 그 직원의 지우기 조각은 ②에 두고 쓰기 조각은 ② 뒤·③ 앞에 따로 보낸다 — 지우기 조각이 모두 끝난 뒤에야
쓰기 조각이 나가고, ②에 실패가 있으면 쓰기 조각은 나가지 않으므로(아래) 옛 소속과 새 소속을 함께 갖는 순간이 없다. 그래서 코드의 단계 값
(`OpenFgaRelationTupleWriter.Phase`)은 넷이다 — `조직_지우기`(①), `직원`(②), `직원_넘침_쓰기`(②와 ③ 사이의 이 쓰기 조각), `조직_쓰기`(③). 넘침 조각이 없으면 셋째는 비고 세 단계와 같다.
이 보장은 **쓰기 한 번(`apply`) 안의 것이다.** 서로 다른 쓰기 사이에는 단계가 없다 — 재적재와, 기록 전에 멈춘 뒤·기준선이 없는 첫 회차의 LDAP 동기화는 있어야 할 줄을 먼저 다 쓰고 나서 장부의
나머지를 지우므로 그 사이 옮기는 직원이 두 조직의 권한을 함께 갖는다(인가 공백을 두지 않으려고 고른 틈이다). SCIM 커밋의 "보류 줄 → 멤버 줄 → 풀린 줄"도 서로 다른 쓰기다.

**앞 단계에서 줄이 하나라도 실패하면(차단기가 서지 않았어도) 뒤 단계는 지우기만 보내고 쓰기는 보내지 않는다.** 실패한 배치는 줄이 하나라도 실패한 배치다 — 거절(400)을
쪼개다 한 줄만 거절된 배치도 포함한다. 실패는 제 단계의 나머지를 막지 않는다. 뒤 단계의 지우기는 늘 보낸다 — 인가 모델이 단조라 지우기는 권한을 줄이기만 하고, 막으면 사용
중지·퇴사자의 회수가 한 회차 늦는다. 보내지 않은 쓰기는 "앞 단계 실패로 보내지 않음"으로 실패에 세고, 쓰기 한 번에 경고 한 줄(실패한 단계, 보내지 않은 쓰기 줄 수)을 남긴다.
차단기는 이것을 세지 않는다 — 실패 하나 뒤에 쓰기만인 묶음이 여럿 와도 `FAILED` 로 바뀌지 않는다. 차단기가 섰으면 차단기가 이긴다 — 남은 묶음은 지우기까지 "연속 실패로 보내지 않음"이고
차단기의 "보내지 않은 수"에 든다. 차단기가 서지 않았으면 그 회차는 실패가 담긴 결과로 끝나 실행 기록이 `PARTIAL` 이고, 차단기가 서면 지금처럼 중단되어 `FAILED` 다.
까닭: 남은 ① 지우기 위에 ② 직원 이동이 떨어지거나, 남은 ② 위에 ③이 아직 옮기지 못한 직원에게 권한을 주지 않게 한다. **비용이 있다.** 영구히 거절되는 줄 하나(예: 형식이 틀린 id)가
데이터를 고치기 전까지 매 동기화마다 뒤 단계의 부여를 막는다 — 첫 적재라면 하위 조직 연결 쓰기 전부, 곧 상위 조직으로의 롤업 전체다. 회수는 막지 않는다. 일부러 fail-closed 로 골랐다.
한계가 둘이다. 조직의 상위를 바꾸는 줄은 ①·③으로 갈려 한 요청이 아니라서 그 사이 구성원이 새 상위의 권한을 얻기 전에 옛 상위의 권한을
잠시 잃는다(줄어드는 쪽이라 새지 않는다). 직원 한 명의 변경이 `openfga.write-batch-size`(100)보다 많거나 OpenFGA 가 요청을 거절(400)해 쪼개 보내면 그 직원은 원자적이지 않다 —
나뉜 직원은 지우기 조각이 먼저 나가 잠시 옛 소속도 새 소속도 없을 수 있다(줄어드는 쪽이다).

**재적재가 도중에 리스를 잃으면 중단하고 `FAILED`로 기록한다.** 갱신이 토큰 조건에서
실패했다는 것은 이미 다른 인스턴스가 락을 가져갔다는 뜻이고, 일시 오류가 마지막 성공에서 주기(`lock-renew-interval`) 두 번 넘게 이어지면 곧 리스가 만료돼 남이 가져갈 수 있다. 이미 나간 쓰기·지우기를 무를 방법은 없지만,
실행 기록은 사실대로 남긴다 — `SyncRun`은 운영자가 가진 유일한 신호이고,
반쯤 맞춘 장부 위로 남의 쓰기가 들어왔을지 모르는 실행을 `SUCCEEDED`로 남기면
"`mode=tuples`를 한 번 더 돌려야 한다"와 "할 일 없다"가 구별되지 않는다.

이 락은 완벽한 상호 배제를 보장하지 않는다(반납 자체의 실패, 커밋 직전 확인과 커밋 사이에 30초 넘게 멈추는 경우 등 좁은 틈이 있다) —
그 틈은 막지 못해도 **세기는 한다**. 아래 락 지표와 어긋남 지표가 그 역할이다.

| 지표 | 종류 | 의미 |
|---|---|---|
| `scim.lock.wait` | Timer | 락을 잡거나 포기하기까지 기다린 시간(서버 안 줄에서 기다린 시간 포함). 꼬리가 길어지면 `lock-acquire-timeout`을 다시 볼 때다 |
| `scim.lock.contended` | Counter | 한 번이라도 다른 쪽에 밀린 획득. 꾸준히 오르면 전역 락의 직렬화 비용이 실제로 발생하고 있다는 뜻이다(설계 §4.1의 재검토 신호) |
| `scim.lock.lease_lost` | Counter | 쥐고 있어야 할 리스를 잃었다 — 작업·쓰기 도중 갱신 실패(토큰 조건 실패, 또는 일시 오류가 한도를 넘김), 쓰기 직전·커밋 직전 재확인 실패, 반납 실패. **응답에 흔적이 없거나(반납 실패) 503 뿐이다.** 0이 아니면 락이 TTL만큼 묶였거나 두 인스턴스가 겹쳤을 수 있다 |

`scim.lock.contended`·`scim.lock.lease_lost` 는 기동 때 0 으로 만들어 둔다. 재적재·초기화의 작업 락 획득도 조건 실패만 경합으로 센다 — DynamoDB 장애는 세지 않는다(`SyncJobs`).

**`scim.drift.detected`(Counter, 태그 `kind=extra|missing`)** — SCIM 쓰기 경로는 델타를
계산할 때 이미 OpenFGA에 `Check`를 던져 **실제 있는 튜플**을 얻는다. 여기에 상태(DynamoDB)가
요구하는 **있어야 할 튜플**을 나란히 두면, 둘이 다른 것 자체가 어긋남이다 — 별도 스캔 없이
쓰기 경로가 지나가면서 알려준다. `kind=extra`는 있어선 안 될 튜플(예: 퇴사자의 잔여 권한),
`kind=missing`은 있어야 하는데 빠진 튜플이다.

이 값이 계속 오르면(0이 아니면) **`POST /admin/sync/rebuild?mode=tuples`로 재적재를 실행하라**는
신호다 — 다만 이 지표는 "누군가 다시 건드린 리소스"에서만 드러난다. 아무도 건드리지 않은
어긋남은 아래 `scim.archive.drift` 가 하루 한 번 본다.

**`scim.archive.drift`(Gauge, 태그 `kind=extra|missing`)와 `scim.archive.drift.observed`(Gauge)** — 하루 아카이빙이 상태 전체와 Check 결과를 비교해 센 어긋남이다(설계 2026-10-20 §6.4).
Prometheus 이름은 `scim_archive_drift{kind}`·`scim_archive_drift_observed` 다. 쌓는 카운터가 아니라 **마지막 비교의 값**이다. `kind=extra` 는 장부에 있지만 상태가 요구하지 않는 줄 —
끝나지 않은 회수다 — 이고, `kind=missing` 은 상태가 요구하는데 장부에 없는 줄이다. **값은 복구 전 비교 시점의 수다.** 아카이빙은 남은 줄(`extra` 의 직원 줄)을 이어서 지우므로, 한 번 보인
`extra` 는 대개 이미 지운 것이고 다음 아카이빙에서 0 으로 내려온다. 이어서 남아 있으면 지우지 못한 회수다. 쓰기 경로의 `scim.drift.detected` 는 이 복구가 올리지 않는다 — 같은 줄을 이 게이지가 센다.
`observed` 는 이 인스턴스가 마지막으로 비교한 시각(epoch 초)이고, 비교한 적이 없으면 NaN 이다. **게이지는 인스턴스마다 따로다** — 하루 아카이빙은 클러스터에서 한 대만 돌려
그 대만 갱신하고 다른 대는 낡은 값(시작 값 0)을 쥔다. 그래서 경보는 `observed` 가 최근인 계열만 본다. "최근"의 창은 **32시간**이다.

**창의 셈 — 설정을 바꾸면 다시 한다.** `observed` 는 아카이빙이 비교를 마친 시각이다(저장·복구 전). 아카이빙은 하루 창(`sync.archive-cron` 기본 `0 0 3-8 * * *`, 서버 시간대)에서
성공할 때까지 매시 시도하고, 한 번은 기한(`sync.job-timeout` 기본 30분) 안에 끝난다. 그래서 하루의 비교는 03:00~08:30 사이에 있다. 이웃한 두 날의 비교 간격은
가장 짧으면 18.5시간(08:30 → 다음 날 03:00)이고, **가장 길면 29.5시간**이다 — 앞날 03:00 첫 시도에서 성공하고, 다음 날은 03~07시 시도가 모두 비교 전에 실패하거나
재적재로 건너뛰어 08:00 마지막 시도가 08:30 직전에 비교한 경우다. 서버 시간대에 일광 절약 시간이 있으면 한 시간 더(30.5시간)다. 창 32시간은 이 최대를 넘고, 남은 1.5시간은
스크레이프 간격과 인스턴스 사이 시계 어긋남 몫이다. 창은 이 최대보다 길고 아래 `for`(36시간)보다 짧아야 한다.

```promql
# 아카이빙이 본 남은 회수가 이틀 연달아 보인다 — 32시간 안에 비교한 인스턴스의 계열만 모아 가장 큰 값을 본다(경보 규칙의 for: 36h)
max(
  scim_archive_drift{kind="extra"}
    and on(instance) ((time() - scim_archive_drift_observed) < 32 * 3600)
) > 0
```

`observed` 에는 `kind` 라벨이 없어 `on(instance)` 로만 맞춘다. 창(32시간)을 `for`(36시간)보다 짧게 둔 까닭: 하루 보인 남은 줄은 그날 아카이빙이 지우므로, 다음 날 같은 인스턴스가 0 을
관찰하면 곧바로, 다른 인스턴스가 관찰하면 그 계열이 창 밖으로 나갈 때(관찰 뒤 32시간) 이 식이 거짓이 된다 — 길어야 32시간만 참이라 울리지 않는다. 이틀 연달아 보이면 두 관찰의 간격(18.5~29.5시간)이
창보다 짧아 참이 끊기지 않고 36시간 뒤 울린다 — 인스턴스가 번갈아 돌아도 그렇다. 창이 `for` 이상이면 이미 지운 남은 줄에도 울리고, 창이 간격의 최대보다 짧으면 이틀 연달아 보여도 참이 끊겨
울리지 않을 수 있다.

```promql
# 상태가 요구하는데 장부에 없는 줄이 이틀 연달아 보인다 — 위와 같은 모양, 같은 창(경보 규칙의 for: 36h)
max(
  scim_archive_drift{kind="missing"}
    and on(instance) ((time() - scim_archive_drift_observed) < 32 * 3600)
) > 0
```

`missing` 은 `extra` 와 달리 아카이빙이 고치지 않아 사람이 풀어야 한다. 까닭: 비교에 쓴 상태는 락 밖에서 읽은 것이라 낡았을 수 있다 — 직원 삭제가 OpenFGA 에서는 끝났는데 레코드 삭제 커밋이 실패하면
상태는 활성에 소속 그대로인데 줄이 없고, 이것을 상태대로 쓰면 지운 직원이 되살아난다. 그래서 빠진 줄은 게이지로만 낸다. 예컨대 재활성화(`active` false → true)의 OpenFGA 쓰기가 실패하면 상태는 이미 활성이라,
대상을 다시 읽어 차이만 보내는 IdP 는 다시 보내지 않고 그 직원을 건드리는 다음 쓰기가 올 때까지 줄이 빠진 채로 남는다. 울리면 빠진 줄이 지운 직원 것이 아닌지 확인한 뒤
`POST /admin/sync/rebuild?mode=tuples` 로 상태가 요구하는 줄을 다시 쓴다.

복구가 지우지 못하는 `extra` 도 있다 — 조직 연결 줄(`child`)과, 직원 레코드가 이미 없는 멤버 줄(`direct_member`)이다. 복구는 레코드가 있는 직원의 줄만 지우므로 이런 줄은 `extra` 로 계속 남아 위 첫 경보가
울린다. 처방은 같다 — `mode=tuples` 재적재가 장부를 훑어 지운다.

아카이빙이 아예 돌지 않는 것은 다음 식이 잡는다.

```promql
# 어느 인스턴스도 32시간 안에 비교한 적이 없다 — 아카이빙이 멈췄다(경보 규칙의 for: 1h). 창은 위 셈과 같다
time() - max(scim_archive_drift_observed) > 32 * 3600

# 값이 없다(NaN 이거나 계열이 사라짐) — 비교한 적이 한 번도 없다. 재시작 뒤 첫 비교(다음 하루 창, 늦으면 약 29.5시간 뒤)까지는 NaN 이므로 길게 둔다(경보 규칙의 for: 36h)
absent(max(scim_archive_drift_observed) > 0)
```

NaN 과의 비교는 늘 거짓이라 첫 식은 비교한 적이 없을 때 조용해진다 — 둘째 식이 막는다. 울리면 `GET /admin/sync/runs` 의 `trigger=ARCHIVE` 기록(실패하면 `FAILED`, 재적재 중이면 `ABORTED`)을 본다.

**`scim.patch.ignored`(Counter, 태그 `attribute`)** — 직원 PATCH 가 받아서 버린 RFC 속성이다. 태그 `attribute` 는 RFC 이름 또는 `other` 다. 꾸준히 오르는 이름이 있으면 IdP 매핑에서 빼도 된다는 신호다.

**`scim.revocations`(Counter, 태그 `kind`)** — SCIM 쓰기가 **커밋한** 회수다. Prometheus 이름은 `scim_revocations_total{kind}` 다. 상태 쓰기가 성공한 뒤에 세므로 장애 중
IdP 재시도는 남은 것만 센다. 대량 회수(IdP 의 잘못된 매핑·대량 퇴사)를 막지 않고 보이게만 한다 — 시간 창으로 막으면 정당한 회수가 늦어진다.

| `kind` | 언제 | 한 번에 |
|---|---|---|
| `deactivate` | `active` 가 true → false 로 저장됐다(삭제가 일부 실패해 비활성으로 남긴 경우 포함) | 1 |
| `delete_user` | 직원 레코드를 지웠다 — 그때 활성이던 직원만 | 1 |
| `remove_member` | 조직에서 직원 멤버를 뺀 것이 커밋됐다(PATCH remove, PUT·replace 로 빠짐) | 뺀 직원 멤버 수 |
| `delete_group` | 조직 삭제가 커밋됐다 | 지운 직원 멤버 수 |

**세는 단위가 직원 수와 꼭 같지는 않다.** 직원 하나를 두 번 세지 않는 것은 `deactivate` 와 `delete_user` 사이뿐이다(비활성으로 남긴 뒤 DELETE 재시도가 지우면 `delete_user` 로 세지 않는다).
`remove_member`·`delete_group` 은 빠진 직원 멤버 줄을 세므로 이미 비활성인 직원(권한이 원래 없던 줄)도 들고, 비활성화된 직원이 뒤에 조직에서 빠지면 두 `kind` 에 함께 든다.
하위 조직 멤버와, 직원을 지우며 함께 빠지는 소속은 세지 않는다.

```promql
# 예 — 지난 1시간의 회수가 지난 7일 시간당 평균의 5배를 넘고 100건 이상이다. 배수·바닥은 배포의 평소 값에 맞춘다
sum(increase(scim_revocations_total[1h])) > 5 * sum(increase(scim_revocations_total[7d])) / (7 * 24)
  and
sum(increase(scim_revocations_total[1h])) > 100
```

인스턴스마다 따로 세므로 `sum` 으로 모은다. 계열 넷은 기동 때부터 0 으로 있다 — 그래서 기동 직후의 첫 대량 회수도 `increase()` 에 잡힌다. 울리면 IdP 프로비저닝 로그와 직원·조직의 변경 이력(`GET /admin/employees/{employeeId}/history`)으로 의도한 회수인지 본다.

**`scim.writes.unsourced`(Counter, 태그 없음)** — 조직 쪽 쓰기가 **원천 없는 줄**을 남겼을 수 있는 요청 수다(설계 2026-11-11 U5). 원천 없는 줄은 장부에 있을 수 있는데
저장된 상태가 요구하지 않는 부여 줄이다 — 요청이 줄을 쓴 뒤 그 원천(멤버 행, 지정)을 저장하지 못하면 생긴다. 하루 아카이빙은 상태의 멤버십에서 후보를 뽑아 이 줄을 보지 못하고,
다음 쓰기도 저장된 상태로 그림을 만들어 지우지 못한다. 재적재(`mode=tuples`)만 지운다. Prometheus 이름은 `scim_writes_unsourced_total` 이다. 줄 수가 아니라 요청 수를 세고,
요청 하나에 많아야 1 오른다. 조직 쪽 쓰기가 다음 가운데 하나로 끝나면 센다.

- **커밋에 닿지 못하고 끝났다** — 리스 상실, 차단기 중단, 쓰기 오류, 커밋 오류(되지우기 직전의 리스 상실도 여기다). 그리고 보냈을 수 있는 부여 줄 가운데 상태가 요구하지 않는 줄이 있다.
  보냈을 수 있는 줄은 쓴 줄, 결과를 모르는 쓰기, 리스 상실로 끊긴 묶음의 아직 알려 오지 않은 쓰기다. 커밋하지 못했으면 변경 전 상태로 본다. WARN 한 줄이 남는다 —
  `조직 '{groupId}' 의 쓰기가 커밋에 닿지 못하고 끝나({사유}) 원천 없는 줄 {N}개가 남았을 수 있다 — 같은 요청이 다시 와 성공했는지 보고, 아니면 재적재(mode=tuples)를 건다`.
  사유는 오류의 클래스 이름이거나 `리스 상실로 취소` 다. 지정이면 `groupId` 는 하위 조직이다.
- **되지우기가 실패했다** — 결과에 실패가 담겼거나 리스 상실이 아닌 오류로 끝났다. WARN 은 `{대상} '{groupId}' 의 줄을 {N}개 지우지 못했다 — 재적재(mode=tuples)가 지운다`(실패가 담김)
  또는 `{대상} '{groupId}' 의 줄 {N}개를 되지우지 못했다 — 재적재(mode=tuples)가 지운다`(오류)다. `{대상}` 은 경로마다 `저장하지 못한 새 조직`·`넣기를 저장하지 못한 조직`·`지정을 저장하지 못한 조직` 이다.

세지 않는 것: 성공, 커밋과 되지우기를 마친 부분 실패, 확정 실패뿐인 결과(거절, 보내지 않은 쓰기), Check 오류와 쓰기 직전 리스 확인 실패(쓰기 전이다),
원천이 있는 줄만 보낸 요청(같은 상위로 다시 건 지정, 기존 멤버의 어긋남을 고친 쓰기), 직원 쪽 쓰기, 조직 DELETE. 거짓 경보가 재적재(몇 분 동안 SCIM 쓰기 503)를 부르지 않게 한다.
WARN 에는 `externalId` 를 싣지 않는다. 커밋에 닿지 못한 WARN 은 예외를 붙이지 않고, 되지우기 오류 WARN 은 예외를 붙인다. 카운터는 기동 때 0 으로 만들어 둔다 — `scim.revocations` 와 같은 까닭이다.

```promql
# 예 — 지난 1시간에 원천 없는 줄을 남겼을 수 있는 조직 쓰기가 있었다
sum(increase(scim_writes_unsourced_total[1h])) > 0
```

울리면 이 순서로 한다.

1. WARN 의 조직 id 로 IdP 프로비저닝 로그를 본다. 지정이면 지정 스크립트의 503 을 본다.
2. 같은 요청이 그 뒤 성공했으면 끝이다 — 다시 온 요청의 Check 기준선이 남은 줄을 보고 원천을 저장한다.
3. 아니면 한가한 때 `mode=tuples` 를 건다.

**OpenFGA 쓰기 장애 중에는 함께 오른다.** 재시도를 다 쓴 일시 오류는 결과를 모르는 실패라, 그동안 멤버를 넣은 조직 쓰기는 정말로 줄을 남겼을 수 있다. 되지우기도 같은 장애로
실패하기 쉽다. 장애가 끝나고 IdP 재시도가 돈 뒤 `mode=tuples` 를 한 번 거는 것이 대응이다. 카운터는 맞았는지 모른다 — 같은 요청이 뒤에 성공해 줄에 원천이 생겨도 내려가지 않는다.
리스 상실로 끊긴 묶음은 실제로 반영됐는지 몰라 센 요청이 줄을 남기지 않았을 수도 있다(위쪽 어림). 인스턴스마다 따로 세므로 `sum` 으로 모은다.

## 불변 id 로 옮기기

튜플의 id 가 이름에서 불변 id 로 바뀌었다. 옛 id(`user:kim`)와 새 id(`user:<UUID>`)는 전혀 달라 기존 배포는 한 번 다시 시작해야 한다.
운영 배포 전이라 이관 코드는 만들지 않았다.

- **app-scim** — 기존 데이터의 id 는 `userName` 에서 온 값이라 쓸 수 없다. `POST /admin/sync/rebuild?mode=wipe&confirm=<테이블명>` 으로
  장부와 조직도를 비운 뒤 IdP 에서 프로비저닝을 처음부터 다시 건다(위 "⚠️ `mode=wipe`는 되돌릴 수 없다"). DynamoDB 테이블과 OpenFGA store 를 새로
  만들어도 된다.
- **app-ldap** — 첫 동기화에서 모든 id 가 바뀌어 옛 튜플 전부가 지울 대상이 되고 삭제 가드가 멈춘다. 첫 동기화를
  멈춘 회차의 `guardHold.lines.total` 을 보고 `POST /admin/sync/full?force=true&maxDeletes=N`(작은 여유를 둔 N, 위 "강제 실행은 확인한 수까지만")으로 한 번 넘긴다. 테이블과 store 를 새로 만들어도 된다. 테이블만 새로 만들고 옛 store 를 두면 첫 동기화가 장부를 훑어 옛 id 줄을 지우려 하고
  같은 가드에 걸린다(위 "테이블만 다시 만들고 OpenFGA store 는 두면") — 이때도 `force=true&maxDeletes=N` 이다.

권한을 묻는 앱이 옛 id 를 저장해 두었다면 위 "조회 API"로 새 id 를 다시 얻는다.

## 테스트

```bash
./gradlew test        # 규모 테스트를 뺀 전부 — 평소에 돌린다
./gradlew scaleTest   # 규모 테스트만 — 머지 전에 돌린다
```

**규모 테스트는 기본 `test` 에서 빠진다.** 약 5,000명 조직도(또는 10만 명 데이터)와 Testcontainers 를 띄우는 21개 클래스(`@ScaleTest`
가 붙은 것)가 전체 시간의 대부분을 차지해서다 — `scaleTest` 한 번에 약 16~19분 걸렸다(2026-10-28 머지 전 두 번 실행, 89건). 실제 OpenLDAP 시험을 더한 뒤 2026-12-04 에는 18분 33초(21개 클래스, 91건)였다. 그래서 `./gradlew build`·`check` 도 규모 테스트를 돌리지
않는다. **대신 브랜치를 머지하기 전에는 `scaleTest` 까지 반드시 돌린다** — CI 가 아직 없어 이 약속이 규모
테스트가 도는 유일한 자리다. 새 규모 테스트를 만들면 클래스에 `@ScaleTest` 를 붙인다.

Docker가 필요하다. DynamoDB Local과 OpenFGA는 Testcontainers로, LDAP은 대부분 UnboundID 임베디드
서버로 띄운다(서버의 의미가 결과를 바꾸는 계약 시험·규모 시험만 실제 OpenLDAP 컨테이너). `app-ldap`의 `LdapSyncEndToEndTest`는 이 셋을 모두 띄운 뒤 관리 API를 통해서만
시스템을 구동해, LDAP → 도메인 → 튜플 → OpenFGA/DynamoDB 전 구간이 실제로 이어지는지 확인한다 —
개별 모듈 단위 테스트가 전부 통과해도 결선이 틀리면 아무것도 동작하지 않기 때문이다.
`app-scim`의 `ScimEndToEndTest`도 같은 방식으로, SCIM 요청을 HTTP로 실제 보내 롤업·비활성화·
조직 삭제·아카이빙까지 순서에 의존하는 시나리오로 확인한다. `app-scim`의
`ScimDriftHealingEndToEndTest`는 경합이 남겼을 잔여 튜플(퇴사자의 잔여 권한)을 OpenFGA에
직접 심어 두고, 그 다음 SCIM 쓰기 한 번이 그 튜플을 실제로 걷어내는지 확인한다 — 타이밍에
기대 경합 자체를 재현하는 대신 경합이 남길 결과를 직접 심어 결정적으로 만든다. `app-scim`의
`AdminQueryEndToEndTest`는 SCIM으로 만든 데이터를 조회 API로 검증하고, OpenFGA 튜플을 직접
지워 `shouldHaveAccess`와 `openFgaCheck`가 실제로 갈리는지까지 확인한다 — 조회 API가 존재하는
이유 그 자체다. `app-ldap`의 `AdminQuerySmokeTest`는 같은 공유 모듈이 app-ldap 컨텍스트에서도
자동설정으로 잡히는지만 확인한다.

**조직 계층 지정(설계 2026-11-04)은 끝단 시험 하나가 본다.** `app-scim` 의 `ScimHierarchyEndToEndTest` 는 IdP 가 평평한 조직만 보낸 뒤 지정을 걸면 상위 조직 Check 가
참인지, SCIM 에는 지정이 보이지 않고 이력에 `HIERARCHY_REQUEST` 가 남는지, IdP 의 멤버 전체 교체·튜플 재적재·상위 조직 삭제·지정 없애기·`mode=wipe` 를 지나는 동안
지정이 지켜지거나 정리되는지, 관리 API 의 400·404·409 를 본다. 락 경합의 503 + `Retry-After` 는 `OrganizationHierarchyControllerTest` 가 본다.

**회수 수렴(설계 2026-10-20)은 끝단 시험 둘이 본다.** `app-ldap` 의 `LdapRevocationConvergenceEndToEndTest` 는 줄이 이미 들어 있는 store 와 새 테이블로 첫 동기화를 걸어 목표 밖의 줄(Check)이
지워지고 "기준선 없음" 메모와 직원별 이력이 남는지, 1,200바이트 `description` 조직이 있어도 동기화가 두 번 모두 성공하고 조직 상세가 200 인지 본다. `app-scim` 의
`ScimRevocationConvergenceEndToEndTest` 는 비활성 직원에게 `direct_member` 줄을 직접 다시 써 두고 하루 아카이빙(빈 호출)이 그 줄을 지우는지(Check), 기록 메시지와 `scim.archive.drift`·
`scim.archive.drift.observed` 게이지가 맞는지 본다.

**앱 시험도 보안 필터를 운영과 같은 구성으로 탄다(설계 2026-10-28 §8).** 바뀌는 것은 키를 어디서 받느냐뿐이다. 두 앱의 test 프로필(`test.auth.fixed-key: true`)은
web-security testFixtures 의 시험 키로 검증하고(발급자 `https://auth.test`), 실행 중인 서버에 묶인 `WebTestClient` 는 일곱 범위를 모두 가진 `test-client`
토큰을 기본 머리로 싣는다 — 그 요청의 행위자는 `client:test-client` 다. 범위·만료·발급자를 바꾼 토큰은 `TestTokens.발급한다`, 다른 키로 서명한 토큰은
`TestTokens.다른_키로_발급한다` 로 만든다. 시험 OpenFGA 는 키 `test-openfga-key` 로 뜬다(`Containers.openFga()`). 진짜 app-auth 가 발급한 토큰은 app-scim 의
`RealAuthServerEndToEndTest` 가 본다 — 같은 JVM 에 app-auth 를 띄워 SCIM 쓰기와 관리 API 가 통과하고 행위자가 남는지, 키를 바꿔 다시 띄우면 옛 토큰이 401 인지.

**id 가 바뀐 뒤의 테스트.** app-ldap 의 test 프로필은 이름 기반 id(groupOfNames `uid`/`cn`, DIT `uid`/`ou`)를 명시해 기존 e2e·규모 테스트가
그대로 돈다. 기본값 `entryUUID` 는 connector-ldap 의 `ImmutableIdentifierTest`, app-ldap 의 `LdapImmutableIdEndToEndTest`(groupOfNames)·
`LdapDitImmutableIdEndToEndTest`(DIT)·`LdapEntryUuidScaleTest` 가 본다(개명이 같은 id 라 삭제 가드에 걸리지 않는 것 포함). 규모 테스트는
groupOfNames 만 `entryUUID` 로 돈다 — DIT 의 `entryUUID` 는 e2e 까지만 있다. SCIM 요청 하네스(connector-scim 의 testFixtures)는 `ScimIdBook` 으로 OrgChart 의 id 와
서버가 발급한 id 를 번역한다. SCIM 에서는 IdP 가 받은 `id` 로만 참조할 수 있어, 멤버를 늦게 도착시키던 시나리오는 Entra 의 순서(빈 조직 → 직원 →
멤버 PATCH)로 다시 썼다.

**포트가 겹쳐도 엉뚱한 곳과 통신하지 않는다.** macOS 에서는 같은 포트 번호를 "127.0.0.1 전용" 리스너(IntelliJ 등
개발 도구가 여럿 연다)와 "모든 주소" 리스너가 함께 쓸 수 있고, `localhost` 로 가는 연결은 전용 쪽이 받는다. 그래서
테스트가 가끔 IntelliJ 의 404 나 엉뚱한 프로그램의 응답(DynamoDB 가 HTTP 999)을 받고 실패했다. 두 가지로 막는다.
테스트 서버는 `127.0.0.1` 에만 연다(`application-test.yml` 의 `server.address`) — 운영체제가 이미 쓰이는 번호를 주지 않는다.
컨테이너는 한 정의(core testFixtures 의 `Containers`)만 쓰고, 그 서비스만 주는 응답(OpenFGA `SERVING`, DynamoDB
`MissingAuthenticationToken`)을 확인한 뒤에 시작된 것으로 본다 — Docker Desktop 은 호스트 포트를 VM 안에서 골라 macOS
쪽 사용 여부를 모르므로, 가짜가 답하면 컨테이너를 새로 띄워 새 포트를 받는다(최대 3번). 새 컨테이너 정의를 만들지 말고
`Containers.openFga()`·`Containers.dynamoDb()` 를 쓴다.

## 요구 버전

**OpenFGA 서버 v1.10.0 이상**이어야 한다. `on_duplicate` / `on_missing` 멱등 옵션이 그
버전부터 제공되며, 이것이 없으면 재적재와 재실행이 배치 단위로 통째로 실패한다.

**OpenFGA Check 캐시를 켜도 된다.** 이 서버가 부르는 Check·BatchCheck 는 `HIGHER_CONSISTENCY` 로 캐시를 우회한다 — 쓰기 전 기준선이
캐시된 답이면 넣고 곧바로 뺀 멤버의 튜플이 안 지워지기 때문이다. 권한을 묻는 다른 앱의 Check 는 캐시를 그대로 쓴다.
(`HIGHER_CONSISTENCY` 는 OpenFGA v1.5.7 부터 있다 — 위 v1.10.0 요구에 포함된다.)
