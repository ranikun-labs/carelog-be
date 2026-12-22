# 진료 기록 템플릿(JournalTemplate) 저장소 어댑터 선택

RPL-566. 첫 번째 집합체(JournalTemplate)를 DynamoDB로 옮길 수 있게 저장소 포트 뒤에 DynamoDB 어댑터를 추가했다.

## 현재 상태

- 기본값은 꺼짐이다. `carelog.journal-template.store`가 없거나 `jpa`면 기존 PostgreSQL/JPA 어댑터만 뜬다.
- `dynamodb`로 바꿔야 DynamoDB 어댑터와 DynamoDbClient 빈이 생긴다. 플래그가 꺼져 있으면 AWS 리전·자격 증명 없이도 애플리케이션이 뜬다.
- 같은 계약 테스트(`JournalTemplateRepositoryContractTest`)를 JPA와 DynamoDB 두 구현이 통과해야 한다.

## 운영 금지 (중요)

- **어떤 환경에서도 `carelog.journal-template.store=dynamodb`로 켜면 안 된다.**
- 코드가 막는 범위: 플래그가 `dynamodb`이면 활성 프로필이 전부 `local` 또는 `test`(대소문자 무시)일 때만 시작되고, 프로필이 없거나 하나라도 다르면 시작에 실패한다(허용 목록 방식).
- 이유: `RelationJournal`이 아직 `JournalTemplate`을 JPA `@ManyToOne`과 DB 외래 키로 참조한다. 템플릿 행이 DynamoDB에만 있으면 일지 저장·조회가 깨진다.
- 켜려면 별도 변경이 필요하다: 참조 방식 전환, 새 Flyway 마이그레이션, 데이터 이관. 이 변경은 Owner 승인 게이트다.

## 설정 키

| 키 | 설명 |
| --- | --- |
| `carelog.journal-template.store` | `jpa`(기본) 또는 `dynamodb` |
| `carelog.journal-template.dynamodb.table-name` | 테이블 이름(플래그가 `dynamodb`일 때 필수). 테이블은 애플리케이션이 만들지 않는다. |
| `carelog.journal-template.dynamodb.region` | 리전(플래그가 `dynamodb`일 때 필수) |
| `carelog.journal-template.dynamodb.endpoint` | 선택. 로컬 DynamoDB 시험용 엔드포인트 |

자격 증명은 AWS SDK 기본 체인을 쓰며 코드·설정 파일에 넣지 않는다.

## 키 설계

- PK: `ORG#<organizationId>`, SK: `JOURNAL_TEMPLATE#<publicId>`
- 조회·목록은 현재 조직의 PK 안에서만 한다. 조직 컨텍스트가 없으면 SDK 호출 전에 거부한다.
- 목록은 PK Query + `begins_with`이며 Scan은 쓰지 않는다.
- 알려진 차이: publicId 유일성은 조직 범위다. JPA는 테이블 전체에서 유일하다.
