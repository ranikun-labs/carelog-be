# Carelog Lambda 실행 산출물 (RPL-638)

## 한 줄 요약
ECS 배포는 그대로 두고, 같은 Spring 앱을 AWS Lambda(API Gateway 프록시 이벤트)에서도 실행할 수 있는 zip을 만든다. 아직 실제 Lambda에 배포하거나 트래픽을 옮기지 않았다.

## 무엇이 바뀌었나
- `lambda` source set: Lambda 진입점(`StreamLambdaHandler`)과 Lambda 전용 구성만 있다. ECS 이미지(bootJar)에는 들어가지 않는다.
- `lambdaZip`: 클래스·리소스는 zip 루트, 의존성 jar는 `lib/`. RDS CA 번들을 `rds-ca.pem`으로 함께 넣는다.
- `lambda` 프로필(`application-lambda.yml`): ECS의 `prod`와 같은 API·CORS·문서 노출 설정을 쓰되, Lambda 제약만 바꾼다.
- 비밀 로딩(`ProtectedValueEnvironmentPostProcessor`, lambda source set 전용): `APP_PROTECTED_VALUE_REFS`에 적힌 비밀을 Secrets Manager에서 읽어 최우선 속성으로 넣는다. `software.amazon.awssdk:secretsmanager`는 `lambdaImplementation`에만 있다.
- 내부 경로 가드(`LambdaInternalPathGuard`): `/internal/**`을 원격 주소와 무관하게 403으로 막는다.
- 핸들러 핵심 값: `carelog.carelog.lambda.StreamLambdaHandler::handleRequest`

## 실행 방법 (로컬)
```
./gradlew :carelog-be:lambdaZip            # 배포 zip 만들기: carelog-be/build/distributions/carelog-lambda.zip
./gradlew :carelog-be:lambdaTestTask       # Lambda 계약 시험 (PostgreSQL 시험은 Docker 필요)
./gradlew :carelog-be:lambdaTestTask --tests 'carelog.carelog.lambda.LambdaInternalPathGuardTest'   # Docker 없이 가능한 경로 가드 시험
```
로컬 JDK는 17이며, 한글 파일명 시험 때문에 `LC_ALL=C.UTF-8`이 필요할 수 있다.

## 필요 환경 변수 (이름만 적는다. 값과 비밀은 저장소에 두지 않는다)
기본값이 없어 없으면 기동이 실패하는 항목이다. 비밀은 Secret 저장소에서 주입한다.
- `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`(비밀)
- `REDIS_HOST`, `REDIS_PORT`
- `JWT_SECRET_KEY`(비밀), `JWT_ACCESS_TOKEN_VALIDITY`, `JWT_REFRESH_TOKEN_VALIDITY`
- `GATEWAY_INTERNAL_SECRET`(비밀): 게이트웨이 헤더 검증. lambda 프로필이 `gateway.internal-secret`으로 연결한다. 이 값은 `APP_PROTECTED_VALUE_REFS`로 주입해도 된다.
- `CARELOG_CORS_ALLOWED_ORIGINS`: 운영 허용 출처 목록(ECS와 같은 값)

기본값이 있어 선택인 항목: `DB_POOL_MAX_SIZE`(기본 2), `VALKEY_TLS_ENABLED`(기본 true), `VALKEY_TIMEOUT`, `VALKEY_CONNECT_TIMEOUT`.
DB 연결 TLS는 고정이다: 주소에 `sslmode=verify-full`, `sslrootcert=/var/task/rds-ca.pem`을 기동 때 확정한다. CA 경로는 환경 변수로 바꿀 수 없다.
- 주소에 다른 `sslmode`, 다른 `sslrootcert`, `ssl*`·`socketFactory` 옵션, 같은 옵션 중복이 있으면 기동을 멈춘다.
- `spring.datasource.hikari.*`의 주소·드라이버·비밀·`data-source-properties`의 ssl/소켓 항목은 어느 소스(환경 변수, 시스템 속성, JSON, 비밀 참조)에서도 덮어쓸 수 없다.
- 필수 비밀 3개(`spring.datasource.password`, `jwt.secret-key`, `gateway.internal-secret`)는 `APP_PROTECTED_VALUE_REFS` 참조로만 받는다. 같은 이름의 평문 환경 변수가 있어도 참조로 읽은 값이 이기고 평문은 무시된다(기동은 된다).
- 만들어진 DataSource의 실제 주소와 연결 속성을 한 번 더 검사한다.

