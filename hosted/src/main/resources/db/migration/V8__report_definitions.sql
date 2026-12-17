-- Report definitions the members of a workspace share for one model. The platform keeps each as a record
-- it checks for size and shape; what a definition means is the workspace's to read.
CREATE TABLE hosted_report_definitions (
    tenant_id text NOT NULL,
    model_id text NOT NULL,
    id uuid NOT NULL,
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120 AND name = btrim(name)),
    -- The digest of the metamodel asset set the definition was made with.
    assets text NOT NULL CHECK (assets ~ '^[0-9a-f]{64}$'),
    definition jsonb NOT NULL CHECK (jsonb_typeof(definition) = 'object'),
    author_issuer text NOT NULL,
    author_subject text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, model_id, id),
    FOREIGN KEY (tenant_id, model_id) REFERENCES hosted_model_bindings (tenant_id, model_id) ON DELETE CASCADE,
    FOREIGN KEY (author_issuer, author_subject) REFERENCES principals (issuer, subject)
);

-- One name once for a model, whatever its case.
CREATE UNIQUE INDEX hosted_report_definitions_by_name
    ON hosted_report_definitions (tenant_id, model_id, lower(name));
