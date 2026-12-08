#!/usr/bin/env bash
# check-migrations.sh 의 동작을 임시 git 저장소에서 검증한다.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")" && pwd)
CHECK="$ROOT/check-migrations.sh"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

repo="$tmp/repo"
git init -q "$repo"
cd "$repo"
git symbolic-ref HEAD refs/heads/main
git config user.email "test@example.com"
git config user.name "migration-check-test"
export MIGRATION_DIR=db/migration

mkdir -p "$MIGRATION_DIR"
for v in 1 2 3 4 5 6 7 8 9 10; do
  printf 'CREATE TABLE t%s (id bigint primary key);\n' "$v" > "$MIGRATION_DIR/V${v}__base_${v}.sql"
done
git add -A
git commit -q -m "base: V1~V10"

passed=0
failed=0

# run_case <이름> <PASS|FAIL> <설정 함수> [출력에 포함돼야 할 문자열]
run_case() {
  local name=$1 expected=$2 setup=$3 must=${4:-}
  local out rc
  git checkout -q -f -B "case-$name" main
  git reset -q --hard main
  git clean -fdq
  "$setup"
  git add -A
  git commit -q --allow-empty -m "case: $name"
  set +e
  out=$("$CHECK" main HEAD 2>&1)
  rc=$?
  set -e
  local ok=1
  if [[ $expected == PASS && $rc -ne 0 ]]; then ok=0; fi
  if [[ $expected == FAIL && $rc -eq 0 ]]; then ok=0; fi
  if [[ -n $must && $out != *"$must"* ]]; then ok=0; fi
  if ((ok)); then
    passed=$((passed + 1))
    echo "ok   - $name ($expected)"
  else
    failed=$((failed + 1))
    echo "FAIL - $name: 기대 $expected, 실제 rc=$rc"
    echo "$out" | sed 's/^/    /'
  fi
}

# ---- 설정 함수 ----
s_split_block()   { printf 'DROP /* c */ TABLE t;\n' > "$MIGRATION_DIR/V11__split_block.sql"; }
s_split_nospace() { printf 'DROP/**/TABLE t;\n' > "$MIGRATION_DIR/V11__split_nospace.sql"; }
s_split_line()    { printf 'DROP -- c\nTABLE t;\n' > "$MIGRATION_DIR/V11__split_line.sql"; }
s_nul_byte()      { printf 'SELECT 1;\n\000DROP TABLE t;\n' > "$MIGRATION_DIR/V11__nul.sql"; }
s_ok_new()        { printf 'CREATE TABLE n11 (id bigint);\n' > "$MIGRATION_DIR/V11__add_n11.sql"; }
s_modify_base()   { printf -- '-- changed\n' >> "$MIGRATION_DIR/V2__base_2.sql"; }
s_delete_base()   { rm "$MIGRATION_DIR/V2__base_2.sql"; }
s_rename_base()   { git mv "$MIGRATION_DIR/V2__base_2.sql" "$MIGRATION_DIR/V2__renamed.sql"; }
s_dup_version()   { printf 'SELECT 1;\n' > "$MIGRATION_DIR/V11__a.sql"; printf 'SELECT 2;\n' > "$MIGRATION_DIR/V011__b.sql"; }
s_bad_upper()     { printf 'SELECT 1;\n' > "$MIGRATION_DIR/V11__AddX.sql"; }
s_bad_dash()      { printf 'SELECT 1;\n' > "$MIGRATION_DIR/V11-add.sql"; }
s_out_of_order()  { printf 'SELECT 1;\n' > "$MIGRATION_DIR/V9_5__mid.sql"; }
s_drop_table()    { printf 'DROP TABLE t1;\n' > "$MIGRATION_DIR/V11__drop.sql"; }
s_alter_multi()   { printf 'ALTER TABLE t1\n  ALTER COLUMN id TYPE int;\n' > "$MIGRATION_DIR/V11__alter.sql"; }
s_delete_multi()  { printf 'DELETE\nFROM t1;\n' > "$MIGRATION_DIR/V11__del.sql"; }
s_comment_only()  { printf -- '-- DROP TABLE old_x (legacy note)\nCREATE TABLE y (id int);\n' > "$MIGRATION_DIR/V11__note.sql"; }
s_approved()      { printf -- '-- destructive-approved: RPL-387 임시 테이블 정리\nDROP TABLE t1;\n' > "$MIGRATION_DIR/V11__approved.sql"; }
s_approve_nokey() { printf -- '-- destructive-approved: 사유만\nDROP TABLE t1;\n' > "$MIGRATION_DIR/V11__nokey.sql"; }
s_block_comment() { printf '/* DROP TABLE x; */ CREATE TABLE z (id int);\n' > "$MIGRATION_DIR/V11__block.sql"; }
s_non_sql()       { printf 'notes\n' > "$MIGRATION_DIR/README.md"; }
s_modify_other()  { printf 'x\n' > "$tmp/outside.txt"; mkdir -p docs && cp "$tmp/outside.txt" docs/note.txt; }
s_nested_dup()    { printf 'SELECT 1;\n' > "$MIGRATION_DIR/V11__a.sql"; mkdir -p "$MIGRATION_DIR/hotfix"; printf 'SELECT 2;\n' > "$MIGRATION_DIR/hotfix/V11__b.sql"; }
s_nested_badname(){ mkdir -p "$MIGRATION_DIR/hotfix"; printf 'SELECT 1;\n' > "$MIGRATION_DIR/hotfix/V11-bad.sql"; }
s_nested_valid()  { mkdir -p "$MIGRATION_DIR/hotfix"; printf 'SELECT 1;\n' > "$MIGRATION_DIR/hotfix/V12__ok.sql"; }
s_upper_ext()     { printf 'SELECT 1;\n' > "$MIGRATION_DIR/V11__add.SQL"; }
s_quoted_slash()  { printf "INSERT INTO t VALUES ('/*');\nDROP TABLE t;\n" > "$MIGRATION_DIR/V11__quoted_slash.sql"; }
s_quoted_dash()   { printf "INSERT INTO t VALUES ('--'); DROP TABLE t;\n" > "$MIGRATION_DIR/V11__quoted_dash.sql"; }
s_unclosed_block(){ printf '/* open\nCREATE TABLE q (id int);\n' > "$MIGRATION_DIR/V11__unclosed.sql"; }
s_quoted_ok()     { printf "INSERT INTO t VALUES ('/* not a comment');\nINSERT INTO t VALUES ('it''s -- x');\nCREATE TABLE r (id int);\n" > "$MIGRATION_DIR/V11__quoted_ok.sql"; }
s_dollar_quote()  { printf 'INSERT INTO t VALUES ($$it'"'"'s$$, '"'"'--'"'"'); DROP TABLE t;\n' > "$MIGRATION_DIR/V11__dollar1.sql"; }
s_escape_string() { printf "INSERT INTO t VALUES (E'a\\\\'-- x'); DROP TABLE t;\n" > "$MIGRATION_DIR/V11__escape.sql"; }
s_dollar_tagged() { printf 'INSERT INTO t VALUES ($$x$$, $$--$$); DROP TABLE t;\n' > "$MIGRATION_DIR/V11__dollar3.sql"; }
s_do_block_ok()   { printf "DO \$\$ BEGIN RAISE NOTICE 'x'; END \$\$;\n" > "$MIGRATION_DIR/V11__do_block.sql"; }
s_approved_quoted(){ printf -- '-- destructive-approved: RPL-387 테스트 데이터 정리\nINSERT INTO t VALUES ($$x$$, $$--$$); DROP TABLE t;\n' > "$MIGRATION_DIR/V11__approved_q.sql"; }

