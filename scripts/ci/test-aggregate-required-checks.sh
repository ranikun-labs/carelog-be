#!/usr/bin/env bash
# aggregate-required-checks.sh 의 집계 표(성공·실패·취소·예상 밖 건너뜀·판정 실패·빈 값)를 시험한다.
set -uo pipefail

ROOT=$(cd "$(dirname "$0")" && pwd)
AGG="$ROOT/aggregate-required-checks.sh"

passed=0
failed=0

# expect <기대 PASS|FAIL> <설명> <인자...>
expect() {
  local want=$1 name=$2
  shift 2
  local rc
  bash "$AGG" "$@" > /dev/null 2>&1
  rc=$?
  local got=FAIL
  ((rc == 0)) && got=PASS
  if [[ $got == "$want" ]]; then
    passed=$((passed + 1)); echo "ok   - $name ($want)"
  else
    failed=$((failed + 1)); echo "FAIL - $name: 기대 $want, 실제 rc=$rc"
  fi
}

ALL=(product-test=success migration-checks=success customer-api=success)
SKIP=(product-test=skipped migration-checks=skipped customer-api=skipped)

# 실행 필요(run_checks=true)
expect PASS "필요 검사 전부 성공" success true "${ALL[@]}"
expect FAIL "필요 검사 하나 실패" success true product-test=failure migration-checks=success customer-api=success
expect FAIL "필요 검사 취소(옛 커밋 실행 취소 포함)는 성공이 아니다" success true product-test=cancelled migration-checks=success customer-api=success
expect FAIL "필요 검사가 예상 밖 skipped" success true product-test=skipped migration-checks=success customer-api=success
expect FAIL "필요 검사 결과가 빈 값" success true product-test= migration-checks=success customer-api=success
expect FAIL "필요 검사 결과가 알 수 없는 값(neutral)" success true product-test=neutral migration-checks=success customer-api=success
expect FAIL "필요 검사 중 하나가 아예 집계에서 빠짐(결과 목록 누락)" success true product-test=success migration-checks=success

# 실행 불필요(run_checks=false, 문서만)
expect PASS "문서만: 모든 검사 skipped 허용" success false "${SKIP[@]}"
expect PASS "문서만: 검사가 success로 끝나도 허용" success false "${ALL[@]}"
expect FAIL "문서만인데 검사 failure" success false product-test=failure migration-checks=skipped customer-api=skipped
expect FAIL "문서만인데 검사 cancelled" success false product-test=cancelled migration-checks=skipped customer-api=skipped
expect FAIL "문서만인데 결과 빈 값" success false product-test= migration-checks=skipped customer-api=skipped

# 판정 job
expect FAIL "판정 failure" failure true "${ALL[@]}"
expect FAIL "판정 cancelled" cancelled true "${ALL[@]}"
expect FAIL "판정 skipped" skipped true "${ALL[@]}"
expect FAIL "판정 결과 빈 값" "" true "${ALL[@]}"
expect FAIL "run_checks 빈 값(판정 실패로 출력 없음)" success "" "${ALL[@]}"
expect FAIL "run_checks 잘못된 값" success maybe "${ALL[@]}"
expect FAIL "검사 결과가 하나도 없음" success true

# 형식
expect FAIL "이름 없는 결과(=success)" success true =success migration-checks=success customer-api=success

# 사용 오류: 인자 부족은 스크립트 종료 코드 2
set +e
bash "$AGG" success > /dev/null 2>&1
rc=$?
set -e
if ((rc == 2)); then
  passed=$((passed + 1)); echo "ok   - 인자 부족은 종료 코드 2"
else
  failed=$((failed + 1)); echo "FAIL - 인자 부족 종료 코드 기대 2, 실제 $rc"
fi

echo "aggregate 시험: passed=$passed failed=$failed"
((failed == 0))
