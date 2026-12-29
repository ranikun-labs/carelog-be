# PR 필수 검사 계약 (carelog-required)

Jira: RPL-672

## 목적
조건부 workflow는 paths에 걸리지 않으면 check 자체가 생기지 않는다. 그러면 필수 check로 등록해도 막을 수 없다.
이 계약은 dev로 가는 모든 PR에 항상 결과가 남게 한다. 문서만 바뀐 PR은 몇 분 안에 끝나고, 그 밖의 PR은 기존 검사를 모두 돌린다.

## 구성
- `.github/workflows/pr-required.yml`: 항상 실행(paths 없음). 단계는 `classify`(변경 분류) → 기존 세 검사(`workflow_call`) → `carelog-required`(집계).
- `scripts/ci/classify-pr-changes.sh`: 변경 파일을 보고 `run_checks=true|false`를 낸다. 목록은 `merge-base(base, head)`부터 `git diff --raw --no-renames`로 계산한다(삭제·이름 바뀜의 옛·새 경로 모두 포함).
- `scripts/ci/aggregate-required-checks.sh`: 집계 규칙. 기대 검사 이름 목록이 모두 있어야 한다.
- 기존 세 workflow(`dev-release-pr-ci.yml`, `migration-pr-checks.yml`, `rpl64-customer-api-integration.yml`)는 PR 트리거와 paths를 제거하고 `workflow_call`로 재사용한다. push 트리거와 단계 내용은 그대로다.

## 분류 규칙
- 문서로 인정하는 경로만 허용: `docs/**/*.md`, 루트 `AGENTS.md`, `CLAUDE.md`, `README.md`.
- 그 밖의 모든 경로(제품 코드, migration, lambda, workflow, 스크립트, 알 수 없는 파일)는 제품 변경으로 보고 검사를 모두 실행한다.
- 빈 목록, 목록 계산 실패, 심볼릭 링크·서브모듈(모드 120000·160000)은 제품 변경으로 본다. 계산 실패는 판정 job을 실패시킨다.
- 문서 경로라도 심볼릭 링크면 문서로 보지 않는다.

## 집계 규칙 (`carelog-required`, `if: always()`)
| 상황 | 결과 |
| --- | --- |
| 판정 success, 실행 필요, 검사 모두 success | 통과 |
| 실행 필요인데 검사 failure·cancelled·skipped·빈 값 | 실패 |
| 문서만(실행 불필요), 검사 모두 skipped 또는 success | 통과 |
| 문서만인데 검사 failure·cancelled·빈 값 | 실패 |
| 판정 failure·cancelled·skipped·빈 값, 검사 결과 누락 | 실패 |

취소된 실행(같은 PR의 옛 커밋)은 성공이 아니다. 같은 PR에 새 커밋이 오면 `concurrency`가 옛 실행을 취소하고, 새 커밋의 실행이 결과를 낸다.

## 시험
- `scripts/ci/test-classify-pr-changes.sh`: 경로 범주 표, 실제 git 변경(추가·수정·삭제·이름 바꿈·권한만 변경·심볼릭 링크·빈 목록·잘못된 SHA).
- `scripts/ci/test-aggregate-required-checks.sh`: 집계 표.
- 두 시험은 `classify` job과 `carelog-required` job에서 매번 실행된다. 로컬 실행: `bash scripts/ci/test-classify-pr-changes.sh && bash scripts/ci/test-aggregate-required-checks.sh`.

## 필수 등록 전 확인 순서 (Owner가 등록)
1. 테스트용 PR을 dev로 열고 `PR required checks` run이 생겼는지 확인한다.
2. 문서만 바꾼 PR: `carelog-required`가 success이고 세 검사가 skipped인지 확인한다.
3. 제품 코드를 바꾼 PR: 세 검사가 실행되고 `carelog-required`가 집계 결과를 낸 뒤 success인지 확인한다.
4. 확인한 check 이름이 `carelog-required` 하나인지 확인한다. 이 이름만 필수로 등록한다.
5. 등록은 Owner가 한다. 기존 개별 check 이름(`test` 등)을 필수로 등록하지 않는다.

## 실제 실행 증거
GitHub Actions API로 직접 확인한 값만 적는다. 추정은 쓰지 않는다.

| 실행 | 대상 PR 변경 | head SHA | 판정·검사 결과 | 확인 |
| --- | --- | --- | --- | --- |
| 52247567285 (`Carelog PR required checks`, event `pull_request`) | 조건 파일 변경(`.github/workflows/**` 등, 제품 변경으로 분류) | `eae4194bfb01ea6a6a7829b9cc79cb14b3954d98` | 5개 작업 모두 success: `classify`, `product-test / test`, `migration-checks / migration-checks`, `customer-api / customer-api-testcontainers`, `carelog-required` | `gh api repos/ranikun-labs/carelog-be/actions/runs/52247567285` 및 `/jobs` |
| 52421292093 (PR 124, event `pull_request`) | 문서만 변경(`docs/operations/pr-required-check.md`) | `5b402d907b884c3eb7f0dc546d7169edbafc2970` | `classify`와 `carelog-required` success, `product-test`·`migration-checks`·`customer-api` skipped | `gh api repos/ranikun-labs/carelog-be/actions/runs/52421292093` 및 `/jobs` |
| 52421294683 (PR 125, 병합하지 않고 닫음, event `pull_request`) | 항상 실패하는 시험 파일 추가(제품 변경으로 분류) | `1111ce7505e2ac00dc4eadc38dae52c009dc6cd0` | `classify`와 `migration-checks / migration-checks` success, `product-test / test`와 `customer-api / customer-api-testcontainers` failure, `carelog-required` failure | `gh api repos/ranikun-labs/carelog-be/actions/runs/52421294683` 및 `/jobs` |
| 제품 코드 변경 PR | 아직 없음 | 아직 없음 | 아직 없음 | 아직 없음 |
| 취소된 실행 | 아직 없음 | 아직 없음 | 아직 없음 | 아직 없음 |

## 되돌리기
- 필수 등록을 해제하면 바로 원복된다.
- workflow 원복: `pr-required.yml`을 제거하고 세 workflow의 `on:`을 이전 `pull_request` + `paths` 블록으로 되돌린다.

## 알려진 한계
- 검사 정의(workflow·판정 스크립트)는 PR head에서 읽는다. 같은 PR에서 검사 정의를 바꾸면 그 PR의 검사도 바뀐다. 이 변경은 신뢰 루트(`.github/workflows/**`, `scripts/ci/**`)로서 Owner 확인 대상이다.
- dev가 아닌 다른 base로 가는 PR에는 이 check가 생기지 않는다. dev 필수 등록 대상만 막는다.
- `rpl64` 검사는 `secrets: inherit`로 기존 FE App 토큰 secret을 받는다. 같은 저장소 PR에서만 쓰며 fork PR은 기존처럼 실패한다.
- 제품 변경 PR은 migration 파일 하나만 바뀌어도 세 검사를 모두 돌린다. 안전 쪽으로 의도한 비용이다.
