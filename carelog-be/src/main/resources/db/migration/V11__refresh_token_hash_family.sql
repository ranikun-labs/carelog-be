-- RPL-452 1단계(Expand): Refresh Token 해시 조회·family 모델의 추가 컬럼과 기존 행 백필.
-- 비파괴: 컬럼 추가, 기존 행 백필, 인덱스 생성만 한다. DROP/DELETE/UPDATE로 기존 값을 지우지 않는다.
--
-- 호환 원칙(Expand/Contract):
--   * 평문 refresh_token 컬럼은 NOT NULL 그대로 두고 값도 지우지 않는다. 구 코드(롤백 포함)가 평문으로 계속 동작한다.
--   * 신규 컬럼 token_hash·family_id는 nullable이다. 구 코드는 이 컬럼을 모르므로 구 코드가 만든 행은 NULL로 남는다.
--     신 코드는 해시 NULL 행을 평문 일치로 찾아 그 자리에서 해시·family를 채운다.
--   * 2단계(Contract: 재백필 → NOT NULL → 평문 제거)는 별도 PR·별도 배포로 한다.

ALTER TABLE refresh_token ADD COLUMN token_hash VARCHAR(64);
ALTER TABLE refresh_token ADD COLUMN family_id UUID;
ALTER TABLE refresh_token ADD COLUMN consumed_at TIMESTAMPTZ;
ALTER TABLE refresh_token ADD COLUMN revoked_at TIMESTAMPTZ;

-- 기존 평문 -> SHA-256 hex (PostgreSQL 11+ 내장 sha256, 확장 불필요)
UPDATE refresh_token
   SET token_hash = encode(sha256(convert_to(refresh_token, 'UTF8')), 'hex')
 WHERE refresh_token IS NOT NULL
   AND token_hash IS NULL;

-- 기존 행마다 독립 family. 확장 없이 UUID를 만든다(md5 32자리 hex는 UUID로 캐스팅 가능).
UPDATE refresh_token
   SET family_id = md5(random()::text || clock_timestamp()::text || refresh_token_id::text)::uuid
 WHERE family_id IS NULL;

-- token_hash는 NULL을 허용하므로 unique 인덱스를 만들어도 구 코드 행(NULL)과 충돌하지 않는다.
CREATE UNIQUE INDEX ux_refresh_token_token_hash ON refresh_token (token_hash);
CREATE INDEX ix_refresh_token_family_id ON refresh_token (family_id);