### 비밀 주입 계약 (`APP_PROTECTED_VALUE_REFS`, RPL-638)
- 형식: JSON 객체. 키는 Spring 속성 이름, 값은 `<Secret ARN>` 또는 `<Secret ARN>#<JSON 키>`(비밀이 JSON 문서이고 그중 한 키만 쓸 때).
- 같은 ARN은 한 번만 조회한다. 값은 최우선 속성 소스가 되어 같은 이름의 환경 변수보다 이긴다.
- 실패(형식 오류, 잘못된 ARN, 빈 값, JSON 키 없음, 권한 거부, 시간 초과)는 기동을 멈춘다. 오류 메시지에는 속성 이름과 예외 종류만 남는다. 값, ARN, JSON 키, 응답 본문, SDK 메시지는 남기지 않는다.
- 제한: 비밀 조회 전체 5초. 호출 하나는 남은 시간과 3초 중 짧은 쪽으로 자른다. 재시도는 SDK 기본 정책을 쓰며 같은 상한 안에서 돈다.
- 필수 값이 이 계약으로도 환경 변수로도 없으면 `${...}` placeholder 때문에 기동이 실패한다.
- 기본 ECS 산출물(bootJar)에는 이 로더와 `secretsmanager` jar가 없다. `dynamodb` 의존성이 이미 끌어오는 `aws-core`·`sdk-core` jar는 기존부터 있었다.
- SSM Parameter Store 참조(RPL-636, RPL-638 보강): `arn:aws:ssm:<리전>:<계정 12자리>:parameter/ranikun/<env>/carelog/<key>` 형식만 받는다. `#키`는 쓸 수 없다(값 하나당 파라미터 하나).
  - 리전은 실행 리전(`AWS_REGION`)과 같아야 한다. 서비스 경로는 `carelog`여야 한다. 둘 중 하나라도 다르면 호출 전에 기동을 멈춘다. 실행 리전을 알 수 없으면 SSM 참조는 거절한다.
  - `<env>`는 현재 Lambda 실행 설정에 이름이 없어 비교하지 않는다(미확인). 환경 값을 실행 설정에 넣게 되면 같은 방식으로 비교를 추가한다.
  - 오류 메시지에는 속성 이름만 남는다. 리전·계정·경로 값도 남기지 않는다.
- 연결을 만드는 설정은 비밀 참조의 속성 이름으로도 넣을 수 없다. 대상은 `spring.jpa.properties.*`, `hibernate.*`, `jakarta.persistence.jdbc.*`, `javax.persistence.jdbc.*`, JPA 이름에 connection·datasource가 든 키, `spring.datasource.connection-fetch`(DataSource 프록시화)다.
  - 예외는 이름으로만 허용한다. `spring.jpa.properties.hibernate.dialect`(application-lambda.yml), `spring.jpa.properties.hibernate.default_batch_fetch_size`(application.yml). 둘 다 연결 주소·풀과 무관한 앱 기본값이다.
시험은 위 항목에 합성 값을 넣는다. 실제 값은 시험 코드에 적지 않는다.

## 안 바뀐 것
- 기존 `test`, `check`, `bootJar`, Dockerfile, `dev-release.yml`(배포)의 동작.
- API 응답, 인증(GatewayHeaderAuthFilter)과 조직 경계(TenantFilter, TenantContext), 암호화, 적용된 Flyway 파일.
- 저장소 7개의 기본값은 `jpa`다. DynamoDB 전환과는 무관하다.

