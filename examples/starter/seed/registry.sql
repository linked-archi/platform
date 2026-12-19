-- What no screen creates: the tenant, a workspace, its first administrator, and the sample model's place in it.
-- Members after the first are added in the Workspace, under Administration; the second one is here so that the
-- example has an editor whose changes the administrator reviews.
--
-- The issuer is the identity provider's address as the platform is given it (OIDC_ISSUER_URI). A subject is the
-- provider's identifier of an account: here the "id" of a user in identity/realm.json.
\set issuer 'http://localhost:8081/realms/starter'
\set alex '4dd6ae7e-a3b1-40d7-8a43-c7d095ad85de'
\set sam '695e7812-3473-46ec-bb06-4b5535217f63'

SELECT EXISTS (SELECT 1 FROM tenants WHERE id = 'example') AS seeded \gset
\if :seeded
  \echo 'The registry has the tenant "example" already: nothing written.'
  \quit
\endif

BEGIN;
INSERT INTO tenants (id, name) VALUES ('example', 'Example');
INSERT INTO workspaces (tenant_id, id, name) VALUES ('example', 'architecture', 'Architecture');
INSERT INTO principals (issuer, subject) VALUES (:'issuer', :'alex'), (:'issuer', :'sam');
INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES
  ('example', 'architecture', :'issuer', :'alex', 'administrator'),
  ('example', 'architecture', :'issuer', :'sam', 'editor');

-- The model the sample-model service imported. Its IRI is the one in the import's receipt.
INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
VALUES ('example', 'shop', 'architecture', 'https://example.org/acme/shop/model', 'git', true, true);

-- Editing is on for the model, so each member is given the graphs they read and the ones they change.
INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles) VALUES
  ('example', 'shop', :'issuer', :'alex', '{model,semantic,views,provenance}', '{model,semantic,views,provenance}'),
  ('example', 'shop', :'issuer', :'sam', '{model,semantic,views,provenance}', '{model,semantic,views}');
COMMIT;
\echo 'Seeded: tenant "example", workspace "architecture", alex as administrator, sam as editor, model "shop".'
