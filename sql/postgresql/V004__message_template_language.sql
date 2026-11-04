-- system: per-language message templates + record which language each delivery snapshot was rendered in.
-- A template code now carries one row per language; the empty-tag row is the site publishing-language
-- default that a recipient with no preference (or no matching language row) falls back to (spec i18n §6).
ALTER TABLE public.system_message_templates ADD COLUMN IF NOT EXISTS language character varying(10) NOT NULL DEFAULT '';
ALTER TABLE public.system_message_logs ADD COLUMN IF NOT EXISTS language character varying(10) NOT NULL DEFAULT '';

-- Uniqueness moves from (code) to (code, language): existing rows all keep the default '' tag, so the
-- swap does not collide with seeded data.
DROP INDEX IF EXISTS public.idx_system_message_templates_code;
CREATE UNIQUE INDEX IF NOT EXISTS idx_system_message_templates_code_language ON public.system_message_templates USING btree (code, language);
