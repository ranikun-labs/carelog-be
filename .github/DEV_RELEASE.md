# DEV release

`Carelog DEV release` 워크플로는 `dev`에 push될 때마다 자동 실행된다. `workflow_dispatch`로 수동 실행할 수도 있다. 수동 실행 시 `deploy_enabled`를 false로 두면 게시만 하고, true면 게시된 digest를 DEV에 배포한다. PROD 배포와 Terraform은 이 워크플로에 없다.

## 실행 순서

1. `test`: dispatch/push SHA에서 백엔드 테스트를 실행한다.
2. `migrate-build`: 마이그레이션 파일이 `DB_APPLIED_SHA_CARELOG` 이후 바뀌었는지 판단하고, 바뀌었으면 Flyway 마이그레이션 이미지를 빌드해 ECR에 push한다.
3. `migrate-run`: 마이그레이션 대상이면 Aurora 클러스터 스냅샷을 먼저 뜬 뒤, 같은 커밋의 마이그레이션 태스크를 ECS one-off 태스크로 실행한다. 실패하면 뒤 단계로 넘어가지 않는다(fail-closed).
4. `release`: 공용 `platform-infra` 워크플로로 `carelog-be/Dockerfile`을 빌드해 digest를 게시하고, 배포가 허용되면 DEV에 배포한다.

`concurrency`로 직렬화한다. 같은 ref의 run은 서로 취소하지 않고 끝까지 기다리며, 대기 중인 run은 최신 push로 대체된다. 마이그레이션 태스크는 별도 그룹 `dev-carelog-db-migrate`로 한 번에 하나만 돈다.

## 필요한 저장소 변수

| 변수 | 용도 |
|---|---|
| `DB_APPLIED_SHA_CARELOG` | 운영자가 확인한 "마이그레이션 적용 완료" 커밋 SHA(40자리 hex) |
| `DEV_DB_CLUSTER_ID` | 스냅샷을 뜰 Aurora 클러스터 ID |
| `DEV_MIGRATE_SUBNET_IDS` | 마이그레이션 ECS 태스크를 띄울 서브넷 |
| `DEV_MIGRATE_SECURITY_GROUP_ID` | 마이그레이션 ECS 태스크의 보안 그룹 |

마이그레이션 태스크는 `assignPublicIp=ENABLED`로 실행된다. 서브넷이 공개(IGW만 있고 NAT 없음)이므로 ECR 이미지 pull과 Secrets Manager 접근에 공인 IP가 필요하다. 인바운드 트래픽은 보안 그룹으로 막는다.

## 주의: `DB_APPLIED_SHA_CARELOG` 갱신

- 마이그레이션을 DEV DB에 적용한 뒤에는 운영자가 이 변수를 그 적용 커밋 SHA로 갱신해야 한다.
- 갱신하지 않으면 값이 없거나 유효하지 않을 때 `pending=true`(fail-closed)가 되어, push마다 스냅샷이 새로 뜨고 마이그레이션이 다시 실행된다.
- 스냅샷 정리(오래된 `carelog-pre-migrate-*` 삭제)는 이 워크플로 범위 밖이며 별도로 처리한다.

## 기타

Terraform으로 관리되는 GitHub environment, access control, OIDC role, AWS 리소스는 이 파일로 만들거나 승인되지 않는다. 릴리즈가 성공했다고 제품 여정이 검증된 것은 아니다.