run_case ok_new_v11            PASS s_ok_new
run_case modify_base_v2       FAIL s_modify_base "수정·삭제"
run_case delete_base_v2       FAIL s_delete_base "수정·삭제"
run_case rename_base_v2       FAIL s_rename_base "수정·삭제"
run_case dup_version          FAIL s_dup_version "중복"
run_case bad_name_upper       FAIL s_bad_upper "파일명 형식"
run_case bad_name_dash        FAIL s_bad_dash "파일명 형식"
run_case out_of_order         FAIL s_out_of_order "outOfOrder"
run_case destructive_drop     FAIL s_drop_table "파괴적"
run_case destructive_alter    FAIL s_alter_multi "파괴적"
run_case destructive_delete   FAIL s_delete_multi "파괴적"
run_case comment_only_fail    FAIL s_comment_only "파괴적"
run_case approved_pass        PASS s_approved
run_case approval_without_key FAIL s_approve_nokey "파괴적"
run_case block_comment_fail   FAIL s_block_comment "파괴적"
run_case non_sql_ignored      PASS s_non_sql
run_case other_path_pass      PASS s_modify_other
run_case nested_dup_v11       FAIL s_nested_dup "하위 폴더"
run_case nested_bad_name      FAIL s_nested_badname "하위 폴더"
run_case nested_valid_name    FAIL s_nested_valid "하위 폴더"
run_case upper_ext_sql        FAIL s_upper_ext "파일명 형식"
run_case quoted_slash_then_drop FAIL s_quoted_slash "파괴적"
run_case quoted_dash_then_drop  FAIL s_quoted_dash "파괴적"
run_case unclosed_block_no_drop_pass PASS s_unclosed_block
run_case quoted_no_destructive_pass  PASS s_quoted_ok
run_case reviewer_dollar_quote_fail  FAIL s_dollar_quote "파괴적"
run_case reviewer_e_string_fail      FAIL s_escape_string "파괴적"
run_case reviewer_dollar_tagged_fail FAIL s_dollar_tagged "파괴적"
run_case do_block_no_destructive_pass PASS s_do_block_ok
run_case approved_with_quoted_drop_pass PASS s_approved_quoted
run_case reviewer_split_block_fail   FAIL s_split_block "파괴적"
run_case reviewer_split_nospace_fail FAIL s_split_nospace "파괴적"
run_case reviewer_split_line_fail    FAIL s_split_line "파괴적"
run_case reviewer_nul_byte_fail      FAIL s_nul_byte "NUL"

echo "RESULT: passed=$passed failed=$failed"
if ((failed > 0)); then exit 1; fi
