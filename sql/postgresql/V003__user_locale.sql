-- system: add per-user UI locale to admin users (empty = follow site default).
ALTER TABLE public.system_users ADD COLUMN IF NOT EXISTS locale character varying(10) NOT NULL DEFAULT '';
