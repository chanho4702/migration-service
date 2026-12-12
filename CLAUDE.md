# migration-service 작업 규약

루트 `C:/MSA_TEMPLATE/CLAUDE.md`를 먼저 따른다.

## 이 서비스는 무엇인가

컨플루언스 설치형(Server/DC)·노션 원본을 읽어 우리 위키로 옮기는 **이관 엔진**이다. 위키에서
떼어 낸 이유는 하나다 — 이관은 제품이 아니라 도구이고, 위키가 그것을 품고 있으면 "위키를 쓰는
사람"이 이관 코드까지 배포하게 된다(설계 §0, `wiki-front/docs/superpowers/specs/2026-09-05-migration-service-split-design.md`).

**위키 도메인을 직접 만지지 않는다.** 문서·리비전·첨부·댓글·제한은 전부 위키의 내부 import
API(`/internal/wiki/import`)를 거친다. 이 서비스의 DB에는 위키 테이블도, 위키 id를 가리키는 FK도
없다. 대상이 아직 살아 있는지는 그때그때 import API로 조회해 판정한다.

## 포트

- 운영: `9170` (REST)
- dev 오프셋(+10000): `19170`

## 경계면

| 상대 | 방식 | 무엇 |
|---|---|---|
| wiki-backend | HTTP `/internal/wiki/import/**`, `X-Internal-Token` + `X-Actor-Id` | 문서·첨부·댓글·제한 쓰기, 검증 조회 |
| org-service | gRPC `CheckPermission`·`ListUserGrants`·`LookupMembers`·`LookupTeams` | 권한 판정, 원본 주체 대조 |
| alm-backend | HTTP `/internal/alm/import/**`, `X-Internal-Token`(`ALM_IMPORT_TOKEN`) + `X-Actor-Id` | Jira 이관의 이슈·댓글·첨부·관계 쓰기, 대조 |
| 원본 Jira Cloud·DC | HTTPS(아웃바운드) | 이슈·댓글·첨부·작업 기록 추출 |
| 원본 컨플루언스 DC | HTTPS(아웃바운드) | 페이지·첨부·댓글·이력 추출 |
| wiki-front `/admin/migrations` | 게이트웨이 `/api/migration/**` | 관리 화면 |

계약의 정본은 설계 문서 §2이고, 예시는 wiki-backend의
`src/test/resources/fixtures/import-api/*.json`이다. **필드를 바꾸려면 그 픽스처와 이 리포의
`FakeWikiImportServer`를 함께 바꾼다** — 한쪽만 고치면 계약이 조용히 갈라진다.

WorkTrack 쪽 계약은 alm-backend의 `src/test/resources/fixtures/alm-import-api/*.json`이 정본이고 이 리포에 같은 파일이 있다.
**한쪽을 바꾸면 두 리포의 픽스처를 함께 바꾼다** — `FakeAlmImportServer`가 요청 필드 이름을 픽스처와 대조해 다르면 400을 낸다.

## 장애 전파 (지키지 않으면 데이터가 조용히 빠진다)

- 위키에 닿지 못했다(연결 실패·타임아웃·5xx·429) → **재시도 가능한 단계 실패**(`WIKI_IMPORT_UNAVAILABLE`).
- 위키가 거부했다(4xx) → 비재시도 실패(`WIKI_IMPORT_REJECTED` / `WIKI_IMPORT_NOT_FOUND`).
- org가 닿지 않으면 권한 판정은 **503**, 주체 대조는 재시도 실패(`ORG_LOOKUP_UNAVAILABLE`).
- 그 밖의 org 실패는 **fail-closed** — 대조 못 한 제한 주체는 공개가 아니라 잡 요청자 단독이다(ADR-W14-07).
- 실패를 빈 결과로 삼키지 않는다. 삼키면 문서가 빠진 잡이 `COMPLETED`로 끝난다.

## 규칙 몇 가지

- **SSRF**: 원본이든 위키든, 응답이 알려 준 URL이나 리다이렉트를 따라가지 않는다. 주소는 설정된
  base + 고정 경로로만 만든다(`WikiImportProperties.resolve`, `ConfluenceDcClient`).
- **토큰은 로그에 남기지 않는다.** 원본 PAT도 내부 토큰도 응답 DTO에 싣지 않는다.
- **알림을 발행하지 않는다.** 500페이지를 옮기면서 구독자에게 500통을 보내지 않는다 — import API가
  검색 색인 이벤트만 쏘도록 되어 있고, 그 정책은 위키 쪽에 있다.
- 스키마 변경은 Flyway로만. `ddl-auto: validate`다.
- **새 오퍼레이션에는 `@Operation(summary)`를 단다.** `/v3/api-docs`를 문서 생성기가 긁어 가므로
  요약이 비면 "제목 없는 엔드포인트"가 레퍼런스에 실린다(`OpenApiDocsTest`가 먼저 깨진다).
  공통 규칙으로 안 잡히는 실패 코드는 `@ApiResponse`가 아니라 `@ApiFailures`로 선언한다 —
  `@ApiResponse`를 달면 springdoc이 성공 응답을 자동 생성하지 않아 2xx가 사라진다.

