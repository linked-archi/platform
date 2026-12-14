-- A member's address as the identity provider last verified it, and the member's last sign-in (TEN-04).
ALTER TABLE principals
    ADD COLUMN email text CHECK (email IS NULL OR (char_length(email) BETWEEN 3 AND 254 AND email = btrim(email))),
    ADD COLUMN last_sign_in_at timestamptz;

-- An administrator invites an address; the invitation link carries a token stored only as its SHA-256.
CREATE TABLE workspace_invitations (
    tenant_id text NOT NULL,
    workspace_id text NOT NULL,
    id uuid NOT NULL,
    token_sha256 text NOT NULL UNIQUE CHECK (token_sha256 ~ '^[0-9a-f]{64}$'),
    email text NOT NULL CHECK (char_length(email) BETWEEN 3 AND 254 AND email = btrim(email)),
    role text NOT NULL CHECK (role IN ('viewer', 'analyst', 'editor', 'curator', 'administrator')),
    invited_by_issuer text NOT NULL,
    invited_by_subject text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at timestamptz NOT NULL,
    accepted_at timestamptz,
    accepted_by_issuer text,
    accepted_by_subject text,
    revoked_at timestamptz,
    PRIMARY KEY (tenant_id, workspace_id, id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES workspaces (tenant_id, id),
    FOREIGN KEY (invited_by_issuer, invited_by_subject) REFERENCES principals (issuer, subject),
    FOREIGN KEY (accepted_by_issuer, accepted_by_subject) REFERENCES principals (issuer, subject),
    CHECK (expires_at > created_at),
    CHECK ((accepted_at IS NULL) = (accepted_by_issuer IS NULL) AND (accepted_by_issuer IS NULL) = (accepted_by_subject IS NULL)),
    CHECK (accepted_at IS NULL OR revoked_at IS NULL)
);

CREATE INDEX workspace_invitations_pending
    ON workspace_invitations (tenant_id, workspace_id, created_at)
    WHERE accepted_at IS NULL AND revoked_at IS NULL;

-- The model access the invitation gives, with the same rules as a member's grants.
CREATE TABLE workspace_invitation_grants (
    tenant_id text NOT NULL,
    workspace_id text NOT NULL,
    invitation_id uuid NOT NULL,
    model_id text NOT NULL,
    read_roles text[] NOT NULL,
    write_roles text[] NOT NULL,
    PRIMARY KEY (tenant_id, workspace_id, invitation_id, model_id),
    FOREIGN KEY (tenant_id, workspace_id, invitation_id) REFERENCES workspace_invitations (tenant_id, workspace_id, id) ON DELETE CASCADE,
    FOREIGN KEY (tenant_id, model_id) REFERENCES hosted_model_bindings (tenant_id, model_id) ON DELETE CASCADE,
    CHECK (array_position(read_roles, NULL) IS NULL AND read_roles <@ ARRAY['model', 'semantic', 'views', 'provenance']),
    CHECK (array_position(write_roles, NULL) IS NULL AND write_roles <@ read_roles)
);
