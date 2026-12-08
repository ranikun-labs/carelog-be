#!/usr/bin/env bash
# Flyway 마이그레이션 파일(V<버전>__<설명>.sql)이 PR 단계에서 잘못 들어오는 것을 막는다.
# DB에 접속하지 않고 git 비교만 한다. 적용 여부 검사는 배포 단계가 맡는다.
#
# 사용법: check-migrations.sh <base-ref> [head-ref]
#   base-ref: 통합 브랜치 기준점 (PR에서는 github.event.pull_request.base.sha)
#   head-ref: 검사할 커밋 (기본 HEAD)
# 환경변수 MIGRATION_DIR: 저장소 루트 기준 마이그레이션 디렉터리
#
# 검사 항목 (fail-closed: 애매하면 실패)
#   0) 마이그레이션 디렉터리 하위 폴더의 파일은 모두 실패 (Flyway 기본 위치 밖에 있는 V 파일 방지)
#   1) base 시점에 있던 V 파일을 수정·삭제·타입 변경하지 않았는가
#      (기준은 merge-base: base가 PR 이후 앞으로 간 부분은 PR 변경으로 보지 않는다)
#   2) head 안에서 같은 버전 번호가 2개 이상 없는가 (V10__a 와 V010__b 는 같은 버전)
#   3) 파일명 형식이 맞는가 (V로 시작하거나 .sql로 끝나는 파일 전부), 새 V 파일 버전이 base 최대 버전보다 큰가
#   4) 새로 추가된 V 파일 원문 전체(주석·문자열 포함, 대소문자 무시)에 파괴적 구문이 있으면
#      '-- destructive-approved: <Jira 키> <사유>' 승인 줄이 있어야 한다. 승인 줄 자체는 검사에서 뺀다.
#      주석과 문자열을 구분하지 않는 이유: SQL 문자열 문법(E'', $$ 달러 인용 등)을 파서 없이 정확히 따를 수 없다.
#      놓치는 것(거짓 성공)보다 걸리는 것(안전 쪽 오탐)을 택한다. 오탐은 승인 줄로 푼다.
#
# 알려진 한계
#   - 파괴적 구문 검사는 정규식이다. 목록에 없는 구문(DROP VIEW 등)은 잡지 못한다.
#   - 승인 줄은 파일 단위다. 한 파일에 승인 줄이 있으면 그 파일의 파괴적 구문 검사 전체가 통과한다.
#   - 버전 세그먼트는 18자리 이하만 지원한다 (그 이상은 실패 처리).
#   - 승인 줄은 줄 맨 앞의 '--'만 인정하지만, 문자열 리터럴 안의 줄이 우연히 그 형태면 승인으로 인정된다(MINOR-4).
set -euo pipefail
export LC_ALL=C

BASE_REF=${1:?usage: check-migrations.sh <base-ref> [head-ref]}
HEAD_REF=${2:-HEAD}
MIGRATION_DIR=${MIGRATION_DIR:-carelog-be/src/main/resources/db/migration}
MIGRATION_DIR=${MIGRATION_DIR%/}

NAME_RE='^V[0-9]+(_[0-9]+)*__[a-z0-9_]+\.sql$'
DESTRUCTIVE_RE='\b(drop[[:space:]]+(table|column|constraint|index)|truncate|delete[[:space:]]+from|rename|alter[[:space:]]+column[^;]*[[:space:]]type|alter[[:space:]]+table[[:space:]]+[^[:space:]]+[[:space:]]+alter[[:space:]]+(column[[:space:]]+)?[^[:space:]]+[[:space:]]+(set[[:space:]]+data[[:space:]]+)?type)\b'
APPROVAL_RE='^[[:space:]]*--[[:space:]]*destructive-approved:[[:space:]]+[A-Z][A-Z0-9]+-[0-9]+[[:space:]]+[^[:space:]]'

