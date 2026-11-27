CREATE TABLE customer_event_memo_intents (
    actor_id uuid NOT NULL,
    intent_id uuid NOT NULL,
    organization_id uuid NOT NULL,
    customer_id uuid NOT NULL,
    event_id uuid NOT NULL,
    expected_revision bigint NOT NULL,
    addition text NOT NULL,
    PRIMARY KEY (actor_id, intent_id)
);
