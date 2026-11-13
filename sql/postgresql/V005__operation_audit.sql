ALTER TABLE public.system_operate_logs
    ADD COLUMN invocation_id varchar(36),
    ADD COLUMN record_kind varchar(16),
    ADD COLUMN outcome varchar(24),
    ADD COLUMN http_status integer,
    ADD COLUMN action_key varchar(96),
    ADD COLUMN target_id bigint,
    ADD COLUMN high_risk integer NOT NULL DEFAULT 0;

CREATE INDEX idx_system_operate_logs_invocation
    ON public.system_operate_logs (invocation_id) WHERE invocation_id IS NOT NULL;
