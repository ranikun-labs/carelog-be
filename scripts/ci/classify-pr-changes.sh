#!/usr/bin/env bash
# PR 변경 파일을 보고 필수 검사(PR CI)를 돌릴지 정한다(RPL-672).
#
# 기본값은 '제품 코드 변경'이다. 문서로 인정하는 경로만 아래 doc 목록에 좁게 둔다.
# 그 밖의 경로, 알 수 없는 경로, 빈 목록, 심볼릭 링크·서브모듈은 모두 검사를 실행한다.
# 이름 바꿈과 삭제는 옛 경로와 새 경로를 모두 본다(--no-renames).
#
# 사용: classify-pr-changes.sh <base-sha> <head-sha>
#   cwd는 head 체크아웃이어야 하며 merge-base 계산에 전체 이력이 필요하다(fetch-depth: 0).
# stdout: run_checks=<true|false>, docs_only=<true|false> (GITHUB_OUTPUT 형식). 로그는 stderr.
# 목록 계산 실패는 0이 아닌 종료 코드로 끝난다(판정 job 실패 → 집계 실패).
set -euo pipefail

# 경로 하나의 범주를 stdout으로 낸다. 범주 라벨은 로그·시험용이고, 실행 결정은 doc 여부만으로 한다.
category_of_path() {
  local p=$1
  case "$p" in
    ""|/*|*..*) echo unknown; return ;;
  esac
  case "$p" in
    docs/*.md|AGENTS.md|CLAUDE.md|README.md) echo doc ;;
    .github/workflows/*) echo workflow ;;
    carelog-be/src/main/resources/db/migration/*|scripts/ci/check-migrations.sh|scripts/ci/test-check-migrations.sh) echo migration ;;
    carelog-be/src/lambda/*|carelog-be/src/lambdaTest/*|docker/rds-ca/*) echo lambda ;;
    carelog-be/src/main/*|carelog-be/src/test/*|carelog-be/build.gradle|build.gradle|settings.gradle|gradle/*|gradlew|gradlew.bat|scripts/*|docker/*|docker-compose*.yml|carelog-be/*) echo product ;;
    *) echo unknown ;;
  esac
}

main() {
  local base=${1:-} head=${2:-}
  if [[ -z $base || -z $head ]]; then
    echo "사용: $0 <base-sha> <head-sha>" >&2
    exit 2
  fi

  local raw
  raw=$(mktemp)

  # 목록 계산 실패(잘못된 SHA, 이력 부족 등)는 조용히 넘기지 않고 실패시킨다.
  if ! git diff --raw -z --no-renames "$base...$head" > "$raw"; then
    rm -f "$raw"
    echo "변경 파일 목록 계산 실패: 검사 판정을 할 수 없어 실패 처리한다." >&2
    exit 1
  fi

  local total=0 non_doc=0 meta path cat
  local -a fields
  while IFS= read -r -d '' meta; do
    if ! IFS= read -r -d '' path; then
      rm -f "$raw"
      echo "변경 목록 형식 오류: 경로가 빠졌다. 실패 처리한다." >&2
      exit 1
    fi
    total=$((total + 1))
    # meta 형식: :<old-mode> <new-mode> <old-sha> <new-sha> <status>
    read -r -a fields <<< "${meta#:}"
    cat=$(category_of_path "$path")
    case "${fields[0]:-}:${fields[1]:-}" in
      120000:*|*:120000|160000:*|*:160000)
        cat=unknown  # 심볼릭 링크·서브모듈은 문서로 보지 않는다.
        ;;
    esac
    echo "  [$cat] ${fields[4]:-?} $path" >&2
    if [[ $cat != doc ]]; then
      non_doc=$((non_doc + 1))
    fi
  done < "$raw"
  rm -f "$raw"

  local run docs
  if ((total == 0)); then
    echo "변경 파일 0개: 안전하게 검사를 실행한다." >&2
    run=true; docs=false
  elif ((non_doc == 0)); then
    echo "문서만 변경($total개): 필수 검사를 건너뛴다." >&2
    run=false; docs=true
  else
    echo "제품·기타 변경 $non_doc/$total개: 필수 검사를 모두 실행한다." >&2
    run=true; docs=false
  fi
  echo "run_checks=$run"
  echo "docs_only=$docs"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  main "$@"
fi