failures=0
fail() {
  echo "FAIL: $1 - $2"
  failures=$((failures + 1))
}

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# 버전 문자열(예: 1_02)을 정규형으로 바꾼다. 세그먼트는 10진수로 보고, 뒤쪽 0 세그먼트는 제거한다.
normalize_version() {
  local -a segs=() out=()
  local s
  IFS=_ read -r -a segs <<< "$1"
  for s in "${segs[@]}"; do
    out+=("$((10#$s))")
  done
  while ((${#out[@]} > 1)) && [[ ${out[${#out[@]} - 1]} -eq 0 ]]; do
    unset "out[${#out[@]} - 1]"
  done
  local IFS=_
  echo "${out[*]}"
}

# 정규형 두 버전을 비교한다. 출력: -1 / 0 / 1
vcmp() {
  local -a a=() b=()
  local i n x y
  IFS=_ read -r -a a <<< "$1"
  IFS=_ read -r -a b <<< "$2"
  n=${#a[@]}
  if ((${#b[@]} > n)); then n=${#b[@]}; fi
  for ((i = 0; i < n; i++)); do
    x=${a[i]:-0}
    y=${b[i]:-0}
    if ((x < y)); then echo -1; return; fi
    if ((x > y)); then echo 1; return; fi
  done
  echo 0
}

# 파일명에서 정규형 버전을 꺼낸다. 세그먼트가 너무 길면 실패 코드(1)를 반환한다.
version_of() {
  local name=$1 ver seg
  ver=${name%%__*}
  ver=${ver#V}
  for seg in ${ver//_/ }; do
    if ((${#seg} > 18)); then return 1; fi
  done
  normalize_version "$ver"
}

# 승인 줄을 뺀 원문을 ';' 단위 문장으로 나누고 소문자로 바꾼다. 주석·문자열을 구분하지 않는다.
split_statements() {
  tr '\n' ' ' | tr ';' '\n' | tr '[:upper:]' '[:lower:]'
}

# 보조 사본: /* */ 를 공백으로, -- 부터 줄 끝까지 지우고, 줄바꿈을 공백으로 바꾼다. 따옴표는 고려하지 않는다.
# 주석이 키워드 사이에 끼어도(DROP /* c */ TABLE, DROP -- c 다음 줄 TABLE) 한 문장으로 붙여 준다.
# 원문 검사와 합집합으로 판정하므로, 보조 사본이 과하게 지워도 거짓 PASS는 생기지 않는다(원문이 남는다).
aux_copy() {
  awk '
  { buf = buf $0 "\n" }
  END {
    out = ""; n = length(buf); i = 1
    while (i <= n) {
      c2 = substr(buf, i, 2)
      if (c2 == "/*") {
        p = index(substr(buf, i + 2), "*/")
        if (p == 0) { i = n + 1 } else { i = i + p + 3; out = out " " }
        continue
      }
      if (c2 == "--") {
        p = index(substr(buf, i), "\n")
        if (p == 0) { i = n + 1 } else { i = i + p - 1 }
        continue
      }
      ch = substr(buf, i, 1)
      out = out (ch == "\n" ? " " : ch)
      i++
    }
    printf "%s", out
  }'
}

if ! git rev-parse --verify -q "$BASE_REF^{commit}" >/dev/null; then
  echo "ERROR: base 기준 커밋을 찾을 수 없습니다: $BASE_REF" >&2
  exit 2
fi
if ! git rev-parse --verify -q "$HEAD_REF:$MIGRATION_DIR" >/dev/null; then
  echo "ERROR: head($HEAD_REF)에 마이그레이션 디렉터리가 없습니다: $MIGRATION_DIR" >&2
  exit 2
fi
if ! git rev-parse --verify -q "$BASE_REF:$MIGRATION_DIR" >/dev/null; then
  echo "ERROR: base($BASE_REF)에 마이그레이션 디렉터리가 없습니다: $MIGRATION_DIR" >&2
  exit 2
fi
MB=$(git merge-base "$BASE_REF" "$HEAD_REF") || { echo "ERROR: merge-base를 찾을 수 없습니다" >&2; exit 2; }

# 변경 목록: -z로 읽어 경로 인용·공백 문제를 피한다. 형식: <상태>\0<경로>\0 ...
git -c core.quotePath=false diff -z --name-status --no-renames "$MB" "$HEAD_REF" -- "$MIGRATION_DIR/" > "$tmp/changes"

# ---- 검사 1: 기존 V 파일 수정·삭제·타입 변경 금지 (merge-base 대비) ----
{
  while IFS= read -r -d '' status && IFS= read -r -d '' path; do
    name=${path##*/}
    [[ $name == V*.sql ]] || continue
    case $status in
      M|D|T) fail "$path" "이미 병합된 V 파일을 수정·삭제했습니다(status $status). Flyway 체크섬이 깨져 배포가 멈춥니다" ;;
    esac
  done < "$tmp/changes"
}

# ---- 검사 0·2·3(형식): head의 마이그레이션 디렉터리 전체(하위 폴더 포함) 파일 목록 ----
git -c core.quotePath=false ls-tree -r -z --name-only "$HEAD_REF" -- "$MIGRATION_DIR/" > "$tmp/head_list"
: > "$tmp/head_versions"
while IFS= read -r -d '' path; do
  dir=${path%/*}
  name=${path##*/}
  if [[ $dir != "$MIGRATION_DIR" ]]; then
    fail "$path" "마이그레이션 디렉터리 하위 폴더의 파일은 허용되지 않습니다(Flyway 기본 위치 밖)"
    continue
  fi
  lname=${name,,}
  # V로 시작하거나 .sql로 끝나는 파일은 전부 형식 검사 대상이다 (대소문자 무시로 확장자 우회 방지)
  if [[ $name != V* && $lname != *.sql ]]; then
    continue
  fi
  if [[ ! $name =~ $NAME_RE ]]; then
    fail "$path" "파일명 형식 위반. V<버전>__<영소문자·숫자·_ 설명>.sql 이어야 합니다"
    continue
  fi
  if ! nver=$(version_of "$name"); then
    fail "$path" "버전 번호가 너무 깁니다(세그먼트 18자리 초과)"
    continue
  fi
  printf '%s\t%s\n' "$nver" "$path" >> "$tmp/head_versions"
done < "$tmp/head_list"

# ---- 검사 2: 버전 중복 금지 (head 전체) ----
while IFS=$'\t' read -r nver path; do
  fail "$path" "버전 $nver 이(가) 중복됩니다(숫자로 같은 버전이 2개 이상)"
done < <(awk -F'\t' 'NR == FNR { c[$1]++; next } c[$1] > 1 { print $1 "\t" $2 }' "$tmp/head_versions" "$tmp/head_versions")

# ---- 검사 3(순서): base 최대 버전 계산 ----
base_max=""
git -c core.quotePath=false ls-tree -r -z --name-only "$BASE_REF" -- "$MIGRATION_DIR/" > "$tmp/base_list"
while IFS= read -r -d '' path; do
  name=${path##*/}
  [[ $name =~ $NAME_RE ]] || continue
  nver=$(version_of "$name") || continue
  if [[ -z $base_max ]] || [[ $(vcmp "$nver" "$base_max") == 1 ]]; then
    base_max=$nver
  fi
done < "$tmp/base_list"

# ---- 검사 3(순서)·4(파괴적 변경): 새로 추가된 V 파일 ----
while IFS= read -r -d '' status && IFS= read -r -d '' path; do
  [[ $status == A ]] || continue
  name=${path##*/}
  [[ $name =~ $NAME_RE ]] || continue   # 형식 위반은 위에서 이미 보고됨
  nver=$(version_of "$name") || continue
  if [[ -n $base_max ]] && [[ $(vcmp "$nver" "$base_max") != 1 ]]; then
    fail "$path" "새 버전 $nver 은(는) base 최대 버전 $base_max 보다 커야 합니다(outOfOrder 방지)"
  fi
  git show "$HEAD_REF:$path" > "$tmp/cur.sql"
  # NUL 바이트가 있으면 텍스트 SQL이 아니다. grep이 바이너리로 판정해 PASS 되는 것을 막는다.
  if [[ $(LC_ALL=C tr -cd '\000' < "$tmp/cur.sql" | wc -c) -gt 0 ]]; then
    fail "$path" "NUL 바이트가 있어 텍스트 SQL이 아닙니다"
    continue
  fi
  # 승인 줄만 검사에서 빼고, 나머지 원문 전체를 본다 (주석·문자열 포함)
  grep -aEv "$APPROVAL_RE" "$tmp/cur.sql" > "$tmp/scan.sql" || true
  # 원문 사본 + 보조 사본(주석 제거 후 이어붙임) 합집합으로 판정한다
  hits=$( { split_statements < "$tmp/scan.sql"; aux_copy < "$tmp/scan.sql" | split_statements; } | grep -aE "$DESTRUCTIVE_RE" || true)
  if [[ -n $hits ]] && ! grep -aEq "$APPROVAL_RE" "$tmp/cur.sql"; then
    fail "$path" "파괴적 구문(DROP/TRUNCATE/DELETE FROM/ALTER COLUMN TYPE/RENAME 등)이 있습니다. '-- destructive-approved: <Jira 키> <사유>' 주석이 필요합니다"
  fi
done < "$tmp/changes"

if ((failures > 0)); then
  echo "RESULT: FAIL ($failures건)"
  exit 1
fi
echo "RESULT: PASS (base=$BASE_REF head=$HEAD_REF dir=$MIGRATION_DIR)"
