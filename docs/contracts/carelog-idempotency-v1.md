# Carelog Idempotency-Key 계약 v1

RPL-255 · Owner 승인 계약(2026-12-04, RPL-255 댓글 11027) 기준 구현 명세.

## 적용 범위

| 엔드포인트 | operation |
| --- | --- |
| `POST /api/v1/users/customers` | `customer.create.v1` |
| `POST /api/v1/customer-events` | `customer-event.create.v1` |

`occur`, `cancel`, `PATCH`는 이번 계약 범위 밖이다. 다른 엔드포인트와 전역 에러 형식은 바꾸지 않는다.

## 요청 헤더

- `Idempotency-Key`는 **필수**다.
- 형식: `^[A-Za-z0-9][A-Za-z0-9._~-]{0,127}$`
- 없음, 여러 개, 형식 오류는 모두 `400`이다.
- 필수 검사를 설정 플래그로 끄는 기능은 두지 않는다.

## 키 범위와 기록

- 유일성 범위는 `(organization_id, manager_account_id, operation, key)`다.
- 매니저 식별자는 Identity의 공식 키인 `accountId`를 사용한다. 계약 문구의 `manager_user_id`는 이 값을 뜻한다.
- 기록 테이블은 `idempotency_records`(Flyway `V10__idempotency_records.sql`)다.
- 행에는 키, `request_fingerprint`(`v1:sha256:` 접두), 리소스 공개 ID만 둔다. 요청 본문과 PII는 저장하지 않는다.
- Fingerprint는 operation과 본문 필드를 길이 접두 방식으로 인코딩해 SHA-256을 낸다. null과 빈 문자열은 구분한다. 시각은 같은 순간이면 offset 표기와 무관하게 같은 값으로 본다.
- 보관 기간은 만료 없이 영구다. 정리 기한은 후속 항목이다.

## 응답 규칙

| 상황 | 응답 |
| --- | --- |
| 최초 요청 성공 | `201 Created`, 기존 생성 응답과 동일한 본문 |
| 같은 키 + 같은 본문 재요청 | `201 Created`. 저장된 리소스 ID로 **현재 상태**를 다시 읽어 반환한다(본문 미저장) |
| 같은 키 + 다른 본문 | `409 Conflict`, `{"status":409,"message":"...","data":{"code":"idempotency_key_reused"}}` |
| 재생 대상이 삭제됨 | `404 Not Found`, 기존 not found 응답 형식 그대로 |
| 키 누락·중복·형식 오류 | `400 Bad Request` |
| 4xx·5xx 실패 | 키를 저장하지 않는다(트랜잭션 롤백). 같은 키로 재시도할 수 있다 |

- 409의 `code`는 `data`에만 담는다. 전역 에러 형식(`status`, `message`)은 바꾸지 않는다.
- 재생 대상 조회는 고객은 `CUSTOMER_NOT_FOUND`, 이벤트는 `CUSTOMER_EVENT_NOT_FOUND`로 404를 낸다.
- 고객 재생은 soft-delete된 고객을 찾지 못하므로 404다. 이벤트 재생은 행이 실제로 사라졌을 때만 404다.

## 동시성

- 키 행과 리소스 행은 같은 트랜잭션에서 INSERT한다.
- 키 행의 유니크 제약에서 대기한다. 나중 요청은 unique 위반을 받고 롤백된 뒤, 새 트랜잭션에서 승자 기록을 읽는다.
- 승자 기록의 fingerprint가 같으면 재생, 다르면 409다.
- Redis는 사용하지 않는다.

## 배포 순서 (D9)

1. FE가 `Idempotency-Key` 헤더를 먼저 보내도록 배포한다.
2. BE에서 키를 필수로 전환한다. 이 PR은 BE 필수화를 포함한다.
3. 순서가 뒤집히면 헤더가 없는 기존 FE 요청이 400으로 실패한다.

## CORS와 게이트웨이

- `SecurityConfig`의 CORS 허용 헤더는 기본 `*`이고, `WebConfig`의 dev CORS도 `allowedHeaders("*")`다. 따라서 `Idempotency-Key`는 추가 설정 없이 허용된다.
- `carelog-gateway`의 yml과 kt 설정에서 헤더 허용 목록이나 헤더 제거 규칙은 찾지 못했다. 이는 정적 검색 결과이며, 게이트웨이 경유 실제 요청 검증은 NOT_RUN이다.

## 정리 기한

- 키 기록의 정리 기한과 보관 정책은 후속 항목이다.
