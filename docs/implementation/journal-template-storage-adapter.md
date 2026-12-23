# 진료 기록 템플릿(JournalTemplate) 저장소 어댑터 선택

RPL-566. 첫 번째 집합체(JournalTemplate)를 DynamoDB로 옮길 수 있게 저장소 포트 뒤에 DynamoDB 어댑터를 추가했다.

## 현재 상태

- 기본값은 꺼짐이다. `carelog.journal-template.store`가 없거나 `jpa`면 기존 PostgreSQL/JPA 어댑터만 뜬다.
- 이 저장소만 따로 켤 수 없다. 아래 "함께 켜는 저장소"의 일곱 개를 모두 켜야 시작한다.
- `dynamodb`로 바꿔야 DynamoDB 어댑터와 DynamoDbClient 빈이 생긴다. 플래그가 꺼져 있으면 AWS 리전·자격 증명 없이도 애플리케이션이 뜬다.
- 같은 계약 테스트(`JournalTemplateRepositoryContractTest`)를 JPA와 DynamoDB 두 구현이 통과해야 한다.

## 함께 켜는 저장소

- 다음 일곱 개는 `carelog.<이름>.store`가 모두 `dynamodb`이거나 모두 `jpa`(또는 설정 없음)여야 한다:
  `organization-key`, `organization`, `customer`, `relation`, `customer-event`, `journal-template`, `journal`.
- 일부만 켜면 `carelog.storage.mode`가 없어도 애플리케이션이 시작하지 않는다.
- `carelog.storage.mode`를 `jpa`나 `dynamodb`로 정하면 일곱 개가 모두 그 값과 같아야 시작한다.
- 어떤 저장소로 시작했는지는 시작 로그 한 줄에 남는다. 테이블 이름과 접속 주소는 남기지 않는다.

## 일지가 템플릿을 참조하는 방식

- PostgreSQL: 일지가 JPA `@ManyToOne`과 DB 외래 키로 템플릿을 참조한다. 이 방식은 그대로다.
- DynamoDB: 일지 항목에 템플릿의 공개 ID(`templateId`)만 저장한다. 템플릿 없이 쓴 일지에는 이 속성이 없다.
- 일지를 만들거나 수정할 때 요청에 템플릿이 있으면 템플릿 저장소에서 현재 조직의 템플릿을 먼저 찾고, 없으면 거부한다.
  DB 외래 키처럼 저장소가 참조를 검사하지는 않는다.
- 일지를 읽을 때는 템플릿 저장소를 다시 조회하지 않는다. 공개 ID와 조직만 가진 참조(`JournalTemplate.reference`)를 만들며,
  이 참조에는 이름과 필드가 없고 저장할 수도 없다. 일지 응답은 템플릿의 공개 ID만 쓴다.

## 운영 금지 (중요)

- **어떤 환경에서도 `carelog.journal-template.store=dynamodb`로 켜면 안 된다.**
- 코드가 막는 범위: 플래그가 `dynamodb`이면 활성 프로필이 전부 `local` 또는 `test`(대소문자 무시)일 때만 시작되고, 프로필이 없거나 하나라도 다르면 시작에 실패한다(허용 목록 방식).
  일곱 개를 모두 켜도 같다.
- 이유: 저장소를 바꿔도 PostgreSQL에 있는 기존 데이터는 옮겨지지 않는다.
- 켜려면 데이터 이관과 프로필 제한 변경이 따로 필요하다. 이 변경은 Owner 승인 게이트다.

## 설정 키

| 키 | 설명 |
| --- | --- |
| `carelog.journal-template.store` | `jpa`(기본) 또는 `dynamodb` |
| `carelog.journal-template.dynamodb.table-name` | 테이블 이름(플래그가 `dynamodb`일 때 필수). 테이블은 애플리케이션이 만들지 않는다. |
| `carelog.journal-template.dynamodb.region` | 리전(플래그가 `dynamodb`일 때 필수) |
| `carelog.journal-template.dynamodb.endpoint` | 로컬 DynamoDB 시험용 엔드포인트(플래그가 `dynamodb`일 때 필수). 비어 있으면 시작하지 않는다. |

자격 증명은 AWS SDK 기본 체인을 쓰며 코드·설정 파일에 넣지 않는다.

## 키 설계

- PK: `ORG#<organizationId>`, SK: `JOURNAL_TEMPLATE#<publicId>`
- 조회·목록은 현재 조직의 PK 안에서만 한다. 조직 컨텍스트가 없으면 SDK 호출 전에 거부한다.
- 목록은 PK Query + `begins_with`이며 Scan은 쓰지 않는다.
- 알려진 차이: publicId 유일성은 조직 범위다. JPA는 테이블 전체에서 유일하다.
