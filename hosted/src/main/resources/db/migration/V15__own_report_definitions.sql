-- The report definitions that an account keeps as its own for a model (PD-33). Nobody else reads them. When the author
-- shares one, its row moves to hosted_report_definitions with the same identifier, and it moves back when the sharing
-- stops. The two tables have the same columns for that reason.
--
-- The own definitions are not rows of hosted_report_definitions with a mark, because an earlier release lists every row
-- of that table to everybody who reads the model. Such a release starts on the tables of this one.
CREATE TABLE hosted_own_report_definitions (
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

-- One name once among an account's own definitions for a model, whatever its case. The index also finds them by account.
CREATE UNIQUE INDEX hosted_own_report_definitions_by_name
    ON hosted_own_report_definitions (tenant_id, model_id, author_issuer, author_subject, lower(name));
