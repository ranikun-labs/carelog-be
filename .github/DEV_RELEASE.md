# DEV release

`Carelog DEV release` 워크플로는 `dev`에 push될 때마다 자동 실행된다. `workflow_dispatch`로 수동 실행할 수도 있다. 수동 실행 시 `deploy_enabled`를 false로 두면 게시만 하고, true면 게시된 digest를 DEV에 배포한다. PROD 배포와 Terraform은 이 워크플로에 없다.

## 실행 순서

1. `test`: dispatch/push SHA에서 백엔드 테스트를 실행한다.
2. `migrate-build`: 이 커밋의 Flyway 마이그레이션 이미지를 빌드해 ECR에 push한다. DB와 SSM에는 접근하지 않는다.
3. `migrate-run`(deploy 권한):
   - SSM 파라미터 `/ranikun/dev/carelog/db-applied-sha`에서 "적용 완료" SHA를 읽는다. 읽기 실패, 파라미터 없음, placeholder(40자리 hex가 아닌 값)면 마이그레이션과 릴리즈를 모두 중단한다(fail-closed).
   - 읽은 SHA 이후 마이그레이션 파일이 바뀌었는지 판단한다. 바뀌었으면 Aurora 스냅샷을 먼저 뜬 뒤 `migrate`를 실행한다.
   - 항상 `validate`를 실행한다. `validate`가 exit 0으로 끝난 경우에만 이 커밋 SHA를 SSM에 기록한다(read-back 확인 포함). 어느 단계든 실패하면 SSM 값은 그대로 둔다.
   - 실패하면 뒤 `release` 단계로 넘어가지 않는다.
4. `release`: 공용 `platform-infra` 워크플로로 `carelog-be/Dockerfile`을 빌드해 digest를 게시하고, 배포가 허용되면 DEV에 배포한다.

`concurrency`로 직렬화한다. 같은 ref의 run은 서로 취소하지 않고 끝까지 기다리며, 대기 중인 run은 최신 push로 대체된다. 마이그레이션 태스크는 별도 그룹 `dev-carelog-db-migrate`로 한 번에 하나만 돈다.

## 필요한 저장소 변수

| 변수 | 용도 |
|---|---|
|---|---|
| `DB_APPLIED_SHA_CARELOG` | **제거 대기(폐기 예정).** 워크플로와 마이그레이션 게이트 어디서도 읽지 않는다. DEV 검증 run 이후 Owner가 GitHub 설정에서 삭제한다(아래 참고) |
| `DEV_DB_CLUSTER_ID` | 스냅샷을 뜰 Aurora 클러스터 ID |
| `DEV_MIGRATE_SUBNET_IDS` | 마이그레이션 ECS 태스크를 띄울 서브넷 |
| `DEV_MIGRATE_SECURITY_GROUP_ID` | 마이그레이션 ECS 태스크의 보안 그룹 |

마이그레이션 태스크는 `assignPublicIp=ENABLED`로 실행된다. 서브넷이 공개(IGW만 있고 NAT 없음)이므로 ECR 이미지 pull과 Secrets Manager 접근에 공인 IP가 필요하다. 인바운드 트래픽은 보안 그룹으로 막는다.

## 적용 SHA의 원천: SSM 파라미터

- 파라미터: `/ranikun/dev/carelog/db-applied-sha` (타입 `String`, 값은 40자리 커밋 SHA).
- 읽기·쓰기는 모두 `migrate-run`의 deployer 역할이 한다. publisher 역할에는 SSM 권한을 주지 않는다.
- 쓰기는 `validate`가 성공한 뒤에만 일어난다. 실패 경로에서는 쓰지 않는다.
- 쓰기 직전에 SSM을 다시 읽는다. 재읽기가 실패하면 step이 실패한다(fail-closed).
- 쓰기 판정 규칙 (`current` = 재읽은 SSM 값, 이 커밋 = `GITHUB_SHA`):

| `current` 상태 | 판정 | 동작 |
|---|---|---|
| 이 커밋과 같음 | 이미 기록됨 | 쓰지 않고 exit 0 |
| placeholder `PLACEHOLDER-SEED-REQUIRED` | 시드 전 | 이 커밋으로 기록 |
| 40자리 hex가 아닌 값 | 판정 불가 | 쓰지 않고 exit 1 |
| 40자리 hex지만 이력에 없음 | 알 수 없는 SHA | 쓰지 않고 exit 1 |
| `merge-base` 종료 코드가 0·1이 아님 | 판정 오류 | 쓰지 않고 exit 1 |
| 이 커밋의 조상 (이 커밋이 더 최신) | 과거 값 | 이 커밋으로 기록 |
| 이 커밋의 자손 (SSM이 더 최신) | 롤백 방지 | 쓰지 않고 exit 0 |
| 이 커밋과 분기 (조상도 자손도 아님) | 갈라진 이력 | 쓰지 않고 exit 1 |

- 알 수 없는 SHA나 분기된 SHA는 덮어쓰지 않는다. 사람이 값을 확인한 뒤 Owner가 SSM을 직접 고친다.
- 마이그레이션 판단 step(`pending`)도 같은 원칙을 따른다. 적용 SHA가 이력에 없거나 `merge-base`가 오류를 내면 `pending=true`로 넘기지 않고 exit 1로 중단한다. 적용 SHA가 이 커밋의 조상이 아니면(`merge-base` 종료 코드 1) 기존대로 `pending=true`이며, 최종 게이트는 `validate`다.

