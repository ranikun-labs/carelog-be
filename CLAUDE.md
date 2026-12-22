# Carelog 프로젝트

## 기술 스택
- Backend: Spring Boot 3.4 (Java 17)
- Gateway: 이 저장소에 없음 (carelog-gateway 모듈 삭제됨, 실제 Gateway는 platform-services)
- DB: PostgreSQL + Redis
- Auth: JWT + SCG 헤더 인증

## 도메인 기능

### 1. 회원(의료진) 관리

| 기능 | 설명 |
| --- | --- |
| 회원 가입 | 의료진 계정 등록 (이름, 이메일, 비밀번호) → BCrypt 암호화 저장 |
| 로그인 | 이메일/비밀번호 기반 로그인 (JWT 발급) |
| 로그아웃 | JWT 만료 처리 (Redis blacklist) |
| 회원 정보 수정 | 이름, 비밀번호 등 수정 가능 |
| 역할 관리 | 관리자 / 일반 의료진 권한 구분 |

### 2. 고객(환자) 관리

| 기능 | 설명 |
| --- | --- |
| 환자 등록 | 이름, 생년월일, 연락처, 주소 등 기본 정보 입력 |
| 환자 정보 수정 | 변경 사항 수정 |
| 환자 삭제 | 논리 삭제 (deletedAt) |
| 환자 조회 | 이름, 연락처, 생년월일 등 검색 필터 |

#### 고객 데이터 암호화

- 목표 계약이며 구현은 RPL-424에서 진행한다. 구현 여부는 문서가 아니라 코드로 확인한다.
- 목표: 서버가 저장 전에 개인정보를 암호화한다. 대상 필드, 검색 방식, 적용 위치는 RPL-424에서 확정한다.

### 3. 고객-담당자 관계 관리

| 기능 | 설명 |
| --- | --- |
| 관계 설정 | 치료사와 환자 1:1 연결 (`relations` 테이블) |
| 관계 상태 | 활성 / 종결 등 상태 관리 |

### 4. 치료 일지(진료 기록) 관리

| 기능 | 설명 |
| --- | --- |
| 일지 등록 | 환자 + 작성자(의료진) + JSONB 자유 필드 |
| 일지 수정/삭제 | 작성자 본인만, 논리 삭제 |
| 일지 목록 | 키워드, 기간, 환자 이름 필터링 |
| 댓글 | 의료진 의견 작성, 본인만 수정/삭제, soft-delete |

## MVP 범위

### 1차 MVP

- JWT 인증 + RBAC (치료사별 환자 접근 제한)
- 환자 개인정보 저장 암호화 (목표 계약이며 구현은 RPL-424에서 진행)
- 상담·치료 일지 (JSONB 템플릿 기반, `relation_entries` / `entry_templates` 테이블)
- 진행 단계 Lifecycle 관리 (관심 → 상담 중 → 치료 중 → 종결)
  - Spring Events로 이력 자동 저장

## 코드 규칙
- 패키지 구조: `도메인/web`, `도메인/app`, `도메인/domain`
- 논리 삭제: `deletedAt` 필드
- 멀티테넌트: `TenantContext` + `TenantAspect`
- 코드 주석은 한글로

## Foundation 읽기 순서
- Backend Architecture, Identity, 서비스 경계, DB 소유권, 서비스 통신, 분산 정합성, Token/Event Contract 변경 전 `docs/foundation/foundation-context.md`를 먼저 읽는다.
- Foundation의 Draft 미래 계약과 현재 Carelog Runtime을 구분하고, 실제 지원 여부는 코드·Migration·테스트로 확인한다.
- CUSTOMER를 Identity Principal로 해석하거나 Account 대상으로 Backfill하지 않는다.
