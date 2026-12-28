#!/usr/bin/env bash
# classify-pr-changes.sh 의 분류 표와 실제 git 변경(추가·삭제·이름 바꿈·심볼릭 링크·빈 목록·잘못된 SHA)을 시험한다.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")" && pwd)
CLASSIFY="$ROOT/classify-pr-changes.sh"
# shellcheck source=/dev/null
source "$CLASSIFY"

passed=0
failed=0

ok() { passed=$((passed + 1)); echo "ok   - $1"; }
ng() { failed=$((failed + 1)); echo "FAIL - $1"; }

# ---- 1. 경로 범주 표 ----
# expect_cat <경로> <기대 범주>
expect_cat() {
  local got
  got=$(category_of_path "$1")
  if [[ $got == "$2" ]]; then ok "category $1 -> $2"; else ng "category $1: 기대 $2, 실제 $got"; fi
}
expect_cat "docs/operations/pr-required-check.md" doc
expect_cat "docs/ERD_v1.md" doc
expect_cat "docs/contracts/x/y.md" doc
expect_cat "AGENTS.md" doc
expect_cat "CLAUDE.md" doc
expect_cat "README.md" doc
expect_cat "docs/../carelog-be/src/main/java/A.java" unknown
expect_cat "docs/x.md.sh" unknown
expect_cat "docs/x.txt" unknown
expect_cat "/etc/passwd" unknown
expect_cat "" unknown
expect_cat "notes.md" unknown
expect_cat "carelog-be/src/main/java/A.java" product
expect_cat "carelog-be/src/main/resources/db/migration/V12__x.sql" migration
expect_cat "carelog-be/src/lambda/Handler.java" lambda
expect_cat "carelog-be/src/lambdaTest/HandlerTest.java" lambda
expect_cat ".github/workflows/dev-release.yml" workflow
expect_cat "scripts/ci/check-migrations.sh" migration
expect_cat "build.gradle" product
expect_cat "carelog-be/build.gradle" product

# ---- 2. 실제 git 변경 ----
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
GIT=(git -c user.email=test@example.com -c user.name=classify-test)

# new_repo <이름>: 기준 커밋을 만들고 cwd를 그 저장소로 바꾼다. 기준 SHA는 BASE에 둔다.
new_repo() {
  local dir="$TMP/$1"
  mkdir -p "$dir"
  cd "$dir"
  git init -q
  mkdir -p docs carelog-be/src/main/java carelog-be/src/main/resources/db/migration carelog-be/src/lambda .github/workflows scripts/ci
  echo "# doc" > docs/base.md
  echo "class A {}" > carelog-be/src/main/java/A.java
  echo "CREATE TABLE t(id int);" > carelog-be/src/main/resources/db/migration/V1__base.sql
  echo "class L {}" > carelog-be/src/lambda/L.java
  echo "plugins {}" > carelog-be/build.gradle
  echo "name: w" > .github/workflows/w.yml
  echo "echo ci" > scripts/ci/x.sh
  echo "# readme" > README.md
  "${GIT[@]}" add -A
  "${GIT[@]}" commit -q -m "base"
  BASE=$(git rev-parse HEAD)
}

# run_case <이름> <기대 run_checks> <설정 함수>: 설정 후 커밋하고 분류를 실행한다.
run_case() {
  local name=$1 expect=$2 setup=$3 head out rc
  new_repo "$name"
  "$setup"
  "${GIT[@]}" add -A
  "${GIT[@]}" commit -q --allow-empty -m "change"
  head=$(git rev-parse HEAD)
  set +e
  out=$(bash "$CLASSIFY" "$BASE" "$head" 2>/dev/null)
  rc=$?
  set -e
  local got
  got=$(sed -n 's/^run_checks=//p' <<< "$out")
  if ((rc == 0)) && [[ $got == "$expect" ]]; then
    ok "$name (run_checks=$expect)"
  else
    ng "$name: 기대 run_checks=$expect, 실제 rc=$rc run_checks=$got"
  fi
}

