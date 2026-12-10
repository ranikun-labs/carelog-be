-- RPL-452: Refresh Token 원문 평문 저장 제거, 회전·재사용 감지용 family 모델 도입.
-- 비파괴: 컬럼 추가 + 기존 행 백필만 수행한다. 행 삭제나 컬럼 삭제 구문은 포함하지 않는다.
-- 기존 평문 토큰은 해시로 백필한 뒤 NULL로 비운다. 기존 로그인 세션은 해시 조회로 그대로 유효하다.

ALTER TABLE refresh_token ADD COLUMN token_hash VARCHAR(64);
ALTER TABLE refresh_token ADD COLUMN family_id UUID;
ALTER TABLE refresh_token ADD COLUMN consumed_at TIMESTAMPTZ;
ALTER TABLE refresh_token ADD COLUMN revoked_at TIMESTAMPTZ;

-- 원문 -> SHA-256 hex (PostgreSQL 11+ 내장 sha256, 확장 불필요)
UPDATE refresh_token
   SET token_hash = encode(sha256(convert_to(refresh_token, 'UTF8')), 'hex')
 WHERE refresh_token IS NOT NULL
   AND token_hash IS NULL;

-- 기존 행마다 독립 family. 확장 없이 UUID를 만든다(md5 32자리 hex는 UUID로 캐스팅 가능).
UPDATE refresh_token
   SET family_id = md5(random()::text || clock_timestamp()::text || refresh_token_id::text)::uuid
 WHERE family_id IS NULL;

ALTER TABLE refresh_token ALTER COLUMN token_hash SET NOT NULL;
ALTER TABLE refresh_token ALTER COLUMN family_id SET NOT NULL;

CREATE UNIQUE INDEX ux_refresh_token_token_hash ON refresh_token (token_hash);
CREATE INDEX ix_refresh_token_family_id ON refresh_token (family_id);

-- 평문 원문 제거 (해시가 백필되었으므로 세션 검증에 원문은 더 이상 필요 없다)
-- 순서 주의: NULL을 쓰려면 NOT NULL을 먼저 해제해야 한다(반대 순서면 UPDATE가 실패한다, RPL-452 CI 확인).
ALTER TABLE refresh_token ALTER COLUMN refresh_token DROP NOT NULL;
UPDATE refresh_token SET refresh_token = NULL WHERE refresh_token IS NOT NULL;