### DB 반영 기록: SSM 단일 정본

- 정본은 SSM 파라미터 `/ranikun/dev/carelog/db-applied-sha`다. 마이그레이션 게이트와 배포 입력 모두 이 값을 읽는다.
- `dev-release.yml`은 `db_applied_sha_ssm_parameter: /ranikun/dev/carelog/db-applied-sha`로 넘긴다. `platform-infra` 재사용 워크플로(bc75d8e 고정)가 이 입력을 우선 사용하고, 설정되어 있으면 `db_applied_sha` 입력은 무시된다.
- SSM 읽기 실패, placeholder, 빈 값, all-zero, 40자리 hex가 아닌 값은 배포를 **중단(fail-closed)**한다. 건너뛰기(skip)가 아니다. 값을 고친 뒤 다시 실행한다.
- 저장소 변수 `DB_APPLIED_SHA_CARELOG`는 어떤 워크플로도 읽지 않는다. 남아 있어도 배포 판단에 영향이 없다.
- 변수 삭제는 **검증된 DEV run이 확인된 뒤에만** 하고, Owner가 GitHub 저장소 설정에서 직접 한다. 이 PR은 변수를 삭제하지 않는다.

### 선행 조건과 Owner 승인 작업 (순서 고정)

- [ ] 머지 순서 확인: `platform-infra` IAM PR 머지·적용 → Owner 시드 → 이 PR 머지

1. `platform-infra` PR을 머지·적용해 deployer 역할에 `ssm:GetParameter`, `ssm:PutParameter`를 준다. 이 순서가 깨지면 `migrate-run`이 매 push마다 실패하고 DEV 배포가 막힌다(fail-closed).
2. SSM 파라미터를 만들고 시드한다. **Owner 승인이 필요한 수동 작업이다.** 시드 값은 Owner가 확인한 현재 적용 SHA와 같아야 한다. placeholder를 그대로 두면 파이프라인이 중단된다.
   - 시드 전 현재 값을 확인한다: `aws ssm get-parameter --name /ranikun/dev/carelog/db-applied-sha --query Parameter.Value --output text`
   - 시드: `aws ssm put-parameter --name /ranikun/dev/carelog/db-applied-sha --type String --overwrite --value <Owner가 확인한 40자리 SHA>`
3. 이 변경을 머지한다.
4. 머지 후 첫 DEV 배포 run이 SSM 값으로 통과하는지 확인한다(`migrate-run` 성공, SSM 값이 새 커밋 SHA로 갱신되고 read-back 통과).
5. 검증된 DEV run을 확인한 뒤에만, Owner가 GitHub 저장소 설정에서 변수 `DB_APPLIED_SHA_CARELOG`를 삭제한다. 삭제 전 `dev-release.yml`에 `db_applied_sha` 입력이 남아 있지 않은지 확인한다. 이 PR과 자동화는 변수를 삭제하지 않는다.

스냅샷 정리(오래된 `carelog-pre-migrate-*` 삭제)는 이 워크플로 범위 밖이며 별도로 처리한다.

## 주의: SSM 값이 틀렸거나 없을 때

- SSM 읽기 실패, 파라미터 없음, placeholder이면 `migrate-run`이 중단되고 `release`는 실행되지 않는다. 스냅샷·마이그레이션도 돌지 않는다.
- SSM 값이 유효한 SHA이지만 이력에 없으면 `migrate-run`이 exit 1로 중단한다(추측해서 마이그레이션을 돌리지 않는다). 이 경우 값을 확인하고 Owner가 고친다.
- SSM 값이 이력에 있지만 현재 커밋의 조상이 아니면 `pending=true`가 되어 마이그레이션을 다시 실행한다. 이때도 `validate`가 최종 게이트다.
- `validate` 성공 후 SSM 쓰기가 실패하면 `migrate-run`이 실패로 끝나 배포가 막힌다. DB는 이미 적용된 상태이므로 다음 run은 중복 스냅샷과 no-op migrate를 거쳐 값을 다시 기록한다.

## 기타

Terraform으로 관리되는 GitHub environment, access control, OIDC role, AWS 리소스는 이 파일로 만들거나 승인되지 않는다. 릴리즈가 성공했다고 제품 여정이 검증된 것은 아니다.

## 배포 결과 확인 (deploy-outcome)

- 공용 배포 워크플로는 DB 변경 대기로 건너뛰어도 성공으로 끝난다. `Carelog DEV deploy outcome` 작업이 실제 결과를 읽어 막힌 실행을 실패로 표시한다.
- 실패 메시지는 실행 요약과 `::error`에 남는다. test, migrate, release 중 어느 단계인지 적는다.
- 실패했을 때: DB 변경 대기면 `migrate-run` 로그에서 적용과 SSM 기록이 끝났는지 확인하고, dev 최신 실행을 다시 돌린다. SSM 값을 손으로 바꾸지 않는다. 값이 잘못됐다고 확인되면 Owner가 위 'SSM 값이 틀렸거나 없을 때' 절을 따라 고친다. test나 migrate 실패면 해당 단계 로그를 확인한다.
