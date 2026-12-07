ALTER TABLE hosted_model_bindings
    ADD COLUMN editing_enabled boolean NOT NULL DEFAULT false,
    ADD COLUMN require_graph_grants boolean NOT NULL DEFAULT false,
    ADD CHECK (NOT editing_enabled OR require_graph_grants);

CREATE TABLE hosted_model_graph_grants (
    tenant_id text NOT NULL,
    model_id text NOT NULL,
    issuer text NOT NULL,
    subject text NOT NULL,
    read_roles text[] NOT NULL,
    write_roles text[] NOT NULL,
    PRIMARY KEY (tenant_id, model_id, issuer, subject),
    FOREIGN KEY (tenant_id, model_id) REFERENCES hosted_model_bindings (tenant_id, model_id) ON DELETE CASCADE,
    FOREIGN KEY (issuer, subject) REFERENCES principals (issuer, subject),
    CHECK (array_position(read_roles, NULL) IS NULL AND read_roles <@ ARRAY['model', 'semantic', 'views', 'provenance']),
    CHECK (array_position(write_roles, NULL) IS NULL AND write_roles <@ read_roles)
);

ALTER TABLE audit_events
    ADD COLUMN operation_id uuid,
    ADD COLUMN model_id text,
    ADD COLUMN branch_id text,
    ADD COLUMN review_id text,
    ADD COLUMN version_id text;

CREATE INDEX audit_events_by_operation ON audit_events (tenant_id, operation_id)
    WHERE operation_id IS NOT NULL;
