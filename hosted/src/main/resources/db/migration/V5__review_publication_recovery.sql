CREATE UNIQUE INDEX audit_publication_resolution_by_operation ON audit_events (tenant_id, operation_id)
    WHERE action = 'model.review.publish' AND outcome IN ('succeeded', 'repeated', 'rejected', 'recovered')
      AND operation_id IS NOT NULL;

-- Keep the recovery scan bounded as the append-only audit log grows. Older starts have no backend operation ID.
CREATE TABLE audit_publication_pending (
    tenant_id text NOT NULL,
    operation_id uuid NOT NULL,
    audit_id bigint NOT NULL,
    PRIMARY KEY (tenant_id, operation_id),
    FOREIGN KEY (tenant_id, audit_id) REFERENCES audit_events (tenant_id, id) ON DELETE CASCADE
);

CREATE INDEX audit_publication_pending_scan ON audit_publication_pending (audit_id);

CREATE FUNCTION track_pending_review_publication() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.outcome = 'started' THEN
        IF NEW.model_id IS NOT NULL AND NEW.review_id IS NOT NULL THEN
            INSERT INTO audit_publication_pending (tenant_id, operation_id, audit_id)
            VALUES (NEW.tenant_id, NEW.operation_id, NEW.id);
        END IF;
    ELSE
        DELETE FROM audit_publication_pending WHERE tenant_id = NEW.tenant_id AND operation_id = NEW.operation_id;
    END IF;
    RETURN NULL;
END;
$$;

-- A failed request can still have committed on the backend, so it leaves the attempt pending.
CREATE TRIGGER track_pending_review_publication AFTER INSERT ON audit_events
    FOR EACH ROW WHEN (NEW.action = 'model.review.publish' AND NEW.operation_id IS NOT NULL
                      AND NEW.outcome IN ('started', 'succeeded', 'repeated', 'rejected', 'recovered'))
    EXECUTE FUNCTION track_pending_review_publication();
