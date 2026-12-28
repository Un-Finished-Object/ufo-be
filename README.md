# UFO Backend

> 대체 실 추천받고 온라인 뜨친이랑 프로젝트 완성하기

UFO는 도안을 찾고, 대체 실을 고르고, 같은 도안을 만드는 사람들과 이야기를 나누는 과정을 돕는 뜨개 커뮤니티 서비스입니다.

* **서비스**: https://www.knit-ufo.co.kr
* **Instagram**: https://www.instagram.com/ufoknitting
* **Frontend**: https://github.com/Un-Finished-Object/ufo-fe

<img width="1350" height="1001" alt="og-ufo" src="https://github.com/user-attachments/assets/8929742f-6cbf-47b3-a6f1-d9cf9d0ecfb3" />

---

## 목차

- [주요 기능](#주요-기능)
  - [도안 탐색](#도안-탐색)
  - [대체 실 추천](#대체-실-추천)
  - [실시간 커뮤니티](#실시간-커뮤니티)
  - [사용자와 리워드](#사용자와-리워드)
  - [프로필 이미지 업로드](#프로필-이미지-업로드)
- [기술 스택](#기술-스택)
- [주요 설계](#주요-설계)
  - [OAuth2와 JWT 인증](#oauth2와-jwt-인증)
  - [도안 구매와 크레딧](#도안-구매와-크레딧)
  - [실시간 채팅](#실시간-채팅)
  - [이미지 업로드](#이미지-업로드)
- [로컬 개발](#로컬-개발)
  - [요구 환경](#요구-환경)
  - [저장소 복제](#저장소-복제)
  - [환경 변수 설정](#환경-변수-설정)
  - [로컬 서버 실행](#로컬-서버-실행)
  - [Docker Compose 실행](#docker-compose-실행)
- [개발 참여](#개발-참여)
- [프로젝트 구조](#프로젝트-구조)
- [API](#api)
- [오류 로그와 서버 상태](#오류-로그와-서버-상태)

---

## 주요 기능

### 도안 탐색

* 카테고리별 도안 목록과 키워드 검색
* 인기순과 최신순 정렬
* 관심사와 핏 조건을 반영한 도안 추천, 최대 30개 제공
* 도안 상세, 원작 실, 이미지 정보 제공
* 사용자별 도안 조회 기록과 조회수 관리
* 도안 찜 및 내 찜 목록 관리

### 대체 실 추천

* 도안에 사용된 원작 실 세트 조회
* 원작 실별 대체 실과 유사도 항목을 최대 15개 제공
* 사용자가 직접 등록한 대체 실 관리
* 대체 실 반응과 댓글 관리

### 실시간 커뮤니티

* 도안 구매자를 위한 기간별 채팅방 배정
* STOMP WebSocket 기반 실시간 메시지 송수신
* 답장, 메시지 삭제, 읽음 상태와 미확인 메시지 수 관리
* 사용자별 채팅방 즐겨찾기·숨김 설정
* 관리자용 미확인 채팅방 조회와 메시지 관리

### 사용자와 리워드

* Google·Kakao·Naver OAuth 로그인
* JWT Access Token 인증과 Refresh Token 재발급
* 회원가입, 프로필, 닉네임과 관심사 관리
* 출석 체크, 크레딧 적립·사용 내역 관리
* 채팅방과 대체 실 정보의 크레딧 기반 해금
* 친구 초대 코드 발급·등록과 쌍방 보상

### 프로필 이미지 업로드

* AWS S3 Presigned POST 발급
* 프로필 이미지용 객체 키 생성과 소유권 검증
* 파일 개수, 크기, 콘텐츠 타입과 객체 키 검증
* CDN URL 변환과 프로필 이미지 교체 후 객체 정리

---

## 기술 스택

| 구분 | 기술 |
| --- | --- |
| Framework | `Spring Boot 4` `Spring MVC` |
| Language | `Java 21` |
| Data | `Spring Data JPA` `Hibernate` `MySQL` |
| Security | `Spring Security` `OAuth2 Client` `JWT` |
| Realtime | `STOMP WebSocket` |
| Storage | `AWS S3` `CDN` |
| Validation | `Jakarta Validation` |
| Test | `JUnit 5` `Mockito` `MockMvc` |
| Build | `Gradle` `Asciidoctor` |
| Infra | `Docker` `Docker Compose` `GitHub Actions` |

---

## 주요 설계

### OAuth2와 JWT 인증

Google, Kakao, Naver OAuth2 로그인 뒤 Access Token과 Refresh Token을 발급합니다.

* Access Token은 REST API의 `Authorization: Bearer` 헤더로 전달
* Refresh Token은 HttpOnly Cookie로 관리
* 새 토큰에는 용도(`token_type`)와 로그인 식별자(`sid`)를 기록하며 REST와 STOMP는 Access Token만, 재발급 API는 Refresh Token만 받음
* HTTP 세션은 생성하지 않으며 로그인별 토큰 상태는 DB에서 관리
* Spring Security Filter에서 Access Token 검증 및 인증 정보 구성
* `@LoginUser` Argument Resolver로 현재 사용자를 Controller에 주입
* 일반 사용자와 관리자 API 권한 분리

REST API는 인증 실패 시 401, 권한 부족 시 403과 공통 `{data, error}` JSON을 반환합니다. `Accept` 헤더와 관계없이 로그인 화면으로 리다이렉트하지 않습니다.

JSON 형식이 잘못됐거나 필수 요청 본문이 없으면 400을 반환합니다. `POST /v1/auth/token/refresh`에 `refresh_token` 쿠키가 없으면 401을 반환합니다.

WebSocket 연결에서도 STOMP `CONNECT` 프레임의 Access Token을 검증합니다. 연결 후에도 메시지를 보내거나 받기 전에 로그인 상태를 확인하며, 무효화한 연결은 종료합니다. 프레임이 오가지 않는 연결도 기본 30초 간격으로 확인합니다.

로그아웃하면 해당 로그인에서 발급한 Access Token과 Refresh Token을 무효화합니다. 다른 기기의 로그인은 별도로 관리하며, 같은 사용자의 Bearer 토큰과 쿠키가 서로 다른 로그인을 가리키면 요청에 포함된 두 로그인만 무효화합니다. DB에 상태를 저장하므로 여러 서버와 재시작 후에도 적용되며, 토큰 원문은 저장하지 않습니다. 토큰이 모두 만료된 기록은 기본 1시간 간격으로 정리합니다.

`sid`가 없는 기존 Refresh Token은 최초 재발급이나 로그아웃에서 해시로 식별합니다. 기존 Access Token은 만료까지 허용하되 로그아웃에 제시된 토큰은 해시를 기록해 거부합니다. 제시되지 않은 다른 구형 Access Token은 특정 로그인에 연결할 정보가 없어 원래 만료 시각까지 유효합니다. `token_type`이 없는 토큰도 역할(`role`) 유무로 용도를 구분합니다. Bearer 헤더와 쿠키, 요청과 응답 형식은 바뀌지 않습니다. 세부 정책은 [로그아웃 토큰 무효화 설계](docs/design/logout-token-invalidation.md)를 참고하세요.

---

### 도안 구매와 크레딧

채팅방과 대체 실 정보는 크레딧을 사용해 해금합니다.

구매 요청이 들어오면 도안과 사용자 상태를 확인한 뒤 크레딧을 차감하고, 거래 내역과 해금 정보를 저장합니다. 채팅방을 구매하면 참여할 채팅방을 배정하고 해당 채팅방에서 쓸 닉네임도 만듭니다.

채팅 참여와 최근 참여 방 조회는 채팅 도메인에서 처리합니다. 채팅 구매 시 크레딧 차감, 거래, 해금과 참여를 하나의 트랜잭션으로 저장하고, 사용자, 도안, 채팅방 순서로 DB 락을 겁니다.

내 구매 프로젝트 목록은 대체 실 해금과 채팅 참여를 도안별로 합쳐 DB에서 10개씩 조회합니다. 정렬과 페이지 계산 기준은 [구매 프로젝트 조회 설계](docs/design/purchased-projects.md)를 참고하세요.

* 회원가입·출석·친구 초대를 통한 크레딧 적립
* 일반 적립에 대한 일일 한도 적용
* 사용자·도안·해금 유형별 중복 구매 방지
* 사용자 잔액과 크레딧 거래 내역 분리 저장
* DB 유일 제약과 비관적 락을 이용한 중복 요청 제어

거래 후 잔액(`balanceAfter`)은 현재 잔액에서 이후 거래 금액을 빼서 계산합니다. 기존 거래도 같은 방식으로 계산하며, 필터와 페이지는 잔액 계산 후 적용합니다. 거래 내역은 생성 시각과 ID 내림차순으로 정렬합니다.

---

### 실시간 채팅

채팅은 도안을 기준으로 만든 채팅방에서 진행합니다. 채팅방은 정해진 기간을 기준으로 나누고, 메시지 전송과 읽음 상태 갱신은 STOMP로 처리합니다.

* WebSocket endpoint: `/ws/chat`
* Client publish prefix: `/pub`
* Server subscribe prefix: `/sub`
* 메시지 전송: `/pub/chat/message`
* 읽음 상태 갱신: `/pub/chat/read`
* 채팅방 구독: `/sub/chat/rooms/{roomId}`

토큰이 없거나 유효하지 않으면 연결을 거부합니다. 일반 사용자는 참여한 활성 채팅방만 구독할 수 있으며, 관리자는 관리자 권한을 확인한 뒤 활성 채팅방을 구독할 수 있습니다. 클라이언트 전송은 위의 두 `/pub` 경로만 허용합니다. 권한 없는 구독이나 허용하지 않은 경로로의 전송은 STOMP `ERROR` 응답 후 연결을 종료합니다.

메시지는 앞뒤 공백을 제거한 뒤 유니코드 코드 포인트 기준 1,000자까지 저장합니다. 길이를 초과하면 저장하지 않고 원래 `clientMessageId`가 포함된 `INVALID_MESSAGE_TEXT` 오류 이벤트를 반환합니다. 정상 메시지는 DB 커밋 후 전송합니다.

성공 이벤트의 스냅샷은 메시지와 읽음 상태의 트랜잭션에 함께 저장합니다. 전송 실패나 서버 재시작 후에도
대기 기록을 찾아 방별 순서대로 재시도합니다. 전송 성공 후 상태 저장 전에 장애가 나면 중복될 수 있으며,
브로커 호출 성공이 구독자의 실제 수신을 보장하지는 않습니다.
재시도와 보관 정책은 [채팅 이벤트 재처리 설계](docs/design/chat-event-delivery.md)를 참고하세요.

이전 메시지 조회, 채팅방 설정 변경, 관리자 기능은 REST API로 제공합니다.

---

### 이미지 업로드

클라이언트는 백엔드가 발급한 Presigned POST 정보로 프로필 이미지를 S3에 직접 업로드합니다.

응답의 `uploadFields`를 이름과 값 그대로 `FormData`에 넣고, `file`을 마지막에 추가해 `presignedUrl`로 POST합니다. 태그는 `tagging` 필드의 XML에 포함되므로 별도로 URL 인코딩하지 않습니다.

* 지원 형식: JPEG, PNG, WebP
* 파일당 최대 크기: 10 MiB
* 요청당 최대 파일 수: 5개
* 프로필 이미지 목적과 객체 키 검증
* 저장된 객체 키를 CDN URL로 변환
* 프로필 변경 트랜잭션 커밋 후 이전 이미지 정리

회원가입과 프로필 변경 시 본인이 업로드한 이미지인지 확인합니다. 기본 이미지는 업로드 확인에서 제외하며, 파일이 없으면 400, S3 접근 오류면 503을 반환합니다.

태그 변경과 이전 이미지 삭제 작업은 프로필과 함께 DB에 저장하고 커밋 후 처리합니다. 실패한 작업은 서버 재시작 후에도 재시도하며, 현재 이미지와 기본 이미지는 삭제하지 않습니다.

---

## 로컬 개발

### 요구 환경

* JDK 21
* MySQL 8
* Docker 및 Docker Compose — 컨테이너로 실행하는 경우

### 저장소 복제

```bash
git clone https://github.com/Un-Finished-Object/ufo-be.git
cd ufo-be
```

### 환경 변수 설정

프로젝트 루트의 `.env.example`을 `.env`로 복사하고 DB 비밀번호와 OAuth Client ID·Secret 등을 개발 환경에 맞게 설정합니다. `application-dev.yml`, `application-prod.yml`, `application-test.yml`은 저장소에 포함되어 있습니다.

```bash
cp .env.example .env
```

PowerShell에서는 다음 명령을 사용할 수 있습니다.

```powershell
Copy-Item .env.example .env
```

`.env`의 `change-me`, `replace-with-...` 값은 실제 개발용 값으로 교체합니다. JWT Secret에는 Base64로 인코딩한 32바이트 이상의 비밀값이 필요합니다. 세 프로필 설정은 DB 접속 정보, JWT Secret, OAuth Client ID와 Secret을 환경 변수에서 읽습니다. 사용하는 OAuth 앱에는 `http://localhost:8080/v1/auth/oauth/google/callback`처럼 공급자별 리다이렉트 URI를 등록합니다.

주요 환경 변수는 다음과 같습니다.

| 구분 | 환경 변수 |
| --- | --- |
| Database | `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` |
| JWT | `JWT_SECRET`, `JWT_ACCESS_TOKEN_EXPIRE`, `JWT_REFRESH_TOKEN_EXPIRE` |
| OAuth2 | Google·Kakao·Naver Client ID와 Client Secret |
| Redirect/CORS | `OAUTH_REDIRECT_URL`, `OAUTH_SIGNUP_REDIRECT_URL`, `OAUTH_ADMIN_REDIRECT_URL`, `OAUTH_COOKIE_DOMAIN`, `DOMAIN_URL` |
| Image/S3 | `S3_IMAGE_BUCKET`, `S3_REGION`, `S3_PUBLIC_BASE_URL`, `CDN_BASE_URL`, `DEFAULT_PROFILE_IMAGE_KEY` |
| Referral | `REFERRAL_HMAC_SECRET` |

실제 비밀번호, JWT Secret과 OAuth Client Secret은 저장소에 커밋하지 않습니다.

`dev`, `prod`, `test` 프로필에서는 Bean을 생성하기 전에 필수 환경 변수를 확인합니다. 값이 없거나 비어 있으면 누락된 변수 이름을 알려 주고 시작을 중단합니다.

프로필별 DB 정책은 다음과 같습니다. `test` 프로필의 시작 검증에는 테스트용 H2 의존성을 사용합니다. MySQL·PostgreSQL 통합 테스트는 별도의 `application-db-test.yaml`과 Testcontainers를 사용합니다.

| 프로필 | 스키마 설정 | SQL 초기화 | SQL 출력 |
| --- | --- | --- | --- |
| `dev` | `update` | `always` | 켬 |
| `test` | `create-drop` | `never` | 끔 |
| `prod` | `none` | `never` | 끔 |

`prod`에서는 애플리케이션 시작 시 Flyway로 스키마 변경을 적용합니다. 새 DB는 초기 SQL부터 생성하고, 기존 DB는 첫 도입 전에 백업과 스키마 비교를 마친 뒤 baseline을 등록해야 합니다. 등록 방법과 적용 실패 시 조치는 [스키마 마이그레이션 안내](docs/database/schema-migrations.md)를 참고하세요. `dev`, H2 테스트와 PostgreSQL 통합 테스트에서는 Flyway를 끕니다. MySQL 통합 테스트는 Flyway로 스키마를 생성합니다.

기존에 Git에서 무시되던 `application-*.yml`에 비밀번호나 Secret을 적었다면, Git 변경 사항을 가져오기 전에 그 값을 무시되는 `.env` 또는 `.env.<profile>.local` 파일로 옮기세요. 프로필 설정 파일은 이제 커밋 대상입니다.

### 로컬 서버 실행

`.env`의 값을 현재 셸의 환경 변수로 불러온 뒤 애플리케이션을 실행합니다. 기존 로컬 설정에서 옮긴 `.env.dev.local`이 있다면 그 파일을 나중에 읽어 개발용 값을 적용합니다.

```bash
for file in .env .env.dev.local; do
  [ -f "$file" ] || continue
  while IFS='=' read -r name value; do
    case "$name" in ''|\#*) continue ;; esac
    export "$name=${value%$'\r'}"
  done < "$file"
done
./gradlew bootRun
```

PowerShell에서는 다음 명령을 사용합니다.

```powershell
@('.env', '.env.dev.local') | Where-Object { Test-Path -LiteralPath $_ } | ForEach-Object {
    Get-Content -LiteralPath $_ | Where-Object { $_ -match '^[^#].+=' } | ForEach-Object {
        $name, $value = $_ -split '=', 2
        [Environment]::SetEnvironmentVariable($name, $value, 'Process')
    }
}

.\gradlew.bat bootRun
```

기본 서버 주소는 `http://localhost:8080`입니다.

### Docker Compose 실행

Dockerfile은 빌드된 JAR를 이미지에 복사하므로 먼저 `bootJar`를 생성합니다.

```bash
./gradlew bootJar
docker compose --env-file .env up --build
```

`.env.dev.local`에 개발용 설정값을 보관했다면 `docker compose --env-file .env --env-file .env.dev.local up --build`를 사용합니다.

Windows PowerShell에서는 `./gradlew` 대신 `.\gradlew.bat bootJar`를 실행합니다.

Docker Compose는 백엔드와 MySQL을 함께 실행하며 기본적으로 호스트의 `127.0.0.1`에만 포트를 바인딩합니다.

---

## 개발 참여

로컬 테스트, 코드 구조, 이슈·PR 작성 순서는 [개발 참여 가이드](CONTRIBUTING.md)를 참고하세요. 코딩 에이전트의 프로젝트 지침은 [AGENTS.md](AGENTS.md)에 있습니다.

---

## 프로젝트 구조

```text
src/
├── main/
│   ├── java/com/ufo/ufo/
│   │   ├── domain/                  # 기능 도메인
│   │   │   ├── alternative/        # 대체 실 반응·댓글
│   │   │   ├── attendance/         # 출석 체크
│   │   │   ├── auth/               # 회원가입·토큰·OAuth 진입점
│   │   │   ├── chat/               # 채팅방·메시지·WebSocket
│   │   │   ├── credit/             # 크레딧·거래 내역·해금
│   │   │   ├── image/              # S3 이미지 업로드
│   │   │   ├── interest/           # 관심사
│   │   │   ├── pattern/            # 도안·실·대체 실
│   │   │   ├── referral/           # 친구 초대
│   │   │   ├── scrap/              # 도안 찜
│   │   │   └── user/               # 사용자·프로필·프로젝트
│   │   └── global/                  # 보안·설정·예외·공통 응답·검증
│   └── resources/
│       ├── application.yaml         # 공통 애플리케이션 설정
│       └── application-{dev,prod,test}.yml  # 환경별 설정
└── test/java/com/ufo/ufo/
    ├── domain/                      # 도메인별 Controller·Service 테스트
    ├── global/                      # OAuth·JWT·WebSocket 보안 테스트
    └── support/fixture/             # 공통 테스트 Fixture
```

각 도메인은 필요에 따라 다음 계층으로 구성됩니다.

```text
api/          # REST·WebSocket Controller
application/  # 유스케이스와 트랜잭션 조율
dao/          # Spring Data JPA Repository
domain/       # Entity, Enum, Value 정책
dto/          # 요청·응답 모델
exception/    # 도메인 예외
validation/   # 커스텀 요청 검증
```

---

## API

REST API는 `/v1` 경로 아래에 제공됩니다.

| 영역 | 기본 경로 | 주요 기능 |
| --- | --- | --- |
| 인증 | `/v1/auth`, `/v1/auth/login` | OAuth 로그인, 회원가입, 토큰 재발급, 로그아웃 |
| 사용자 | `/v1/users` | 내 정보, 닉네임 검사, 관심사, 찜·채팅·프로젝트 목록 |
| 도안 | `/v1/patterns` | 목록, 검색, 추천, 상세, 조회수, 구매, 찜, 대체 실 등록 |
| 실 | `/v1/yarns` | 실 상세와 원작 실별 대체 실 조회 |
| 대체 실 커뮤니티 | `/v1/alternatives` | 반응과 댓글 조회·등록·수정·삭제 |
| 채팅 | `/v1/chat` | 메시지 조회와 채팅방 상태 변경 |
| 관리자 채팅 | `/v1/admin/chats` | 미확인 채팅방과 메시지 관리 |
| 이미지 | `/v1/images` | S3 Presigned POST 발급 |
| 출석 | `/v1/attendance` | 출석 체크와 월별 현황 |
| 크레딧 | `/v1/credits` | 지갑, 거래 내역과 정책 조회 |
| 친구 초대 | `/v1/referral` | 초대 코드 조회와 등록 |
| 관심사 | `/v1/interest` | 관심사 키워드 조회 |

응답은 공통적으로 다음 형태를 사용합니다.

```json
{
  "data": {},
  "error": null
}
```

오류가 발생하면 `data`는 `null`이고 `error`에 코드와 메시지가 포함됩니다.

---

## 오류 로그와 서버 상태

HTTP 응답의 `X-Request-ID`로 같은 요청의 서버 로그를 찾을 수 있습니다. 요청에 이 헤더를 넣으면 영문·숫자·`_`·`-`로 구성된 64자 이하의 값을 그대로 사용합니다. 헤더가 없거나 값이 유효하지 않으면 새 식별자를 생성합니다.

예상하지 못한 HTTP 오류 로그에는 요청 식별자·메서드·매핑 경로를, 채팅 오류 로그에는 채팅방 ID와 메시지 전송 시의 `clientMessageId`를 남깁니다. 이 로그에는 요청 본문·토큰·쿠키를 넣지 않습니다. 예외 메시지도 생략하고 예외 타입과 스택 위치를 기록합니다.

상태 확인과 Prometheus 지표 조회는 API 포트와 분리된 관리 포트에서 제공합니다. 기본 주소는 `127.0.0.1:8081`입니다. 상태 확인 응답에는 상태만 표시합니다.

- `/actuator/health/liveness`: 애플리케이션 실행 상태를 확인합니다. DB·S3 장애를 재시작 사유로 사용하지 않습니다.
- `/actuator/health/readiness`: 요청 처리 준비 상태와 DB 연결을 확인합니다. 정상일 때는 200, 준비되지 않았거나 DB 연결에 실패하면 503을 반환합니다. S3 상태는 포함하지 않습니다.
- 내부 수집기는 `GET /actuator/prometheus`로 HTTP 요청, JVM, HikariCP 지표를 읽습니다.

```shell
curl --fail http://127.0.0.1:8081/actuator/health/readiness
```

Docker Compose에서는 컨테이너의 관리 포트를 `0.0.0.0:8081`로 열고 호스트의 `127.0.0.1:${MANAGEMENT_HOST_PORT:-8081}`에만 연결합니다. 관리 포트는 별도 로그인 없이 읽을 수 있으므로 외부에 공개하거나 리버스 프록시로 전달하지 않습니다.

운영 배포 실패 시 이전 컨테이너 복구, 배포 기록 확인과 수동 복구 방법은 [배포와 롤백 절차](docs/deployment/rollback.md)를 참고하세요.
