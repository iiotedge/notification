-- Phones registered for push, one row per app installation.
CREATE TABLE ntf_push_installation (
  installation_id uuid PRIMARY KEY,
  user_id         uuid NOT NULL,
  tenant_id       uuid NOT NULL,
  platform        varchar(8)  NOT NULL CHECK (platform IN ('ios','android')),
  environment     varchar(10) NOT NULL DEFAULT 'production' CHECK (environment IN ('sandbox','production')),
  token           text NOT NULL,
  token_hash      char(64) NOT NULL UNIQUE,          -- SHA-256, hex; a token can exceed the index size limit
  app_version     varchar(32),
  locale          varchar(35),
  timezone        varchar(64),
  created_at      timestamptz NOT NULL DEFAULT now(),
  last_seen_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ntf_push_installation_tenant ON ntf_push_installation (tenant_id);
CREATE INDEX ntf_push_installation_user   ON ntf_push_installation (user_id);
CREATE INDEX ntf_push_installation_seen   ON ntf_push_installation (last_seen_at);

-- Push preferences, one JSON document per user.
CREATE TABLE ntf_push_preference (
  user_id    uuid PRIMARY KEY,
  tenant_id  uuid NOT NULL,
  document   jsonb NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ntf_push_preference_tenant ON ntf_push_preference (tenant_id);
