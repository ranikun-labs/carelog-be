-- 혼재 기간에 기존 writer가 이벤트 원본을 revision 없이 변경하는 일을 차단한다.
CREATE FUNCTION guard_customer_event_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.revision IS DISTINCT FROM OLD.revision
       AND NEW.revision IS DISTINCT FROM OLD.revision + 1 THEN
        RAISE EXCEPTION 'customer event revision must advance monotonically' USING ERRCODE = '23514';
    END IF;
    IF (OLD.note IS DISTINCT FROM NEW.note
        OR OLD.descriptor IS DISTINCT FROM NEW.descriptor
        OR OLD.status IS DISTINCT FROM NEW.status
        OR OLD.scheduled_at IS DISTINCT FROM NEW.scheduled_at
        OR OLD.occurred_at IS DISTINCT FROM NEW.occurred_at
        OR OLD.customer_id IS DISTINCT FROM NEW.customer_id
        OR OLD.organization_id IS DISTINCT FROM NEW.organization_id
        OR OLD.public_id IS DISTINCT FROM NEW.public_id)
       AND NEW.revision IS DISTINCT FROM OLD.revision + 1 THEN
        RAISE EXCEPTION 'customer event revision required' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER customer_event_revision_guard BEFORE UPDATE ON customer_events
FOR EACH ROW EXECUTE FUNCTION guard_customer_event_revision();