s_docs_only()        { echo "# changed" > docs/base.md; echo "# new" > docs/new.md; }
s_docs_root()        { echo "# changed" > AGENTS.md; echo "x" >> README.md; }
s_docs_nested()      { mkdir -p docs/a/b; echo "# deep" > docs/a/b/c.md; }
s_docs_space()       { echo "# sp" > "docs/has space.md"; }
s_docs_delete()      { git rm -q docs/base.md; }
s_docs_chmod()       { chmod +x docs/base.md; }
s_java_change()      { echo "class B {}" >> carelog-be/src/main/java/A.java; }
s_migration()        { echo "CREATE TABLE u(id int);" > carelog-be/src/main/resources/db/migration/V2__u.sql; }
s_lambda()           { echo "class M {}" >> carelog-be/src/lambda/L.java; }
s_workflow()         { echo "name: w2" >> .github/workflows/w.yml; }
s_ci_script()        { echo "echo ci2" >> scripts/ci/x.sh; }
s_java_delete()      { git rm -q carelog-be/src/main/java/A.java; }
s_rename_out_of_docs() { mkdir -p docs/x; git mv docs/base.md docs/x/moved.txt; }
s_rename_java_to_doc() { git mv carelog-be/src/main/java/A.java docs/A.md; }
s_rename_doc_to_java() { git mv docs/base.md carelog-be/src/main/java/Base.java; }
s_unknown_file()     { echo "bin" > data.bin; }
s_symlink_doc()      { ln -s ../carelog-be/src/main/java/A.java docs/link.md; }
s_empty()            { :; }
s_gradle_wrapper()   { echo "#!/bin/sh" > gradlew; }

run_case "docs 파일만 수정" false s_docs_only
run_case "루트 AGENTS/README 수정" false s_docs_root
run_case "docs 하위 폴더 md" false s_docs_nested
run_case "docs 공백 이름" false s_docs_space
run_case "docs 파일 삭제" false s_docs_delete
run_case "docs 파일 실행 권한만 변경" false s_docs_chmod
run_case "제품 코드(java) 수정" true s_java_change
run_case "migration SQL 추가" true s_migration
run_case "lambda 소스 수정" true s_lambda
run_case "workflow 자체 수정" true s_workflow
run_case "CI 스크립트 수정" true s_ci_script
run_case "제품 코드 삭제" true s_java_delete
run_case "제품 코드를 docs로 이름 바꿈(옛 경로 위장 차단)" true s_rename_java_to_doc
run_case "docs를 제품 경로로 이름 바꿈" true s_rename_doc_to_java
run_case "docs를 docs 아닌 파일로 이름 바꿈" true s_rename_out_of_docs
run_case "알 수 없는 파일" true s_unknown_file
run_case "docs 이름의 심볼릭 링크" true s_symlink_doc
run_case "gradlew 변경" true s_gradle_wrapper
run_case "빈 변경 목록" true s_empty

# 잘못된 base SHA: 목록 계산 실패는 실패로 끝나야 한다.
new_repo "bad-sha"
echo "x" >> docs/base.md
"${GIT[@]}" commit -qam "x"
set +e
bash "$CLASSIFY" "0000000000000000000000000000000000000000" HEAD > /dev/null 2>&1
rc=$?
set -e
if ((rc != 0)); then ok "잘못된 base SHA는 실패"; else ng "잘못된 base SHA가 성공으로 끝났다"; fi

# 인자 누락은 사용 오류(2)
set +e
bash "$CLASSIFY" > /dev/null 2>&1
rc=$?
set -e
if ((rc == 2)); then ok "인자 누락은 종료 코드 2"; else ng "인자 누락 종료 코드 기대 2, 실제 $rc"; fi

echo "classify 시험: passed=$passed failed=$failed"
((failed == 0))
