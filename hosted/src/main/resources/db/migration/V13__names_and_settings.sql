-- The name of an account, as the other members see it (PD-31). `provider_name` is the one that the identity provider
-- gave at the last sign-in, and `chosen_name` the one that the account chose, which goes first. `actor_id` is the id
-- that the account's changes carry. The platform writes it with a name, so that it finds the name of an author.
ALTER TABLE principals
    ADD COLUMN actor_id text UNIQUE,
    ADD COLUMN provider_name text CHECK (char_length(provider_name) BETWEEN 1 AND 80 AND provider_name = btrim(provider_name)),
    ADD COLUMN chosen_name text CHECK (char_length(chosen_name) BETWEEN 1 AND 80 AND chosen_name = btrim(chosen_name)),
    ADD CHECK (actor_id IS NOT NULL OR (provider_name IS NULL AND chosen_name IS NULL));

-- What an account set for itself in a tenant. It is deleted when the account leaves the tenant's last workspace.
CREATE TABLE account_settings (
    tenant_id text NOT NULL REFERENCES tenants (id),
    issuer text NOT NULL,
    subject text NOT NULL,
    settings jsonb NOT NULL CHECK (jsonb_typeof(settings) = 'object' AND octet_length(settings::text) <= 65536),
    changed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, issuer, subject),
    FOREIGN KEY (issuer, subject) REFERENCES principals (issuer, subject)
);
