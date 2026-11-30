# Carelog 방문 revision 합성 UI 검증

## 소스와 작업 범위

- Carelog FE `9aaf2841b520daabb6069c0f89df6d9b47eaa25f`
- Carelog BE `27bf736ea554cc4fc489146f50898ff4c17425ab`
- 별도 시험 fixture `955e03b14f6f05107ee4a32b5130b93504a84c28`, tree `634f8244f84b7e86ca0515fc76a4ead0aa4be927`
- 제품 소스와 시험 fixture는 위 SHA로 식별한다. 이 문서에는 실행 기록의 요약과 무결성 대조용 해시만 수록했다.

## 실행 조건과 명령

합성 데이터 전용 Chromium, Spring HTTP, PostgreSQL Testcontainers를 사용했다. Node 22, 잠금 파일 기반 FE 의존성, Docker와 Java 17이 필요하다. 승인된 고정 FE checkout의 절대 경로를 `CARELOG_FE_ROOT`에 설정하고, 고정 시험 fixture의 repo 루트에서 아래 대상만 실행한다.

```bash
./gradlew :carelog-be:rpl64FeHttpTest --no-daemon --console=plain
```

## 결과

- Gradle XML 및 Chromium 시험 1/1 통과. 실패·오류·스킵 0.
- 편집을 연 뒤 별도 합성 HTTP 호출로 원본 revision을 높였다. 오래된 PATCH가 409를 반환했고 초안이 보존됐다. 최신 값을 확인하기 전까지 저장이 잠겼다. 사용자 명시 검토 후 재저장하여 최종 메모·목적·revision과 DB 값을 대조했다.
- 방문 A의 상태 전이 확인창을 연 상태에서 시험이 history/popstate를 통해 방문 B로 이동시켰다. B 제목과 이전 확인창 제거를 확인했고 두 방문은 PLANNED를 유지했다.
- 고정 시험 fixture의 독립 읽기 전용 변경 검토 결과 기존 전환 대상 식별 지적은 해소됐으며 신규 지적 0건이었다. 독립 재실행은 수행하지 않았다.

로그인과 Gateway 표시는 합성이다. 방문 전환은 링크 클릭을 검증하지 않는다. 이 UI 시험은 occur/cancel 경로 자체의 409, 실제 Gateway/Identity, DEV 배포, 데이터 마이그레이션, 복귀 배포 또는 운영 권한을 검증하지 않는다.

## 증거 SHA-256

| 대상 | SHA-256 |
| --- | --- |
| 시험 fixture 부모 `1f31f6b`부터 최종까지의 누적 patch | `59fa25744a8df293151e2e90a04afb5443bf4a3b013ab1a5a632fb3ec390896b` |
| 최종 실행 로그 | `fb5772f66b9bdb02d3c64a5b49d9411c77dc9c424c5af53f8f1972b4ac58d07c` |
| 최종 Gradle 시험 XML | `0a57637c647f175756a31f9cee670a87da927575d38e8be6d8bb7c667adb124a` |