## Lambda 제약에 맞춘 설정
- Flyway: 기동 때 실행하지 않는다(`spring.flyway.enabled=false`). 스키마는 ECS 배포의 migration 단계가 먼저 적용한다.
- DB 연결 풀: 실행 환경당 `maximum-pool-size`는 `DB_POOL_MAX_SIZE`(기본 2), `minimum-idle=0`, `idle-timeout=60000`(ms, 명시).
- TLS: 주소에 `sslmode=verify-full`, `sslrootcert=/var/task/rds-ca.pem`을 확정한다(zip 루트 `rds-ca.pem` = `docker/rds-ca/ap-northeast-2-bundle.pem`, prod의 `/run/rds-ca.pem`과 같은 파일).
  - 이유: 실행 환경은 요청을 하나씩 처리한다. 풀 2개면 트랜잭션 1개와 여유 1개가 있다. 유휴 환경이 연결을 잡고 있지 않게 min 0으로 둔다.
  - 상한: 전체 연결 수는 동시 실행 환경 수 × DB_POOL_MAX_SIZE다. Aurora `max_connections`를 넘지 않도록 예약 동시성으로 제한해야 한다.
- 관리 포트: 따로 두지 않는다. Lambda 리스너는 하나다. health는 인증 체인 뒤에 있고 상태 확인 전용 예외는 없다.
- 기동 시 DB 접속: `ddl-auto=validate` 때문에 첫 기동 때 스키마를 확인한다(콜드 스타트 비용).

## 경로 가드가 필요한 이유
컨테이너 라이브러리는 원격 주소를 이렇게 채운다(바이트코드 확인, aws-serverless-java-container-core 2.1.5).
- API Gateway 이벤트에 요청 identity가 없으면 `127.0.0.1`
- ALB 이벤트면 `X-Forwarded-For` 헤더 값

둘 다 loopback 판정을 통과할 수 있으므로, Lambda에서는 `/internal/**`을 경로로 막는다. 정규화 우회(중복 슬래시, dot 세그먼트, 퍼센트 인코딩, 세미콜론, 대소문자, context path)는 단위 시험에서 확인한다.

## 한계
- 경로 접두사: 외부 주소는 ECS와 같은 `/api/v1/...`이다. Gateway와 HTTP API는 접두사를 떼지 않고 그대로 보내며, 도메인 매핑은 두지 않는다. 핸들러가 `/api/v1`을 직접 뗀다.
  - `/api/v1` 또는 `/api/v1/`로 시작하는 주소만 받는다. `/api/v10/...`, `/api/v1x/...`, 대소문자 다른 접두사는 404로 닫는다.
  - 접두사가 두 번 붙은 `/api/v1/api/v1/internal/...`은 가드가 403으로 막는다.
  - 응답에 Location 등 절대 URL을 만드는 코드는 없다(확인함). 그래서 응답 주소 형태는 ECS와 같다.
- 실제 Lambda에서 기동·응답 시간을 측정하지 않았다. 측정 전까지 콜드 스타트 값은 알 수 없다.
- zip 크기: 압축 후 81,698,915 bytes(약 78 MiB), 압축 해제 후 91,630,969 bytes(약 87 MiB). 제한 250 MB 이내.
- Lambda 컨테이너 라이브러리는 Spring Boot 3.4.5와 맞는 2.1.5를 쓴다. Boot 버전은 올리지 않았다.
- 스케줄러·비동기 작업은 없다(grep 확인). 따라서 Lambda 시간 제한 밖에서 도는 작업은 없다.
- Redis(토큰 블랙리스트, OAuth state)는 Lambda에서도 연결이 필요하다. 연결이 안 되면 해당 기능만 실패한다.

## 실제 Lambda 실행까지 남은 조건
- 코드: Testcontainers 시험 전체 통과(CI 실행 결과 필요).
- 인프라(Owner 승인 필요): 함수 Role, VPC 서브넷·보안 그룹(Aurora·Redis 접근), API Gateway 라우팅, Secret 주입(게이트웨이 비밀, JWT, DB 자격증명), 로그·알람.
- 배포·트래픽 전환: AWS 적용과 실제 트래픽 전환은 Owner 게이트다.
- 측정: 콜드 스타트, 첫 요청, 연결 수, 메모리 사용량.