## Jira 이관 (`jira` 패키지)

- 원장이 따로다(`jira_import_*`, V12). 위키 원장·워커에 Jira를 끼워 넣지 않는다.
- 검색·이슈 응답에 딸려 오는 댓글은 일부다. 댓글은 전용 주소로 끝까지 읽는다.
- `visibility`·`jsdPublic=false`·`sd.public.comment` 댓글은 **옮기지 않는다**. 옮기면 정보 노출이다.
- 첨부 주소는 우리가 만든 고정 경로만 쓴다(클라우드 `redirect=false`, DC `/secure/attachment`). 응답의 `content`는 무시한다.
- 짝짓지 못한 사람은 id 0 + 원래 이름으로 보낸다. 실행한 관리자를 글쓴이로 넣지 않는다.
- 기다리면 되는 실패(429·WorkTrack/org 내려감)는 시도 횟수를 쓰지 않고, 토큰·대상 문제는 작업을 `PAUSED`로 세운다.
- 변경분 JQL의 하한은 훑기를 시작할 때 한 번 정한 절대 시각이다(지난 훑기 − 12시간 10분, UTC 표기). 상대 시각은 쪽마다 움직이고,
  딱 맞는 절대 시각은 토큰 주인의 시간대에 따라 이슈를 놓친다 — 둘 다로 바꾸지 않는다.
- 본문의 이슈 링크는 원장에 옮겨졌다고 적힌 이슈만 우리 주소로 바꾼다. 나머지는 원본 주소를 두고 `jira_import_body_link`에 적어,
  그 이슈를 옮긴 뒤 글을 한 번 더 처리한다.
- 작업을 멈추는 전이는 점유 토큰을 같은 트랜잭션에서 확인한다(`stopByStep`·`stopByIssue`). 잠금은 작업 → 이슈 순서다.

## 빌드/테스트

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-24"
.\gradlew.bat test --no-daemon
.\gradlew.bat bootJar --no-daemon
```

GitHub Packages(`com.platform:common-proto`·`common-starter`) 인증은 `GITHUB_TOKEN` env 또는
`~/.gradle/gradle.properties`의 `gpr.token`.

테스트는 가짜 원본 DC(`FakeConfluenceDcServer`)와 가짜 위키(`FakeWikiImportServer`) **둘 다 실제
HTTP 서버**로 띄운다 — 인터페이스를 목으로 갈아 끼우면 JSON 필드 이름·multipart 조립·상태 코드
해석이 전부 검증을 빠져나간다.

**DB 테스트는 전부 실제 PostgreSQL(Testcontainers)이다 — Docker가 필요하다.** 원장이 `job_id` 파티션·
`FOR UPDATE SKIP LOCKED`·부분 인덱스·문장 단위 트리거 집계(V3)라 H2로는 검증되지 않는다(H2 의존은 뺐다).
`application-test.yml`의 `jdbc:tc:` URL이 JVM 하나에 컨테이너 하나를 띄우고, 각 테스트는 `@BeforeEach`에서
`TestLedger.reset(jdbc)`로 비운다. 대용량(`@Tag("scale")` — 100만 행 원장, 50만 페이지 발견, 5GB 스트림)은
기본 `test`에서 빠지고 `.\gradlew.bat scaleTest --no-daemon`으로 돈다.

## 원장 규칙 (W1, 2TB 규모)

- 항목·첨부(blob)·이슈·파트·아카이브 색인은 `job_id` LIST 파티션이다. 파티션은 잡 INSERT 트리거가 만든다.
  직접 SQL을 쓰면 **WHERE에 job_id를 넣는다**.
- 점유·결과 반영·하트비트는 `MigrationLedger`의 네이티브 SQL(SKIP LOCKED 배치 claim, `claim_token` 펜싱)이다.
  잡 행을 잠그지 않는다. 진행 집계(`migration_job_counter`)는 테이블 트리거가 같은 트랜잭션에서 맞추므로
  따로 세지 않는다 — 상태 API·잡 마감은 집계만 읽는다(GROUP BY 금지).
- 속도 제한(429·503)·부모 대기는 `MigrationStageException.throttled/deferred` — 시도 횟수를 소모하지 않는다.
- 단계 산출물은 스테이징 볼륨의 gzip 파일(`MigrationPayloadStore`), DB에는 참조만.
- 원본 자격증명은 `MIGRATION_SECRET_KEY`로 암호화된다. 키가 없으면 토큰이 필요한 잡을 만들 수 없다(평문 폴백 없음).
- 공급자 확장 지점(발견기·handler·blob)은 `_workspace/migration-2tb/30_backend_contract.md` "E-1 엔진 내부 확장 지점".
