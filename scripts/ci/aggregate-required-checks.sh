#!/usr/bin/env bash
# carelog-required 집계 판정(RPL-672). 필수 검사 결과가 계약을 만족하는지 본다.
#
# 사용: aggregate-required-checks.sh <classify-result> <run_checks> <이름>=<결과> ...
# 규칙:
#  - 판정(classify) 결과는 success여야 한다.
#  - run_checks는 true 또는 false여야 한다(그 밖·빈 값은 실패).
#  - run_checks=true: 모든 검사가 success여야 한다. skipped(예상 밖 건너뜀), cancelled, failure, 빈 값은 실패.
#  - run_checks=false: 모든 검사가 skipped 또는 success여야 한다. failure, cancelled, 빈 값은 실패.
#  - 검사 결과가 하나도 없으면 실패한다.
# 종료 코드: 0 통과, 1 실패, 2 사용 오류.
set -uo pipefail

# 집계 계약: 이 이름의 검사 결과가 모두 있어야 한다. 빠지면 실패한다(누락 = 검사 미실행 취급).
EXPECTED_CHECKS=(product-test migration-checks customer-api)

aggregate() {
  local classify=$1 run=$2
  shift 2
  local fail=0 kv name res

  if [[ $classify != success ]]; then
    echo "FAIL 판정(classify)=${classify:-빈 값} (success여야 함)"
    fail=1
  fi
  case $run in
    true|false) ;;
    *) echo "FAIL run_checks='${run}' (true/false여야 함)"; fail=1 ;;
  esac
  if (($# == 0)); then
    echo "FAIL 검사 결과가 하나도 없다"
    fail=1
  fi

  local seen=" " expected
  for kv in "$@"; do
    name=${kv%%=*}
    res=${kv#*=}
    if [[ -z $name || $kv != *=* ]]; then
      echo "FAIL 형식 오류: '$kv'"
      fail=1
      continue
    fi
    seen+="$name "
    case "$run:$res" in
      true:success|false:success|false:skipped)
        echo "ok   $name=$res" ;;
      true:skipped)
        echo "FAIL $name=skipped: 실행이 필요한데 건너뛰었다(예상 밖 skipped)"; fail=1 ;;
      *)
        echo "FAIL $name=${res:-빈 값} (run_checks=$run)"; fail=1 ;;
    esac
  done

  for expected in "${EXPECTED_CHECKS[@]}"; do
    if [[ $seen != *" $expected "* ]]; then
      echo "FAIL $expected 결과가 집계 입력에 없다(누락)"
      fail=1
    fi
  done

  return "$fail"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  if (($# < 2)); then
    echo "사용: $0 <classify-result> <run_checks> [이름=결과 ...]" >&2
    exit 2
  fi
  if aggregate "$@"; then
    echo "carelog-required: PASS"
    exit 0
  fi
  echo "carelog-required: FAIL"
  exit 1
fi
