-- The searches that accounts keep for a model (PD-32). A search is its author's own until the author shares it with
-- everybody who reads the model. The platform keeps the definition as a record that it checks for size and shape. What a
-- definition means is for the page that made it to read.
CREATE TABLE hosted_searches (
    tenant_id text NOT NULL,
    model_id text NOT NULL,
    id uuid NOT NULL,
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120 AND name = btrim(name)),
    description text CHECK (char_length(description) BETWEEN 1 AND 500 AND description = btrim(description)),
    definition jsonb NOT NULL CHECK (jsonb_typeof(definition) = 'object'),
    shared boolean NOT NULL DEFAULT false,
    author_issuer text NOT NULL,
    author_subject text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    changed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, model_id, id),
    FOREIGN KEY (tenant_id, model_id) REFERENCES hosted_model_bindings (tenant_id, model_id) ON DELETE CASCADE,
    FOREIGN KEY (author_issuer, author_subject) REFERENCES principals (issuer, subject)
);

-- One name once among the shared searches of a model, and once among an account's own, whatever its case.
CREATE UNIQUE INDEX hosted_searches_shared_by_name
    ON hosted_searches (tenant_id, model_id, lower(name)) WHERE shared;
CREATE UNIQUE INDEX hosted_searches_own_by_name
    ON hosted_searches (tenant_id, model_id, author_issuer, author_subject, lower(name)) WHERE NOT shared;

-- The searches that an account marked as its favourites.
CREATE TABLE hosted_search_favourites (
    tenant_id text NOT NULL,
    model_id text NOT NULL,
    search_id uuid NOT NULL,
    issuer text NOT NULL,
    subject text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, model_id, search_id, issuer, subject),
    FOREIGN KEY (tenant_id, model_id, search_id) REFERENCES hosted_searches (tenant_id, model_id, id) ON DELETE CASCADE,
    FOREIGN KEY (issuer, subject) REFERENCES principals (issuer, subject)
);

-- The search that an account chose to open first for a model: at most one for an account and a model.
CREATE TABLE hosted_first_searches (
    tenant_id text NOT NULL,
    model_id text NOT NULL,
    issuer text NOT NULL,
    subject text NOT NULL,
    search_id uuid NOT NULL,
    chosen_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, model_id, issuer, subject),
    FOREIGN KEY (tenant_id, model_id, search_id) REFERENCES hosted_searches (tenant_id, model_id, id) ON DELETE CASCADE,
    FOREIGN KEY (issuer, subject) REFERENCES principals (issuer, subject)
);

-- The marks of one search are deleted with it and when it is no longer shared.
CREATE INDEX hosted_first_searches_by_search ON hosted_first_searches (tenant_id, model_id, search_id);
